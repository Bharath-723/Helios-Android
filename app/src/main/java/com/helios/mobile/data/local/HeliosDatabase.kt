package com.helios.mobile.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.dao.PendingAssistantResponseDao
import com.helios.mobile.data.local.dao.TaskExecutionDao
import com.helios.mobile.data.local.entity.ChatMessageEntity
import com.helios.mobile.data.local.entity.PendingAssistantResponseEntity
import com.helios.mobile.data.local.entity.StepExecutionEntity
import com.helios.mobile.data.local.entity.TaskExecutionEntity

/**
 * Room database for HELIOS local persistence.
 * Schema changes require explicit Migration implementations; destructive fallback is omitted
 * to protect user conversation history.
 */
@Database(
    entities = [
        ChatMessageEntity::class,
        TaskExecutionEntity::class,
        StepExecutionEntity::class,
        PendingAssistantResponseEntity::class,
    ],
    version = 3,
    exportSchema = true
)
abstract class HeliosDatabase : RoomDatabase() {

    abstract fun chatMessageDao(): ChatMessageDao

    abstract fun taskExecutionDao(): TaskExecutionDao

    abstract fun pendingAssistantResponseDao(): PendingAssistantResponseDao

    companion object {
        private const val DATABASE_NAME = "helios.db"

        @Volatile
        private var instance: HeliosDatabase? = null

        fun getInstance(context: Context): HeliosDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    HeliosDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(
                        HeliosDatabaseMigrations.MIGRATION_1_2,
                        HeliosDatabaseMigrations.MIGRATION_2_3,
                    )
                    .build()
                    .also { database ->
                        instance = database
                    }
            }
        }
    }
}
