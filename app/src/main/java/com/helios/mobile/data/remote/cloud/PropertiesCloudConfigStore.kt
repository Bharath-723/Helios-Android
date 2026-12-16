package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import java.io.File
import java.util.Properties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists only non-secret cloud proxy settings (`baseUrl`, `modelId`, policy flags, timeouts,
 * and non-secret auth mode) in an app-private UTF-8 [Properties] file.
 *
 * Bearer tokens and provider secrets are never accepted or written here.
 */
class PropertiesCloudConfigStore(
    private val configFile: File,
) : CloudConfigStore {

    private val lock = Any()
    private val _config = MutableStateFlow(readPersistedConfig())
    override val config: StateFlow<CloudEndpointConfig> = _config.asStateFlow()

    override fun currentConfig(): CloudEndpointConfig = _config.value

    override fun updateConfig(
        transform: (CloudEndpointConfig) -> CloudEndpointConfig,
    ): CloudEndpointConfig = synchronized(lock) {
        val updated = transform(_config.value)
        writePersistedConfig(updated)
        _config.value = updated
        updated
    }

    override fun reset(): CloudEndpointConfig = synchronized(lock) {
        val defaultConfig = CloudEndpointConfig()
        if (configFile.exists()) {
            configFile.delete()
        }
        _config.value = defaultConfig
        defaultConfig
    }

    private fun readPersistedConfig(): CloudEndpointConfig {
        if (!configFile.isFile) {
            return CloudEndpointConfig()
        }
        val properties = Properties()
        return runCatching {
            configFile.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                properties.load(reader)
            }
            val authConfig = when (properties.getProperty(KEY_AUTH_MODE)) {
                AUTH_MODE_BEARER_SESSION -> CloudAuthConfig.BearerSessionAuth()
                else -> CloudAuthConfig.Unconfigured
            }
            val connectTimeout = properties.getProperty(KEY_CONNECT_TIMEOUT_MS)
                ?.toLongOrNull()
                ?.takeIf { it in CloudEndpointConfig.MIN_TIMEOUT_MS..CloudEndpointConfig.MAX_TIMEOUT_MS }
                ?: CloudEndpointConfig.DEFAULT_CONNECT_TIMEOUT_MS
            val idleTimeout = properties.getProperty(KEY_STREAM_IDLE_TIMEOUT_MS)
                ?.toLongOrNull()
                ?.takeIf { it in CloudEndpointConfig.MIN_TIMEOUT_MS..CloudEndpointConfig.MAX_TIMEOUT_MS }
                ?: CloudEndpointConfig.DEFAULT_STREAM_IDLE_TIMEOUT_MS

            CloudEndpointConfig(
                baseUrl = properties.getProperty(KEY_BASE_URL).orEmpty(),
                modelId = properties.getProperty(KEY_MODEL_ID).orEmpty(),
                enabled = properties.getProperty(KEY_ENABLED)?.toBooleanStrictOrNull() ?: false,
                allowCloudProcessing = properties.getProperty(KEY_ALLOW_CLOUD_PROCESSING)
                    ?.toBooleanStrictOrNull() ?: false,
                allowUnclassifiedInCloud = properties.getProperty(KEY_ALLOW_UNCLASSIFIED_IN_CLOUD)
                    ?.toBooleanStrictOrNull() ?: false,
                connectTimeoutMs = connectTimeout,
                streamIdleTimeoutMs = idleTimeout,
                authConfig = authConfig,
            )
        }.getOrDefault(CloudEndpointConfig())
    }

    private fun writePersistedConfig(config: CloudEndpointConfig) {
        val parentDir = configFile.parentFile
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs()
        }

        val authMode = when (config.authConfig) {
            CloudAuthConfig.Unconfigured -> AUTH_MODE_UNCONFIGURED
            is CloudAuthConfig.BearerSessionAuth -> AUTH_MODE_BEARER_SESSION
        }

        val properties = Properties().apply {
            setProperty(KEY_BASE_URL, config.baseUrl)
            setProperty(KEY_MODEL_ID, config.modelId)
            setProperty(KEY_ENABLED, config.enabled.toString())
            setProperty(KEY_ALLOW_CLOUD_PROCESSING, config.allowCloudProcessing.toString())
            setProperty(KEY_ALLOW_UNCLASSIFIED_IN_CLOUD, config.allowUnclassifiedInCloud.toString())
            setProperty(KEY_CONNECT_TIMEOUT_MS, config.connectTimeoutMs.toString())
            setProperty(KEY_STREAM_IDLE_TIMEOUT_MS, config.streamIdleTimeoutMs.toString())
            setProperty(KEY_AUTH_MODE, authMode)
        }

        val tempFile = File(parentDir ?: configFile.absoluteFile.parentFile, "${configFile.name}.tmp")
        try {
            tempFile.outputStream().bufferedWriter(Charsets.UTF_8).use { writer ->
                properties.store(writer, "HELIOS non-secret cloud proxy settings")
            }
            if (configFile.exists() && !configFile.delete()) {
                tempFile.copyTo(configFile, overwrite = true)
            } else if (!tempFile.renameTo(configFile)) {
                tempFile.copyTo(configFile, overwrite = true)
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private companion object {
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL_ID = "model_id"
        const val KEY_ENABLED = "enabled"
        const val KEY_ALLOW_CLOUD_PROCESSING = "allow_cloud_processing"
        const val KEY_ALLOW_UNCLASSIFIED_IN_CLOUD = "allow_unclassified_in_cloud"
        const val KEY_CONNECT_TIMEOUT_MS = "connect_timeout_ms"
        const val KEY_STREAM_IDLE_TIMEOUT_MS = "stream_idle_timeout_ms"
        const val KEY_AUTH_MODE = "auth_mode"

        const val AUTH_MODE_UNCONFIGURED = "unconfigured"
        const val AUTH_MODE_BEARER_SESSION = "bearer_session"
    }
}
