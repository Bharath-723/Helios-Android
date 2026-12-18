package com.helios.mobile.domain.repository

import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.DurableCompletionReconciliation
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.PendingResponseFlushResult
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.memory.TaskExecutionRecord
import com.helios.mobile.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Durable Room-backed execution ledger for write-ahead state transitions,
 * startup interruption reconciliation, and bounded terminal history retention.
 */
interface TaskExecutionRepository {

    suspend fun recordPlanningStarted(
        requestId: String,
        userMessageId: String?,
        createdAt: Long,
    )

    suspend fun recordAwaitingConfirmation(
        requestId: String,
        userMessageId: String?,
        route: String?,
        sideEffectClass: ExecutionSideEffectClass,
        step: StepExecutionRecord,
        updatedAt: Long,
    )

    suspend fun beginWriteAheadExecution(
        requestId: String,
        userMessageId: String?,
        route: String?,
        sideEffectClass: ExecutionSideEffectClass,
        steps: List<StepExecutionRecord>,
        updatedAt: Long,
    )

    suspend fun markStepExecuting(
        requestId: String,
        stepId: String,
        updatedAt: Long,
    )

    suspend fun recordStepResult(
        requestId: String,
        stepId: String,
        status: StepExecutionStatus,
        completedStepCount: Int,
        sanitizedSummary: String?,
        errorCode: String?,
        updatedAt: Long,
    )

    suspend fun commitTerminalStatus(
        requestId: String,
        targetStatus: ExecutionTaskStatus,
        completedStepCount: Int? = null,
        errorCode: String? = null,
        errorSummary: String? = null,
        updatedAt: Long,
    )

    suspend fun commitCompletedWithPendingResponse(
        requestId: String,
        pendingResponse: PendingAssistantResponseRecord,
        completedStepId: String? = null,
        completedStepSummary: String? = null,
        completedStepCount: Int? = null,
        updatedAt: Long,
    ) {
        commitTerminalStatus(
            requestId = requestId,
            targetStatus = ExecutionTaskStatus.COMPLETED,
            completedStepCount = completedStepCount,
            updatedAt = updatedAt,
        )
    }

    suspend fun commitPendingResponseToChat(
        requestId: String,
        expectedText: String? = null,
        nowMillis: Long,
    ): PendingResponseFlushResult = PendingResponseFlushResult.MissingPending(
        requestId = requestId,
        messageId = "assistant-$requestId",
    )

    suspend fun recordPendingResponseSaveFailure(
        requestId: String,
        errorCode: String,
        errorSummary: String,
        updatedAt: Long,
    ) {}

    fun observePendingResponses(): Flow<List<PendingAssistantResponseRecord>> = flowOf(emptyList())

    suspend fun getPendingResponsesSnapshot(): List<PendingAssistantResponseRecord> = emptyList()

    suspend fun getPendingResponse(requestId: String): PendingAssistantResponseRecord? = null

    fun observeLegacyCompletedMissingReplies(): Flow<List<TaskExecutionRecord>> = flowOf(emptyList())

    suspend fun recordUncertainOutcomeBestEffort(
        requestId: String,
        stepId: String?,
        errorSummary: String,
        updatedAt: Long,
    )

    suspend fun reconcileInterruptedTasks(nowMillis: Long): List<TaskExecutionRecord>

    fun observeRecoveryTasks(): Flow<List<TaskExecutionRecord>>

    fun observeAcknowledgedAttentionTasks(): Flow<List<TaskExecutionRecord>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    suspend fun dismissRecoveryNotice(requestId: String, updatedAt: Long)

    suspend fun getTask(requestId: String): TaskExecutionRecord?

    suspend fun getStepsForTask(requestId: String): List<StepExecutionRecord>

    suspend fun reconcileCompletedOutcome(
        requestId: String,
        expectedPending: PendingAssistantResponseRecord,
    ): DurableCompletionReconciliation = try {
        val expectedMessageId = expectedPending.messageId
        if (expectedPending.requestId != requestId ||
            expectedMessageId != AssistantMessageIds.forRequest(requestId) ||
            expectedPending.role != MessageRole.ASSISTANT
        ) {
            DurableCompletionReconciliation.ConflictingDurableRecord(
                requestId = requestId,
                messageId = expectedMessageId,
                reason = "Expected completion payload identity conflicts with request contract.",
            )
        } else {
            val task = getTask(requestId)
            if (task == null) {
                DurableCompletionReconciliation.MissingDurableResponse(
                    requestId = requestId,
                    messageId = expectedMessageId,
                    taskStatus = null,
                    reason = "Task execution '$requestId' does not exist.",
                )
            } else if (expectedPending.userMessageId != null &&
                task.userMessageId != null &&
                expectedPending.userMessageId != task.userMessageId
            ) {
                DurableCompletionReconciliation.ConflictingDurableRecord(
                    requestId = requestId,
                    messageId = expectedMessageId,
                    reason = "Originating userMessageId does not match completed task.",
                )
            } else if (task.status != ExecutionTaskStatus.COMPLETED) {
                DurableCompletionReconciliation.MissingDurableResponse(
                    requestId = requestId,
                    messageId = expectedMessageId,
                    taskStatus = task.status,
                    reason = "Task status is ${task.status}, not COMPLETED.",
                )
            } else {
                val pending = getPendingResponse(requestId)
                if (pending == null) {
                    DurableCompletionReconciliation.MissingDurableResponse(
                        requestId = requestId,
                        messageId = expectedMessageId,
                        taskStatus = task.status,
                        reason = "Completed task '$requestId' has no durable response.",
                    )
                } else {
                    val userMatches = pending.userMessageId == null ||
                        expectedPending.userMessageId == null ||
                        pending.userMessageId == expectedPending.userMessageId
                    if (pending.requestId == requestId &&
                        pending.messageId == expectedMessageId &&
                        pending.role == MessageRole.ASSISTANT &&
                        pending.responseText == expectedPending.responseText &&
                        userMatches
                    ) {
                        DurableCompletionReconciliation.ExactMatch(
                            requestId = requestId,
                            messageId = expectedMessageId,
                            hasPendingOutbox = true,
                            hasPersistedChatMessage = false,
                        )
                    } else {
                        DurableCompletionReconciliation.ConflictingDurableRecord(
                            requestId = requestId,
                            messageId = expectedMessageId,
                            reason = "Existing durable pending response conflicts with expected output.",
                        )
                    }
                }
            }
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

    suspend fun pruneOldTerminalTasks(maxRetained: Int = DEFAULT_MAX_RETAINED_TERMINAL_TASKS): Int

    companion object {
        const val DEFAULT_MAX_RETAINED_TERMINAL_TASKS = 100
    }
}
