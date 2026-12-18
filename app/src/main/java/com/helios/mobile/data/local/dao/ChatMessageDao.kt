package com.helios.mobile.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.helios.mobile.data.local.entity.ChatMessageEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for persisted chat messages.
 */
@Dao
interface ChatMessageDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM chat_messages WHERE id = :id)")
    suspend fun messageExists(id: String): Boolean

    @Query("SELECT * FROM chat_messages WHERE id = :id LIMIT 1")
    suspend fun getMessageById(id: String): ChatMessageEntity?

    /**
     * Emits messages ordered chronologically by creation time.
     * SQLite's internal `rowid` breaks ties when two rows share the same millisecond timestamp.
     */
    @Query("SELECT * FROM chat_messages ORDER BY created_at ASC, rowid ASC")
    fun observeMessages(): Flow<List<ChatMessageEntity>>
}
