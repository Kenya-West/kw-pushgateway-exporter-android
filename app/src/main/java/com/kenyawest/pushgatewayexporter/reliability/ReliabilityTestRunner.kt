package com.kenyawest.pushgatewayexporter.reliability

import android.os.Build
import com.kenyawest.pushgatewayexporter.PushgatewayExporterApp
import com.kenyawest.pushgatewayexporter.config.AppConfig
import com.kenyawest.pushgatewayexporter.config.PushIntervalPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Framework to empirically test whether background execution survives screen-off / OEM
 * restrictions.
 *
 * Strategy: schedule the normal exporter job at the shortest interval the platform allows
 * for the duration of the test, then count how many push attempts actually happened
 * (persisted `push_attempts` counter) and compare them with the number of runs expected at
 * that interval. This is inherently *indirect* verification (see
 * [VerificationKind.INDIRECT]) — the user still has to leave the device alone.
 *
 * Important constraints:
 *  - The user's persisted configuration is never modified. The test interval is passed to
 *    [com.kenyawest.pushgatewayexporter.scheduler.SchedulerManager] as an in-memory
 *    override and normal scheduling is restored on completion *and* on cancellation.
 *  - `JobScheduler` only accepts intervals ≥15 minutes on Android 7.0+; the runner clamps
 *    the requested interval and lengthens the observation window accordingly.
 */
class ReliabilityTestRunner(
    private val app: PushgatewayExporterApp,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) {

    enum class Mode(val durationMinutes: Int, val intervalMinutes: Int) {
        SHORT(15, 1),
        LONG(60, 5),
        NETWORK_RECONNECT(10, 1),
        CHARGING(15, 1),
        REBOOT_PERSISTENCE(0, 15) // user-driven; we just snapshot state
    }

    enum class Outcome { PASSED, PARTIAL, FAILED, INCONCLUSIVE, RUNNING }

    data class State(
        val mode: Mode? = null,
        val running: Boolean = false,
        val startedMillis: Long = 0L,
        val expectedRuns: Int = 0,
        val observedRuns: Int = 0,
        val finishedMillis: Long = 0L,
        val outcome: Outcome = Outcome.INCONCLUSIVE,
        val notes: String = ""
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var currentJob: Job? = null

    /**
     * Configuration to restore when the test ends. Guarded because [finish] runs on a
     * background dispatcher while [cancel] comes from the UI thread.
     */
    @Volatile private var pendingRestore: AppConfig? = null

    /**
     * Invalidates an in-flight test coroutine when the user cancels or starts another
     * test, so a late `finish()` cannot overwrite the newer state.
     */
    @Volatile private var runToken = 0L

    /** Attempt counter captured at test start, used by [finishRebootTest]. */
    @Volatile private var attemptsAtTestStart = 0L

    @Synchronized
    fun start(mode: Mode) {
        cancel()
        val token = ++runToken

        val sdkInt = Build.VERSION.SDK_INT
        val effectiveInterval = PushIntervalPolicy.normalize(mode.intervalMinutes, sdkInt)
        // Never finish before the first scheduled run can happen.
        val durationMinutes = if (mode.durationMinutes > 0) {
            maxOf(mode.durationMinutes, effectiveInterval)
        } else 0
        val expected = when (mode) {
            Mode.REBOOT_PERSISTENCE -> 1
            else -> PushIntervalPolicy.runsIn(durationMinutes, effectiveInterval, sdkInt)
        }

        val originalConfig = app.configRepository.getConfig()
        pendingRestore = originalConfig

        val baseline = System.currentTimeMillis()
        val attemptsAtStart = app.configRepository.getPushAttemptsTotal()
        attemptsAtTestStart = attemptsAtStart
        // Persist the baseline: a reboot (REBOOT_PERSISTENCE) or a process kill destroys
        // this runner instance, and only the prefs survive to the next process start.
        app.reliabilityPreferences.saveRunningTest(
            ReliabilityPreferences.RunningTest(
                mode = mode.name,
                startedMillis = baseline,
                expectedRuns = expected,
                attemptsAtStart = attemptsAtStart
            )
        )

        _state.value = State(
            mode = mode,
            running = true,
            startedMillis = baseline,
            expectedRuns = expected,
            observedRuns = 0,
            outcome = Outcome.RUNNING,
            notes = buildNotes(mode, effectiveInterval, mode.intervalMinutes)
        )
        app.reliabilityLog.i(
            TAG,
            "Self-test started: mode=$mode, interval=${effectiveInterval}min, expected=$expected"
        )

        // Schedule at the test interval temporarily. Do NOT persist it: if the process is
        // killed mid-test, the saved config must still be the user's real one.
        val testConfig = originalConfig.copy(schedulingEnabled = true)
        val scheduled = app.schedulerManager.schedulePeriodicJob(testConfig, effectiveInterval)
        if (!scheduled) {
            finish(
                observed = 0,
                extraNote = "Could not schedule the test job; check endpoint configuration.",
                forcedInconclusive = true,
                token = token
            )
            return
        }

        currentJob = scope.launch {
            val durationMs = when (mode) {
                Mode.REBOOT_PERSISTENCE -> 24L * 60L * 60L * 1000L
                else -> durationMinutes * 60L * 1000L
            }
            val pollMs = 30_000L
            val deadline = baseline + durationMs
            while (System.currentTimeMillis() < deadline && _state.value.running &&
                runToken == token
            ) {
                delay(pollMs)
                if (runToken != token) return@launch
                val observed = observeRuns(attemptsAtStart, expected)
                _state.value = _state.value.copy(observedRuns = observed)
            }
            if (runToken != token) return@launch
            val observed = observeRuns(attemptsAtStart, expected)
            finish(observed, token = token)
        }
    }

    /** Stop early without recording a pass, restoring the user's normal schedule. */
    @Synchronized
    fun cancel() {
        runToken++
        currentJob?.cancel()
        currentJob = null

        val s = _state.value
        if (s.running) {
            _state.value = s.copy(
                running = false,
                outcome = Outcome.INCONCLUSIVE,
                notes = "Cancelled by user"
            )
            app.reliabilityLog.i(TAG, "Self-test cancelled by user")
        }
        app.reliabilityPreferences.clearRunningTest()
        restoreScheduling()
    }

    /**
     * Reboot mode has no fixed duration; the user triggers the check after rebooting.
     * Evaluates whether the periodic job survived and whether a push happened since the
     * test started, then restores normal scheduling.
     */
    @Synchronized
    fun finishRebootTest() {
        val s = _state.value
        if (!s.running || s.mode != Mode.REBOOT_PERSISTENCE) return
        currentJob?.cancel()
        currentJob = null
        // [finish] already reports whether the job survived and how many pushes were seen;
        // adding a second copy of that sentence here would only duplicate the note.
        finish(observeRuns(attemptsAtTestStart, s.expectedRuns), token = runToken)
    }

    /**
     * Rebuild the self-test state after the process was (re)started — which is normal
     * mid-test for [Mode.REBOOT_PERSISTENCE], because the reboot is what the test observes.
     *
     * Called once from [com.kenyawest.pushgatewayexporter.PushgatewayExporterApp.onCreate]:
     *  - an expired baseline is dropped;
     *  - a timed test that lost its coroutine is recorded as interrupted (otherwise the UI
     *    would stay stuck on "running" and never restore the user's schedule);
     *  - the reboot test is restored as running so "I've rebooted — check now" works.
     */
    @Synchronized
    fun restoreAfterProcessRestart() {
        val persisted = app.reliabilityPreferences.runningTest() ?: return
        val mode = Mode.entries.firstOrNull { it.name == persisted.mode }
        val observed = observeRuns(persisted.attemptsAtStart, persisted.expectedRuns)

        if (mode == null || persisted.isExpired()) {
            app.reliabilityPreferences.clearRunningTest()
            app.schedulerManager.applyScheduling(app.configRepository.getConfig())
            app.reliabilityLog.w(TAG, "Discarded stale self-test baseline (mode=${persisted.mode})")
            return
        }

        if (mode != Mode.REBOOT_PERSISTENCE) {
            val now = System.currentTimeMillis()
            val notes = "Test interrupted — the app process was restarted before it finished. " +
                "Observed $observed of ${persisted.expectedRuns} expected runs."
            app.reliabilityPreferences.clearRunningTest()
            app.reliabilityPreferences.saveSelfTest(
                ReliabilityPreferences.SelfTestSnapshot(
                    mode = mode.name,
                    startedMillis = persisted.startedMillis,
                    finishedMillis = now,
                    expectedRuns = persisted.expectedRuns,
                    observedRuns = observed,
                    outcome = Outcome.INCONCLUSIVE.name,
                    notes = notes
                )
            )
            _state.value = State(
                mode = mode,
                running = false,
                startedMillis = persisted.startedMillis,
                expectedRuns = persisted.expectedRuns,
                observedRuns = observed,
                finishedMillis = now,
                outcome = Outcome.INCONCLUSIVE,
                notes = notes
            )
            app.schedulerManager.applyScheduling(app.configRepository.getConfig())
            app.reliabilityLog.w(TAG, "Self-test interrupted by a process restart; recorded as inconclusive")
            return
        }

        attemptsAtTestStart = persisted.attemptsAtStart
        // A restored test still needs to restore the user's schedule when it is finished.
        pendingRestore = app.configRepository.getConfig()
        _state.value = State(
            mode = mode,
            running = true,
            startedMillis = persisted.startedMillis,
            expectedRuns = persisted.expectedRuns,
            observedRuns = observed,
            outcome = Outcome.RUNNING,
            notes = "Reboot detected — tap \"I've rebooted — check now\" once you are back."
        )
        app.reliabilityLog.i(TAG, "Reboot-persistence self-test restored after process restart")
    }

    private fun buildNotes(mode: Mode, effectiveInterval: Int, requestedInterval: Int): String {
        val base = when (mode) {
            Mode.SHORT -> "Lock the screen and leave the device idle for ~15 min."
            Mode.LONG -> "Lock the screen and leave the device idle for ~1 hour."
            Mode.NETWORK_RECONNECT -> "Toggle airplane mode once during the test."
            Mode.CHARGING -> "Start the test while charging; unplug after 5 min."
            Mode.REBOOT_PERSISTENCE -> "Reboot the device, wait a few minutes, then return."
        }
        return if (effectiveInterval > requestedInterval) {
            val runs = PushIntervalPolicy.runsIn(
                mode.durationMinutes,
                effectiveInterval,
                Build.VERSION.SDK_INT
            )
            val expectedText = if (runs == 1) "1 push is" else "$runs pushes are"
            "$base Android's JobScheduler enforces a ${effectiveInterval}-minute minimum " +
                "interval, so only $expectedText expected."
        } else {
            base
        }
    }

    /**
     * Number of pushes attempted since the test started, capped at [expected] so duplicate
     * cycles from foreground mode cannot inflate the result.
     */
    private fun observeRuns(attemptsAtStart: Long, expected: Int): Int {
        val delta = app.configRepository.getPushAttemptsTotal() - attemptsAtStart
        return delta.toInt().coerceIn(0, maxOf(expected, 1))
    }

    @Synchronized
    private fun finish(
        observed: Int,
        extraNote: String? = null,
        forcedInconclusive: Boolean = false,
        token: Long
    ) {
        if (token != runToken) return
        val s = _state.value
        val jobScheduled = app.schedulerManager.isJobScheduled()
        val outcome = when {
            forcedInconclusive -> Outcome.INCONCLUSIVE
            // After a reboot, either surviving registration or an actual push proves the
            // exporter kept running; a registered job alone can be explained by this very
            // process start, hence the push check.
            s.mode == Mode.REBOOT_PERSISTENCE ->
                if (jobScheduled || observed >= 1) Outcome.PASSED else Outcome.FAILED
            s.mode == null -> Outcome.INCONCLUSIVE
            s.expectedRuns == 0 -> Outcome.INCONCLUSIVE
            observed >= s.expectedRuns -> Outcome.PASSED
            observed >= (s.expectedRuns * 0.5).toInt() -> Outcome.PARTIAL
            else -> Outcome.FAILED
        }

        val notes = buildString {
            append("Observed $observed of ${s.expectedRuns} expected runs. ")
            append("OEM=${app.reliabilityManager.oemProfile.displayName}.")
            if (s.mode == Mode.REBOOT_PERSISTENCE) {
                append(if (jobScheduled) " Job still registered after reboot." else " Job missing after reboot.")
            }
            if (!extraNote.isNullOrBlank()) append(" $extraNote")
        }

        val finished = System.currentTimeMillis()
        // The in-flight baseline is only valid while this instance is running.
        app.reliabilityPreferences.clearRunningTest()
        _state.value = s.copy(
            running = false,
            observedRuns = observed,
            finishedMillis = finished,
            outcome = outcome,
            notes = notes
        )
        app.reliabilityPreferences.saveSelfTest(
            ReliabilityPreferences.SelfTestSnapshot(
                mode = s.mode?.name ?: "UNKNOWN",
                startedMillis = s.startedMillis,
                finishedMillis = finished,
                expectedRuns = s.expectedRuns,
                observedRuns = observed,
                outcome = outcome.name,
                notes = notes
            )
        )
        app.reliabilityLog.i(TAG, "Self-test finished: $outcome ($notes)")
        restoreScheduling()
    }

    /** Re-apply the user's persisted configuration (interval, constraints, on/off). */
    @Synchronized
    private fun restoreScheduling() {
        val config = pendingRestore ?: return
        pendingRestore = null
        app.schedulerManager.applyScheduling(config)
        app.reliabilityLog.i(TAG, "Self-test: restored normal scheduling")
    }

    companion object {
        private const val TAG = "SelfTest"
    }
}
