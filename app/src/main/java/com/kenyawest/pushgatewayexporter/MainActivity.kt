package com.kenyawest.pushgatewayexporter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.kenyawest.pushgatewayexporter.ui.navigation.AppNavigation
import com.kenyawest.pushgatewayexporter.ui.theme.PushgatewayExporterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // The user explicitly opened the app, so restore scheduling even when the job is
        // not persisted across reboots. Application.onCreate only does this at boot when
        // the toggle is on, to keep "Persist across reboot" meaningful.
        (application as? PushgatewayExporterApp)?.let { app ->
            app.schedulerManager.applyScheduling(app.configRepository.getConfig())
        }

        setContent {
            PushgatewayExporterTheme {
                AppNavigation()
            }
        }
    }
}
