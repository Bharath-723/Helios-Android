package com.helios.mobile.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.helios.mobile.data.local.entity.PendingAssistantResponseEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingAssistantResponseDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: PendingAssistantResponseEntity)

    @Update
    suspend fun update(entity: PendingAssistantResponseEntity)

    @Query("SELECT * FROM pending_assistant_responses WHERE request_id = :requestId LIMIT 1")
    suspend fun getByRequestId(requestId: String): PendingAssistantResponseEntity?

    @Query("SELECT * FROM pending_assistant_responses ORDER BY created_at ASC, rowid ASC")
    fun observeAll(): Flow<List<PendingAssistantResponseEntity>>

    @Query("SELECT * FROM pending_assistant_responses ORDER BY created_at ASC, rowid ASC")
    suspend fun getAll(): List<PendingAssistantResponseEntity>

    @Query("DELETE FROM pending_assistant_responses WHERE request_id = :requestId")
    suspend fun deleteByRequestId(requestId: String): Int

    @Query("SELECT COUNT(*) FROM pending_assistant_responses")
    suspend fun countAll(): Int
}
