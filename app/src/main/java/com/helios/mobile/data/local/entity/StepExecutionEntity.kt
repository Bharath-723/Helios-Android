package com.helios.mobile.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "step_executions",
    primaryKeys = ["request_id", "step_id"],
    foreignKeys = [
        ForeignKey(
            entity = TaskExecutionEntity::class,
            parentColumns = ["request_id"],
            childColumns = ["request_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["request_id"]),
    ],
)
data class StepExecutionEntity(
    @ColumnInfo(name = "step_id")
    val stepId: String,
    @ColumnInfo(name = "request_id")
    val requestId: String,
    @ColumnInfo(name = "step_index", defaultValue = "0")
    val stepIndex: Int,
    @ColumnInfo(name = "tool_id")
    val toolId: String,
    @ColumnInfo(name = "side_effect_class")
    val sideEffectClass: String,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "sanitized_summary")
    val sanitizedSummary: String?,
    @ColumnInfo(name = "error_code")
    val errorCode: String?,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)
