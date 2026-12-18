package com.helios.mobile.presentation.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.PendingResponseFlushResult
import com.helios.mobile.domain.agent.memory.StartupRecoveryCoordinator
import com.helios.mobile.domain.agent.memory.TaskExecutionRecord
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.ExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.policy.ExecutionApprovalToken
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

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
    private val approvalCoordinator: ExecutionApprovalCoordinator? = null,
    private val taskExecutionRepository: TaskExecutionRepository? = null,
    private val startupRecoveryCoordinator: StartupRecoveryCoordinator? =
        taskExecutionRepository?.let { StartupRecoveryCoordinator(it) },
) : ViewModel() {

    private val _isProcessing = MutableStateFlow(false)
    private val _isCancelling = MutableStateFlow(false)
    private val _agentStatus = MutableStateFlow<AgentUiStatus?>(null)
    private val _streamingResponse = MutableStateFlow<StreamingResponseState?>(null)
    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    private val _lastRoutingMetadata = MutableStateFlow<RoutingMetadata?>(null)
    private val _lastFailureContext = MutableStateFlow<FailureContext?>(null)
    private val _validationError = MutableStateFlow<String?>(null)
    private val _storageError = MutableStateFlow<String?>(null)
    private val _failedMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val _failedMessageDetails =
        MutableStateFlow<Map<String, FailedMessageExecutionContext>>(emptyMap())
    private val nextRequestGeneration = AtomicLong(0L)
    @Volatile
    private var activeGenerationId: Long = 0L
    private var activeRequestJob: Job? = null

    private val observedMessages = chatRepository.observeMessages()
        .catch { throwable ->
            if (throwable is CancellationException) throw throwable
            _storageError.value = READ_ERROR_MESSAGE
            emit(emptyList())
        }

    private val observedRecoveryTasks = (taskExecutionRepository?.observeRecoveryTasks() ?: flowOf(emptyList()))
        .catch { throwable ->
            if (throwable is CancellationException) throw throwable
            emit(emptyList())
        }

    private val observedAcknowledgedAttentionTasks =
        (taskExecutionRepository?.observeAcknowledgedAttentionTasks() ?: flowOf(emptyList()))
            .catch { throwable ->
                if (throwable is CancellationException) throw throwable
                emit(emptyList())
            }

    private val observedPendingResponses =
        (taskExecutionRepository?.observePendingResponses() ?: flowOf(emptyList()))
            .catch { throwable ->
                if (throwable is CancellationException) throw throwable
                emit(emptyList())
            }

    private val observedLegacyMissingReplies =
        (taskExecutionRepository?.observeLegacyCompletedMissingReplies() ?: flowOf(emptyList()))
            .catch { throwable ->
                if (throwable is CancellationException) throw throwable
                emit(emptyList())
            }

    init {
        viewModelScope.launch {
            try {
                startupRecoveryCoordinator?.reconcileOnStartup()
                val repository = taskExecutionRepository ?: return@launch
                val pendingList = repository.getPendingResponsesSnapshot()
                for (pending in pendingList) {
                    val allowedOnce = startupRecoveryCoordinator?.claimAutoFlushAttempt(pending.requestId) ?: true
                    if (allowedOnce) {
                        flushPendingResponseInternal(
                            requestId = pending.requestId,
                            expectedText = null,
                            generationId = null,
                        )
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Recovery failure must not block UI or auto-retry in loops.
            }
        }
    }

    private val statusUiState = combine(
        _isProcessing,
        _agentStatus,
        _streamingResponse,
        _pendingConfirmation,
        _lastRoutingMetadata,
    ) { isProcessing, agentStatus, streamingResponse, pendingConfirmation, lastRoutingMetadata ->
        StatusSlice(
            isProcessing = isProcessing,
            agentStatus = agentStatus,
            streamingResponse = streamingResponse,
            pendingConfirmation = pendingConfirmation?.toUi(),
            lastRoutingMetadata = lastRoutingMetadata,
        )
    }

    private val errorUiState = combine(
        _validationError,
        _storageError,
        _failedMessages,
        _failedMessageDetails,
        _lastFailureContext,
    ) { validationError, storageError, failedMessages, failedMessageDetails, lastFailureContext ->
        ErrorSlice(
            validationError = validationError,
            storageError = storageError,
            failedMessages = failedMessages,
            failedMessageDetails = failedMessageDetails,
            lastFailureContext = lastFailureContext,
        )
    }

    private val recoveryUiState = combine(
        observedRecoveryTasks,
        observedAcknowledgedAttentionTasks,
        observedPendingResponses,
        observedLegacyMissingReplies,
    ) { recoveryRecords, acknowledgedRecords, pendingRecords, legacyMissingRecords ->
        RecoverySlice(
            recoveryTasks = recoveryRecords.map { it.toRecoveryUi() },
            acknowledgedAttentionTasks = acknowledgedRecords.map { it.toRecoveryUi() },
            pendingAssistantResponses = pendingRecords.map { it.toPendingResponseUi() },
            legacyMissingReplies = legacyMissingRecords.map { it.toLegacyMissingReplyUi() },
        )
    }

    val uiState: StateFlow<ChatUiState> = combine(
        observedMessages,
        statusUiState,
        errorUiState,
        recoveryUiState,
    ) { messages, status, errors, recovery ->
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
            pendingConfirmation = status.pendingConfirmation,
            lastRoutingMetadata = status.lastRoutingMetadata,
            lastFailureContext = errors.lastFailureContext,
            validationError = errors.validationError,
            storageError = errors.storageError,
            failedMessages = errors.failedMessages,
            failedMessageDetails = errors.failedMessageDetails,
            recoveryTasks = recovery.recoveryTasks,
            acknowledgedAttentionTasks = recovery.acknowledgedAttentionTasks,
            pendingAssistantResponses = recovery.pendingAssistantResponses,
            legacyMissingReplies = recovery.legacyMissingReplies,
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
        if (_isProcessing.value && !_isCancelling.value) {
            return false
        }

        val trimmedText = rawText.trim()
        if (trimmedText.isEmpty()) {
            _validationError.value = EMPTY_MESSAGE_ERROR
            return false
        }

        // Any unapproved confirmation becomes stale once the user sends a new request.
        _pendingConfirmation.getAndUpdate { null }?.let { previous ->
            approvalCoordinator?.cancel(previous.confirmationId)
            viewModelScope.launch {
                runCatching {
                    taskExecutionRepository?.commitTerminalStatus(
                        requestId = previous.requestId,
                        targetStatus = ExecutionTaskStatus.CANCELLED,
                        errorCode = "SUPERSEDED",
                        errorSummary = "Superseded by a newer request.",
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }

        // Reserve monotonic ownership synchronously; serialize cancellation of any prior unwinding job.
        val previousJob = activeRequestJob
        val generationId = nextRequestGeneration.incrementAndGet()
        activeGenerationId = generationId
        _isCancelling.value = false
        _isProcessing.value = true
        _validationError.value = null
        _lastFailureContext.value = null
        _streamingResponse.value = null
        _agentStatus.value = AgentUiStatus.Processing("Understanding request...")

        val nowMs = System.currentTimeMillis()
        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            text = trimmedText,
            role = MessageRole.USER,
            createdAt = nowMs
        )
        val requestId = UUID.randomUUID().toString()
        val assistantMessageId = assistantMessageIdForRequest(requestId)

        val currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]
            try {
                previousJob?.cancelAndJoin()
                if (!isActiveOwner(generationId)) {
                    return@launch
                }

                val userSaved = saveMessageForGeneration(userMessage, generationId)
                if (!userSaved || !isActiveOwner(generationId)) {
                    if (isActiveOwner(generationId)) {
                        _agentStatus.value = null
                    }
                    return@launch
                }

                val request = AgentRequest(
                    id = requestId,
                    rawText = trimmedText,
                    createdAt = userMessage.createdAt,
                    userMessageId = userMessage.id,
                )
                executeAgentRequest(
                    request = request,
                    assistantMessageId = assistantMessageId,
                    generationId = generationId,
                )
            } finally {
                if (isActiveOwner(generationId) && activeRequestJob === thisJob) {
                    activeRequestJob = null
                    _isCancelling.value = false
                    _isProcessing.value = false
                    _streamingResponse.value = null
                    if (_agentStatus.value is AgentUiStatus.Processing && _pendingConfirmation.value == null) {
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
     * Initiates cooperative cancellation without clearing processing ownership prematurely
     * while the active request still owns execution.
     */
    fun cancelCurrentRequest() {
        _pendingConfirmation.getAndUpdate { null }?.let { pending ->
            approvalCoordinator?.cancel(pending.confirmationId)
            viewModelScope.launch {
                runCatching {
                    taskExecutionRepository?.commitTerminalStatus(
                        requestId = pending.requestId,
                        targetStatus = ExecutionTaskStatus.CANCELLED,
                        errorCode = "USER_CANCELLED",
                        errorSummary = "Cancelled by user before confirmation.",
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
        val job = activeRequestJob ?: return
        if (_isProcessing.value && !_isCancelling.value) {
            _isCancelling.value = true
            _streamingResponse.value = null
            _agentStatus.value = AgentUiStatus.Processing("Cancelling current request...")
            job.cancel(CancellationException("User cancelled generation."))
        }
    }

    /**
     * Explicit UI-initiated approval of the active [PendingConfirmationUi].
     * Binds single-use authorization to the exact confirmation, request, step, and tool.
     */
    fun approvePendingConfirmation(confirmationId: String) {
        if (_isProcessing.value && !_isCancelling.value) {
            return
        }
        val current = _pendingConfirmation.value ?: return
        if (current.confirmationId != confirmationId) {
            return
        }
        val coordinator = approvalCoordinator ?: run {
            _pendingConfirmation.value = null
            _agentStatus.value = AgentUiStatus.Failed("Confirmation coordinator is unavailable.")
            return
        }

        _pendingConfirmation.value = null
        val previousJob = activeRequestJob
        val generationId = nextRequestGeneration.incrementAndGet()
        activeGenerationId = generationId
        _isCancelling.value = false
        _isProcessing.value = true
        _lastFailureContext.value = null
        _agentStatus.value = AgentUiStatus.Processing("Authorizing ${current.toolId}...")

        val token = when (
            val issueResult = coordinator.approveFromUser(
                confirmationId = current.confirmationId,
                expectedRequestId = current.requestId,
                expectedStepId = current.stepId,
                expectedToolId = current.toolId,
            )
        ) {
            is ApprovalIssueResult.Approved -> issueResult.token
            is ApprovalIssueResult.Rejected -> {
                if (isActiveOwner(generationId)) {
                    _isProcessing.value = false
                    _lastFailureContext.value = FailureContext(
                        code = AgentErrorCode.CONFIRMATION_REQUIRED,
                        originatingRoute = ExecutionRoute.TOOL_EXECUTION,
                    )
                    _agentStatus.value = AgentUiStatus.Failed(issueResult.reason)
                }
                return
            }
        }

        val assistantMessageId = assistantMessageIdForRequest(current.requestId)
        val currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]
            try {
                previousJob?.cancelAndJoin()
                if (!isActiveOwner(generationId)) {
                    return@launch
                }
                executeConfirmedAction(
                    pending = current,
                    token = token,
                    assistantMessageId = assistantMessageId,
                    generationId = generationId,
                )
            } finally {
                coordinator.cancel(current.confirmationId)
                if (isActiveOwner(generationId) && activeRequestJob === thisJob) {
                    activeRequestJob = null
                    _isCancelling.value = false
                    _isProcessing.value = false
                    if (_agentStatus.value is AgentUiStatus.Processing) {
                        _agentStatus.value = AgentUiStatus.Failed("Action cancelled.")
                    }
                }
            }
        }
        activeRequestJob = currentJob
        currentJob.start()
    }

    /**
     * Explicit UI-initiated denial of the active [PendingConfirmationUi].
     */
    fun denyPendingConfirmation(confirmationId: String) {
        val current = _pendingConfirmation.value ?: return
        if (current.confirmationId != confirmationId) {
            return
        }
        val expectedGeneration = activeGenerationId
        _pendingConfirmation.value = null
        approvalCoordinator?.cancel(confirmationId)
        _agentStatus.value = null
        val cancelSummary = if (current.toolId == ClipboardWriteTool.TOOL_ID) {
            "Cancelled replacing Android clipboard contents."
        } else {
            "Cancelled opening ${current.targetDisplayName} (${current.targetPackageName})."
        }
        val cancelledNote = ChatMessage(
            id = UUID.randomUUID().toString(),
            text = cancelSummary,
            role = MessageRole.ASSISTANT,
            createdAt = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            runCatching {
                taskExecutionRepository?.commitTerminalStatus(
                    requestId = current.requestId,
                    targetStatus = ExecutionTaskStatus.CANCELLED,
                    errorCode = "USER_DENIED",
                    errorSummary = "Cancelled by user.",
                    updatedAt = System.currentTimeMillis(),
                )
            }
            saveMessageForGeneration(cancelledNote, expectedGeneration)
        }
    }

    /**
     * Dismisses an interrupted/uncertain-outcome recovery notice from the ledger UI.
     */
    fun dismissRecoveryNotice(requestId: String) {
        val repository = taskExecutionRepository ?: return
        viewModelScope.launch {
            try {
                repository.dismissRecoveryNotice(
                    requestId = requestId,
                    updatedAt = System.currentTimeMillis(),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                _storageError.value = WRITE_ERROR_MESSAGE
            }
        }
    }

    private suspend fun executeConfirmedAction(
        pending: PendingConfirmation,
        token: ExecutionApprovalToken,
        assistantMessageId: String,
        generationId: Long,
    ) {
        try {
            agentOrchestrator.executeConfirmed(pending, token)
                .transformWhile { progress ->
                    emit(progress)
                    progress !is AgentProgress.Completed &&
                        progress !is AgentProgress.Unsupported &&
                        progress !is AgentProgress.Failed
                }
                .collect { progress ->
                    if (!isActiveOwner(generationId)) {
                        return@collect
                    }
                    when (progress) {
                        AgentProgress.ValidatingPlan -> {
                            _agentStatus.value = AgentUiStatus.Processing("Validating approval...")
                        }

                        is AgentProgress.ExecutingStep -> {
                            _agentStatus.value = AgentUiStatus.Processing("Executing ${pending.toolId}...")
                        }

                        is AgentProgress.VerifyingResult -> {
                            _agentStatus.value = AgentUiStatus.Processing("Verifying result (${pending.toolId})...")
                        }

                        is AgentProgress.Completed -> {
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            _agentStatus.value = null
                            val assistantMessage = ChatMessage(
                                id = assistantMessageId,
                                text = progress.result.output,
                                role = MessageRole.ASSISTANT,
                                createdAt = System.currentTimeMillis(),
                            )
                            val executionContext = FailedMessageExecutionContext(
                                requestId = progress.result.requestId,
                                executionCompleted = true,
                                ledgerStatus = ExecutionTaskStatus.COMPLETED,
                                route = progress.result.routingMetadata?.actualRoute ?: ExecutionRoute.TOOL_EXECUTION,
                                toolIds = progress.result.completedSteps.map { it.toolId },
                                completedStepCount = progress.result.completedSteps.size,
                                stepCount = progress.result.completedSteps.size,
                                recordedAtMs = assistantMessage.createdAt,
                            )
                            persistCompletedAssistantMessage(assistantMessage, executionContext, generationId)
                        }

                        is AgentProgress.Unsupported -> {
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            _agentStatus.value = AgentUiStatus.Unsupported(
                                message = progress.result.reason,
                                guidance = progress.result.suggestedGuidance,
                            )
                        }

                        is AgentProgress.Failed -> {
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            _lastFailureContext.value = progress.result.toFailureContext()
                            _agentStatus.value = AgentUiStatus.Failed(progress.result.error.message)
                        }

                        else -> Unit
                    }
                }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            if (isActiveOwner(generationId)) {
                _agentStatus.value = AgentUiStatus.Failed(
                    exception.message?.takeIf { it.isNotBlank() }
                        ?: "Confirmed action failed unexpectedly."
                )
            }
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
        val existingContext = _failedMessageDetails.value[messageId]
        _storageError.value = null
        viewModelScope.launch {
            if (existingContext != null &&
                taskExecutionRepository?.getPendingResponse(existingContext.requestId) != null
            ) {
                flushPendingResponseInternal(
                    requestId = existingContext.requestId,
                    expectedText = target.text,
                    generationId = null,
                )
            } else {
                saveRecoveryMessage(target, existingContext)
            }
        }
    }

    /**
     * Retries committing a durable outbox response to `chat_messages` without invoking tools or models.
     */
    fun retryPendingResponse(requestId: String) {
        _storageError.value = null
        viewModelScope.launch {
            flushPendingResponseInternal(
                requestId = requestId,
                expectedText = null,
                generationId = null,
            )
        }
    }

    /**
     * Dismisses a legacy v2 missing-reply notice without modifying `COMPLETED` status or re-running work.
     */
    fun dismissLegacyMissingReply(requestId: String) {
        dismissRecoveryNotice(requestId)
    }

    /**
     * Removes a failed message from pending recovery after the user restores or discards it.
     */
    fun dismissFailedMessage(messageId: String) {
        _failedMessages.update { current ->
            current.filterNot { it.id == messageId }
        }
        _failedMessageDetails.update { current ->
            current - messageId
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
            _lastFailureContext.value = null
        }
    }

    private suspend fun executeAgentRequest(
        request: AgentRequest,
        assistantMessageId: String,
        generationId: Long,
    ) {
        val requestStartMs = monotonicClockMs()
        var firstVisibleTextMs: Long? = null
        val batcher = StreamingTokenBatcher(
            scope = viewModelScope,
            batchDispatcher = batchDispatcher,
            monotonicClockMs = monotonicClockMs,
            batchIntervalMs = batchIntervalMs,
            onPublish = { visibleText ->
                if (!isActiveOwner(generationId)) {
                    return@StreamingTokenBatcher
                }
                if (visibleText.isNotEmpty() && firstVisibleTextMs == null) {
                    firstVisibleTextMs = monotonicClockMs()
                }
                _streamingResponse.update { current ->
                    current?.takeIf { it.requestId == request.id }?.copy(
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
                        progress !is AgentProgress.Failed &&
                        progress !is AgentProgress.ConfirmationRequired
                }
                .collect { progress ->
                    if (!isActiveOwner(generationId)) {
                        return@collect
                    }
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

                        is AgentProgress.ConfirmationRequired -> {
                            batcher.reset()
                            _streamingResponse.value = null
                            _lastRoutingMetadata.value = progress.confirmation.routingMetadata
                            _agentStatus.value = null
                            _pendingConfirmation.value = progress.confirmation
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
                            val executionContext = FailedMessageExecutionContext(
                                requestId = progress.result.requestId,
                                executionCompleted = true,
                                ledgerStatus = ExecutionTaskStatus.COMPLETED,
                                route = progress.result.routingMetadata?.actualRoute,
                                toolIds = progress.result.completedSteps.map { it.toolId },
                                completedStepCount = progress.result.completedSteps.size,
                                stepCount = progress.result.completedSteps.size,
                                recordedAtMs = assistantMessage.createdAt,
                            )
                            try {
                                persistCompletedAssistantMessage(assistantMessage, executionContext, generationId)
                            } finally {
                                if (isActiveOwner(generationId)) {
                                    _streamingResponse.value = null
                                }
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
                            saveMessageForGeneration(assistantMessage, generationId)
                        }

                        is AgentProgress.Failed -> {
                            batcher.reset()
                            _streamingResponse.value = null
                            _lastRoutingMetadata.value = progress.result.routingMetadata
                            _lastFailureContext.value = progress.result.toFailureContext()
                            _agentStatus.value = AgentUiStatus.Failed(progress.result.error.message)
                        }
                    }
                }
        } catch (cancellation: CancellationException) {
            batcher.reset()
            if (isActiveOwner(generationId)) {
                _streamingResponse.value = null
            }
            throw cancellation
        } catch (exception: Exception) {
            batcher.reset()
            if (isActiveOwner(generationId)) {
                _streamingResponse.value = null
                _lastFailureContext.value = FailureContext(
                    code = AgentErrorCode.INTERNAL_ERROR,
                    retryEligible = false,
                )
                _agentStatus.value = AgentUiStatus.Failed(
                    exception.message?.takeIf { it.isNotBlank() }
                        ?: "Agent execution failed unexpectedly."
                )
            }
        } finally {
            batcher.reset()
        }
    }

    private fun isActiveOwner(generationId: Long): Boolean = activeGenerationId == generationId

    private fun AgentResult.Failure.toFailureContext(): FailureContext {
        val context = failureContext
        return FailureContext(
            code = context?.code ?: error.code,
            originatingRoute = context?.originatingRoute ?: routingMetadata?.actualRoute,
            fallbackAttempted = context?.fallbackAttempted ?: (routingMetadata?.fallbackOccurred == true),
            failedStepId = context?.failedStepId ?: error.failedStepId,
            completedStepsCount = context?.completedStepsCount ?: completedSteps.size,
            retryEligible = context?.retryEligible ?: false,
        )
    }

    private suspend fun persistCompletedAssistantMessage(
        message: ChatMessage,
        executionContext: FailedMessageExecutionContext,
        generationId: Long,
    ): Boolean {
        val repository = taskExecutionRepository
        val pending = runCatching { repository?.getPendingResponse(executionContext.requestId) }.getOrNull()
        if (repository != null && pending != null) {
            return flushPendingResponseInternal(
                requestId = executionContext.requestId,
                expectedText = message.text,
                generationId = generationId,
            )
        }
        return saveMessageForGeneration(message, generationId, executionContext)
    }

    private suspend fun flushPendingResponseInternal(
        requestId: String,
        expectedText: String?,
        generationId: Long?,
    ): Boolean {
        val repository = taskExecutionRepository ?: return false
        if (generationId != null && !isActiveOwner(generationId)) {
            return false
        }
        return try {
            when (
                val result = repository.commitPendingResponseToChat(
                    requestId = requestId,
                    expectedText = expectedText,
                    nowMillis = System.currentTimeMillis(),
                )
            ) {
                is PendingResponseFlushResult.Persisted,
                is PendingResponseFlushResult.AlreadyPersisted -> {
                    val messageId = AssistantMessageIds.forRequest(requestId)
                    _failedMessages.update { list -> list.filterNot { it.id == messageId } }
                    _failedMessageDetails.update { details -> details - messageId }
                    true
                }

                is PendingResponseFlushResult.ContentConflict -> {
                    if (generationId == null || isActiveOwner(generationId)) {
                        _storageError.value = CONFLICT_ERROR_MESSAGE
                    }
                    false
                }

                is PendingResponseFlushResult.MissingPending -> {
                    false
                }

                is PendingResponseFlushResult.Failed -> {
                    repository.recordPendingResponseSaveFailure(
                        requestId = requestId,
                        errorCode = result.errorCode,
                        errorSummary = result.sanitizedReason,
                        updatedAt = System.currentTimeMillis(),
                    )
                    if (generationId == null || isActiveOwner(generationId)) {
                        _storageError.value = WRITE_ERROR_MESSAGE
                    }
                    false
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (conflict: MessageContentConflictException) {
            repository.recordPendingResponseSaveFailure(
                requestId = requestId,
                errorCode = "CONTENT_CONFLICT",
                errorSummary = "Existing message ID conflicts with pending response.",
                updatedAt = System.currentTimeMillis(),
            )
            if (generationId == null || isActiveOwner(generationId)) {
                _storageError.value = CONFLICT_ERROR_MESSAGE
            }
            false
        } catch (exception: Exception) {
            repository.recordPendingResponseSaveFailure(
                requestId = requestId,
                errorCode = "WRITE_FAILED",
                errorSummary = exception.javaClass.simpleName,
                updatedAt = System.currentTimeMillis(),
            )
            if (generationId == null || isActiveOwner(generationId)) {
                _storageError.value = WRITE_ERROR_MESSAGE
            }
            false
        }
    }

    private suspend fun saveMessageForGeneration(
        message: ChatMessage,
        generationId: Long,
        executionContext: FailedMessageExecutionContext? = null,
    ): Boolean {
        if (!isActiveOwner(generationId)) {
            return false
        }
        return try {
            chatRepository.saveMessageIdempotent(message)
            _failedMessageDetails.update { it - message.id }
            isActiveOwner(generationId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: MessageContentConflictException) {
            if (isActiveOwner(generationId)) {
                _storageError.value = CONFLICT_ERROR_MESSAGE
            }
            false
        } catch (_: Exception) {
            if (isActiveOwner(generationId)) {
                _failedMessages.update { current ->
                    if (current.any { it.id == message.id }) current else current + message
                }
                if (executionContext != null) {
                    _failedMessageDetails.update { current ->
                        current + (message.id to executionContext)
                    }
                }
                _storageError.value = WRITE_ERROR_MESSAGE
            }
            false
        }
    }

    private suspend fun saveRecoveryMessage(
        message: ChatMessage,
        executionContext: FailedMessageExecutionContext? = null,
    ): Boolean {
        return try {
            chatRepository.saveMessageIdempotent(message)
            _failedMessageDetails.update { it - message.id }
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: MessageContentConflictException) {
            _storageError.value = CONFLICT_ERROR_MESSAGE
            false
        } catch (_: Exception) {
            _failedMessages.update { current ->
                if (current.any { it.id == message.id }) current else current + message
            }
            if (executionContext != null) {
                _failedMessageDetails.update { current ->
                    current + (message.id to executionContext)
                }
            }
            _storageError.value = WRITE_ERROR_MESSAGE
            false
        }
    }

    private fun assistantMessageIdForRequest(requestId: String): String =
        AssistantMessageIds.forRequest(requestId)

    private fun PendingAssistantResponseRecord.toPendingResponseUi(): PendingAssistantResponseUi =
        PendingAssistantResponseUi(
            requestId = requestId,
            messageId = messageId,
            responsePreview = responseText,
            route = route?.let { raw -> ExecutionRoute.entries.firstOrNull { it.name == raw } },
            toolIds = toolIds,
            attemptCount = attemptCount,
            errorCode = lastErrorCode,
            errorSummary = lastErrorSummary,
            isContentConflict = lastErrorCode == "CONTENT_CONFLICT",
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    private fun TaskExecutionRecord.toLegacyMissingReplyUi(): LegacyMissingReplyUi =
        LegacyMissingReplyUi(
            requestId = requestId,
            toolIds = toolIds,
            route = route?.let { raw -> ExecutionRoute.entries.firstOrNull { it.name == raw } },
            updatedAt = updatedAt,
        )

    private data class RecoverySlice(
        val recoveryTasks: List<RecoveryTaskUi>,
        val acknowledgedAttentionTasks: List<RecoveryTaskUi>,
        val pendingAssistantResponses: List<PendingAssistantResponseUi>,
        val legacyMissingReplies: List<LegacyMissingReplyUi>,
    )

    private data class StatusSlice(
        val isProcessing: Boolean,
        val agentStatus: AgentUiStatus?,
        val streamingResponse: StreamingResponseState?,
        val pendingConfirmation: PendingConfirmationUi?,
        val lastRoutingMetadata: RoutingMetadata?
    )

    private fun TaskExecutionRecord.toRecoveryUi(): RecoveryTaskUi {
        val toolsLabel = toolIds.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "requested task"
        val title = when (status) {
            ExecutionTaskStatus.UNCERTAIN_OUTCOME -> "Uncertain side effect ($toolsLabel)"
            ExecutionTaskStatus.PARTIAL_FAILURE -> "Partial execution failure ($toolsLabel)"
            ExecutionTaskStatus.INTERRUPTED -> "Interrupted read-only task ($toolsLabel)"
            else -> "Execution notice ($toolsLabel)"
        }
        val baseMessage = when (status) {
            ExecutionTaskStatus.UNCERTAIN_OUTCOME ->
                errorSummary?.takeIf { it.isNotBlank() }
                    ?: "App stopped or storage failed while a side-effecting action may have run. Automatic retry is disabled."
            ExecutionTaskStatus.PARTIAL_FAILURE -> {
                val stepLine = buildString {
                    append("$completedStepCount of $stepCount step(s) completed")
                    if (completedStepIds.isNotEmpty()) {
                        append(" (completed: ${completedStepIds.joinToString(", ")})")
                    }
                    if (failedStepId != null) {
                        append(" • Failed: $failedStepId")
                        if (!errorCode.isNullOrBlank()) {
                            append(" [$errorCode]")
                        }
                    }
                }
                val detail = errorSummary?.takeIf { it.isNotBlank() }
                if (detail != null) "$stepLine. $detail" else stepLine
            }
            else ->
                errorSummary?.takeIf { it.isNotBlank() }
                    ?: "Task stopped before finishing. Because it is read-only, you can ask again if needed."
        }
        return RecoveryTaskUi(
            requestId = requestId,
            status = status,
            sideEffectClass = sideEffectClass,
            toolIds = toolIds,
            updatedAt = updatedAt,
            title = title,
            message = baseMessage,
            stepCount = stepCount,
            completedStepCount = completedStepCount,
            completedStepIds = completedStepIds,
            failedStepId = failedStepId,
            errorCode = errorCode,
            isDismissed = recoveryDismissed,
        )
    }

    private fun PendingConfirmation.toUi(): PendingConfirmationUi = PendingConfirmationUi(
        confirmationId = confirmationId,
        requestId = requestId,
        stepId = stepId,
        toolId = toolId,
        actionSummary = actionSummary,
        targetDisplayName = targetDisplayName,
        targetPackageName = targetPackageName,
        warningNote = warningNote,
        approveButtonLabel = approveButtonLabel,
    )

    private data class ErrorSlice(
        val validationError: String?,
        val storageError: String?,
        val failedMessages: List<ChatMessage>,
        val failedMessageDetails: Map<String, FailedMessageExecutionContext>,
        val lastFailureContext: FailureContext?,
    )

    companion object {
        const val EMPTY_MESSAGE_ERROR = "Message cannot be empty"
        const val READ_ERROR_MESSAGE = "Unable to load saved messages"
        const val WRITE_ERROR_MESSAGE = "Couldn't save message. Retry or restore below."
        const val CONFLICT_ERROR_MESSAGE = "Saved message conflict detected. Existing message preserved."

        fun provideFactory(
            chatRepository: ChatRepository,
            agentOrchestrator: AgentOrchestrator,
            telemetryLogger: (String) -> Unit = {},
            approvalCoordinator: ExecutionApprovalCoordinator? = null,
            taskExecutionRepository: TaskExecutionRepository? = null,
            startupRecoveryCoordinator: StartupRecoveryCoordinator? =
                taskExecutionRepository?.let { StartupRecoveryCoordinator(it) },
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatViewModel(
                    chatRepository = chatRepository,
                    agentOrchestrator = agentOrchestrator,
                    telemetryLogger = telemetryLogger,
                    approvalCoordinator = approvalCoordinator,
                    taskExecutionRepository = taskExecutionRepository,
                    startupRecoveryCoordinator = startupRecoveryCoordinator,
                )
            }
        }
    }
}
