package com.helios.mobile.domain.llm

import com.helios.mobile.domain.agent.routing.model.TaskComplexity

/**
 * Immutable metadata describing a local LiteRT-LM model artifact managed by HELIOS.
 *
 * Weight files are stored in private app storage outside the APK and verified via SHA-256.
 */
data class LocalModelSpec(
    val modelId: String,
    val displayName: String,
    val fileName: String,
    val approximateBytes: Long,
    val minContextTokens: Int,
    val supportedComplexities: Set<TaskComplexity> = setOf(
        TaskComplexity.TRIVIAL,
        TaskComplexity.SIMPLE,
        TaskComplexity.COMPLEX,
    ),
    val estimatedLatencyMs: Long = 1_500L,
    val pinnedSha256: String? = null,
)

/**
 * Built-in catalog of supported on-device LiteRT-LM models.
 */
object LocalModelCatalog {
    /**
     * Primary M6 target model (`litert-community/Gemma3-1B-IT`, INT4 dynamic QAT).
     *
     * [pinnedSha256] remains null until a concrete artifact revision hash is pinned or
     * supplied by the user during import/verification.
     */
    val GEMMA_3_1B_IT_INT4 = LocalModelSpec(
        modelId = "gemma3-1b-it-int4",
        displayName = "Gemma 3 1B IT (INT4)",
        fileName = "gemma3-1b-it-int4.litertlm",
        approximateBytes = 584L * 1024L * 1024L,
        minContextTokens = 2048,
        pinnedSha256 = null,
    )
}

/**
 * Formats byte counts in human-readable binary units for storage checks and transfer progress.
 */
fun formatByteCount(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(java.util.Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(java.util.Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(java.util.Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
