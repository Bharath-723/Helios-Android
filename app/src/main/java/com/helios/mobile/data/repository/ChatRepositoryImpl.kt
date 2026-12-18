package com.helios.mobile.data.repository

import android.database.sqlite.SQLiteConstraintException
import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.domain.repository.MessageSaveOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room-backed implementation of [ChatRepository].
 * Maps Room entities to domain models so persistence details stay confined to the data layer.
 */
class ChatRepositoryImpl(
    private val chatMessageDao: ChatMessageDao
) : ChatRepository {

    override fun observeMessages(): Flow<List<ChatMessage>> =
        chatMessageDao.observeMessages().map { entities ->
            entities.map { it.toDomain() }
        }

    override suspend fun saveMessage(message: ChatMessage) {
        chatMessageDao.insertMessage(message.toEntity())
    }

    override suspend fun saveMessageIdempotent(message: ChatMessage): MessageSaveOutcome {
        chatMessageDao.getMessageById(message.id)?.let { existing ->
            if (existing.text == message.text && existing.role == message.role.name) {
                return MessageSaveOutcome.ALREADY_PERSISTED
            }
            throw MessageContentConflictException(
                messageId = message.id,
                message = "Existing message '${message.id}' conflicts with expected content.",
            )
        }
        return try {
            chatMessageDao.insertMessage(message.toEntity())
            MessageSaveOutcome.PERSISTED
        } catch (constraint: SQLiteConstraintException) {
            val existing = chatMessageDao.getMessageById(message.id) ?: throw constraint
            if (existing.text == message.text && existing.role == message.role.name) {
                MessageSaveOutcome.ALREADY_PERSISTED
            } else {
                throw MessageContentConflictException(
                    messageId = message.id,
                    message = "Existing message '${message.id}' conflicts with expected content.",
                )
            }
        }
    }
}

private fun ChatMessageEntity.toDomain(): ChatMessage = ChatMessage(
    id = id,
    text = text,
    role = MessageRole.entries.firstOrNull { it.name == role } ?: MessageRole.USER,
    createdAt = createdAt
)

private fun ChatMessage.toEntity(): ChatMessageEntity = ChatMessageEntity(
    id = id,
    text = text,
    role = role.name,
    createdAt = createdAt
)
