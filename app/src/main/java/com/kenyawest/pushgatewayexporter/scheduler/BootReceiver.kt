package com.kenyawest.pushgatewayexporter.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.kenyawest.pushgatewayexporter.PushgatewayExporterApp

/**
 * Receives BOOT_COMPLETED to re-schedule the periodic push job and, when enabled,
 * restart the foreground reliability service. Also handles MY_PACKAGE_REPLACED because
 * an app update can drop JobScheduler registrations.
 *
 * The heavy lifting lives in [com.kenyawest.pushgatewayexporter.reliability.BootRecoveryCoordinator]
 * so that boot recovery and cold-start recovery share the same path.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        try {
            val app = context.applicationContext as? PushgatewayExporterApp ?: return
            Log.i(TAG, "${intent.action} received")
            app.bootRecoveryCoordinator.runAfterBoot()
        } catch (e: Exception) {
            Log.e(TAG, "Boot recovery failed", e)
        }
    }
}
