package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.InstalledLocalModel
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.ModelImportResult
import com.helios.mobile.domain.llm.Sha256Checksum
import com.helios.mobile.domain.llm.Sha256Input
import com.helios.mobile.domain.llm.StorageAvailability
import com.helios.mobile.domain.llm.formatByteCount
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Private-storage implementation of [LocalModelRepository].
 *
 * Imports `.litertlm` files selected via system file picker into `<filesDir>/models/` using a
 * staged `.part` file, streams SHA-256 computation without loading weights into RAM, checks free
 * storage before copying, and verifies on-disk integrity at startup without auto-downloading.
 */
class FileLocalModelRepository(
    private val modelsDir: File,
    private val sourceOpener: ModelSourceOpener,
    private val storageChecker: StorageSpaceChecker,
    override val spec: LocalModelSpec = LocalModelCatalog.GEMMA_3_1B_IT_INT4,
    private val safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val isModelInUse: () -> Boolean = { false },
) : LocalModelRepository {

    private val mutex = Mutex()
    private val metadataStore = InstalledModelMetadataStore(modelsDir)

    private val _status = MutableStateFlow<LocalModelStatus>(LocalModelStatus.Checking)
    override val status: StateFlow<LocalModelStatus> = _status.asStateFlow()

    private val targetFile: File
        get() = File(modelsDir, spec.fileName)

    private val stagingFile: File
        get() = File(modelsDir, "${spec.fileName}.part")

    override suspend fun refreshStatus() {
        mutex.withLock {
            _status.value = LocalModelStatus.Checking
            _status.value = evaluateOnDiskStatusLocked()
        }
    }

    override fun getStorageAvailability(requiredBytes: Long): StorageAvailability =
        storageChecker.checkSpace(modelsDir, requiredBytes + safetyMarginBytes)

    override suspend fun importFromUri(
        uriString: String,
        expectedSha256: String?,
    ): ModelImportResult = mutex.withLock {
        val previousModel = currentInstalledModelOrNull()
        if (isModelInUse()) {
            return@withLock failImport(
                message = "Cannot replace model while the CPU runtime is loaded. Unload the model first.",
                previousModel = previousModel,
            )
        }
        val parsedUserHash = Sha256Checksum.parseOptional(expectedSha256)
        if (parsedUserHash is Sha256Input.Invalid) {
            return@withLock failImport(
                message = parsedUserHash.reason,
                previousModel = previousModel,
            )
        }
        val userHash = (parsedUserHash as? Sha256Input.Valid)?.normalizedHex

        val pinnedHash = when (val parsedPinned = Sha256Checksum.parseOptional(spec.pinnedSha256)) {
            Sha256Input.NotProvided -> null
            is Sha256Input.Valid -> parsedPinned.normalizedHex
            is Sha256Input.Invalid -> {
                return@withLock failImport(
                    message = "Configured model catalog checksum is invalid.",
                    previousModel = previousModel,
                )
            }
        }
        if (pinnedHash != null && userHash != null && pinnedHash != userHash) {
            return@withLock failImport(
                message = "Provided SHA-256 does not match the catalog-pinned checksum.",
                previousModel = previousModel,
                expectedSha256 = pinnedHash,
            )
        }
        val requiredExpectedHash = pinnedHash ?: userHash
        val partFile = stagingFile

        try {
            withContext(ioDispatcher) {
                    val openedSource = sourceOpener.openSource(uriString)
                        ?: return@withContext failImport(
                            message = "Unable to open the selected file.",
                            previousModel = previousModel,
                        )

                    openedSource.inputStream.use { inputStream ->
                        val displayName = openedSource.displayName
                        if (displayName != null && !displayName.trim().endsWith(MODEL_EXTENSION, ignoreCase = true)) {
                            return@withContext failImport(
                                message = "Selected file \"$displayName\" is not a $MODEL_EXTENSION model file.",
                                previousModel = previousModel,
                            )
                        }

                        if (openedSource.sizeBytes != null && openedSource.sizeBytes <= 0L) {
                            return@withContext failImport(
                                message = "Selected model file is empty (0 bytes).",
                                previousModel = previousModel,
                            )
                        }

                        val requiredFileBytes = openedSource.sizeBytes ?: spec.approximateBytes
                        val storage = getStorageAvailability(requiredFileBytes)
                        if (!storage.hasSufficientSpace) {
                            return@withContext failImport(
                                message = "Insufficient internal storage. Need ${formatByteCount(storage.requiredBytes)} " +
                                    "(including safety margin), but only ${formatByteCount(storage.availableBytes)} free.",
                                previousModel = previousModel,
                            )
                        }

                        if (!modelsDir.exists()) {
                            modelsDir.mkdirs()
                        }
                        if (partFile.exists()) {
                            partFile.delete()
                        }

                        _status.value = LocalModelStatus.Importing(
                            sourceName = displayName,
                            bytesCopied = 0L,
                            totalBytes = openedSource.sizeBytes,
                            phaseLabel = "Copying model into private app storage...",
                        )

                        var lastReportedBytes = 0L
                        val (copiedBytes, actualSha256) = partFile.outputStream().buffered().use { outputStream ->
                            Sha256Checksum.copyAndDigest(
                                input = inputStream,
                                output = outputStream,
                            ) { bytesSoFar ->
                                if (bytesSoFar - lastReportedBytes >= PROGRESS_EMIT_INTERVAL_BYTES) {
                                    lastReportedBytes = bytesSoFar
                                    _status.value = LocalModelStatus.Importing(
                                        sourceName = displayName,
                                        bytesCopied = bytesSoFar,
                                        totalBytes = openedSource.sizeBytes,
                                        phaseLabel = "Copying model into private app storage...",
                                    )
                                }
                            }
                        }

                        if (copiedBytes <= 0L) {
                            deleteQuietly(partFile)
                            return@withContext failImport(
                                message = "Selected file contained 0 bytes and was discarded.",
                                previousModel = previousModel,
                            )
                        }

                        _status.value = LocalModelStatus.Importing(
                            sourceName = displayName,
                            bytesCopied = copiedBytes,
                            totalBytes = openedSource.sizeBytes ?: copiedBytes,
                            phaseLabel = "Verifying SHA-256 integrity...",
                        )

                        if (requiredExpectedHash != null && actualSha256 != requiredExpectedHash) {
                            deleteQuietly(partFile)
                            return@withContext failImport(
                                message = "SHA-256 verification failed. Expected ${shortHash(requiredExpectedHash)}, " +
                                    "but got ${shortHash(actualSha256)}.",
                                previousModel = previousModel,
                                actualSha256 = actualSha256,
                                expectedSha256 = requiredExpectedHash,
                            )
                        }

                        val checksumStatus = if (requiredExpectedHash != null) {
                            ChecksumStatus.MATCHED_EXPECTED
                        } else {
                            ChecksumStatus.RECORDED_UNPINNED
                        }

                        replaceFileAtomically(partFile, targetFile)
                        val installedModel = InstalledLocalModel(
                            spec = spec,
                            filePath = targetFile.absolutePath,
                            fileSizeBytes = copiedBytes,
                            sha256 = actualSha256,
                            expectedSha256 = requiredExpectedHash,
                            checksumStatus = checksumStatus,
                            importedAtMillis = clock(),
                        )
                        metadataStore.write(installedModel)
                        _status.value = LocalModelStatus.Ready(installedModel)
                        ModelImportResult.Success(installedModel)
                    }
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    deleteQuietly(partFile)
                    _status.value = previousModel?.let { LocalModelStatus.Ready(it) }
                        ?: LocalModelStatus.NotInstalled("Import cancelled.")
                }
                throw cancel
            } catch (ioError: IOException) {
                withContext(NonCancellable) {
                    deleteQuietly(partFile)
                }
                failImport(
                    message = "Import failed while reading or writing model storage: " +
                        (ioError.message ?: "I/O error."),
                    previousModel = previousModel,
                )
            } catch (error: Exception) {
                withContext(NonCancellable) {
                    deleteQuietly(partFile)
                }
                failImport(
                    message = error.message?.takeIf { it.isNotBlank() }
                        ?: "Unexpected error during model import.",
                    previousModel = previousModel,
                )
            }
    }

    override suspend fun verifyInstalledModel(expectedSha256: String?): ModelImportResult = mutex.withLock {
        val previousModel = currentInstalledModelOrNull()
        val parsedUserHash = Sha256Checksum.parseOptional(expectedSha256)
        if (parsedUserHash is Sha256Input.Invalid) {
            return@withLock failImport(
                message = parsedUserHash.reason,
                previousModel = previousModel,
            )
        }
        val userHash = (parsedUserHash as? Sha256Input.Valid)?.normalizedHex

        return@withLock withContext(ioDispatcher) {
            deleteQuietly(stagingFile)

            val file = targetFile
            if (!file.isFile || file.length() <= 0L) {
                _status.value = LocalModelStatus.NotInstalled()
                return@withContext ModelImportResult.Failure("No installed model file found to verify.")
            }

            val existingMeta = metadataStore.read(spec, file)
            val pinnedHash = (Sha256Checksum.parseOptional(spec.pinnedSha256) as? Sha256Input.Valid)?.normalizedHex
            if (pinnedHash != null && userHash != null && pinnedHash != userHash) {
                return@withContext failImport(
                    message = "Provided SHA-256 does not match the catalog-pinned checksum.",
                    previousModel = previousModel,
                    expectedSha256 = pinnedHash,
                )
            }

            val effectiveExpected = pinnedHash ?: userHash ?: existingMeta?.expectedSha256 ?: existingMeta?.sha256
            if (effectiveExpected == null) {
                return@withContext failImport(
                    message = "Cannot verify file integrity: model metadata is missing and no expected SHA-256 was provided.",
                    previousModel = null,
                )
            }

            _status.value = LocalModelStatus.Importing(
                sourceName = file.name,
                bytesCopied = 0L,
                totalBytes = file.length(),
                phaseLabel = "Verifying installed model SHA-256...",
            )

            val (actualSize, actualSha256) = file.inputStream().buffered().use { input ->
                Sha256Checksum.computeDigest(input)
            }

            if (existingMeta != null && actualSize != existingMeta.fileSizeBytes && userHash == null && pinnedHash == null) {
                return@withContext failImport(
                    message = "Installed model size changed unexpectedly " +
                        "(expected ${existingMeta.fileSizeBytes} bytes, found $actualSize bytes).",
                    previousModel = null,
                    actualSha256 = actualSha256,
                    expectedSha256 = effectiveExpected,
                )
            }

            if (actualSha256 != effectiveExpected) {
                return@withContext failImport(
                    message = "SHA-256 verification failed. Expected ${shortHash(effectiveExpected)}, " +
                        "but stored file computed ${shortHash(actualSha256)}.",
                    previousModel = if (userHash != null) existingMeta else null,
                    actualSha256 = actualSha256,
                    expectedSha256 = effectiveExpected,
                )
            }

            val updatedExpected = pinnedHash ?: userHash ?: existingMeta?.expectedSha256
            val checksumStatus = if (updatedExpected != null) {
                ChecksumStatus.MATCHED_EXPECTED
            } else {
                ChecksumStatus.RECORDED_UNPINNED
            }
            val verifiedModel = InstalledLocalModel(
                spec = spec,
                filePath = file.absolutePath,
                fileSizeBytes = actualSize,
                sha256 = actualSha256,
                expectedSha256 = updatedExpected,
                checksumStatus = checksumStatus,
                importedAtMillis = existingMeta?.importedAtMillis ?: clock(),
            )
            metadataStore.write(verifiedModel)
            _status.value = LocalModelStatus.Ready(verifiedModel)
            ModelImportResult.Success(verifiedModel)
        }
    }

    override suspend fun removeInstalledModel(): Boolean {
        return mutex.withLock {
            if (isModelInUse()) {
                _status.value = LocalModelStatus.Failed(
                    message = "Cannot remove model while the CPU runtime is loaded. Unload the model first.",
                    previousModel = currentInstalledModelOrNull(),
                )
                return@withLock false
            }
            withContext(ioDispatcher) {
                deleteQuietly(stagingFile)
                val deletedModel = if (targetFile.exists()) targetFile.delete() else true
                metadataStore.delete(spec.modelId)
                _status.value = LocalModelStatus.NotInstalled()
                deletedModel
            }
        }
    }

    override suspend fun clearFailure() {
        mutex.withLock {
            val failed = _status.value as? LocalModelStatus.Failed ?: return@withLock
            val previous = failed.previousModel
            _status.value = if (previous != null) {
                LocalModelStatus.Ready(previous)
            } else {
                LocalModelStatus.NotInstalled()
            }
        }
    }

    override fun getInstalledModelPathIfReady(): String? {
        val ready = _status.value as? LocalModelStatus.Ready ?: return null
        val file = File(ready.model.filePath)
        return if (file.isFile && file.length() > 0L) file.absolutePath else null
    }

    private suspend fun evaluateOnDiskStatusLocked(): LocalModelStatus = withContext(ioDispatcher) {
        deleteQuietly(stagingFile)

        val file = targetFile
        if (!file.exists()) {
            metadataStore.delete(spec.modelId)
            return@withContext LocalModelStatus.NotInstalled()
        }
        if (!file.isFile || file.length() <= 0L) {
            return@withContext LocalModelStatus.Failed(
                message = "Stored model file is missing or empty (0 bytes). Remove or re-import the model."
            )
        }

        val metadata = metadataStore.read(spec, file)
            ?: return@withContext LocalModelStatus.Failed(
                message = "Stored model metadata is missing or corrupted. Paste the expected SHA-256 to verify or re-import."
            )

        val (actualSize, actualSha256) = file.inputStream().buffered().use { input ->
            Sha256Checksum.computeDigest(input)
        }

        val pinnedHash = (Sha256Checksum.parseOptional(spec.pinnedSha256) as? Sha256Input.Valid)?.normalizedHex
        val expectedHash = pinnedHash ?: metadata.expectedSha256 ?: metadata.sha256

        if (actualSize != metadata.fileSizeBytes || actualSha256 != metadata.sha256 || actualSha256 != expectedHash) {
            return@withContext LocalModelStatus.Failed(
                message = "Stored model file failed SHA-256 integrity verification on startup check.",
                actualSha256 = actualSha256,
                expectedSha256 = expectedHash,
            )
        }

        LocalModelStatus.Ready(metadata)
    }

    private fun currentInstalledModelOrNull(): InstalledLocalModel? {
        return when (val current = _status.value) {
            is LocalModelStatus.Ready -> current.model
            is LocalModelStatus.Failed -> current.previousModel
            else -> null
        }
    }

    private fun failImport(
        message: String,
        previousModel: InstalledLocalModel?,
        actualSha256: String? = null,
        expectedSha256: String? = null,
    ): ModelImportResult.Failure {
        _status.value = LocalModelStatus.Failed(
            message = message,
            previousModel = previousModel,
            actualSha256 = actualSha256,
            expectedSha256 = expectedSha256,
        )
        return ModelImportResult.Failure(
            message = message,
            actualSha256 = actualSha256,
            expectedSha256 = expectedSha256,
        )
    }

    private fun deleteQuietly(file: File) {
        if (file.exists()) {
            file.delete()
        }
    }

    private fun shortHash(sha256: String): String =
        if (sha256.length > 16) "${sha256.take(8)}...${sha256.takeLast(8)}" else sha256

    companion object {
        const val MODEL_EXTENSION = ".litertlm"
        const val DEFAULT_SAFETY_MARGIN_BYTES = 64L * 1024L * 1024L
        private const val PROGRESS_EMIT_INTERVAL_BYTES = 512L * 1024L
    }
}

internal fun replaceFileAtomically(sourcePart: File, destination: File) {
    destination.parentFile?.let { parent ->
        if (!parent.exists()) {
            parent.mkdirs()
        }
    }
    try {
        Files.move(
            sourcePart.toPath(),
            destination.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(
            sourcePart.toPath(),
            destination.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }
}
