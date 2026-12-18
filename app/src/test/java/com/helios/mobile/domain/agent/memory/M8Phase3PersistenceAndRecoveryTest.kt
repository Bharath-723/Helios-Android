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
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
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
import kotlinx.coroutines.test.runCurrent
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
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class M8Phase3PersistenceAndRecoveryTest {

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
    fun scenarioD_assistantSaveFailure_preservesLedgerCompleted_andRetryIsIdempotentWithoutToolRerun() = runTest {
        val gateway = FaultInjectableSystemGateway()
        val ledger = InMemoryPhase3TaskExecutionRepository()
        val chatRepo = FaultyChatRepository()
        var plannerCalls = 0

        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult {
                    plannerCalls++
                    return PlanningResult.Planned(
                        intent = TaskIntent(IntentCategory.SYSTEM_DEVICE_INFO, "device info", IntentSupport.Supported),
                        plan = TaskPlan(
                            id = "plan-d",
                            requestId = request.id,
                            explanation = "Read device info",
                            steps = listOf(PlanStep(id = "step-1", toolId = DeviceInfoTool.TOOL_ID)),
                        ),
                    )
                }
            },
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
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

        // Allow user message save, then inject assistant save failure where commit actually succeeded
        // on disk after the 1st throw (lost commit ack simulation).
        chatRepo.failAssistantOnceAfterCommit = true
        assertTrue(vm.sendMessage("Show my device information"))
        advanceUntilIdle()

        val stateAfterSaveFail = vm.uiState.value
        assertEquals(1, plannerCalls)
        assertEquals(1, gateway.deviceInfoCalls)
        assertEquals(1, stateAfterSaveFail.failedMessages.size)
        val failedAssistant = stateAfterSaveFail.failedMessages.single()
        val details = stateAfterSaveFail.failedMessageDetails[failedAssistant.id]
        assertNotNull(details)
        assertTrue(details!!.executionCompleted)
        assertEquals(ExecutionTaskStatus.COMPLETED, details.ledgerStatus)
        assertEquals(listOf(DeviceInfoTool.TOOL_ID), details.toolIds)
        assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask(details.requestId)?.status)

        // Retry saving: must recognize ALREADY_PERSISTED without duplicating chat_messages or re-running tool.
        vm.retryFailedMessage(failedAssistant.id)
        advanceUntilIdle()

        val stateAfterRetry = vm.uiState.value
        assertTrue(stateAfterRetry.failedMessages.isEmpty())
        assertTrue(stateAfterRetry.failedMessageDetails.isEmpty())
        assertEquals(1, plannerCalls)
        assertEquals(1, gateway.deviceInfoCalls)
        val assistantRows = stateAfterRetry.messages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(1, assistantRows.size)
        assertEquals(failedAssistant.id, assistantRows.single().id)

        collectJob.cancel()
    }

    @Test
    fun scenarioE_multiStepPartialFailure_preservesCompletedStepIdsAndReconcilesStepLedger() = runTest {
        val gateway = FaultInjectableSystemGateway(failBatteryRead = true)
        val ledger = InMemoryPhase3TaskExecutionRepository()
        val registry = DefaultToolRegistry(
            listOf(
                DeviceInfoTool(gateway),
                BatteryStatusTool(gateway),
                CapabilityInfoTool(),
            )
        )
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = ledger,
        )

        val request = AgentRequest(id = "req-partial-e", rawText = "device and battery and caps", userMessageId = "u-1")
        val plan = TaskPlan(
            id = "plan-partial",
            requestId = request.id,
            explanation = "Three read-only steps",
            steps = listOf(
                PlanStep(id = "step-1", toolId = DeviceInfoTool.TOOL_ID),
                PlanStep(id = "step-2", toolId = BatteryStatusTool.TOOL_ID),
                PlanStep(id = "step-3", toolId = CapabilityInfoTool.TOOL_ID),
            ),
        )

        val outcome = adapter.executePlan(request, plan, null) {}
        assertTrue(outcome is AgentResult.Failure)
        val failure = outcome as AgentResult.Failure
        assertEquals(1, failure.completedSteps.size)
        assertEquals("step-1", failure.completedSteps.single().stepId)
        assertEquals("step-2", failure.error.failedStepId)

        val taskRecord = ledger.getTask(request.id)!!
        assertEquals(ExecutionTaskStatus.PARTIAL_FAILURE, taskRecord.status)
        assertEquals(3, taskRecord.stepCount)
        assertEquals(1, taskRecord.completedStepCount)
        assertEquals(listOf("step-1"), taskRecord.completedStepIds)
        assertEquals("step-2", taskRecord.failedStepId)

        val steps = ledger.getStepsForTask(request.id)
        assertEquals(StepExecutionStatus.COMPLETED, steps[0].status)
        assertEquals(StepExecutionStatus.FAILED, steps[1].status)
        assertEquals(StepExecutionStatus.CANCELLED, steps[2].status)
        assertEquals(1, gateway.deviceInfoCalls)
        assertEquals(1, gateway.batteryCalls)

        val recoveryItems = ledger.observeRecoveryTasks().first()
        assertEquals(listOf("req-partial-e"), recoveryItems.map { it.requestId })
    }

    @Test
    fun recoveryDismissal_doesNotMutateOutcome_andExposesAcknowledgedUncertainNotice() = runTest {
        val chatRepo = FaultyChatRepository()
        val ledger = InMemoryPhase3TaskExecutionRepository()
        ledger.seedPreExisting(
            TaskExecutionRecord(
                requestId = "req-uncertain",
                status = ExecutionTaskStatus.UNCERTAIN_OUTCOME,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf(LaunchAppTool.TOOL_ID),
                stepCount = 1,
                createdAt = 1_000L,
                updatedAt = 2_000L,
                errorCode = "UNCERTAIN_OUTCOME",
                errorSummary = "Launch status unknown.",
            )
        )

        val vm = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = DefaultAgentOrchestrator(
                taskPlanner = object : TaskPlanner {
                    override suspend fun plan(request: AgentRequest): PlanningResult =
                        PlanningResult.NoToolMatch(
                            TaskIntent(IntentCategory.UNSUPPORTED, request.rawText, IntentSupport.Unsupported("none")),
                            "none",
                        )
                },
                toolRegistry = DefaultToolRegistry(emptyList()),
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                taskExecutionRepository = ledger,
            ),
            taskExecutionRepository = ledger,
        )
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(1, vm.uiState.value.recoveryTasks.size)
        assertTrue(vm.uiState.value.acknowledgedAttentionTasks.isEmpty())

        vm.dismissRecoveryNotice("req-uncertain")
        advanceUntilIdle()

        // Active banner clears, underlying status stays UNCERTAIN_OUTCOME, and drawer keeps visibility.
        assertTrue(vm.uiState.value.recoveryTasks.isEmpty())
        assertEquals(1, vm.uiState.value.acknowledgedAttentionTasks.size)
        assertEquals("req-uncertain", vm.uiState.value.acknowledgedAttentionTasks.single().requestId)
        assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, ledger.getTask("req-uncertain")?.status)
        assertEquals(true, ledger.getTask("req-uncertain")?.recoveryDismissed)

        collectJob.cancel()
    }

    @Test
    fun activeProcessTracking_skipsLiveTasks_andReleasesOnCancelWhileAwaitingConfirmation() = runTest {
        val chatRepo = FaultyChatRepository()
        val ledger = InMemoryPhase3TaskExecutionRepository()
        val gateway = FaultInjectableSystemGateway()
        val coordinator = InMemoryExecutionApprovalCoordinator()

        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult {
                    return PlanningResult.Planned(
                        intent = TaskIntent(IntentCategory.SYSTEM_APP_LAUNCH, "Settings", IntentSupport.Supported),
                        plan = TaskPlan(
                            id = "plan-a",
                            requestId = request.id,
                            explanation = "Open Settings",
                            steps = listOf(
                                PlanStep(
                                    id = "step-1",
                                    toolId = LaunchAppTool.TOOL_ID,
                                    input = ToolInput.LaunchApp("Settings", "com.android.settings", ".Settings"),
                                    requiresConfirmation = true,
                                )
                            ),
                        ),
                    )
                }
            },
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            taskExecutionRepository = ledger,
            toolExecutionAdapter = DefaultToolExecutionAdapter(
                toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                maxSteps = 5,
                approvalCoordinator = coordinator,
                taskExecutionRepository = ledger,
            ),
        )

        // Seed an abandoned task from a dead process alongside live execution.
        ledger.seedPreExisting(
            TaskExecutionRecord(
                requestId = "abandoned-prior",
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                toolIds = listOf(ClipboardWriteTool.TOOL_ID),
                stepCount = 1,
                createdAt = 50L,
                updatedAt = 50L,
            )
        )

        val vm = ChatViewModel(
            chatRepository = chatRepo,
            agentOrchestrator = orchestrator,
            approvalCoordinator = coordinator,
            taskExecutionRepository = ledger,
        )
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        // Abandoned task reconciled to UNCERTAIN_OUTCOME.
        assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, ledger.getTask("abandoned-prior")?.status)

        // Live task enters AWAITING_CONFIRMATION.
        assertTrue(vm.sendMessage("Open Settings"))
        advanceUntilIdle()
        val pending = vm.uiState.value.pendingConfirmation
        assertNotNull(pending)
        assertEquals(1, ledger.activeInProcessCount())

        // User cancels while awaiting confirmation -> active registration cleared & row cancelled.
        vm.cancelCurrentRequest()
        advanceUntilIdle()
        assertNull(vm.uiState.value.pendingConfirmation)
        assertEquals(ExecutionTaskStatus.CANCELLED, ledger.getTask(pending!!.requestId)?.status)
        assertEquals(0, ledger.activeInProcessCount())
        assertEquals(0, gateway.launchCalls)

        collectJob.cancel()
    }

    @Test
    fun shutdownCancellation_onNonIdempotentSideEffect_neverCreatesFalseCompleted() = runTest {
        val gate = CompletableDeferred<Unit>()
        val ledger = InMemoryPhase3TaskExecutionRepository()
        val gateway = FaultInjectableSystemGateway(clipboardGate = gate)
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

        val request = AgentRequest(id = "req-shut", rawText = "copy text", userMessageId = "u-s")
        val plan = TaskPlan(
            id = "plan-s",
            requestId = request.id,
            explanation = "Copy",
            steps = listOf(
                PlanStep(
                    id = "step-1",
                    toolId = ClipboardWriteTool.TOOL_ID,
                    input = ToolInput.ClipboardWrite("SECRET_SHOULD_NOT_LEAK"),
                    requiresConfirmation = true,
                )
            ),
        )
        val pending = (adapter.executePlanOrRequestConfirmation(request, plan, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val token = (coordinator.approveFromUser(
            pending.confirmationId,
            pending.requestId,
            pending.stepId,
            pending.toolId,
        ) as ApprovalIssueResult.Approved).token

        val execJob = launch {
            adapter.executeConfirmedStep(pending, token) {}
        }
        runCurrent()
        execJob.cancel()
        advanceUntilIdle()

        val record = ledger.getTask(request.id)!!
        assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, record.status)
        assertFalse(record.status == ExecutionTaskStatus.COMPLETED)
        assertEquals(0, ledger.activeInProcessCount())
        assertFalse(record.toString().contains("SECRET_SHOULD_NOT_LEAK"))
    }

    private class FaultyChatRepository : ChatRepository {
        private val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        var failAssistantOnceAfterCommit = false

        override fun observeMessages(): Flow<List<ChatMessage>> = messages

        override suspend fun saveMessage(message: ChatMessage) {
            messages.value = messages.value + message
        }

        override suspend fun saveMessageIdempotent(message: ChatMessage): MessageSaveOutcome {
            if (messages.value.any { it.id == message.id }) {
                return MessageSaveOutcome.ALREADY_PERSISTED
            }
            if (message.role == MessageRole.ASSISTANT && failAssistantOnceAfterCommit) {
                failAssistantOnceAfterCommit = false
                // Simulate DB commit succeeding while caller loses the ack due to thrown IOException.
                messages.value = messages.value + message
                throw IOException("Simulated commit ack failure")
            }
            messages.value = messages.value + message
            return MessageSaveOutcome.PERSISTED
        }
    }

    private class FaultInjectableSystemGateway(
        private val failBatteryRead: Boolean = false,
        private val clipboardGate: CompletableDeferred<Unit>? = null,
    ) : SystemToolsGateway {
        var deviceInfoCalls = 0
        var batteryCalls = 0
        var launchCalls = 0
        var clipboardCalls = 0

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

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> {
            batteryCalls++
            if (failBatteryRead) {
                return SystemReadResult.Unavailable("Injected battery service failure")
            }
            return SystemReadResult.Success(
                BatteryStatusSnapshot(
                    levelPercent = 82,
                    chargeState = BatteryChargeState.DISCHARGING,
                    powerSource = PowerSource.BATTERY,
                    isPowerSaveMode = false,
                    temperatureCelsius = 29.0,
                    health = BatteryHealthStatus.GOOD,
                )
            )
        }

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
            return AppLaunchOutcome.Launched(InstalledAppSummary("Settings", packageName, activityName))
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
            clipboardCalls++
            clipboardGate?.await()
            return ClipboardWriteOutcome.Copied(text.length)
        }
    }

    private class InMemoryPhase3TaskExecutionRepository : TaskExecutionRepository {
        private val tasks = linkedMapOf<String, TaskExecutionRecord>()
        private val steps = linkedMapOf<String, MutableList<StepExecutionRecord>>()
        private val activeInProcess = hashSetOf<String>()
        private val tasksFlow = MutableStateFlow<List<TaskExecutionRecord>>(emptyList())

        fun activeInProcessCount(): Int = activeInProcess.size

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
            val current = tasks[requestId] ?: run {
                activeInProcess.remove(requestId)
                return
            }
            if (current.status.isTerminal) {
                activeInProcess.remove(requestId)
                return
            }
            ExecutionStateMachine.validateTransition(current.status, targetStatus)
            val list = steps[requestId].orEmpty()
            list.forEachIndexed { idx, step ->
                if (!step.status.isTerminal) {
                    val mapped = when (targetStatus) {
                        ExecutionTaskStatus.CANCELLED -> StepExecutionStatus.CANCELLED
                        ExecutionTaskStatus.FAILED, ExecutionTaskStatus.PARTIAL_FAILURE ->
                            if (step.status == StepExecutionStatus.EXECUTING || step.status == StepExecutionStatus.AWAITING_CONFIRMATION) {
                                StepExecutionStatus.FAILED
                            } else {
                                StepExecutionStatus.CANCELLED
                            }
                        else -> StepExecutionStatus.INTERRUPTED
                    }
                    list as MutableList
                    list[idx] = step.copy(status = mapped, errorCode = errorCode ?: mapped.name, updatedAt = updatedAt)
                }
            }
            val completedIds = list.filter { it.status == StepExecutionStatus.COMPLETED }.map { it.stepId }
            val failedId = list.firstOrNull { it.status == StepExecutionStatus.FAILED }?.stepId
            tasks[requestId] = current.copy(
                status = targetStatus,
                completedStepCount = completedStepCount ?: completedIds.size,
                completedStepIds = completedIds,
                failedStepId = failedId,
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
                activeInProcess.remove(requestId)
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

        override fun observeAcknowledgedAttentionTasks(): Flow<List<TaskExecutionRecord>> = tasksFlow.map { list ->
            list.filter { it.status == ExecutionTaskStatus.UNCERTAIN_OUTCOME && it.recoveryDismissed }
                .sortedByDescending { it.updatedAt }
        }

        override suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long) {
            tasks[requestId]?.let { tasks[requestId] = it.copy(recoveryDismissed = true, updatedAt = updatedAt) }
            activeInProcess.remove(requestId)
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
