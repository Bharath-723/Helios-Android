package com.helios.mobile.domain.repository

import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.model.ChatMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull

/**
 * Outcome of an idempotent message-save attempt.
 */
enum class MessageSaveOutcome {
    PERSISTED,
    ALREADY_PERSISTED,
}

/**
 * Contract for reading and persisting HELIOS conversation messages.
 */
interface ChatRepository {
    fun observeMessages(): Flow<List<ChatMessage>>
    suspend fun saveMessage(message: ChatMessage)

    suspend fun saveMessageIdempotent(message: ChatMessage): MessageSaveOutcome {
        val existing = observeMessages().firstOrNull()?.firstOrNull { it.id == message.id }
        if (existing != null) {
            if (existing.text == message.text && existing.role == message.role) {
                return MessageSaveOutcome.ALREADY_PERSISTED
            }
            throw MessageContentConflictException(
                messageId = message.id,
                message = "Existing message '${message.id}' conflicts with expected content.",
            )
        }
        saveMessage(message)
        return MessageSaveOutcome.PERSISTED
    }
}
