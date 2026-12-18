package com.helios.mobile.domain.agent.memory

import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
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
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.NetworkTransportKind
import com.helios.mobile.domain.agent.tool.PowerSource
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.domain.repository.TaskExecutionRepository
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class M8Phase2LedgerAndRecoveryTest {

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
    fun stateMachine_enforcesAllowedAndForbiddenTransitions() {
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.PLANNING, ExecutionTaskStatus.EXECUTING))
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.PLANNING, ExecutionTaskStatus.AWAITING_CONFIRMATION))
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.AWAITING_CONFIRMATION, ExecutionTaskStatus.EXECUTING))
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.AWAITING_CONFIRMATION, ExecutionTaskStatus.CANCELLED))
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.EXECUTING, ExecutionTaskStatus.COMPLETED))
        assertTrue(ExecutionStateMachine.canTransition(ExecutionTaskStatus.EXECUTING, ExecutionTaskStatus.UNCERTAIN_OUTCOME))

        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.AWAITING_CONFIRMATION, ExecutionTaskStatus.COMPLETED))
        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.PLANNING, ExecutionTaskStatus.UNCERTAIN_OUTCOME))
        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.COMPLETED, ExecutionTaskStatus.EXECUTING))
        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.INTERRUPTED, ExecutionTaskStatus.COMPLETED))
        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.UNCERTAIN_OUTCOME, ExecutionTaskStatus.COMPLETED))
        assertFalse(ExecutionStateMachine.canTransition(ExecutionTaskStatus.CANCELLED, ExecutionTaskStatus.EXECUTING))

        assertThrows(IllegalStateException::class.java) {
            ExecutionStateMachine.validateTransition(
                ExecutionTaskStatus.COMPLETED,
                ExecutionTaskStatus.EXECUTING,
            )
        }
    }

    @Test
    fun sideEffectClassification_separatesReadOnlyAndNonIdempotentTools() {
        val gateway = FakeSystemToolsGateway()
        assertEquals(ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT, CapabilityInfoTool().sideEffectClass)
        assertEquals(ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT, DeviceInfoTool(gateway).sideEffectClass)
        assertEquals(ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT, BatteryStatusTool(gateway).sideEffectClass)
        assertEquals(ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT, NetworkStatusTool(gateway).sideEffectClass)
        assertEquals(ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT, InstalledAppsTool(gateway).sideEffectClass)

        assertEquals(ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT, LaunchAppTool(gateway).sideEffectClass)
        assertEquals(ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT, ClipboardWriteTool(gateway).sideEffectClass)
    }

    @Test
    fun confirmedSideEffect_whenWriteAheadPersistFails_neverInvokesTool() = runTest {
        val gateway = FakeSystemToolsGateway()
        val ledger = InMemoryTaskExecutionRepository(failBeginExecuting = true)
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val registry = DefaultToolRegistry(listOf(ClipboardWriteTool(gateway), LaunchAppTool(gateway)))
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coordinator,
            taskExecutionRepository = ledger,
        )

        val request = AgentRequest(id = "req-wa-fail", rawText = "copy secret", userMessageId = "msg-1")
        val plan = TaskPlan(
            id = "plan-1",
            requestId = request.id,
            explanation = "Copy requested text to clipboard",
            steps = listOf(
                PlanStep(
                    id = "step-1",
                    toolId = ClipboardWriteTool.TOOL_ID,
                    input = ToolInput.ClipboardWrite("super-secret-token-never-log"),
                    requiresConfirmation = true,
                )
            ),
        )

        val outcome = adapter.executePlanOrRequestConfirmation(
            request = request,
            plan = plan,
            routingMetadata = null,
            onProgress = {},
        )
        assertTrue(outcome is ToolExecutionOutcome.AwaitingConfirmation)
        val pending = (outcome as ToolExecutionOutcome.AwaitingConfirmation).confirmation

        val issueResult = coordinator.approveFromUser(
            confirmationId = pending.confirmationId,
            expectedRequestId = pending.requestId,
            expectedStepId = pending.stepId,
            expectedToolId = pending.toolId,
        )
        assertTrue(issueResult is ApprovalIssueResult.Approved)
        val token = (issueResult as ApprovalIssueResult.Approved).token

        val result = adapter.executeConfirmedStep(
            pendingConfirmation = pending,
            approvalToken = token,
            onProgress = {},
        )

        assertTrue(result is AgentResult.Failure)
        val failure = result as AgentResult.Failure
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, failure.error.code)
        assertEquals(false, failure.failureContext?.retryEligible)
        assertEquals(0, gateway.clipboardWriteCalls)
        assertEquals(0, gateway.launchCalls)
    }

    @Test
    fun confirmedSideEffect_whenTerminalCommitFailsAfterExecution_reportsUncertainOutcomeWithoutRetry() = runTest {
        val gateway = FakeSystemToolsGateway()
        val ledger = InMemoryTaskExecutionRepository(failTerminalCommit = true)
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val registry = DefaultToolRegistry(listOf(LaunchAppTool(gateway)))
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coordinator,
            taskExecutionRepository = ledger,
        )

        val request = AgentRequest(id = "req-term-fail", rawText = "open settings", userMessageId = "msg-2")
        val plan = TaskPlan(
            id = "plan-2",
            requestId = request.id,
            explanation = "Launch Settings",
            steps = listOf(
                PlanStep(
                    id = "step-1",
                    toolId = LaunchAppTool.TOOL_ID,
                    input = ToolInput.LaunchApp("Settings", "com.android.settings", ".Settings"),
                    requiresConfirmation = true,
                )
            ),
        )

        val pending = (adapter.executePlanOrRequestConfirmation(request, plan, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val token = (coordinator.approveFromUser(
            confirmationId = pending.confirmationId,
            expectedRequestId = pending.requestId,
            expectedStepId = pending.stepId,
            expectedToolId = pending.toolId,
        ) as ApprovalIssueResult.Approved).token

        val result = adapter.executeConfirmedStep(pending, token) {}

        assertTrue(result is AgentResult.Failure)
        val failure = result as AgentResult.Failure
        assertEquals(AgentErrorCode.UNCERTAIN_OUTCOME, failure.error.code)
        assertEquals(false, failure.failureContext?.retryEligible)
        assertEquals(1, gateway.launchCalls)
        val persisted = ledger.getTask("req-term-fail")
        assertNotNull(persisted)
        assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, persisted?.status)
    }

    @Test
    fun privacyCheck_clipboardPayloadNeverStoredInLedger() = runTest {
        val gateway = FakeSystemToolsGateway()
        val ledger = InMemoryTaskExecutionRepository()
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val registry = DefaultToolRegistry(listOf(ClipboardWriteTool(gateway)))
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coordinator,
            taskExecutionRepository = ledger,
        )

        val secretText = "PRIVATE_API_TOKEN_987654321"
        val request = AgentRequest(id = "req-priv", rawText = "copy $secretText", userMessageId = "msg-p")
        val plan = TaskPlan(
            id = "plan-p",
            requestId = request.id,
            explanation = "Copy requested text",
            steps = listOf(
                PlanStep(
                    id = "step-1",
                    toolId = ClipboardWriteTool.TOOL_ID,
                    input = ToolInput.ClipboardWrite(secretText),
                    requiresConfirmation = true,
                )
            ),
        )

        val pending = (adapter.executePlanOrRequestConfirmation(request, plan, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val token = (coordinator.approveFromUser(
            confirmationId = pending.confirmationId,
            expectedRequestId = pending.requestId,
            expectedStepId = pending.stepId,
            expectedToolId = pending.toolId,
        ) as ApprovalIssueResult.Approved).token

        val result = adapter.executeConfirmedStep(pending, token) {}
        assertTrue(result is AgentResult.Success)

        val task = ledger.getTask(request.id)!!
        val steps = ledger.getStepsForTask(request.id)
        val serializedLedgerDump = buildString {
            append(task.toString())
            steps.forEach { append(it.toString()) }
        }
        assertFalse(serializedLedgerDump.contains(secretText))
    }

    @Test
    fun startupRecovery_reconcilesAllNonTerminalRowsIdempotently_andNeverRunsTools() = runTest {
        val priorProcessLedger = InMemoryTaskExecutionRepository()
        priorProcessLedger.seedPreExisting(
            TaskExecutionRecord(
                requestId = "r-plan",
                status = ExecutionTaskStatus.PLANNING,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                toolIds = emptyList(),
                createdAt = 100L,
                updatedAt = 100L,
            ),
            TaskExecutionRecord(
                requestId = "r-confirm",
                status = ExecutionTaskStatus.AWAITING_CONFIRMATION,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf("launch_app"),
                stepCount = 1,
                createdAt = 200L,
                updatedAt = 200L,
            ),
            TaskExecutionRecord(
                requestId = "r-ro-exec",
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                toolIds = listOf("battery_status"),
                stepCount = 1,
                createdAt = 300L,
                updatedAt = 300L,
            ),
            TaskExecutionRecord(
                requestId = "r-se-exec",
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf("clipboard_write"),
                stepCount = 1,
                createdAt = 400L,
                updatedAt = 400L,
            ),
            TaskExecutionRecord(
                requestId = "r-done",
                status = ExecutionTaskStatus.COMPLETED,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                toolIds = listOf("device_info"),
                stepCount = 1,
                completedStepCount = 1,
                createdAt = 50L,
                updatedAt = 50L,
            ),
        )

        val coordinator = StartupRecoveryCoordinator(priorProcessLedger, nowProvider = { 9_000L })
        val firstRun = coordinator.reconcileOnStartup()
        val secondRun = coordinator.reconcileOnStartup()

        assertEquals(4, firstRun.size)
        assertTrue(secondRun.isEmpty())

        assertEquals(ExecutionTaskStatus.INTERRUPTED, priorProcessLedger.getTask("r-plan")?.status)
        assertEquals(ExecutionTaskStatus.CANCELLED, priorProcessLedger.getTask("r-confirm")?.status)
        assertEquals(true, priorProcessLedger.getTask("r-confirm")?.recoveryDismissed)
        assertEquals(ExecutionTaskStatus.INTERRUPTED, priorProcessLedger.getTask("r-ro-exec")?.status)
        assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, priorProcessLedger.getTask("r-se-exec")?.status)
        assertEquals(ExecutionTaskStatus.COMPLETED, priorProcessLedger.getTask("r-done")?.status)

        val recoveryNoticeIds = priorProcessLedger.observeRecoveryTasks().first().map { it.requestId }.toSet()
        assertEquals(setOf("r-plan", "r-ro-exec", "r-se-exec"), recoveryNoticeIds)
    }

    @Test
    fun chatViewModel_surfacesRecoveryNoticesWithoutAutoReplayOrRestoredConfirmations_andDismissesCleanly() = runTest {
        val chatRepo = FakeChatRepository()
        val ledger = InMemoryTaskExecutionRepository()
        ledger.seedPreExisting(
            TaskExecutionRecord(
                requestId = "crash-ro",
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                toolIds = listOf("network_status"),
                stepCount = 1,
                createdAt = 10L,
                updatedAt = 10L,
            ),
            TaskExecutionRecord(
                requestId = "crash-se",
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf("launch_app"),
                stepCount = 1,
                createdAt = 20L,
                updatedAt = 20L,
            ),
            TaskExecutionRecord(
                requestId = "crash-confirm",
                status = ExecutionTaskStatus.AWAITING_CONFIRMATION,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf("clipboard_write"),
                stepCount = 1,
                createdAt = 30L,
                updatedAt = 30L,
            ),
        )
        var orchestratorInvokeCount = 0
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult {
                    orchestratorInvokeCount++
                    return PlanningResult.NoToolMatch(
                        intent = TaskIntent(
                            category = IntentCategory.UNSUPPORTED,
                            extractedTask = request.rawText,
                            support = IntentSupport.Unsupported("none"),
                        ),
                        reason = "none",
                    )
                }
            },
            toolRegistry = DefaultToolRegistry(emptyList()),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            taskExecutionRepository = ledger,
        )

        val vm = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = orchestrator,
            taskExecutionRepository = ledger,
        )
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        val initialState = vm.uiState.value
        assertEquals(0, orchestratorInvokeCount)
        assertNull(initialState.pendingConfirmation)
        assertTrue(initialState.messages.isEmpty())
        assertEquals(2, initialState.recoveryTasks.size)
        assertEquals(
            setOf(ExecutionTaskStatus.INTERRUPTED, ExecutionTaskStatus.UNCERTAIN_OUTCOME),
            initialState.recoveryTasks.map { it.status }.toSet(),
        )

        vm.dismissRecoveryNotice("crash-se")
        advanceUntilIdle()
        assertEquals(listOf("crash-ro"), vm.uiState.value.recoveryTasks.map { it.requestId })

        collectJob.cancel()
    }

    @Test
    fun chatViewModel_generationOwnershipPreventsStaleLedgerOrMessageOverwriteOnConcurrentCancel() = runTest {
        val chatRepo = FakeChatRepository()
        val ledger = InMemoryTaskExecutionRepository()
        val firstGate = CompletableDeferred<Unit>()
        val orchestrator = object : AgentOrchestrator {
            override fun execute(request: AgentRequest): Flow<AgentProgress> = flow {
                emit(AgentProgress.UnderstandingRequest)
                if (request.rawText == "first") {
                    firstGate.await()
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(
                                requestId = request.id,
                                planId = "p1",
                                output = "STALE_FIRST_RESPONSE",
                                completedSteps = emptyList(),
                            )
                        )
                    )
                } else {
                    emit(
                        AgentProgress.Completed(
                            AgentResult.Success(
                                requestId = request.id,
                                planId = "p2",
                                output = "FRESH_SECOND_RESPONSE",
                                completedSteps = emptyList(),
                            )
                        )
                    )
                }
            }
        }

        val vm = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = orchestrator,
            taskExecutionRepository = ledger,
        )
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        assertTrue(vm.sendMessage("first"))
        vm.cancelCurrentRequest()
        assertTrue(vm.sendMessage("second"))
        firstGate.complete(Unit)
        advanceUntilIdle()

        val texts = vm.uiState.value.messages.map { it.text }
        assertTrue(texts.contains("FRESH_SECOND_RESPONSE"))
        assertFalse(texts.contains("STALE_FIRST_RESPONSE"))
        collectJob.cancel()
    }

    private class FakeChatRepository : ChatRepository {
        private val messagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())
        override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow
        override suspend fun saveMessage(message: ChatMessage) {
            messagesFlow.value = messagesFlow.value + message
        }
    }

    private class FakeSystemToolsGateway : SystemToolsGateway {
        var clipboardWriteCalls = 0
        var launchCalls = 0

        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> =
            SystemReadResult.Success(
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

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> =
            SystemReadResult.Success(
                BatteryStatusSnapshot(
                    levelPercent = 80,
                    chargeState = BatteryChargeState.DISCHARGING,
                    powerSource = PowerSource.BATTERY,
                    isPowerSaveMode = false,
                    temperatureCelsius = 30.0,
                    health = BatteryHealthStatus.GOOD,
                )
            )

        override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> =
            SystemReadResult.Success(
                NetworkStatusSnapshot(
                    isConnected = true,
                    activeTransport = NetworkTransportKind.WIFI,
                    hasInternetCapability = true,
                    isValidated = true,
                    isMetered = false,
                    isVpnActive = false,
                )
            )

        override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> =
            SystemReadResult.Success(
                listOf(InstalledAppSummary("Settings", "com.android.settings", ".Settings"))
            )

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            launchCalls++
            return AppLaunchOutcome.Launched(
                InstalledAppSummary("Settings", packageName, activityName)
            )
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
            clipboardWriteCalls++
            return ClipboardWriteOutcome.Copied(text.length)
        }
    }

    private class InMemoryTaskExecutionRepository(
        private val failBeginExecuting: Boolean = false,
        private val failTerminalCommit: Boolean = false,
    ) : TaskExecutionRepository {
        private val tasks = linkedMapOf<String, TaskExecutionRecord>()
        private val steps = linkedMapOf<String, MutableList<StepExecutionRecord>>()
        private val activeInProcess = hashSetOf<String>()
        private val tasksFlow = MutableStateFlow<List<TaskExecutionRecord>>(emptyList())

        fun seedPreExisting(vararg records: TaskExecutionRecord) {
            for (r in records) {
                tasks[r.requestId] = r
            }
            refreshFlow()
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
            activeInProcess.add(requestId)
            refreshFlow()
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
            if (prev != null) {
                ExecutionStateMachine.validateTransition(prev.status, ExecutionTaskStatus.AWAITING_CONFIRMATION)
            }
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
            activeInProcess.add(requestId)
            refreshFlow()
        }

        override suspend fun beginWriteAheadExecution(
            requestId: String,
            userMessageId: String?,
            route: String?,
            sideEffectClass: ExecutionSideEffectClass,
            steps: List<StepExecutionRecord>,
            updatedAt: Long,
        ) {
            if (failBeginExecuting) {
                throw IOException("Simulated pre-execution ledger failure")
            }
            val prev = tasks[requestId]
            if (prev != null) {
                ExecutionStateMachine.validateTransition(prev.status, ExecutionTaskStatus.EXECUTING)
            }
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = prev?.userMessageId ?: userMessageId,
                route = route ?: prev?.route,
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = sideEffectClass,
                toolIds = steps.map { it.toolId },
                stepCount = steps.size,
                completedStepCount = prev?.completedStepCount ?: 0,
                createdAt = prev?.createdAt ?: updatedAt,
                updatedAt = updatedAt,
            )
            this.steps[requestId] = steps.toMutableList()
            activeInProcess.add(requestId)
            refreshFlow()
        }

        override suspend fun markStepExecuting(requestId: String, stepId: String, updatedAt: Long) {
            val list = steps[requestId] ?: return
            val idx = list.indexOfFirst { it.stepId == stepId }
            if (idx >= 0) {
                list[idx] = list[idx].copy(status = StepExecutionStatus.EXECUTING, updatedAt = updatedAt)
            }
        }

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
                list[idx] = list[idx].copy(
                    status = status,
                    sanitizedSummary = LedgerSanitizer.sanitizeSummary(sanitizedSummary),
                    errorCode = errorCode,
                    updatedAt = updatedAt,
                )
            }
            tasks[requestId]?.let { tasks[requestId] = it.copy(completedStepCount = completedStepCount, updatedAt = updatedAt) }
            refreshFlow()
        }

        override suspend fun commitTerminalStatus(
            requestId: String,
            targetStatus: ExecutionTaskStatus,
            completedStepCount: Int?,
            errorCode: String?,
            errorSummary: String?,
            updatedAt: Long,
        ) {
            if (failTerminalCommit) {
                throw IOException("Simulated terminal commit failure")
            }
            val current = tasks[requestId] ?: return
            if (current.status.isTerminal) return
            ExecutionStateMachine.validateTransition(current.status, targetStatus)
            tasks[requestId] = current.copy(
                status = targetStatus,
                completedStepCount = completedStepCount ?: current.completedStepCount,
                errorCode = errorCode,
                errorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                updatedAt = updatedAt,
            )
            activeInProcess.remove(requestId)
            refreshFlow()
        }

        override suspend fun recordUncertainOutcomeBestEffort(
            requestId: String,
            stepId: String?,
            errorSummary: String,
            updatedAt: Long,
        ) {
            val current = tasks[requestId] ?: return
            if (current.status == ExecutionTaskStatus.EXECUTING) {
                tasks[requestId] = current.copy(
                    status = ExecutionTaskStatus.UNCERTAIN_OUTCOME,
                    errorCode = "UNCERTAIN_OUTCOME",
                    errorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                    updatedAt = updatedAt,
                )
                refreshFlow()
            }
        }

        override suspend fun reconcileInterruptedTasks(nowMillis: Long): List<TaskExecutionRecord> {
            val out = mutableListOf<TaskExecutionRecord>()
            for ((id, task) in tasks.entries.toList()) {
                if (id in activeInProcess) continue
                val target = ExecutionStateMachine.reconcileOnStartup(task.status, task.sideEffectClass) ?: continue
                ExecutionStateMachine.validateTransition(task.status, target)
                val updated = task.copy(
                    status = target,
                    errorCode = target.name,
                    recoveryDismissed = target == ExecutionTaskStatus.CANCELLED,
                    updatedAt = nowMillis,
                )
                tasks[id] = updated
                out += updated
            }
            refreshFlow()
            return out
        }

        override fun observeRecoveryTasks(): Flow<List<TaskExecutionRecord>> = tasksFlow.map { list ->
            list.filter { it.status.isRecoverableNoticeCandidate && !it.recoveryDismissed }
                .sortedByDescending { it.updatedAt }
        }

        override suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long) {
            tasks[requestId]?.let { tasks[requestId] = it.copy(recoveryDismissed = true, updatedAt = updatedAt) }
            refreshFlow()
        }

        override suspend fun getTask(requestId: String): TaskExecutionRecord? = tasks[requestId]
        override suspend fun getStepsForTask(requestId: String): List<StepExecutionRecord> = steps[requestId].orEmpty()
        override suspend fun pruneOldTerminalTasks(maxRetained: Int): Int = 0

        private fun refreshFlow() {
            tasksFlow.value = tasks.values.toList()
        }
    }
}
