package com.helios.mobile.presentation.cloud

import com.helios.mobile.data.remote.cloud.PropertiesCloudConfigStore
import com.helios.mobile.data.remote.cloud.SessionCloudAccessTokenProvider
import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CloudSettingsViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `saveSettings persists non-secret config keeps token in memory with TTL and excludes raw token from UI state`() = runTest(testDispatcher) {
        val configFile = File(tempFolder.root, "cloud.properties")
        val store = PropertiesCloudConfigStore(configFile)
        var nowMs = 100_000L
        val tokenProvider = SessionCloudAccessTokenProvider(clockMs = { nowMs })
        val viewModel = CloudSettingsViewModel(
            configStore = store,
            tokenManager = tokenProvider,
            allowDebugLoopbackHttp = false,
            ioDispatcher = testDispatcher,
            clockMs = { nowMs },
        )
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        val secretToken = "session-bearer-xyz-999"
        val saved = viewModel.saveSettings(
            baseUrlInput = "https://proxy.example.com",
            modelIdInput = "proxy-model-1",
            enabled = true,
            allowCloudProcessing = true,
            allowUnclassifiedInCloud = false,
            connectTimeoutMsInput = "8000",
            streamIdleTimeoutMsInput = "25000",
            rawSessionToken = secretToken,
            tokenTtlMinutesInput = "5",
        )

        assertTrue(saved)
        val uiState = viewModel.uiState.value
        assertTrue(uiState.isReadyForInference)
        assertTrue(uiState.tokenStatus.hasActiveToken)
        assertEquals(400_000L, uiState.tokenStatus.expiresAtEpochMs)
        assertFalse(uiState.toString().contains(secretToken))
        assertFalse(configFile.readText().contains(secretToken))

        // Verify expiration updates status cleanly
        nowMs = 400_001L
        val expiredStatus = viewModel.refreshTokenStatus()
        assertFalse(expiredStatus.hasActiveToken)
        assertTrue(expiredStatus.isExpired)
        assertTrue(tokenProvider.acquireAccessToken("req-expired") is CloudAuthResult.Expired)

        collectJob.cancel()
    }

    @Test
    fun `saveSettings rejects cleartext URL in release and preserves debug loopback HTTP rule`() = runTest(testDispatcher) {
        val releaseViewModel = CloudSettingsViewModel(
            configStore = PropertiesCloudConfigStore(File(tempFolder.root, "release.properties")),
            tokenManager = SessionCloudAccessTokenProvider(),
            allowDebugLoopbackHttp = false,
            ioDispatcher = testDispatcher,
        )
        val collectRelease = backgroundScope.launch(testDispatcher) { releaseViewModel.uiState.collect {} }

        val rejected = releaseViewModel.saveSettings(
            baseUrlInput = "http://127.0.0.1:8080",
            modelIdInput = "local-proxy",
            enabled = true,
            allowCloudProcessing = true,
            allowUnclassifiedInCloud = false,
            connectTimeoutMsInput = "10000",
            streamIdleTimeoutMsInput = "30000",
            rawSessionToken = "tok-1",
        )
        assertFalse(rejected)
        assertTrue(releaseViewModel.uiState.value.validationError?.contains("HTTPS") == true)

        val debugViewModel = CloudSettingsViewModel(
            configStore = PropertiesCloudConfigStore(File(tempFolder.root, "debug.properties")),
            tokenManager = SessionCloudAccessTokenProvider(),
            allowDebugLoopbackHttp = true,
            ioDispatcher = testDispatcher,
        )
        val collectDebug = backgroundScope.launch(testDispatcher) { debugViewModel.uiState.collect {} }

        val allowed = debugViewModel.saveSettings(
            baseUrlInput = "http://127.0.0.1:8080",
            modelIdInput = "local-proxy",
            enabled = true,
            allowCloudProcessing = true,
            allowUnclassifiedInCloud = true,
            connectTimeoutMsInput = "10000",
            streamIdleTimeoutMsInput = "30000",
            rawSessionToken = "tok-2",
        )
        assertTrue(allowed)
        assertNull(debugViewModel.uiState.value.validationError)
        assertTrue(debugViewModel.uiState.value.config.allowUnclassifiedInCloud)

        collectRelease.cancel()
        collectDebug.cancel()
    }

    @Test
    fun `clearSessionToken and resetSettings clear token memory and reset non-secret file`() = runTest(testDispatcher) {
        val configFile = File(tempFolder.root, "reset.properties")
        val store = PropertiesCloudConfigStore(configFile)
        val tokenProvider = SessionCloudAccessTokenProvider()
        val viewModel = CloudSettingsViewModel(
            configStore = store,
            tokenManager = tokenProvider,
            allowDebugLoopbackHttp = true,
            ioDispatcher = testDispatcher,
        )
        val collectJob = backgroundScope.launch(testDispatcher) { viewModel.uiState.collect {} }

        viewModel.saveSettings(
            baseUrlInput = "http://localhost:8000",
            modelIdInput = "model-a",
            enabled = true,
            allowCloudProcessing = true,
            allowUnclassifiedInCloud = false,
            connectTimeoutMsInput = "5000",
            streamIdleTimeoutMsInput = "15000",
            rawSessionToken = "temp-token",
        )
        assertTrue(viewModel.uiState.value.tokenStatus.hasActiveToken)

        viewModel.clearSessionToken()
        assertFalse(viewModel.uiState.value.tokenStatus.hasActiveToken)

        viewModel.resetSettings()
        assertEquals(CloudEndpointConfig(), viewModel.uiState.value.config)
        assertFalse(configFile.exists())

        collectJob.cancel()
    }
}
