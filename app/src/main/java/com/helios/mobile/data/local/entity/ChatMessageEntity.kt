package com.helios.mobile.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * SQLite table representation for persisted HELIOS conversation messages.
 */
@Entity(
    tableName = "chat_messages",
    indices = [Index(value = ["created_at"])]
)
data class ChatMessageEntity(
    @PrimaryKey
    val id: String,
    val text: String,
    val role: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long
)
