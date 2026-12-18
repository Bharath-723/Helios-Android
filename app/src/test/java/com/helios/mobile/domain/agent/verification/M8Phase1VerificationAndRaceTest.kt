package com.helios.mobile.domain.agent.verification

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor
import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.ExecutionApprovalToken
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.routing.model.RoutingReason
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AgentTool
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.ToolResult
import com.helios.mobile.domain.agent.tool.ToolResultMetadata
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.presentation.chat.AgentUiStatus
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class M8Phase1VerificationAndRaceTest {

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeChatRepository : ChatRepository {
        private val messagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())
        val savedMessages = mutableListOf<ChatMessage>()
        var failOnTextPrefix: String? = null
        var userSaveDelayGate: CompletableDeferred<Unit>? = null
        var assistantSaveDelayGate: CompletableDeferred<Unit>? = null

        override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow

        override suspend fun saveMessage(message: ChatMessage) {
            if (message.role == MessageRole.USER) {
                userSaveDelayGate?.await()
            } else {
                assistantSaveDelayGate?.await()
            }
            failOnTextPrefix?.let { prefix ->
                if (message.text.startsWith(prefix)) {
                    throw IOException("Simulated Room write error")
                }
            }
            savedMessages.add(message)
            messagesFlow.value = savedMessages.toList()
        }
    }

    private class StubTool(
        override val id: String,
        override val riskLevel: RiskLevel = RiskLevel.READ_ONLY,
        override val requiresConfirmation: Boolean = false,
        private val onExecute: suspend (String, ToolInput) -> ToolResult = { stepId, _ ->
            ToolResult.Success(stepId, id, "OK")
        },
    ) : AgentTool {
        override val description: String = "Stub $id"
        override suspend fun execute(stepId: String, input: ToolInput): ToolResult = onExecute(stepId, input)
    }

    // --- Concurrency & Cancellation Ownership Tests ---

    @Test
    fun cancelRequest1AndImmediatelySubmitRequest2_request1CannotMutateStateOrRoom() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repository = FakeChatRepository()
        val req1CleanupFinished = CompletableDeferred<Unit>()
        val req2Started = CompletableDeferred<Unit>()
        var req1SawCancelAndFinishedCleanup = false

        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                if (request.rawText == "Request 1") {
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (c: CancellationException) {
                        withContext(NonCancellable) {
                            // Delay cleanup past when cancel is triggered so request 2 already holds ownership.
                            delay(50L)
                            req1SawCancelAndFinishedCleanup = true
                            req1CleanupFinished.complete(Unit)
                        }
                        throw c
                    }
                } else {
                    req2Started.complete(Unit)
                    delay(100L)
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(
                                requestId = request.id,
                                planId = "p2",
                                output = "Fresh Response 2",
                                completedSteps = listOf(CompletedStep("s2", "tool2", "Fresh Response 2"))
                            )
                        )
                    )
                }
            }
        }

        val viewModel = ChatViewModel(repository, orchestrator)
        val collector = backgroundScope.launch(dispatcher) { viewModel.uiState.collect {} }

        assertTrue(viewModel.sendMessage("Request 1"))
        runCurrent()
        assertTrue(viewModel.uiState.value.isProcessing)

        // Cancel Request 1 and IMMEDIATELY submit Request 2 while Request 1 cleanup still runs.
        viewModel.cancelCurrentRequest()
        assertTrue(viewModel.uiState.value.isProcessing)
        assertTrue(viewModel.sendMessage("Request 2"))

        // Advance past Request 1 cleanup (50ms) while Request 2 is still running (100ms).
        testScheduler.advanceTimeBy(60L)
        runCurrent()
        assertTrue(req1SawCancelAndFinishedCleanup)
        assertTrue(req2Started.isCompleted)
        // Request 1 completion MUST NOT clear _isProcessing while Request 2 still runs!
        assertTrue(viewModel.uiState.value.isProcessing)

        // Finish Request 2.
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.isProcessing)
        assertEquals(
            listOf("Request 1", "Request 2", "Fresh Response 2"),
            repository.savedMessages.map { it.text }
        )
        collector.cancel()
    }

    @Test
    fun uncooperativeDelayedCompletionFailureAndRoomWriteFromRequest1_areIgnoredDuringRequest2() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repository = FakeChatRepository()
        val req1Hold = CompletableDeferred<Unit>()
        val req2Gate = CompletableDeferred<Unit>()
        var emitDelayedFailure = false

        // Simulates an uncooperative executor ignoring cancellation and trying to emit/write late.
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                if (request.rawText == "Stale 1") {
                    try {
                        req1Hold.await()
                    } catch (c: CancellationException) {
                        if (emitDelayedFailure) {
                            // Try to swallow/emit stale failure inside cancellation path.
                            emit(
                                AgentProgress.Failed(
                                    AgentResult.Failure(
                                        requestId = request.id,
                                        error = AgentError(AgentErrorCode.TOOL_EXECUTION_FAILED, "STALE FAILURE"),
                                        failureContext = FailureContext(AgentErrorCode.TOOL_EXECUTION_FAILED)
                                    )
                                )
                            )
                        } else {
                            // Try to emit stale completion right as cancellation hits.
                            emit(
                                AgentProgress.Completed(
                                    AgentResult.Success(
                                        requestId = request.id,
                                        planId = "p-stale",
                                        output = "STALE RESPONSE 1",
                                        completedSteps = emptyList()
                                    )
                                )
                            )
                        }
                        throw c
                    }
                } else {
                    req2Gate.await()
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(
                                requestId = request.id,
                                planId = "p-2",
                                output = "Current Response 2",
                                completedSteps = emptyList()
                            )
                        )
                    )
                }
            }
        }

        val viewModel = ChatViewModel(repository, orchestrator)
        val collector = backgroundScope.launch(dispatcher) { viewModel.uiState.collect {} }

        // Test 1: Delayed stale completion + Room write suppressed.
        assertTrue(viewModel.sendMessage("Stale 1"))
        viewModel.cancelCurrentRequest()
        assertTrue(viewModel.sendMessage("Current 2"))
        // While Current 2 is suspended on req2Gate, release Stale 1 (which tries to emit Completed -> Room save).
        req1Hold.complete(Unit)
        assertTrue(viewModel.uiState.value.isProcessing)
        assertTrue(repository.savedMessages.none { it.text == "STALE RESPONSE 1" })

        req2Gate.complete(Unit)
        assertEquals("Current Response 2", repository.savedMessages.last().text)
        assertFalse(viewModel.uiState.value.isProcessing)

        // Test 2: Delayed stale failure callback ignored during newer request.
        emitDelayedFailure = true
        val gate2 = CompletableDeferred<Unit>()
        val orchestrator2 = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                if (request.rawText == "Stale 1") {
                    try {
                        gate2.await()
                    } catch (c: CancellationException) {
                        emit(
                            AgentProgress.Failed(
                                AgentResult.Failure(
                                    requestId = request.id,
                                    error = AgentError(AgentErrorCode.TIMEOUT, "STALE FAILURE"),
                                    failureContext = FailureContext(AgentErrorCode.TIMEOUT, ExecutionRoute.TOOL_EXECUTION)
                                )
                            )
                        )
                        throw c
                    }
                } else {
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(request.id, "ok", "Clean 2", emptyList())
                        )
                    )
                }
            }
        }
        val repo2 = FakeChatRepository()
        val vm2 = ChatViewModel(repo2, orchestrator2)
        val c2 = backgroundScope.launch(dispatcher) { vm2.uiState.collect {} }
        assertTrue(vm2.sendMessage("Stale 1"))
        vm2.cancelCurrentRequest()
        assertTrue(vm2.sendMessage("Next 2"))
        gate2.complete(Unit)
        assertFalse(vm2.uiState.value.isProcessing)
        assertEquals(null, vm2.uiState.value.agentStatus)
        assertEquals("Clean 2", repo2.savedMessages.last().text)

        collector.cancel()
        c2.cancel()
    }

    @Test
    fun delayedRoomSaveFromCancelledRequest_isBlockedBeforeWrite() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repo = FakeChatRepository()
        val assistantGate = CompletableDeferred<Unit>()

        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                emit(
                    AgentProgress.Completed(
                        AgentResult.Success(request.id, "p1", "Reply for ${request.rawText}", emptyList())
                    )
                )
            }
        }

        val viewModel = ChatViewModel(repo, orchestrator)
        val collector = backgroundScope.launch(dispatcher) { viewModel.uiState.collect {} }

        // Block assistant Room save for Req 1.
        repo.assistantSaveDelayGate = assistantGate
        assertTrue(viewModel.sendMessage("First"))
        runCurrent()

        // Cancel Req 1 while stuck saving, and send Req 2.
        viewModel.cancelCurrentRequest()
        assertTrue(viewModel.sendMessage("Second"))
        runCurrent()

        // Open assistant gate: only Second should persist its assistant message!
        repo.assistantSaveDelayGate = null
        assistantGate.complete(Unit)
        advanceUntilIdle()

        val savedTexts = repo.savedMessages.map { it.text }
        assertFalse("Stale First reply must not persist", savedTexts.contains("Reply for First"))
        assertTrue(savedTexts.contains("Reply for Second"))
        collector.cancel()
    }

    @Test
    fun confirmationExecutionRacingWithCancellation_doesNotLeakOrCorruptSuccessor() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val repo = FakeChatRepository()
        val coordinator = InMemoryExecutionApprovalCoordinator(clockMs = { 1_000L })
        val confirmGate = CompletableDeferred<Unit>()
        val pendingConfirmation = PendingConfirmation(
            confirmationId = "conf-1",
            requestId = "req-1",
            stepId = "step-1",
            toolId = ClipboardWriteTool.TOOL_ID,
            actionSummary = "Copy requested text (5 chars) to clipboard.",
            targetDisplayName = "Clipboard (5 chars)",
            targetPackageName = "",
            targetActivityName = "",
            plan = TaskPlan("plan-1", "req-1", listOf(PlanStep("step-1", ClipboardWriteTool.TOOL_ID, ToolInput.ClipboardWrite("hello"), true)), "copy"),
            routingMetadata = RoutingMetadata(
                decision = RoutingDecision("req-1", ExecutionRoute.TOOL_EXECUTION, RoutingReason.TOOL_MATCHES_TASK, "ok", RoutingConstraints(), emptyList(), FallbackEligibility.Ineligible("none")),
                actualRoute = ExecutionRoute.TOOL_EXECUTION,
                actualExecutorId = ClipboardWriteTool.TOOL_ID,
                fallbackOccurred = false
            ),
            createdAtMs = 1_000L,
            warningNote = "This action will replace the current clipboard contents.",
            approveButtonLabel = "Approve & Copy"
        )

        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                if (request.rawText == "Copy hello to clipboard") {
                    coordinator.registerPending(pendingConfirmation)
                    emit(AgentProgress.ConfirmationRequired(pendingConfirmation))
                } else {
                    delay(50L)
                    emit(AgentProgress.Completed(AgentResult.Success(request.id, "p2", "Battery 80%", emptyList())))
                }
            }

            override fun executeConfirmed(
                pendingConfirmation: PendingConfirmation,
                approvalToken: ExecutionApprovalToken,
            ): Flow<AgentProgress> = flow {
                try {
                    confirmGate.await()
                } catch (c: CancellationException) {
                    emit(AgentProgress.Completed(AgentResult.Success(pendingConfirmation.requestId, "p1", "STALE CONFIRMED", emptyList())))
                    throw c
                }
            }
        }

        val viewModel = ChatViewModel(repo, orchestrator, approvalCoordinator = coordinator)
        val collector = backgroundScope.launch(dispatcher) { viewModel.uiState.collect {} }

        assertTrue(viewModel.sendMessage("Copy hello to clipboard"))
        advanceUntilIdle()
        assertNotNull(viewModel.uiState.value.pendingConfirmation)

        viewModel.approvePendingConfirmation("conf-1")
        runCurrent()
        assertTrue(viewModel.uiState.value.isProcessing)

        // Cancel confirmed action mid-flight and immediately submit next request.
        viewModel.cancelCurrentRequest()
        assertTrue(viewModel.sendMessage("What is my battery level?"))
        confirmGate.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.isProcessing)
        assertFalse(repo.savedMessages.any { it.text == "STALE CONFIRMED" })
        assertTrue(repo.savedMessages.any { it.text == "Battery 80%" })
        collector.cancel()
    }

    // --- Typed Error Taxonomy & FailureContext Tests ---

    @Test
    fun errorTaxonomy_preservesTimeoutExceptionCancellationVerificationLocalCloudAndFallbackContext() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))

        // 1. Tool timeout -> AgentErrorCode.TIMEOUT + READ_ONLY retryEligible = true
        val slowTool = StubTool(id = "slow_ro", riskLevel = RiskLevel.READ_ONLY) { stepId, _ ->
            delay(5_000L)
            ToolResult.Success(stepId, "slow_ro", "late")
        }
        val registry = DefaultToolRegistry(listOf(slowTool, StubTool("boom_tool") { _, _ -> throw IllegalStateException("boom") }))
        val adapter = DefaultToolExecutionAdapter(registry, DefaultExecutionPolicy(), DefaultResultVerifier(), maxSteps = 5, toolTimeoutMs = 30L)
        val timeoutRes = adapter.executePlan(
            AgentRequest("r-to", "check"),
            TaskPlan("p-to", "r-to", listOf(PlanStep("s1", "slow_ro")), "check"),
            null
        ) {} as AgentResult.Failure
        assertEquals(AgentErrorCode.TIMEOUT, timeoutRes.error.code)
        assertEquals(ExecutionRoute.TOOL_EXECUTION, timeoutRes.failureContext?.originatingRoute)
        assertTrue(timeoutRes.failureContext?.retryEligible == true)

        // 2. Runtime exception -> TOOL_EXECUTION_FAILED
        val boomRes = adapter.executePlan(
            AgentRequest("r-ex", "check"),
            TaskPlan("p-ex", "r-ex", listOf(PlanStep("s1", "boom_tool")), "check"),
            null
        ) {} as AgentResult.Failure
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, boomRes.error.code)
        assertEquals("s1", boomRes.failureContext?.failedStepId)

        // 3. Explicit CancellationException propagates cleanly
        val cancelAdapter = DefaultToolExecutionAdapter(
            DefaultToolRegistry(listOf(StubTool("cancel_tool") { _, _ -> throw CancellationException("User stop") })),
            DefaultExecutionPolicy(),
            DefaultResultVerifier(),
            maxSteps = 5
        )
        var cancelledPropagated = false
        try {
            cancelAdapter.executePlan(
                AgentRequest("r-c", "c"),
                TaskPlan("p-c", "r-c", listOf(PlanStep("s1", "cancel_tool")), "c"),
                null
            ) {}
        } catch (_: CancellationException) {
            cancelledPropagated = true
        }
        assertTrue(cancelledPropagated)

        // 4. Local, Cloud, and Fallback FailureContext preserved through orchestrator -> ChatViewModel UI state
        val localFailExecutor = object : LocalModelExecutor {
            override fun availability(): ModelAvailability = ModelAvailability.Available(
                "local-gemma",
                ModelCapability(setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE), 2048),
                200L
            )
            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Failure(request.id, "local-gemma", "Local OOM failure")
        }
        val cloudTimeoutExecutor = object : CloudModelExecutor {
            override fun availability(): ModelAvailability = ModelAvailability.Available(
                "cloud-gemini",
                ModelCapability(setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX), 32768),
                500L
            )
            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Failure(request.id, "cloud-gemini", "Cloud request timed out", isTimeout = true)
        }
        val analyzer = object : RequestAnalyzer {
            override fun analyze(request: AgentRequest, planningResult: PlanningResult): RoutingRequest =
                RoutingRequest(request.id, request.rawText, TaskComplexity.SIMPLE, PrivacyLevel.PUBLIC, 16, hasMatchingTool = false)
        }
        val fallbackOrch = DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult =
                    PlanningResult.NoToolMatch(TaskIntent(IntentCategory.UNSUPPORTED, request.rawText, IntentSupport.Unsupported("none")), "none")
            },
            toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            requestAnalyzer = analyzer,
            routingContextProvider = DefaultRoutingContextProvider(
                localModelExecutor = localFailExecutor,
                cloudModelExecutor = cloudTimeoutExecutor,
                networkStatusProvider = object : NetworkStatusProvider {
                    override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available()
                },
                defaultConstraints = RoutingConstraints(allowCloudProcessing = true, allowFallback = true)
            ),
            localModelExecutor = localFailExecutor,
            cloudModelExecutor = cloudTimeoutExecutor,
        )

        val repo = FakeChatRepository()
        val vm = ChatViewModel(repo, fallbackOrch)
        val c = backgroundScope.launch { vm.uiState.collect {} }
        assertTrue(vm.sendMessage("Summarize"))
        advanceUntilIdle()
        val uiStatus = vm.uiState.value.agentStatus as AgentUiStatus.Failed
        val failureContext = vm.uiState.value.lastFailureContext
        assertEquals(AgentErrorCode.TIMEOUT, failureContext?.code)
        assertEquals(ExecutionRoute.CLOUD_MODEL, failureContext?.originatingRoute)
        assertTrue(failureContext?.fallbackAttempted == true)
        assertTrue(uiStatus.errorMessage.contains("LOCAL_MODEL"))
        assertTrue(uiStatus.errorMessage.contains("CLOUD_MODEL"))
        c.cancel()
    }

    // --- Deterministic Result Verification Tests ---

    @Test
    fun resultVerifier_validatesTypedLaunchClipboardDeviceBatteryNetworkAndInstalledApps() {
        val verifier = DefaultResultVerifier()

        // launch_app: matching vs mismatched package
        val launchTool = StubTool(LaunchAppTool.TOOL_ID, RiskLevel.MEDIUM, requiresConfirmation = true)
        val launchStep = PlanStep(
            "s-launch",
            LaunchAppTool.TOOL_ID,
            ToolInput.LaunchApp("Settings", "com.android.settings", "com.android.settings.Settings"),
            requiresConfirmation = true
        )
        assertTrue(
            verifier.verify(
                launchStep,
                launchTool,
                ToolResult.Success(
                    "s-launch",
                    LaunchAppTool.TOOL_ID,
                    "Launched Settings (com.android.settings).",
                    ToolResultMetadata.LaunchApp("com.android.settings", "com.android.settings.Settings")
                )
            ) is VerificationResult.Verified
        )
        val wrongPkg = verifier.verify(
            launchStep,
            launchTool,
            ToolResult.Success(
                "s-launch",
                LaunchAppTool.TOOL_ID,
                "Launched Wrong (com.wrong.app).",
                ToolResultMetadata.LaunchApp("com.wrong.app", "com.wrong.app.Main")
            )
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, wrongPkg.error.code)

        // clipboard_write: exact char count accepted, mismatched count rejected without exposing secret text
        val clipTool = StubTool(ClipboardWriteTool.TOOL_ID, RiskLevel.MEDIUM, requiresConfirmation = true)
        val secret = "VerySecretText!"
        val clipStep = PlanStep(
            "s-clip",
            ClipboardWriteTool.TOOL_ID,
            ToolInput.ClipboardWrite(secret),
            requiresConfirmation = true
        )
        assertTrue(
            verifier.verify(
                clipStep,
                clipTool,
                ToolResult.Success(
                    "s-clip",
                    ClipboardWriteTool.TOOL_ID,
                    "Copied 15 character(s) to the Android clipboard (previous clipboard contents replaced).",
                    ToolResultMetadata.ClipboardWrite(15)
                )
            ) is VerificationResult.Verified
        )
        val wrongCount = verifier.verify(
            clipStep,
            clipTool,
            ToolResult.Success(
                "s-clip",
                ClipboardWriteTool.TOOL_ID,
                "Copied 7 character(s) to the Android clipboard.",
                ToolResultMetadata.ClipboardWrite(7)
            )
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, wrongCount.error.code)
        assertFalse(wrongCount.error.message.contains(secret))

        // device_info missing required fields rejected
        val devTool = StubTool(DeviceInfoTool.TOOL_ID)
        val devStep = PlanStep("s-dev", DeviceInfoTool.TOOL_ID, ToolInput.DeviceInfoQuery(DeviceInfoAspect.OVERVIEW))
        val badDev = verifier.verify(
            devStep,
            devTool,
            ToolResult.Success(
                "s-dev",
                DeviceInfoTool.TOOL_ID,
                "Some unformatted text",
                ToolResultMetadata.DeviceInfo(DeviceInfoAspect.OVERVIEW, "", "RMX3521", "14", 34, 8)
            )
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, badDev.error.code)

        // battery_status invalid percentage (> 100) rejected
        val batTool = StubTool(BatteryStatusTool.TOOL_ID)
        val batStep = PlanStep("s-bat", BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL))
        val badBat = verifier.verify(
            batStep,
            batTool,
            ToolResult.Success("s-bat", BatteryStatusTool.TOOL_ID, "Battery level is 105%", ToolResultMetadata.BatteryStatus(BatteryQueryAspect.LEVEL, 105))
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, badBat.error.code)

        // network_status missing required fields (legacy) rejected
        val netTool = StubTool(NetworkStatusTool.TOOL_ID)
        val netStep = PlanStep("s-net", NetworkStatusTool.TOOL_ID, ToolInput.NetworkQuery(NetworkQueryAspect.WIFI))
        val badNet = verifier.verify(
            netStep,
            netTool,
            ToolResult.Success("s-net", NetworkStatusTool.TOOL_ID, "Unknown unstructured string")
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, badNet.error.code)

        // installed_apps inconsistent counts rejected
        val appsTool = StubTool(InstalledAppsTool.TOOL_ID)
        val appsStep = PlanStep("s-apps", InstalledAppsTool.TOOL_ID, ToolInput.InstalledAppsQuery())
        val badApps = verifier.verify(
            appsStep,
            appsTool,
            ToolResult.Success("s-apps", InstalledAppsTool.TOOL_ID, "Installed launchable applications (5):", ToolResultMetadata.InstalledApps(5, 0))
        ) as VerificationResult.Rejected
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, badApps.error.code)
    }
}
