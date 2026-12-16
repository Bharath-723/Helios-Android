package com.helios.mobile.data.repository

import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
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
