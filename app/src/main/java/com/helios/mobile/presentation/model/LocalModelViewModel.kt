package com.helios.mobile.presentation.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalInferenceMetrics
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeController
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.llm.Sha256Checksum
import com.helios.mobile.domain.llm.Sha256Input
import com.helios.mobile.domain.llm.StorageAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates local `.litertlm` model storage management, SHA-256 verification, and
 * explicit loading/unloading of the CPU LiteRT-LM runtime without blocking the main thread.
 */
class LocalModelViewModel(
    private val repository: LocalModelRepository,
    private val runtimeController: LocalRuntimeController? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _storageAvailability = MutableStateFlow<StorageAvailability?>(null)
    private val _expectedSha256Input = MutableStateFlow("")
    private val _validationError = MutableStateFlow<String?>(null)
    private val fallbackRuntimeState = MutableStateFlow<LocalRuntimeState>(LocalRuntimeState.Unloaded)
    private val fallbackMetrics = MutableStateFlow<LocalInferenceMetrics?>(null)
    private var activeImportJob: Job? = null
    private var activeRuntimeJob: Job? = null

    private val storageAndInputFlow = combine(
        repository.status,
        _storageAvailability,
        _expectedSha256Input,
        _validationError,
    ) { status, storage, shaInput, validationError ->
        StorageSlice(status, storage, shaInput, validationError)
    }

    val uiState: StateFlow<LocalModelUiState> = combine(
        storageAndInputFlow,
        runtimeController?.runtimeState ?: fallbackRuntimeState,
        runtimeController?.lastMetrics ?: fallbackMetrics,
    ) { slice, runtimeState, lastMetrics ->
        LocalModelUiState(
            spec = repository.spec,
            status = slice.status,
            storageAvailability = slice.storageAvailability,
            expectedSha256Input = slice.expectedSha256Input,
            validationError = slice.validationError,
            runtimeState = runtimeState,
            lastMetrics = lastMetrics,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L),
        initialValue = LocalModelUiState(spec = repository.spec),
    )

    init {
        refresh()
    }

    fun updateExpectedSha256(rawInput: String) {
        _expectedSha256Input.value = rawInput
        _validationError.value = null
    }

    fun refreshStorage() {
        viewModelScope.launch {
            refreshStorageAvailability()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            refreshStorageAvailability()
            repository.refreshStatus()
            refreshStorageAvailability()
        }
    }

    fun importFromUri(uriString: String): Boolean {
        if (activeImportJob?.isActive == true ||
            repository.status.value is LocalModelStatus.Checking ||
            runtimeController?.isModelInUse() == true
        ) {
            return false
        }

        val expectedSha256 = when (val parsed = Sha256Checksum.parseOptional(_expectedSha256Input.value)) {
            Sha256Input.NotProvided -> null
            is Sha256Input.Valid -> parsed.normalizedHex
            is Sha256Input.Invalid -> {
                _validationError.value = parsed.reason
                return false
            }
        }
        _validationError.value = null

        activeImportJob = viewModelScope.launch {
            try {
                repository.importFromUri(
                    uriString = uriString,
                    expectedSha256 = expectedSha256,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } finally {
                refreshStorageAvailability()
            }
        }
        return true
    }

    fun cancelImport() {
        activeImportJob?.cancel()
    }

    fun verifyInstalledModel(): Boolean {
        if (activeImportJob?.isActive == true || repository.status.value is LocalModelStatus.Checking) {
            return false
        }

        val expectedSha256 = when (val parsed = Sha256Checksum.parseOptional(_expectedSha256Input.value)) {
            Sha256Input.NotProvided -> null
            is Sha256Input.Valid -> parsed.normalizedHex
            is Sha256Input.Invalid -> {
                _validationError.value = parsed.reason
                return false
            }
        }
        _validationError.value = null

        activeImportJob = viewModelScope.launch {
            try {
                repository.verifyInstalledModel(expectedSha256 = expectedSha256)
            } catch (cancel: CancellationException) {
                throw cancel
            } finally {
                refreshStorageAvailability()
            }
        }
        return true
    }

    fun removeInstalledModel() {
        if (activeImportJob?.isActive == true || runtimeController?.isModelInUse() == true) {
            return
        }
        viewModelScope.launch {
            _validationError.value = null
            repository.removeInstalledModel()
            refreshStorageAvailability()
        }
    }

    fun dismissFailure() {
        viewModelScope.launch {
            repository.clearFailure()
            refreshStorageAvailability()
        }
    }

    fun loadModel(backend: LocalExecutionBackend): Boolean {
        val controller = runtimeController ?: return false
        if (activeImportJob?.isActive == true ||
            activeRuntimeJob?.isActive == true ||
            repository.status.value !is LocalModelStatus.Ready
        ) {
            return false
        }
        val currentReady = controller.runtimeState.value as? LocalRuntimeState.Ready
        if (currentReady?.backend == backend) {
            return false
        }
        activeRuntimeJob = viewModelScope.launch {
            controller.loadModel(backend)
        }
        return true
    }

    fun loadCpuModel(): Boolean = loadModel(LocalExecutionBackend.CPU)

    fun loadGpuModelExperimental(): Boolean = loadModel(LocalExecutionBackend.GPU)

    fun unloadModel() {
        val controller = runtimeController ?: return
        activeRuntimeJob?.cancel()
        viewModelScope.launch {
            controller.unloadModel()
        }
    }

    private suspend fun refreshStorageAvailability() {
        _storageAvailability.value = withContext(ioDispatcher) {
            repository.getStorageAvailability()
        }
    }

    private data class StorageSlice(
        val status: LocalModelStatus,
        val storageAvailability: StorageAvailability?,
        val expectedSha256Input: String,
        val validationError: String?,
    )

    companion object {
        fun provideFactory(
            repository: LocalModelRepository,
            runtimeController: LocalRuntimeController? = null,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    LocalModelViewModel(
                        repository = repository,
                        runtimeController = runtimeController,
                    )
                }
            }
    }
}
