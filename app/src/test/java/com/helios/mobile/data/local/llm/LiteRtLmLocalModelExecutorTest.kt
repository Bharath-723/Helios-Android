package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.InstalledLocalModel
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.llm.ModelImportResult
import com.helios.mobile.domain.llm.StorageAvailability
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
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
class LiteRtLmLocalModelExecutorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `missing model reports unavailable and loadCpuModel fails safely`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = FakeLocalModelRepository(initialStatus = LocalModelStatus.NotInstalled())
        val factory = FakeSessionFactory()
        val executor = createExecutor(repo, factory, dispatcher)

        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        val result = executor.loadCpuModel()

        assertTrue(result is LocalRuntimeState.LoadFailed)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        assertEquals(0, factory.createCount)
    }

    @Test
    fun `invalid model path fails safely even if repository reports Ready`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val missingFile = File(tempFolder.root, "does-not-exist.litertlm")
        val repo = FakeLocalModelRepository(
            initialStatus = readyStatusFor(missingFile.absolutePath),
            readyPathOverride = missingFile.absolutePath,
        )
        val factory = FakeSessionFactory()
        val executor = createExecutor(repo, factory, dispatcher)

        val loadResult = executor.loadCpuModel()

        assertTrue(loadResult is LocalRuntimeState.LoadFailed)
        assertEquals(0, factory.createCount)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
    }

    @Test
    fun `successful initialization transitions Loading then Ready and prevents duplicate init`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val factory = FakeSessionFactory()
        val executor = createExecutor(repo, factory, dispatcher)

        val observedStates = mutableListOf<LocalRuntimeState>()
        val collectJob = launch(dispatcher) {
            executor.runtimeState.collect { observedStates += it }
        }
        advanceUntilIdle()

        val firstLoad = executor.loadCpuModel()
        val secondLoad = executor.loadCpuModel()
        advanceUntilIdle()

        assertTrue(firstLoad is LocalRuntimeState.Ready)
        assertEquals(firstLoad, secondLoad)
        assertEquals(1, factory.createCount)
        assertTrue(observedStates.any { it is LocalRuntimeState.Loading })
        assertTrue(executor.availability() is ModelAvailability.Available)

        collectJob.cancel()
    }

    @Test
    fun `initialization failure transitions to LoadFailed and keeps executor unavailable`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val factory = FakeSessionFactory(onCreate = { throw IllegalStateException("Corrupt flatbuffer") })
        val executor = createExecutor(repo, factory, dispatcher)

        val state = executor.loadCpuModel()

        assertTrue(state is LocalRuntimeState.LoadFailed)
        assertTrue((state as LocalRuntimeState.LoadFailed).reason.contains("Corrupt flatbuffer"))
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        assertFalse(executor.isModelInUse())
    }

    @Test
    fun `session whose handle reports not alive fails initialization safely and closes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val deadSession = FakeEngineSession(initialAlive = false)
        val factory = FakeSessionFactory(onCreate = { deadSession })
        val executor = createExecutor(repo, factory, dispatcher)

        val state = executor.loadCpuModel()

        assertTrue(state is LocalRuntimeState.LoadFailed)
        assertEquals(1, deadSession.closeCount)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
    }

    @Test
    fun `first message generation succeeds with matching requestId modelId and metrics`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("The capital ", "of France ", "is Paris."))
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)

        assertTrue(executor.loadCpuModel() is LocalRuntimeState.Ready)
        val result = executor.execute(AgentRequest(id = "req-101", rawText = "Capital of France?", createdAt = 1L))

        assertTrue(result is ModelExecutionResult.Success)
        val success = result as ModelExecutionResult.Success
        assertEquals("req-101", success.requestId)
        assertEquals(LocalModelCatalog.GEMMA_3_1B_IT_INT4.modelId, success.modelId)
        assertEquals("The capital of France is Paris.", success.output)
        assertNotNull(executor.lastMetrics.value)
    }

    @Test
    fun `repeated message generation reuses single conversation session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("Answer"))
        val factory = FakeSessionFactory { session }
        val executor = createExecutor(repo, factory, dispatcher)

        executor.loadCpuModel()
        executor.execute(AgentRequest(id = "r1", rawText = "First prompt", createdAt = 1L))
        executor.execute(AgentRequest(id = "r2", rawText = "Follow up", createdAt = 2L))

        assertEquals(1, factory.createCount)
        assertEquals(listOf("First prompt", "Follow up"), session.receivedPrompts)
    }

    @Test
    fun `concurrent generation requests are serialized on shared conversation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val activeConcurrency = AtomicInteger(0)
        val maxConcurrencySeen = AtomicInteger(0)

        val session = FakeEngineSession(
            streamProvider = { prompt ->
                flow {
                    val concurrent = activeConcurrency.incrementAndGet()
                    maxConcurrencySeen.updateAndGet { maxOf(it, concurrent) }
                    try {
                        if (prompt == "first") {
                            firstEntered.complete(Unit)
                            releaseFirst.await()
                        }
                        emit("reply-$prompt")
                    } finally {
                        activeConcurrency.decrementAndGet()
                    }
                }
            }
        )
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)
        executor.loadCpuModel()

        val job1 = async { executor.execute(AgentRequest("id-1", "first", 1L)) }
        firstEntered.await()
        val job2 = async { executor.execute(AgentRequest("id-2", "second", 2L)) }
        advanceUntilIdle()

        assertEquals(listOf("first"), session.receivedPrompts)
        releaseFirst.complete(Unit)

        val res1 = job1.await() as ModelExecutionResult.Success
        val res2 = job2.await() as ModelExecutionResult.Success

        assertEquals("reply-first", res1.output)
        assertEquals("reply-second", res2.output)
        assertEquals(1, maxConcurrencySeen.get())
        assertEquals(listOf("first", "second"), session.receivedPrompts)
    }

    @Test
    fun `token chunks and completion emitted cleanly without duplicate concatenation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("Hello", "", " ", "world!"))
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)
        executor.loadCpuModel()

        val events = mutableListOf<ModelStreamEvent>()
        executor.executeStream(AgentRequest("req-stream", "Hi", 1L)).collect { events += it }

        val chunks = events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text }
        val completions = events.filterIsInstance<ModelStreamEvent.Completed>()
        val failures = events.filterIsInstance<ModelStreamEvent.Failure>()

        assertEquals(listOf("Hello", " ", "world!"), chunks)
        assertEquals(1, completions.size)
        assertEquals(0, failures.size)
        assertEquals("Hello world!", completions.single().result.output)
    }

    @Test
    fun `blank output does not emit Completed event and instead emits Failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("   ", "\n"))
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)
        executor.loadCpuModel()

        val events = mutableListOf<ModelStreamEvent>()
        executor.executeStream(AgentRequest("req-empty", "Hi", 1L)).collect { events += it }

        assertEquals(0, events.count { it is ModelStreamEvent.Completed })
        assertEquals(1, events.count { it is ModelStreamEvent.Failure })
    }

    @Test
    fun `cancellation invokes native cancelProcess and propagates CancellationException`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val entered = CompletableDeferred<Unit>()
        val holdOpen = CompletableDeferred<Unit>()

        val session = FakeEngineSession(
            streamProvider = {
                flow {
                    emit("partial ")
                    entered.complete(Unit)
                    holdOpen.await()
                }
            }
        )
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)
        executor.loadCpuModel()

        var cancellationPropagated = false
        val collectJob = launch(start = CoroutineStart.LAZY) {
            try {
                executor.executeStream(AgentRequest("req-cancel", "Tell a story", 1L)).collect {}
            } catch (cancel: CancellationException) {
                cancellationPropagated = true
                throw cancel
            }
        }
        collectJob.start()
        entered.await()
        collectJob.cancel(CancellationException("User cancelled"))
        collectJob.join()

        assertTrue(cancellationPropagated)
        assertEquals(1, session.cancelProcessCount)
    }

    @Test
    fun `unloadModel waits for active generation termination before closing native session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val generationStarted = CompletableDeferred<Unit>()
        val finishGeneration = CompletableDeferred<Unit>()

        val session = FakeEngineSession(
            streamProvider = {
                flow {
                    generationStarted.complete(Unit)
                    finishGeneration.await()
                    emit("done")
                }
            }
        )
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)
        executor.loadCpuModel()

        val genJob = launch {
            executor.execute(AgentRequest("req-active", "Long run", 1L))
        }
        generationStarted.await()

        val unloadJob = launch {
            executor.unloadModel()
        }
        advanceUntilIdle()

        // Native session MUST NOT close while generation holds generationMutex,
        // yet unloadModel should request native cancelProcess politely.
        assertEquals(1, session.cancelProcessCount)
        assertEquals(0, session.closeCount)

        finishGeneration.complete(Unit)
        genJob.join()
        unloadJob.join()

        assertEquals(1, session.closeCount)
        assertTrue(executor.runtimeState.value is LocalRuntimeState.Unloaded)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
    }

    @Test
    fun `OutOfMemoryError during load and inference is handled without false success`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))

        val oomLoadExecutor = createExecutor(
            repo,
            FakeSessionFactory(onCreate = { throw OutOfMemoryError("No native heap left") }),
            dispatcher,
        )
        val loadState = oomLoadExecutor.loadCpuModel()
        assertTrue(loadState is LocalRuntimeState.LoadFailed)
        assertTrue(oomLoadExecutor.availability() is ModelAvailability.Unavailable)

        val oomSession = FakeEngineSession(
            streamProvider = {
                flow {
                    emit("partial ")
                    throw OutOfMemoryError("KV cache OOM")
                }
            }
        )
        val oomExecExecutor = createExecutor(repo, FakeSessionFactory { oomSession }, dispatcher)
        assertTrue(oomExecExecutor.loadCpuModel() is LocalRuntimeState.Ready)

        val events = mutableListOf<ModelStreamEvent>()
        oomExecExecutor.executeStream(AgentRequest("req-oom", "Big prompt", 1L)).collect { events += it }

        assertEquals(0, events.count { it is ModelStreamEvent.Completed })
        assertEquals(1, events.count { it is ModelStreamEvent.Failure })
        assertEquals(1, oomSession.cancelProcessCount)
    }

    @Test
    fun `unloading resets runtime state availability and telemetry`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("Ready answer"))
        val executor = createExecutor(repo, FakeSessionFactory { session }, dispatcher)

        executor.loadCpuModel()
        executor.execute(AgentRequest("r-1", "Hi", 1L))
        assertTrue(executor.availability() is ModelAvailability.Available)
        assertNotNull(executor.lastMetrics.value)

        executor.unloadModel()

        assertTrue(executor.runtimeState.value is LocalRuntimeState.Unloaded)
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        assertNull(executor.lastMetrics.value)
        assertEquals(1, session.closeCount)
    }

    @Test
    fun `streamed chunk metrics remain distinct from native tokenizer metrics`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val unpopulatedSnapshotSession = FakeEngineSession(
            chunks = listOf("One ", "two ", "three"),
            benchmarkSnapshot = LiteRtBenchmarkSnapshot(
                initTimeMs = null,
                timeToFirstTokenMs = null,
                prefillTokenCount = null,
                decodeTokenCount = null,
                prefillTokensPerSecond = null,
                decodeTokensPerSecond = null,
                totalConversationTokens = null,
            ),
        )
        val executor = createExecutor(repo, FakeSessionFactory { unpopulatedSnapshotSession }, dispatcher)
        executor.loadCpuModel()

        executor.execute(AgentRequest("r-chunks", "Count", 1L))
        val metricsWithoutTokenizer = executor.lastMetrics.value!!

        assertEquals(3, metricsWithoutTokenizer.streamedChunkCount)
        assertNull(metricsWithoutTokenizer.tokenizerDecodeTokens)
        assertNull(metricsWithoutTokenizer.tokenizerDecodeTokensPerSecond)
    }

    @Test
    fun `gpu initialization success uses gpu backend, separate cache dir, and reports availability`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val factory = FakeSessionFactory()
        val executor = createExecutor(repo, factory, dispatcher)

        assertTrue(executor.availability() is ModelAvailability.Unavailable)

        val state = executor.loadGpuModelExperimental()
        advanceUntilIdle()

        assertTrue(state is LocalRuntimeState.Ready)
        val ready = state as LocalRuntimeState.Ready
        assertEquals(LocalExecutionBackend.GPU, ready.backend)
        assertEquals("GPU (Experimental)", ready.backendName)
        assertEquals(1, factory.createCount)
        assertEquals(LocalExecutionBackend.GPU, factory.requestedConfigs.single().backend)
        assertTrue(factory.requestedConfigs.single().cacheDir?.endsWith("gpu") == true)
        assertTrue(executor.availability() is ModelAvailability.Available)
        assertTrue(executor.isModelInUse())
    }

    @Test
    fun `gpu initialization failure marks LoadFailed without implicit cpu fallback and preserves model`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        var gpuPartialClosed = false
        val factory = FakeSessionFactory(
            onCreate = { config ->
                if (config.backend == LocalExecutionBackend.GPU) {
                    throw IllegalStateException("OpenCL device init error")
                }
                FakeEngineSession()
            }
        )
        val executor = createExecutor(repo, factory, dispatcher)

        val gpuState = executor.loadGpuModelExperimental()

        assertTrue(gpuState is LocalRuntimeState.LoadFailed)
        val failed = gpuState as LocalRuntimeState.LoadFailed
        assertEquals(LocalExecutionBackend.GPU, failed.backend)
        assertTrue(failed.reason.contains("OpenCL device init error"))
        // Must NOT silently retry CPU.
        assertEquals(listOf(LocalExecutionBackend.GPU), factory.requestedConfigs.map { it.backend })
        assertTrue(executor.availability() is ModelAvailability.Unavailable)
        assertFalse(executor.isModelInUse())
        assertTrue(modelFile.exists())

        // Also verify uninitialized GPU session returning isAlive()=false cleans up and stays failed without CPU fallback.
        val deadSession = FakeEngineSession(initialAlive = false)
        val deadFactory = FakeSessionFactory(onCreate = { deadSession })
        val deadExecutor = createExecutor(repo, deadFactory, dispatcher)
        val deadState = deadExecutor.loadGpuModelExperimental()
        assertTrue(deadState is LocalRuntimeState.LoadFailed)
        assertEquals(1, deadSession.closeCount)
        assertEquals(listOf(LocalExecutionBackend.GPU), deadFactory.requestedConfigs.map { it.backend })
        assertFalse(gpuPartialClosed)

        // Explicit CPU selection succeeds afterward.
        val recoveredState = executor.loadCpuModel()
        assertTrue(recoveredState is LocalRuntimeState.Ready)
        assertEquals(LocalExecutionBackend.CPU, (recoveredState as LocalRuntimeState.Ready).backend)
        assertEquals(listOf(LocalExecutionBackend.GPU, LocalExecutionBackend.CPU), factory.requestedConfigs.map { it.backend })
    }

    @Test
    fun `gpu generation success emits token chunks, one completion, and gpu metrics`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val session = FakeEngineSession(chunks = listOf("Paris ", "is ", "the capital."))
        val factory = FakeSessionFactory(onCreate = { session })
        val executor = createExecutor(repo, factory, dispatcher)

        assertTrue(executor.loadGpuModelExperimental() is LocalRuntimeState.Ready)

        val events = mutableListOf<ModelStreamEvent>()
        executor.executeStream(AgentRequest("req-gpu-1", "What is the capital of France?", 10L)).collect {
            events += it
        }

        val chunks = events.filterIsInstance<ModelStreamEvent.TokenChunk>().map { it.text }
        assertEquals(listOf("Paris ", "is ", "the capital."), chunks)
        val completions = events.filterIsInstance<ModelStreamEvent.Completed>()
        assertEquals(1, completions.size)
        assertEquals("Paris is the capital.", (completions.single().result as ModelExecutionResult.Success).output)
        assertEquals(LocalExecutionBackend.GPU, executor.lastMetrics.value?.backend)
    }

    @Test
    fun `gpu cancellation propagates CancellationException, preserves Ready state, and recovers next prompt`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))
        val firstChunkStarted = CompletableDeferred<Unit>()
        var turn = 0
        val session = FakeEngineSession(
            streamProvider = {
                turn++
                if (turn == 1) {
                    flow {
                        emit("partial gpu ")
                        firstChunkStarted.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                } else {
                    flow { emit("clean follow-up") }
                }
            }
        )
        val executor = createExecutor(repo, FakeSessionFactory(onCreate = { session }), dispatcher)
        assertTrue(executor.loadGpuModelExperimental() is LocalRuntimeState.Ready)

        var caughtCancel = false
        val job = launch(dispatcher) {
            try {
                executor.executeStream(AgentRequest("req-gpu-cancel", "Stream long text", 1L)).collect {}
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        firstChunkStarted.await()
        job.cancel()
        advanceUntilIdle()

        assertTrue(caughtCancel)
        assertEquals(1, session.cancelProcessCount)
        assertTrue(executor.runtimeState.value is LocalRuntimeState.Ready)

        val nextResult = executor.execute(AgentRequest("req-gpu-next", "Follow up", 2L))
        assertTrue(nextResult is ModelExecutionResult.Success)
        assertEquals("clean follow-up", (nextResult as ModelExecutionResult.Success).output)
    }

    @Test
    fun `gpu fatal failure cleans up without cpu fallback while recoverable request error keeps healthy engine`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))

        // Recoverable prompt error where session stays alive must preserve Ready(GPU).
        val healthySession = FakeEngineSession(
            streamProvider = { prompt ->
                if (prompt == "bad prompt") {
                    flow { throw IllegalStateException("Context length exceeded") }
                } else {
                    flow { emit("ok") }
                }
            }
        )
        val healthyFactory = FakeSessionFactory(onCreate = { healthySession })
        val healthyExecutor = createExecutor(repo, healthyFactory, dispatcher)
        assertTrue(healthyExecutor.loadGpuModelExperimental() is LocalRuntimeState.Ready)

        val recoverable = healthyExecutor.execute(AgentRequest("req-rec", "bad prompt", 1L))
        assertTrue(recoverable is ModelExecutionResult.Failure)
        assertTrue(healthyExecutor.runtimeState.value is LocalRuntimeState.Ready)
        assertEquals(0, healthySession.closeCount)
        assertEquals("ok", (healthyExecutor.execute(AgentRequest("req-ok", "good", 2L)) as ModelExecutionResult.Success).output)

        // Fatal native OutOfMemoryError on GPU marks LoadFailed(GPU), closes session, and never invokes CPU.
        val oomSession = FakeEngineSession(
            streamProvider = { flow { throw OutOfMemoryError("Adreno allocation OOM") } }
        )
        val oomFactory = FakeSessionFactory(onCreate = { oomSession })
        val oomExecutor = createExecutor(repo, oomFactory, dispatcher)
        assertTrue(oomExecutor.loadGpuModelExperimental() is LocalRuntimeState.Ready)

        val fatalResult = oomExecutor.execute(AgentRequest("req-oom", "Run heavy prompt", 3L))
        assertTrue(fatalResult is ModelExecutionResult.Failure)
        assertEquals(1, oomSession.closeCount)
        val state = oomExecutor.runtimeState.value
        assertTrue(state is LocalRuntimeState.LoadFailed)
        assertEquals(LocalExecutionBackend.GPU, (state as LocalRuntimeState.LoadFailed).backend)
        assertEquals(listOf(LocalExecutionBackend.GPU), oomFactory.requestedConfigs.map { it.backend })

        // Fatal native OpenCL invocation failure while session still reports isAlive()=true must ALSO
        // close the GPU runtime, report LoadFailed(GPU) without CPU fallback, and allow CPU recovery.
        val openClDeadSession = FakeEngineSession(
            streamProvider = {
                flow {
                    throw RuntimeException(
                        "INTERNAL: ERROR: Failed to clEnqueueNDRangeKernel - Invalid work group size"
                    )
                }
            }
        )
        val recoveryCpuSession = FakeEngineSession(chunks = listOf("CPU recovered cleanly"))
        val recoveryFactory = FakeSessionFactory(
            onCreate = { cfg ->
                if (cfg.backend == LocalExecutionBackend.GPU) openClDeadSession else recoveryCpuSession
            }
        )
        val gpuFailExecutor = createExecutor(repo, recoveryFactory, dispatcher)
        assertTrue(gpuFailExecutor.loadGpuModelExperimental() is LocalRuntimeState.Ready)

        val openClResult = gpuFailExecutor.execute(AgentRequest("req-opencl", "What is the capital of France?", 4L))
        assertTrue(openClResult is ModelExecutionResult.Failure)
        assertEquals(1, openClDeadSession.closeCount)
        val failedGpuState = gpuFailExecutor.runtimeState.value as LocalRuntimeState.LoadFailed
        assertEquals(LocalExecutionBackend.GPU, failedGpuState.backend)
        assertTrue(gpuFailExecutor.availability() is ModelAvailability.Unavailable)
        assertEquals(listOf(LocalExecutionBackend.GPU), recoveryFactory.requestedConfigs.map { it.backend })

        val explicitCpu = gpuFailExecutor.loadCpuModel()
        assertTrue(explicitCpu is LocalRuntimeState.Ready)
        assertEquals(
            "CPU recovered cleanly",
            (gpuFailExecutor.execute(AgentRequest("req-cpu", "Retry explicitly", 5L)) as ModelExecutionResult.Success).output
        )
    }

    @Test
    fun `switching between cpu and gpu during active generation enforces single engine isolation and clean close order`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val modelFile = createValidModelFile()
        val repo = FakeLocalModelRepository(initialStatus = readyStatusFor(modelFile.absolutePath))

        val events = mutableListOf<String>()
        val cpuGenStarted = CompletableDeferred<Unit>()
        val cpuCancelGate = CompletableDeferred<Unit>()
        val gpuGenStarted = CompletableDeferred<Unit>()
        val gpuCancelGate = CompletableDeferred<Unit>()

        lateinit var cpuSession: FakeEngineSession
        lateinit var gpuSession: FakeEngineSession
        lateinit var recoveredCpuSession: FakeEngineSession

        var cpuCount = 0
        val factory = FakeSessionFactory(
            onCreate = { config ->
                events += "create_${config.backend.name}"
                when (config.backend) {
                    LocalExecutionBackend.CPU -> {
                        cpuCount++
                        if (cpuCount == 1) {
                            cpuSession = FakeEngineSession(
                                streamProvider = {
                                    flow {
                                        emit("cpu-chunk ")
                                        cpuGenStarted.complete(Unit)
                                        cpuCancelGate.await()
                                        throw CancellationException("aborted by switch")
                                    }
                                },
                                onCancel = {
                                    events += "cancel_CPU"
                                    cpuCancelGate.complete(Unit)
                                },
                                onClose = { events += "close_CPU" },
                            )
                            cpuSession
                        } else {
                            recoveredCpuSession = FakeEngineSession(
                                chunks = listOf("cpu-back"),
                                onClose = { events += "close_CPU2" },
                            )
                            recoveredCpuSession
                        }
                    }

                    LocalExecutionBackend.GPU -> {
                        gpuSession = FakeEngineSession(
                            streamProvider = {
                                flow {
                                    emit("gpu-chunk ")
                                    gpuGenStarted.complete(Unit)
                                    gpuCancelGate.await()
                                    throw CancellationException("aborted by switch")
                                }
                            },
                            onCancel = {
                                events += "cancel_GPU"
                                gpuCancelGate.complete(Unit)
                            },
                            onClose = { events += "close_GPU" },
                        )
                        gpuSession
                    }
                }
            }
        )

        val executor = createExecutor(repo, factory, dispatcher)
        assertTrue(executor.loadCpuModel() is LocalRuntimeState.Ready)

        // Start active CPU generation.
        val cpuExecDeferred = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            executor.execute(AgentRequest("req-cpu-active", "Active CPU prompt", 1L))
        }
        cpuGenStarted.await()

        // Switch CPU -> GPU while CPU generation is mid-stream.
        val switchToGpu = async(dispatcher) { executor.loadGpuModelExperimental() }
        advanceUntilIdle()
        val gpuReady = switchToGpu.await()
        assertTrue(gpuReady is LocalRuntimeState.Ready)
        assertEquals(LocalExecutionBackend.GPU, (gpuReady as LocalRuntimeState.Ready).backend)
        // New inference blocked while switching; active CPU cancelled and closed strictly before GPU creation.
        val cancelIdx = events.indexOf("cancel_CPU")
        val closeCpuIdx = events.indexOf("close_CPU")
        val createGpuIdx = events.indexOf("create_GPU")
        assertTrue(cancelIdx in 0 until closeCpuIdx)
        assertTrue(closeCpuIdx in 0 until createGpuIdx)

        // Now start active GPU generation and switch GPU -> CPU mid-stream.
        val gpuExecDeferred = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            executor.execute(AgentRequest("req-gpu-active", "Active GPU prompt", 2L))
        }
        gpuGenStarted.await()

        val switchToCpu = async(dispatcher) { executor.loadCpuModel() }
        advanceUntilIdle()
        val cpuRecovered = switchToCpu.await()
        assertTrue(cpuRecovered is LocalRuntimeState.Ready)
        assertEquals(LocalExecutionBackend.CPU, (cpuRecovered as LocalRuntimeState.Ready).backend)

        val cancelGpuIdx = events.indexOf("cancel_GPU")
        val closeGpuIdx = events.indexOf("close_GPU")
        val createCpu2Idx = events.lastIndexOf("create_CPU")
        assertTrue(cancelGpuIdx in 0 until closeGpuIdx)
        assertTrue(closeGpuIdx in 0 until createCpu2Idx)

        assertTrue(cpuExecDeferred.isCompleted)
        assertTrue(gpuExecDeferred.isCompleted)

        // Separate backend cache directories confirmed.
        assertEquals(
            listOf(
                File(tempFolder.root, "cpu").absolutePath,
                File(tempFolder.root, "gpu").absolutePath,
                File(tempFolder.root, "cpu").absolutePath,
            ),
            factory.requestedConfigs.map { it.cacheDir },
        )

        executor.unloadModel()
        assertEquals(1, recoveredCpuSession.closeCount)
        assertTrue(executor.runtimeState.value is LocalRuntimeState.Unloaded)
    }

    private fun createValidModelFile(): File =
        tempFolder.newFile("gemma3-1b-it-int4.litertlm").apply {
            writeBytes("fake-verified-model-bytes".toByteArray())
        }

    private fun readyStatusFor(path: String): LocalModelStatus.Ready =
        LocalModelStatus.Ready(
            InstalledLocalModel(
                spec = LocalModelCatalog.GEMMA_3_1B_IT_INT4,
                filePath = path,
                fileSizeBytes = 25L,
                sha256 = "a".repeat(64),
                expectedSha256 = "a".repeat(64),
                checksumStatus = ChecksumStatus.MATCHED_EXPECTED,
                importedAtMillis = 123L,
            )
        )

    private fun createExecutor(
        repo: LocalModelRepository,
        factory: LiteRtEngineSessionFactory,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): LiteRtLmLocalModelExecutor = LiteRtLmLocalModelExecutor(
        modelRepository = repo,
        sessionFactory = factory,
        cacheDirForBackendProvider = { backend ->
            File(tempFolder.root, backend.name.lowercase()).absolutePath
        },
        ioDispatcher = dispatcher,
    )

    private class FakeSessionFactory(
        private val onCreate: (LiteRtSessionConfig) -> LiteRtEngineSession = { FakeEngineSession() },
    ) : LiteRtEngineSessionFactory {
        var createCount = 0
            private set
        val requestedConfigs = mutableListOf<LiteRtSessionConfig>()

        override fun createSession(config: LiteRtSessionConfig): LiteRtEngineSession {
            createCount++
            requestedConfigs += config
            return onCreate(config)
        }
    }

    private class FakeEngineSession(
        initialAlive: Boolean = true,
        private val chunks: List<String> = emptyList(),
        private val streamProvider: ((String) -> Flow<String>)? = null,
        private val onCancel: () -> Unit = {},
        private val onClose: () -> Unit = {},
        private val benchmarkSnapshot: LiteRtBenchmarkSnapshot = LiteRtBenchmarkSnapshot(
            initTimeMs = 120L,
            timeToFirstTokenMs = 45L,
            prefillTokenCount = 12,
            decodeTokenCount = 6,
            prefillTokensPerSecond = 80.0,
            decodeTokensPerSecond = 15.5,
            totalConversationTokens = 18,
        ),
    ) : LiteRtEngineSession {
        private var alive = initialAlive
        val receivedPrompts = mutableListOf<String>()
        var cancelProcessCount = 0
            private set
        var closeCount = 0
            private set

        override fun isAlive(): Boolean = alive

        override fun sendMessageStream(prompt: String): Flow<String> {
            receivedPrompts += prompt
            return streamProvider?.invoke(prompt) ?: flow {
                chunks.forEach { emit(it) }
            }
        }

        override fun cancelProcess() {
            if (!alive) return
            cancelProcessCount++
            onCancel()
        }

        override fun readBenchmarkSnapshot(): LiteRtBenchmarkSnapshot = benchmarkSnapshot

        override fun close() {
            closeCount++
            alive = false
            onClose()
        }
    }

    private class FakeLocalModelRepository(
        initialStatus: LocalModelStatus,
        private val readyPathOverride: String? = null,
    ) : LocalModelRepository {
        override val spec: LocalModelSpec = LocalModelCatalog.GEMMA_3_1B_IT_INT4
        private val _status = MutableStateFlow(initialStatus)
        override val status: StateFlow<LocalModelStatus> = _status.asStateFlow()

        override suspend fun refreshStatus() = Unit

        override fun getStorageAvailability(requiredBytes: Long): StorageAvailability =
            StorageAvailability(1_000_000_000L, 2_000_000_000L, requiredBytes, true)

        override suspend fun importFromUri(uriString: String, expectedSha256: String?): ModelImportResult =
            ModelImportResult.Cancelled

        override suspend fun verifyInstalledModel(expectedSha256: String?): ModelImportResult =
            ModelImportResult.Cancelled

        override suspend fun removeInstalledModel(): Boolean = true

        override suspend fun clearFailure() = Unit

        override fun getInstalledModelPathIfReady(): String? =
            readyPathOverride ?: (_status.value as? LocalModelStatus.Ready)?.model?.filePath
    }
}
