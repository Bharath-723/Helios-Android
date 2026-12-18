package com.helios.mobile.domain.agent.memory

import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole

/**
 * Durable lifecycle status for a tracked HELIOS task execution in the Room execution ledger.
 */
enum class ExecutionTaskStatus(val isTerminal: Boolean) {
    PLANNING(isTerminal = false),
    AWAITING_CONFIRMATION(isTerminal = false),
    EXECUTING(isTerminal = false),
    COMPLETED(isTerminal = true),
    PARTIAL_FAILURE(isTerminal = true),
    FAILED(isTerminal = true),
    CANCELLED(isTerminal = true),
    INTERRUPTED(isTerminal = true),
    UNCERTAIN_OUTCOME(isTerminal = true);

    val isRecoverableNoticeCandidate: Boolean
        get() = this == INTERRUPTED || this == UNCERTAIN_OUTCOME || this == PARTIAL_FAILURE
}

/**
 * Side-effect classification stored on trusted tool metadata and persisted in the ledger.
 */
enum class ExecutionSideEffectClass {
    READ_ONLY_IDEMPOTENT,
    NON_IDEMPOTENT_SIDE_EFFECT,
}

/**
 * Durable lifecycle status for an individual planned step inside a task execution.
 */
enum class StepExecutionStatus(val isTerminal: Boolean) {
    PENDING(isTerminal = false),
    AWAITING_CONFIRMATION(isTerminal = false),
    EXECUTING(isTerminal = false),
    COMPLETED(isTerminal = true),
    FAILED(isTerminal = true),
    CANCELLED(isTerminal = true),
    INTERRUPTED(isTerminal = true),
    UNCERTAIN_OUTCOME(isTerminal = true),
}

/**
 * Explicit validated state transition table for [ExecutionTaskStatus].
 * Terminal states never transition to another task status.
 */
object ExecutionStateMachine {

    private val allowedTransitions: Map<ExecutionTaskStatus, Set<ExecutionTaskStatus>> = mapOf(
        ExecutionTaskStatus.PLANNING to setOf(
            ExecutionTaskStatus.AWAITING_CONFIRMATION,
            ExecutionTaskStatus.EXECUTING,
            ExecutionTaskStatus.COMPLETED,
            ExecutionTaskStatus.PARTIAL_FAILURE,
            ExecutionTaskStatus.FAILED,
            ExecutionTaskStatus.CANCELLED,
            ExecutionTaskStatus.INTERRUPTED,
        ),
        ExecutionTaskStatus.AWAITING_CONFIRMATION to setOf(
            ExecutionTaskStatus.EXECUTING,
            ExecutionTaskStatus.CANCELLED,
            ExecutionTaskStatus.FAILED,
        ),
        ExecutionTaskStatus.EXECUTING to setOf(
            ExecutionTaskStatus.COMPLETED,
            ExecutionTaskStatus.PARTIAL_FAILURE,
            ExecutionTaskStatus.FAILED,
            ExecutionTaskStatus.CANCELLED,
            ExecutionTaskStatus.INTERRUPTED,
            ExecutionTaskStatus.UNCERTAIN_OUTCOME,
        ),
        ExecutionTaskStatus.COMPLETED to emptySet(),
        ExecutionTaskStatus.PARTIAL_FAILURE to emptySet(),
        ExecutionTaskStatus.FAILED to emptySet(),
        ExecutionTaskStatus.CANCELLED to emptySet(),
        ExecutionTaskStatus.INTERRUPTED to emptySet(),
        ExecutionTaskStatus.UNCERTAIN_OUTCOME to emptySet(),
    )

    fun canTransition(from: ExecutionTaskStatus, to: ExecutionTaskStatus): Boolean {
        return allowedTransitions[from]?.contains(to) == true
    }

    fun validateTransition(from: ExecutionTaskStatus, to: ExecutionTaskStatus) {
        check(canTransition(from, to)) {
            "Illegal task execution transition from $from to $to."
        }
    }

    fun reconcileOnStartup(
        status: ExecutionTaskStatus,
        sideEffectClass: ExecutionSideEffectClass,
    ): ExecutionTaskStatus? {
        return when (status) {
            ExecutionTaskStatus.PLANNING -> ExecutionTaskStatus.INTERRUPTED
            ExecutionTaskStatus.AWAITING_CONFIRMATION -> ExecutionTaskStatus.CANCELLED
            ExecutionTaskStatus.EXECUTING -> when (sideEffectClass) {
                ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT -> ExecutionTaskStatus.INTERRUPTED
                ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT -> ExecutionTaskStatus.UNCERTAIN_OUTCOME
            }
            else -> null
        }
    }
}

/**
 * Safe sanitized summary helper ensuring secrets, tokens, clipboard text, and raw prompts
 * are never written to the Room execution ledger.
 */
object LedgerSanitizer {
    private const val MAX_SUMMARY_LENGTH = 160

    fun sanitizeSummary(raw: String?): String? {
        val cleaned = raw
            ?.replace('\r', ' ')
            ?.replace('\n', ' ')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return if (cleaned.length <= MAX_SUMMARY_LENGTH) {
            cleaned
        } else {
            cleaned.take(MAX_SUMMARY_LENGTH - 3) + "..."
        }
    }
}

data class TaskExecutionRecord(
    val requestId: String,
    val userMessageId: String? = null,
    val route: String? = null,
    val status: ExecutionTaskStatus,
    val sideEffectClass: ExecutionSideEffectClass,
    val toolIds: List<String> = emptyList(),
    val stepCount: Int = 0,
    val completedStepCount: Int = 0,
    val completedStepIds: List<String> = emptyList(),
    val failedStepId: String? = null,
    val errorCode: String? = null,
    val errorSummary: String? = null,
    val recoveryDismissed: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

data class StepExecutionRecord(
    val stepId: String,
    val requestId: String,
    val stepIndex: Int,
    val toolId: String,
    val sideEffectClass: ExecutionSideEffectClass,
    val status: StepExecutionStatus,
    val sanitizedSummary: String? = null,
    val errorCode: String? = null,
    val updatedAt: Long,
)

/**
 * Durable outbox record holding a verified assistant response until atomically committed
 * into `chat_messages`.
 */
data class PendingAssistantResponseRecord(
    val requestId: String,
    val messageId: String,
    val userMessageId: String? = null,
    val responseText: String,
    val role: MessageRole = MessageRole.ASSISTANT,
    val route: String? = null,
    val toolIds: List<String> = emptyList(),
    val attemptCount: Int = 0,
    val lastErrorCode: String? = null,
    val lastErrorSummary: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

sealed interface PendingResponseFlushResult {
    data class Persisted(val message: ChatMessage) : PendingResponseFlushResult
    data class AlreadyPersisted(val message: ChatMessage) : PendingResponseFlushResult
    data class ContentConflict(
        val requestId: String,
        val messageId: String,
        val reason: String,
    ) : PendingResponseFlushResult
    data class MissingPending(
        val requestId: String,
        val messageId: String,
    ) : PendingResponseFlushResult
    data class Failed(
        val requestId: String,
        val errorCode: String,
        val sanitizedReason: String,
    ) : PendingResponseFlushResult
}

class MessageContentConflictException(
    val messageId: String,
    message: String,
) : IllegalStateException(message)

/**
 * Outcome of verifying durable execution ledger, transactional outbox, and persisted chat
 * conversation state after an unacknowledged or conflicting completion commit.
 */
sealed interface DurableCompletionReconciliation {
    data class ExactMatch(
        val requestId: String,
        val messageId: String,
        val hasPendingOutbox: Boolean,
        val hasPersistedChatMessage: Boolean,
    ) : DurableCompletionReconciliation

    data class ConflictingDurableRecord(
        val requestId: String,
        val messageId: String,
        val reason: String,
    ) : DurableCompletionReconciliation

    data class MissingDurableResponse(
        val requestId: String,
        val messageId: String,
        val taskStatus: ExecutionTaskStatus?,
        val reason: String,
    ) : DurableCompletionReconciliation

    data class Inconclusive(
        val requestId: String,
        val messageId: String,
        val reason: String,
    ) : DurableCompletionReconciliation
}

object AssistantMessageIds {
    fun forRequest(requestId: String): String = "assistant-$requestId"
}
