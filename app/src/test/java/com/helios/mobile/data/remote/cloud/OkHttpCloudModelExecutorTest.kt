package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.AuthorizationSource
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.SensitiveCloudAuthorization
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudConfigStore
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class OkHttpCloudModelExecutorTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    private val baseClient = OkHttpClient()
    private val loggedTelemetry = mutableListOf<String>()

    private fun configuredStore(
        baseUrl: String = serverRule.server.url("/").toString().trimEnd('/'),
        modelId: String = "proxy-gemma-cloud",
        enabled: Boolean = true,
        allowCloudProcessing: Boolean = true,
        allowUnclassifiedInCloud: Boolean = false,
        connectTimeoutMs: Long = 2_000L,
        streamIdleTimeoutMs: Long = 2_000L,
        authConfig: CloudAuthConfig = CloudAuthConfig.BearerSessionAuth(),
    ): FakeCloudConfigStore = FakeCloudConfigStore(
        CloudEndpointConfig(
            baseUrl = baseUrl,
            modelId = modelId,
            enabled = enabled,
            allowCloudProcessing = allowCloudProcessing,
            allowUnclassifiedInCloud = allowUnclassifiedInCloud,
            connectTimeoutMs = connectTimeoutMs,
            streamIdleTimeoutMs = streamIdleTimeoutMs,
            authConfig = authConfig,
        )
    )

    private fun createExecutor(
        configStore: CloudConfigStore = configuredStore(),
        token: String? = "short-lived-token-123",
        expiresAtMs: Long? = null,
        clockMs: () -> Long = { 1_000L },
        client: OkHttpClient = baseClient,
        allowDebugLoopbackHttp: Boolean = true,
        recordedDelays: MutableList<Long> = mutableListOf(),
    ): OkHttpCloudModelExecutor {
        val tokenProvider = SessionCloudAccessTokenProvider(clockMs = clockMs).apply {
            if (token != null) {
                setSessionToken(token, expiresAtEpochMs = expiresAtMs)
            }
        }
        return OkHttpCloudModelExecutor(
            baseClient = client,
            configStore = configStore,
            tokenProvider = tokenProvider,
            allowDebugLoopbackHttp = allowDebugLoopbackHttp,
            includeMetadataInBody = true,
            ioDispatcher = Dispatchers.IO,
            initialRetryDelayMs = 10L,
            maxRetryDelayMs = 5_000L,
            delayProvider = { ms -> recordedDelays += ms },
            telemetryLogger = { line -> loggedTelemetry += line },
        )
    }

    @Test
    fun `1 successful HTTP SSE response streams completes cleanly and preserves headers without logging secrets`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream; charset=utf-8")
                .body(
                    sseEvent("""{"id":"chatcmpl-1","model":"proxy-gemma-cloud","choices":[{"delta":{"role":"assistant","content":""}}]}""") +
                        sseEvent("""{"id":"chatcmpl-1","model":"proxy-gemma-cloud","choices":[{"delta":{"content":"Paris"}}]}""") +
                        sseEvent("""{"id":"chatcmpl-1","model":"proxy-gemma-cloud","choices":[],"usage":{"total_tokens":5}}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val secretToken = "top-secret-short-token"
        val executor = createExecutor(token = secretToken)
        assertTrue(executor.availability() is ModelAvailability.Available)

        val events = executor.executeStream(AgentRequest("req-1", "Capital of France?")).toList()
        val recorded = serverRule.server.takeRequest()

        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.target)
        assertEquals("Bearer $secretToken", recorded.headers["Authorization"])
        assertEquals("req-1", recorded.headers["X-Request-Id"])
        assertTrue(recorded.body?.utf8()?.contains(""""stream":true""") == true)
        assertTrue(recorded.body?.utf8()?.contains(""""client_request_id":"req-1"""") == true)

        assertEquals(listOf("Paris"), events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text })
        val completed = events.filterIsInstance<ModelStreamEvent.Completed>().single()
        assertEquals("Paris", completed.result.output)
        assertEquals("req-1", completed.result.requestId)
        assertEquals("proxy-gemma-cloud", completed.result.modelId)

        val allTelemetry = loggedTelemetry.joinToString("\n")
        assertFalse(allTelemetry.contains(secretToken))
        assertFalse(allTelemetry.contains("Capital of France"))
        assertFalse(allTelemetry.contains("Paris"))
    }

    @Test
    fun `2 multiple SSE data frames preserve token ordering and whitespace`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"model":"proxy-gemma-cloud","choices":[{"delta":{"content":"Hello"}}]}""") +
                        sseEvent("""{"model":"proxy-gemma-cloud","choices":[{"delta":{"content":", "}}]}""") +
                        sseEvent("""{"model":"proxy-gemma-cloud","choices":[{"delta":{"content":"world"}}]}""") +
                        sseEvent("""{"model":"proxy-gemma-cloud","choices":[{"delta":{"content":"!"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val events = createExecutor().executeStream(AgentRequest("req-2", "Greet")).toList()
        val chunks = events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text }
        assertEquals(listOf("Hello", ", ", "world", "!"), chunks)
        val completed = events.filterIsInstance<ModelStreamEvent.Completed>().single()
        assertEquals("Hello, world!", completed.result.output)
    }

    @Test
    fun `3 multi-line SSE data frames are assembled cleanly by OkHttp EventSource`() = runBlocking {
        val multiLineFrame =
            ": keepalive comment\n" +
                "data: {\"model\":\"proxy-gemma-cloud\",\n" +
                "data: \"choices\":[{\"delta\":{\"content\":\"LineA\\nLineB\"}}]}\n\n" +
                "data: [DONE]\n\n"

        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(multiLineFrame)
                .build()
        )

        val result = createExecutor().execute(AgentRequest("req-3", "Multi line")) as ModelExecutionResult.Success
        assertEquals("LineA\nLineB", result.output)
    }

    @Test
    fun `4 explicit DONE terminates cleanly with exactly one completion ignoring trailing events`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"choices":[{"delta":{"content":"Done once"}}]}""") +
                        sseEvent("[DONE]") +
                        sseEvent("""{"choices":[{"delta":{"content":" should be ignored"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val events = createExecutor().executeStream(AgentRequest("req-4", "Test DONE")).toList()
        assertEquals(1, events.count { it is ModelStreamEvent.Completed })
        assertEquals(0, events.count { it is ModelStreamEvent.Failure })
        assertEquals("Done once", events.filterIsInstance<ModelStreamEvent.Completed>().single().result.output)
    }

    @Test
    fun `5 choices delta content extracted accurately while usage empty choices ignored`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"choices":[],"usage":{"prompt_tokens":3}}""") +
                        sseEvent("""{"choices":[{"delta":{"content":"90"}}]}""") +
                        sseEvent("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""") +
                        sseEvent("""{"choices":[],"usage":{"total_tokens":9}}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val result = createExecutor().execute(AgentRequest("req-5", "15*6")) as ModelExecutionResult.Success
        assertEquals("90", result.output)
    }

    @Test
    fun `6 invalid JSON inside SSE fails cleanly without completion`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body("data: {not-valid-json\n\n")
                .build()
        )

        val events = createExecutor().executeStream(AgentRequest("req-6", "Hi")).toList()
        assertEquals(0, events.count { it is ModelStreamEvent.Completed })
        val failure = events.filterIsInstance<ModelStreamEvent.Failure>().single()
        assertTrue(failure.result.reason.contains("Malformed JSON"))
        assertEquals(1, serverRule.server.requestCount)
    }

    @Test
    fun `7 empty content across stream fails instead of completing blank`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"choices":[{"delta":{"role":"assistant","content":""}}]}""") +
                        sseEvent("""{"choices":[{"delta":{"content":"   "}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val events = createExecutor().executeStream(AgentRequest("req-7", "Empty")).toList()
        assertEquals(0, events.count { it is ModelStreamEvent.Completed })
        val failure = events.filterIsInstance<ModelStreamEvent.Failure>().single()
        assertTrue(failure.result.reason.contains("empty"))
    }

    @Test
    fun `8 server-side SSE error and unexpected EOF without DONE both fail safely`() = runBlocking {
        // Case A: inline JSON server error
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sseEvent("""{"error":{"message":"Quota exhausted cleanly","type":"server_error"}}"""))
                .build()
        )
        val serverErr = createExecutor().execute(AgentRequest("req-8a", "Err")) as ModelExecutionResult.Failure
        assertEquals("Quota exhausted cleanly", serverErr.reason)

        // Case B: unexpected clean EOF without [DONE] even after partial text
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sseEvent("""{"choices":[{"delta":{"content":"Truncated"}}]}"""))
                .build()
        )
        val eofErr = createExecutor().execute(AgentRequest("req-8b", "EOF")) as ModelExecutionResult.Failure
        assertTrue(eofErr.reason.contains("[DONE]"))
    }

    @Test
    fun `9 HTTP 401 and 403 fail immediately without retries or token leakage`() = runBlocking {
        val secret = "bearer-secret-401"
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(401)
                .body("""{"error":{"message":"Invalid token $secret"}}""")
                .build()
        )
        val res401 = createExecutor(token = secret).execute(AgentRequest("req-401", "Hi"))
            as ModelExecutionResult.Failure
        assertTrue(res401.reason.contains("401"))
        assertFalse(res401.reason.contains(secret))
        assertEquals(1, serverRule.server.requestCount)

        serverRule.server.enqueue(MockResponse.Builder().code(403).body("Forbidden").build())
        val res403 = createExecutor(token = secret).execute(AgentRequest("req-403", "Hi"))
            as ModelExecutionResult.Failure
        assertTrue(res403.reason.contains("403"))
        assertEquals(2, serverRule.server.requestCount)
    }

    @Test
    fun `10 HTTP 429 honors Retry-After delay and succeeds on retry`() = runBlocking {
        val delays = mutableListOf<Long>()
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(429)
                .addHeader("Retry-After", "2")
                .body("""{"error":{"message":"Too many requests"}}""")
                .build()
        )
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"choices":[{"delta":{"content":"Recovered"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val executor = createExecutor(recordedDelays = delays)
        val result = executor.execute(AgentRequest("req-429", "Retry me")) as ModelExecutionResult.Success
        assertEquals("Recovered", result.output)
        assertEquals(listOf(2_000L), delays)
        assertEquals(2, serverRule.server.requestCount)
    }

    @Test
    fun `11 HTTP 500 exhausts at most two bounded retries before failing`() = runBlocking {
        val delays = mutableListOf<Long>()
        repeat(4) {
            serverRule.server.enqueue(
                MockResponse.Builder()
                    .code(500)
                    .body("""{"error":{"message":"Internal error"}}""")
                    .build()
            )
        }

        val executor = createExecutor(recordedDelays = delays)
        val result = executor.execute(AgentRequest("req-500", "Fail 500")) as ModelExecutionResult.Failure
        assertTrue(result.reason.contains("500"))
        // 1 initial attempt + 2 retries = 3 requests total (4th queued response unused).
        assertEquals(3, serverRule.server.requestCount)
        assertEquals(2, delays.size)
    }

    @Test
    fun `12 connection timeout triggers bounded retry and fails cleanly`() = runBlocking {
        val slowConnectSocketFactory = object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    Thread.sleep(250L)
                    throw java.net.SocketTimeoutException("connect timed out")
                }
            }
            override fun createSocket(host: String?, port: Int): Socket = createSocket()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket()
            override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket()
        }
        val slowClient = baseClient.newBuilder()
            .socketFactory(slowConnectSocketFactory)
            .build()

        val executor = createExecutor(
            configStore = configuredStore(connectTimeoutMs = 100L),
            client = slowClient,
        )
        val result = executor.execute(AgentRequest("req-conn-timeout", "Hi")) as ModelExecutionResult.Failure
        assertTrue(result.reason.contains("timeout", ignoreCase = true))
    }

    @Test
    fun `13 stream idle timeout fails cleanly without retry after partial content`() = runBlocking {
        val firstEvent = sseEvent("""{"choices":[{"delta":{"content":"Started..."}}]}""")
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    object : MockResponseBody {
                        override val contentLength: Long = -1L
                        override fun writeTo(sink: BufferedSink) {
                            sink.writeUtf8(firstEvent)
                            sink.flush()
                            runCatching { Thread.sleep(600L) }
                        }
                    }
                )
                .build()
        )

        val executor = createExecutor(configStore = configuredStore(streamIdleTimeoutMs = 150L))
        val events = executor.executeStream(AgentRequest("req-idle", "Stream stall")).toList()

        assertEquals(listOf("Started..."), events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text })
        val failure = events.filterIsInstance<ModelStreamEvent.Failure>().single()
        assertTrue(
            "Expected timeout error, actual reason='${failure.result.reason}'",
            failure.result.reason.contains("timeout", ignoreCase = true),
        )
        assertEquals(1, serverRule.server.requestCount)
    }

    @Test
    fun `14 and 17 connection interruption after partial content emits failure with zero retries`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sseEvent("""{"choices":[{"delta":{"content":"Half answer"}}]}"""))
                .onResponseEnd(SocketEffect.CloseSocket())
                .build()
        )
        // Enqueue a second response that MUST NOT be requested because partial output was already emitted.
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(sseEvent("""{"choices":[{"delta":{"content":"Should never see"}}]}""") + sseEvent("[DONE]"))
                .build()
        )

        val events = createExecutor().executeStream(AgentRequest("req-partial-drop", "Long answer")).toList()
        assertEquals(listOf("Half answer"), events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text })
        assertEquals(0, events.count { it is ModelStreamEvent.Completed })
        assertEquals(1, events.count { it is ModelStreamEvent.Failure })
        assertEquals(1, serverRule.server.requestCount)
    }

    @Test
    fun `15 coroutine cancellation closes EventSource cleanly and propagates CancellationException`() = runBlocking {
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .chunkedBody(
                    sseEvent("""{"choices":[{"delta":{"content":"First chunk"}}]}""") +
                        sseEvent("""{"choices":[{"delta":{"content":"Second chunk"}}]}"""),
                    maxChunkSize = 20,
                )
                .throttleBody(bytesPerPeriod = 32L, period = 200L, unit = TimeUnit.MILLISECONDS)
                .onResponseEnd(SocketEffect.Stall)
                .build()
        )

        val executor = createExecutor(configStore = configuredStore(streamIdleTimeoutMs = 5_000L))
        val firstChunkArrived = CompletableDeferred<Unit>()
        var cancelledPropagated = false
        val collected = mutableListOf<ModelStreamEvent>()

        val job = launch(start = CoroutineStart.LAZY) {
            try {
                executor.executeStream(AgentRequest("req-cancel", "Story")).collect { ev ->
                    collected += ev
                    if (ev is ModelStreamEvent.TokenChunk && !firstChunkArrived.isCompleted) {
                        firstChunkArrived.complete(Unit)
                    }
                }
            } catch (cancel: CancellationException) {
                cancelledPropagated = true
                throw cancel
            }
        }
        job.start()
        firstChunkArrived.await()
        job.cancel(CancellationException("User cancelled cloud stream"))
        job.join()

        assertTrue(cancelledPropagated)
        assertEquals(0, collected.count { it is ModelStreamEvent.Completed })
        assertEquals(0, collected.count { it is ModelStreamEvent.Failure })
        assertEquals(1, serverRule.server.requestCount)
    }

    @Test
    fun `16 pre-stream transient 500 retries succeed cleanly on third attempt with single completion`() = runBlocking {
        val delays = mutableListOf<Long>()
        serverRule.server.enqueue(MockResponse.Builder().code(500).body("Err 1").build())
        serverRule.server.enqueue(MockResponse.Builder().code(503).body("Err 2").build())
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"choices":[{"delta":{"content":"Third"}}]}""") +
                        sseEvent("""{"choices":[{"delta":{"content":" charm"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )

        val events = createExecutor(recordedDelays = delays)
            .executeStream(AgentRequest("req-retry-ok", "Recover"))
            .toList()

        assertEquals(3, serverRule.server.requestCount)
        assertEquals(2, delays.size)
        val completed = events.filterIsInstance<ModelStreamEvent.Completed>().single()
        assertEquals("Third charm", completed.result.output)
    }

    @Test
    fun `18 incorrect model identifier in response or config is rejected safely`() = runBlocking {
        val blankModelExecutor = createExecutor(configStore = configuredStore(modelId = ""))
        assertTrue(blankModelExecutor.availability() is ModelAvailability.Unavailable)
        assertTrue(blankModelExecutor.execute(AgentRequest("req-18a", "Hi")) is ModelExecutionResult.Failure)

        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"model":"different-model","choices":[{"delta":{"content":"Bad"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )
        val mismatchEvents = createExecutor().executeStream(AgentRequest("req-18b", "Hi")).toList()
        assertEquals(0, mismatchEvents.count { it is ModelStreamEvent.Completed })
        val failure = mismatchEvents.filterIsInstance<ModelStreamEvent.Failure>().single()
        assertTrue(failure.result.reason.contains("different-model"))
    }

    @Test
    fun `19 unconfigured endpoint or missing or expired token rejects without HTTP calls`() = runBlocking {
        val unconfiguredUrl = createExecutor(configStore = configuredStore(baseUrl = ""))
        assertTrue(unconfiguredUrl.availability() is ModelAvailability.Unavailable)
        assertTrue(unconfiguredUrl.execute(AgentRequest("req-19a", "Hi")) is ModelExecutionResult.Failure)

        val missingToken = createExecutor(token = null)
        assertTrue(missingToken.availability() is ModelAvailability.Unavailable)
        assertTrue(missingToken.execute(AgentRequest("req-19b", "Hi")) is ModelExecutionResult.Failure)

        var clock = 10_000L
        val expiredToken = createExecutor(token = "expired", expiresAtMs = 5_000L, clockMs = { clock })
        assertTrue(expiredToken.availability() is ModelAvailability.Unavailable)
        assertTrue(expiredToken.execute(AgentRequest("req-19c", "Hi")) is ModelExecutionResult.Failure)

        assertEquals(0, serverRule.server.requestCount)
    }

    @Test
    fun `20 cloud disabled or allowCloudProcessing false blocks execution with zero network traffic`() = runBlocking {
        val disabledEndpoint = createExecutor(configStore = configuredStore(enabled = false))
        assertTrue(disabledEndpoint.availability() is ModelAvailability.Unavailable)
        assertTrue(disabledEndpoint.execute(AgentRequest("req-20a", "Hi")) is ModelExecutionResult.Failure)

        val policyBlocked = createExecutor(configStore = configuredStore(allowCloudProcessing = false))
        assertTrue(policyBlocked.availability() is ModelAvailability.Unavailable)
        assertTrue(policyBlocked.execute(AgentRequest("req-20b", "Hi")) is ModelExecutionResult.Failure)

        assertEquals(0, serverRule.server.requestCount)
    }

    @Test
    fun `21 SENSITIVE request is rejected before hitting MockWebServer unless request-scoped authorization granted`() = runBlocking {
        val store = configuredStore(allowUnclassifiedInCloud = true)
        val executor = createExecutor(configStore = store)
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            routingContextProvider = DefaultRoutingContextProvider(
                localModelExecutor = com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
                cloudModelExecutor = executor,
                networkStatusProvider = OnlineNetworkProvider,
                constraintsProvider = {
                    RoutingConstraints(
                        allowCloudProcessing = store.currentConfig().allowCloudProcessing,
                        allowUnclassifiedInCloud = store.currentConfig().allowUnclassifiedInCloud,
                    )
                },
            ),
            cloudModelExecutor = executor,
        )

        val progress = orchestrator.execute(
            AgentRequest("req-sens", "Store my password and credit card pin cleanly")
        ).toList()

        assertTrue(progress.last() is AgentProgress.Unsupported)
        assertEquals(0, serverRule.server.requestCount)

        // Direct explicit request-scoped consent permits ONLY matching requestId through CAHRA.
        val router = com.helios.mobile.domain.agent.routing.DefaultCahraRouter()
        val unapproved = router.route(
            RoutingRequest(
                requestId = "req-sens-2",
                rawText = "Analyze private medical report",
                complexity = TaskComplexity.COMPLEX,
                privacyLevel = PrivacyLevel.SENSITIVE,
                estimatedContextTokens = 64,
                hasMatchingTool = false,
            ),
            DefaultRoutingContextProvider(
                localModelExecutor = com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
                cloudModelExecutor = executor,
                networkStatusProvider = OnlineNetworkProvider,
                constraintsProvider = { RoutingConstraints(allowCloudProcessing = true, allowUnclassifiedInCloud = true) },
            ).currentContext(),
        )
        assertEquals(com.helios.mobile.domain.agent.routing.model.ExecutionRoute.UNSUPPORTED, unapproved.selectedRoute)

        val approved = router.route(
            RoutingRequest(
                requestId = "req-sens-2",
                rawText = "Analyze private medical report",
                complexity = TaskComplexity.COMPLEX,
                privacyLevel = PrivacyLevel.SENSITIVE,
                estimatedContextTokens = 64,
                hasMatchingTool = false,
                sensitiveCloudAuthorization = SensitiveCloudAuthorization(
                    authorizedRequestId = "req-sens-2",
                    source = AuthorizationSource.USER_EXPLICIT_CONSENT,
                ),
            ),
            DefaultRoutingContextProvider(
                localModelExecutor = com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
                cloudModelExecutor = executor,
                networkStatusProvider = OnlineNetworkProvider,
                constraintsProvider = { RoutingConstraints(allowCloudProcessing = true, allowUnclassifiedInCloud = true) },
            ).currentContext(),
        )
        assertEquals(com.helios.mobile.domain.agent.routing.model.ExecutionRoute.CLOUD_MODEL, approved.selectedRoute)
    }

    @Test
    fun `22 UNCLASSIFIED request rejected by default and reaches MockWebServer only when explicitly allowed`() = runBlocking {
        val store = configuredStore(allowUnclassifiedInCloud = false)
        val executor = createExecutor(configStore = store)
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            routingContextProvider = DefaultRoutingContextProvider(
                localModelExecutor = com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
                cloudModelExecutor = executor,
                networkStatusProvider = OnlineNetworkProvider,
                constraintsProvider = {
                    RoutingConstraints(
                        allowCloudProcessing = store.currentConfig().allowCloudProcessing,
                        allowUnclassifiedInCloud = store.currentConfig().allowUnclassifiedInCloud,
                    )
                },
            ),
            cloudModelExecutor = executor,
        )

        val blockedProgress = orchestrator.execute(
            AgentRequest("req-unclass-blocked", "Explain general relativity")
        ).toList()
        assertTrue(blockedProgress.last() is AgentProgress.Unsupported)
        assertEquals(0, serverRule.server.requestCount)

        // When the user explicitly toggles UNCLASSIFIED cloud opt-in on, the exact same request streams cleanly.
        store.updateConfig { it.copy(allowUnclassifiedInCloud = true) }
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"model":"proxy-gemma-cloud","choices":[{"delta":{"content":"Spacetime curves."}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )
        val allowedProgress = orchestrator.execute(
            AgentRequest("req-unclass-allowed", "Explain general relativity")
        ).toList()
        val completed = allowedProgress.last() as AgentProgress.Completed
        assertEquals("Spacetime curves.", (completed.result as com.helios.mobile.domain.agent.model.AgentResult.Success).output)
        assertEquals(1, serverRule.server.requestCount)
    }

    private fun sseEvent(data: String): String = "data: $data\n\n"

    private class FakeCloudConfigStore(initial: CloudEndpointConfig) : CloudConfigStore {
        private val _config = MutableStateFlow(initial)
        override val config: StateFlow<CloudEndpointConfig> = _config.asStateFlow()
        override fun currentConfig(): CloudEndpointConfig = _config.value
        override fun updateConfig(transform: (CloudEndpointConfig) -> CloudEndpointConfig): CloudEndpointConfig {
            val updated = transform(_config.value)
            _config.value = updated
            return updated
        }
        override fun reset(): CloudEndpointConfig {
            val default = CloudEndpointConfig()
            _config.value = default
            return default
        }
    }

    private object OnlineNetworkProvider : NetworkStatusProvider {
        override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available(isMetered = false)
    }
}
