package com.kenyawest.pushgatewayexporter.ui.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.kenyawest.pushgatewayexporter.ui.screens.*

@Composable
fun AppNavigation() {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = "main") {
        composable("main") { MainScreen(navController) }
        composable("config") { ConfigScreen(navController) }
        composable("endpoints") { EndpointsScreen(navController) }
        composable("preview") { PreviewScreen(navController) }
        composable("catalog") { MetricCatalogScreen(navController) }
        composable("samples") { SamplesScreen(navController) }
        composable("reliability") { ReliabilityScreen(navController) }
        composable("reliability_test") { ReliabilityTestScreen(navController) }
        composable("diagnostics") { DiagnosticsScreen(navController) }
    }
}
