package com.helios.mobile.presentation.model

import androidx.compose.runtime.Immutable
import com.helios.mobile.domain.llm.LocalInferenceMetrics
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.llm.StorageAvailability

/**
 * Immutable UI state for local model storage, SHA-256 verification, and CPU runtime lifecycle.
 */
@Immutable
data class LocalModelUiState(
    val spec: LocalModelSpec = LocalModelCatalog.GEMMA_3_1B_IT_INT4,
    val status: LocalModelStatus = LocalModelStatus.Checking,
    val storageAvailability: StorageAvailability? = null,
    val expectedSha256Input: String = "",
    val validationError: String? = null,
    val runtimeState: LocalRuntimeState = LocalRuntimeState.Unloaded,
    val lastMetrics: LocalInferenceMetrics? = null,
) {
    val isBusy: Boolean
        get() = status is LocalModelStatus.Checking ||
            status is LocalModelStatus.Importing ||
            runtimeState is LocalRuntimeState.Loading

    val isModelLoadedInRuntime: Boolean
        get() = runtimeState is LocalRuntimeState.Ready || runtimeState is LocalRuntimeState.Loading
}
