package com.kenyawest.pushgatewayexporter.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.kenyawest.pushgatewayexporter.PushgatewayExporterApp
import com.kenyawest.pushgatewayexporter.config.AppConfig
import com.kenyawest.pushgatewayexporter.config.EndpointProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

class ConfigViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as PushgatewayExporterApp
    private val _config = MutableStateFlow(AppConfig())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _saveMessage = MutableStateFlow<String?>(null)
    val saveMessage: StateFlow<String?> = _saveMessage.asStateFlow()

    private val _endpoints = MutableStateFlow<List<EndpointProfile>>(emptyList())
    val endpoints: StateFlow<List<EndpointProfile>> = _endpoints.asStateFlow()

    private val _activeEndpointId = MutableStateFlow<String?>(null)
    val activeEndpointId: StateFlow<String?> = _activeEndpointId.asStateFlow()

    init {
        loadConfig()
    }

    fun loadConfig() {
        _endpoints.value = app.configRepository.getEndpoints()
        _activeEndpointId.value = app.configRepository.getActiveEndpointId()
        // getConfig() reads connection fields that are kept in sync with the active endpoint.
        _config.value = app.configRepository.getConfig()
    }

    fun setActiveEndpoint(id: String) {
        app.configRepository.setActiveEndpointId(id)
        app.schedulerManager.applyScheduling(app.configRepository.getConfig())
        loadConfig()
        _saveMessage.value = "Active endpoint updated"
    }

    fun updateConfig(transform: (AppConfig) -> AppConfig) {
        _config.value = transform(_config.value)
    }

    fun saveConfig() {
        val cfg = _config.value

        // Validate URL
        if (cfg.pushgatewayUrl.isNotBlank()) {
            if (!cfg.pushgatewayUrl.startsWith("http://") && !cfg.pushgatewayUrl.startsWith("https://")) {
                _saveMessage.value = "URL must start with http:// or https://"
                return
            }
        }

        app.configRepository.saveConfig(cfg)
        // Reflect the normalized interval back into the form.
        val saved = app.configRepository.getConfig()
        _config.value = saved

        val scheduled = app.schedulerManager.applyScheduling(saved)
        _saveMessage.value = when {
            !scheduled ->
                "Configuration saved, but scheduling failed — see Diagnostics"
            saved.schedulingEnabled && !saved.isConfigured ->
                "Configuration saved. Set a Pushgateway URL to start pushing."
            else -> "Configuration saved"
        }
    }

    fun clearSaveMessage() {
        _saveMessage.value = null
    }

    /** Stages a freshly-generated random instance ID; takes effect on [saveConfig]. */
    fun regenerateInstanceId() {
        updateConfig { c -> c.copy(instanceId = UUID.randomUUID().toString()) }
    }
}
