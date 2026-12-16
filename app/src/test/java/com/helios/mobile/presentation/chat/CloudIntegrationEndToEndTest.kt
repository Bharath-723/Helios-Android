package com.helios.mobile.presentation.chat

import com.helios.mobile.data.remote.cloud.OkHttpCloudModelExecutor
import com.helios.mobile.data.remote.cloud.PropertiesCloudConfigStore
import com.helios.mobile.data.remote.cloud.SessionCloudAccessTokenProvider
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.cloud.CloudAuthConfig
import com.helios.mobile.domain.cloud.CloudEndpointConfig
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CloudIntegrationEndToEndTest {

    @get:Rule
    val serverRule = MockWebServerRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildEnvironment(
        initialCloudConfig: CloudEndpointConfig,
        token: String? = "session-token-integration",
        networkAvailable: Boolean = true,
        localExecutor: LocalModelExecutor = FakeLocalExecutor(available = false),
        repository: InMemoryRoomLikeRepository = InMemoryRoomLikeRepository(),
    ): Harness {
        val store = PropertiesCloudConfigStore(File(tempFolder.root, "cloud_settings.properties"))
        store.updateConfig { initialCloudConfig }
        val tokenProvider = SessionCloudAccessTokenProvider().apply {
            if (token != null) setSessionToken(token)
        }
        val cloudExecutor = OkHttpCloudModelExecutor(
            baseClient = OkHttpClient(),
            configStore = store,
            tokenProvider = tokenProvider,
            allowDebugLoopbackHttp = true,
            ioDispatcher = Dispatchers.IO,
            initialRetryDelayMs = 10L,
        )
        val routingContextProvider = DefaultRoutingContextProvider(
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor,
            networkStatusProvider = object : NetworkStatusProvider {
                override fun currentAvailability(): NetworkAvailability =
                    if (networkAvailable) NetworkAvailability.Available() else NetworkAvailability.Unavailable()
            },
            constraintsProvider = {
                val cfg = store.currentConfig()
                RoutingConstraints(
                    allowCloudProcessing = cfg.allowCloudProcessing,
                    allowUnclassifiedInCloud = cfg.allowUnclassifiedInCloud,
                )
            },
        )
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            cahraRouter = DefaultCahraRouter(),
            routingContextProvider = routingContextProvider,
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor,
        )
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 20L,
        )
        return Harness(store, repository, viewModel, localExecutor)
    }

    private fun defaultEnabledConfig(
        allowCloudProcessing: Boolean = true,
        allowUnclassifiedInCloud: Boolean = true,
    ) = CloudEndpointConfig(
        baseUrl = serverRule.server.url("/").toString().trimEnd('/'),
        modelId = "cloud-proxy-1",
        enabled = true,
        allowCloudProcessing = allowCloudProcessing,
        allowUnclassifiedInCloud = allowUnclassifiedInCloud,
        connectTimeoutMs = 2_000L,
        streamIdleTimeoutMs = 5_000L,
        authConfig = CloudAuthConfig.BearerSessionAuth(),
    )

    @Test
    fun `tool route and local CPU route remain functional alongside configured cloud executor`() = runBlocking {
        val localExec = FakeLocalExecutor(
            available = true,
            chunks = listOf("Local ", "answer"),
        )
        val harness = buildEnvironment(
            initialCloudConfig = defaultEnabledConfig(),
            localExecutor = localExec,
        )
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        // 1. Deterministic tool route stays primary over both models.
        assertTrue(harness.viewModel.sendMessage("What can you do?"))
        withTimeout(3_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.messages.size == 2 }
        }
        assertEquals(ExecutionRoute.TOOL_EXECUTION, harness.viewModel.uiState.value.lastRoutingMetadata?.actualRoute)
        assertEquals(0, serverRule.server.requestCount)
        assertEquals(0, localExec.callCount)

        // 2. Simple task selects LOCAL_MODEL cleanly.
        assertTrue(harness.viewModel.sendMessage("Capital of Italy?"))
        withTimeout(3_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.messages.size == 4 }
        }
        assertEquals(ExecutionRoute.LOCAL_MODEL, harness.viewModel.uiState.value.lastRoutingMetadata?.actualRoute)
        assertEquals("Local answer", harness.viewModel.uiState.value.messages.last().text)
        assertEquals(0, serverRule.server.requestCount)

        collectJob.cancel()
    }

    @Test
    fun `cloud SSE streams incrementally and persists exactly once in Room while DB retry avoids HTTP rerun`() = runBlocking {
        val repository = InMemoryRoomLikeRepository(failNextAssistantSave = true)
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"model":"cloud-proxy-1","choices":[{"delta":{"content":"Cloud "}}]}""") +
                        sseEvent("""{"model":"cloud-proxy-1","choices":[{"delta":{"content":"SSE reply"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )
        val harness = buildEnvironment(
            initialCloudConfig = defaultEnabledConfig(),
            repository = repository,
        )
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        assertTrue(harness.viewModel.sendMessage("Explain distributed consensus in detail"))
        withTimeout(5_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.failedMessages.isNotEmpty() }
        }

        // Streaming state cleared after terminal completion; failed Room save preserves message for retry.
        assertNull(harness.viewModel.uiState.value.streamingResponse)
        assertEquals(1, harness.viewModel.uiState.value.failedMessages.size)
        val failedAssistant = harness.viewModel.uiState.value.failedMessages.single()
        assertEquals(MessageRole.ASSISTANT, failedAssistant.role)
        assertEquals("Cloud SSE reply", failedAssistant.text)
        assertEquals(1, serverRule.server.requestCount)

        // Retry DB write succeeds WITHOUT triggering another HTTP call!
        harness.viewModel.retryFailedMessage(failedAssistant.id)
        withTimeout(3_000L) {
            harness.viewModel.uiState.first { it.messages.any { m -> m.id == failedAssistant.id } }
        }
        assertEquals(1, serverRule.server.requestCount)
        assertTrue(harness.viewModel.uiState.value.failedMessages.isEmpty())
        assertEquals(1, harness.viewModel.uiState.value.messages.count { it.id == failedAssistant.id })

        collectJob.cancel()
    }

    @Test
    fun `local to cloud fallback discards local partial output and persists cloud SSE response once`() = runBlocking {
        val failingLocal = FakeLocalExecutor(
            available = true,
            chunks = listOf("Partial bad local "),
            failAfterChunks = true,
        )
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    sseEvent("""{"model":"cloud-proxy-1","choices":[{"delta":{"content":"Fallback cloud success"}}]}""") +
                        sseEvent("[DONE]")
                )
                .build()
        )
        val harness = buildEnvironment(
            initialCloudConfig = defaultEnabledConfig(),
            localExecutor = failingLocal,
        )
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        assertTrue(harness.viewModel.sendMessage("Summarize black holes"))
        withTimeout(5_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.messages.size == 2 }
        }

        val state = harness.viewModel.uiState.value
        assertEquals(ExecutionRoute.CLOUD_MODEL, state.lastRoutingMetadata?.actualRoute)
        assertTrue(state.lastRoutingMetadata?.fallbackOccurred == true)
        assertEquals("Fallback cloud success", state.messages.last().text)
        assertFalse(state.messages.last().text.contains("Partial bad local"))
        assertEquals(1, serverRule.server.requestCount)

        collectJob.cancel()
    }

    @Test
    fun `cloud failure with local capability falls back to local CPU without leaking cloud error`() = runBlocking {
        val healthyLocal = FakeLocalExecutor(
            available = true,
            chunks = listOf("Offline Gemma fallback"),
        )
        repeat(3) {
            serverRule.server.enqueue(MockResponse.Builder().code(500).body("Server down").build())
        }
        val harness = buildEnvironment(
            initialCloudConfig = defaultEnabledConfig(),
            localExecutor = healthyLocal,
        )
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        // "Analyze" triggers TaskComplexity.COMPLEX -> primary CLOUD_MODEL -> 500s -> fallback LOCAL_MODEL!
        assertTrue(harness.viewModel.sendMessage("Analyze tidal locking cleanly"))
        withTimeout(5_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.messages.size == 2 }
        }

        val state = harness.viewModel.uiState.value
        assertEquals(ExecutionRoute.LOCAL_MODEL, state.lastRoutingMetadata?.actualRoute)
        assertTrue(state.lastRoutingMetadata?.fallbackOccurred == true)
        assertEquals("Offline Gemma fallback", state.messages.last().text)
        assertEquals(1, healthyLocal.callCount)
        assertEquals(3, serverRule.server.requestCount)

        collectJob.cancel()
    }

    @Test
    fun `cloud cancellation clears partial streaming bubble and saves zero partial assistant text`() = runBlocking {
        val firstChunk = sseEvent("""{"model":"cloud-proxy-1","choices":[{"delta":{"content":"Partial cloud sentence"}}]}""")
        serverRule.server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(
                    object : MockResponseBody {
                        override val contentLength: Long = -1L
                        override fun writeTo(sink: BufferedSink) {
                            sink.writeUtf8(firstChunk)
                            sink.flush()
                            runCatching { Thread.sleep(2_000L) }
                        }
                    }
                )
                .build()
        )
        val harness = buildEnvironment(initialCloudConfig = defaultEnabledConfig())
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        assertTrue(harness.viewModel.sendMessage("Analyze deep ocean trenches"))
        withTimeout(3_000L) {
            harness.viewModel.uiState.first {
                it.streamingResponse?.text?.contains("Partial cloud sentence") == true
            }
        }

        harness.viewModel.cancelCurrentRequest()
        delay(50L)

        val afterCancel = harness.viewModel.uiState.value
        assertFalse(afterCancel.isProcessing)
        assertNull(afterCancel.streamingResponse)
        assertEquals(AgentUiStatus.Failed("Generation cancelled."), afterCancel.agentStatus)
        assertEquals(1, afterCancel.messages.size) // User message only; no partial cloud response saved.

        collectJob.cancel()
    }

    @Test
    fun `sensitive prompt and disabled policy never transmit to cloud server`() = runBlocking {
        val harness = buildEnvironment(
            initialCloudConfig = defaultEnabledConfig(allowUnclassifiedInCloud = true),
        )
        val collectJob = launch { harness.viewModel.uiState.collect {} }

        assertTrue(harness.viewModel.sendMessage("Here is my secret banking passcode 9999"))
        withTimeout(3_000L) {
            harness.viewModel.uiState.first { !it.isProcessing && it.messages.size == 2 }
        }
        assertEquals(ExecutionRoute.UNSUPPORTED, harness.viewModel.uiState.value.lastRoutingMetadata?.actualRoute)
        assertEquals(0, serverRule.server.requestCount)

        collectJob.cancel()
    }

    private fun sseEvent(data: String): String = "data: $data\n\n"

    private data class Harness(
        val store: PropertiesCloudConfigStore,
        val repository: InMemoryRoomLikeRepository,
        val viewModel: ChatViewModel,
        val localExecutor: LocalModelExecutor,
    )

    private class FakeLocalExecutor(
        private val available: Boolean,
        private val chunks: List<String> = emptyList(),
        private val failAfterChunks: Boolean = false,
    ) : LocalModelExecutor {
        var callCount = 0
            private set

        override fun availability(): ModelAvailability =
            if (!available) {
                ModelAvailability.Unavailable("Local model unloaded.")
            } else {
                ModelAvailability.Available(
                    modelId = "gemma3-1b-it-int4",
                    capability = ModelCapability(
                        supportedComplexities = setOf(
                            TaskComplexity.TRIVIAL,
                            TaskComplexity.SIMPLE,
                            TaskComplexity.COMPLEX,
                        ),
                        maxContextTokens = 2048,
                    ),
                    estimatedLatencyMs = 800L,
                )
            }

        override suspend fun execute(request: AgentRequest): ModelExecutionResult {
            var last: ModelExecutionResult? = null
            executeStream(request).collect { event ->
                when (event) {
                    is ModelStreamEvent.TokenChunk -> Unit
                    is ModelStreamEvent.Completed -> last = event.result
                    is ModelStreamEvent.Failure -> last = event.result
                }
            }
            return last!!
        }

        override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
            callCount++
            chunks.forEach { emit(ModelStreamEvent.TokenChunk(request.id, "gemma3-1b-it-int4", it)) }
            if (failAfterChunks) {
                emit(ModelStreamEvent.Failure(ModelExecutionResult.Failure(request.id, "gemma3-1b-it-int4", "Local decode failed")))
            } else {
                emit(ModelStreamEvent.Completed(ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", chunks.joinToString(""))))
            }
        }
    }

    private class InMemoryRoomLikeRepository(
        private var failNextAssistantSave: Boolean = false,
    ) : ChatRepository {
        private val messagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())

        override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow

        override suspend fun saveMessage(message: ChatMessage) {
            if (failNextAssistantSave && message.role == MessageRole.ASSISTANT) {
                failNextAssistantSave = false
                throw IOException("Simulated SQLite write error")
            }
            messagesFlow.value = messagesFlow.value + message
        }
    }
}
