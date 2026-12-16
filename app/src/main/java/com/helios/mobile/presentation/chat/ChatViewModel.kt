package com.helios.mobile.presentation.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Coordinates persisted conversation state, ephemeral live token streaming (~50 ms batching),
 * input validation, CAHRA orchestration, and persistence failure recovery.
 */
class ChatViewModel(
    private val chatRepository: ChatRepository,
    private val agentOrchestrator: AgentOrchestrator,
    private val batchIntervalMs: Long = StreamingTokenBatcher.DEFAULT_BATCH_INTERVAL_MS,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val batchDispatcher: CoroutineDispatcher? = null,
    private val telemetryLogger: (String) -> Unit = {},
) : ViewModel() {

    private val _isProcessing = MutableStateFlow(false)
    private val _agentStatus = MutableStateFlow<AgentUiStatus?>(null)
    private val _streamingResponse = MutableStateFlow<StreamingResponseState?>(null)
    private val _lastRoutingMetadata = MutableStateFlow<RoutingMetadata?>(null)
    private val _validationError = MutableStateFlow<String?>(null)
    private val _storageError = MutableStateFlow<String?>(null)
    private val _failedMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private var activeRequestJob: Job? = null

    private val observedMessages = chatRepository.observeMessages()
        .catch { throwable ->
            if (throwable is CancellationException) throw throwable
            _storageError.value = READ_ERROR_MESSAGE
            emit(emptyList())
        }

    private val statusUiState = combine(
        _isProcessing,
        _agentStatus,
        _streamingResponse,
        _lastRoutingMetadata
    ) { isProcessing, agentStatus, streamingResponse, lastRoutingMetadata ->
        StatusSlice(
            isProcessing = isProcessing,
            agentStatus = agentStatus,
            streamingResponse = streamingResponse,
            lastRoutingMetadata = lastRoutingMetadata
        )
    }

    private val errorUiState = combine(
        _validationError,
        _storageError,
        _failedMessages
    ) { validationError, storageError, failedMessages ->
        ErrorSlice(
            validationError = validationError,
            storageError = storageError,
            failedMessages = failedMessages
        )
    }

    val uiState: StateFlow<ChatUiState> = combine(
        observedMessages,
        statusUiState,
        errorUiState
    ) { messages, status, errors ->
        // Prevent simultaneous rendering if Room commits before streaming state clears.
        val activeStreaming = status.streamingResponse?.takeUnless { streaming ->
            messages.any { it.id == streaming.assistantMessageId }
        }
        ChatUiState(
            messages = messages,
            isLoading = false,
            isProcessing = status.isProcessing,
            agentStatus = status.agentStatus,
            streamingResponse = activeStreaming,
            lastRoutingMetadata = status.lastRoutingMetadata,
            validationError = errors.validationError,
            storageError = errors.storageError,
            failedMessages = errors.failedMessages
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000L),
        initialValue = ChatUiState(isLoading = true)
    )

    /**
     * Validates [rawText] synchronously, persists the user message, and executes the agent
     * orchestration pipeline once. Rapid double-calls while processing are rejected synchronously.
     *
     * @return `true` if the message passed validation and orchestration started; `false` otherwise.
     */
    fun sendMessage(rawText: String): Boolean {
        if (_isProcessing.value) {
            return false
        }

        val trimmedText = rawText.trim()
        if (trimmedText.isEmpty()) {
            _validationError.value = EMPTY_MESSAGE_ERROR
            return false
        }

        // Reserve processing and stable assistant identity synchronously before launching.
        _isProcessing.value = true
        _validationError.value = null
        _streamingResponse.value = null
        _agentStatus.value = AgentUiStatus.Processing("Understanding request...")

        val nowMs = System.currentTimeMillis()
        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            text = trimmedText,
            role = MessageRole.USER,
            createdAt = nowMs
        )
        val assistantMessageId = UUID.randomUUID().toString()

        val currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]
            try {
                val userSaved = saveMessageWithRecovery(userMessage)
                if (!userSaved) {
                    _agentStatus.value = null
                    return@launch
                }

                val request = AgentRequest(
                    id = UUID.randomUUID().toString(),
                    rawText = trimmedText,
                    createdAt = userMessage.createdAt
                )
                executeAgentRequest(request = request, assistantMessageId = assistantMessageId)
            } finally {
                if (activeRequestJob === thisJob) {
                    activeRequestJob = null
                    _isProcessing.value = false
                    _streamingResponse.value = null
                    if (_agentStatus.value is AgentUiStatus.Processing) {
                        _agentStatus.value = AgentUiStatus.Failed("Generation cancelled.")
                    }
                }
            }
        }
        activeRequestJob = currentJob
        currentJob.start()
        return true
    }

    /**
     * Cancels an active orchestration or local model generation safely and restores UI interactivity.
     */
    fun cancelCurrentRequest() {
        val job = activeRequestJob ?: return
        if (_isProcessing.value) {
            job.cancel(CancellationException("User cancelled generation."))
            activeRequestJob = null
            _streamingResponse.value = null
            _isProcessing.value = false
            _agentStatus.value = AgentUiStatus.Failed("Generation cancelled.")
        }
    }

    /**
     * Retries saving a failed message (user or generated assistant response) directly to Room
     * without re-running orchestration or executing tools again.
     */
    fun retryFailedMessage(messageId: String) {
        var messageToRetry: ChatMessage? = null
        _failedMessages.update { current ->
            messageToRetry = current.firstOrNull { it.id == messageId }
            current.filterNot { it.id == messageId }
        }
        val target = messageToRetry ?: return
        _storageError.value = null
        viewModelScope.launch {
            saveMessageWithRecovery(target)
        }
    }

    /**
     * Removes a failed message from pending recovery after the user restores or discards it.
     */
    fun dismissFailedMessage(messageId: String) {
        _failedMessages.update { current ->
            current.filterNot { it.id == messageId }
        }
    }

    fun clearValidationError() {
        _validationError.value = null
    }

    fun clearStorageError() {
        _storageError.value = null
    }

    fun clearAgentStatus() {
        if (!_isProcessing.value) {
            _agentStatus.value = null
        }
    }

    private suspend fun executeAgentRequest(
        request: AgentRequest,
        assistantMessageId: String,
    ) {
        val requestStartMs = monotonicClockMs()
        var firstVisibleTextMs: Long? = null
        val batcher = StreamingTokenBatcher(
            scope = viewModelScope,
            batchDispatcher = batchDispatcher,
            monotonicClockMs = monotonicClockMs,
            batchIntervalMs = batchIntervalMs,
            onPublish = { visibleText ->
                if (visibleText.isNotEmpty() && firstVisibleTextMs == null) {
                    firstVisibleTextMs = monotonicClockMs()
                }
                _streamingResponse.update { current ->
                    current?.copy(
                        text = visibleText,
                        status = if (visibleText.isEmpty()) StreamingStatus.STARTING else StreamingStatus.STREAMING,
                    )
                }
            },
        )

        try {
            agentOrchestrator.execute(request)
                .transformWhile { progress ->
                    emit(progress)
                    progress !is AgentProgress.Completed &&
                        progress !is AgentProgress.Unsupported &&
                        progress !is AgentProgress.Failed
                }
                .collect { progress ->
                    when (progress) {
                        AgentProgress.UnderstandingRequest -> {
                            _agentStatus.value = AgentUiStatus.Processing("Understanding request...")
                        }

                        AgentProgress.PlanningTask -> {
                            _agentStatus.value = AgentUiStatus.Processing("Planning task...")
                        }

                        AgentProgress.RoutingTask -> {
                            _agentStatus.value = AgentUiStatus.Processing("Selecting execution route (CAHRA)...")
                        }

                        is AgentProgress.Routed -> {
                            _agentStatus.value = AgentUiStatus.Processing(
                                "Route selected: ${progress.decision.selectedRoute.name}"
                            )
                        }

                        AgentProgress.ValidatingPlan -> {
                            _agentStatus.value = AgentUiStatus.Processing("Validating plan...")
                        }

                        is AgentProgress.ExecutingStep -> {
                            _agentStatus.value = AgentUiStatus.Processing(
                                "Executing step ${progress.stepIndex}/${progress.totalSteps} (${progress.toolId})..."
                            )
                        }

                        is AgentProgress.ExecutingModel -> {
                            // Clear any prior primary partial text while preserving assistantMessageId across fallback.
                            batcher.startNewAttempt()
                            val prefix = if (progress.isFallback) "Fallback route" else "Executing route"
                            _agentStatus.value = AgentUiStatus.Processing(
                                "$prefix: ${progress.route.name} (${progress.modelId})..."
                            )
                            _streamingResponse.value = StreamingResponseState(
                                requestId = request.id,
                                assistantMessageId = assistantMessageId,
                                text = "",
                                status = StreamingStatus.STARTING,
                                route = progress.route,
                                modelId = progress.modelId,
                                isFallback = progress.isFallback,
                            )
                        }

                        is AgentProgress.ModelTokenDelta -> {
                            if (progress.requestId == request.id) {
                                // Ensure streaming state matches this attempt cleanly even if a custom test
                                // orchestrator emits ModelTokenDelta without ExecutingModel first.
                                if (_streamingResponse.value == null ||
                                    _streamingResponse.value?.modelId != progress.modelId ||
                                    _streamingResponse.value?.isFallback != progress.isFallback
                                ) {
                                    batcher.startNewAttempt()
                                    _streamingResponse.value = StreamingResponseState(
                                        requestId = request.id,
                                        assistantMessageId = assistantMessageId,
                                        text = "",
                                        status = StreamingStatus.STARTING,
                                        route = progress.route,
                                        modelId = progress.modelId,
                                        isFallback = progress.isFallback,
                                    )
                                }
                                batcher.onDelta(progress.deltaText)
                            }
                        }

                        is AgentProgress.VerifyingResult -> {
                            _agentStatus.value = AgentUiStatus.Processing(
                                "Verifying result (${progress.toolId})..."
                            )
                        }

                        is AgentProgress.Completed -> {
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            val wasStreaming = _streamingResponse.value != null
                            val authoritativeOutput = if (wasStreaming) {
                                batcher.flushAndReconcile(progress.result.output)
                            } else {
                                batcher.reset()
                                progress.result.output
                            }

                            if (wasStreaming) {
                                val endMs = monotonicClockMs()
                                val totalUiMs = (endMs - requestStartMs).coerceAtLeast(0L)
                                val visibleTtftMs = firstVisibleTextMs?.let { (it - requestStartMs).coerceAtLeast(0L) }
                                val updates = batcher.uiUpdateCount()
                                val updateHz = if (totalUiMs > 0L) updates * 1000.0 / totalUiMs else 0.0
                                telemetryLogger(
                                    "event=ui_stream_complete requestId=${request.id} " +
                                        "firstVisibleTextMs=$visibleTtftMs totalUiMs=$totalUiMs " +
                                        "uiUpdates=$updates updateRateHz=$updateHz"
                                )
                            }

                            // Orchestration succeeded; clear status before persistence so DB retry remains decoupled.
                            _agentStatus.value = null
                            val assistantMessage = ChatMessage(
                                id = assistantMessageId,
                                text = authoritativeOutput,
                                role = MessageRole.ASSISTANT,
                                createdAt = System.currentTimeMillis()
                            )
                            try {
                                saveMessageWithRecovery(assistantMessage)
                            } finally {
                                _streamingResponse.value = null
                            }
                        }

                        is AgentProgress.Unsupported -> {
                            batcher.reset()
                            _streamingResponse.value = null
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            val responseText = buildString {
                                appendLine(progress.result.reason)
                                append(progress.result.suggestedGuidance)
                            }
                            _agentStatus.value = AgentUiStatus.Unsupported(
                                message = progress.result.reason,
                                guidance = progress.result.suggestedGuidance
                            )
                            val assistantMessage = ChatMessage(
                                id = assistantMessageId,
                                text = responseText,
                                role = MessageRole.ASSISTANT,
                                createdAt = System.currentTimeMillis()
                            )
                            saveMessageWithRecovery(assistantMessage)
                        }

                        is AgentProgress.Failed -> {
                            batcher.reset()
                            _streamingResponse.value = null
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            _agentStatus.value = AgentUiStatus.Failed(progress.result.error.message)
                        }
                    }
                }
        } catch (cancellation: CancellationException) {
            batcher.reset()
            _streamingResponse.value = null
            throw cancellation
        } catch (exception: Exception) {
            batcher.reset()
            _streamingResponse.value = null
            _agentStatus.value = AgentUiStatus.Failed(
                exception.message?.takeIf { it.isNotBlank() }
                    ?: "Agent execution failed unexpectedly."
            )
        } finally {
            batcher.reset()
        }
    }

    private suspend fun saveMessageWithRecovery(message: ChatMessage): Boolean {
        return try {
            chatRepository.saveMessage(message)
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            _failedMessages.update { current ->
                if (current.any { it.id == message.id }) current else current + message
            }
            _storageError.value = WRITE_ERROR_MESSAGE
            false
        }
    }

    private data class StatusSlice(
        val isProcessing: Boolean,
        val agentStatus: AgentUiStatus?,
        val streamingResponse: StreamingResponseState?,
        val lastRoutingMetadata: RoutingMetadata?
    )

    private data class ErrorSlice(
        val validationError: String?,
        val storageError: String?,
        val failedMessages: List<ChatMessage>
    )

    companion object {
        const val EMPTY_MESSAGE_ERROR = "Message cannot be empty"
        const val READ_ERROR_MESSAGE = "Unable to load saved messages"
        const val WRITE_ERROR_MESSAGE = "Couldn't save message. Retry or restore below."

        fun provideFactory(
            chatRepository: ChatRepository,
            agentOrchestrator: AgentOrchestrator,
            telemetryLogger: (String) -> Unit = {},
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatViewModel(
                    chatRepository = chatRepository,
                    agentOrchestrator = agentOrchestrator,
                    telemetryLogger = telemetryLogger,
                )
            }
        }
    }
}
