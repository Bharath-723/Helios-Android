package com.helios.mobile.domain.repository

import com.helios.mobile.domain.model.ChatMessage
import kotlinx.coroutines.flow.Flow

/**
 * Contract for reading and persisting HELIOS conversation messages.
 */
interface ChatRepository {
    fun observeMessages(): Flow<List<ChatMessage>>
    suspend fun saveMessage(message: ChatMessage)
}
