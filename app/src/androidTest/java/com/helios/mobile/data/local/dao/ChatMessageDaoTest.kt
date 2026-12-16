package com.helios.mobile.data.local.dao

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.data.local.HeliosDatabase
import com.helios.mobile.data.local.entity.ChatMessageEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatMessageDaoTest {

    private lateinit var database: HeliosDatabase
    private lateinit var dao: ChatMessageDao

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(
            context,
            HeliosDatabase::class.java
        )
            .allowMainThreadQueries()
            .build()
        dao = database.chatMessageDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun insertAndObserveMessages_returnsChronologicalOrder() = runBlocking {
        val newest = ChatMessageEntity(
            id = "msg-3",
            text = "Third",
            role = "USER",
            createdAt = 3_000L
        )
        val oldest = ChatMessageEntity(
            id = "msg-1",
            text = "First",
            role = "USER",
            createdAt = 1_000L
        )
        val middle = ChatMessageEntity(
            id = "msg-2",
            text = "Second",
            role = "ASSISTANT",
            createdAt = 2_000L
        )

        dao.insertMessage(newest)
        dao.insertMessage(oldest)
        dao.insertMessage(middle)

        val observed = dao.observeMessages().first()
        assertEquals(listOf("msg-1", "msg-2", "msg-3"), observed.map { it.id })
        assertEquals(listOf("USER", "ASSISTANT", "USER"), observed.map { it.role })
    }

    @Test
    fun insertMessagesWithEqualTimestamp_preservesInsertionOrder() = runBlocking {
        val sharedTimestamp = 5_000L
        val first = ChatMessageEntity(id = "a", text = "One", role = "USER", createdAt = sharedTimestamp)
        val second = ChatMessageEntity(id = "b", text = "Two", role = "USER", createdAt = sharedTimestamp)
        val third = ChatMessageEntity(id = "c", text = "Three", role = "ASSISTANT", createdAt = sharedTimestamp)

        dao.insertMessage(first)
        dao.insertMessage(second)
        dao.insertMessage(third)

        val observed = dao.observeMessages().first()
        assertEquals(listOf("a", "b", "c"), observed.map { it.id })
    }

    @Test
    fun insertDuplicatePrimaryKey_throwsConstraintException() {
        val first = ChatMessageEntity(id = "dup-1", text = "Original", role = "USER", createdAt = 100L)
        val duplicate = ChatMessageEntity(id = "dup-1", text = "Duplicate", role = "USER", createdAt = 200L)

        runBlocking {
            dao.insertMessage(first)
        }

        assertThrows(SQLiteConstraintException::class.java) {
            runBlocking {
                dao.insertMessage(duplicate)
            }
        }
    }
}
