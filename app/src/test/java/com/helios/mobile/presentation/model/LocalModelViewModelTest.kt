package com.helios.mobile.presentation.model

import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.InstalledLocalModel
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalInferenceMetrics
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeController
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.llm.ModelImportResult
import com.helios.mobile.domain.llm.StorageAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `init loads storage availability and initial repository state`() = runTest(testDispatcher) {
        val fakeRepo = FakeLocalModelRepository()
        val viewModel = LocalModelViewModel(fakeRepo, ioDispatcher = testDispatcher)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        val state = viewModel.uiState.value
        assertEquals(LocalModelStatus.NotInstalled(), state.status)
        assertNotNull(state.storageAvailability)
        assertTrue(state.storageAvailability!!.hasSufficientSpace)

        collectJob.cancel()
    }

    @Test
    fun `importFromUri rejects malformed SHA-256 input synchronously`() = runTest(testDispatcher) {
        val fakeRepo = FakeLocalModelRepository()
        val viewModel = LocalModelViewModel(fakeRepo, ioDispatcher = testDispatcher)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        viewModel.updateExpectedSha256("not-a-valid-sha256")
        val started = viewModel.importFromUri("content://picker/model")

        assertFalse(started)
        assertNotNull(viewModel.uiState.value.validationError)
        assertEquals(0, fakeRepo.importCallCount)

        viewModel.updateExpectedSha256("")
        assertNull(viewModel.uiState.value.validationError)

        collectJob.cancel()
    }

    @Test
    fun `concurrent importFromUri rejected while active and cancelImport stops transfer`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val fakeRepo = FakeLocalModelRepository(importGate = gate)
        val viewModel = LocalModelViewModel(fakeRepo, ioDispatcher = testDispatcher)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        assertTrue(viewModel.importFromUri("content://picker/1"))
        assertFalse(viewModel.importFromUri("content://picker/2"))

        viewModel.cancelImport()
        assertEquals(LocalModelStatus.NotInstalled("Import cancelled."), viewModel.uiState.value.status)

        collectJob.cancel()
    }

    @Test
    fun `removeInstalledModel deletes installed artifact`() = runTest(testDispatcher) {
        val fakeRepo = FakeLocalModelRepository()
        val viewModel = LocalModelViewModel(fakeRepo, ioDispatcher = testDispatcher)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        assertTrue(viewModel.importFromUri("content://picker/ok"))
        assertTrue(viewModel.uiState.value.status is LocalModelStatus.Ready)

        viewModel.removeInstalledModel()
        assertTrue(viewModel.uiState.value.status is LocalModelStatus.NotInstalled)

        collectJob.cancel()
    }

    @Test
    fun `loadCpuModel and unloadModel update runtime state cleanly`() = runTest(testDispatcher) {
        val fakeRepo = FakeLocalModelRepository()
        val fakeRuntime = FakeRuntimeController()
        val viewModel = LocalModelViewModel(
            repository = fakeRepo,
            runtimeController = fakeRuntime,
            ioDispatcher = testDispatcher,
        )
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        // Cannot load before file is installed.
        assertFalse(viewModel.loadCpuModel())

        assertTrue(viewModel.importFromUri("content://picker/ok"))
        assertTrue(viewModel.loadCpuModel())
        assertTrue(viewModel.uiState.value.runtimeState is LocalRuntimeState.Ready)
        assertTrue(viewModel.uiState.value.isModelLoadedInRuntime)

        // Removal is blocked while runtime holds model in use.
        viewModel.removeInstalledModel()
        assertTrue(viewModel.uiState.value.status is LocalModelStatus.Ready)

        viewModel.unloadModel()
        assertTrue(viewModel.uiState.value.runtimeState is LocalRuntimeState.Unloaded)
        assertFalse(viewModel.uiState.value.isModelLoadedInRuntime)

        collectJob.cancel()
    }

    @Test
    fun `loadGpuModelExperimental switches cleanly and recovers to cpu after gpu failure`() = runTest(testDispatcher) {
        val fakeRepo = FakeLocalModelRepository()
        val fakeRuntime = FakeRuntimeController(failGpu = false)
        val viewModel = LocalModelViewModel(
            repository = fakeRepo,
            runtimeController = fakeRuntime,
            ioDispatcher = testDispatcher,
        )
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        assertFalse(viewModel.loadGpuModelExperimental())
        assertTrue(viewModel.importFromUri("content://picker/ok"))

        assertTrue(viewModel.loadGpuModelExperimental())
        val gpuReady = viewModel.uiState.value.runtimeState as LocalRuntimeState.Ready
        assertEquals(LocalExecutionBackend.GPU, gpuReady.backend)
        // Duplicate load of already-active GPU is ignored.
        assertFalse(viewModel.loadGpuModelExperimental())

        // Explicit CPU switch succeeds cleanly.
        assertTrue(viewModel.loadCpuModel())
        val cpuReady = viewModel.uiState.value.runtimeState as LocalRuntimeState.Ready
        assertEquals(LocalExecutionBackend.CPU, cpuReady.backend)

        // GPU failure reports LoadFailed(GPU) without breaking model file or explicit CPU recovery.
        fakeRuntime.failGpu = true
        assertTrue(viewModel.loadGpuModelExperimental())
        val failedState = viewModel.uiState.value.runtimeState as LocalRuntimeState.LoadFailed
        assertEquals(LocalExecutionBackend.GPU, failedState.backend)
        assertTrue(viewModel.uiState.value.status is LocalModelStatus.Ready)

        assertTrue(viewModel.loadCpuModel())
        assertTrue(viewModel.uiState.value.runtimeState is LocalRuntimeState.Ready)

        collectJob.cancel()
    }

    private class FakeRuntimeController(
        var failGpu: Boolean = false,
    ) : LocalRuntimeController {
        private val _runtimeState = MutableStateFlow<LocalRuntimeState>(LocalRuntimeState.Unloaded)
        override val runtimeState: StateFlow<LocalRuntimeState> = _runtimeState.asStateFlow()

        private val _lastMetrics = MutableStateFlow<LocalInferenceMetrics?>(null)
        override val lastMetrics: StateFlow<LocalInferenceMetrics?> = _lastMetrics.asStateFlow()

        override suspend fun loadModel(backend: LocalExecutionBackend): LocalRuntimeState {
            if (backend == LocalExecutionBackend.GPU && failGpu) {
                val failed = LocalRuntimeState.LoadFailed(
                    modelId = LocalModelCatalog.GEMMA_3_1B_IT_INT4.modelId,
                    backend = LocalExecutionBackend.GPU,
                    reason = "OpenCL unsupported",
                )
                _runtimeState.value = failed
                return failed
            }
            val ready = LocalRuntimeState.Ready(
                modelId = LocalModelCatalog.GEMMA_3_1B_IT_INT4.modelId,
                backend = backend,
                backendName = backend.displayName,
                initDurationMs = 150L,
            )
            _runtimeState.value = ready
            return ready
        }

        override suspend fun unloadModel() {
            _runtimeState.value = LocalRuntimeState.Unloaded
            _lastMetrics.value = null
        }

        override fun isModelInUse(): Boolean =
            _runtimeState.value is LocalRuntimeState.Loading || _runtimeState.value is LocalRuntimeState.Ready
    }

    private class FakeLocalModelRepository(
        private val importGate: CompletableDeferred<Unit>? = null,
    ) : LocalModelRepository {
        override val spec: LocalModelSpec = LocalModelCatalog.GEMMA_3_1B_IT_INT4
        private val _status = MutableStateFlow<LocalModelStatus>(LocalModelStatus.Checking)
        override val status: StateFlow<LocalModelStatus> = _status.asStateFlow()
        var importCallCount = 0

        private val sampleModel = InstalledLocalModel(
            spec = spec,
            filePath = "/data/user/0/com.helios.mobile/files/models/gemma3-1b-it-int4.litertlm",
            fileSizeBytes = 1024L,
            sha256 = "a".repeat(64),
            expectedSha256 = null,
            checksumStatus = ChecksumStatus.RECORDED_UNPINNED,
            importedAtMillis = 123456L,
        )

        override suspend fun refreshStatus() {
            if (_status.value is LocalModelStatus.Checking) {
                _status.value = LocalModelStatus.NotInstalled()
            }
        }

        override fun getStorageAvailability(requiredBytes: Long): StorageAvailability =
            StorageAvailability(
                availableBytes = 10_000_000_000L,
                totalBytes = 20_000_000_000L,
                requiredBytes = requiredBytes,
                hasSufficientSpace = true,
            )

        override suspend fun importFromUri(uriString: String, expectedSha256: String?): ModelImportResult {
            importCallCount++
            if (importGate != null) {
                _status.value = LocalModelStatus.Importing("gemma3-1b-it-int4.litertlm", 10L, 100L, "Copying...")
                try {
                    importGate.await()
                } finally {
                    _status.value = LocalModelStatus.NotInstalled("Import cancelled.")
                }
            }
            _status.value = LocalModelStatus.Ready(sampleModel)
            return ModelImportResult.Success(sampleModel)
        }

        override suspend fun verifyInstalledModel(expectedSha256: String?): ModelImportResult =
            ModelImportResult.Success(sampleModel)

        override suspend fun removeInstalledModel(): Boolean {
            _status.value = LocalModelStatus.NotInstalled()
            return true
        }

        override suspend fun clearFailure() {
            _status.value = LocalModelStatus.NotInstalled()
        }

        override fun getInstalledModelPathIfReady(): String? =
            (_status.value as? LocalModelStatus.Ready)?.model?.filePath
    }
}
