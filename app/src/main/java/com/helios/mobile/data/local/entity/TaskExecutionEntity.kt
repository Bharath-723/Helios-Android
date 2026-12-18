package com.helios.mobile.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "task_executions",
    indices = [
        Index(value = ["status"]),
        Index(value = ["updated_at"]),
        Index(value = ["created_at"]),
    ],
)
data class TaskExecutionEntity(
    @PrimaryKey
    @ColumnInfo(name = "request_id")
    val requestId: String,
    @ColumnInfo(name = "user_message_id")
    val userMessageId: String?,
    @ColumnInfo(name = "route")
    val route: String?,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "side_effect_class")
    val sideEffectClass: String,
    @ColumnInfo(name = "tool_ids_csv")
    val toolIdsCsv: String,
    @ColumnInfo(name = "step_count", defaultValue = "0")
    val stepCount: Int,
    @ColumnInfo(name = "completed_step_count", defaultValue = "0")
    val completedStepCount: Int,
    @ColumnInfo(name = "error_code")
    val errorCode: String?,
    @ColumnInfo(name = "error_summary")
    val errorSummary: String?,
    @ColumnInfo(name = "recovery_dismissed", defaultValue = "0")
    val recoveryDismissed: Boolean,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)
