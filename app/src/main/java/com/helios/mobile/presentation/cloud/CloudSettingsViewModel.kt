package com.helios.mobile.presentation.cloud

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.cloud.CloudEndpointValidation
import com.helios.mobile.domain.cloud.CloudSessionTokenManager
import com.helios.mobile.domain.cloud.CloudTokenStatus
import com.helios.mobile.domain.profile.ProfileResult
import com.helios.mobile.domain.profile.UserProfileRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates non-secret cloud proxy settings persistence via [CloudConfigStore] and volatile
 * in-memory bearer token management via [CloudSessionTokenManager].
 */
class CloudSettingsViewModel(
    private val configStore: CloudConfigStore,
    private val tokenManager: CloudSessionTokenManager,
    private val allowDebugLoopbackHttp: Boolean = false,
    private val userProfileRepository: UserProfileRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : ViewModel() {

    private val _validationError = MutableStateFlow<String?>(null)
    private val _statusMessage = MutableStateFlow<String?>(null)

    val uiState: StateFlow<CloudSettingsUiState> = combine(
        configStore.config,
        tokenManager.tokenStatus,
        _validationError,
        _statusMessage,
    ) { config, tokenStatus, validationError, statusMessage ->
        CloudSettingsUiState(
            config = config,
            tokenStatus = tokenStatus,
            allowDebugLoopbackHttp = allowDebugLoopbackHttp,
            validationError = validationError,
            statusMessage = statusMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L),
        initialValue = CloudSettingsUiState(
            config = configStore.currentConfig(),
            tokenStatus = tokenManager.currentStatus(),
            allowDebugLoopbackHttp = allowDebugLoopbackHttp,
        ),
    )

    fun refreshTokenStatus(): CloudTokenStatus = tokenManager.currentStatus()

    /**
     * Validates non-secret settings and stores any newly provided bearer token exclusively in
     * process memory without caching raw token text in ViewModel state, disk files, or logs.
     */
    fun saveSettings(
        baseUrlInput: String,
        modelIdInput: String,
        enabled: Boolean,
        allowCloudProcessing: Boolean,
        allowUnclassifiedInCloud: Boolean,
        connectTimeoutMsInput: String,
        streamIdleTimeoutMsInput: String,
        rawSessionToken: String,
        tokenTtlMinutesInput: String = "",
    ): Boolean {
        _validationError.value = null
        _statusMessage.value = null

        val connectTimeoutMs = parseTimeoutMs(
            raw = connectTimeoutMsInput,
            label = "Connection timeout",
        ) ?: return false

        val idleTimeoutMs = parseTimeoutMs(
            raw = streamIdleTimeoutMsInput,
            label = "Stream idle timeout",
        ) ?: return false

        val trimmedToken = rawSessionToken.trim()
        val expiresAtMs = if (trimmedToken.isNotEmpty() && tokenTtlMinutesInput.isNotBlank()) {
            val ttlMinutes = tokenTtlMinutesInput.trim().toLongOrNull()
            if (ttlMinutes == null || ttlMinutes !in 1L..MAX_TOKEN_TTL_MINUTES) {
                _validationError.value =
                    "Token TTL must be between 1 and $MAX_TOKEN_TTL_MINUTES minutes."
                return false
            }
            clockMs() + ttlMinutes * 60_000L
        } else {
            null
        }

        val tokenConfiguredAfterUpdate =
            trimmedToken.isNotEmpty() || tokenManager.currentStatus().hasActiveToken

        val authConfig = if (tokenConfiguredAfterUpdate || enabled) {
            CloudAuthConfig.BearerSessionAuth()
        } else {
            CloudAuthConfig.Unconfigured
        }

        val current = configStore.currentConfig()
        val candidateConfig = current.copy(
            baseUrl = baseUrlInput.trim(),
            modelId = modelIdInput.trim(),
            enabled = enabled,
            allowCloudProcessing = allowCloudProcessing,
            allowUnclassifiedInCloud = allowUnclassifiedInCloud,
            connectTimeoutMs = connectTimeoutMs,
            streamIdleTimeoutMs = idleTimeoutMs,
            authConfig = authConfig,
        )

        if (enabled && allowCloudProcessing) {
            val validation = candidateConfig.validateForExecution(allowDebugLoopbackHttp)
            if (validation is CloudEndpointValidation.Invalid) {
                _validationError.value = validation.reason
                return false
            }
        }

        if (trimmedToken.isNotEmpty()) {
            tokenManager.setSessionToken(trimmedToken, expiresAtEpochMs = expiresAtMs)
        }

        viewModelScope.launch {
            withContext(ioDispatcher) {
                configStore.updateConfig { candidateConfig }
            }
            userProfileRepository?.let { profileRepo ->
                val syncResult = profileRepo.saveCloudPreferences(
                    cloudEnabled = candidateConfig.enabled,
                    allowCloudProcessing = candidateConfig.allowCloudProcessing,
                    allowUnclassifiedInCloud = candidateConfig.allowUnclassifiedInCloud,
                    preferredCloudModelId = candidateConfig.modelId,
                )
                if (syncResult is ProfileResult.Success) {
                    _statusMessage.value = if (trimmedToken.isNotEmpty()) {
                        "Cloud settings saved locally and synced to Firestore."
                    } else {
                        "Cloud settings saved locally and preferences synced to Firestore."
                    }
                }
            }
        }
        _statusMessage.value = if (trimmedToken.isNotEmpty()) {
            "Cloud settings saved. Short-lived token loaded in RAM only."
        } else {
            "Non-secret cloud settings saved."
        }
        return true
    }

    fun clearSessionToken() {
        _validationError.value = null
        tokenManager.clearSessionToken()
        _statusMessage.value = "In-memory session token cleared."
    }

    fun resetSettings() {
        _validationError.value = null
        tokenManager.clearSessionToken()
        viewModelScope.launch {
            withContext(ioDispatcher) {
                configStore.reset()
            }
        }
        _statusMessage.value = "Cloud proxy settings reset and session token cleared."
    }

    fun clearMessages() {
        _validationError.value = null
        _statusMessage.value = null
    }

    private fun parseTimeoutMs(raw: String, label: String): Long? {
        val parsed = raw.trim().toLongOrNull()
        if (parsed == null || parsed !in CloudEndpointConfig.MIN_TIMEOUT_MS..CloudEndpointConfig.MAX_TIMEOUT_MS) {
            _validationError.value =
                "$label must be between ${CloudEndpointConfig.MIN_TIMEOUT_MS} and ${CloudEndpointConfig.MAX_TIMEOUT_MS} ms."
            return null
        }
        return parsed
    }

    companion object {
        private const val MAX_TOKEN_TTL_MINUTES = 1_440L

        fun provideFactory(
            configStore: CloudConfigStore,
            tokenManager: CloudSessionTokenManager,
            allowDebugLoopbackHttp: Boolean,
            userProfileRepository: UserProfileRepository? = null,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                CloudSettingsViewModel(
                    configStore = configStore,
                    tokenManager = tokenManager,
                    allowDebugLoopbackHttp = allowDebugLoopbackHttp,
                    userProfileRepository = userProfileRepository,
                )
            }
        }
    }
}
