package com.helios.mobile.data.local.llm

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.ModelImportResult
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileLocalModelRepositoryInstrumentedTest {

    private lateinit var testModelsDir: File
    private lateinit var sourceFile: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        testModelsDir = File(context.cacheDir, "instrumented_model_repo_test").apply {
            deleteRecursively()
            mkdirs()
        }
        sourceFile = File(context.cacheDir, "test_gemma3_sample.litertlm")
    }

    @After
    fun tearDown() {
        testModelsDir.deleteRecursively()
        if (sourceFile.exists()) {
            sourceFile.delete()
        }
    }

    @Test
    fun importsVerifiesAndPersistsModelInAndroidPrivateStorage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val payload = "android-instrumented-litertlm-payload-12345".toByteArray()
        sourceFile.writeBytes(payload)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val repository = FileLocalModelRepository(
            modelsDir = testModelsDir,
            sourceOpener = ContentResolverModelSourceOpener(context),
            storageChecker = StatFsStorageSpaceChecker(),
            safetyMarginBytes = 1024L,
        )

        val storage = repository.getStorageAvailability(payload.size.toLong())
        assertTrue(storage.availableBytes > 0L)
        assertTrue(storage.hasSufficientSpace)

        val result = repository.importFromUri(
            uriString = Uri.fromFile(sourceFile).toString(),
            expectedSha256 = expectedSha,
        )

        assertTrue(result is ModelImportResult.Success)
        val model = (result as ModelImportResult.Success).model
        assertEquals(ChecksumStatus.MATCHED_EXPECTED, model.checksumStatus)
        assertEquals(expectedSha, model.sha256)
        assertNotNull(repository.getInstalledModelPathIfReady())

        // Re-verify using real disk file and StatFs on device.
        val verify = repository.verifyInstalledModel(expectedSha256 = expectedSha)
        assertTrue(verify is ModelImportResult.Success)
        assertTrue(repository.status.value is LocalModelStatus.Ready)

        // Cleanup leaves no leftover weights.
        assertTrue(repository.removeInstalledModel())
        assertFalse(File(model.filePath).exists())
        assertNull(repository.getInstalledModelPathIfReady())
    }
}
