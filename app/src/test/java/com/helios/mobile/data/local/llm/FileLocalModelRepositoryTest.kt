package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.ModelImportResult
import com.helios.mobile.domain.llm.StorageAvailability
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FileLocalModelRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()

    @Test
    fun `refreshStatus cleans stale staging files and reports NotInstalled when directory is empty`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val stalePart = File(modelsDir, "${LocalModelCatalog.GEMMA_3_1B_IT_INT4.fileName}.part")
        stalePart.writeText("partial leftover")

        val repository = createRepository(modelsDir = modelsDir)

        repository.refreshStatus()

        assertFalse(stalePart.exists())
        assertTrue(repository.status.value is LocalModelStatus.NotInstalled)
        assertNull(repository.getInstalledModelPathIfReady())
    }

    @Test
    fun `importFromUri rejects non-litertlm extension before copying`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "notes.txt",
                    sizeBytes = 64L,
                    inputStream = ByteArrayInputStream("not a model".toByteArray()),
                )
            },
        )

        val result = repository.importFromUri("content://picker/1")

        assertTrue(result is ModelImportResult.Failure)
        assertTrue((result as ModelImportResult.Failure).message.contains(".litertlm"))
        assertTrue(repository.status.value is LocalModelStatus.Failed)
    }

    @Test
    fun `importFromUri rejects insufficient storage before copying`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = ByteArray(1_024) { 7 }
        val repository = createRepository(
            modelsDir = modelsDir,
            availableBytes = 100L,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
        )

        val result = repository.importFromUri("content://picker/2")

        assertTrue(result is ModelImportResult.Failure)
        assertTrue((result as ModelImportResult.Failure).message.contains("Insufficient internal storage"))
        assertNull(repository.getInstalledModelPathIfReady())
    }

    @Test
    fun `importFromUri rejects empty model source`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = 0L,
                    inputStream = ByteArrayInputStream(ByteArray(0)),
                )
            },
        )

        val result = repository.importFromUri("content://picker/empty")

        assertTrue(result is ModelImportResult.Failure)
        assertTrue((result as ModelImportResult.Failure).message.contains("empty"))
    }

    @Test
    fun `importFromUri succeeds with matching SHA-256 and persists metadata atomically`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = "simulated-gemma3-litertlm-binary-payload".toByteArray()
        val expectedHash = sha256Hex(payload)

        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
        )

        val result = repository.importFromUri(
            uriString = "content://picker/good",
            expectedSha256 = expectedHash.uppercase(),
        )

        assertTrue(result is ModelImportResult.Success)
        val installed = (result as ModelImportResult.Success).model
        assertEquals(ChecksumStatus.MATCHED_EXPECTED, installed.checksumStatus)
        assertEquals(expectedHash, installed.sha256)
        assertEquals(expectedHash, installed.expectedSha256)
        assertEquals(payload.size.toLong(), installed.fileSizeBytes)
        assertNotNull(repository.getInstalledModelPathIfReady())
        assertFalse(File(modelsDir, "${LocalModelCatalog.GEMMA_3_1B_IT_INT4.fileName}.part").exists())

        // Re-instantiating repository simulates cold startup verification on existing files.
        val reloaded = createRepository(modelsDir = modelsDir)
        reloaded.refreshStatus()
        assertTrue(reloaded.status.value is LocalModelStatus.Ready)
    }

    @Test
    fun `importFromUri fails on SHA-256 mismatch, deletes staging file, and preserves previous model`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val goodPayload = "valid-model-v1".toByteArray()
        val goodHash = sha256Hex(goodPayload)
        var nextSource = OpenedModelSource(
            displayName = "gemma3-1b-it-int4.litertlm",
            sizeBytes = goodPayload.size.toLong(),
            inputStream = ByteArrayInputStream(goodPayload),
        )

        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = { nextSource },
        )

        assertTrue(repository.importFromUri("content://picker/v1", goodHash) is ModelImportResult.Success)

        val badPayload = "corrupted-download-bytes".toByteArray()
        nextSource = OpenedModelSource(
            displayName = "gemma3-1b-it-int4.litertlm",
            sizeBytes = badPayload.size.toLong(),
            inputStream = ByteArrayInputStream(badPayload),
        )

        val badResult = repository.importFromUri("content://picker/v2", goodHash)

        assertTrue(badResult is ModelImportResult.Failure)
        val failure = badResult as ModelImportResult.Failure
        assertEquals(goodHash, failure.expectedSha256)
        assertEquals(sha256Hex(badPayload), failure.actualSha256)
        assertFalse(File(modelsDir, "${LocalModelCatalog.GEMMA_3_1B_IT_INT4.fileName}.part").exists())

        // Previous intact file remains untouched on disk; dismissing failure restores Ready.
        repository.clearFailure()
        val restored = repository.status.value as LocalModelStatus.Ready
        assertEquals(goodHash, restored.model.sha256)
    }

    @Test
    fun `unpinned import records SHA-256 then upgrades to verified when expected hash is verified later`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = "unpinned-model-payload".toByteArray()
        val actualHash = sha256Hex(payload)

        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
        )

        val importResult = repository.importFromUri("content://picker/unpinned", expectedSha256 = null)
        assertTrue(importResult is ModelImportResult.Success)
        assertEquals(ChecksumStatus.RECORDED_UNPINNED, (importResult as ModelImportResult.Success).model.checksumStatus)

        val verifyResult = repository.verifyInstalledModel(expectedSha256 = actualHash)
        assertTrue(verifyResult is ModelImportResult.Success)
        assertEquals(ChecksumStatus.MATCHED_EXPECTED, (verifyResult as ModelImportResult.Success).model.checksumStatus)
    }

    @Test
    fun `refreshStatus detects post-install disk corruption`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = "original-clean-weights".toByteArray()
        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
        )

        assertTrue(repository.importFromUri("content://picker/ok") is ModelImportResult.Success)

        val installedFile = File(repository.getInstalledModelPathIfReady()!!)
        installedFile.writeBytes("tampered-clean-weights".toByteArray())

        repository.refreshStatus()

        assertTrue(repository.status.value is LocalModelStatus.Failed)
        assertNull(repository.getInstalledModelPathIfReady())
    }

    @Test
    fun `cancellation during import cleans staging file and keeps state consistent`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        lateinit var importJob: kotlinx.coroutines.Job
        var cancelledThrown = false

        val cancellingStream = object : InputStream() {
            var count = 0
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                count++
                if (count >= 2) {
                    importJob.cancel(CancellationException("User cancelled"))
                }
                b[off] = 1
                return 1
            }
        }

        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = 1_000_000L,
                    inputStream = cancellingStream,
                )
            },
        )

        importJob = launch(start = CoroutineStart.LAZY) {
            try {
                repository.importFromUri("content://picker/slow")
            } catch (cancel: CancellationException) {
                cancelledThrown = true
                throw cancel
            }
        }
        importJob.start()
        importJob.join()

        assertTrue(cancelledThrown)
        assertFalse(File(modelsDir, "${LocalModelCatalog.GEMMA_3_1B_IT_INT4.fileName}.part").exists())
        assertTrue(repository.status.value is LocalModelStatus.NotInstalled)
    }

    @Test
    fun `removeInstalledModel deletes weights and metadata`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = "weights-to-delete".toByteArray()
        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
        )

        repository.importFromUri("content://picker/delete")
        assertNotNull(repository.getInstalledModelPathIfReady())

        val removed = repository.removeInstalledModel()

        assertTrue(removed)
        assertTrue(repository.status.value is LocalModelStatus.NotInstalled)
        assertNull(repository.getInstalledModelPathIfReady())
        assertEquals(0, modelsDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `import and remove fail safely when runtime holds model in use`() = runTest(testDispatcher) {
        val modelsDir = tempFolder.newFolder("models")
        val payload = "loaded-weights".toByteArray()
        var modelLoaded = false
        val repository = createRepository(
            modelsDir = modelsDir,
            sourceProvider = {
                OpenedModelSource(
                    displayName = "gemma3-1b-it-int4.litertlm",
                    sizeBytes = payload.size.toLong(),
                    inputStream = ByteArrayInputStream(payload),
                )
            },
            isModelInUse = { modelLoaded },
        )

        assertTrue(repository.importFromUri("content://picker/ok") is ModelImportResult.Success)
        modelLoaded = true

        assertFalse(repository.removeInstalledModel())
        assertNotNull(repository.status.value)
        assertTrue(File(modelsDir, LocalModelCatalog.GEMMA_3_1B_IT_INT4.fileName).exists())

        val replaceResult = repository.importFromUri("content://picker/replace")
        assertTrue(replaceResult is ModelImportResult.Failure)
        assertTrue((replaceResult as ModelImportResult.Failure).message.contains("Unload"))
    }

    private fun createRepository(
        modelsDir: File,
        availableBytes: Long = 2_000_000_000L,
        sourceProvider: (String) -> OpenedModelSource? = { null },
        isModelInUse: () -> Boolean = { false },
    ): FileLocalModelRepository {
        val opener = object : ModelSourceOpener {
            override fun openSource(uriString: String): OpenedModelSource? = sourceProvider(uriString)
        }
        val checker = object : StorageSpaceChecker {
            override fun checkSpace(directory: File, requiredBytes: Long): StorageAvailability {
                return StorageAvailability(
                    availableBytes = availableBytes,
                    totalBytes = 10_000_000_000L,
                    requiredBytes = requiredBytes,
                    hasSufficientSpace = availableBytes >= requiredBytes,
                )
            }
        }
        return FileLocalModelRepository(
            modelsDir = modelsDir,
            sourceOpener = opener,
            storageChecker = checker,
            safetyMarginBytes = 128L,
            ioDispatcher = testDispatcher,
            clock = { 1_700_000_000_000L },
            isModelInUse = isModelInUse,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
