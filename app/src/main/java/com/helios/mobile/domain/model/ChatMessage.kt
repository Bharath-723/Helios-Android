package com.helios.mobile.domain.model

/**
 * Identifies who authored a message in a HELIOS conversation.
 */
enum class MessageRole {
    USER,
    ASSISTANT
}

/**
 * Represents a single chat message in a HELIOS conversation.
 */
data class ChatMessage(
    val id: String,
    val text: String,
    val role: MessageRole = MessageRole.USER,
    val createdAt: Long = System.currentTimeMillis()
)
