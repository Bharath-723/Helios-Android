package com.helios.mobile.data.local.llm

import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalInferenceMetrics
import com.helios.mobile.domain.llm.LocalModelCatalog
import com.helios.mobile.domain.llm.LocalModelRepository
import com.helios.mobile.domain.llm.LocalModelSpec
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeController
import com.helios.mobile.domain.llm.LocalRuntimeState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * [LocalModelExecutor] backed by LiteRT-LM Android 0.16.1 via [LiteRtEngineSessionFactory].
 *
 * Supports explicit default [LocalExecutionBackend.CPU] and experimental [LocalExecutionBackend.GPU]
 * runtime evaluation under strict single-engine isolation:
 * - Only one `Engine` may be loaded at any instant. Switching backends cancels active inference,
 *   awaits termination under `generationMutex`, and closes `Conversation` before `Engine` first.
 * - Lock acquisition order is always `lifecycleMutex` -> `generationMutex` (or `generationMutex` alone)
 *   to guarantee deadlock freedom.
 * - Never silently falls back from `GPU` to `CPU` on initialization or generation failure.
 */
class LiteRtLmLocalModelExecutor(
    private val modelRepository: LocalModelRepository,
    private val sessionFactory: LiteRtEngineSessionFactory,
    private val cacheDirProvider: () -> String? = { null },
    private val cacheDirForBackendProvider: ((LocalExecutionBackend) -> String?)? = null,
    private val spec: LocalModelSpec = LocalModelCatalog.GEMMA_3_1B_IT_INT4,
    private val maxNumTokens: Int? = null,
    private val cpuThreads: Int? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val telemetryLogger: (String) -> Unit = {},
) : LocalModelExecutor, LocalRuntimeController, AutoCloseable {

    private val lifecycleMutex = Mutex()
    private val generationMutex = Mutex()
    private val unloading = AtomicBoolean(false)
    private val switchingBackend = AtomicBoolean(false)

    @Volatile
    private var activeSession: LiteRtEngineSession? = null

    @Volatile
    private var activeBackend: LocalExecutionBackend? = null

    @Volatile
    private var activeInitDurationMs: Long = 0L

    private val _runtimeState = MutableStateFlow<LocalRuntimeState>(LocalRuntimeState.Unloaded)
    override val runtimeState: StateFlow<LocalRuntimeState> = _runtimeState.asStateFlow()

    private val _lastMetrics = MutableStateFlow<LocalInferenceMetrics?>(null)
    override val lastMetrics: StateFlow<LocalInferenceMetrics?> = _lastMetrics.asStateFlow()

    override fun isModelInUse(): Boolean {
        val state = _runtimeState.value
        return unloading.get() ||
            switchingBackend.get() ||
            state is LocalRuntimeState.Loading ||
            state is LocalRuntimeState.Ready ||
            activeSession?.isAlive() == true
    }

    override fun availability(): ModelAvailability {
        val installedPath = modelRepository.getInstalledModelPathIfReady()
            ?: return ModelAvailability.Unavailable(
                "No verified local model is installed in private app storage."
            )

        if (unloading.get()) {
            return ModelAvailability.Unavailable("Local model runtime is unloading.")
        }

        if (switchingBackend.get()) {
            return ModelAvailability.Unavailable("Local runtime backend switch is in progress.")
        }

        return when (val state = _runtimeState.value) {
            LocalRuntimeState.Unloaded -> ModelAvailability.Unavailable(
                "Local model is installed but not loaded. Open Local Model Storage to load CPU or experimental GPU."
            )

            is LocalRuntimeState.Loading -> ModelAvailability.Unavailable(
                "Local ${state.backend.displayName} model '${state.modelId}' is currently loading."
            )

            is LocalRuntimeState.LoadFailed -> ModelAvailability.Unavailable(
                "Local ${state.backend?.displayName ?: "model"} failed to load: ${state.reason}"
            )

            is LocalRuntimeState.Ready -> {
                val session = activeSession
                val file = File(installedPath)
                if (session == null || !session.isAlive() || !file.isFile || !file.canRead()) {
                    ModelAvailability.Unavailable("Local ${state.backend.displayName} runtime session is not active.")
                } else {
                    ModelAvailability.Available(
                        modelId = spec.modelId,
                        capability = ModelCapability(
                            supportedComplexities = spec.supportedComplexities,
                            maxContextTokens = spec.minContextTokens,
                            supportsToolGuidance = false,
                        ),
                        estimatedLatencyMs = spec.estimatedLatencyMs,
                    )
                }
            }
        }
    }

    override suspend fun loadModel(backend: LocalExecutionBackend): LocalRuntimeState =
        lifecycleMutex.withLock {
            val existingState = _runtimeState.value
            val existingSession = activeSession
            if (existingState is LocalRuntimeState.Ready &&
                existingState.backend == backend &&
                existingSession?.isAlive() == true
            ) {
                return@withLock existingState
            }

            if (modelRepository.status.value !is LocalModelStatus.Ready) {
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = "Verified local model must be installed before loading ${backend.displayName}.",
                )
                if (existingSession == null) {
                    _runtimeState.value = failure
                }
                return@withLock failure
            }

            val modelPath = modelRepository.getInstalledModelPathIfReady()
            if (modelPath.isNullOrBlank()) {
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = "Installed model path is unavailable.",
                )
                if (existingSession == null) {
                    _runtimeState.value = failure
                }
                return@withLock failure
            }

            val modelFile = File(modelPath)
            if (!modelFile.isFile || !modelFile.canRead() || modelFile.length() <= 0L) {
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = "Model file is missing, unreadable, or empty at: $modelPath",
                )
                if (existingSession == null) {
                    _runtimeState.value = failure
                }
                return@withLock failure
            }

            switchingBackend.set(true)
            var createdSession: LiteRtEngineSession? = null
            try {
                // Interrupt active native generation (if any) outside generationMutex before acquiring it.
                activeSession?.cancelProcess()
                _runtimeState.value = LocalRuntimeState.Loading(
                    modelId = spec.modelId,
                    backend = backend,
                )

                val loadedState = withContext(ioDispatcher) {
                    generationMutex.withLock {
                        withContext(NonCancellable) {
                            releaseCurrentSessionLocked(reasonEvent = "backend_switch_unloaded")
                        }

                        val resolvedCacheDir = cacheDirForBackendProvider?.invoke(backend) ?: cacheDirProvider()
                        val startNs = nanoClock()
                        val session = sessionFactory.createSession(
                            LiteRtSessionConfig(
                                modelPath = modelPath,
                                backend = backend,
                                cacheDir = resolvedCacheDir,
                                maxNumTokens = maxNumTokens,
                                cpuThreads = if (backend == LocalExecutionBackend.CPU) cpuThreads else null,
                            )
                        )
                        createdSession = session

                        if (!session.isAlive()) {
                            runCatching { session.close() }
                            createdSession = null
                            return@withLock LocalRuntimeState.LoadFailed(
                                modelId = spec.modelId,
                                backend = backend,
                                reason = "${backend.displayName} engine initialized without an active conversation handle.",
                            )
                        }

                        val initMs = ((nanoClock() - startNs) / 1_000_000L).coerceAtLeast(0L)
                        activeSession = session
                        activeBackend = backend
                        activeInitDurationMs = initMs
                        val openClHint = if (backend == LocalExecutionBackend.GPU) {
                            readOpenClProcessMapHint()
                        } else {
                            null
                        }
                        telemetryLogger(
                            "event=engine_loaded backend=${backend.name} model=${spec.modelId} " +
                                "initMs=$initMs cacheDir=${resolvedCacheDir ?: "default"}" +
                                (openClHint?.let { " openClMapped=$it" } ?: "")
                        )
                        LocalRuntimeState.Ready(
                            modelId = spec.modelId,
                            backend = backend,
                            backendName = backend.displayName,
                            initDurationMs = initMs,
                        )
                    }
                }
                _runtimeState.value = loadedState
                loadedState
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    runCatching { createdSession?.close() }
                    if (activeSession === createdSession) {
                        activeSession = null
                        activeBackend = null
                    }
                    if (_runtimeState.value is LocalRuntimeState.Loading) {
                        _runtimeState.value = LocalRuntimeState.Unloaded
                    }
                }
                throw cancel
            } catch (oom: OutOfMemoryError) {
                withContext(NonCancellable) {
                    runCatching { createdSession?.close() }
                    if (activeSession === createdSession) {
                        activeSession = null
                        activeBackend = null
                    }
                }
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = "Insufficient memory (OutOfMemoryError) while loading ${backend.displayName} model: " +
                        (oom.message ?: "memory allocation failed."),
                )
                telemetryLogger(
                    "event=engine_load_failed backend=${backend.name} model=${spec.modelId} error=OutOfMemoryError"
                )
                _runtimeState.value = failure
                failure
            } catch (error: LinkageError) {
                withContext(NonCancellable) {
                    runCatching { createdSession?.close() }
                    if (activeSession === createdSession) {
                        activeSession = null
                        activeBackend = null
                    }
                }
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = "Native library link error on ${backend.displayName}: " +
                        (error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName),
                )
                telemetryLogger(
                    "event=engine_load_failed backend=${backend.name} model=${spec.modelId} error=${error::class.java.simpleName}"
                )
                _runtimeState.value = failure
                failure
            } catch (error: Exception) {
                withContext(NonCancellable) {
                    runCatching { createdSession?.close() }
                    if (activeSession === createdSession) {
                        activeSession = null
                        activeBackend = null
                    }
                }
                val failure = LocalRuntimeState.LoadFailed(
                    modelId = spec.modelId,
                    backend = backend,
                    reason = error.message?.takeIf { it.isNotBlank() }
                        ?: "Failed to initialize LiteRT-LM ${backend.displayName} engine.",
                )
                telemetryLogger(
                    "event=engine_load_failed backend=${backend.name} model=${spec.modelId} error=${error::class.java.simpleName}"
                )
                _runtimeState.value = failure
                failure
            } finally {
                switchingBackend.set(false)
            }
        }

    override suspend fun unloadModel() {
        withContext(NonCancellable) {
            lifecycleMutex.withLock {
                unloading.set(true)
                try {
                    activeSession?.cancelProcess()

                    withContext(ioDispatcher) {
                        generationMutex.withLock {
                            val previousBackend = releaseCurrentSessionLocked(reasonEvent = "engine_unloaded")
                            _runtimeState.value = LocalRuntimeState.Unloaded
                            _lastMetrics.value = null
                            if (previousBackend == null) {
                                telemetryLogger("event=engine_unloaded backend=NONE model=${spec.modelId}")
                            }
                        }
                    }
                } finally {
                    unloading.set(false)
                }
            }
        }
    }

    private fun releaseCurrentSessionLocked(reasonEvent: String): LocalExecutionBackend? {
        val sessionToClose = activeSession
        val previousBackend = activeBackend
        activeSession = null
        activeBackend = null
        activeInitDurationMs = 0L
        _lastMetrics.value = null
        sessionToClose?.close()
        if (previousBackend != null) {
            telemetryLogger("event=$reasonEvent backend=${previousBackend.name} model=${spec.modelId}")
        }
        return previousBackend
    }

    override suspend fun execute(request: AgentRequest): ModelExecutionResult {
        var terminalResult: ModelExecutionResult? = null
        executeStream(request).collect { event ->
            when (event) {
                is ModelStreamEvent.TokenChunk -> Unit
                is ModelStreamEvent.Completed -> terminalResult = event.result
                is ModelStreamEvent.Failure -> terminalResult = event.result
            }
        }
        return terminalResult ?: ModelExecutionResult.Failure(
            requestId = request.id,
            modelId = spec.modelId,
            reason = "Local model stream terminated without completion or failure output.",
        )
    }

    override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
        if (request.rawText.isBlank()) {
            emit(
                ModelStreamEvent.Failure(
                    ModelExecutionResult.Failure(
                        requestId = request.id,
                        modelId = spec.modelId,
                        reason = "Request prompt cannot be blank.",
                    )
                )
            )
            return@flow
        }

        if (unloading.get() || switchingBackend.get()) {
            emit(
                ModelStreamEvent.Failure(
                    ModelExecutionResult.Failure(
                        requestId = request.id,
                        modelId = null,
                        reason = (availability() as? ModelAvailability.Unavailable)?.reason
                            ?: "Local runtime backend transition in progress.",
                    )
                )
            )
            return@flow
        }

        generationMutex.withLock {
            val session = activeSession
            val executingBackend = activeBackend
            val installedPath = modelRepository.getInstalledModelPathIfReady()
            if (unloading.get() ||
                switchingBackend.get() ||
                _runtimeState.value !is LocalRuntimeState.Ready ||
                session == null ||
                executingBackend == null ||
                !session.isAlive() ||
                installedPath == null
            ) {
                val unavailableReason = (availability() as? ModelAvailability.Unavailable)?.reason
                    ?: "Local model is not loaded."
                emit(
                    ModelStreamEvent.Failure(
                        ModelExecutionResult.Failure(
                            requestId = request.id,
                            modelId = null,
                            reason = unavailableReason,
                        )
                    )
                )
                return@flow
            }

            var emittedTerminal = false
            var firstTokenNs: Long? = null
            var emittedChunkCount = 0
            val accumulatedOutput = StringBuilder()
            val startNs = nanoClock()

            try {
                session.sendMessageStream(request.rawText).collect { chunkText ->
                    if (chunkText.isNotEmpty()) {
                        if (firstTokenNs == null) {
                            firstTokenNs = nanoClock()
                        }
                        emittedChunkCount++
                        accumulatedOutput.append(chunkText)
                        emit(
                            ModelStreamEvent.TokenChunk(
                                requestId = request.id,
                                modelId = spec.modelId,
                                text = chunkText,
                            )
                        )
                    }
                }

                val endNs = nanoClock()
                val totalMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(0L)
                val wallTtftMs = firstTokenNs?.let { ((it - startNs) / 1_000_000L).coerceAtLeast(0L) }
                val snapshot = session.readBenchmarkSnapshot()
                val streamChunksPerSec = run {
                    val decodeDurationSec = ((endNs - (firstTokenNs ?: startNs)) / 1_000_000_000.0)
                    if (emittedChunkCount > 0 && decodeDurationSec > 0.0) {
                        emittedChunkCount / decodeDurationSec
                    } else {
                        null
                    }
                }
                val tokenizerDecodeTok = snapshot?.decodeTokenCount?.takeIf { it > 0 }
                val tokenizerTokPerSec = snapshot?.decodeTokensPerSecond?.takeIf { it > 0.0 }
                val metrics = LocalInferenceMetrics(
                    modelId = spec.modelId,
                    backend = executingBackend,
                    initDurationMs = activeInitDurationMs,
                    timeToFirstTokenMs = snapshot?.timeToFirstTokenMs ?: wallTtftMs,
                    totalResponseTimeMs = totalMs,
                    tokenizerPrefillTokens = snapshot?.prefillTokenCount?.takeIf { it > 0 },
                    tokenizerDecodeTokens = tokenizerDecodeTok,
                    tokenizerDecodeTokensPerSecond = tokenizerTokPerSec,
                    streamedChunkCount = emittedChunkCount,
                    streamedChunksPerSecond = streamChunksPerSec,
                )
                _lastMetrics.value = metrics
                telemetryLogger(
                    "event=inference_complete backend=${executingBackend.name} model=${metrics.modelId} " +
                        "initMs=${metrics.initDurationMs} ttftMs=${metrics.timeToFirstTokenMs} " +
                        "totalMs=${metrics.totalResponseTimeMs} " +
                        "tokenizerPrefillTok=${metrics.tokenizerPrefillTokens} " +
                        "tokenizerDecodeTok=${metrics.tokenizerDecodeTokens} " +
                        "tokenizerTokPerSec=${metrics.tokenizerDecodeTokensPerSecond} " +
                        "streamedChunks=${metrics.streamedChunkCount} " +
                        "streamedChunksPerSec=${metrics.streamedChunksPerSecond}"
                )

                val finalOutput = accumulatedOutput.toString()
                if (finalOutput.isBlank()) {
                    emittedTerminal = true
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(
                                requestId = request.id,
                                modelId = spec.modelId,
                                reason = "Local ${executingBackend.displayName} model returned an empty response.",
                            )
                        )
                    )
                } else {
                    emittedTerminal = true
                    emit(
                        ModelStreamEvent.Completed(
                            ModelExecutionResult.Success(
                                requestId = request.id,
                                modelId = spec.modelId,
                                output = finalOutput,
                            )
                        )
                    )
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    session.cancelProcess()
                }
                throw cancel
            } catch (oom: OutOfMemoryError) {
                withContext(NonCancellable) {
                    cleanupBrokenSessionLocked(
                        session = session,
                        backend = executingBackend,
                        reason = "Out of memory during local ${executingBackend.displayName} inference: " +
                            (oom.message ?: "native/heap memory exhausted."),
                    )
                }
                if (!emittedTerminal) {
                    emittedTerminal = true
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(
                                requestId = request.id,
                                modelId = spec.modelId,
                                reason = "Out of memory during local ${executingBackend.displayName} inference: " +
                                    (oom.message ?: "native/heap memory exhausted."),
                            )
                        )
                    )
                }
            } catch (error: LinkageError) {
                val reason = "Native linkage error during ${executingBackend.displayName} inference: " +
                    (error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName)
                withContext(NonCancellable) {
                    cleanupBrokenSessionLocked(session = session, backend = executingBackend, reason = reason)
                }
                if (!emittedTerminal) {
                    emittedTerminal = true
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(
                                requestId = request.id,
                                modelId = spec.modelId,
                                reason = reason,
                            )
                        )
                    )
                }
            } catch (error: Exception) {
                val interruptedByLifecycle = unloading.get() || switchingBackend.get()
                val sessionAlive = !interruptedByLifecycle && runCatching { session.isAlive() }.getOrDefault(false)
                val fatalNativeExecution = !interruptedByLifecycle && isFatalBackendExecutionError(
                    backend = executingBackend,
                    error = error,
                    sessionAlive = sessionAlive,
                )
                val reason = when {
                    interruptedByLifecycle ->
                        "Local ${executingBackend.displayName} inference stopped because the runtime backend is changing."
                    fatalNativeExecution && executingBackend == LocalExecutionBackend.GPU ->
                        "Experimental GPU backend failed during native inference on this device: " +
                            (error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName)
                    else ->
                        error.message?.takeIf { it.isNotBlank() }
                            ?: "Local ${executingBackend.displayName} inference failed unexpectedly."
                }
                if (fatalNativeExecution) {
                    withContext(NonCancellable) {
                        cleanupBrokenSessionLocked(session = session, backend = executingBackend, reason = reason)
                    }
                }
                if (!emittedTerminal) {
                    emittedTerminal = true
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(
                                requestId = request.id,
                                modelId = spec.modelId,
                                reason = reason,
                            )
                        )
                    )
                }
            }
        }
    }.flowOn(ioDispatcher)

    private fun cleanupBrokenSessionLocked(
        session: LiteRtEngineSession,
        backend: LocalExecutionBackend,
        reason: String,
    ) {
        runCatching { session.cancelProcess() }
        runCatching { session.close() }
        if (activeSession === session) {
            activeSession = null
            activeBackend = null
            activeInitDurationMs = 0L
        }
        _runtimeState.value = LocalRuntimeState.LoadFailed(
            modelId = spec.modelId,
            backend = backend,
            reason = reason,
        )
        telemetryLogger(
            "event=engine_runtime_failed backend=${backend.name} model=${spec.modelId}"
        )
    }

    private fun isFatalBackendExecutionError(
        backend: LocalExecutionBackend,
        error: Throwable,
        sessionAlive: Boolean,
    ): Boolean {
        if (!sessionAlive) return true
        val msg = error.message.orEmpty()
        if (backend == LocalExecutionBackend.GPU) {
            return msg.contains("Failed to invoke", ignoreCase = true) ||
                msg.contains("clEnqueue", ignoreCase = true) ||
                msg.contains("OpenCL", ignoreCase = true) ||
                msg.contains("LITERT_CL", ignoreCase = true) ||
                msg.contains("work group size", ignoreCase = true) ||
                msg.contains("llm_litert_compiled_model_executor", ignoreCase = true) ||
                msg.contains("INTERNAL: ERROR:", ignoreCase = true)
        }
        return false
    }

    private fun readOpenClProcessMapHint(): Boolean? =
        runCatching {
            val mapsFile = File("/proc/self/maps")
            if (!mapsFile.canRead()) return@runCatching null
            mapsFile.useLines { lines ->
                lines.any { it.contains("libOpenCL", ignoreCase = true) }
            }
        }.getOrNull()

    override fun close() {
        val session = activeSession
        activeSession = null
        activeBackend = null
        _runtimeState.value = LocalRuntimeState.Unloaded
        session?.cancelProcess()
        session?.close()
    }
}
