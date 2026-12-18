package com.helios.mobile.data.local

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.dao.PendingAssistantResponseDao
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.data.local.entity.TaskExecutionEntity
import com.helios.mobile.data.repository.ChatRepositoryImpl
import com.helios.mobile.data.repository.TaskExecutionRepositoryImpl
import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.DurableCompletionReconciliation
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.PendingResponseFlushResult
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M8Phase3_1OutboxInstrumentedTest {

    private val dbName = "helios-m8-phase3-1-outbox.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun openDb(): HeliosDatabase =
        Room.databaseBuilder(context, HeliosDatabase::class.java, dbName)
            .addMigrations(
                HeliosDatabaseMigrations.MIGRATION_1_2,
                HeliosDatabaseMigrations.MIGRATION_2_3,
            )
            .allowMainThreadQueries()
            .build()

    @Test
    fun scenarioA_genuinePreCommitFailure_preservesOutboxAndRetriesCleanlyWithoutToolRerun() = runBlocking {
        val db = openDb()
        try {
            val gateway = CountingGateway()
            val faultChatDao = PreCommitFailingChatDao(db.chatMessageDao(), failAssistantInsertOnce = true)
            val taskRepo = TaskExecutionRepositoryImpl(
                database = db,
                dao = db.taskExecutionDao(),
                pendingDao = db.pendingAssistantResponseDao(),
                chatMessageDao = faultChatDao,
            )
            val chatRepo = ChatRepositoryImpl(faultChatDao)
            var plannerCalls = 0
            val orchestrator = DefaultAgentOrchestrator(
                taskPlanner = object : TaskPlanner {
                    override suspend fun plan(request: AgentRequest): PlanningResult {
                        plannerCalls++
                        return PlanningResult.Planned(
                            TaskIntent(IntentCategory.SYSTEM_DEVICE_INFO, "device", IntentSupport.Supported),
                            TaskPlan("plan-a", request.id, listOf(PlanStep("s1", DeviceInfoTool.TOOL_ID)), "device info"),
                        )
                    }
                },
                toolRegistry = DefaultToolRegistry(listOf(DeviceInfoTool(gateway))),
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                taskExecutionRepository = taskRepo,
            )
            val vm = ChatViewModel(
                chatRepository = chatRepo,
                agentOrchestrator = orchestrator,
                taskExecutionRepository = taskRepo,
            )
            val collectJob = launch(Dispatchers.Main.immediate) { vm.uiState.collect {} }

            try {
                assertTrue(runOnMainSync { vm.sendMessage("Show device info") })

                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline &&
                    (vm.uiState.value.isProcessing || vm.uiState.value.pendingAssistantResponses.isEmpty())
                ) {
                    delay(20L)
                }

                // Genuine pre-commit failure: 0 assistant rows on disk, 1 outbox row, task COMPLETED.
                val messagesBefore = db.chatMessageDao().observeMessages().first()
                assertEquals(0, messagesBefore.count { it.role == MessageRole.ASSISTANT.name })
                assertEquals(1, db.pendingAssistantResponseDao().countAll())
                val pending = vm.uiState.value.pendingAssistantResponses.single()
                assertEquals(ExecutionTaskStatus.COMPLETED, taskRepo.getTask(pending.requestId)?.status)
                assertEquals(1, plannerCalls)
                assertEquals(1, gateway.deviceInfoCalls)

                // Retry via ViewModel persists exactly once without re-running planner or tool.
                runOnMainSync { vm.retryPendingResponse(pending.requestId) }
                val retryDeadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < retryDeadline &&
                    vm.uiState.value.pendingAssistantResponses.isNotEmpty()
                ) {
                    delay(20L)
                }

                val messagesAfter = db.chatMessageDao().observeMessages().first()
                val assistantRows = messagesAfter.filter { it.role == MessageRole.ASSISTANT.name }
                assertEquals(1, assistantRows.size)
                assertEquals(AssistantMessageIds.forRequest(pending.requestId), assistantRows.single().id)
                assertEquals(0, db.pendingAssistantResponseDao().countAll())
                assertEquals(1, plannerCalls)
                assertEquals(1, gateway.deviceInfoCalls)
            } finally {
                collectJob.cancel()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioB_postCommitAckFailure_reconcilesCommittedMessageWithoutDuplicates() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val requestId = "req-scen-b"
            seedExecutingTask(repo, requestId)
            repo.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = AssistantMessageIds.forRequest(requestId),
                    responseText = "Committed reply content",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                ),
                completedStepId = "s1",
                updatedAt = 1000L,
            )

            // Full flush transaction commits, caller loses ack after commit.
            val committed = repo.commitPendingResponseToChat(requestId, "Committed reply content", 2000L)
            assertTrue(committed is PendingResponseFlushResult.Persisted)
            assertEquals(0, db.pendingAssistantResponseDao().countAll())

            // Re-running flush verifies committed chat_messages row against expected text -> AlreadyPersisted.
            val reconciled = repo.commitPendingResponseToChat(requestId, "Committed reply content", 3000L)
            assertTrue(reconciled is PendingResponseFlushResult.AlreadyPersisted)
            assertEquals(1, db.chatMessageDao().observeMessages().first().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioC_midTransactionFailureAfterInsertBeforeDelete_rollsBackAtomicallyAndPreservesOutbox() = runBlocking {
        val db = openDb()
        try {
            val midFailPendingDao = MidTxFailingPendingDao(db.pendingAssistantResponseDao(), failDeleteOnce = true)
            val repo = TaskExecutionRepositoryImpl(
                database = db,
                dao = db.taskExecutionDao(),
                pendingDao = midFailPendingDao,
                chatMessageDao = db.chatMessageDao(),
            )
            val requestId = "req-scen-c"
            seedExecutingTask(repo, requestId)
            repo.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = AssistantMessageIds.forRequest(requestId),
                    responseText = "Transactional rollback check",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                ),
                completedStepId = "s1",
                updatedAt = 1000L,
            )

            var threw = false
            try {
                repo.commitPendingResponseToChat(requestId, "Transactional rollback check", 2000L)
            } catch (_: SQLiteException) {
                threw = true
            }
            assertTrue(threw)
            // Rollback means 0 rows in chat_messages and original outbox record remains intact.
            assertEquals(0, db.chatMessageDao().observeMessages().first().size)
            assertEquals(1, db.pendingAssistantResponseDao().countAll())

            // Succeeds on retry without duplicate.
            val outcome = repo.commitPendingResponseToChat(requestId, "Transactional rollback check", 3000L)
            assertTrue(outcome is PendingResponseFlushResult.Persisted)
            assertEquals(1, db.chatMessageDao().observeMessages().first().size)
            assertEquals(0, db.pendingAssistantResponseDao().countAll())
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioD_concurrentDuplicateSaves_produceExactlyOneRow() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val requestId = "req-concurrent"
            seedExecutingTask(repo, requestId)
            repo.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = AssistantMessageIds.forRequest(requestId),
                    responseText = "Concurrent safe reply",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                ),
                completedStepId = "s1",
                updatedAt = 1000L,
            )

            val firstCall = async(Dispatchers.IO) {
                repo.commitPendingResponseToChat(requestId, "Concurrent safe reply", 2000L)
            }
            val secondCall = async(Dispatchers.IO) {
                repo.commitPendingResponseToChat(requestId, "Concurrent safe reply", 2001L)
            }
            val r1 = firstCall.await()
            val r2 = secondCall.await()

            val outcomes = listOf(r1, r2)
            assertEquals(1, outcomes.count { it is PendingResponseFlushResult.Persisted })
            assertEquals(1, outcomes.count { it is PendingResponseFlushResult.AlreadyPersisted })
            assertEquals(1, db.chatMessageDao().observeMessages().first().size)
            assertEquals(0, db.pendingAssistantResponseDao().countAll())
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioE_contentConflict_preservesBothRecordsAndReportsConflict() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val requestId = "req-conflict-inst"
            val messageId = AssistantMessageIds.forRequest(requestId)
            db.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = messageId,
                    text = "Original saved assistant reply",
                    role = MessageRole.ASSISTANT.name,
                    createdAt = 900L,
                )
            )
            seedExecutingTask(repo, requestId)
            repo.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = messageId,
                    responseText = "Conflicting new assistant reply",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                ),
                completedStepId = "s1",
                updatedAt = 1000L,
            )

            val result = repo.commitPendingResponseToChat(requestId, null, 2000L)
            assertTrue(result is PendingResponseFlushResult.ContentConflict)

            // Both records remain untouched; neither overwritten.
            assertEquals("Original saved assistant reply", db.chatMessageDao().getMessageById(messageId)?.text)
            val pending = db.pendingAssistantResponseDao().getByRequestId(requestId)
            assertNotNull(pending)
            assertEquals("Conflicting new assistant reply", pending?.responseText)
            assertEquals("CONTENT_CONFLICT", pending?.lastErrorCode)
        } finally {
            db.close()
        }
    }

    @Test
    fun scenarioI_retentionProtectionLegacyNoticeAndDeletionSafety() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val taskDao = db.taskExecutionDao()
            val chatDao = db.chatMessageDao()

            // Seed 115 completed historical tasks.
            for (i in 1..115) {
                taskDao.insertTask(
                    TaskExecutionEntity(
                        requestId = "old-$i",
                        userMessageId = null,
                        route = "TOOL_EXECUTION",
                        status = ExecutionTaskStatus.COMPLETED.name,
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                        toolIdsCsv = "device_info",
                        stepCount = 1,
                        completedStepCount = 1,
                        errorCode = null,
                        errorSummary = null,
                        recoveryDismissed = false,
                        createdAt = i.toLong(),
                        updatedAt = i.toLong(),
                    )
                )
            }

            // Seed pending response whose created_at/updated_at is OLDEST (1L) -> must survive pruning!
            seedExecutingTask(repo, "req-oldest-pending", updatedAt = 1L)
            repo.commitCompletedWithPendingResponse(
                requestId = "req-oldest-pending",
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = "req-oldest-pending",
                    messageId = AssistantMessageIds.forRequest("req-oldest-pending"),
                    responseText = "Oldest pending reply must not prune",
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
                completedStepId = "s1",
                updatedAt = 1L,
            )

            repo.pruneOldTerminalTasks(100)
            assertNotNull(repo.getPendingResponse("req-oldest-pending"))
            assertNotNull(repo.getTask("req-oldest-pending"))

            // Flush it -> now becomes normal terminal history and gets pruned when over 100.
            assertTrue(
                repo.commitPendingResponseToChat("req-oldest-pending", null, 2_000L) is PendingResponseFlushResult.Persisted
            )
            assertNull(repo.getPendingResponse("req-oldest-pending"))
            assertEquals(1, chatDao.observeMessages().first().size)

            // Legacy v2 completed task whose user message still exists (no reply saved, no outbox row).
            chatDao.insertMessage(ChatMessageEntity("u-leg-1", "User query", MessageRole.USER.name, 50L))
            taskDao.insertTask(
                TaskExecutionEntity(
                    requestId = "legacy-v2-missing",
                    userMessageId = "u-leg-1",
                    route = "TOOL_EXECUTION",
                    status = ExecutionTaskStatus.COMPLETED.name,
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                    toolIdsCsv = "device_info",
                    stepCount = 1,
                    completedStepCount = 1,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = 50L,
                    updatedAt = 55L,
                )
            )
            // Legacy task whose user message was deleted (missing from chat_messages) -> must NOT surface.
            taskDao.insertTask(
                TaskExecutionEntity(
                    requestId = "legacy-deleted-convo",
                    userMessageId = "u-deleted",
                    route = "TOOL_EXECUTION",
                    status = ExecutionTaskStatus.COMPLETED.name,
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                    toolIdsCsv = "device_info",
                    stepCount = 1,
                    completedStepCount = 1,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = 60L,
                    updatedAt = 65L,
                )
            )

            val legacyList = repo.observeLegacyCompletedMissingReplies().first()
            assertEquals(listOf("legacy-v2-missing"), legacyList.map { it.requestId })
        } finally {
            db.close()
        }
    }

    @Test
    fun m8Hardening_duplicateParentInsertAbortsSafelyWithoutCascadingStepsOrOutbox() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val taskDao = db.taskExecutionDao()
            val pendingDao = db.pendingAssistantResponseDao()
            val requestId = "req-hardening-abort"

            // Verify existing repository insert -> update -> complete flow preserves userMessageId and createdAt.
            repo.recordPlanningStarted(requestId = requestId, userMessageId = "u-hardening-1", createdAt = 1_000L)
            repo.recordPlanningStarted(requestId = requestId, userMessageId = "u-overwrite-attempt", createdAt = 9_999L)
            val afterPlanning = repo.getTask(requestId)!!
            assertEquals("u-hardening-1", afterPlanning.userMessageId)
            assertEquals(1_000L, afterPlanning.createdAt)

            repo.recordAwaitingConfirmation(
                requestId = requestId,
                userMessageId = "u-overwrite-attempt",
                route = "TOOL_EXECUTION",
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                step = StepExecutionRecord(
                    stepId = "step-1",
                    requestId = requestId,
                    stepIndex = 0,
                    toolId = "launch_app",
                    sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                    status = StepExecutionStatus.AWAITING_CONFIRMATION,
                    updatedAt = 1_100L,
                ),
                updatedAt = 1_100L,
            )
            repo.beginWriteAheadExecution(
                requestId = requestId,
                userMessageId = null,
                route = "TOOL_EXECUTION",
                sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                steps = listOf(
                    StepExecutionRecord(
                        stepId = "step-1",
                        requestId = requestId,
                        stepIndex = 0,
                        toolId = "launch_app",
                        sideEffectClass = ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT,
                        status = StepExecutionStatus.EXECUTING,
                        updatedAt = 1_200L,
                    )
                ),
                updatedAt = 1_200L,
            )
            repo.commitCompletedWithPendingResponse(
                requestId = requestId,
                pendingResponse = PendingAssistantResponseRecord(
                    requestId = requestId,
                    messageId = AssistantMessageIds.forRequest(requestId),
                    userMessageId = "u-hardening-1",
                    responseText = "Opened Settings safely.",
                    createdAt = 1_300L,
                    updatedAt = 1_300L,
                ),
                completedStepId = "step-1",
                completedStepSummary = "launch_app completed",
                completedStepCount = 1,
                updatedAt = 1_300L,
            )

            // Duplicate direct parent insertion must ABORT instead of triggering ON DELETE CASCADE.
            val duplicateException = runCatching {
                taskDao.insertTask(
                    TaskExecutionEntity(
                        requestId = requestId,
                        userMessageId = "u-rogue",
                        route = "CLOUD_MODEL",
                        status = ExecutionTaskStatus.PLANNING.name,
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                        toolIdsCsv = "rogue",
                        stepCount = 99,
                        completedStepCount = 0,
                        errorCode = "ROGUE",
                        errorSummary = "Should abort",
                        recoveryDismissed = false,
                        createdAt = 9_999L,
                        updatedAt = 9_999L,
                    )
                )
            }.exceptionOrNull()
            assertTrue(
                "Expected SQLiteConstraintException on duplicate parent insert, got $duplicateException",
                duplicateException is SQLiteConstraintException,
            )

            // Existing task execution, child steps, and pending assistant response must all remain intact.
            val intactTask = taskDao.getTask(requestId)
            assertNotNull(intactTask)
            assertEquals(ExecutionTaskStatus.COMPLETED.name, intactTask!!.status)
            assertEquals("u-hardening-1", intactTask.userMessageId)
            assertEquals(1_000L, intactTask.createdAt)
            assertEquals(1, taskDao.getStepsForTask(requestId).size)
            assertEquals(StepExecutionStatus.COMPLETED.name, taskDao.getStep(requestId, "step-1")!!.status)
            val intactPending = pendingDao.getByRequestId(requestId)
            assertNotNull(intactPending)
            assertEquals("Opened Settings safely.", intactPending!!.responseText)
        } finally {
            db.close()
        }
    }

    @Test
    fun m9Phase1_reconcileCompletedOutcome_verifiesOutboxAndChatAndRejectsLegacyOverwrite() = runBlocking {
        val db = openDb()
        try {
            val repo = TaskExecutionRepositoryImpl(db)
            val taskDao = db.taskExecutionDao()
            val chatDao = db.chatMessageDao()
            val requestId = "req-reconcile-room"
            val messageId = AssistantMessageIds.forRequest(requestId)

            repo.recordPlanningStarted(requestId, "u-rec-1", 100L)
            repo.beginWriteAheadExecution(
                requestId = requestId,
                userMessageId = "u-rec-1",
                route = "LOCAL_MODEL",
                sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                steps = emptyList(),
                updatedAt = 150L,
            )
            val expected = PendingAssistantResponseRecord(
                requestId = requestId,
                messageId = messageId,
                userMessageId = "u-rec-1",
                responseText = "Verified room reply",
                role = MessageRole.ASSISTANT,
                createdAt = 200L,
                updatedAt = 200L,
            )
            repo.commitCompletedWithPendingResponse(requestId, expected, updatedAt = 200L)

            // 1. Outbox present -> ExactMatch
            assertTrue(
                repo.reconcileCompletedOutcome(requestId, expected) is DurableCompletionReconciliation.ExactMatch
            )

            // 2. Conflicting persisted chat row alongside matching outbox -> ConflictingDurableRecord
            chatDao.insertMessage(ChatMessageEntity(messageId, "Mismatch chat", MessageRole.ASSISTANT.name, 201L))
            assertTrue(
                repo.reconcileCompletedOutcome(requestId, expected) is DurableCompletionReconciliation.ConflictingDurableRecord
            )

            // 3. Legacy completed task with missing outbox and missing chat row -> refuses replacement
            val legacyReqId = "req-legacy-room"
            taskDao.insertTask(
                TaskExecutionEntity(
                    requestId = legacyReqId,
                    userMessageId = "u-leg",
                    route = "LOCAL_MODEL",
                    status = ExecutionTaskStatus.COMPLETED.name,
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                    toolIdsCsv = "gemma3-1b-it-int4",
                    stepCount = 1,
                    completedStepCount = 1,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = 300L,
                    updatedAt = 300L,
                )
            )
            val legacyAttempt = PendingAssistantResponseRecord(
                requestId = legacyReqId,
                messageId = AssistantMessageIds.forRequest(legacyReqId),
                userMessageId = "u-leg",
                responseText = "Should not be attached",
                role = MessageRole.ASSISTANT,
                createdAt = 400L,
                updatedAt = 400L,
            )
            assertTrue(
                repo.reconcileCompletedOutcome(legacyReqId, legacyAttempt) is DurableCompletionReconciliation.MissingDurableResponse
            )
            val attachError = runCatching {
                repo.commitCompletedWithPendingResponse(legacyReqId, legacyAttempt, updatedAt = 400L)
            }.exceptionOrNull()
            assertTrue(attachError is IllegalStateException)
            assertNull(repo.getPendingResponse(legacyReqId))
        } finally {
            db.close()
        }
    }

    private suspend fun seedExecutingTask(
        repo: TaskExecutionRepositoryImpl,
        requestId: String,
        updatedAt: Long = 500L,
    ) {
        repo.beginWriteAheadExecution(
            requestId = requestId,
            userMessageId = null,
            route = "TOOL_EXECUTION",
            sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
            steps = listOf(
                StepExecutionRecord(
                    stepId = "s1",
                    requestId = requestId,
                    stepIndex = 0,
                    toolId = "device_info",
                    sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                    status = StepExecutionStatus.EXECUTING,
                    updatedAt = updatedAt,
                )
            ),
            updatedAt = updatedAt,
        )
    }

    private fun <T> runOnMainSync(block: () -> T): T {
        var out: T? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            out = block()
        }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    private class PreCommitFailingChatDao(
        private val delegate: ChatMessageDao,
        private var failAssistantInsertOnce: Boolean,
    ) : ChatMessageDao by delegate {
        override suspend fun insertMessage(message: ChatMessageEntity) {
            if (failAssistantInsertOnce && message.role == MessageRole.ASSISTANT.name) {
                failAssistantInsertOnce = false
                throw SQLiteException("Simulated pre-commit chat_messages failure")
            }
            delegate.insertMessage(message)
        }
    }

    private class MidTxFailingPendingDao(
        private val delegate: PendingAssistantResponseDao,
        private var failDeleteOnce: Boolean,
    ) : PendingAssistantResponseDao by delegate {
        override suspend fun deleteByRequestId(requestId: String): Int {
            if (failDeleteOnce) {
                failDeleteOnce = false
                throw SQLiteException("Simulated mid-transaction failure after chat insert")
            }
            return delegate.deleteByRequestId(requestId)
        }
    }

    private class CountingGateway : SystemToolsGateway {
        var deviceInfoCalls = 0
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
    }
}
