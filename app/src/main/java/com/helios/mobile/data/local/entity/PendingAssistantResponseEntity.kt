package com.helios.mobile.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Transactional outbox record holding a verified, completed assistant response until it is
 * atomically committed to `chat_messages` and removed in the same Room transaction.
 */
@Entity(
    tableName = "pending_assistant_responses",
    foreignKeys = [
        ForeignKey(
            entity = TaskExecutionEntity::class,
            parentColumns = ["request_id"],
            childColumns = ["request_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["message_id"], unique = true),
        Index(value = ["created_at"]),
    ],
)
data class PendingAssistantResponseEntity(
    @PrimaryKey
    @ColumnInfo(name = "request_id")
    val requestId: String,
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "user_message_id")
    val userMessageId: String?,
    @ColumnInfo(name = "response_text")
    val responseText: String,
    @ColumnInfo(name = "role")
    val role: String,
    @ColumnInfo(name = "route")
    val route: String?,
    @ColumnInfo(name = "tool_ids_csv")
    val toolIdsCsv: String,
    @ColumnInfo(name = "attempt_count", defaultValue = "0")
    val attemptCount: Int,
    @ColumnInfo(name = "last_error_code")
    val lastErrorCode: String?,
    @ColumnInfo(name = "last_error_summary")
    val lastErrorSummary: String?,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)
