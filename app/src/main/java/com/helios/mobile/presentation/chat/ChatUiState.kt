package com.helios.mobile.presentation.chat

import androidx.compose.runtime.Immutable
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
 * Immutable snapshot of the chat screen state exposed by [ChatViewModel].
 */
@Immutable
data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isLoading: Boolean = false,
    val isProcessing: Boolean = false,
    val agentStatus: AgentUiStatus? = null,
    val streamingResponse: StreamingResponseState? = null,
    val lastRoutingMetadata: RoutingMetadata? = null,
    val validationError: String? = null,
    val storageError: String? = null,
    val failedMessages: List<ChatMessage> = emptyList(),
)
