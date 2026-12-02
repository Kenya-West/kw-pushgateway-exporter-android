package com.kenyawest.pushgatewayexporter.scheduler

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import com.kenyawest.pushgatewayexporter.PushgatewayExporterApp

/**
 * JobService that collects metrics and pushes them to Pushgateway.
 * Uses JobScheduler (API 21+) for periodic background execution.
 *
 * The actual export lives in [com.kenyawest.pushgatewayexporter.push.PushRunner] so the
 * manual push and the foreground reliability service behave identically.
 *
 * A process-wide volatile flag prevents overlapping runs inside the same process. It is
 * always cleared in a `finally` block, so a failed/aborted run cannot disable all future
 * pushes; if the process dies the flag dies with it and the next run starts clean.
 */
class MetricsJobService : JobService() {

    companion object {
        private const val TAG = "MetricsJobService"

        @Volatile
        internal var isRunning = false
            private set
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        if (isRunning) {
            // Returning false lets the system finish this occurrence immediately; the
            // periodic schedule is unaffected (onStopJob is not called for this case).
            Log.w(TAG, "Previous push still running, skipping this cycle")
            return false
        }

        val app = application as? PushgatewayExporterApp ?: run {
            Log.e(TAG, "Application is not PushgatewayExporterApp, cannot run job")
            return false
        }

        if (!app.configRepository.getConfig().isConfigured) {
            Log.w(TAG, "Pushgateway URL not configured, skipping push")
            return false
        }

        isRunning = true

        // Run collection + push on a background thread.
        Thread({
            try {
                app.pushRunner.runOnce()
            } catch (t: Throwable) {
                // PushRunner already persists failures; this is a last-resort guard so the
                // job always completes and the busy flag is always cleared.
                Log.e(TAG, "Unexpected error during push", t)
            } finally {
                isRunning = false
                try {
                    // false = don't reschedule; JobScheduler owns the periodic schedule.
                    jobFinished(params, false)
                } catch (t: Throwable) {
                    Log.w(TAG, "jobFinished failed: ${t.message}")
                }
            }
        }, "metrics-push").start()

        return true // Work is happening asynchronously
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // The system stopped the job (e.g. constraints no longer met). The worker thread
        // may still be finishing; do not clear isRunning here or a new run could overlap.
        Log.w(TAG, "Job stopped by system")
        return true // true = reschedule with backoff
    }
}
