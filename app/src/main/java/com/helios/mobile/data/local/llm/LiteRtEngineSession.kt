package com.helios.mobile.data.local.llm

import kotlinx.coroutines.flow.Flow

/**
 * Snapshot of LiteRT-LM timing and token telemetry read from an active [LiteRtEngineSession].
 */
data class LiteRtBenchmarkSnapshot(
    val initTimeMs: Long?,
    val timeToFirstTokenMs: Long?,
    val prefillTokenCount: Int?,
    val decodeTokenCount: Int?,
    val prefillTokensPerSecond: Double?,
    val decodeTokensPerSecond: Double?,
    val totalConversationTokens: Int?,
)

/**
 * Testable wrapper around a single initialized native LiteRT-LM `Engine` and its reusable
 * `Conversation`. Keeps native JNI types isolated inside `data/local/llm`.
 */
interface LiteRtEngineSession : AutoCloseable {
    fun isAlive(): Boolean
    fun sendMessageStream(prompt: String): Flow<String>
    fun cancelProcess()
    fun readBenchmarkSnapshot(): LiteRtBenchmarkSnapshot?
    override fun close()
}
