package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudAuthToken
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.cloud.CloudEndpointValidation
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudConfigAndAuthTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `default CloudEndpointConfig fails closed on all security and availability checks`() {
        val defaultConfig = CloudEndpointConfig()

        assertFalse(defaultConfig.enabled)
        assertFalse(defaultConfig.allowCloudProcessing)
        assertFalse(defaultConfig.allowUnclassifiedInCloud)
        assertTrue(defaultConfig.authConfig is CloudAuthConfig.Unconfigured)
        assertTrue(defaultConfig.validateForExecution(allowDebugLoopbackHttp = true) is CloudEndpointValidation.Invalid)
    }

    @Test
    fun `release validation requires HTTPS and rejects loopback HTTP while debug permits 127_0_0_1 and localhost only`() {
        val base = CloudEndpointConfig(
            baseUrl = "http://127.0.0.1:8080",
            modelId = "gpt-proxy",
            enabled = true,
            allowCloudProcessing = true,
            authConfig = CloudAuthConfig.BearerSessionAuth(),
        )

        // Release builds never allow cleartext HTTP, even on loopback.
        assertTrue(base.validateForExecution(allowDebugLoopbackHttp = false) is CloudEndpointValidation.Invalid)

        // Debug builds permit 127.0.0.1 and localhost HTTP explicitly.
        val loopbackIp = base.validateForExecution(allowDebugLoopbackHttp = true) as CloudEndpointValidation.Valid
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", loopbackIp.chatCompletionsUrl)
        assertTrue(loopbackIp.isLoopbackHttp)

        val loopbackName = base.copy(baseUrl = "http://localhost:9000/v1").validateForExecution(allowDebugLoopbackHttp = true)
            as CloudEndpointValidation.Valid
        assertEquals("http://localhost:9000/v1/chat/completions", loopbackName.chatCompletionsUrl)

        // Debug builds MUST still reject cleartext HTTP to non-loopback LAN or remote hosts.
        assertTrue(
            base.copy(baseUrl = "http://192.168.1.25:8080").validateForExecution(allowDebugLoopbackHttp = true)
                is CloudEndpointValidation.Invalid
        )
        assertTrue(
            base.copy(baseUrl = "http://example.com").validateForExecution(allowDebugLoopbackHttp = true)
                is CloudEndpointValidation.Invalid
        )

        // HTTPS works in both release and debug builds.
        val httpsValid = base.copy(baseUrl = "https://proxy.helios.example/v1/chat/completions/")
            .validateForExecution(allowDebugLoopbackHttp = false) as CloudEndpointValidation.Valid
        assertEquals("https://proxy.helios.example/v1/chat/completions", httpsValid.chatCompletionsUrl)
        assertFalse(httpsValid.isLoopbackHttp)

        // Embedded URL userinfo/query parameters are rejected.
        assertTrue(
            base.copy(baseUrl = "https://user:secret@proxy.helios.example")
                .validateForExecution(allowDebugLoopbackHttp = true) is CloudEndpointValidation.Invalid
        )
    }

    @Test
    fun `PropertiesCloudConfigStore persists non-secret config only and never stores secrets`() {
        val configFile = File(tempFolder.root, "cloud/cloud_endpoint.properties")
        val store = PropertiesCloudConfigStore(configFile)

        assertEquals(CloudEndpointConfig(), store.currentConfig())

        val updated = store.updateConfig {
            CloudEndpointConfig(
                baseUrl = "https://proxy.example.com",
                modelId = "gemma-cloud-proxy",
                enabled = true,
                allowCloudProcessing = true,
                allowUnclassifiedInCloud = false,
                connectTimeoutMs = 8_000L,
                streamIdleTimeoutMs = 25_000L,
                authConfig = CloudAuthConfig.BearerSessionAuth(),
            )
        }

        val reloaded = PropertiesCloudConfigStore(configFile).currentConfig()
        assertEquals(updated.baseUrl, reloaded.baseUrl)
        assertEquals(updated.modelId, reloaded.modelId)
        assertTrue(reloaded.enabled)
        assertTrue(reloaded.allowCloudProcessing)
        assertFalse(reloaded.allowUnclassifiedInCloud)
        assertEquals(8_000L, reloaded.connectTimeoutMs)
        assertEquals(25_000L, reloaded.streamIdleTimeoutMs)
        assertTrue(reloaded.authConfig is CloudAuthConfig.BearerSessionAuth)

        val fileText = configFile.readText()
        assertFalse(fileText.contains("Bearer "))
        assertFalse(fileText.contains("sk-"))

        store.reset()
        assertEquals(CloudEndpointConfig(), store.currentConfig())
        assertFalse(configFile.exists())
    }

    @Test
    fun `SessionCloudAccessTokenProvider redacts tokens and enforces expiration cleanly`() = runTest {
        var nowMs = 1_000L
        val provider = SessionCloudAccessTokenProvider(clockMs = { nowMs })

        assertTrue(provider.acquireAccessToken("req-1") is CloudAuthResult.Unconfigured)
        assertFalse(provider.currentStatus().hasActiveToken)

        val rawSecret = "super-secret-short-lived-token"
        provider.setSessionToken(rawSecret, expiresAtEpochMs = 5_000L)

        val active = provider.acquireAccessToken("req-2") as CloudAuthResult.Authorized
        assertEquals(rawSecret, active.token.accessToken)
        assertFalse(active.toString().contains(rawSecret))
        assertFalse(CloudAuthToken(rawSecret).toString().contains(rawSecret))
        assertTrue(provider.currentStatus().hasActiveToken)
        assertFalse(provider.currentStatus().isExpired)

        // Advance past expiration -> provider rejects, sets expired status, and clears memory.
        nowMs = 5_000L
        val expiredResult = provider.acquireAccessToken("req-3")
        assertTrue(expiredResult is CloudAuthResult.Expired)
        assertFalse(provider.currentStatus().hasActiveToken)
        assertTrue(provider.currentStatus().isExpired)

        // Clear session resets to clean unconfigured status.
        provider.clearSessionToken()
        assertFalse(provider.currentStatus().isExpired)
        assertNull(provider.currentStatus().expiresAtEpochMs)
    }

    @Test
    fun `SessionCloudAccessTokenProvider delegates to backend exchanger and rejects expired exchange`() = runTest {
        var nowMs = 10_000L
        var exchangeToken = CloudAuthToken("fresh-short-token", expiresAtEpochMs = 20_000L)
        val provider = SessionCloudAccessTokenProvider(
            clockMs = { nowMs },
            backendTokenExchanger = { CloudAuthResult.Authorized(exchangeToken) },
        )

        val first = provider.acquireAccessToken("req-ex-1") as CloudAuthResult.Authorized
        assertEquals("fresh-short-token", first.token.accessToken)

        nowMs = 25_000L
        exchangeToken = CloudAuthToken("already-stale", expiresAtEpochMs = 20_000L)
        val expiredExchange = provider.acquireAccessToken("req-ex-2")
        assertTrue(expiredExchange is CloudAuthResult.Expired)
        assertFalse(provider.currentStatus().hasActiveToken)
    }
}
