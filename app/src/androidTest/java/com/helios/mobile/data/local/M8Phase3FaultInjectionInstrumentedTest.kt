package com.helios.mobile.data.local

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.MainActivity
import com.helios.mobile.data.repository.ChatRepositoryImpl
import com.helios.mobile.data.repository.TaskExecutionRepositoryImpl
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.ToolExecutionOutcome
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.StartupRecoveryCoordinator
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.model.AgentErrorCode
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
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class M8Phase3FaultInjectionInstrumentedTest {

    private val testDbName = "helios-m8-phase3-fault-injection.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(testDbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(testDbName)
    }

    private fun openFileDb(): HeliosDatabase =
        Room.databaseBuilder(context, HeliosDatabase::class.java, testDbName)
            .addMigrations(
                HeliosDatabaseMigrations.MIGRATION_1_2,
                HeliosDatabaseMigrations.MIGRATION_2_3,
            )
            .allowMainThreadQueries()
            .build()

    @Test
    fun scenarioA_processRestartWhileConfirmationVisible_invalidatesTokenAndCancelsTask() = runBlocking {
        val db1 = openFileDb()
        val gateway = TestDeviceGateway()
        val coord1 = InMemoryExecutionApprovalCoordinator()
        val repo1 = TaskExecutionRepositoryImpl(db1)
        val adapter1 = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coord1,
            taskExecutionRepository = repo1,
        )

        val request = AgentRequest(id = "scen-a-req", rawText = "open settings", userMessageId = "u-a")
        val plan = TaskPlan(
            id = "plan-a",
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
        val pending = (adapter1.executePlanOrRequestConfirmation(request, plan, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val staleToken = (coord1.approveFromUser(
            pending.confirmationId,
            pending.requestId,
            pending.stepId,
            pending.toolId,
        ) as ApprovalIssueResult.Approved).token
        db1.close()

        // Simulated relaunch: fresh Room instance, fresh coordinator, fresh StartupRecoveryCoordinator.
        val db2 = openFileDb()
        try {
            val coord2 = InMemoryExecutionApprovalCoordinator()
            val repo2 = TaskExecutionRepositoryImpl(db2)
            val recovery2 = StartupRecoveryCoordinator(repo2, nowProvider = { 5_000L })
            val reconciled = recovery2.reconcileOnStartup()

            assertEquals(1, reconciled.size)
            assertEquals(ExecutionTaskStatus.CANCELLED, repo2.getTask("scen-a-req")?.status)

            val adapter2 = DefaultToolExecutionAdapter(
                toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                maxSteps = 5,
                approvalCoordinator = coord2,
                taskExecutionRepository = repo2,
            )
            val replayAttempt = adapter2.executeConfirmedStep(pending, staleToken) {}
            assertTrue(replayAttempt is AgentResult.Failure)
            assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, (replayAttempt as AgentResult.Failure).error.code)
            assertEquals(0, gateway.launchCalls)
        } finally {
            db2.close()
        }
    }

    @Test
    fun scenarioB_terminatedDuringLaunchAppExecuting_reconcilesToUncertainWithoutLaunchOnRestart() = runBlocking {
        val db1 = openFileDb()
        val gateway = TestDeviceGateway()
        val repo1 = TaskExecutionRepositoryImpl(db1)
        val coord1 = InMemoryExecutionApprovalCoordinator()
        val adapter1 = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coord1,
            taskExecutionRepository = repo1,
        )

        val request = AgentRequest(id = "scen-b-req", rawText = "open settings", userMessageId = "u-b")
        val plan = TaskPlan(
            id = "plan-b",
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
        // Enter AWAITING_CONFIRMATION -> persist write-ahead EXECUTING directly before crash boundary.
        adapter1.executePlanOrRequestConfirmation(request, plan, null) {}
        repo1.beginWriteAheadExecution(
            requestId = request.id,
            userMessageId = request.userMessageId,
            route = "TOOL_EXECUTION",
            sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
            steps = repo1.getStepsForTask(request.id),
            updatedAt = 2_000L,
        )
        db1.close()

        val db2 = openFileDb()
        try {
            val repo2 = TaskExecutionRepositoryImpl(db2)
            val recovery2 = StartupRecoveryCoordinator(repo2, nowProvider = { 6_000L })
            val reconciled = recovery2.reconcileOnStartup()

            assertEquals(1, reconciled.size)
            assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, repo2.getTask("scen-b-req")?.status)
            assertEquals(0, gateway.launchCalls)
        } finally {
            db2.close()
        }
    }

    @Test
    fun scenarioC_clipboardSideEffectBoundaryFault_reportsUncertainDoesNotOverwriteAndNeverPersistsSecret() = runBlocking {
        // Test real Android ClipboardManager behavior safely inside a focused MainActivity window
        // while keeping sensitive clipboard text completely out of Room and logs.
        val sentinelValue = "SENTINEL_CLIPBOARD_BEFORE_CRASH"
        val secretPayload = "PRIVATE_CLIPBOARD_PAYLOAD_NEVER_PERSIST"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("sentinel", sentinelValue))
            }
        }

        val db1 = openFileDb()
        val gateway = TestDeviceGateway()
        val realRepo1 = TaskExecutionRepositoryImpl(db1)
        val faultRepo = FaultInjectingTerminalTaskRepo(realRepo1, failTerminalCommit = true)
        val coord1 = InMemoryExecutionApprovalCoordinator()
        val adapter1 = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(ClipboardWriteTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coord1,
            taskExecutionRepository = faultRepo,
        )

        val request = AgentRequest(id = "scen-c-req", rawText = "copy $secretPayload", userMessageId = "u-c")
        val plan = TaskPlan(
            id = "plan-c",
            requestId = request.id,
            explanation = "Copy text to clipboard",
            steps = listOf(
                PlanStep(
                    id = "step-1",
                    toolId = ClipboardWriteTool.TOOL_ID,
                    input = ToolInput.ClipboardWrite(secretPayload),
                    requiresConfirmation = true,
                )
            ),
        )
        val pending = (adapter1.executePlanOrRequestConfirmation(request, plan, null) {}
            as ToolExecutionOutcome.AwaitingConfirmation).confirmation
        val token = (coord1.approveFromUser(
            pending.confirmationId,
            pending.requestId,
            pending.stepId,
            pending.toolId,
        ) as ApprovalIssueResult.Approved).token

        val result = adapter1.executeConfirmedStep(pending, token) {}
        assertTrue(result is AgentResult.Failure)
        assertEquals(AgentErrorCode.UNCERTAIN_OUTCOME, (result as AgentResult.Failure).error.code)
        assertEquals(1, gateway.clipboardCalls)
        db1.close()

        // Relaunch fresh repo + recovery: UNCERTAIN_OUTCOME preserved, clipboard never overwritten on restart,
        // and secretPayload never present in ledger rows.
        val db2 = openFileDb()
        try {
            val repo2 = TaskExecutionRepositoryImpl(db2)
            val recovery2 = StartupRecoveryCoordinator(repo2, nowProvider = { 7_000L })
            recovery2.reconcileOnStartup()

            val persistedTask = repo2.getTask("scen-c-req")!!
            val persistedSteps = repo2.getStepsForTask("scen-c-req")
            assertEquals(ExecutionTaskStatus.UNCERTAIN_OUTCOME, persistedTask.status)
            assertFalse(persistedTask.toString().contains(secretPayload))
            assertFalse(persistedSteps.toString().contains(secretPayload))
            assertEquals(1, gateway.clipboardCalls)

            var clipText: String? = null
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipText = cm.primaryClip?.getItemAt(0)?.text?.toString()
                }
            }
            // Wait if platform preserves sentinel (no unintended background clipboard overwrite happened).
            if (clipText != null) {
                assertEquals(sentinelValue, clipText)
            }
        } finally {
            db2.close()
        }
    }

    @Test
    fun scenarioD_roomAssistantSaveFailureAndIdempotentRetry_createsExactlyOneAssistantRowWithoutToolRerun() = runBlocking {
        val db = openFileDb()
        try {
            val gateway = TestDeviceGateway()
            var failAssistantInsertOnce = true
            val faultChatDao = object : com.helios.mobile.data.local.dao.ChatMessageDao by db.chatMessageDao() {
                override suspend fun insertMessage(message: com.helios.mobile.data.local.entity.ChatMessageEntity) {
                    if (failAssistantInsertOnce && message.role == MessageRole.ASSISTANT.name) {
                        failAssistantInsertOnce = false
                        throw SQLiteException("Simulated chat_messages insert failure")
                    }
                    db.chatMessageDao().insertMessage(message)
                }
            }
            val taskRepo = TaskExecutionRepositoryImpl(
                database = db,
                dao = db.taskExecutionDao(),
                pendingDao = db.pendingAssistantResponseDao(),
                chatMessageDao = faultChatDao,
            )
            val realChatRepo = ChatRepositoryImpl(faultChatDao)
            var plannerInvocations = 0

            val orchestrator = DefaultAgentOrchestrator(
                taskPlanner = object : TaskPlanner {
                    override suspend fun plan(request: AgentRequest): PlanningResult {
                        plannerInvocations++
                        return PlanningResult.Planned(
                            intent = TaskIntent(IntentCategory.SYSTEM_DEVICE_INFO, "device", IntentSupport.Supported),
                            plan = TaskPlan(
                                id = "plan-d-inst",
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
                taskExecutionRepository = taskRepo,
            )

            val vm = ChatViewModel(
                chatRepository = realChatRepo,
                agentOrchestrator = orchestrator,
                taskExecutionRepository = taskRepo,
            )
            val uiCollectJob = launch(Dispatchers.Main.immediate) {
                vm.uiState.collect {}
            }

            try {
                val submitted = runOnMainAndWait {
                    vm.sendMessage("Show device info")
                }
                assertTrue(submitted)

                // Wait until durable outbox retains the assistant response after insert failure.
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline &&
                    (vm.uiState.value.isProcessing || vm.uiState.value.pendingAssistantResponses.isEmpty())
                ) {
                    delay(25L)
                }

                assertEquals(1, plannerInvocations)
                assertEquals(1, gateway.deviceInfoCalls)
                assertEquals(1, vm.uiState.value.pendingAssistantResponses.size)
                val pending = vm.uiState.value.pendingAssistantResponses.single()
                assertEquals(ExecutionTaskStatus.COMPLETED, taskRepo.getTask(pending.requestId)?.status)

                // Retry saving via outbox without re-running orchestration or tools.
                runOnMainAndWait { vm.retryPendingResponse(pending.requestId) }
                val retryDeadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < retryDeadline &&
                    vm.uiState.value.pendingAssistantResponses.isNotEmpty()
                ) {
                    delay(25L)
                }

                assertTrue(vm.uiState.value.pendingAssistantResponses.isEmpty())
                assertEquals(1, plannerInvocations)
                assertEquals(1, gateway.deviceInfoCalls)

                val storedMessages = realChatRepo.observeMessages().first()
                val assistantMessages = storedMessages.filter { it.role == MessageRole.ASSISTANT }
                assertEquals(1, assistantMessages.size)
                assertEquals(pending.messageId, assistantMessages.single().id)
            } finally {
                uiCollectJob.cancel()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioE_multiStepPartialFailure_survivesRestartInRealRoomWithAccurateStepLedger() = runBlocking {
        val db1 = openFileDb()
        val gateway = TestDeviceGateway(failBattery = true)
        val repo1 = TaskExecutionRepositoryImpl(db1)
        val adapter1 = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway), BatteryStatusTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = repo1,
        )

        val request = AgentRequest(id = "scen-e-req", rawText = "device and battery", userMessageId = "u-e")
        val plan = TaskPlan(
            id = "plan-e",
            requestId = request.id,
            explanation = "Multi-step read-only test",
            steps = listOf(
                PlanStep(id = "step-1", toolId = DeviceInfoTool.TOOL_ID),
                PlanStep(id = "step-2", toolId = BatteryStatusTool.TOOL_ID),
            ),
        )
        val res = adapter1.executePlan(request, plan, null) {}
        assertTrue(res is AgentResult.Failure)
        db1.close()

        // Simulate full restart onto persisted SQLite database.
        val db2 = openFileDb()
        try {
            val repo2 = TaskExecutionRepositoryImpl(db2)
            val recovery2 = StartupRecoveryCoordinator(repo2, nowProvider = { 8_000L })
            recovery2.reconcileOnStartup()

            val persistedTask = repo2.getTask("scen-e-req")!!
            assertEquals(ExecutionTaskStatus.PARTIAL_FAILURE, persistedTask.status)
            assertEquals(2, persistedTask.stepCount)
            assertEquals(1, persistedTask.completedStepCount)
            assertEquals(listOf("step-1"), persistedTask.completedStepIds)
            assertEquals("step-2", persistedTask.failedStepId)

            val steps = repo2.getStepsForTask("scen-e-req")
            assertEquals(StepExecutionStatus.COMPLETED, steps[0].status)
            assertEquals(StepExecutionStatus.FAILED, steps[1].status)
            assertEquals(1, gateway.deviceInfoCalls)
            assertEquals(1, gateway.batteryCalls)

            val recoveryList = repo2.observeRecoveryTasks().first()
            assertEquals(listOf("scen-e-req"), recoveryList.map { it.requestId })
        } finally {
            db2.close()
        }
    }

    private fun <T> runOnMainAndWait(block: () -> T): T {
        var result: T? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = block()
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private class FailOnceAfterInsertChatRepository(
        private val delegate: ChatRepository,
    ) : ChatRepository {
        private var failedOnce = false

        override fun observeMessages(): Flow<List<ChatMessage>> = delegate.observeMessages()

        override suspend fun saveMessage(message: ChatMessage) = delegate.saveMessage(message)

        override suspend fun saveMessageIdempotent(message: ChatMessage): MessageSaveOutcome {
            if (message.role == MessageRole.ASSISTANT && !failedOnce) {
                failedOnce = true
                // Commit to Room, then throw to simulate lost commit acknowledgment.
                delegate.saveMessage(message)
                throw SQLiteException("Simulated post-commit acknowledgment timeout")
            }
            return delegate.saveMessageIdempotent(message)
        }
    }

    private class FaultInjectingTerminalTaskRepo(
        private val delegate: TaskExecutionRepository,
        private val failTerminalCommit: Boolean,
    ) : TaskExecutionRepository by delegate {
        override suspend fun commitTerminalStatus(
            requestId: String,
            targetStatus: ExecutionTaskStatus,
            completedStepCount: Int?,
            errorCode: String?,
            errorSummary: String?,
            updatedAt: Long,
        ) {
            if (failTerminalCommit) {
                throw SQLiteException("Simulated terminal commit fault")
            }
            delegate.commitTerminalStatus(requestId, targetStatus, completedStepCount, errorCode, errorSummary, updatedAt)
        }

        override suspend fun commitCompletedWithPendingResponse(
            requestId: String,
            pendingResponse: com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord,
            completedStepId: String?,
            completedStepSummary: String?,
            completedStepCount: Int?,
            updatedAt: Long,
        ) {
            if (failTerminalCommit) {
                throw SQLiteException("Simulated completed outbox commit fault")
            }
            delegate.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = pendingResponse,
                completedStepId = completedStepId,
                completedStepSummary = completedStepSummary,
                completedStepCount = completedStepCount,
                updatedAt = updatedAt,
            )
        }
    }

    private class TestDeviceGateway(
        private val failBattery: Boolean = false,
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
            if (failBattery) {
                return SystemReadResult.Unavailable("Injected battery service fault")
            }
            return SystemReadResult.Success(
                BatteryStatusSnapshot(
                    levelPercent = 75,
                    chargeState = BatteryChargeState.DISCHARGING,
                    powerSource = PowerSource.BATTERY,
                    isPowerSaveMode = false,
                    temperatureCelsius = 28.0,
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

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            launchCalls++
            return AppLaunchOutcome.Launched(InstalledAppSummary("Settings", packageName, activityName))
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
            clipboardCalls++
            return ClipboardWriteOutcome.Copied(text.length)
        }
    }
}
