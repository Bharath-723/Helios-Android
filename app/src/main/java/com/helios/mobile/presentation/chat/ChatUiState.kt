package com.helios.mobile.presentation.chat

import androidx.compose.runtime.Immutable
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.model.ChatMessage

/**
 * Live orchestration feedback rendered in the chat UI.
 */
@Immutable
sealed interface AgentUiStatus {
    data class Processing(val stepLabel: String) : AgentUiStatus
    data class Unsupported(val message: String, val guidance: String) : AgentUiStatus
    data class Failed(val errorMessage: String) : AgentUiStatus
}

/**
 * Ephemeral lifecycle phases for an in-flight streaming assistant response.
 */
@Immutable
enum class StreamingStatus {
    STARTING,
    STREAMING,
}

/**
 * Transient streaming assistant response held outside Room until verified completion.
 * [assistantMessageId] matches the final persisted [ChatMessage.id] to guarantee seamless handoff.
 */
@Immutable
data class StreamingResponseState(
    val requestId: String,
    val assistantMessageId: String,
    val text: String,
    val status: StreamingStatus,
    val route: ExecutionRoute,
    val modelId: String,
    val isFallback: Boolean = false,
)

/**
 * UI representation of a planned action awaiting explicit user approval.
 * Excludes executable approval tokens.
 */
@Immutable
data class PendingConfirmationUi(
    val confirmationId: String,
    val requestId: String,
    val stepId: String,
    val toolId: String,
    val actionSummary: String,
    val targetDisplayName: String,
    val targetPackageName: String,
    val warningNote: String? = null,
    val approveButtonLabel: String = "Approve",
)

/**
 * Durable execution context attached to an unsaved assistant reply so the UI clearly
 * distinguishes a completed execution from a chat_messages persistence error.
 */
@Immutable
data class FailedMessageExecutionContext(
    val requestId: String,
    val executionCompleted: Boolean,
    val ledgerStatus: ExecutionTaskStatus,
    val route: ExecutionRoute? = null,
    val toolIds: List<String> = emptyList(),
    val completedStepCount: Int = 0,
    val stepCount: Int = 0,
    val recordedAtMs: Long = 0L,
)

/**
 * Ledger-backed startup recovery notice rendered separately from persisted chat messages.
 * Never carries executable confirmation tokens or automatic side-effect replay actions.
 */
@Immutable
data class RecoveryTaskUi(
    val requestId: String,
    val status: ExecutionTaskStatus,
    val sideEffectClass: ExecutionSideEffectClass,
    val toolIds: List<String>,
    val updatedAt: Long,
    val title: String,
    val message: String,
    val stepCount: Int = 0,
    val completedStepCount: Int = 0,
    val completedStepIds: List<String> = emptyList(),
    val failedStepId: String? = null,
    val errorCode: String? = null,
    val isDismissed: Boolean = false,
)

/**
 * Durable outbox item restored from `pending_assistant_responses` when a completed
 * execution's assistant reply has not yet committed to `chat_messages`.
 */
@Immutable
data class PendingAssistantResponseUi(
    val requestId: String,
    val messageId: String,
    val responsePreview: String,
    val route: ExecutionRoute? = null,
    val toolIds: List<String> = emptyList(),
    val attemptCount: Int = 0,
    val errorCode: String? = null,
    val errorSummary: String? = null,
    val isContentConflict: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * Legacy Room v2 `COMPLETED` execution whose deterministic `assistant-$requestId` message
 * was never saved prior to v3 outbox durability. Never reconstructs via model/tool replay.
 */
@Immutable
data class LegacyMissingReplyUi(
    val requestId: String,
    val toolIds: List<String> = emptyList(),
    val route: ExecutionRoute? = null,
    val updatedAt: Long = 0L,
)

/**
 * Immutable snapshot of the chat screen state exposed by [ChatViewModel].
 */
@Immutable
data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isLoading: Boolean = false,
    val isProcessing: Boolean = false,
    val agentStatus: AgentUiStatus? = null,
    val streamingResponse: StreamingResponseState? = null,
    val pendingConfirmation: PendingConfirmationUi? = null,
    val lastRoutingMetadata: RoutingMetadata? = null,
    val lastFailureContext: FailureContext? = null,
    val validationError: String? = null,
    val storageError: String? = null,
    val failedMessages: List<ChatMessage> = emptyList(),
    val failedMessageDetails: Map<String, FailedMessageExecutionContext> = emptyMap(),
    val recoveryTasks: List<RecoveryTaskUi> = emptyList(),
    val acknowledgedAttentionTasks: List<RecoveryTaskUi> = emptyList(),
    val pendingAssistantResponses: List<PendingAssistantResponseUi> = emptyList(),
    val legacyMissingReplies: List<LegacyMissingReplyUi> = emptyList(),
)
