package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.llm.LocalExecutionBackend

/**
 * Pure configuration values required to create a backend-specific [LiteRtEngineSession].
 */
data class LiteRtSessionConfig(
    val modelPath: String,
    val backend: LocalExecutionBackend = LocalExecutionBackend.CPU,
    val cacheDir: String?,
    val maxNumTokens: Int? = null,
    val cpuThreads: Int? = null,
    val maxOutputTokens: Int? = null,
)

/**
 * Creates initialized [LiteRtEngineSession] instances for native CPU/GPU inference or fake test doubles.
 */
interface LiteRtEngineSessionFactory {
    fun createSession(config: LiteRtSessionConfig): LiteRtEngineSession

    fun createCpuSession(config: LiteRtSessionConfig): LiteRtEngineSession =
        createSession(config.copy(backend = LocalExecutionBackend.CPU))
}
