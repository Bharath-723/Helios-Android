package com.helios.mobile.domain.llm

/**
 * Describes how the local model file's SHA-256 digest was verified.
 */
enum class ChecksumStatus {
    /** Recomputed SHA-256 matched a pinned or user-supplied expected checksum. */
    MATCHED_EXPECTED,

    /** SHA-256 was computed on import and re-verified on disk, but no external reference hash was supplied. */
    RECORDED_UNPINNED,
}

/**
 * Verified local model metadata persisted alongside the weight file in private storage.
 */
data class InstalledLocalModel(
    val spec: LocalModelSpec,
    val filePath: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val expectedSha256: String?,
    val checksumStatus: ChecksumStatus,
    val importedAtMillis: Long,
)

/**
 * Snapshot of available internal storage space for app-managed model files.
 */
data class StorageAvailability(
    val availableBytes: Long,
    val totalBytes: Long,
    val requiredBytes: Long,
    val hasSufficientSpace: Boolean,
)

/**
 * Lifecycle states of the local model installation in private app storage.
 */
sealed interface LocalModelStatus {
    data object Checking : LocalModelStatus

    data class NotInstalled(
        val reason: String? = null,
    ) : LocalModelStatus

    data class Importing(
        val sourceName: String?,
        val bytesCopied: Long,
        val totalBytes: Long?,
        val phaseLabel: String,
    ) : LocalModelStatus

    data class Ready(
        val model: InstalledLocalModel,
    ) : LocalModelStatus

    data class Failed(
        val message: String,
        val previousModel: InstalledLocalModel? = null,
        val actualSha256: String? = null,
        val expectedSha256: String? = null,
    ) : LocalModelStatus
}

/**
 * Outcome returned from a single import or integrity verification attempt.
 */
sealed interface ModelImportResult {
    data class Success(val model: InstalledLocalModel) : ModelImportResult

    data class Failure(
        val message: String,
        val actualSha256: String? = null,
        val expectedSha256: String? = null,
    ) : ModelImportResult

    data object Cancelled : ModelImportResult
}
