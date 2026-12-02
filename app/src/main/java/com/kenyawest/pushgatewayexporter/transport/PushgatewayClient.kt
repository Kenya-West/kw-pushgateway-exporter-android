package com.kenyawest.pushgatewayexporter.transport

import android.util.Base64
import android.util.Log
import com.kenyawest.pushgatewayexporter.config.AppConfig
import com.kenyawest.pushgatewayexporter.model.PushResult
import com.kenyawest.pushgatewayexporter.serializer.PrometheusSerializer
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * HTTP(S) client for pushing Prometheus metrics to a Pushgateway.
 *
 * Constructs the correct grouping-key URL path:
 *   /metrics/job/<JOB_NAME>/<LABEL_NAME>/<LABEL_VALUE>/...
 *
 * Supports PUT (full group replace) and POST (partial replace).
 * Supports DELETE for stale group cleanup.
 * Supports optional basic authentication and custom headers.
 * Supports exponential backoff retry for *transient* failures only.
 */
class PushgatewayClient(private val config: AppConfig) {

    companion object {
        private const val TAG = "PushgatewayClient"
        private val MEDIA_TYPE_PROMETHEUS: MediaType? =
            "text/plain; version=0.0.4; charset=utf-8".toMediaTypeOrNull()

        /** Don't let a long retry chain exceed JobScheduler's per-run execution window. */
        private const val MAX_TOTAL_RETRY_WAIT_MS = 4L * 60_000L
        private const val MAX_SINGLE_BACKOFF_MS = 60_000L

        /** Prometheus label names are ASCII-only. */
        private val LABEL_NAME_REGEX = Regex("[a-zA-Z_][a-zA-Z0-9_]*")

        /**
         * Retry only when the failure may plausibly clear up on its own. Retrying a 400,
         * 401, 403 or 404 just burns the job's execution window and delays reporting the
         * real problem (e.g. wrong credentials), which used to make failures look like
         * "the app didn't push at all".
         */
        private fun isRetryable(statusCode: Int): Boolean =
            statusCode == 408 || statusCode == 425 || statusCode == 429 ||
                statusCode in 500..599
    }

    private val client: OkHttpClient by lazy { buildClient() }

    private fun buildClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutSeconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(config.readTimeoutSeconds.toLong(), TimeUnit.SECONDS)
            .writeTimeout(config.writeTimeoutSeconds.toLong(), TimeUnit.SECONDS)
            .retryOnConnectionFailure(false) // We handle retries ourselves

        if (config.insecureTls) {
            try {
                val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                })
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, trustAllCerts, SecureRandom())
                builder.sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
                builder.hostnameVerifier { _, _ -> true }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to configure insecure TLS", e)
            }
        }

        return builder.build()
    }

    /**
     * Build the full Pushgateway URL with grouping key path.
     * Format: <base>/metrics/job/<job_name>/<instance_label>/<instance_id>{/extra_label/extra_value}
     * The instance label name defaults to "app_instance" and is user-configurable.
     */
    fun buildUrl(instanceId: String): String {
        val base = config.pushgatewayUrl.trimEnd('/')
        val sb = StringBuilder(base)
        sb.append("/metrics/job/")
        sb.append(PrometheusSerializer.urlEncodeLabelValue(config.jobName))
        sb.append('/')
        sb.append(PrometheusSerializer.urlEncodeLabelValue(sanitizeLabelName(config.instanceLabel)))
        sb.append('/')
        sb.append(PrometheusSerializer.urlEncodeLabelValue(instanceId))

        for ((key, value) in config.additionalGroupingLabels) {
            sb.append('/')
            sb.append(PrometheusSerializer.urlEncodeLabelValue(sanitizeLabelName(key)))
            sb.append('/')
            sb.append(PrometheusSerializer.urlEncodeLabelValue(value))
        }

        return sb.toString()
    }

    /**
     * Push metrics payload to Pushgateway with retry and backoff.
     */
    fun push(payload: String, instanceId: String): PushResult {
        val url = buildUrl(instanceId)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        val metricsCount = countMetrics(payload)
        val startTime = System.currentTimeMillis()

        var lastException: Exception? = null
        var lastHttpStatus = -1
        var lastResponseBody: String? = null
        var waitedMs = 0L
        var attempt = 0
        val maxRetries = config.maxRetries.coerceAtLeast(0)

        while (attempt <= maxRetries) {
            if (attempt > 0) {
                val rawBackoff = (config.retryBackoffBaseSeconds * 1000L) *
                    (1L shl (attempt - 1).coerceAtMost(5))
                val backoffMs = rawBackoff.coerceAtMost(MAX_SINGLE_BACKOFF_MS)
                if (waitedMs + backoffMs > MAX_TOTAL_RETRY_WAIT_MS) {
                    Log.w(TAG, "Retry budget exhausted after $waitedMs ms; giving up")
                    break
                }
                try {
                    Thread.sleep(backoffMs)
                    waitedMs += backoffMs
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    lastException = IOException("Interrupted during retry backoff")
                    break
                }
                if (config.logLevel >= 4) {
                    Log.d(TAG, "Retry attempt $attempt after ${backoffMs}ms backoff")
                }
            }

            try {
                val body = payload.toRequestBody(MEDIA_TYPE_PROMETHEUS)
                val requestBuilder = Request.Builder().url(url)
                if (config.usePutMethod) requestBuilder.put(body) else requestBuilder.post(body)
                addCommonHeaders(requestBuilder)

                client.newCall(requestBuilder.build()).execute().use { response ->
                    lastHttpStatus = response.code
                    lastResponseBody = response.body?.string()

                    if (response.isSuccessful) {
                        return PushResult(
                            success = true,
                            httpStatusCode = lastHttpStatus,
                            responseBody = lastResponseBody,
                            durationMillis = System.currentTimeMillis() - startTime,
                            payloadSizeBytes = payloadBytes,
                            metricsCount = metricsCount
                        )
                    }
                }

                if (!isRetryable(lastHttpStatus)) {
                    return PushResult(
                        success = false,
                        httpStatusCode = lastHttpStatus,
                        errorMessage = "HTTP $lastHttpStatus: ${lastResponseBody.orEmpty()}",
                        responseBody = lastResponseBody,
                        durationMillis = System.currentTimeMillis() - startTime,
                        payloadSizeBytes = payloadBytes,
                        metricsCount = metricsCount
                    )
                }
                lastException = IOException("HTTP $lastHttpStatus: $lastResponseBody")
            } catch (e: IOException) {
                lastException = e
                if (config.logLevel >= 2) {
                    Log.w(TAG, "Push attempt $attempt failed: ${e.message}")
                }
            }
            attempt++
        }

        return PushResult(
            success = false,
            httpStatusCode = lastHttpStatus,
            errorMessage = lastException?.message ?: "Unknown error",
            responseBody = lastResponseBody,
            durationMillis = System.currentTimeMillis() - startTime,
            payloadSizeBytes = payloadBytes,
            metricsCount = metricsCount
        )
    }

    /**
     * DELETE a grouping key from Pushgateway (stale series cleanup).
     */
    fun delete(instanceId: String): PushResult {
        val url = buildUrl(instanceId)
        val startTime = System.currentTimeMillis()

        return try {
            val requestBuilder = Request.Builder().url(url).delete()
            addCommonHeaders(requestBuilder)

            client.newCall(requestBuilder.build()).execute().use { response ->
                val body = response.body?.string()
                PushResult(
                    success = response.isSuccessful,
                    httpStatusCode = response.code,
                    errorMessage = if (!response.isSuccessful) body else null,
                    responseBody = body,
                    durationMillis = System.currentTimeMillis() - startTime
                )
            }
        } catch (e: IOException) {
            PushResult(
                success = false,
                errorMessage = e.message,
                durationMillis = System.currentTimeMillis() - startTime
            )
        }
    }

    private fun addCommonHeaders(builder: Request.Builder) {
        if (config.basicAuthUsername.isNotBlank()) {
            val credentials = "${config.basicAuthUsername}:${config.basicAuthPassword}"
            val encoded = Base64.encodeToString(
                credentials.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            builder.header("Authorization", "Basic $encoded")
        }
        for ((key, value) in config.customHeaders) {
            builder.header(key, value)
        }
    }

    // Prometheus label names must match [a-zA-Z_][a-zA-Z0-9_]*; fall back to
    // "app_instance" if the user-supplied value does not.
    private fun sanitizeLabelName(name: String): String {
        val trimmed = name.trim()
        return if (LABEL_NAME_REGEX.matches(trimmed)) trimmed else "app_instance"
    }

    private fun countMetrics(payload: String): Int {
        return payload.lines().count { line ->
            line.isNotBlank() && !line.startsWith('#')
        }
    }
}
