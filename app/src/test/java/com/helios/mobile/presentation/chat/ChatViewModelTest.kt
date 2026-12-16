package com.helios.mobile.presentation.chat

import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.routing.model.RoutingReason
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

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
    fun initialState_isLoadingUntilRepositoryEmitsFirstValue() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val viewModel = ChatViewModel(repository, FakeAgentOrchestrator())

        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        assertTrue(viewModel.uiState.value.isLoading)
        assertTrue(viewModel.uiState.value.messages.isEmpty())

        repository.emit(emptyList())

        assertFalse(viewModel.uiState.value.isLoading)
        assertTrue(viewModel.uiState.value.messages.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun sendMessage_blankText_rejectsWithoutSavingOrRunningAgent() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val orchestrator = FakeAgentOrchestrator()
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertFalse(viewModel.sendMessage(""))
        assertEquals(ChatViewModel.EMPTY_MESSAGE_ERROR, viewModel.uiState.value.validationError)

        assertFalse(viewModel.sendMessage("   \n\t  "))
        assertEquals(ChatViewModel.EMPTY_MESSAGE_ERROR, viewModel.uiState.value.validationError)
        assertTrue(repository.savedMessages.isEmpty())
        assertEquals(0, orchestrator.invocationCount)

        viewModel.clearValidationError()
        assertNull(viewModel.uiState.value.validationError)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_supportedRequest_persistsUserAndAssistantAndEmitsRoutingAndProgress() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var streamInvocations = 0
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                streamInvocations++
                return progressStream
            }
        }
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        val accepted = viewModel.sendMessage("  What can you do?  ")

        assertTrue(accepted)
        assertEquals(1, streamInvocations)
        assertTrue(viewModel.uiState.value.isProcessing)

        val decision = sampleDecision(ExecutionRoute.TOOL_EXECUTION, RoutingReason.TOOL_MATCHES_TASK)

        progressStream.emit(AgentProgress.UnderstandingRequest)
        assertEquals(
            AgentUiStatus.Processing("Understanding request..."),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.PlanningTask)
        assertEquals(
            AgentUiStatus.Processing("Planning task..."),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.RoutingTask)
        assertEquals(
            AgentUiStatus.Processing("Selecting execution route (CAHRA)..."),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.Routed(decision))
        assertEquals(
            AgentUiStatus.Processing("Route selected: TOOL_EXECUTION"),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.ValidatingPlan)
        assertEquals(
            AgentUiStatus.Processing("Validating plan..."),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.ExecutingStep(1, 1, "capability_info"))
        assertEquals(
            AgentUiStatus.Processing("Executing step 1/1 (capability_info)..."),
            viewModel.uiState.value.agentStatus
        )

        progressStream.emit(AgentProgress.VerifyingResult(1, 1, "capability_info"))
        assertEquals(
            AgentUiStatus.Processing("Verifying result (capability_info)..."),
            viewModel.uiState.value.agentStatus
        )

        val metadata = RoutingMetadata(
            decision = decision,
            actualRoute = ExecutionRoute.TOOL_EXECUTION,
            actualExecutorId = "capability_info",
            fallbackOccurred = false
        )
        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = "req-1",
                    planId = "plan-1",
                    output = "Capability summary",
                    completedSteps = listOf(
                        CompletedStep("step-1", "capability_info", "Capability summary")
                    ),
                    routingMetadata = metadata
                )
            )
        )

        val messages = viewModel.uiState.value.messages
        assertEquals(2, messages.size)
        assertEquals(MessageRole.USER, messages[0].role)
        assertEquals("What can you do?", messages[0].text)
        assertEquals(MessageRole.ASSISTANT, messages[1].role)
        assertEquals("Capability summary", messages[1].text)
        assertNotEquals(messages[0].id, messages[1].id)

        assertFalse(viewModel.uiState.value.isProcessing)
        assertNull(viewModel.uiState.value.agentStatus)
        assertEquals(metadata, viewModel.uiState.value.lastRoutingMetadata)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_modelRouteFallbackProgress_exposesFallbackRoutingMetadata() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = progressStream
        }
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("Summarize text"))

        val decision = sampleDecision(ExecutionRoute.LOCAL_MODEL, RoutingReason.LOCAL_MODEL_SUITABLE)
        progressStream.emit(AgentProgress.Routed(decision))
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.CLOUD_MODEL, "cloud-llm", isFallback = true))
        assertEquals(
            AgentUiStatus.Processing("Fallback route: CLOUD_MODEL (cloud-llm)..."),
            viewModel.uiState.value.agentStatus
        )

        val metadata = RoutingMetadata(
            decision = decision,
            actualRoute = ExecutionRoute.CLOUD_MODEL,
            actualExecutorId = "cloud-llm",
            fallbackOccurred = true
        )
        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = "req-fb",
                    planId = "route-cloud",
                    output = "Fallback response",
                    completedSteps = listOf(CompletedStep("m", "cloud-llm", "Fallback response")),
                    routingMetadata = metadata
                )
            )
        )

        val state = viewModel.uiState.value
        assertNotNull(state.lastRoutingMetadata)
        assertTrue(state.lastRoutingMetadata?.fallbackOccurred == true)
        assertEquals(ExecutionRoute.CLOUD_MODEL, state.lastRoutingMetadata?.actualRoute)
        assertEquals("Fallback response", state.messages[1].text)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_unsupportedRequest_persistsGuidanceAndExposesUnsupportedStatus() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val orchestrator = FakeAgentOrchestrator(
            mode = FakeAgentOrchestrator.Mode.UNSUPPORTED
        )
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("Open YouTube"))

        val state = viewModel.uiState.value
        assertEquals(2, state.messages.size)
        assertEquals(MessageRole.USER, state.messages[0].role)
        assertEquals(MessageRole.ASSISTANT, state.messages[1].role)
        assertTrue(state.messages[1].text.contains("Unsupported test task"))
        assertTrue(state.agentStatus is AgentUiStatus.Unsupported)
        assertFalse(state.isProcessing)

        viewModel.clearAgentStatus()
        assertNull(viewModel.uiState.value.agentStatus)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_orchestrationFailure_preservesConversationHistory() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val existing = ChatMessage(id = "old-1", text = "Earlier message", role = MessageRole.USER)
        repository.savedMessages.add(existing)

        val orchestrator = FakeAgentOrchestrator(mode = FakeAgentOrchestrator.Mode.FAILURE)
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(repository.savedMessages.toList())

        assertTrue(viewModel.sendMessage("Trigger failure"))

        val state = viewModel.uiState.value
        assertEquals(2, state.messages.size)
        assertEquals(listOf("Earlier message", "Trigger failure"), state.messages.map { it.text })
        assertEquals(AgentUiStatus.Failed("Orchestration error"), state.agentStatus)
        assertFalse(state.isProcessing)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_unexpectedOrchestratorException_preservesHistoryAndResetsProcessing() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val orchestrator = FakeAgentOrchestrator(mode = FakeAgentOrchestrator.Mode.THROW_EXCEPTION)
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("Hello"))

        val state = viewModel.uiState.value
        assertEquals(1, state.messages.size)
        assertFalse(state.isProcessing)
        assertEquals(AgentUiStatus.Failed("Unexpected engine crash"), state.agentStatus)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_rapidDoubleSubmission_preventsDuplicateOrchestration() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repository = FakeChatRepository()
        val orchestrator = FakeAgentOrchestrator(gate = gate)
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        val firstAccepted = viewModel.sendMessage("What can you do?")
        assertTrue(firstAccepted)
        assertTrue(viewModel.uiState.value.isProcessing)

        val secondAccepted = viewModel.sendMessage("What can you do?")
        assertFalse(secondAccepted)
        assertEquals(1, orchestrator.invocationCount)

        gate.complete(Unit)

        assertFalse(viewModel.uiState.value.isProcessing)
        assertEquals(2, viewModel.uiState.value.messages.size)
        assertEquals(1, orchestrator.invocationCount)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_assistantWriteFailure_preservesExactResponseAndRetriesWithoutReRunningTool() = runTest(testDispatcher) {
        val repository = FakeChatRepository().apply {
            failOnRole = MessageRole.ASSISTANT
        }
        val orchestrator = FakeAgentOrchestrator()
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("What can you do?"))

        val stateAfterFailure = viewModel.uiState.value
        assertEquals(1, orchestrator.invocationCount)
        assertEquals(1, stateAfterFailure.messages.size)
        assertEquals(MessageRole.USER, stateAfterFailure.messages.single().role)
        assertNull(stateAfterFailure.agentStatus)
        assertEquals(ChatViewModel.WRITE_ERROR_MESSAGE, stateAfterFailure.storageError)
        assertEquals(1, stateAfterFailure.failedMessages.size)

        val failedAssistant = stateAfterFailure.failedMessages.single()
        assertEquals(MessageRole.ASSISTANT, failedAssistant.role)
        assertEquals("Capability summary", failedAssistant.text)

        repository.failOnRole = null
        viewModel.retryFailedMessage(failedAssistant.id)

        val stateAfterRetry = viewModel.uiState.value
        assertEquals(1, orchestrator.invocationCount)
        assertTrue(stateAfterRetry.failedMessages.isEmpty())
        assertNull(stateAfterRetry.storageError)
        assertEquals(2, stateAfterRetry.messages.size)
        assertEquals(failedAssistant.id, stateAfterRetry.messages[1].id)
        assertEquals("Capability summary", stateAfterRetry.messages[1].text)
        collectJob.cancel()
    }

    @Test
    fun sendMessage_userWriteFailure_preservesFailedMessageAndRetriesWithoutRunningAgent() = runTest(testDispatcher) {
        val repository = FakeChatRepository().apply {
            failOnRole = MessageRole.USER
        }
        val orchestrator = FakeAgentOrchestrator()
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("Unsaved prompt"))
        assertEquals(0, orchestrator.invocationCount)

        val failed = viewModel.uiState.value.failedMessages.single()
        assertEquals(MessageRole.USER, failed.role)

        repository.failOnRole = null
        viewModel.retryFailedMessage(failed.id)

        assertEquals(0, orchestrator.invocationCount)
        assertTrue(viewModel.uiState.value.failedMessages.isEmpty())
        assertEquals(1, viewModel.uiState.value.messages.size)
        collectJob.cancel()
    }

    @Test
    fun dismissFailedMessage_removesPendingRecoveryItem() = runTest(testDispatcher) {
        val repository = FakeChatRepository().apply {
            failOnRole = MessageRole.USER
        }
        val viewModel = ChatViewModel(repository, FakeAgentOrchestrator())
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }
        repository.emit(emptyList())

        viewModel.sendMessage("Recover me")
        val failedId = viewModel.uiState.value.failedMessages.single().id

        viewModel.dismissFailedMessage(failedId)
        assertTrue(viewModel.uiState.value.failedMessages.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun observeMessages_readFailure_setsStorageErrorWithoutCrashing() = runTest(testDispatcher) {
        val failingRepository = object : ChatRepository {
            override fun observeMessages(): Flow<List<ChatMessage>> = flow {
                throw IllegalStateException("Simulated database read failure")
            }

            override suspend fun saveMessage(message: ChatMessage) = Unit
        }
        val viewModel = ChatViewModel(failingRepository, FakeAgentOrchestrator())
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertTrue(state.messages.isEmpty())
        assertEquals(ChatViewModel.READ_ERROR_MESSAGE, state.storageError)

        viewModel.clearStorageError()
        assertNull(viewModel.uiState.value.storageError)
        collectJob.cancel()
    }

    @Test
    fun cancelCurrentRequest_stopsProcessingAndPreservesHistory() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val gate = CompletableDeferred<Unit>()
        val orchestrator = FakeAgentOrchestrator(gate = gate)
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect {}
        }

        repository.emit(emptyList())
        assertTrue(viewModel.sendMessage("Tell me a story"))
        assertTrue(viewModel.uiState.value.isProcessing)

        viewModel.cancelCurrentRequest()

        assertFalse(viewModel.uiState.value.isProcessing)
        assertEquals(AgentUiStatus.Failed("Generation cancelled."), viewModel.uiState.value.agentStatus)
        assertEquals(1, viewModel.uiState.value.messages.size)
        assertEquals(MessageRole.USER, viewModel.uiState.value.messages.single().role)

        collectJob.cancel()
    }

    @Test
    fun streaming_firstTokenImmediateDisplay_and50msBatchingWithoutChunkLoss() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var capturedRequest: AgentRequest? = null
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                capturedRequest = request
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        repository.emit(emptyList())
        runCurrent()

        assertTrue(viewModel.sendMessage("Capital of France?"))
        runCurrent()
        val reqId = capturedRequest!!.id

        progressStream.emit(
            AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4")
        )
        runCurrent()

        val startingBubble = viewModel.uiState.value.streamingResponse
        assertNotNull(startingBubble)
        assertEquals(StreamingStatus.STARTING, startingBubble!!.status)
        assertEquals("", startingBubble.text)
        val expectedAssistantId = startingBubble.assistantMessageId

        // First chunk displays immediately without waiting 50 ms.
        progressStream.emit(
            AgentProgress.ModelTokenDelta(reqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "Paris ")
        )
        runCurrent()
        assertEquals("Paris ", viewModel.uiState.value.streamingResponse?.text)
        assertEquals(StreamingStatus.STREAMING, viewModel.uiState.value.streamingResponse?.status)

        // Rapid subsequent deltas stay buffered inside the 50 ms window.
        advanceTimeBy(15)
        progressStream.emit(
            AgentProgress.ModelTokenDelta(reqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "is ")
        )
        advanceTimeBy(15)
        progressStream.emit(
            AgentProgress.ModelTokenDelta(reqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "in France.")
        )
        runCurrent()
        assertEquals("Paris ", viewModel.uiState.value.streamingResponse?.text)

        // At 50 ms total elapsed (20 ms more), all buffered deltas flush in exact order.
        advanceTimeBy(20)
        runCurrent()
        assertEquals("Paris is in France.", viewModel.uiState.value.streamingResponse?.text)
        assertEquals(expectedAssistantId, viewModel.uiState.value.streamingResponse?.assistantMessageId)

        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = reqId,
                    planId = "route-local_model",
                    output = "Paris is in France.",
                    completedSteps = listOf(CompletedStep("s", "gemma3-1b-it-int4", "Paris is in France.")),
                )
            )
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.streamingResponse)
        assertEquals(2, state.messages.size)
        assertEquals(expectedAssistantId, state.messages[1].id)
        assertEquals("Paris is in France.", state.messages[1].text)
        assertEquals(1, state.messages.count { it.role == MessageRole.ASSISTANT })

        collectJob.cancel()
    }

    @Test
    fun streaming_reconcilesAuthoritativeOutput_andPreventsSimultaneousDuplicateBubble() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val saveGate = CompletableDeferred<Unit>()
        val messagesFlow = MutableSharedFlow<List<ChatMessage>>(replay = 1)
        val savedMessages = mutableListOf<ChatMessage>()
        val gatedRepo = object : ChatRepository {
            override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow
            override suspend fun saveMessage(message: ChatMessage) {
                if (message.role == MessageRole.ASSISTANT) {
                    savedMessages.add(message)
                    // Simulate Room invalidation tracker emitting persisted row BEFORE saveMessage returns.
                    messagesFlow.emit(savedMessages.toList())
                    saveGate.await()
                } else {
                    savedMessages.add(message)
                    messagesFlow.emit(savedMessages.toList())
                }
            }
        }
        val progressStream = MutableSharedFlow<AgentProgress>()
        var capturedReqId = ""
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                capturedReqId = request.id
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = gatedRepo,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        messagesFlow.emit(emptyList())
        runCurrent()

        viewModel.sendMessage("Prompt")
        runCurrent()
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4"))
        runCurrent()
        val assistantId = viewModel.uiState.value.streamingResponse!!.assistantMessageId

        // Stream raw untrimmed text; verifier output returns canonical trimmed response.
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "  Draft "))
        runCurrent()
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "output  "))
        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = capturedReqId,
                    planId = "route-local",
                    output = "Draft output (verified)",
                    completedSteps = listOf(CompletedStep("m", "gemma3-1b-it-int4", "Draft output (verified)")),
                )
            )
        )
        runCurrent()

        // While saveMessage is still paused, persisted message is visible and streaming bubble is ALREADY suppressed!
        val midState = viewModel.uiState.value
        assertNull(midState.streamingResponse)
        assertEquals(1, midState.messages.count { it.role == MessageRole.ASSISTANT })
        assertEquals(assistantId, midState.messages[1].id)
        assertEquals("Draft output (verified)", midState.messages[1].text)

        saveGate.complete(Unit)
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.streamingResponse)

        collectJob.cancel()
    }

    @Test
    fun streaming_fallbackClearsPrimaryPartialOutput_andPreservesAssistantMessageId() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var capturedReqId = ""
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                capturedReqId = request.id
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        repository.emit(emptyList())
        runCurrent()

        viewModel.sendMessage("Analyze complex topic")
        runCurrent()
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "local-gemma", isFallback = false))
        runCurrent()
        val assistantId = viewModel.uiState.value.streamingResponse!!.assistantMessageId

        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "local-gemma", "Unreliable partial"))
        advanceTimeBy(10)
        // Buffered un-flushed tail from primary too.
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "local-gemma", " tail"))
        runCurrent()

        // Fallback begins: must cancel primary timer, clear primary partial text, and keep exact assistantMessageId!
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.CLOUD_MODEL, "cloud-llm", isFallback = true))
        runCurrent()
        val fallbackBubble = viewModel.uiState.value.streamingResponse!!
        assertEquals(assistantId, fallbackBubble.assistantMessageId)
        assertEquals("", fallbackBubble.text)
        assertTrue(fallbackBubble.isFallback)

        // Advance time well past 50 ms: primary buffered tail must NEVER leak into fallback!
        advanceTimeBy(100)
        runCurrent()
        assertEquals("", viewModel.uiState.value.streamingResponse?.text)

        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.CLOUD_MODEL, "cloud-llm", "Authoritative cloud answer", isFallback = true))
        runCurrent()
        assertEquals("Authoritative cloud answer", viewModel.uiState.value.streamingResponse?.text)

        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = capturedReqId,
                    planId = "route-cloud-fallback",
                    output = "Authoritative cloud answer",
                    completedSteps = listOf(CompletedStep("m", "cloud-llm", "Authoritative cloud answer")),
                )
            )
        )
        advanceUntilIdle()

        val persisted = viewModel.uiState.value.messages[1]
        assertEquals(assistantId, persisted.id)
        assertEquals("Authoritative cloud answer", persisted.text)
        assertNull(viewModel.uiState.value.streamingResponse)

        collectJob.cancel()
    }

    @Test
    fun streaming_cancellation_clearsStreamingStateAndCancelsFlushTimers() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var capturedReqId = ""
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                capturedReqId = request.id
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        repository.emit(emptyList())
        runCurrent()

        viewModel.sendMessage("Long essay")
        runCurrent()
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4"))
        runCurrent()
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "First chunk "))
        runCurrent()
        advanceTimeBy(15)
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "pending chunk"))
        runCurrent()

        viewModel.cancelCurrentRequest()
        advanceTimeBy(200)
        runCurrent()

        val state = viewModel.uiState.value
        assertNull(state.streamingResponse)
        assertFalse(state.isProcessing)
        assertEquals(1, state.messages.size)
        assertEquals(MessageRole.USER, state.messages.single().role)
        assertEquals(AgentUiStatus.Failed("Generation cancelled."), state.agentStatus)

        collectJob.cancel()
    }

    @Test
    fun streaming_failure_discardsIncompletePreviewAndPreservesUserPrompt() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var capturedReqId = ""
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                capturedReqId = request.id
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        repository.emit(emptyList())
        runCurrent()

        viewModel.sendMessage("Fail midway")
        runCurrent()
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4"))
        runCurrent()
        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "Partial unverified text"))
        runCurrent()
        assertNotNull(viewModel.uiState.value.streamingResponse)

        progressStream.emit(
            AgentProgress.Failed(
                AgentResult.Failure(
                    requestId = capturedReqId,
                    error = AgentError(AgentErrorCode.VERIFICATION_FAILED, "Verification rejected")
                )
            )
        )
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertNull(state.streamingResponse)
        assertEquals(1, state.messages.size)
        assertEquals("Fail midway", state.messages.single().text)
        assertEquals(AgentUiStatus.Failed("Verification rejected"), state.agentStatus)

        collectJob.cancel()
    }

    @Test
    fun streaming_assistantPersistenceFailure_preservesMessageIdAndRetriesWithoutReRunningModel() = runTest {
        val schedulerDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(schedulerDispatcher)

        val repository = FakeChatRepository().apply {
            failOnRole = MessageRole.ASSISTANT
        }
        val progressStream = MutableSharedFlow<AgentProgress>()
        var invocations = 0
        var capturedReqId = ""
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> {
                invocations++
                capturedReqId = request.id
                return progressStream
            }
        }
        val viewModel = ChatViewModel(
            chatRepository = repository,
            agentOrchestrator = orchestrator,
            batchIntervalMs = 50L,
            monotonicClockMs = testScheduler::currentTime,
            batchDispatcher = schedulerDispatcher,
        )
        val collectJob = backgroundScope.launch(schedulerDispatcher) {
            viewModel.uiState.collect {}
        }
        runCurrent()
        repository.emit(emptyList())
        runCurrent()

        viewModel.sendMessage("Save recovery")
        runCurrent()
        progressStream.emit(AgentProgress.ExecutingModel(ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4"))
        runCurrent()
        val expectedId = viewModel.uiState.value.streamingResponse!!.assistantMessageId

        progressStream.emit(AgentProgress.ModelTokenDelta(capturedReqId, ExecutionRoute.LOCAL_MODEL, "gemma3-1b-it-int4", "Completed stream"))
        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = capturedReqId,
                    planId = "route-local",
                    output = "Completed stream",
                    completedSteps = listOf(CompletedStep("s", "gemma3-1b-it-int4", "Completed stream")),
                )
            )
        )
        advanceUntilIdle()

        val failedState = viewModel.uiState.value
        assertNull(failedState.streamingResponse)
        assertEquals(1, invocations)
        assertEquals(1, failedState.failedMessages.size)
        assertEquals(expectedId, failedState.failedMessages.single().id)
        assertEquals("Completed stream", failedState.failedMessages.single().text)

        repository.failOnRole = null
        viewModel.retryFailedMessage(expectedId)
        advanceUntilIdle()

        val recoveredState = viewModel.uiState.value
        assertEquals(1, invocations)
        assertTrue(recoveredState.failedMessages.isEmpty())
        assertEquals(2, recoveredState.messages.size)
        assertEquals(expectedId, recoveredState.messages[1].id)
        assertEquals("Completed stream", recoveredState.messages[1].text)

        collectJob.cancel()
    }

    @Test
    fun toolExecution_neverCreatesStreamingResponse() = runTest(testDispatcher) {
        val repository = FakeChatRepository()
        val progressStream = MutableSharedFlow<AgentProgress>()
        var sawStreaming = false
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = progressStream
        }
        val viewModel = ChatViewModel(repository, orchestrator)
        val collectJob = backgroundScope.launch(testDispatcher) {
            viewModel.uiState.collect { state ->
                if (state.streamingResponse != null) {
                    sawStreaming = true
                }
            }
        }
        repository.emit(emptyList())

        assertTrue(viewModel.sendMessage("What can you do?"))
        progressStream.emit(AgentProgress.ExecutingStep(1, 1, "capability_info"))
        progressStream.emit(AgentProgress.VerifyingResult(1, 1, "capability_info"))
        progressStream.emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = "req-tool",
                    planId = "plan-tool",
                    output = "Tool capability output",
                    completedSteps = listOf(CompletedStep("s", "capability_info", "Tool capability output")),
                )
            )
        )

        assertFalse(sawStreaming)
        assertNull(viewModel.uiState.value.streamingResponse)
        assertEquals("Tool capability output", viewModel.uiState.value.messages[1].text)

        collectJob.cancel()
    }

    private fun sampleDecision(route: ExecutionRoute, reason: RoutingReason): RoutingDecision =
        RoutingDecision(
            requestId = "req-1",
            selectedRoute = route,
            primaryReason = reason,
            explanation = "Selected $route",
            appliedConstraints = RoutingConstraints(),
            rejectedRoutes = emptyList(),
            fallbackEligibility = FallbackEligibility.Ineligible("Test")
        )

    private class FakeChatRepository : ChatRepository {
        private val messagesFlow = MutableSharedFlow<List<ChatMessage>>(replay = 1)
        val savedMessages = mutableListOf<ChatMessage>()
        var failOnRole: MessageRole? = null

        suspend fun emit(messages: List<ChatMessage>) {
            messagesFlow.emit(messages)
        }

        override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow

        override suspend fun saveMessage(message: ChatMessage) {
            if (failOnRole == message.role) {
                throw IOException("Simulated write failure for ${message.role}")
            }
            savedMessages.add(message)
            messagesFlow.emit(savedMessages.toList())
        }
    }

    private class FakeAgentOrchestrator(
        private val mode: Mode = Mode.SUCCESS,
        private val gate: CompletableDeferred<Unit>? = null
    ) : AgentOrchestrator {

        enum class Mode {
            SUCCESS,
            UNSUPPORTED,
            FAILURE,
            THROW_EXCEPTION
        }

        var invocationCount: Int = 0
            private set

        override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
            invocationCount++
            emit(AgentProgress.UnderstandingRequest)
            emit(AgentProgress.PlanningTask)
            gate?.await()

            when (mode) {
                Mode.SUCCESS -> {
                    emit(AgentProgress.RoutingTask)
                    emit(AgentProgress.ValidatingPlan)
                    emit(AgentProgress.ExecutingStep(1, 1, "capability_info"))
                    emit(AgentProgress.VerifyingResult(1, 1, "capability_info"))
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(
                                requestId = request.id,
                                planId = "plan-1",
                                output = "Capability summary",
                                completedSteps = listOf(
                                    CompletedStep("step-1", "capability_info", "Capability summary")
                                )
                            )
                        )
                    )
                }

                Mode.UNSUPPORTED -> {
                    emit(
                        AgentProgress.Unsupported(
                            AgentResult.Unsupported(
                                requestId = request.id,
                                reason = "Unsupported test task",
                                suggestedGuidance = "Ask \"What can you do?\"."
                            )
                        )
                    )
                }

                Mode.FAILURE -> {
                    emit(
                        AgentProgress.Failed(
                            AgentResult.Failure(
                                requestId = request.id,
                                error = AgentError(
                                    code = AgentErrorCode.TOOL_EXECUTION_FAILED,
                                    message = "Orchestration error"
                                )
                            )
                        )
                    )
                }

                Mode.THROW_EXCEPTION -> {
                    throw IllegalStateException("Unexpected engine crash")
                }
            }
        }
    }
}
