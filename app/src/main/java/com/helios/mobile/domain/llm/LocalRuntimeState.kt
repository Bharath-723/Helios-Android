package com.helios.mobile.domain.llm

import kotlinx.coroutines.flow.StateFlow

/**
 * Hardware execution backend for on-device LiteRT-LM inference.
 *
 * [CPU] is the stable default; [GPU] is explicitly user-selected and experimental.
 */
enum class LocalExecutionBackend(
    val displayName: String,
    val isExperimental: Boolean,
) {
    CPU(displayName = "CPU", isExperimental = false),
    GPU(displayName = "GPU (Experimental)", isExperimental = true),
}

/**
 * Runtime lifecycle states for an initialized native on-device inference engine.
 *
 * Availability for CAHRA routing requires [Ready], not merely having the weight file on disk.
 */
sealed interface LocalRuntimeState {
    data object Unloaded : LocalRuntimeState

    data class Loading(
        val modelId: String,
        val backend: LocalExecutionBackend = LocalExecutionBackend.CPU,
    ) : LocalRuntimeState

    data class Ready(
        val modelId: String,
        val backend: LocalExecutionBackend = LocalExecutionBackend.CPU,
        val backendName: String = backend.displayName,
        val initDurationMs: Long,
    ) : LocalRuntimeState

    data class LoadFailed(
        val modelId: String?,
        val backend: LocalExecutionBackend? = null,
        val reason: String,
    ) : LocalRuntimeState
}

/**
 * Safe, non-sensitive timing and throughput telemetry captured from the last local generation.
 *
 * Tokenizer metrics ([tokenizerPrefillTokens], [tokenizerDecodeTokens], [tokenizerDecodeTokensPerSecond])
 * are populated exclusively from native benchmark counters, whereas [streamedChunkCount] and
 * [streamedChunksPerSecond] measure UI stream deltas separately.
 */
data class LocalInferenceMetrics(
    val modelId: String,
    val backend: LocalExecutionBackend = LocalExecutionBackend.CPU,
    val initDurationMs: Long,
    val timeToFirstTokenMs: Long?,
    val totalResponseTimeMs: Long,
    val tokenizerPrefillTokens: Int?,
    val tokenizerDecodeTokens: Int?,
    val tokenizerDecodeTokensPerSecond: Double?,
    val streamedChunkCount: Int,
    val streamedChunksPerSecond: Double?,
)

/**
 * Controls loading and unloading a single local LiteRT-LM runtime cleanly from ViewModels
 * without exposing native LiteRT-LM classes outside `data/local/llm`.
 */
interface LocalRuntimeController {
    val runtimeState: StateFlow<LocalRuntimeState>
    val lastMetrics: StateFlow<LocalInferenceMetrics?>

    suspend fun loadModel(backend: LocalExecutionBackend): LocalRuntimeState
    suspend fun loadCpuModel(): LocalRuntimeState = loadModel(LocalExecutionBackend.CPU)
    suspend fun loadGpuModelExperimental(): LocalRuntimeState = loadModel(LocalExecutionBackend.GPU)
    suspend fun unloadModel()
    fun isModelInUse(): Boolean
}
