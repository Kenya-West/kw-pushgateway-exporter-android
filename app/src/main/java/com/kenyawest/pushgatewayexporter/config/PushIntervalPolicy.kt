package com.kenyawest.pushgatewayexporter.config

/**
 * Single source of truth for the range of intervals [android.app.job.JobScheduler] accepts.
 *
 * Background: from Android 7.0 (API 24) on, `JobInfo.Builder.setPeriodic()` throws an
 * [IllegalArgumentException] for intervals shorter than 15 minutes. Before that the
 * minimum was one minute. Letting a shorter value reach the scheduler used to abort
 * `schedule()` (and, because it happened on the UI thread, crash the settings screen
 * after the previous job had already been cancelled) — i.e. the exporter silently
 * stopped pushing. Every reader/writer of the interval funnels through this object.
 *
 * This is intentionally pure Kotlin (no `android.os.Build` import) so it can be unit
 * tested on the JVM; callers pass [android.os.Build.VERSION.SDK_INT] explicitly.
 */
object PushIntervalPolicy {

    /** Shortest interval JobScheduler accepts before API 24. */
    const val MIN_MINUTES_PRE_N: Int = 1

    /** Shortest interval JobScheduler accepts on API 24+ (15 minutes). */
    const val MIN_MINUTES_N_PLUS: Int = 15

    /** Longest interval we expose / accept (JobScheduler caps a period at 24h). */
    const val MAX_MINUTES: Int = 24 * 60

    /** Intervals offered by the settings UI. */
    val OPTIONS: List<Int> = listOf(1, 5, 10, 15, 30, 60)

    /** Minimum interval in minutes for the given platform version. */
    fun minimumMinutes(sdkInt: Int): Int =
        if (sdkInt >= 24) MIN_MINUTES_N_PLUS else MIN_MINUTES_PRE_N

    /** Clamp [minutes] into the range the platform's JobScheduler accepts. */
    fun normalize(minutes: Int, sdkInt: Int): Int {
        val min = minimumMinutes(sdkInt)
        return minutes.coerceIn(min, MAX_MINUTES)
    }

    /** Interval in milliseconds, already clamped to the platform minimum. */
    fun intervalMillis(minutes: Int, sdkInt: Int): Long =
        normalize(minutes, sdkInt) * 60_000L

    /** UI options that are actually schedulable on this platform version. */
    fun optionsFor(sdkInt: Int): List<Int> {
        val min = minimumMinutes(sdkInt)
        return OPTIONS.filter { it >= min }
    }

    /** Number of whole runs expected in [durationMinutes] at [minutes] per run. */
    fun runsIn(durationMinutes: Int, minutes: Int, sdkInt: Int): Int {
        if (durationMinutes <= 0) return 0
        return (durationMinutes / normalize(minutes, sdkInt)).coerceAtLeast(1)
    }
}
