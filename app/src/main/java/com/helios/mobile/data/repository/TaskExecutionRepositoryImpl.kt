package com.helios.mobile.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.helios.mobile.data.local.HeliosDatabase
import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.dao.PendingAssistantResponseDao
import com.helios.mobile.data.local.dao.TaskExecutionDao
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.data.local.entity.PendingAssistantResponseEntity
import com.helios.mobile.data.local.entity.StepExecutionEntity
import com.helios.mobile.data.local.entity.TaskExecutionEntity
import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.DurableCompletionReconciliation
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionStateMachine
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.LedgerSanitizer
import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.PendingResponseFlushResult
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.memory.TaskExecutionRecord
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.ConcurrentHashMap

/**
 * Room-backed implementation of [TaskExecutionRepository].
 * Uses database transactions to enforce state-machine invariants and bounded history retention.
 */
class TaskExecutionRepositoryImpl(
    private val database: HeliosDatabase,
    private val dao: TaskExecutionDao = database.taskExecutionDao(),
    private val pendingDao: PendingAssistantResponseDao = database.pendingAssistantResponseDao(),
    private val chatMessageDao: ChatMessageDao = database.chatMessageDao(),
) : TaskExecutionRepository {

    // Tracks request IDs created or actively driven in the current OS process so concurrent
    // startup reconciliation only marks stranded rows from terminated prior processes.
    private val activeInProcessRequestIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override suspend fun recordPlanningStarted(
        requestId: String,
        userMessageId: String?,
        createdAt: Long,
    ) {
        database.withTransaction {
            val existing = dao.getTask(requestId)
            if (existing != null) {
                activeInProcessRequestIds.add(requestId)
                return@withTransaction
            }
            try {
                dao.insertTask(
                    TaskExecutionEntity(
                        requestId = requestId,
                        userMessageId = userMessageId,
                        route = null,
                        status = ExecutionTaskStatus.PLANNING.name,
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT.name,
                        toolIdsCsv = "",
                        stepCount = 0,
                        completedStepCount = 0,
                        errorCode = null,
                        errorSummary = null,
                        recoveryDismissed = false,
                        createdAt = createdAt,
                        updatedAt = createdAt,
                    )
                )
            } catch (constraint: SQLiteConstraintException) {
                if (dao.getTask(requestId) == null) throw constraint
            }
            activeInProcessRequestIds.add(requestId)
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
        database.withTransaction {
            insertOrUpdateParentTask(
                requestId = requestId,
                targetStatus = ExecutionTaskStatus.AWAITING_CONFIRMATION,
            ) { existing ->
                TaskExecutionEntity(
                    requestId = requestId,
                    userMessageId = existing?.userMessageId ?: userMessageId,
                    route = route,
                    status = ExecutionTaskStatus.AWAITING_CONFIRMATION.name,
                    sideEffectClass = sideEffectClass.name,
                    toolIdsCsv = step.toolId,
                    stepCount = 1,
                    completedStepCount = 0,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = existing?.createdAt ?: updatedAt,
                    updatedAt = updatedAt,
                )
            }
            dao.upsertStep(step.toEntity())
            activeInProcessRequestIds.add(requestId)
        }
    }

    override suspend fun beginWriteAheadExecution(
        requestId: String,
        userMessageId: String?,
        route: String?,
        sideEffectClass: ExecutionSideEffectClass,
        steps: List<StepExecutionRecord>,
        updatedAt: Long,
    ) {
        database.withTransaction {
            val toolIdsCsv = steps.joinToString(",") { it.toolId }
            insertOrUpdateParentTask(
                requestId = requestId,
                targetStatus = ExecutionTaskStatus.EXECUTING,
            ) { existing ->
                TaskExecutionEntity(
                    requestId = requestId,
                    userMessageId = existing?.userMessageId ?: userMessageId,
                    route = route ?: existing?.route,
                    status = ExecutionTaskStatus.EXECUTING.name,
                    sideEffectClass = sideEffectClass.name,
                    toolIdsCsv = toolIdsCsv,
                    stepCount = steps.size,
                    completedStepCount = existing?.completedStepCount ?: 0,
                    errorCode = null,
                    errorSummary = null,
                    recoveryDismissed = false,
                    createdAt = existing?.createdAt ?: updatedAt,
                    updatedAt = updatedAt,
                )
            }
            if (steps.isNotEmpty()) {
                dao.upsertSteps(steps.map { it.toEntity() })
            }
            activeInProcessRequestIds.add(requestId)
        }
    }

    private suspend fun insertOrUpdateParentTask(
        requestId: String,
        targetStatus: ExecutionTaskStatus,
        buildEntity: (existing: TaskExecutionEntity?) -> TaskExecutionEntity,
    ) {
        val existing = dao.getTask(requestId)
        if (existing != null) {
            ExecutionStateMachine.validateTransition(
                ExecutionTaskStatus.valueOf(existing.status),
                targetStatus,
            )
            dao.updateTask(buildEntity(existing))
            return
        }
        try {
            dao.insertTask(buildEntity(null))
        } catch (constraint: SQLiteConstraintException) {
            val racedExisting = dao.getTask(requestId) ?: throw constraint
            ExecutionStateMachine.validateTransition(
                ExecutionTaskStatus.valueOf(racedExisting.status),
                targetStatus,
            )
            dao.updateTask(buildEntity(racedExisting))
        }
    }

    override suspend fun markStepExecuting(
        requestId: String,
        stepId: String,
        updatedAt: Long,
    ) {
        database.withTransaction {
            val task = dao.getTask(requestId)
            val existingStep = dao.getStep(requestId, stepId) ?: return@withTransaction
            dao.updateStep(
                existingStep.copy(
                    status = StepExecutionStatus.EXECUTING.name,
                    updatedAt = updatedAt,
                )
            )
            if (task != null) {
                dao.updateTask(task.copy(updatedAt = updatedAt))
            }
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
        database.withTransaction {
            val existingStep = dao.getStep(requestId, stepId)
            if (existingStep != null) {
                dao.updateStep(
                    existingStep.copy(
                        status = status.name,
                        sanitizedSummary = LedgerSanitizer.sanitizeSummary(sanitizedSummary),
                        errorCode = errorCode,
                        updatedAt = updatedAt,
                    )
                )
            }
            val task = dao.getTask(requestId)
            if (task != null) {
                dao.updateTask(
                    task.copy(
                        completedStepCount = completedStepCount,
                        updatedAt = updatedAt,
                    )
                )
            }
        }
    }

    override suspend fun commitTerminalStatus(
        requestId: String,
        targetStatus: ExecutionTaskStatus,
        completedStepCount: Int?,
        errorCode: String?,
        errorSummary: String?,
        updatedAt: Long,
    ) {
        require(targetStatus.isTerminal) {
            "commitTerminalStatus requires a terminal status, got $targetStatus"
        }
        database.withTransaction {
            val existing = dao.getTask(requestId) ?: run {
                activeInProcessRequestIds.remove(requestId)
                return@withTransaction
            }
            val currentStatus = ExecutionTaskStatus.valueOf(existing.status)
            if (currentStatus.isTerminal) {
                activeInProcessRequestIds.remove(requestId)
                return@withTransaction
            }
            ExecutionStateMachine.validateTransition(currentStatus, targetStatus)

            val existingSteps = dao.getStepsForTask(requestId)
            val reconciledSteps = existingSteps.mapNotNull { step ->
                val stepStatus = StepExecutionStatus.valueOf(step.status)
                if (stepStatus.isTerminal) {
                    null
                } else {
                    val mappedStepStatus = when (targetStatus) {
                        ExecutionTaskStatus.CANCELLED -> StepExecutionStatus.CANCELLED
                        ExecutionTaskStatus.INTERRUPTED -> StepExecutionStatus.INTERRUPTED
                        ExecutionTaskStatus.UNCERTAIN_OUTCOME ->
                            if (stepStatus == StepExecutionStatus.EXECUTING) {
                                StepExecutionStatus.UNCERTAIN_OUTCOME
                            } else {
                                StepExecutionStatus.CANCELLED
                            }
                        ExecutionTaskStatus.COMPLETED -> StepExecutionStatus.COMPLETED
                        ExecutionTaskStatus.FAILED,
                        ExecutionTaskStatus.PARTIAL_FAILURE ->
                            if (stepStatus == StepExecutionStatus.EXECUTING ||
                                stepStatus == StepExecutionStatus.AWAITING_CONFIRMATION
                            ) {
                                StepExecutionStatus.FAILED
                            } else {
                                StepExecutionStatus.CANCELLED
                            }
                        else -> StepExecutionStatus.FAILED
                    }
                    step.copy(
                        status = mappedStepStatus.name,
                        errorCode = errorCode ?: mappedStepStatus.name,
                        updatedAt = updatedAt,
                    )
                }
            }
            if (reconciledSteps.isNotEmpty()) {
                dao.upsertSteps(reconciledSteps)
            }
            val completedFromSteps = if (existingSteps.isNotEmpty()) {
                val mergedSteps = existingSteps.map { orig ->
                    reconciledSteps.firstOrNull { it.stepId == orig.stepId } ?: orig
                }
                mergedSteps.count { it.status == StepExecutionStatus.COMPLETED.name }
            } else {
                existing.completedStepCount
            }

            dao.updateTask(
                existing.copy(
                    status = targetStatus.name,
                    completedStepCount = completedStepCount ?: completedFromSteps,
                    errorCode = errorCode,
                    errorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                    updatedAt = updatedAt,
                )
            )
            dao.pruneEligibleTerminalTasks(TaskExecutionRepository.DEFAULT_MAX_RETAINED_TERMINAL_TASKS)
            activeInProcessRequestIds.remove(requestId)
        }
    }

    override suspend fun commitCompletedWithPendingResponse(
        requestId: String,
        pendingResponse: PendingAssistantResponseRecord,
        completedStepId: String?,
        completedStepSummary: String?,
        completedStepCount: Int?,
        updatedAt: Long,
    ) {
        database.withTransaction {
            val existing = dao.getTask(requestId)
                ?: error("Cannot atomically complete missing task execution '$requestId'.")
            val currentStatus = ExecutionTaskStatus.valueOf(existing.status)
            if (currentStatus == ExecutionTaskStatus.COMPLETED) {
                when (
                    val reconciliation = verifyCompletedOutcomeInTransaction(
                        requestId = requestId,
                        existing = existing,
                        expectedPending = pendingResponse,
                    )
                ) {
                    is DurableCompletionReconciliation.ExactMatch -> {
                        activeInProcessRequestIds.remove(requestId)
                        return@withTransaction
                    }

                    is DurableCompletionReconciliation.ConflictingDurableRecord -> {
                        throw MessageContentConflictException(
                            messageId = pendingResponse.messageId,
                            message = reconciliation.reason,
                        )
                    }

                    is DurableCompletionReconciliation.MissingDurableResponse,
                    is DurableCompletionReconciliation.Inconclusive -> {
                        throw IllegalStateException(
                            "Completed task '$requestId' has no matching durable response; refusing to attach replacement output."
                        )
                    }
                }
            } else {
                ExecutionStateMachine.validateTransition(currentStatus, ExecutionTaskStatus.COMPLETED)
            }

            if (completedStepId != null) {
                val targetStep = dao.getStep(requestId, completedStepId)
                if (targetStep != null) {
                    dao.updateStep(
                        targetStep.copy(
                            status = StepExecutionStatus.COMPLETED.name,
                            sanitizedSummary = LedgerSanitizer.sanitizeSummary(completedStepSummary),
                            errorCode = null,
                            updatedAt = updatedAt,
                        )
                    )
                }
            }
            val existingSteps = dao.getStepsForTask(requestId)
            val reconciledSteps = existingSteps.mapNotNull { step ->
                val sStatus = StepExecutionStatus.valueOf(step.status)
                if (sStatus.isTerminal) {
                    null
                } else {
                    step.copy(
                        status = StepExecutionStatus.COMPLETED.name,
                        errorCode = null,
                        updatedAt = updatedAt,
                    )
                }
            }
            if (reconciledSteps.isNotEmpty()) {
                dao.upsertSteps(reconciledSteps)
            }
            val finalCompletedCount = completedStepCount ?: if (existingSteps.isNotEmpty()) {
                existingSteps.size
            } else {
                existing.completedStepCount
            }

            dao.updateTask(
                existing.copy(
                    status = ExecutionTaskStatus.COMPLETED.name,
                    completedStepCount = finalCompletedCount,
                    errorCode = null,
                    errorSummary = null,
                    updatedAt = updatedAt,
                )
            )
            pendingDao.insert(pendingResponse.toEntity(existing))
            activeInProcessRequestIds.remove(requestId)
        }
    }

    override suspend fun commitPendingResponseToChat(
        requestId: String,
        expectedText: String?,
        nowMillis: Long,
    ): PendingResponseFlushResult {
        return database.withTransaction {
            val pending = pendingDao.getByRequestId(requestId)
            if (pending == null) {
                val expectedMessageId = AssistantMessageIds.forRequest(requestId)
                val existingMsg = chatMessageDao.getMessageById(expectedMessageId)
                    ?: return@withTransaction PendingResponseFlushResult.MissingPending(
                        requestId = requestId,
                        messageId = expectedMessageId,
                    )
                val task = dao.getTask(requestId)
                val taskOk = task == null || task.status == ExecutionTaskStatus.COMPLETED.name
                val roleOk = existingMsg.role == MessageRole.ASSISTANT.name
                val textOk = expectedText == null || existingMsg.text == expectedText
                return@withTransaction if (taskOk && roleOk && textOk) {
                    PendingResponseFlushResult.AlreadyPersisted(existingMsg.toChatMessage())
                } else {
                    PendingResponseFlushResult.ContentConflict(
                        requestId = requestId,
                        messageId = expectedMessageId,
                        reason = "Existing message '$expectedMessageId' conflicts with expected assistant output.",
                    )
                }
            }

            if (expectedText != null && pending.responseText != expectedText) {
                pendingDao.update(
                    pending.copy(
                        attemptCount = pending.attemptCount + 1,
                        lastErrorCode = "CONTENT_CONFLICT",
                        lastErrorSummary = "Expected output does not match durable pending response.",
                        updatedAt = nowMillis,
                    )
                )
                return@withTransaction PendingResponseFlushResult.ContentConflict(
                    requestId = requestId,
                    messageId = pending.messageId,
                    reason = "Pending response for '${pending.messageId}' conflicts with expected text.",
                )
            }

            val existingMsg = chatMessageDao.getMessageById(pending.messageId)
            if (existingMsg != null) {
                return@withTransaction if (
                    existingMsg.text == pending.responseText &&
                    existingMsg.role == pending.role
                ) {
                    pendingDao.deleteByRequestId(requestId)
                    dao.pruneEligibleTerminalTasks(TaskExecutionRepository.DEFAULT_MAX_RETAINED_TERMINAL_TASKS)
                    PendingResponseFlushResult.AlreadyPersisted(existingMsg.toChatMessage())
                } else {
                    pendingDao.update(
                        pending.copy(
                            attemptCount = pending.attemptCount + 1,
                            lastErrorCode = "CONTENT_CONFLICT",
                            lastErrorSummary = "Existing message ID conflicts with pending response.",
                            updatedAt = nowMillis,
                        )
                    )
                    PendingResponseFlushResult.ContentConflict(
                        requestId = requestId,
                        messageId = pending.messageId,
                        reason = "Existing saved message '${pending.messageId}' conflicts with pending response.",
                    )
                }
            }

            val messageEntity = ChatMessageEntity(
                id = pending.messageId,
                text = pending.responseText,
                role = pending.role,
                createdAt = pending.createdAt,
            )
            chatMessageDao.insertMessage(messageEntity)
            pendingDao.deleteByRequestId(requestId)
            dao.pruneEligibleTerminalTasks(TaskExecutionRepository.DEFAULT_MAX_RETAINED_TERMINAL_TASKS)
            PendingResponseFlushResult.Persisted(messageEntity.toChatMessage())
        }
    }

    override suspend fun recordPendingResponseSaveFailure(
        requestId: String,
        errorCode: String,
        errorSummary: String,
        updatedAt: Long,
    ) {
        runCatching {
            database.withTransaction {
                val existing = pendingDao.getByRequestId(requestId) ?: return@withTransaction
                pendingDao.update(
                    existing.copy(
                        attemptCount = existing.attemptCount + 1,
                        lastErrorCode = errorCode.take(48),
                        lastErrorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                        updatedAt = updatedAt,
                    )
                )
            }
        }
    }

    override fun observePendingResponses(): Flow<List<PendingAssistantResponseRecord>> {
        return pendingDao.observeAll().map { list ->
            list.map { it.toDomain() }
        }
    }

    override suspend fun getPendingResponsesSnapshot(): List<PendingAssistantResponseRecord> {
        return pendingDao.getAll().map { it.toDomain() }
    }

    override suspend fun getPendingResponse(requestId: String): PendingAssistantResponseRecord? {
        return pendingDao.getByRequestId(requestId)?.toDomain()
    }

    override fun observeLegacyCompletedMissingReplies(): Flow<List<TaskExecutionRecord>> {
        return dao.observeLegacyCompletedMissingReplies().map { entities ->
            entities
                .filterNot { it.requestId in activeInProcessRequestIds }
                .map { entity ->
                    val steps = dao.getStepsForTask(entity.requestId)
                    entity.toDomain(steps)
                }
        }
    }

    override suspend fun recordUncertainOutcomeBestEffort(
        requestId: String,
        stepId: String?,
        errorSummary: String,
        updatedAt: Long,
    ) {
        runCatching {
            database.withTransaction {
                val existing = dao.getTask(requestId) ?: return@withTransaction
                val currentStatus = ExecutionTaskStatus.valueOf(existing.status)
                if (currentStatus == ExecutionTaskStatus.UNCERTAIN_OUTCOME) {
                    return@withTransaction
                }
                if (currentStatus == ExecutionTaskStatus.EXECUTING) {
                    dao.updateTask(
                        existing.copy(
                            status = ExecutionTaskStatus.UNCERTAIN_OUTCOME.name,
                            errorCode = "UNCERTAIN_OUTCOME",
                            errorSummary = LedgerSanitizer.sanitizeSummary(errorSummary),
                            recoveryDismissed = false,
                            updatedAt = updatedAt,
                        )
                    )
                    if (stepId != null) {
                        val existingStep = dao.getStep(requestId, stepId)
                        if (existingStep != null) {
                            dao.updateStep(
                                existingStep.copy(
                                    status = StepExecutionStatus.UNCERTAIN_OUTCOME.name,
                                    errorCode = "UNCERTAIN_OUTCOME",
                                    updatedAt = updatedAt,
                                )
                            )
                        }
                    }
                    val remainingNonTerminal = dao.getStepsForTask(requestId).mapNotNull { step ->
                        val sStatus = StepExecutionStatus.valueOf(step.status)
                        if (sStatus.isTerminal || step.stepId == stepId) {
                            null
                        } else {
                            val mapped = if (sStatus == StepExecutionStatus.EXECUTING) {
                                StepExecutionStatus.UNCERTAIN_OUTCOME
                            } else {
                                StepExecutionStatus.CANCELLED
                            }
                            step.copy(
                                status = mapped.name,
                                errorCode = mapped.name,
                                updatedAt = updatedAt,
                            )
                        }
                    }
                    if (remainingNonTerminal.isNotEmpty()) {
                        dao.upsertSteps(remainingNonTerminal)
                    }
                    activeInProcessRequestIds.remove(requestId)
                } else if (currentStatus.isTerminal) {
                    activeInProcessRequestIds.remove(requestId)
                }
            }
        }
    }

    override suspend fun reconcileInterruptedTasks(nowMillis: Long): List<TaskExecutionRecord> {
        return database.withTransaction {
            val nonTerminal = dao.getNonTerminalTasks()
            if (nonTerminal.isEmpty()) {
                return@withTransaction emptyList()
            }
            val reconciled = mutableListOf<TaskExecutionRecord>()
            for (entity in nonTerminal) {
                if (entity.requestId in activeInProcessRequestIds) {
                    continue
                }
                val currentStatus = ExecutionTaskStatus.valueOf(entity.status)
                val sideEffectClass = ExecutionSideEffectClass.valueOf(entity.sideEffectClass)
                val targetStatus = ExecutionStateMachine.reconcileOnStartup(
                    status = currentStatus,
                    sideEffectClass = sideEffectClass,
                ) ?: continue
                ExecutionStateMachine.validateTransition(currentStatus, targetStatus)

                val summary = when (targetStatus) {
                    ExecutionTaskStatus.INTERRUPTED ->
                        "Interrupted before completion (app closed or restarted)."
                    ExecutionTaskStatus.CANCELLED ->
                        "Pending confirmation cleared after app restart."
                    ExecutionTaskStatus.UNCERTAIN_OUTCOME ->
                        "App terminated while a non-idempotent action was executing; automatic retry is disabled."
                    else -> entity.errorSummary
                }
                val updatedTask = entity.copy(
                    status = targetStatus.name,
                    errorCode = targetStatus.name,
                    errorSummary = LedgerSanitizer.sanitizeSummary(summary),
                    recoveryDismissed = targetStatus == ExecutionTaskStatus.CANCELLED,
                    updatedAt = nowMillis,
                )
                dao.updateTask(updatedTask)

                val targetStepStatus = when (targetStatus) {
                    ExecutionTaskStatus.CANCELLED -> StepExecutionStatus.CANCELLED
                    ExecutionTaskStatus.UNCERTAIN_OUTCOME -> StepExecutionStatus.UNCERTAIN_OUTCOME
                    else -> StepExecutionStatus.INTERRUPTED
                }
                val steps = dao.getStepsForTask(entity.requestId)
                val updatedSteps = steps.mapNotNull { step ->
                    val stepStatus = StepExecutionStatus.valueOf(step.status)
                    if (stepStatus.isTerminal) {
                        null
                    } else {
                        step.copy(
                            status = targetStepStatus.name,
                            errorCode = targetStepStatus.name,
                            updatedAt = nowMillis,
                        )
                    }
                }
                if (updatedSteps.isNotEmpty()) {
                    dao.upsertSteps(updatedSteps)
                }

                reconciled += updatedTask.toDomain(
                    steps = dao.getStepsForTask(entity.requestId)
                )
            }
            dao.pruneEligibleTerminalTasks(TaskExecutionRepository.DEFAULT_MAX_RETAINED_TERMINAL_TASKS)
            reconciled
        }
    }

    override fun observeRecoveryTasks(): Flow<List<TaskExecutionRecord>> {
        return dao.observeRecoverableTasks().map { entities ->
            entities.map { entity ->
                val steps = dao.getStepsForTask(entity.requestId)
                entity.toDomain(steps)
            }
        }
    }

    override fun observeAcknowledgedAttentionTasks(): Flow<List<TaskExecutionRecord>> {
        return dao.observeAcknowledgedUncertainTasks().map { entities ->
            entities.map { entity ->
                val steps = dao.getStepsForTask(entity.requestId)
                entity.toDomain(steps)
            }
        }
    }

    override suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long) {
        database.withTransaction {
            dao.markRecoveryDismissed(requestId, updatedAt)
            dao.pruneEligibleTerminalTasks(TaskExecutionRepository.DEFAULT_MAX_RETAINED_TERMINAL_TASKS)
            activeInProcessRequestIds.remove(requestId)
        }
    }

    override suspend fun getTask(requestId: String): TaskExecutionRecord? {
        val entity = dao.getTask(requestId) ?: return null
        val steps = dao.getStepsForTask(requestId)
        return entity.toDomain(steps)
    }

    internal fun activeInProcessCount(): Int = activeInProcessRequestIds.size

    override suspend fun getStepsForTask(requestId: String): List<StepExecutionRecord> {
        return dao.getStepsForTask(requestId).map { it.toDomain() }
    }

    override suspend fun reconcileCompletedOutcome(
        requestId: String,
        expectedPending: PendingAssistantResponseRecord,
    ): DurableCompletionReconciliation {
        return try {
            database.withTransaction {
                val expectedMessageId = expectedPending.messageId
                if (expectedPending.requestId != requestId ||
                    expectedMessageId != AssistantMessageIds.forRequest(requestId) ||
                    expectedPending.role != MessageRole.ASSISTANT
                ) {
                    return@withTransaction DurableCompletionReconciliation.ConflictingDurableRecord(
                        requestId = requestId,
                        messageId = expectedMessageId,
                        reason = "Completion identity does not match expected assistant request contract.",
                    )
                }
                val existing = dao.getTask(requestId)
                val existingPending = pendingDao.getByRequestId(requestId)
                val existingChat = chatMessageDao.getMessageById(expectedMessageId)

                verifyCompletedOutcomeInTransaction(
                    requestId = requestId,
                    existing = existing,
                    expectedPending = expectedPending,
                    preloadedPending = existingPending,
                    preloadedChat = existingChat,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            DurableCompletionReconciliation.Inconclusive(
                requestId = requestId,
                messageId = expectedPending.messageId,
                reason = exception.message ?: exception.javaClass.simpleName,
            )
        }
    }

    private suspend fun verifyCompletedOutcomeInTransaction(
        requestId: String,
        existing: TaskExecutionEntity?,
        expectedPending: PendingAssistantResponseRecord,
        preloadedPending: PendingAssistantResponseEntity? = null,
        preloadedChat: ChatMessageEntity? = null,
    ): DurableCompletionReconciliation {
        val expectedMessageId = AssistantMessageIds.forRequest(requestId)
        if (expectedPending.requestId != requestId ||
            expectedPending.messageId != expectedMessageId ||
            expectedPending.role != MessageRole.ASSISTANT
        ) {
            return DurableCompletionReconciliation.ConflictingDurableRecord(
                requestId = requestId,
                messageId = expectedPending.messageId,
                reason = "Completion identity '$requestId' / '${expectedPending.messageId}' is invalid.",
            )
        }

        val pending = preloadedPending ?: pendingDao.getByRequestId(requestId)
        val chatMsg = preloadedChat ?: chatMessageDao.getMessageById(expectedMessageId)

        if (pending != null) {
            val userMatchesExpected = pending.userMessageId == null ||
                expectedPending.userMessageId == null ||
                pending.userMessageId == expectedPending.userMessageId
            val userMatchesTask = existing?.userMessageId == null ||
                pending.userMessageId == null ||
                existing.userMessageId == pending.userMessageId
            if (pending.requestId != requestId ||
                pending.messageId != expectedMessageId ||
                pending.role != MessageRole.ASSISTANT.name ||
                pending.responseText != expectedPending.responseText ||
                !userMatchesExpected ||
                !userMatchesTask
            ) {
                return DurableCompletionReconciliation.ConflictingDurableRecord(
                    requestId = requestId,
                    messageId = expectedMessageId,
                    reason = "Existing pending outbox record conflicts with expected assistant response.",
                )
            }
        }

        if (chatMsg != null) {
            if (chatMsg.id != expectedMessageId ||
                chatMsg.role != MessageRole.ASSISTANT.name ||
                chatMsg.text != expectedPending.responseText
            ) {
                return DurableCompletionReconciliation.ConflictingDurableRecord(
                    requestId = requestId,
                    messageId = expectedMessageId,
                    reason = "Existing persisted chat message '$expectedMessageId' conflicts with expected assistant response.",
                )
            }
        }

        if (pending != null && chatMsg != null &&
            (pending.responseText != chatMsg.text ||
                pending.role != chatMsg.role ||
                pending.messageId != chatMsg.id)
        ) {
            return DurableCompletionReconciliation.ConflictingDurableRecord(
                requestId = requestId,
                messageId = expectedMessageId,
                reason = "Pending outbox record and persisted chat message disagree for '$expectedMessageId'.",
            )
        }

        if (existing == null) {
            return DurableCompletionReconciliation.MissingDurableResponse(
                requestId = requestId,
                messageId = expectedMessageId,
                taskStatus = null,
                reason = "Task execution '$requestId' does not exist.",
            )
        }

        if (expectedPending.userMessageId != null &&
            existing.userMessageId != null &&
            expectedPending.userMessageId != existing.userMessageId
        ) {
            return DurableCompletionReconciliation.ConflictingDurableRecord(
                requestId = requestId,
                messageId = expectedMessageId,
                reason = "Originating userMessageId does not match completed task '$requestId'.",
            )
        }

        val taskStatus = ExecutionTaskStatus.valueOf(existing.status)
        if (taskStatus != ExecutionTaskStatus.COMPLETED) {
            return DurableCompletionReconciliation.MissingDurableResponse(
                requestId = requestId,
                messageId = expectedMessageId,
                taskStatus = taskStatus,
                reason = "Task execution '$requestId' status is $taskStatus, not COMPLETED.",
            )
        }

        if (pending == null && chatMsg == null) {
            return DurableCompletionReconciliation.MissingDurableResponse(
                requestId = requestId,
                messageId = expectedMessageId,
                taskStatus = ExecutionTaskStatus.COMPLETED,
                reason = "Completed task '$requestId' has neither a pending outbox row nor a persisted assistant message.",
            )
        }

        return DurableCompletionReconciliation.ExactMatch(
            requestId = requestId,
            messageId = expectedMessageId,
            hasPendingOutbox = pending != null,
            hasPersistedChatMessage = chatMsg != null,
        )
    }

    override suspend fun pruneOldTerminalTasks(maxRetained: Int): Int {
        require(maxRetained >= 0) { "maxRetained must be non-negative." }
        return dao.pruneEligibleTerminalTasks(maxRetained)
    }

    private fun TaskExecutionEntity.toDomain(
        steps: List<StepExecutionEntity> = emptyList(),
    ): TaskExecutionRecord {
        val completedIds = steps
            .filter { it.status == StepExecutionStatus.COMPLETED.name }
            .sortedBy { it.stepIndex }
            .map { it.stepId }
        val failedId = steps
            .firstOrNull {
                it.status == StepExecutionStatus.FAILED.name ||
                    it.status == StepExecutionStatus.UNCERTAIN_OUTCOME.name ||
                    it.status == StepExecutionStatus.INTERRUPTED.name
            }?.stepId
        return TaskExecutionRecord(
            requestId = requestId,
            userMessageId = userMessageId,
            route = route,
            status = ExecutionTaskStatus.valueOf(status),
            sideEffectClass = ExecutionSideEffectClass.valueOf(sideEffectClass),
            toolIds = toolIdsCsv.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) },
            stepCount = stepCount,
            completedStepCount = completedStepCount,
            completedStepIds = completedIds,
            failedStepId = failedId,
            errorCode = errorCode,
            errorSummary = errorSummary,
            recoveryDismissed = recoveryDismissed,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun PendingAssistantResponseRecord.toEntity(
        parentTask: TaskExecutionEntity,
    ): PendingAssistantResponseEntity = PendingAssistantResponseEntity(
        requestId = requestId,
        messageId = messageId,
        userMessageId = userMessageId ?: parentTask.userMessageId,
        responseText = responseText,
        role = role.name,
        route = route ?: parentTask.route,
        toolIdsCsv = if (toolIds.isNotEmpty()) toolIds.joinToString(",") else parentTask.toolIdsCsv,
        attemptCount = attemptCount,
        lastErrorCode = lastErrorCode,
        lastErrorSummary = LedgerSanitizer.sanitizeSummary(lastErrorSummary),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun PendingAssistantResponseEntity.toDomain(): PendingAssistantResponseRecord =
        PendingAssistantResponseRecord(
            requestId = requestId,
            messageId = messageId,
            userMessageId = userMessageId,
            responseText = responseText,
            role = MessageRole.entries.firstOrNull { it.name == role } ?: MessageRole.ASSISTANT,
            route = route,
            toolIds = toolIdsCsv.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) },
            attemptCount = attemptCount,
            lastErrorCode = lastErrorCode,
            lastErrorSummary = lastErrorSummary,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    private fun ChatMessageEntity.toChatMessage(): ChatMessage = ChatMessage(
        id = id,
        text = text,
        role = MessageRole.entries.firstOrNull { it.name == role } ?: MessageRole.ASSISTANT,
        createdAt = createdAt,
    )

    private fun StepExecutionEntity.toDomain(): StepExecutionRecord = StepExecutionRecord(
        stepId = stepId,
        requestId = requestId,
        stepIndex = stepIndex,
        toolId = toolId,
        sideEffectClass = ExecutionSideEffectClass.valueOf(sideEffectClass),
        status = StepExecutionStatus.valueOf(status),
        sanitizedSummary = sanitizedSummary,
        errorCode = errorCode,
        updatedAt = updatedAt,
    )

    private fun StepExecutionRecord.toEntity(): StepExecutionEntity = StepExecutionEntity(
        stepId = stepId,
        requestId = requestId,
        stepIndex = stepIndex,
        toolId = toolId,
        sideEffectClass = sideEffectClass.name,
        status = status.name,
        sanitizedSummary = LedgerSanitizer.sanitizeSummary(sanitizedSummary),
        errorCode = errorCode,
        updatedAt = updatedAt,
    )
}
