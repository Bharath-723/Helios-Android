package com.helios.mobile.domain.llm

import kotlinx.coroutines.flow.StateFlow

/**
 * Manages local storage, import, SHA-256 integrity verification, and availability of on-device LLM weights.
 */
interface LocalModelRepository {
    val spec: LocalModelSpec
    val status: StateFlow<LocalModelStatus>

    /**
     * Scans private model storage, cleans up stale temporary `.part` files, and verifies any
     * existing installed model against its stored SHA-256 metadata without initiating downloads.
     */
    suspend fun refreshStatus()

    /**
     * Reports current free internal space in the app's private model directory.
     */
    fun getStorageAvailability(requiredBytes: Long = spec.approximateBytes): StorageAvailability

    /**
     * Imports a `.litertlm` file from [uriString] (e.g., SAF system file picker URI) into private
     * app storage via atomic `.part` staging and streaming SHA-256 computation.
     */
    suspend fun importFromUri(
        uriString: String,
        expectedSha256: String? = null,
    ): ModelImportResult

    /**
     * Recomputes SHA-256 on the currently installed file to verify integrity or pin [expectedSha256].
     */
    suspend fun verifyInstalledModel(expectedSha256: String? = null): ModelImportResult

    /**
     * Deletes the installed model and its metadata from private app storage.
     */
    suspend fun removeInstalledModel(): Boolean

    /**
     * Dismisses a transient import/verification failure, restoring the prior valid model if intact.
     */
    suspend fun clearFailure()

    /**
     * Returns the absolute private-storage file path only when [status] is [LocalModelStatus.Ready].
     */
    fun getInstalledModelPathIfReady(): String?
}
