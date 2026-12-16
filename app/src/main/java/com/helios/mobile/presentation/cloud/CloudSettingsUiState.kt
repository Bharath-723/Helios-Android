package com.helios.mobile.presentation.cloud

import androidx.compose.runtime.Immutable
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.cloud.CloudEndpointValidation
import com.helios.mobile.domain.cloud.CloudTokenStatus

/**
 * Immutable non-secret UI state for configuring the OpenAI-compatible cloud proxy.
 * Raw bearer token inputs are intentionally excluded from ViewModel state and SavedStateHandle.
 */
@Immutable
data class CloudSettingsUiState(
    val config: CloudEndpointConfig = CloudEndpointConfig(),
    val tokenStatus: CloudTokenStatus = CloudTokenStatus(),
    val allowDebugLoopbackHttp: Boolean = false,
    val validationError: String? = null,
    val statusMessage: String? = null,
) {
    val validation: CloudEndpointValidation
        get() = config.validateForExecution(allowDebugLoopbackHttp = allowDebugLoopbackHttp)

    val isReadyForInference: Boolean
        get() = validation is CloudEndpointValidation.Valid &&
            tokenStatus.isConfigured &&
            !tokenStatus.isExpired
}
