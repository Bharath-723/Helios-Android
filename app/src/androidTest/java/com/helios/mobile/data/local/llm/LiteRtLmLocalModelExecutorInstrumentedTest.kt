package com.helios.mobile.data.local.llm

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.llm.LocalRuntimeState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiteRtLmLocalModelExecutorInstrumentedTest {

    private lateinit var testModelsDir: File
    private lateinit var testCacheDir: File
    private lateinit var invalidSourceFile: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        testModelsDir = File(context.cacheDir, "instrumented_executor_models").apply {
            deleteRecursively()
            mkdirs()
        }
        testCacheDir = File(context.cacheDir, "instrumented_executor_cache").apply {
            deleteRecursively()
            mkdirs()
        }
        invalidSourceFile = File(context.cacheDir, "invalid_stub_gemma.litertlm")
    }

    @After
    fun tearDown() {
        testModelsDir.deleteRecursively()
        testCacheDir.deleteRecursively()
        if (invalidSourceFile.exists()) {
            invalidSourceFile.delete()
        }
    }

    @Test
    fun noModelInstalledReportsUnavailableAndFailsLoadCleanly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = FileLocalModelRepository(
            modelsDir = testModelsDir,
            sourceOpener = ContentResolverModelSourceOpener(context),
            storageChecker = StatFsStorageSpaceChecker(),
            safetyMarginBytes = 1024L,
        )
        repository.refreshStatus()

        val executor = LiteRtLmLocalModelExecutor(
            modelRepository = repository,
            sessionFactory = DefaultLiteRtEngineSessionFactory(),
            cacheDirProvider = { testCacheDir.absolutePath },
        )

        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        val loadState = executor.loadCpuModel()
        assertTrue(loadState is LocalRuntimeState.LoadFailed)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        executor.unloadModel()
        assertTrue(executor.runtimeState.value is LocalRuntimeState.Unloaded)
    }

    @Test
    fun invalidModelFileFailsNativeEngineInitSafelyAndLeavesRuntimeClean() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        invalidSourceFile.writeBytes("not-a-valid-litertlm-flatbuffer".toByteArray())

        lateinit var executor: LiteRtLmLocalModelExecutor
        val repository = FileLocalModelRepository(
            modelsDir = testModelsDir,
            sourceOpener = ContentResolverModelSourceOpener(context),
            storageChecker = StatFsStorageSpaceChecker(),
            safetyMarginBytes = 1024L,
            isModelInUse = { executor.isModelInUse() },
        )
        executor = LiteRtLmLocalModelExecutor(
            modelRepository = repository,
            sessionFactory = DefaultLiteRtEngineSessionFactory(),
            cacheDirProvider = { testCacheDir.absolutePath },
        )

        repository.importFromUri(Uri.fromFile(invalidSourceFile).toString())

        // Runtime must remain unavailable before explicit CPU initialization.
        assertTrue(executor.availability() is ModelAvailability.Unavailable)

        // Native JNI liblitertlm_jni.so attempts to load the invalid file and must fail safely.
        val loadState = executor.loadCpuModel()
        assertTrue(loadState is LocalRuntimeState.LoadFailed)
        assertFalse(executor.isModelInUse())
        assertTrue(executor.availability() is ModelAvailability.Unavailable)

        val execResult = executor.execute(AgentRequest(id = "req-1", rawText = "Hello", createdAt = 1L))
        assertTrue(execResult is ModelExecutionResult.Failure)

        // Cleanup & idempotent double unload succeed even after failed load.
        executor.unloadModel()
        executor.unloadModel()
        assertTrue(executor.runtimeState.value is LocalRuntimeState.Unloaded)
        assertTrue(repository.removeInstalledModel())
    }
}
