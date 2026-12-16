package com.helios.mobile.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.helios.mobile.data.local.dao.ChatMessageDao
import com.helios.mobile.data.local.entity.ChatMessageEntity

/**
 * Room database for HELIOS local persistence.
 * Schema changes require explicit Migration implementations; destructive fallback is omitted
 * to protect user conversation history.
 */
@Database(
    entities = [ChatMessageEntity::class],
    version = 1,
    exportSchema = true
)
abstract class HeliosDatabase : RoomDatabase() {

    abstract fun chatMessageDao(): ChatMessageDao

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
                ).build().also { database ->
                    instance = database
                }
            }
        }
    }
}
