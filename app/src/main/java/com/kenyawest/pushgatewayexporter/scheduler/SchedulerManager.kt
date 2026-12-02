package com.kenyawest.pushgatewayexporter.scheduler

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.kenyawest.pushgatewayexporter.config.AppConfig
import com.kenyawest.pushgatewayexporter.config.PushIntervalPolicy

/**
 * Manages scheduling of the periodic metrics push job via JobScheduler (API 21+).
 *
 * Two rules keep this class from silently dropping pushes:
 *  1. [PushIntervalPolicy] clamps the interval to the platform minimum. Passing a value
 *     below `JobInfo`'s minimum makes `setPeriodic()` throw on API 24+, which in earlier
 *     versions aborted scheduling *after* the old job had been cancelled.
 *  2. Scheduling is idempotent. `JobScheduler.schedule()` replaces an existing job with
 *     the same id, which restarts its period timer — and `Application.onCreate` calls
 *     this on every process start, including the start performed to run the job itself.
 *     Re-scheduling an unchanged job therefore used to push the next run a full interval
 *     into the future every time the app was opened. If the pending job already matches
 *     the desired configuration we leave it alone.
 */
class SchedulerManager(private val context: Context) {

    companion object {
        private const val TAG = "SchedulerManager"
        const val JOB_ID = 1001
    }

    private val jobScheduler: JobScheduler
        get() = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    /**
     * Schedule (or reconcile) the periodic push job.
     *
     * Unlike the previous implementation this never cancels first: [JobScheduler.schedule]
     * atomically replaces a job with the same id, so a failure while building the new job
     * cannot leave the app with no job at all.
     *
     * @param intervalMinutesOverride used by the reliability self-test to run temporarily
     *   at a different interval without persisting it. Still clamped to the platform minimum.
     * @return true when a matching job is registered (or already was).
     */
    fun schedulePeriodicJob(config: AppConfig, intervalMinutesOverride: Int? = null): Boolean {
        val intervalMinutes = PushIntervalPolicy.normalize(
            intervalMinutesOverride ?: config.pushIntervalMinutes,
            Build.VERSION.SDK_INT
        )

        return try {
            val desired = buildJobInfo(config, intervalMinutes)
            val existing = pendingJob()

            if (existing != null && sameSchedule(existing, desired)) {
                Log.i(TAG, "Periodic job already scheduled with matching config; leaving as is")
                return true
            }

            val result = jobScheduler.schedule(desired)
            if (result == JobScheduler.RESULT_SUCCESS) {
                Log.i(
                    TAG,
                    "Periodic job scheduled: interval=${intervalMinutes}min, " +
                        "unmetered=${config.requireUnmeteredNetwork}, " +
                        "charging=${config.requireCharging}, " +
                        "persisted=${config.persistAcrossReboot}"
                )
                true
            } else {
                Log.e(TAG, "JobScheduler rejected periodic job (result=$result)")
                false
            }
        } catch (t: Throwable) {
            // Includes IllegalArgumentException from setPeriodic / setPersisted and
            // SecurityException when a required permission is missing.
            Log.e(TAG, "Failed to schedule periodic job", t)
            false
        }
    }

    /**
     * Bring the registered job in line with [config]: schedule when periodic pushes are
     * enabled and the endpoint is configured, cancel otherwise.
     *
     * @return true when the resulting state matches [config].
     */
    fun applyScheduling(config: AppConfig): Boolean {
        if (!config.schedulingEnabled || !config.isConfigured) {
            cancelJob()
            return true
        }
        return schedulePeriodicJob(config)
    }

    private fun buildJobInfo(config: AppConfig, intervalMinutes: Int): JobInfo {
        val componentName = ComponentName(context, MetricsJobService::class.java)
        val intervalMs = intervalMinutes.toLong() * 60_000L

        val builder = JobInfo.Builder(JOB_ID, componentName)
            .setPeriodic(intervalMs)
            .setPersisted(config.persistAcrossReboot)
            .setRequiredNetworkType(
                if (config.requireUnmeteredNetwork) JobInfo.NETWORK_TYPE_UNMETERED
                else JobInfo.NETWORK_TYPE_ANY
            )

        if (config.requireCharging) {
            builder.setRequiresCharging(true)
        }

        return builder.build()
    }

    /** Compare the scheduling-relevant fields, ignoring extras the platform may add. */
    private fun sameSchedule(existing: JobInfo, desired: JobInfo): Boolean {
        return existing.id == desired.id &&
            existing.service == desired.service &&
            existing.intervalMillis == desired.intervalMillis &&
            existing.networkType == desired.networkType &&
            existing.isRequireCharging == desired.isRequireCharging &&
            existing.isPersisted == desired.isPersisted
    }

    private fun pendingJob(): JobInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                jobScheduler.getPendingJob(JOB_ID)
            } else {
                @Suppress("DEPRECATION")
                jobScheduler.allPendingJobs.firstOrNull { it.id == JOB_ID }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not query pending jobs: ${t.message}")
            null
        }
    }

    /** Cancel the periodic push job. */
    fun cancelJob() {
        try {
            jobScheduler.cancel(JOB_ID)
            Log.i(TAG, "Periodic job cancelled")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to cancel periodic job: ${t.message}")
        }
    }

    /** Check if the job is currently registered with the system. */
    fun isJobScheduled(): Boolean = pendingJob() != null
}
