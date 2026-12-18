package com.helios.mobile.domain.agent.memory

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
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
import com.helios.mobile.domain.agent.routing.RoutingContextProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class M9Phase1AckIntegrityTest {

    @Test
    fun localAndCloudModelLostAck_withConflictingDurableRecord_neverReportsSuccessOrDowngrades() = runTest {
        for (isCloud in listOf(false, true)) {
            val ledger = ConflictAwareTaskRepository()
            val orchestrator = createModelOrchestrator(isCloud = isCloud, ledger = ledger, outputText = "New generated text")

            // Seed pre-existing COMPLETED task with DIFFERENT response text -> commit throws & reconciliation sees conflict.
            ledger.seedCompletedTask(
                requestId = "req-conflict-$isCloud",
                userMessageId = "u-1",
                responseText = "Older durable reply",
            )
            ledger.throwOnCommit = MessageContentConflictException("assistant-req-conflict-$isCloud", "Conflict!")

            val events = orchestrator.execute(
                AgentRequest(
                    id = "req-conflict-$isCloud",
                    rawText = "Analyze distributed systems",
                    userMessageId = "u-1",
                )
            ).toList()

            val failed = events.last() as? AgentProgress.Failed
            assertNotNull("Expected failure on conflict for isCloud=$isCloud, got ${events.last()}", failed)
            assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, failed!!.result.error.code)
            assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask("req-conflict-$isCloud")!!.status)
            assertEquals("Older durable reply", ledger.getPendingResponse("req-conflict-$isCloud")!!.responseText)
        }
    }

    @Test
    fun completedTaskWithConflictingPersistedChatRoleOrText_isRejectedWithoutDowngrade() = runTest {
        val ledger = ConflictAwareTaskRepository()
        ledger.seedCompletedTask(
            requestId = "req-chat-conflict",
            userMessageId = "u-1",
            responseText = null, // Outbox already flushed or absent; check persisted chat conflict
        )
        ledger.persistedChat["assistant-req-chat-conflict"] = ChatMessage(
            id = "assistant-req-chat-conflict",
            text = "Corrupted or different reply",
            role = MessageRole.USER, // Wrong role too!
            createdAt = 100L,
        )

        val expected = PendingAssistantResponseRecord(
            requestId = "req-chat-conflict",
            messageId = "assistant-req-chat-conflict",
            userMessageId = "u-1",
            responseText = "Expected reply",
            role = MessageRole.ASSISTANT,
            createdAt = 200L,
            updatedAt = 200L,
        )

        val result = ledger.reconcileCompletedOutcome("req-chat-conflict", expected)
        assertTrue("Expected ConflictingDurableRecord, got $result", result is DurableCompletionReconciliation.ConflictingDurableRecord)
        assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask("req-chat-conflict")!!.status)
    }

    @Test
    fun incorrectPendingRoleAndUserMessageAssociation_areRejectedAsConflicts() = runTest {
        val ledger = ConflictAwareTaskRepository()
        ledger.seedCompletedTask(
            requestId = "req-role-bad",
            userMessageId = "user-original",
            responseText = "Reply",
            pendingRole = MessageRole.USER,
        )
        val roleResult = ledger.reconcileCompletedOutcome(
            "req-role-bad",
            PendingAssistantResponseRecord(
                requestId = "req-role-bad",
                messageId = "assistant-req-role-bad",
                userMessageId = "user-original",
                responseText = "Reply",
                role = MessageRole.ASSISTANT,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        assertTrue(roleResult is DurableCompletionReconciliation.ConflictingDurableRecord)

        ledger.seedCompletedTask(
            requestId = "req-user-mismatch",
            userMessageId = "user-A",
            responseText = "Reply",
            pendingRole = MessageRole.ASSISTANT,
        )
        val userResult = ledger.reconcileCompletedOutcome(
            "req-user-mismatch",
            PendingAssistantResponseRecord(
                requestId = "req-user-mismatch",
                messageId = "assistant-req-user-mismatch",
                userMessageId = "user-B",
                responseText = "Reply",
                role = MessageRole.ASSISTANT,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        assertTrue(userResult is DurableCompletionReconciliation.ConflictingDurableRecord)
    }

    @Test
    fun legacyCompletedTaskWithMissingResponse_neverSilentlyAcquiresReplacement() = runTest {
        val ledger = ConflictAwareTaskRepository()
        ledger.seedCompletedTask(
            requestId = "req-legacy-v2",
            userMessageId = "u-legacy",
            responseText = null,
        )

        val orchestrator = createModelOrchestrator(isCloud = false, ledger = ledger, outputText = "Replacement text")
        val events = orchestrator.execute(
            AgentRequest(
                id = "req-legacy-v2",
                rawText = "Hello",
                userMessageId = "u-legacy",
            )
        ).toList()

        val failed = events.last() as? AgentProgress.Failed
        assertNotNull(failed)
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, failed!!.result.error.code)
        assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask("req-legacy-v2")!!.status)
        assertEquals(null, ledger.getPendingResponse("req-legacy-v2"))
    }

    @Test
    fun databaseFailureDuringReconciliation_handlesInconclusiveReadOnlyAndNonIdempotentTruthfully() = runTest {
        // 1. Read-only tool -> DURABLE_STATE_FAILURE when DB fails both commit & reconciliation
        val readOnlyLedger = ConflictAwareTaskRepository(
            failOnCommitException = IOException("Commit DB down"),
            failOnReconcile = true,
        )
        val gateway = FakeGateway()
        val roAdapter = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = readOnlyLedger,
        )
        val roRequest = AgentRequest(id = "req-ro-db", rawText = "device info", userMessageId = "u1")
        readOnlyLedger.recordPlanningStarted(roRequest.id, roRequest.userMessageId, 100L)
        val roOutcome = roAdapter.executePlanOrRequestConfirmation(
            request = roRequest,
            plan = singleDevicePlan(roRequest.id),
            routingMetadata = null,
        ) {}
        val roFinished = roOutcome as com.helios.mobile.domain.agent.execution.ToolExecutionOutcome.Finished
        val roFail = roFinished.result as AgentResult.Failure
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, roFail.error.code)
        assertEquals(1, gateway.deviceInfoCalls) // zero replay

        // 2. Non-idempotent confirmed tool -> UNCERTAIN_OUTCOME when DB fails commit & reconciliation
        val sideEffectLedger = ConflictAwareTaskRepository(
            failOnCommitException = IOException("Commit DB down"),
            failOnReconcile = true,
        )
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val launchAdapter = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coordinator,
            taskExecutionRepository = sideEffectLedger,
        )
        val seReq = AgentRequest(id = "req-se-db", rawText = "open settings", userMessageId = "u2")
        val launchPlan = TaskPlan(
            id = "p-launch",
            requestId = seReq.id,
            steps = listOf(
                PlanStep(
                    id = "s-launch",
                    toolId = LaunchAppTool.TOOL_ID,
                    input = ToolInput.LaunchApp("Settings", "com.android.settings", ".Settings"),
                    requiresConfirmation = true,
                )
            ),
            explanation = "Launch Settings",
        )
        val awaiting = launchAdapter.executePlanOrRequestConfirmation(seReq, launchPlan, null) {}
            as com.helios.mobile.domain.agent.execution.ToolExecutionOutcome.AwaitingConfirmation
        val token = (
            coordinator.approveFromUser(
                confirmationId = awaiting.confirmation.confirmationId,
                expectedRequestId = awaiting.confirmation.requestId,
                expectedStepId = awaiting.confirmation.stepId,
                expectedToolId = awaiting.confirmation.toolId,
            ) as ApprovalIssueResult.Approved
        ).token

        val confirmedResult = launchAdapter.executeConfirmedStep(awaiting.confirmation, token) {}
        val uncertain = confirmedResult as AgentResult.Failure
        assertEquals(AgentErrorCode.UNCERTAIN_OUTCOME, uncertain.error.code)
        assertEquals(1, gateway.launchCalls) // never replayed!
    }

    @Test
    fun readOnlyAndNonIdempotentToolCompletionConflict_neverReportsSuccess() = runTest {
        val gateway = FakeGateway()

        // Read-only tool: when concurrent completion races just before terminal commit, conflict fails safely
        val roLedger = ConflictAwareTaskRepository()
        val roAdapter = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            taskExecutionRepository = roLedger,
        )
        roLedger.onBeforeCommit = {
            roLedger.seedCompletedTask("req-ro-conf", "u1", "Pre-existing reply")
        }
        val roOutcome = roAdapter.executePlanOrRequestConfirmation(
            request = AgentRequest("req-ro-conf", "device info", userMessageId = "u1"),
            plan = singleDevicePlan("req-ro-conf"),
            routingMetadata = null,
        ) {} as com.helios.mobile.domain.agent.execution.ToolExecutionOutcome.Finished
        assertTrue(roOutcome.result is AgentResult.Failure)
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, (roOutcome.result as AgentResult.Failure).error.code)
        assertEquals(ExecutionTaskStatus.COMPLETED, roLedger.getTask("req-ro-conf")!!.status)
        assertEquals("Pre-existing reply", roLedger.getPendingResponse("req-ro-conf")!!.responseText)
        assertEquals(1, gateway.deviceInfoCalls)

        // Confirmed non-idempotent tool conflict (even via lost ack throwing IOException!)
        val seLedger = ConflictAwareTaskRepository(failOnCommitException = IOException("Lost ack after prior conflicting commit"))
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val seAdapter = DefaultToolExecutionAdapter(
            toolRegistry = DefaultToolRegistry(listOf(LaunchAppTool(gateway))),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            approvalCoordinator = coordinator,
            taskExecutionRepository = seLedger,
        )
        val launchPlan = TaskPlan(
            id = "p-se-conf",
            requestId = "req-se-conf",
            steps = listOf(
                PlanStep(
                    id = "s-launch",
                    toolId = LaunchAppTool.TOOL_ID,
                    input = ToolInput.LaunchApp("Settings", "com.android.settings", ".Settings"),
                    requiresConfirmation = true,
                )
            ),
            explanation = "Launch Settings",
        )
        val awaiting = seAdapter.executePlanOrRequestConfirmation(
            AgentRequest("req-se-conf", "open settings", userMessageId = "u2"),
            launchPlan,
            null,
        ) {} as com.helios.mobile.domain.agent.execution.ToolExecutionOutcome.AwaitingConfirmation
        val token = (
            coordinator.approveFromUser(
                confirmationId = awaiting.confirmation.confirmationId,
                expectedRequestId = awaiting.confirmation.requestId,
                expectedStepId = awaiting.confirmation.stepId,
                expectedToolId = awaiting.confirmation.toolId,
            ) as ApprovalIssueResult.Approved
        ).token

        // Concurrent prior COMPLETED conflict surfaces on commit + lost-ack reconciliation after execution
        seLedger.onBeforeCommit = {
            seLedger.seedCompletedTask("req-se-conf", "u2", "Older conflicting launch reply")
        }
        val confirmed = seAdapter.executeConfirmedStep(awaiting.confirmation, token) {}
        assertTrue(confirmed is AgentResult.Failure)
        assertEquals(AgentErrorCode.DURABLE_STATE_FAILURE, (confirmed as AgentResult.Failure).error.code)
        assertEquals("Older conflicting launch reply", seLedger.getPendingResponse("req-se-conf")!!.responseText)
        assertEquals(1, gateway.launchCalls)
    }

    @Test
    fun lostAckAfterExactModelAndToolCommit_reconcilesTruthfullyAsCompleted() = runTest {
        val ledger = ConflictAwareTaskRepository(throwAfterCommit = IOException("Lost ack after commit"))
        val orchestrator = createModelOrchestrator(isCloud = true, ledger = ledger, outputText = "Verified cloud reply")

        val events = orchestrator.execute(
            AgentRequest(id = "req-ack-ok", rawText = "Analyze consensus algorithms", userMessageId = "u-ack")
        ).toList()

        val completed = events.last() as? AgentProgress.Completed
        assertNotNull(completed)
        assertEquals("Verified cloud reply", completed!!.result.output)
        assertEquals(ExecutionTaskStatus.COMPLETED, ledger.getTask("req-ack-ok")!!.status)
    }

    private fun singleDevicePlan(requestId: String) = TaskPlan(
        id = "p-dev-$requestId",
        requestId = requestId,
        steps = listOf(PlanStep("s-dev", DeviceInfoTool.TOOL_ID, ToolInput.DeviceInfoQuery())),
        explanation = "Read device info",
    )

    private fun createModelOrchestrator(
        isCloud: Boolean,
        ledger: ConflictAwareTaskRepository,
        outputText: String,
    ): DefaultAgentOrchestrator {
        val cap = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
            maxContextTokens = 4096,
        )
        val local = object : LocalModelExecutor {
            override fun availability(): ModelAvailability =
                if (!isCloud) ModelAvailability.Available("gemma3-1b-it-int4", cap, 200L)
                else ModelAvailability.Unavailable("Cloud mode")

            override suspend fun execute(request: AgentRequest) =
                ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", outputText)
        }
        val cloud = object : CloudModelExecutor {
            override fun availability(): ModelAvailability =
                if (isCloud) ModelAvailability.Available("gemini-2.5-flash", cap, 300L)
                else ModelAvailability.Unavailable("Local mode")

            override suspend fun execute(request: AgentRequest) =
                ModelExecutionResult.Success(request.id, "gemini-2.5-flash", outputText)
        }
        val ctxProvider = object : RoutingContextProvider {
            override fun currentContext(): RoutingContext = RoutingContext(
                localModel = local.availability(),
                cloudModel = cloud.availability(),
                network = NetworkAvailability.Available(),
                constraints = RoutingConstraints(
                    allowCloudProcessing = isCloud,
                    allowUnclassifiedInCloud = isCloud,
                    allowFallback = false,
                ),
            )
        }
        return DefaultAgentOrchestrator(
            taskPlanner = object : TaskPlanner {
                override suspend fun plan(request: AgentRequest): PlanningResult =
                    PlanningResult.NoToolMatch(
                        TaskIntent(IntentCategory.UNSUPPORTED, request.rawText, IntentSupport.Unsupported("model")),
                        "model",
                    )
            },
            toolRegistry = DefaultToolRegistry(emptyList()),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            requestAnalyzer = RuleBasedRequestAnalyzer(),
            cahraRouter = DefaultCahraRouter(),
            routingContextProvider = ctxProvider,
            localModelExecutor = local,
            cloudModelExecutor = cloud,
            taskExecutionRepository = ledger,
        )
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

        override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> =
            SystemReadResult.Success(emptyList())

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome =
            ClipboardWriteOutcome.Failed("unused")
    }

    private class ConflictAwareTaskRepository(
        var throwOnCommit: Throwable? = null,
        val failOnCommitException: Throwable? = null,
        val throwAfterCommit: Throwable? = null,
        val failOnReconcile: Boolean = false,
        var onBeforeCommit: (() -> Unit)? = null,
    ) : TaskExecutionRepository {
        val tasks = linkedMapOf<String, TaskExecutionRecord>()
        val pending = linkedMapOf<String, PendingAssistantResponseRecord>()
        val persistedChat = linkedMapOf<String, ChatMessage>()

        fun seedCompletedTask(
            requestId: String,
            userMessageId: String?,
            responseText: String?,
            pendingRole: MessageRole = MessageRole.ASSISTANT,
        ) {
            tasks[requestId] = TaskExecutionRecord(
                requestId = requestId,
                userMessageId = userMessageId,
                route = "LOCAL_MODEL",
                status = ExecutionTaskStatus.COMPLETED,
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                createdAt = 10L,
                updatedAt = 20L,
            )
            if (responseText != null) {
                pending[requestId] = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = AssistantMessageIds.forRequest(requestId),
                    userMessageId = userMessageId,
                    responseText = responseText,
                    role = pendingRole,
                    createdAt = 10L,
                    updatedAt = 20L,
                )
            }
        }

        override suspend fun recordPlanningStarted(requestId: String, userMessageId: String?, createdAt: Long) {
            if (!tasks.containsKey(requestId)) {
                tasks[requestId] = TaskExecutionRecord(
                    requestId = requestId,
                    userMessageId = userMessageId,
                    status = ExecutionTaskStatus.PLANNING,
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                    createdAt = createdAt,
                    updatedAt = createdAt,
                )
            }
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
                createdAt = prev?.createdAt ?: updatedAt,
                updatedAt = updatedAt,
            )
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
                route = route,
                status = ExecutionTaskStatus.EXECUTING,
                sideEffectClass = sideEffectClass,
                createdAt = prev?.createdAt ?: updatedAt,
                updatedAt = updatedAt,
            )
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
        ) {}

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
            tasks[requestId] = cur.copy(
                status = targetStatus,
                errorCode = errorCode,
                errorSummary = errorSummary,
                updatedAt = updatedAt,
            )
        }

        override suspend fun commitCompletedWithPendingResponse(
            requestId: String,
            pendingResponse: PendingAssistantResponseRecord,
            completedStepId: String?,
            completedStepSummary: String?,
            completedStepCount: Int?,
            updatedAt: Long,
        ) {
            onBeforeCommit?.invoke()
            throwOnCommit?.let { throw it }
            failOnCommitException?.let { throw it }
            val existing = tasks[requestId] ?: error("Missing task $requestId")
            if (existing.status == ExecutionTaskStatus.COMPLETED) {
                when (val check = reconcileCompletedOutcome(requestId, pendingResponse)) {
                    is DurableCompletionReconciliation.ExactMatch -> return
                    is DurableCompletionReconciliation.ConflictingDurableRecord ->
                        throw MessageContentConflictException(pendingResponse.messageId, check.reason)
                    else -> throw IllegalStateException("Legacy missing reply")
                }
            }
            tasks[requestId] = existing.copy(
                status = ExecutionTaskStatus.COMPLETED,
                completedStepCount = completedStepCount ?: existing.completedStepCount,
                updatedAt = updatedAt,
            )
            pending[requestId] = pendingResponse
            throwAfterCommit?.let { throw it }
        }

        override suspend fun reconcileCompletedOutcome(
            requestId: String,
            expectedPending: PendingAssistantResponseRecord,
        ): DurableCompletionReconciliation {
            if (failOnReconcile) {
                throw IOException("DB unavailable during reconciliation")
            }
            val expectedMessageId = expectedPending.messageId
            val task = tasks[requestId]
                ?: return DurableCompletionReconciliation.MissingDurableResponse(requestId, expectedMessageId, null, "missing task")
            val pend = pending[requestId]
            val chat = persistedChat[expectedMessageId]
            if (pend != null && (pend.responseText != expectedPending.responseText ||
                    pend.role != MessageRole.ASSISTANT ||
                    (pend.userMessageId != null && expectedPending.userMessageId != null && pend.userMessageId != expectedPending.userMessageId))
            ) {
                return DurableCompletionReconciliation.ConflictingDurableRecord(requestId, expectedMessageId, "Pending conflict")
            }
            if (chat != null && (chat.text != expectedPending.responseText || chat.role != MessageRole.ASSISTANT)) {
                return DurableCompletionReconciliation.ConflictingDurableRecord(requestId, expectedMessageId, "Chat conflict")
            }
            if (task.status != ExecutionTaskStatus.COMPLETED) {
                return DurableCompletionReconciliation.MissingDurableResponse(requestId, expectedMessageId, task.status, "Not completed")
            }
            if (pend == null && chat == null) {
                return DurableCompletionReconciliation.MissingDurableResponse(requestId, expectedMessageId, task.status, "Missing durable response")
            }
            return DurableCompletionReconciliation.ExactMatch(requestId, expectedMessageId, pend != null, chat != null)
        }

        override suspend fun getPendingResponse(requestId: String): PendingAssistantResponseRecord? = pending[requestId]
        override suspend fun recordUncertainOutcomeBestEffort(requestId: String, stepId: String?, errorSummary: String, updatedAt: Long) {}
        override suspend fun reconcileInterruptedTasks(nowMillis: Long): List<TaskExecutionRecord> = emptyList()
        override fun observeRecoveryTasks(): Flow<List<TaskExecutionRecord>> = MutableStateFlow(emptyList())
        override suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long) {}
        override suspend fun getTask(requestId: String): TaskExecutionRecord? = tasks[requestId]
        override suspend fun getStepsForTask(requestId: String): List<StepExecutionRecord> = emptyList()
        override suspend fun pruneOldTerminalTasks(maxRetained: Int): Int = 0
    }
}
