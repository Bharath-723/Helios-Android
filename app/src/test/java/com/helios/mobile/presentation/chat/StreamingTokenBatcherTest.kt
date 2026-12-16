package com.helios.mobile.presentation.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingTokenBatcherTest {

    @Test
    fun `first chunk publishes immediately and batches subsequent chunks at 50 ms without loss`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val published = mutableListOf<String>()
        val batcher = StreamingTokenBatcher(
            scope = this,
            batchDispatcher = dispatcher,
            monotonicClockMs = testScheduler::currentTime,
            batchIntervalMs = 50L,
            onPublish = { published += it },
        )

        batcher.onDelta("Hello")
        assertEquals(listOf("Hello"), published)

        advanceTimeBy(10)
        batcher.onDelta(" ")
        advanceTimeBy(15)
        batcher.onDelta("world")
        advanceTimeBy(10)
        batcher.onDelta("!")
        runCurrent()

        // Only 35 ms elapsed since t=0; buffered chunks should not publish prematurely.
        assertEquals(listOf("Hello"), published)

        // Advance to exact t=50 ms (15 ms more): single batched flush publishes all accumulated chunks.
        advanceTimeBy(15)
        runCurrent()
        assertEquals(listOf("Hello", "Hello world!"), published)
        assertEquals(2, batcher.uiUpdateCount())
    }

    @Test
    fun `short stream finishes cleanly via flushAndReconcile with zero extra debounce wait`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val published = mutableListOf<String>()
        val batcher = StreamingTokenBatcher(
            scope = this,
            batchDispatcher = dispatcher,
            monotonicClockMs = testScheduler::currentTime,
            batchIntervalMs = 50L,
            onPublish = { published += it },
        )

        batcher.onDelta("One")
        advanceTimeBy(12)
        batcher.onDelta(" two")
        runCurrent()
        assertEquals(listOf("One"), published)

        val finalOutput = batcher.flushAndReconcile("One two")
        assertEquals("One two", finalOutput)
        assertEquals(listOf("One", "One two"), published)

        // Advancing time later must not trigger any leftover timer.
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf("One", "One two"), published)
    }

    @Test
    fun `reset cancels scheduled flush timer cleanly without leaking partial output`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val published = mutableListOf<String>()
        val batcher = StreamingTokenBatcher(
            scope = this,
            batchDispatcher = dispatcher,
            monotonicClockMs = testScheduler::currentTime,
            batchIntervalMs = 50L,
            onPublish = { published += it },
        )

        batcher.onDelta("Start")
        advanceTimeBy(10)
        batcher.onDelta(" buffered")
        runCurrent()

        batcher.reset()
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("Start"), published)
        assertEquals(0, batcher.accumulatedLength())
    }
}
