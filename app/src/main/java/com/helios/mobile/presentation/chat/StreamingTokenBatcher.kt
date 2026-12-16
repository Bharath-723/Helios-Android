package com.helios.mobile.presentation.chat

import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Accumulates incoming streaming token deltas deterministically and limits UI emissions to
 * roughly [batchIntervalMs] (~50 ms) after publishing the very first chunk immediately.
 *
 * All incoming chunks are preserved in order; no post-completion debounce delay is introduced.
 */
internal class StreamingTokenBatcher(
    private val scope: CoroutineScope,
    private val batchDispatcher: CoroutineDispatcher? = null,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val batchIntervalMs: Long = DEFAULT_BATCH_INTERVAL_MS,
    private val onPublish: (accumulatedText: String) -> Unit,
) {
    private val buffer = StringBuilder()
    private var flushJob: Job? = null
    private var hasPublishedFirstChunk = false
    private var lastPublishAtMs = 0L
    private var uiUpdateCount = 0

    fun reset() {
        flushJob?.cancel()
        flushJob = null
        buffer.clear()
        hasPublishedFirstChunk = false
        lastPublishAtMs = 0L
        uiUpdateCount = 0
    }

    fun startNewAttempt() {
        reset()
    }

    fun onDelta(deltaText: String) {
        if (deltaText.isEmpty()) return
        buffer.append(deltaText)

        if (!hasPublishedFirstChunk) {
            hasPublishedFirstChunk = true
            publishNow(fromTimer = false)
            return
        }

        val elapsedMs = (monotonicClockMs() - lastPublishAtMs).coerceAtLeast(0L)
        if (elapsedMs >= batchIntervalMs) {
            publishNow(fromTimer = false)
        } else if (flushJob?.isActive != true) {
            val remainingMs = (batchIntervalMs - elapsedMs).coerceAtLeast(1L)
            val context = batchDispatcher ?: EmptyCoroutineContext
            flushJob = scope.launch(context) {
                delay(remainingMs)
                if (buffer.isNotEmpty()) {
                    publishNow(fromTimer = true)
                }
            }
        }
    }

    /**
     * Cancels any scheduled batch timer and reconciles the buffered stream against the
     * orchestrator-verified final response [authoritativeOutput] before Room persistence.
     */
    fun flushAndReconcile(authoritativeOutput: String): String {
        flushJob?.cancel()
        flushJob = null
        val reconciled = reconcileOutput(buffer.toString(), authoritativeOutput)
        buffer.clear()
        buffer.append(reconciled)
        publishNow(fromTimer = false)
        return reconciled
    }

    fun accumulatedLength(): Int = buffer.length

    fun uiUpdateCount(): Int = uiUpdateCount

    private fun publishNow(fromTimer: Boolean) {
        if (!fromTimer) {
            flushJob?.cancel()
        }
        flushJob = null
        lastPublishAtMs = monotonicClockMs()
        uiUpdateCount++
        onPublish(buffer.toString())
    }

    companion object {
        const val DEFAULT_BATCH_INTERVAL_MS = 50L

        internal fun reconcileOutput(
            streamedText: String,
            authoritativeOutput: String,
        ): String {
            // AgentResult.Success.output passed ModelResultVerifier; always persist that exact string
            // while ensuring any non-matching trailing stream buffer is overwritten visibly first.
            return if (streamedText == authoritativeOutput) {
                streamedText
            } else {
                authoritativeOutput
            }
        }
    }
}
