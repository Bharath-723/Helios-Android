package com.helios.mobile.data.local.llm

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.helios.mobile.domain.llm.LocalExecutionBackend
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Production [LiteRtEngineSession] backed by LiteRT-LM Android 0.16.1 native `Engine` and `Conversation`.
 *
 * Uses `Conversation.sendMessageAsync(prompt, MessageCallback)` rather than the 0.16.1 Flow wrapper
 * because the AAR's internal Flow callback references `SendChannel.close$default`, which causes a
 * runtime `NoSuchMethodError` against HELIOS's `kotlinx-coroutines` 1.11.0 bytecode on Android 14.
 * Bridging via `MessageCallback` also guarantees native cancellation (`cancelProcess()`) fires at most
 * once while active, awaits native termination before resources are closed, and rebuilds the
 * lightweight `Conversation` on the live `Engine` if a turn was cancelled (since LiteRT-LM 0.16.1
 * native `SessionAdvanced::CancelProcess` can leave the cancelled conversation in a cancelled state).
 */
class DefaultLiteRtEngineSession internal constructor(
    private val isEngineInitialized: () -> Boolean,
    private val isConversationAlive: () -> Boolean,
    private val streamPromptWithCallback: (prompt: String, onFinished: CompletableDeferred<Unit>) -> Flow<String>,
    private val cancelNativeConversation: () -> Unit,
    private val benchmarkReader: () -> LiteRtBenchmarkSnapshot?,
    private val closeConversation: () -> Unit,
    private val closeEngine: () -> Unit,
    private val nativeCancelTimeoutMs: Long = NATIVE_CANCEL_TIMEOUT_MS,
    private val recreateNativeConversation: () -> Unit = {},
) : LiteRtEngineSession {

    private constructor(
        handle: NativeSessionHandle,
        closeEngine: () -> Unit,
    ) : this(
        isEngineInitialized = handle::isEngineAlive,
        isConversationAlive = handle::isConversationAlive,
        streamPromptWithCallback = handle::streamPromptWithCallback,
        cancelNativeConversation = handle::cancelActiveConversation,
        benchmarkReader = handle::readBenchmark,
        closeConversation = handle::closeCurrentConversation,
        closeEngine = closeEngine,
        recreateNativeConversation = handle::recreateConversation,
    )

    constructor(
        engine: Engine,
        conversation: Conversation,
        conversationConfig: ConversationConfig = ConversationConfig(),
    ) : this(
        handle = NativeSessionHandle(
            engine = engine,
            conversationConfig = conversationConfig,
            initialConversation = conversation,
        ),
        closeEngine = {
            if (engine.isInitialized()) {
                engine.close()
            }
        },
    )

    private val closed = AtomicBoolean(false)
    private val hasStartedStream = AtomicBoolean(false)
    private val activeCancelDispatched = AtomicBoolean(false)
    private val activeNativeFinished = AtomicReference<CompletableDeferred<Unit>?>(null)

    override fun isAlive(): Boolean =
        !closed.get() && isEngineInitialized() && isConversationAlive()

    override fun sendMessageStream(prompt: String): Flow<String> = flow {
        check(isAlive()) { "LiteRT-LM conversation session is not active." }
        val nativeFinished = CompletableDeferred<Unit>()
        hasStartedStream.set(true)
        activeCancelDispatched.set(false)
        activeNativeFinished.set(nativeFinished)

        var completedNormally = false
        var streamError: Throwable? = null
        try {
            streamPromptWithCallback(prompt, nativeFinished).collect { chunk ->
                emit(chunk)
            }
            completedNormally = true
        } catch (t: Throwable) {
            streamError = t
            throw t
        } finally {
            withContext(NonCancellable) {
                if (!nativeFinished.isCompleted) {
                    dispatchNativeCancelIfActive(nativeFinished)
                    withTimeoutOrNull(nativeCancelTimeoutMs) {
                        nativeFinished.await()
                    }
                }
                // Rebuild lightweight Conversation on any incomplete/failed turn so native template state
                // cannot retain an unpaired user turn ("roles must alternate user/assistant").
                if (!completedNormally && nativeFinished.isCompleted && !closed.get() && isEngineInitialized()) {
                    runCatching { recreateNativeConversation() }
                }
                activeNativeFinished.compareAndSet(nativeFinished, null)
            }
        }
    }

    override fun cancelProcess() {
        if (closed.get() || !isConversationAlive()) {
            return
        }
        if (!hasStartedStream.get()) {
            runCatching {
                if (!closed.get() && isConversationAlive()) {
                    cancelNativeConversation()
                }
            }
            return
        }
        val currentFinished = activeNativeFinished.get() ?: return
        dispatchNativeCancelIfActive(currentFinished)
    }

    private fun dispatchNativeCancelIfActive(nativeFinished: CompletableDeferred<Unit>) {
        if (nativeFinished.isCompleted || closed.get() || !isConversationAlive()) {
            return
        }
        if (activeCancelDispatched.compareAndSet(false, true)) {
            runCatching {
                if (!nativeFinished.isCompleted && !closed.get() && isConversationAlive()) {
                    cancelNativeConversation()
                }
            }
        }
    }

    override fun readBenchmarkSnapshot(): LiteRtBenchmarkSnapshot? {
        if (!isAlive()) return null
        return benchmarkReader()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        var firstFailure: Throwable? = null
        try {
            closeConversation()
        } catch (t: Throwable) {
            firstFailure = t
        }

        try {
            closeEngine()
        } catch (t: Throwable) {
            if (firstFailure == null) {
                firstFailure = t
            }
        }

        if (firstFailure != null) {
            throw firstFailure
        }
    }

    private companion object {
        const val NATIVE_CANCEL_TIMEOUT_MS = 3_000L

        fun streamCancelReason(error: Throwable?): Boolean =
            error?.message?.contains("CANCELLED", ignoreCase = true) == true
    }
}

private class NativeSessionHandle(
    private val engine: Engine,
    private val conversationConfig: ConversationConfig,
    initialConversation: Conversation,
) {
    private val conversationLock = Any()

    @Volatile
    private var currentConversation: Conversation = initialConversation

    private val cancelDispatchedForTurn = AtomicBoolean(false)

    fun isEngineAlive(): Boolean = engine.isInitialized()

    fun isConversationAlive(): Boolean =
        synchronized(conversationLock) { currentConversation.isAlive }

    fun cancelActiveConversation() {
        val conv = synchronized(conversationLock) { currentConversation }
        if (conv.isAlive && cancelDispatchedForTurn.compareAndSet(false, true)) {
            runCatching { conv.cancelProcess() }
        }
    }

    fun readBenchmark(): LiteRtBenchmarkSnapshot? =
        synchronized(conversationLock) {
            if (!currentConversation.isAlive) null else readConversationBenchmark(currentConversation)
        }

    fun closeCurrentConversation() {
        synchronized(conversationLock) {
            if (currentConversation.isAlive) {
                currentConversation.close()
            }
        }
    }

    fun recreateConversation() {
        synchronized(conversationLock) {
            if (!engine.isInitialized()) return
            runCatching {
                if (currentConversation.isAlive) {
                    currentConversation.close()
                }
            }
            cancelDispatchedForTurn.set(false)
            currentConversation = engine.createConversation(conversationConfig)
        }
    }

    fun streamPromptWithCallback(
        prompt: String,
        nativeFinished: CompletableDeferred<Unit>,
    ): Flow<String> {
        val conv = synchronized(conversationLock) { currentConversation }
        cancelDispatchedForTurn.set(false)
        return bridgeMessageCallbackFlow(
            conversation = conv,
            prompt = prompt,
            nativeFinished = nativeFinished,
            cancelTurn = ::cancelActiveConversation,
        )
    }
}

private fun bridgeMessageCallbackFlow(
    conversation: Conversation,
    prompt: String,
    nativeFinished: CompletableDeferred<Unit>,
    cancelTurn: () -> Unit,
): Flow<String> = callbackFlow {
    val callback = object : MessageCallback {
        override fun onMessage(message: Message) {
            val text = extractTextFromContents(message.contents)
            if (text.isNotEmpty()) {
                trySend(text)
            }
        }

        override fun onDone() {
            nativeFinished.complete(Unit)
            close()
        }

        override fun onError(throwable: Throwable) {
            nativeFinished.complete(Unit)
            close(throwable)
        }
    }

    try {
        conversation.sendMessageAsync(prompt, callback)
    } catch (throwable: Throwable) {
        nativeFinished.complete(Unit)
        close(throwable)
    }

    awaitClose {
        if (!nativeFinished.isCompleted && conversation.isAlive) {
            cancelTurn()
        }
    }
}.buffer(Channel.UNLIMITED)

/**
 * Production [LiteRtEngineSessionFactory] instantiating a single CPU or experimental GPU [Engine]
 * and reusable [Conversation] using exact LiteRT-LM 0.16.1 constructors.
 */
class DefaultLiteRtEngineSessionFactory : LiteRtEngineSessionFactory {

    override fun createSession(config: LiteRtSessionConfig): LiteRtEngineSession {
        require(config.modelPath.isNotBlank()) { "Model path must not be blank." }
        val backendChoice = when (config.backend) {
            LocalExecutionBackend.CPU -> LiteRtLmBackendChoice.CPU
            LocalExecutionBackend.GPU -> LiteRtLmBackendChoice.GPU
        }
        val engineConfig = LiteRtLmCompatibility.createEngineConfig(
            modelPath = config.modelPath,
            backendChoice = backendChoice,
            cpuThreads = if (config.backend == LocalExecutionBackend.CPU) config.cpuThreads else null,
            maxNumTokens = config.maxNumTokens,
            cacheDir = config.cacheDir,
        )

        var engine: Engine? = null
        var conversation: Conversation? = null
        return try {
            val createdEngine = Engine(engineConfig)
            engine = createdEngine
            createdEngine.initialize()

            val conversationConfig = if (config.maxOutputTokens != null) {
                ConversationConfig(maxOutputToken = config.maxOutputTokens)
            } else {
                ConversationConfig()
            }
            val createdConversation = createdEngine.createConversation(conversationConfig)
            conversation = createdConversation
            DefaultLiteRtEngineSession(
                engine = createdEngine,
                conversation = createdConversation,
                conversationConfig = conversationConfig,
            )
        } catch (t: Throwable) {
            runCatching {
                if (conversation?.isAlive == true) {
                    conversation?.close()
                }
            }
            runCatching {
                if (engine?.isInitialized() == true) {
                    engine?.close()
                }
            }
            throw t
        }
    }
}

private fun extractTextFromContents(contents: Contents): String =
    contents.contents
        .filterIsInstance<Content.Text>()
        .joinToString(separator = "") { it.text }

@OptIn(ExperimentalApi::class)
private fun readConversationBenchmark(conversation: Conversation): LiteRtBenchmarkSnapshot? =
    runCatching {
        val benchmark = conversation.getBenchmarkInfo()
        val tokenCount = runCatching { conversation.getTokenCount() }.getOrNull()
        LiteRtBenchmarkSnapshot(
            initTimeMs = (benchmark.initTimeInSecond * 1_000.0).toLong().takeIf { it > 0L },
            timeToFirstTokenMs = (benchmark.timeToFirstTokenInSecond * 1_000.0).toLong().takeIf { it >= 0L },
            prefillTokenCount = benchmark.lastPrefillTokenCount.takeIf { it >= 0 },
            decodeTokenCount = benchmark.lastDecodeTokenCount.takeIf { it >= 0 },
            prefillTokensPerSecond = benchmark.lastPrefillTokensPerSecond.takeIf { it >= 0.0 },
            decodeTokensPerSecond = benchmark.lastDecodeTokensPerSecond.takeIf { it >= 0.0 },
            totalConversationTokens = tokenCount?.takeIf { it >= 0 },
        )
    }.getOrNull()
