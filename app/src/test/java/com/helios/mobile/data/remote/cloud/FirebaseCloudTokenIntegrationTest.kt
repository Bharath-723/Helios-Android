package com.helios.mobile.data.remote.cloud

import com.helios.mobile.data.auth.FakeFirebaseAuthGateway
import com.helios.mobile.data.auth.FakeFirebaseError
import com.helios.mobile.data.auth.FirebaseAuthExceptionMapper
import com.helios.mobile.data.auth.FirebaseAuthRepository
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.auth.AuthIdTokenResult
import com.helios.mobile.domain.auth.AuthProviderId
import com.helios.mobile.domain.auth.AuthUser
import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudAuthResult
import com.helios.mobile.domain.cloud.CloudAuthToken
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseCloudTokenIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        Dispatchers.resetMain()
    }

    private fun configuredCloudStore(): CloudConfigStore {
        val store = PropertiesCloudConfigStore(File(tempFolder.root, "cloud/cloud_endpoint.properties"))
        store.updateConfig {
            CloudEndpointConfig(
                baseUrl = server.url("/").toString().trimEnd('/'),
                modelId = "helios-dev-proxy",
                enabled = true,
                allowCloudProcessing = true,
                authConfig = CloudAuthConfig.BearerSessionAuth("Firebase ID Token"),
            )
        }
        return store
    }

    private fun wireTokenManager(
        repository: FirebaseAuthRepository,
        signedInFlag: AtomicBoolean,
    ): SessionCloudAccessTokenProvider = SessionCloudAccessTokenProvider(
        backendTokenExchanger = {
            when (val r = repository.getIdToken(forceRefresh = false)) {
                is AuthIdTokenResult.Success -> CloudAuthResult.Authorized(
                    CloudAuthToken(r.token, r.expiresAtEpochMs)
                )
                AuthIdTokenResult.SignedOut -> CloudAuthResult.Unavailable("Sign in required.")
                is AuthIdTokenResult.Failure -> CloudAuthResult.Failed(r.message)
            }
        },
        backendTokenRefresher = {
            when (val r = repository.getIdToken(forceRefresh = true)) {
                is AuthIdTokenResult.Success -> CloudAuthResult.Authorized(
                    CloudAuthToken(r.token, r.expiresAtEpochMs)
                )
                AuthIdTokenResult.SignedOut -> CloudAuthResult.Unavailable("Sign in required.")
                is AuthIdTokenResult.Failure -> CloudAuthResult.Failed(r.message)
            }
        },
        isBackendAuthReady = { signedInFlag.get() },
    )

    @Test
    fun `cloud executor attaches Firebase ID token refreshes once on 401 and sign out preserves config`() =
        runTest(testDispatcher) {
            val signedInFlag = AtomicBoolean(true)
            val user = AuthUser(
                uid = "uid-cloud-1",
                email = "cloud@helios.ai",
                providers = setOf(AuthProviderId.GOOGLE),
            )
            lateinit var tokenManager: SessionCloudAccessTokenProvider
            val gateway = FakeFirebaseAuthGateway(initialUser = user)
            val repository = FirebaseAuthRepository(
                gateway = gateway,
                scope = TestScope(testDispatcher),
                mapError = { err ->
                    val code = (err as? FakeFirebaseError)?.code ?: "UNKNOWN"
                    FirebaseAuthExceptionMapper.mapErrorCode(code, err.message.orEmpty())
                },
                onSessionChanged = { signedIn ->
                    signedInFlag.set(signedIn)
                    if (!signedIn) tokenManager.clearSessionToken() else tokenManager.currentStatus()
                },
            )
            tokenManager = wireTokenManager(repository, signedInFlag)

            val configStore = configuredCloudStore()
            val executor = OkHttpCloudModelExecutor(
                baseClient = OkHttpClient(),
                configStore = configStore,
                tokenProvider = tokenManager,
                allowDebugLoopbackHttp = true,
                ioDispatcher = testDispatcher,
            )

            assertTrue(executor.availability() is ModelAvailability.Available)

            // 1. First response rejects cached token with 401; single force-refresh retry succeeds.
            server.enqueue(
                MockResponse(
                    code = 401,
                    body = """{"error":{"message":"Token expired","type":"authentication_error","code":"token_expired"}}""",
                )
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .body(
                        "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"helios-dev-proxy\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Verified\"},\"finish_reason\":null}]}\n\n" +
                            "data: [DONE]\n\n"
                    )
                    .build()
            )

            val result = executor.execute(AgentRequest(id = "req-1", rawText = "Hello cloud"))
            assertTrue(result is ModelExecutionResult.Success)
            assertEquals("Verified", (result as ModelExecutionResult.Success).output)
            assertEquals(listOf(false, true), gateway.getIdTokenCalls)

            val firstReq = server.takeRequest()
            assertEquals("Bearer firebase-jwt-token-v1", firstReq.headers["Authorization"])
            val secondReq = server.takeRequest()
            assertEquals("Bearer firebase-jwt-token-refreshed-v2", secondReq.headers["Authorization"])

            // 2. Sign-out clears RAM session token without clearing persisted endpoint URL/settings.
            repository.signOut()
            assertFalse(tokenManager.currentStatus().isConfigured)
            assertFalse(tokenManager.currentStatus().hasActiveToken)
            assertTrue(executor.availability() is ModelAvailability.Unavailable)
            assertTrue(configStore.currentConfig().enabled)
            assertEquals("helios-dev-proxy", configStore.currentConfig().modelId)

            val signedOutResult = executor.execute(AgentRequest(id = "req-2", rawText = "Should not hit server"))
            assertTrue(signedOutResult is ModelExecutionResult.Failure)
            assertEquals(0, server.requestCount - 2)
        }

    @Test
    fun `token acquisition failure does not crash and 401 retry is capped at one attempt`() =
        runTest(testDispatcher) {
            val signedInFlag = AtomicBoolean(true)
            val user = AuthUser(uid = "uid-err-1", email = "err@helios.ai")
            val gateway = FakeFirebaseAuthGateway(initialUser = user)
            val repository = FirebaseAuthRepository(
                gateway = gateway,
                scope = TestScope(testDispatcher),
                mapError = { err ->
                    val code = (err as? FakeFirebaseError)?.code ?: "UNKNOWN"
                    FirebaseAuthExceptionMapper.mapErrorCode(code, err.message.orEmpty())
                },
            )
            val tokenManager = wireTokenManager(repository, signedInFlag)
            val executor = OkHttpCloudModelExecutor(
                baseClient = OkHttpClient(),
                configStore = configuredCloudStore(),
                tokenProvider = tokenManager,
                allowDebugLoopbackHttp = true,
                ioDispatcher = testDispatcher,
            )

            // Persistent 401 should try initial + at most 1 force-refresh retry, then fail.
            server.enqueue(MockResponse(code = 401, body = """{"error":{"message":"Invalid","code":"invalid_token"}}"""))
            server.enqueue(MockResponse(code = 401, body = """{"error":{"message":"Still invalid","code":"invalid_token"}}"""))

            val double401 = executor.execute(AgentRequest(id = "req-401", rawText = "Check 401 cap"))
            assertTrue(double401 is ModelExecutionResult.Failure)
            assertTrue((double401 as ModelExecutionResult.Failure).reason.contains("401"))
            assertEquals(2, server.requestCount)

            // Token acquisition exception maps cleanly to Failure without network call.
            tokenManager.clearSessionToken()
            gateway.idTokenErrorCode = "ERROR_NETWORK_REQUEST_FAILED"
            val tokenFail = executor.execute(AgentRequest(id = "req-tok-fail", rawText = "Token err"))
            assertTrue(tokenFail is ModelExecutionResult.Failure)
            assertEquals(2, server.requestCount)
        }
}
