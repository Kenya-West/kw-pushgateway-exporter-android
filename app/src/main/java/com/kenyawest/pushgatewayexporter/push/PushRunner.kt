package com.kenyawest.pushgatewayexporter.push

import android.util.Log
import com.kenyawest.pushgatewayexporter.PushgatewayExporterApp
import com.kenyawest.pushgatewayexporter.collector.CollectorRegistry
import com.kenyawest.pushgatewayexporter.config.AppConfig
import com.kenyawest.pushgatewayexporter.model.MetricFamily
import com.kenyawest.pushgatewayexporter.model.MetricSample
import com.kenyawest.pushgatewayexporter.model.MetricType
import com.kenyawest.pushgatewayexporter.model.PushResult
import com.kenyawest.pushgatewayexporter.scheduler.MetricsJobService
import com.kenyawest.pushgatewayexporter.serializer.PrometheusSerializer
import com.kenyawest.pushgatewayexporter.transport.PushgatewayClient

/**
 * Runs one complete export cycle: collect → serialize → push → persist result.
 *
 * This used to be duplicated (with subtly different behaviour) in
 * [com.kenyawest.pushgatewayexporter.scheduler.MetricsJobService],
 * [com.kenyawest.pushgatewayexporter.reliability.ExporterForegroundService] and
 * `MainViewModel`. Centralising it guarantees that a manual push, a JobScheduler run and
 * a foreground-service run all report the same operational metrics, only record the
 * "last push seen" heartbeat on a real success, and clean up a replaced instance id.
 *
 * The runner never throws: an unexpected failure is persisted as a failed [PushResult]
 * so the UI and the counters stay truthful and a background job can always finish.
 */
class PushRunner(private val app: PushgatewayExporterApp) {

    /**
     * Execute one export cycle.
     *
     * @return the result, or `null` when no Pushgateway URL is configured (nothing to do).
     */
    fun runOnce(): PushResult? {
        val config = app.configRepository.getConfig()
        if (!config.isConfigured) {
            Log.w(TAG, "Pushgateway URL not configured, skipping push")
            return null
        }

        val startedAt = System.currentTimeMillis()
        val result = try {
            collectAndPush(config, startedAt)
        } catch (t: Throwable) {
            // Catch Throwable, not just Exception: a failed allocation or a bug in a
            // collector must not leave the job service's "running" guard set forever.
            Log.e(TAG, "Unexpected error during export", t)
            PushResult(
                success = false,
                errorMessage = t.message ?: t.javaClass.simpleName,
                durationMillis = System.currentTimeMillis() - startedAt
            )
        }

        app.configRepository.saveLastPushResult(result)

        if (result.success && !config.dryRunMode) {
            // Heartbeat for reliability self-tests and reminder heuristics.
            app.reliabilityPreferences.markPushTimestamp()
            cleanupPreviousIdentity(config)
        }

        if (config.logLevel >= 3) {
            if (result.success) {
                Log.i(
                    TAG,
                    "Push successful: ${result.httpStatusCode}, " +
                        "${result.payloadSizeBytes} bytes, ${result.durationMillis}ms"
                )
            } else {
                Log.w(TAG, "Push failed: ${result.httpStatusCode} - ${result.errorMessage}")
            }
        }

        return result
    }

    private fun collectAndPush(config: AppConfig, startedAt: Long): PushResult {
        val registry = CollectorRegistry(app, config)
        val (families, collectorErrors) = registry.collectAll()
        val collectDuration = (System.currentTimeMillis() - startedAt) / 1000.0

        val allFamilies = families + buildOperationalMetrics(
            collectDuration = collectDuration,
            collectorErrors = collectorErrors,
            familyCount = families.size,
            schedulingEnabled = config.schedulingEnabled
        )
        val payload = PrometheusSerializer.serialize(allFamilies)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8).size
        val metricsCount = allFamilies.sumOf { it.samples.size }

        if (config.dryRunMode) {
            if (config.logLevel >= 3) {
                Log.i(TAG, "DRY RUN - would push $payloadBytes bytes, ${allFamilies.size} families")
            }
            return PushResult(
                success = true,
                httpStatusCode = 0,
                errorMessage = "Dry run mode - not actually pushed",
                durationMillis = System.currentTimeMillis() - startedAt,
                payloadSizeBytes = payloadBytes,
                metricsCount = metricsCount
            )
        }

        return PushgatewayClient(config).push(payload, config.instanceId)
    }

    /**
     * A stale grouping key (left behind when the user edits the instance id) is deleted
     * only after a successful push, so a temporary outage cannot wipe the old series
     * before the new one has been accepted.
     */
    private fun cleanupPreviousIdentity(config: AppConfig) {
        val previousId = app.configRepository.getPreviousInstanceId() ?: return
        if (previousId == config.instanceId) {
            app.configRepository.clearPreviousInstanceId()
            return
        }

        try {
            val deleteResult = PushgatewayClient(config).delete(previousId)
            // 404 means the group never existed (or was already removed): still done.
            if (deleteResult.success || deleteResult.httpStatusCode == 404) {
                app.configRepository.clearPreviousInstanceId()
                if (config.logLevel >= 3) {
                    Log.i(TAG, "Cleaned up stale group for previous instance: $previousId")
                }
            } else {
                Log.w(
                    TAG,
                    "Failed to clean up stale group ($previousId): " +
                        "${deleteResult.httpStatusCode} ${deleteResult.errorMessage}"
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to clean up stale group: ${t.message}")
        }
    }

    private fun buildOperationalMetrics(
        collectDuration: Double,
        collectorErrors: List<String>,
        familyCount: Int,
        schedulingEnabled: Boolean
    ): List<MetricFamily> {
        val families = mutableListOf<MetricFamily>()

        families += gauge(
            "android_exporter_collect_duration_seconds",
            "Time spent collecting all metrics in seconds",
            collectDuration
        )
        families += gauge(
            "android_exporter_last_collect_success_unixtime",
            "Unix timestamp of last successful metric collection",
            System.currentTimeMillis() / 1000.0
        )
        families += gauge(
            "android_exporter_metrics_count",
            "Number of metric families in this export",
            familyCount.toDouble()
        )
        families += gauge(
            "android_exporter_collector_errors_total",
            "Number of collectors that failed during this export",
            collectorErrors.size.toDouble()
        )

        val lastSuccessTime = app.configRepository.getLastSuccessTime()
        if (lastSuccessTime > 0) {
            families += gauge(
                "android_exporter_last_push_success_unixtime",
                "Unix timestamp of last successful push to Pushgateway",
                lastSuccessTime / 1000.0
            )
        }

        val lastFailureTime = app.configRepository.getLastFailureTime()
        if (lastFailureTime > 0) {
            families += gauge(
                "android_exporter_last_push_failure_unixtime",
                "Unix timestamp of last failed push to Pushgateway",
                lastFailureTime / 1000.0
            )
        }

        families += counter(
            "android_exporter_push_attempts_total",
            "Total number of push attempts since app install",
            app.configRepository.getPushAttemptsTotal().toDouble()
        )
        families += counter(
            "android_exporter_push_failures_total",
            "Total number of failed push attempts since app install",
            app.configRepository.getPushFailuresTotal().toDouble()
        )
        families += gauge(
            "android_exporter_job_scheduled",
            "Whether the periodic push job is currently scheduled (0 or 1)",
            when {
                // While a job is executing it is no longer "pending", so getPendingJob()
                // returns null. Treat an active run as scheduled to avoid emitting a
                // misleading 0 on every push that comes from the job itself.
                !schedulingEnabled -> 0.0
                app.schedulerManager.isJobScheduled() -> 1.0
                MetricsJobService.isRunning -> 1.0
                else -> 0.0
            }
        )

        return families
    }

    private fun gauge(name: String, help: String, value: Double): MetricFamily =
        MetricFamily(name, help, MetricType.GAUGE, listOf(MetricSample(name, value = value)))

    private fun counter(name: String, help: String, value: Double): MetricFamily =
        MetricFamily(name, help, MetricType.COUNTER, listOf(MetricSample(name, value = value)))

    companion object {
        private const val TAG = "PushRunner"
    }
}
