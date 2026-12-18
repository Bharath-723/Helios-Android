package com.helios.mobile.domain.agent.memory

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.execution.ToolExecutionOutcome
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RoutingContextProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.NetworkTransportKind
import com.helios.mobile.domain.agent.tool.PowerSource
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.domain.repository.MessageSaveOutcome
import com.helios.mobile.domain.repository.TaskExecutionRepository
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class M8Phase3_1OutboxAndRecoveryTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun scenarioG_localAndCloudModelTerminalCommitFailure_neverEmitsFalseCompletion() = runTest {
        for (isCloud in listOf(false, true)) {
            val ledger = ConfigurableOutboxTaskRepository(failCompletedOutboxCommit = true)
            val orchestrator = createModelOrchestrator(isCloud = isCloud, ledger = ledger)

            val events = orchestrator.execute(
                AgentRequest(id = "req-g-$isCloud", rawText = "Explain gravity briefly", userMessageId = "u-1")
            ).toList()

            assertFalse(events.any { it is AgentProgress.Completed })
            val failed = events.filterIsInstance<AgentProgress.Failed>().single()
            assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, failed.result.error.code)
            assertEquals(ExecutionTaskStatus.FAILED, ledger.getTask("req-g-$isCloud")?.status)
            assertEquals(0, ledger.getPendingResponsesSnapshot().size)
        }
    }

    @Test
    fun scenarioG_lostTransactionAckAfterModelCommit_reconcilesTruthfullyAsCompleted() = runTest {
        val ledger = ConfigurableOutboxTaskRepository(throwAfterCommittedCompletedOutbox = true)
        val orchestrator = createModelOrchestrator(isCloud = true, ledger = ledger)

        val events = orchestrator.execute(
            AgentRequest(id = "req-g-ack", rawText = "Summarize Moon phases", userMessageId = "u-ack")
        ).toList()

        assertFalse(events.any { it is AgentProgress.Failed })
        val completed = events.filterIsInstance<AgentProgress.Completed>().single()
        assertEquals("Cloud verified output", completed.result.output)
        assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask("req-g-ack")?.status)
        assertNotNull(ledger.getPendingResponse("req-g-ack"))
    }

    @Test
    fun scenarioH_databaseUnavailableBeforeAndAfterExecution_failsClosedAndHandlesUncertainty() = runTest {
        // 1. DB failure before execution blocks tool invocation completely.
        val gateway = FakeGateway()
        val unavailableBeforeLedger = ConfigurableOutboxTaskRepository(failBeginExecuting = true)
        val adapterBefore = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = unavailableBeforeLedger,
        )
        val req1 = AgentRequest(id = "req-h1", rawText = "device info", userMessageId = "u1")
        val plan1 = TaskPlan(
            id = "p1",
            requestId = req1.id,
            explanation = "device info",
            steps = listOf(PlanStep(id = "s1", toolId = DeviceInfoTool.TOOL_ID)),
        )
        val res1 = adapterBefore.executePlan(req1, plan1, null) {}
        assertTrue(res1 is AgentResult.Failure)
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, (res1 as AgentResult.Failure).error.code)
        assertEquals(0, gateway.deviceInfoCalls)

        // 2. DB failure after read-only tool returns DURABLE_STATE_FAILURE (not false Success).
        val failAfterRoLedger = ConfigurableOutboxTaskRepository(failCompletedOutboxCommit = true)
        val adapterAfterRo = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = failAfterRoLedger,
        )
        val req2 = AgentRequest(id = "req-h2", rawText = "device info", userMessageId = "u2")
        val plan2 = TaskPlan(
            id = "p2",
            requestId = req2.id,
            explanation = "device info",
            steps = listOf(PlanStep(id = "s1", toolId = DeviceInfoTool.TOOL_ID)),
        )
        val res2 = adapterAfterRo.executePlan(req2, plan2, null) {}
        assertTrue(res2 is AgentResult.Failure)
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, (res2 as AgentResult.Failure).error.code)
        assertEquals(1, gateway.deviceInfoCalls)

        // 3. DB failure after non-idempotent launch_app produces UNCERTAIN_OUTCOME without retry.
        val failAfterLaunchLedger = ConfigurableOutboxTaskRepository(failCompletedOutboxCommit = true)
        val coord = InMemoryExecutionApprovalCoordinator()
        val adapterAfterLaunch = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coord,
            taskExecutionRepository = failAfterLaunchLedger,
        )
        val req3 = AgentRequest(id = "req-h3", rawText = "open settings", userMessageId = "u3")
        val plan3 = TaskPlan(
            id = "p3",
            requestId = req3.id,
            explanation = "open settings",
            steps = listOf(
                PlanStep(
                    id = "s1",
                    toolId = LaunchAppTool.TOOL_ID,
                    input = ToolInput.LaunchApp("Settings", "com.android.settings", ".Settings"),
                    requiresConfirmation = true,
                )
            ),
        )
        val pending = (adapterAfterLaunch.executePlanOrRequestConfirmation(req3, plan3, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val token = (coord.approveFromUser(pending.confirmationId, pending.requestId, pending.stepId, pending.toolId)
            as ApprovalIssueResult.Approved).token
        val res3 = adapterAfterLaunch.executeConfirmedStep(pending, token) {}
        assertTrue(res3 is AgentResult.Failure)
        assertEquals(AgentErrorCode.UNCERTAIN_OUTCOME, (res3 as AgentResult.Failure).error.code)
        assertEquals(false, res3.failureContext?.retryEligible)
        assertEquals(1, gateway.launchCalls)
    }

    @Test
    fun startupAutoFlush_attemptsAtMostOncePerProcess_andManualRetrySavesWithoutRerun() = runTest {
        val chatRepo = SimpleChatRepo()
        val ledger = ConfigurableOutboxTaskRepository(
            linkedChatRepo = chatRepo,
            failFlushCount = 1,
        )
        ledger.seedCompletedWithPending(
            requestId = "req-startup-1",
            responseText = "Recovered assistant reply from crashed save",
            createdAt = 1_000L,
        )
        var orchestratorRuns = 0
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult {
                    orchestratorRuns++
                    return PlanningResult.NoToolMatch(
                        TaskIntent(IntentCategory.UNSUPPORTED, request.rawText, IntentSupport.Unsupported("none")),
                        "none",
                    )
                }
            },
            toolRegistry = DefaultToolRegistry(emptyList()),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            taskExecutionRepository = ledger,
        )
        val coordinator = StartupRecoveryCoordinator(ledger)

        // First VM init triggers exactly 1 auto-flush attempt which fails -> stays in outbox.
        val vm1 = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = orchestrator,
            taskExecutionRepository = ledger,
            startupRecoveryCoordinator = coordinator,
        )
        val job1 = launch { vm1.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(1, ledger.flushCalls)
        assertEquals(1, vm1.uiState.value.pendingAssistantResponses.size)
        assertEquals(1, vm1.uiState.value.pendingAssistantResponses.single().attemptCount)
        assertEquals(0, orchestratorRuns)
        job1.cancel()

        // Second VM in the same OS process must NOT make another automatic attempt.
        val vm2 = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = orchestrator,
            taskExecutionRepository = ledger,
            startupRecoveryCoordinator = coordinator,
        )
        val job2 = launch { vm2.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(1, ledger.flushCalls)
        assertEquals(1, vm2.uiState.value.pendingAssistantResponses.size)

        // User explicitly clicks Retry Save -> succeeds cleanly with zero orchestrator/tool execution.
        vm2.retryPendingResponse("req-startup-1")
        advanceUntilIdle()

        assertEquals(2, ledger.flushCalls)
        assertTrue(vm2.uiState.value.pendingAssistantResponses.isEmpty())
        assertEquals(1, chatRepo.observeMessages().first().size)
        assertEquals("Recovered assistant reply from crashed save", chatRepo.observeMessages().first().single().text)
        assertEquals(0, orchestratorRuns)
        job2.cancel()
    }

    @Test
    fun chatRepository_saveMessageIdempotent_rejectsConflictingContentForExistingId() = runTest {
        val repo = SimpleChatRepo()
        val id = AssistantMessageIds.forRequest("req-conflict")
        repo.saveMessageIdempotent(
            ChatMessage(id = id, text = "Original reply", role = MessageRole.ASSISTANT, createdAt = 100L)
        )

        val sameOutcome = repo.saveMessageIdempotent(
            ChatMessage(id = id, text = "Original reply", role = MessageRole.ASSISTANT, createdAt = 100L)
        )
        assertEquals(MessageSaveOutcome.ALREADY_PERSISTED, sameOutcome)

        assertThrows(MessageContentConflictException::class.java) {
            kotlinx.coroutines.runBlocking {
                repo.saveMessageIdempotent(
                    ChatMessage(id = id, text = "Conflicting text", role = MessageRole.ASSISTANT, createdAt = 100L)
                )
            }
        }
    }

    private fun createModelOrchestrator(
        isCloud: Boolean,
        ledger: TaskExecutionRepository,
    ): DefaultAgentOrchestrator {
        val localCap = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
            maxContextTokens = 4096,
        )
        val cloudCap = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
            maxContextTokens = 32768,
        )
        val localExec = object : LocalModelExecutor {
            override fun availability(): ModelAvailability =
                if (!isCloud) ModelAvailability.Available("gemma-test", localCap, estimatedLatencyMs = 200L)
                else ModelAvailability.Unavailable("local disabled")

            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Success(request.id, "gemma-test", "Local verified output")
        }
        val cloudExec = object : CloudModelExecutor {
            override fun availability(): ModelAvailability =
                if (isCloud) ModelAvailability.Available("gemini-test", cloudCap, estimatedLatencyMs = 300L)
                else ModelAvailability.Unavailable("cloud disabled")

            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Success(request.id, "gemini-test", "Cloud verified output")
        }
        val contextProvider = object : RoutingContextProvider {
            override fun currentContext(): RoutingContext = RoutingContext(
                localModel = localExec.availability(),
                cloudModel = cloudExec.availability(),
                network = if (isCloud) NetworkAvailability.Available(isMetered = false)
                else NetworkAvailability.Unavailable("offline"),
                constraints = RoutingConstraints(
                    allowCloudProcessing = isCloud,
                    allowUnclassifiedInCloud = isCloud,
                ),
            )
        }
        return DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult = PlanningResult.NoToolMatch(
                    TaskIntent(IntentCategory.UNSUPPORTED, request.rawText, IntentSupport.Unsupported("general")),
                    "General model query",
                )
            },
            toolRegistry = DefaultToolRegistry(emptyList()),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            requestAnalyzer = RuleBasedRequestAnalyzer(),
            cahraRouter = DefaultCahraRouter(),
            routingContextProvider = contextProvider,
            localModelExecutor = localExec,
            cloudModelExecutor = cloudExec,
            taskExecutionRepository = ledger,
        )
    }

    private class SimpleChatRepo : ChatRepository {
        private val list = MutableStateFlow<List<ChatMessage>>(emptyList())
        override fun observeMessages(): Flow<List<ChatMessage>> = list
        override suspend fun saveMessage(message: ChatMessage) {
            list.value = list.value + message
        }
    }

    private class FakeGateway : SystemToolsGateway {
        var deviceInfoCalls = 0
        var launchCalls = 0

        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> {
            deviceInfoCalls++
            return SystemReadResult.Success(
                DeviceInfoSnapshot(
                    manufacturer = "Realme",
                    brand = "realme",
                    model = "RMX3521",
                    androidVersion = "14",
                    sdkInt = 34,
                    securityPatch = "2024-01-01",
                    supportedAbis = listOf("arm64-v8a"),
                    totalRamBytes = 8_000_000_000L,
                    availableRamBytes = 4_000_000_000L,
                    lowMemory = false,
                    internalStorageTotalBytes = 128_000_000_000L,
                    internalStorageAvailableBytes = 64_000_000_000L,
                    cpuCores = 8,
                )
            )
        }

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            launchCalls++
            return AppLaunchOutcome.Launched(InstalledAppSummary("Settings", packageName, activityName))
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome =
            ClipboardWriteOutcome.Failed("unused")
    }

    private class ConfigurableOutboxTaskRepository(
        private val linkedChatRepo: SimpleChatRepo? = null,
        private val failBeginExecuting: Boolean = false,
        private val failCompletedOutboxCommit: Boolean = false,
        private val throwAfterCommittedCompletedOutbox: Boolean = false,
        private var failFlushCount: Int = 0,
    ) : TaskExecutionRepository {
        private val tasks = linkedMapOf<String, TaskExecutionRecord>()
        private val steps = linkedMapOf<String, MutableList<StepExecutionRecord>>()
        private val pending = linkedMapOf<String, PendingAssistantResponseRecord>()
        private val pendingFlow = MutableStateFlow<List<PendingAssistantResponseRecord>>(emptyList())
        private val tasksFlow = MutableStateFlow<List<TaskExecutionRecord>>(emptyList())
        var flushCalls = 0

        fun seedCompletedWithPending(requestId: String, responseText: String, createdAt: Long) {
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = "u-$requestId",
                route = "TOOL_EXECUTION",
                status = ExecutionTaskStatus.COMPLETED,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                toolIds = listOf("device_info"),
                stepCount = 1,
                completedStepCount = 1,
                createdAt = createdAt,
                updatedAt = createdAt,
            )
            pending[requestId] = PendingAssistantResponseRecord(
                requestId = requestId,
                messageId = AssistantMessageIds.forRequest(requestId),
                userMessageId = "u-$requestId",
                responseText = responseText,
                role = MessageRole.ASSISTANT,
                route = "TOOL_EXECUTION",
                toolIds = listOf("device_info"),
                createdAt = createdAt,
                updatedAt = createdAt,
            )
            refreshFlows()
        }

        override suspend fun recordPlanningStarted(requestId: String, userMessageId: String?, createdAt: Long) {
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = userMessageId,
                status = ExecutionTaskStatus.PLANNING,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                createdAt = createdAt,
                updatedAt = createdAt,
            )
            refreshFlows()
        }

        override suspend fun recordAwaitingConfirmation(
            requestId: String,
            userMessageId: String?,
            route: String?,
            sideEffectClass: ExecutionSideEffectClass,
            step: StepExecutionRecord,
            updatedAt: Long,
        ) {
            val prev = tasks[requestId]
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = prev?.userMessageId ?: userMessageId,
                route = route,
                status = ExecutionTaskStatus.AWAITING_CONFIRMATION,
                sideEffectClass = sideEffectClass,
                toolIds = listOf(step.toolId),
                stepCount = 1,
                createdAt = prev?.createdAt ?: updatedAt,
                updatedAt = updatedAt,
            )
            steps[requestId] = mutableListOf(step)
            refreshFlows()
        }

        override suspend fun beginWriteAheadExecution(
            requestId: String,
            userMessageId: String?,
            route: String?,
            sideEffectClass: ExecutionSideEffectClass,
            steps: List<StepExecutionRecord>,
            updatedAt: Long,
        ) {
            if (failBeginExecuting) throw IOException("DB unavailable")
            val prev = tasks[requestId]
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = prev?.userMessageId ?: userMessageId,
                route = route ?: prev?.route,
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = sideEffectClass,
                toolIds = steps.map { it.toolId },
                stepCount = steps.size,
                createdAt = prev?.createdAt ?: updatedAt,
                updatedAt = updatedAt,
            )
            this.steps[requestId] = steps.toMutableList()
            refreshFlows()
        }

        override suspend fun markStepExecuting(requestId: String, stepId: String, updatedAt: Long) {}

        override suspend fun recordStepResult(
            requestId: String,
            stepId: String,
            status: StepExecutionStatus,
            completedStepCount: Int,
            sanitizedSummary: String?,
            errorCode: String?,
            updatedAt: Long,
        ) {
            val list = steps[requestId] ?: return
            val idx = list.indexOfFirst { it.stepId == stepId }
            if (idx >= 0) {
                list[idx] = list[idx].copy(status = status, errorCode = errorCode, updatedAt = updatedAt)
            }
            tasks[requestId]?.let { tasks[requestId] = it.copy(completedStepCount = completedStepCount, updatedAt = updatedAt) }
            refreshFlows()
        }

        override suspend fun commitTerminalStatus(
            requestId: String,
            targetStatus: ExecutionTaskStatus,
            completedStepCount: Int?,
            errorCode: String?,
            errorSummary: String?,
            updatedAt: Long,
        ) {
            val cur = tasks[requestId] ?: return
            if (cur.status.isTerminal) return
            ExecutionStateMachine.validateTransition(cur.status, targetStatus)
            tasks[requestId] = cur.copy(
                status = targetStatus,
                completedStepCount = completedStepCount ?: cur.completedStepCount,
                errorCode = errorCode,
                errorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                updatedAt = updatedAt,
            )
            refreshFlows()
        }

        override suspend fun commitCompletedWithPendingResponse(
            requestId: String,
            pendingResponse: PendingAssistantResponseRecord,
            completedStepId: String?,
            completedStepSummary: String?,
            completedStepCount: Int?,
            updatedAt: Long,
        ) {
            if (failCompletedOutboxCommit) {
                throw IOException("Simulated completed outbox DB fault")
            }
            val cur = tasks[requestId] ?: error("Missing task $requestId")
            ExecutionStateMachine.validateTransition(cur.status, ExecutionTaskStatus.COMPLETED)
            tasks[requestId] = cur.copy(
                status = ExecutionTaskStatus.COMPLETED,
                completedStepCount = completedStepCount ?: cur.completedStepCount,
                errorCode = null,
                errorSummary = null,
                updatedAt = updatedAt,
            )
            pending[requestId] = pendingResponse
            refreshFlows()
            if (throwAfterCommittedCompletedOutbox) {
                throw IOException("Simulated lost ack after commit")
            }
        }

        override suspend fun commitPendingResponseToChat(
            requestId: String,
            expectedText: String?,
            nowMillis: Long,
        ): PendingResponseFlushResult {
            flushCalls++
            if (failFlushCount > 0) {
                failFlushCount--
                throw IOException("Simulated flush failure")
            }
            val row = pending[requestId] ?: return PendingResponseFlushResult.MissingPending(
                requestId,
                AssistantMessageIds.forRequest(requestId),
            )
            val msg = ChatMessage(
                id = row.messageId,
                text = row.responseText,
                role = row.role,
                createdAt = row.createdAt,
            )
            linkedChatRepo?.saveMessageIdempotent(msg)
            pending.remove(requestId)
            refreshFlows()
            return PendingResponseFlushResult.Persisted(msg)
        }

        override suspend fun recordPendingResponseSaveFailure(
            requestId: String,
            errorCode: String,
            errorSummary: String,
            updatedAt: Long,
        ) {
            pending[requestId]?.let {
                pending[requestId] = it.copy(
                    attemptCount = it.attemptCount + 1,
                    lastErrorCode = errorCode,
                    lastErrorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                    updatedAt = updatedAt,
                )
            }
            refreshFlows()
        }

        override fun observePendingResponses(): Flow<List<PendingAssistantResponseRecord>> = pendingFlow
        override suspend fun getPendingResponsesSnapshot(): List<PendingAssistantResponseRecord> = pending.values.toList()
        override suspend fun getPendingResponse(requestId: String): PendingAssistantResponseRecord? = pending[requestId]
        override suspend fun recordUncertainOutcomeBestEffort(requestId: String, stepId: String?, errorSummary: String, updatedAt: Long) {
            tasks[requestId]?.let {
                if (it.status == ExecutionTaskStatus.EXECUTING) {
                    tasks[requestId] = it.copy(status = ExecutionTaskStatus.UNCERTAIN_OUTCOME, updatedAt = updatedAt)
                }
            }
            refreshFlows()
        }
        override suspend fun reconcileInterruptedTasks(nowMillis: Long): List<TaskExecutionRecord> = emptyList()
        override fun observeRecoveryTasks(): Flow<List<TaskExecutionRecord>> = tasksFlow.map { emptyList() }
        override suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long) {}
        override suspend fun getTask(requestId: String): TaskExecutionRecord? = tasks[requestId]
        override suspend fun getStepsForTask(requestId: String): List<StepExecutionRecord> = steps[requestId].orEmpty()
        override suspend fun pruneOldTerminalTasks(maxRetained: Int): Int = 0

        private fun refreshFlows() {
            pendingFlow.value = pending.values.toList()
            tasksFlow.value = tasks.values.toList()
        }
    }
}
