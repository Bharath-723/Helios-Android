package com.helios.mobile.data.remote.cloud

/**
 * Conversation message role formatted for OpenAI-compatible `/v1/chat/completions`.
 */
enum class OpenAiChatRole(val wireValue: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

/**
 * Single typed message inside an [OpenAiChatCompletionRequest].
 */
data class OpenAiChatMessage(
    val role: OpenAiChatRole,
    val content: String,
)

/**
 * Typed OpenAI-compatible streaming chat completion request (`POST /v1/chat/completions`).
 *
 * Notice HELIOS sends only explicitly authorized messages (never blindly dumping persisted Room
 * history that could contain prior sensitive turns) and always sets [stream] to `true`.
 */
data class OpenAiChatCompletionRequest(
    val model: String,
    val messages: List<OpenAiChatMessage>,
    val stream: Boolean = true,
    val temperature: Double = DEFAULT_TEMPERATURE,
    val maxTokens: Int? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(model.isNotBlank()) { "OpenAiChatCompletionRequest model must not be blank." }
        require(messages.isNotEmpty()) { "OpenAiChatCompletionRequest messages must not be empty." }
    }

    companion object {
        const val DEFAULT_TEMPERATURE = 0.7
    }
}
