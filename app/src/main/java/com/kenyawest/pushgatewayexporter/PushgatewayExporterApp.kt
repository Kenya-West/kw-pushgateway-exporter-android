package com.kenyawest.pushgatewayexporter

import android.app.Application
import com.kenyawest.pushgatewayexporter.config.ConfigRepository
import com.kenyawest.pushgatewayexporter.push.PushRunner
import com.kenyawest.pushgatewayexporter.reliability.BootRecoveryCoordinator
import com.kenyawest.pushgatewayexporter.reliability.ForegroundServiceController
import com.kenyawest.pushgatewayexporter.reliability.ReliabilityLog
import com.kenyawest.pushgatewayexporter.reliability.ReliabilityManager
import com.kenyawest.pushgatewayexporter.reliability.ReliabilityPreferences
import com.kenyawest.pushgatewayexporter.reliability.ReliabilityTestRunner
import com.kenyawest.pushgatewayexporter.scheduler.SchedulerManager

class PushgatewayExporterApp : Application() {

    lateinit var configRepository: ConfigRepository
        private set

    lateinit var schedulerManager: SchedulerManager
        private set

    lateinit var reliabilityManager: ReliabilityManager
        private set

    lateinit var bootRecoveryCoordinator: BootRecoveryCoordinator
        private set

    /**
     * Shared "collect + push" implementation used by JobScheduler, the foreground
     * reliability service and the manual "Push now" action.
     */
    val pushRunner: PushRunner by lazy { PushRunner(this) }

    /**
     * Application-scoped so an ongoing self-test survives screen rotation and navigation
     * between reliability screens. The ViewModel observes its state flow.
     */
    lateinit var reliabilityTestRunner: ReliabilityTestRunner
        private set

    // Convenience delegates to reliability subsystem, already constructed inside ReliabilityManager.
    val reliabilityLog: ReliabilityLog get() = reliabilityManager.log
    val reliabilityPreferences: ReliabilityPreferences get() = reliabilityManager.preferences
    val foregroundServiceController: ForegroundServiceController get() = reliabilityManager.foregroundController

    override fun onCreate() {
        super.onCreate()
        instance = this
        configRepository = ConfigRepository(this)
        schedulerManager = SchedulerManager(this)
        reliabilityManager = ReliabilityManager.create(this)
        bootRecoveryCoordinator = BootRecoveryCoordinator(this)
        reliabilityTestRunner = ReliabilityTestRunner(this)

        // Reconcile scheduling with the persisted config. This is idempotent: when the
        // job is already registered with matching parameters it is left untouched, so
        // opening the app (or the process start performed to run the job) no longer
        // restarts the periodic timer every time.
        val config = configRepository.getConfig()
        // A process started by BootReceiver must honour "persist across reboot": with the
        // toggle off, a non-persisted job must not be silently re-created at boot. Jobs
        // survive ordinary process death, so an already-registered job is reconciled here
        // either way. MainActivity re-applies scheduling when the user opens the app.
        if (config.persistAcrossReboot || schedulerManager.isJobScheduled()) {
            schedulerManager.applyScheduling(config)
        }
        // A reboot-persistence self-test is expected to survive the reboot it is observing,
        // so the in-flight baseline is restored here (and an interrupted timed test is
        // closed out) before any screen reads the runner state.
        reliabilityTestRunner.restoreAfterProcessRestart()
        // Restart foreground service if the user had enabled reliability mode and the
        // process was killed / app was upgraded.
        if (reliabilityPreferences.isForegroundModeEnabled() && !foregroundServiceController.isRunning()) {
            foregroundServiceController.start()
        }
    }

    companion object {
        lateinit var instance: PushgatewayExporterApp
            private set
    }
}
