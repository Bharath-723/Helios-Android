package com.helios.mobile.data.local.llm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultLiteRtEngineSessionTest {

    @Test
    fun `close closes conversation strictly before engine and is idempotent`() {
        val events = mutableListOf<String>()
        var engineAlive = true
        var convAlive = true

        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { engineAlive },
            isConversationAlive = { convAlive },
            streamPromptWithCallback = { _, _ -> emptyFlow() },
            cancelNativeConversation = { events += "cancel" },
            benchmarkReader = { null },
            closeConversation = {
                events += "close_conversation"
                convAlive = false
            },
            closeEngine = {
                events += "close_engine"
                engineAlive = false
            },
        )

        assertTrue(session.isAlive())
        session.close()
        session.close()

        assertEquals(listOf("close_conversation", "close_engine"), events)
        assertFalse(session.isAlive())
    }

    @Test
    fun `close still closes engine even if closing conversation throws`() {
        val events = mutableListOf<String>()
        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { true },
            streamPromptWithCallback = { _, _ -> emptyFlow() },
            cancelNativeConversation = {},
            benchmarkReader = { null },
            closeConversation = {
                events += "close_conversation_fail"
                error("conversation native failure")
            },
            closeEngine = {
                events += "close_engine"
            },
        )

        var thrown = false
        try {
            session.close()
        } catch (_: IllegalStateException) {
            thrown = true
        }

        assertTrue(thrown)
        assertEquals(listOf("close_conversation_fail", "close_engine"), events)
    }

    @Test
    fun `cancelProcess is never invoked after session closes or conversation dies`() {
        var cancelCalls = 0
        var convAlive = true
        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { convAlive },
            streamPromptWithCallback = { _, _ -> emptyFlow() },
            cancelNativeConversation = { cancelCalls++ },
            benchmarkReader = { null },
            closeConversation = { convAlive = false },
            closeEngine = {},
        )

        session.cancelProcess()
        assertEquals(1, cancelCalls)

        session.close()
        session.cancelProcess()
        assertEquals(1, cancelCalls)
    }

    @Test
    fun `collector cancellation cancels native process and awaits callback termination`() = runTest {
        var cancelCalls = 0
        val streamStarted = CompletableDeferred<Unit>()
        lateinit var capturedDone: CompletableDeferred<Unit>

        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { true },
            streamPromptWithCallback = { _, nativeFinished ->
                capturedDone = nativeFinished
                flow {
                    emit("first ")
                    streamStarted.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            },
            cancelNativeConversation = {
                cancelCalls++
                capturedDone.complete(Unit)
            },
            benchmarkReader = { null },
            closeConversation = {},
            closeEngine = {},
        )

        val job = launch(start = CoroutineStart.LAZY) {
            session.sendMessageStream("hi").collect {}
        }
        job.start()
        streamStarted.await()
        job.cancel()
        job.join()

        assertEquals(1, cancelCalls)
        assertTrue(capturedDone.isCompleted)
    }

    @Test
    fun `cancelled stream invokes native cancel once ignores trailing idle cancel and recreates conversation`() = runTest {
        val events = mutableListOf<String>()
        val streamStarted = CompletableDeferred<Unit>()
        lateinit var capturedDone: CompletableDeferred<Unit>

        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { true },
            streamPromptWithCallback = { prompt, nativeFinished ->
                events += "stream:$prompt"
                capturedDone = nativeFinished
                if (prompt == "story") {
                    flow {
                        emit("partial ")
                        streamStarted.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                } else {
                    nativeFinished.complete(Unit)
                    flow { emit("ok") }
                }
            },
            cancelNativeConversation = {
                events += "cancel"
                capturedDone.complete(Unit)
            },
            benchmarkReader = { null },
            closeConversation = { events += "close_conv" },
            closeEngine = { events += "close_engine" },
            recreateNativeConversation = { events += "recreate_conv" },
        )

        val job = launch(start = CoroutineStart.LAZY) {
            session.sendMessageStream("story").collect {}
        }
        job.start()
        streamStarted.await()
        job.cancel()
        job.join()

        // Trailing idle cancelProcess calls (like executor catch cleanup or idle unload) must not hit native again.
        session.cancelProcess()
        session.cancelProcess()

        assertEquals(listOf("stream:story", "cancel", "recreate_conv"), events)

        // Subsequent prompt works cleanly without stale cancellation state.
        session.sendMessageStream("follow up").collect {}
        assertEquals(
            listOf("stream:story", "cancel", "recreate_conv", "stream:follow up"),
            events,
        )
    }

    @Test
    fun `normal completion reuses existing conversation without recreating and ignores idle cancelProcess`() = runTest {
        val events = mutableListOf<String>()
        var recreateCount = 0

        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { true },
            streamPromptWithCallback = { prompt, nativeFinished ->
                events += "stream:$prompt"
                nativeFinished.complete(Unit)
                flow { emit("answer:$prompt") }
            },
            cancelNativeConversation = { events += "cancel" },
            benchmarkReader = { null },
            closeConversation = {},
            closeEngine = {},
            recreateNativeConversation = { recreateCount++ },
        )

        session.sendMessageStream("turn1").collect {}
        session.sendMessageStream("turn2").collect {}
        session.cancelProcess()

        assertEquals(0, recreateCount)
        assertEquals(listOf("stream:turn1", "stream:turn2"), events)
    }

    @Test
    fun `failed stream recreates conversation so subsequent turns do not fail template role alternation`() = runTest {
        val events = mutableListOf<String>()

        val session = DefaultLiteRtEngineSession(
            isEngineInitialized = { true },
            isConversationAlive = { true },
            streamPromptWithCallback = { prompt, nativeFinished ->
                events += "stream:$prompt"
                nativeFinished.complete(Unit)
                if (prompt == "turn1") {
                    flow { throw RuntimeException("INTERNAL: native fail") }
                } else {
                    flow { emit("recovered") }
                }
            },
            cancelNativeConversation = { events += "cancel" },
            benchmarkReader = { null },
            closeConversation = {},
            closeEngine = {},
            recreateNativeConversation = { events += "recreate_conv" },
        )

        var threw = false
        try {
            session.sendMessageStream("turn1").collect {}
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue(threw)

        val chunks = mutableListOf<String>()
        session.sendMessageStream("turn2").collect { chunks += it }
        assertEquals(listOf("recovered"), chunks)
        assertEquals(listOf("stream:turn1", "recreate_conv", "stream:turn2"), events)
    }
}
