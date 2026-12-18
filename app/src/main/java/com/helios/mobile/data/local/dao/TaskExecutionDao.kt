package com.helios.mobile.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.helios.mobile.data.local.entity.StepExecutionEntity
import com.helios.mobile.data.local.entity.TaskExecutionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskExecutionDao {

    /**
     * Insert-only parent task insertion. Uses [OnConflictStrategy.ABORT] rather than `REPLACE`
     * so duplicate parent keys never delete child `step_executions` or `pending_assistant_responses`
     * rows via `ON DELETE CASCADE`; existing parent tasks must be mutated with [updateTask].
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTask(entity: TaskExecutionEntity)

    @Update
    suspend fun updateTask(entity: TaskExecutionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStep(entity: StepExecutionEntity)

    @Update
    suspend fun updateStep(entity: StepExecutionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSteps(entities: List<StepExecutionEntity>)

    @Query("SELECT * FROM task_executions WHERE request_id = :requestId LIMIT 1")
    suspend fun getTask(requestId: String): TaskExecutionEntity?

    @Query("SELECT * FROM step_executions WHERE request_id = :requestId ORDER BY step_index ASC")
    suspend fun getStepsForTask(requestId: String): List<StepExecutionEntity>

    @Query("SELECT * FROM step_executions WHERE request_id = :requestId AND step_id = :stepId LIMIT 1")
    suspend fun getStep(requestId: String, stepId: String): StepExecutionEntity?

    @Query(
        "SELECT * FROM task_executions " +
            "WHERE status IN ('PLANNING', 'AWAITING_CONFIRMATION', 'EXECUTING') " +
            "ORDER BY created_at ASC"
    )
    suspend fun getNonTerminalTasks(): List<TaskExecutionEntity>

    @Query(
        "SELECT * FROM task_executions " +
            "WHERE status IN ('INTERRUPTED', 'UNCERTAIN_OUTCOME', 'PARTIAL_FAILURE') " +
            "AND recovery_dismissed = 0 " +
            "ORDER BY updated_at DESC, rowid DESC"
    )
    fun observeRecoverableTasks(): Flow<List<TaskExecutionEntity>>

    @Query(
        "SELECT * FROM task_executions " +
            "WHERE status = 'UNCERTAIN_OUTCOME' " +
            "AND recovery_dismissed = 1 " +
            "ORDER BY updated_at DESC, rowid DESC"
    )
    fun observeAcknowledgedUncertainTasks(): Flow<List<TaskExecutionEntity>>

    @Query(
        "UPDATE task_executions SET recovery_dismissed = 1, updated_at = :updatedAt " +
            "WHERE request_id = :requestId"
    )
    suspend fun markRecoveryDismissed(requestId: String, updatedAt: Long)

    @Query(
        "SELECT t.* FROM task_executions t " +
            "WHERE t.status = 'COMPLETED' " +
            "AND t.recovery_dismissed = 0 " +
            "AND t.user_message_id IS NOT NULL " +
            "AND EXISTS (SELECT 1 FROM chat_messages u WHERE u.id = t.user_message_id) " +
            "AND NOT EXISTS (SELECT 1 FROM chat_messages a WHERE a.id = ('assistant-' || t.request_id)) " +
            "AND NOT EXISTS (SELECT 1 FROM pending_assistant_responses p WHERE p.request_id = t.request_id) " +
            "ORDER BY t.updated_at DESC, t.rowid DESC"
    )
    fun observeLegacyCompletedMissingReplies(): Flow<List<TaskExecutionEntity>>

    @Query(
        "DELETE FROM task_executions " +
            "WHERE (" +
            "status IN ('COMPLETED', 'FAILED', 'CANCELLED') " +
            "OR (status IN ('INTERRUPTED', 'UNCERTAIN_OUTCOME', 'PARTIAL_FAILURE') AND recovery_dismissed = 1)" +
            ") " +
            "AND request_id NOT IN (SELECT request_id FROM pending_assistant_responses) " +
            "AND request_id NOT IN (" +
            "SELECT request_id FROM task_executions " +
            "WHERE (" +
            "status IN ('COMPLETED', 'FAILED', 'CANCELLED') " +
            "OR (status IN ('INTERRUPTED', 'UNCERTAIN_OUTCOME', 'PARTIAL_FAILURE') AND recovery_dismissed = 1)" +
            ") " +
            "AND request_id NOT IN (SELECT request_id FROM pending_assistant_responses) " +
            "ORDER BY updated_at DESC, rowid DESC " +
            "LIMIT :maxRetained" +
            ")"
    )
    suspend fun pruneEligibleTerminalTasks(maxRetained: Int): Int

    @Query("SELECT COUNT(*) FROM task_executions")
    suspend fun countTasks(): Int

    @Query("SELECT * FROM task_executions ORDER BY updated_at DESC, rowid DESC")
    suspend fun getAllTasks(): List<TaskExecutionEntity>
}
