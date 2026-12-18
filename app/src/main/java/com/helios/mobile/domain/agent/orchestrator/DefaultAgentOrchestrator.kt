package com.helios.mobile.domain.agent.orchestrator

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.execution.ToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.ToolExecutionOutcome
import com.helios.mobile.domain.agent.execution.UnavailableCloudModelExecutor
import com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor
import com.helios.mobile.domain.agent.memory.AssistantMessageIds
import com.helios.mobile.domain.agent.memory.DurableCompletionReconciliation
import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.memory.ExecutionTaskStatus
import com.helios.mobile.domain.agent.memory.MessageContentConflictException
import com.helios.mobile.domain.agent.memory.PendingAssistantResponseRecord
import com.helios.mobile.domain.agent.memory.StepExecutionRecord
import com.helios.mobile.domain.agent.memory.StepExecutionStatus
import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.FailureContext
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.ExecutionApprovalToken
import com.helios.mobile.domain.agent.policy.ExecutionPolicy
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import com.helios.mobile.domain.agent.routing.CahraRouter
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.OfflineDirectiveParser
import com.helios.mobile.domain.agent.routing.RequestAnalyzer
import com.helios.mobile.domain.agent.routing.RoutingContextProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.UnavailableNetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.tool.ToolRegistry
import com.helios.mobile.domain.agent.verification.DefaultModelResultVerifier
import com.helios.mobile.domain.agent.verification.ModelResultVerifier
import com.helios.mobile.domain.agent.verification.ModelVerificationResult
import com.helios.mobile.domain.agent.verification.ResultVerifier
import com.helios.mobile.domain.model.MessageRole
import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Default sequential implementation of [AgentOrchestrator] integrated with CAHRA routing.
 * Enforces bounded execution, fail-closed policy checks, cooperative cancellation,
 * single-collection safety per returned [Flow], and at-most-one authorized fallback attempt.
 */
class DefaultAgentOrchestrator(
    private val taskPlanner: TaskPlanner,
    private val toolRegistry: ToolRegistry,
    private val executionPolicy: ExecutionPolicy,
    private val resultVerifier: ResultVerifier,
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    private val requestAnalyzer: RequestAnalyzer = RuleBasedRequestAnalyzer(),
    private val cahraRouter: CahraRouter = DefaultCahraRouter(),
    private val routingContextProvider: RoutingContextProvider = DefaultRoutingContextProvider(
        localModelExecutor = UnavailableLocalModelExecutor(),
        cloudModelExecutor = UnavailableCloudModelExecutor(),
        networkStatusProvider = UnavailableNetworkStatusProvider()
    ),
    private val localModelExecutor: LocalModelExecutor = UnavailableLocalModelExecutor(),
    private val cloudModelExecutor: CloudModelExecutor = UnavailableCloudModelExecutor(),
    private val modelResultVerifier: ModelResultVerifier = DefaultModelResultVerifier(),
    private val taskExecutionRepository: TaskExecutionRepository? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val toolExecutionAdapter: ToolExecutionAdapter = DefaultToolExecutionAdapter(
        toolRegistry = toolRegistry,
        executionPolicy = executionPolicy,
        resultVerifier = resultVerifier,
        maxSteps = maxSteps,
        clockMs = clockMs,
        taskExecutionRepository = taskExecutionRepository,
    )
) : AgentOrchestrator {

    init {
        require(maxSteps > 0) { "maxSteps must be positive." }
    }

    override fun execute(request: AgentRequest): Flow<AgentProgress> {
        val started = AtomicBoolean(false)
        return flow {
            if (!started.compareAndSet(false, true)) {
                throw IllegalStateException(
                    "Orchestration flow for request '${request.id}' cannot be collected more than once."
                )
            }
            runOrchestration(request)
        }
    }

    override fun executeConfirmed(
        pendingConfirmation: PendingConfirmation,
        approvalToken: ExecutionApprovalToken,
    ): Flow<AgentProgress> {
        val started = AtomicBoolean(false)
        return flow {
            if (!started.compareAndSet(false, true)) {
                throw IllegalStateException(
                    "Confirmed execution flow for confirmation '${pendingConfirmation.confirmationId}' cannot be collected more than once."
                )
            }
            val result = toolExecutionAdapter.executeConfirmedStep(
                pendingConfirmation = pendingConfirmation,
                approvalToken = approvalToken,
                onProgress = { emit(it) }
            )
            emitTerminalResult(result)
        }
    }

    private suspend fun FlowCollector<AgentProgress>.runOrchestration(request: AgentRequest) {
        emit(AgentProgress.UnderstandingRequest)
        if (request.rawText.isBlank()) {
            emitFailure(
                requestId = request.id,
                code = AgentErrorCode.INVALID_REQUEST,
                message = "Request cannot be blank."
            )
            return
        }

        val directive = OfflineDirectiveParser.parse(request.rawText)
        val isExplicitOffline = request.explicitOfflineOnly || directive.explicitOfflineOnly
        if (directive.explicitOfflineOnly && directive.effectivePrompt.isBlank()) {
            emitFailure(
                requestId = request.id,
                code = AgentErrorCode.INVALID_REQUEST,
                message = "Please provide an instruction after the offline directive."
            )
            return
        }
        val effectiveRequest = if (directive.explicitOfflineOnly) {
            request.copy(
                rawText = directive.effectivePrompt,
                explicitOfflineOnly = true,
            )
        } else {
            request.copy(explicitOfflineOnly = isExplicitOffline)
        }

        try {
            taskExecutionRepository?.recordPlanningStarted(
                requestId = effectiveRequest.id,
                userMessageId = effectiveRequest.userMessageId,
                createdAt = clockMs(),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            emitFailure(
                requestId = effectiveRequest.id,
                code = AgentErrorCode.DURABLE_STATE_FAILURE,
                message = "Durable execution state could not be initialized."
            )
            return
        }

        var awaitingConfirmation = false
        try {
            emit(AgentProgress.PlanningTask)
            val planningResult = try {
                taskPlanner.plan(effectiveRequest)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                val message = exception.message?.takeIf { it.isNotBlank() }
                    ?: "Task planning failed unexpectedly."
                commitTerminalBestEffort(
                    requestId = effectiveRequest.id,
                    status = ExecutionTaskStatus.FAILED,
                    errorCode = AgentErrorCode.INTERNAL_ERROR.name,
                    errorSummary = message,
                )
                emitFailure(
                    requestId = effectiveRequest.id,
                    code = AgentErrorCode.INTERNAL_ERROR,
                    message = message
                )
                return
            }

            when (planningResult) {
                is PlanningResult.InvalidRequest -> {
                    commitTerminalBestEffort(
                        requestId = effectiveRequest.id,
                        status = ExecutionTaskStatus.FAILED,
                        errorCode = AgentErrorCode.INVALID_REQUEST.name,
                        errorSummary = planningResult.reason,
                    )
                    emitFailure(
                        requestId = effectiveRequest.id,
                        code = AgentErrorCode.INVALID_REQUEST,
                        message = planningResult.reason
                    )
                    return
                }

                is PlanningResult.Unsupported -> {
                    commitTerminalBestEffort(
                        requestId = effectiveRequest.id,
                        status = ExecutionTaskStatus.FAILED,
                        errorCode = "UNSUPPORTED",
                        errorSummary = planningResult.message,
                    )
                    emit(
                        AgentProgress.Unsupported(
                            AgentResult.Unsupported(
                                requestId = effectiveRequest.id,
                                reason = planningResult.message,
                                suggestedGuidance = planningResult.suggestedGuidance
                            )
                        )
                    )
                    return
                }

                is PlanningResult.Planned -> {
                    if (planningResult.plan.steps.isEmpty()) {
                        // Preserve empty-plan failure contract rather than routing an empty plan to models.
                        val result = toolExecutionAdapter.executePlan(
                            request = effectiveRequest,
                            plan = planningResult.plan,
                            routingMetadata = null,
                            onProgress = { emit(it) }
                        )
                        emitTerminalResult(result)
                        return
                    }
                }

                is PlanningResult.NoToolMatch,
                is PlanningResult.ClarificationNeeded -> Unit
            }

            emit(AgentProgress.RoutingTask)
            val routingRequest = requestAnalyzer.analyze(effectiveRequest, planningResult)
            val routingContext = routingContextProvider.currentContext()
            val decision = cahraRouter.route(routingRequest, routingContext)
            emit(AgentProgress.Routed(decision))

            when (decision.selectedRoute) {
                ExecutionRoute.TOOL_EXECUTION -> {
                    val planned = planningResult as? PlanningResult.Planned
                    if (planned == null) {
                        commitTerminalBestEffort(
                            requestId = effectiveRequest.id,
                            status = ExecutionTaskStatus.FAILED,
                            errorCode = AgentErrorCode.INVALID_PLAN.name,
                            errorSummary = "CAHRA selected TOOL_EXECUTION without deterministic plan.",
                        )
                        emitFailure(
                            requestId = effectiveRequest.id,
                            code = AgentErrorCode.INVALID_PLAN,
                            message = "CAHRA selected TOOL_EXECUTION but no deterministic plan was produced.",
                            routingMetadata = RoutingMetadata(
                                decision = decision,
                                actualRoute = ExecutionRoute.TOOL_EXECUTION,
                                actualExecutorId = null,
                                fallbackOccurred = false
                            )
                        )
                        return
                    }
                    val metadata = RoutingMetadata(
                        decision = decision,
                        actualRoute = ExecutionRoute.TOOL_EXECUTION,
                        actualExecutorId = planned.plan.steps.joinToString(",") { it.toolId },
                        fallbackOccurred = false
                    )
                    when (
                        val outcome = toolExecutionAdapter.executePlanOrRequestConfirmation(
                            request = effectiveRequest,
                            plan = planned.plan,
                            routingMetadata = metadata,
                            onProgress = { progress ->
                                if (progress is AgentProgress.ConfirmationRequired) {
                                    awaitingConfirmation = true
                                }
                                emit(progress)
                            }
                        )
                    ) {
                        is ToolExecutionOutcome.Finished -> emitTerminalResult(outcome.result)
                        is ToolExecutionOutcome.AwaitingConfirmation -> {
                            awaitingConfirmation = true
                        }
                    }
                }

                ExecutionRoute.LOCAL_MODEL,
                ExecutionRoute.CLOUD_MODEL -> {
                    if (effectiveRequest.explicitOfflineOnly &&
                        decision.selectedRoute == ExecutionRoute.CLOUD_MODEL
                    ) {
                        val metadata = RoutingMetadata(
                            decision = decision,
                            actualRoute = ExecutionRoute.CLOUD_MODEL,
                            actualExecutorId = null,
                            fallbackOccurred = false,
                        )
                        commitTerminalBestEffort(
                            requestId = effectiveRequest.id,
                            status = ExecutionTaskStatus.FAILED,
                            errorCode = AgentErrorCode.POLICY_VIOLATION.name,
                            errorSummary = "Explicit offline directive blocked cloud execution.",
                        )
                        emitFailure(
                            requestId = effectiveRequest.id,
                            code = AgentErrorCode.POLICY_VIOLATION,
                            message = "Explicit offline directive prohibits cloud execution.",
                            routingMetadata = metadata,
                        )
                        return
                    }
                    val stepId = "model-${decision.selectedRoute.name.lowercase()}"
                    val stepRecord = StepExecutionRecord(
                        stepId = stepId,
                        requestId = effectiveRequest.id,
                        stepIndex = 0,
                        toolId = decision.selectedRoute.name,
                        sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                        status = StepExecutionStatus.EXECUTING,
                        sanitizedSummary = null,
                        errorCode = null,
                        updatedAt = clockMs(),
                    )
                    try {
                        taskExecutionRepository?.beginWriteAheadExecution(
                            requestId = effectiveRequest.id,
                            userMessageId = effectiveRequest.userMessageId,
                            route = decision.selectedRoute.name,
                            sideEffectClass = ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT,
                            steps = listOf(stepRecord),
                            updatedAt = clockMs(),
                        )
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        emitFailure(
                            requestId = effectiveRequest.id,
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            message = "Durable execution state could not be recorded before model inference.",
                            routingMetadata = RoutingMetadata(
                                decision = decision,
                                actualRoute = decision.selectedRoute,
                                actualExecutorId = null,
                                fallbackOccurred = false,
                            ),
                        )
                        return
                    }
                    executeModelWithApprovedFallback(effectiveRequest, decision, stepId)
                }

                ExecutionRoute.CLARIFICATION -> {
                    val metadata = RoutingMetadata(
                        decision = decision,
                        actualRoute = ExecutionRoute.CLARIFICATION,
                        actualExecutorId = null,
                        fallbackOccurred = false
                    )
                    commitTerminalBestEffort(
                        requestId = effectiveRequest.id,
                        status = ExecutionTaskStatus.FAILED,
                        errorCode = ExecutionRoute.CLARIFICATION.name,
                        errorSummary = decision.explanation,
                    )
                    emit(
                        AgentProgress.Unsupported(
                            AgentResult.Unsupported(
                                requestId = effectiveRequest.id,
                                reason = decision.explanation,
                                suggestedGuidance = "Please clarify what you would like HELIOS to do.",
                                routingMetadata = metadata
                            )
                        )
                    )
                }

                ExecutionRoute.UNSUPPORTED -> {
                    val metadata = RoutingMetadata(
                        decision = decision,
                        actualRoute = ExecutionRoute.UNSUPPORTED,
                        actualExecutorId = null,
                        fallbackOccurred = false
                    )
                    val baseReason = (planningResult as? PlanningResult.NoToolMatch)?.reason
                        ?: decision.explanation
                    commitTerminalBestEffort(
                        requestId = effectiveRequest.id,
                        status = ExecutionTaskStatus.FAILED,
                        errorCode = ExecutionRoute.UNSUPPORTED.name,
                        errorSummary = baseReason,
                    )
                    emit(
                        AgentProgress.Unsupported(
                            AgentResult.Unsupported(
                                requestId = effectiveRequest.id,
                                reason = "$baseReason No local or cloud model route is eligible right now.",
                                suggestedGuidance = "Right now I can only describe my capabilities. Try asking \"What can you do?\".",
                                routingMetadata = metadata
                            )
                        )
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            if (!awaitingConfirmation) {
                withContext(NonCancellable) {
                    commitTerminalBestEffort(
                        requestId = effectiveRequest.id,
                        status = ExecutionTaskStatus.CANCELLED,
                        errorCode = "CANCELLED",
                        errorSummary = "Request cancelled.",
                    )
                }
            }
            throw cancellation
        }
    }

    private suspend fun FlowCollector<AgentProgress>.executeModelWithApprovedFallback(
        request: AgentRequest,
        decision: RoutingDecision,
        modelStepId: String,
    ) {
        val primaryRoute = decision.selectedRoute
        val primaryOutcome = executeSingleModelRoute(request, primaryRoute, isFallback = false)

        if (primaryOutcome is ModelAttemptOutcome.Success) {
            val metadata = RoutingMetadata(
                decision = decision,
                actualRoute = primaryRoute,
                actualExecutorId = primaryOutcome.modelId,
                fallbackOccurred = false
            )
            commitModelCompletionAndEmit(
                request = request,
                modelStepId = modelStepId,
                planId = "route-${primaryRoute.name.lowercase()}",
                completedStepId = "model-${primaryRoute.name.lowercase()}",
                modelId = primaryOutcome.modelId,
                route = primaryRoute,
                output = primaryOutcome.output,
                metadata = metadata,
                summary = "${primaryOutcome.modelId} completed",
            )
            return
        }

        val primaryError = (primaryOutcome as ModelAttemptOutcome.Failure).error
        val fallbackEligibility = decision.fallbackEligibility
        if (fallbackEligibility !is FallbackEligibility.Eligible) {
            val metadata = RoutingMetadata(
                decision = decision,
                actualRoute = primaryRoute,
                actualExecutorId = primaryOutcome.modelId,
                fallbackOccurred = false
            )
            recordModelFailureBestEffort(
                requestId = request.id,
                stepId = modelStepId,
                summary = "${primaryRoute.name} failed",
                errorCode = primaryError.code.name,
                errorSummary = primaryError.message,
            )
            emit(
                AgentProgress.Failed(
                    AgentResult.Failure(
                        requestId = request.id,
                        error = primaryError,
                        routingMetadata = metadata,
                        failureContext = FailureContext(
                            code = primaryError.code,
                            originatingRoute = primaryRoute,
                            fallbackAttempted = false,
                            retryEligible = true,
                        )
                    )
                )
            )
            return
        }

        val fallbackRoute = fallbackEligibility.fallbackRoute
        if (fallbackRoute != ExecutionRoute.LOCAL_MODEL && fallbackRoute != ExecutionRoute.CLOUD_MODEL) {
            val metadata = RoutingMetadata(
                decision = decision,
                actualRoute = primaryRoute,
                actualExecutorId = primaryOutcome.modelId,
                fallbackOccurred = false
            )
            recordModelFailureBestEffort(
                requestId = request.id,
                stepId = modelStepId,
                summary = "${primaryRoute.name} failed",
                errorCode = primaryError.code.name,
                errorSummary = primaryError.message,
            )
            emit(
                AgentProgress.Failed(
                    AgentResult.Failure(
                        requestId = request.id,
                        error = primaryError,
                        routingMetadata = metadata,
                        failureContext = FailureContext(
                            code = primaryError.code,
                            originatingRoute = primaryRoute,
                            fallbackAttempted = false,
                            retryEligible = true,
                        )
                    )
                )
            )
            return
        }

        // At most one approved fallback attempt; partial primary output was never emitted.
        val fallbackOutcome = executeSingleModelRoute(request, fallbackRoute, isFallback = true)
        when (fallbackOutcome) {
            is ModelAttemptOutcome.Success -> {
                val metadata = RoutingMetadata(
                    decision = decision,
                    actualRoute = fallbackRoute,
                    actualExecutorId = fallbackOutcome.modelId,
                    fallbackOccurred = true
                )
                commitModelCompletionAndEmit(
                    request = request,
                    modelStepId = modelStepId,
                    planId = "route-${fallbackRoute.name.lowercase()}-fallback",
                    completedStepId = "model-${fallbackRoute.name.lowercase()}-fallback",
                    modelId = fallbackOutcome.modelId,
                    route = fallbackRoute,
                    output = fallbackOutcome.output,
                    metadata = metadata,
                    summary = "${fallbackOutcome.modelId} completed (fallback)",
                )
            }

            is ModelAttemptOutcome.Failure -> {
                val metadata = RoutingMetadata(
                    decision = decision,
                    actualRoute = fallbackRoute,
                    actualExecutorId = fallbackOutcome.modelId,
                    fallbackOccurred = true
                )
                val combinedMessage = "Primary ($primaryRoute) failed: ${primaryError.message}. " +
                    "Fallback ($fallbackRoute) failed: ${fallbackOutcome.error.message}"
                recordModelFailureBestEffort(
                    requestId = request.id,
                    stepId = modelStepId,
                    summary = "${fallbackRoute.name} fallback failed",
                    errorCode = fallbackOutcome.error.code.name,
                    errorSummary = combinedMessage,
                )
                emit(
                    AgentProgress.Failed(
                        AgentResult.Failure(
                            requestId = request.id,
                            error = AgentError(
                                code = fallbackOutcome.error.code,
                                message = combinedMessage
                            ),
                            routingMetadata = metadata,
                            failureContext = FailureContext(
                                code = fallbackOutcome.error.code,
                                originatingRoute = fallbackRoute,
                                fallbackAttempted = true,
                                retryEligible = true,
                            )
                        )
                    )
                )
            }
        }
    }

    private suspend fun FlowCollector<AgentProgress>.executeSingleModelRoute(
        request: AgentRequest,
        route: ExecutionRoute,
        isFallback: Boolean
    ): ModelAttemptOutcome {
        if (request.explicitOfflineOnly && route == ExecutionRoute.CLOUD_MODEL) {
            return ModelAttemptOutcome.Failure(
                modelId = null,
                error = AgentError(
                    code = AgentErrorCode.POLICY_VIOLATION,
                    message = "Explicit offline directive prohibits cloud execution."
                )
            )
        }
        val availability = when (route) {
            ExecutionRoute.LOCAL_MODEL -> localModelExecutor.availability()
            ExecutionRoute.CLOUD_MODEL -> cloudModelExecutor.availability()
            else -> ModelAvailability.Unavailable("Unsupported model route: $route")
        }

        if (availability !is ModelAvailability.Available) {
            val unavailableReason = (availability as ModelAvailability.Unavailable).reason
            return ModelAttemptOutcome.Failure(
                modelId = null,
                error = AgentError(
                    code = AgentErrorCode.TOOL_EXECUTION_FAILED,
                    message = unavailableReason
                )
            )
        }

        val expectedModelId = availability.modelId
        emit(
            AgentProgress.ExecutingModel(
                route = route,
                modelId = expectedModelId,
                isFallback = isFallback
            )
        )

        val rawResult = try {
            var terminalResult: ModelExecutionResult? = null
            val modelStream = when (route) {
                ExecutionRoute.LOCAL_MODEL -> localModelExecutor.executeStream(request)
                ExecutionRoute.CLOUD_MODEL -> cloudModelExecutor.executeStream(request)
                else -> kotlinx.coroutines.flow.flowOf(
                    ModelStreamEvent.Failure(
                        ModelExecutionResult.Failure(request.id, null, "Invalid model route.")
                    )
                )
            }
            modelStream.collect { event ->
                when (event) {
                    is ModelStreamEvent.TokenChunk -> {
                        if (event.requestId == request.id &&
                            event.modelId == expectedModelId &&
                            event.text.isNotEmpty()
                        ) {
                            emit(
                                AgentProgress.ModelTokenDelta(
                                    requestId = request.id,
                                    route = route,
                                    modelId = expectedModelId,
                                    deltaText = event.text,
                                    isFallback = isFallback,
                                )
                            )
                        }
                    }

                    is ModelStreamEvent.Completed -> {
                        terminalResult = event.result
                    }

                    is ModelStreamEvent.Failure -> {
                        terminalResult = event.result
                    }
                }
            }
            terminalResult ?: ModelExecutionResult.Failure(
                requestId = request.id,
                modelId = expectedModelId,
                reason = "Model '$expectedModelId' ended without a terminal completion or failure event."
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            ModelExecutionResult.Failure(
                requestId = request.id,
                modelId = expectedModelId,
                reason = exception.message?.takeIf { it.isNotBlank() }
                    ?: "Model '$expectedModelId' threw an unexpected exception."
            )
        }

        return when (val verified = modelResultVerifier.verify(request.id, expectedModelId, rawResult)) {
            is ModelVerificationResult.Verified -> ModelAttemptOutcome.Success(
                modelId = verified.modelId,
                output = verified.output
            )

            is ModelVerificationResult.Rejected -> ModelAttemptOutcome.Failure(
                modelId = expectedModelId,
                error = verified.error
            )
        }
    }

    private suspend fun FlowCollector<AgentProgress>.emitTerminalResult(result: AgentResult) {
        when (result) {
            is AgentResult.Success -> emit(AgentProgress.Completed(result))
            is AgentResult.Unsupported -> emit(AgentProgress.Unsupported(result))
            is AgentResult.Failure -> emit(AgentProgress.Failed(result))
        }
    }

    private suspend fun FlowCollector<AgentProgress>.emitFailure(
        requestId: String,
        code: AgentErrorCode,
        message: String,
        failedStepId: String? = null,
        completedSteps: List<CompletedStep> = emptyList(),
        routingMetadata: RoutingMetadata? = null
    ) {
        emit(
            AgentProgress.Failed(
                AgentResult.Failure(
                    requestId = requestId,
                    error = AgentError(
                        code = code,
                        message = message,
                        failedStepId = failedStepId
                    ),
                    completedSteps = completedSteps,
                    routingMetadata = routingMetadata,
                    failureContext = FailureContext(
                        code = code,
                        originatingRoute = routingMetadata?.actualRoute,
                        fallbackAttempted = routingMetadata?.fallbackOccurred == true,
                        failedStepId = failedStepId,
                        completedStepsCount = completedSteps.size,
                        retryEligible = false,
                    )
                )
            )
        )
    }

    private suspend fun commitTerminalBestEffort(
        requestId: String,
        status: ExecutionTaskStatus,
        errorCode: String?,
        errorSummary: String?,
    ) {
        val repository = taskExecutionRepository ?: return
        runCatching {
            repository.commitTerminalStatus(
                requestId = requestId,
                targetStatus = status,
                errorCode = errorCode,
                errorSummary = errorSummary,
                updatedAt = clockMs(),
            )
        }
    }

    private suspend fun FlowCollector<AgentProgress>.commitModelCompletionAndEmit(
        request: AgentRequest,
        modelStepId: String,
        planId: String,
        completedStepId: String,
        modelId: String,
        route: ExecutionRoute,
        output: String,
        metadata: RoutingMetadata,
        summary: String,
    ) {
        val repository = taskExecutionRepository
        if (repository != null) {
            val now = clockMs()
            val pendingResponse = PendingAssistantResponseRecord(
                requestId = request.id,
                messageId = AssistantMessageIds.forRequest(request.id),
                userMessageId = request.userMessageId,
                responseText = output,
                role = MessageRole.ASSISTANT,
                route = route.name,
                toolIds = listOf(modelId),
                createdAt = now,
                updatedAt = now,
            )
            try {
                repository.commitCompletedWithPendingResponse(
                    requestId = request.id,
                    pendingResponse = pendingResponse,
                    completedStepId = modelStepId,
                    completedStepSummary = summary,
                    completedStepCount = 1,
                    updatedAt = now,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (conflict: MessageContentConflictException) {
                emitFailure(
                    requestId = request.id,
                    code = AgentErrorCode.DURABLE_STATE_FAILURE,
                    message = conflict.message ?: "Conflicting durable response exists for completed task.",
                    failedStepId = modelStepId,
                    routingMetadata = metadata,
                )
                return
            } catch (_: Exception) {
                val reconciliation = try {
                    repository.reconcileCompletedOutcome(request.id, pendingResponse)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (exception: Exception) {
                    DurableCompletionReconciliation.Inconclusive(
                        requestId = request.id,
                        messageId = pendingResponse.messageId,
                        reason = exception.message ?: exception.javaClass.simpleName,
                    )
                }
                when (reconciliation) {
                    is DurableCompletionReconciliation.ExactMatch -> Unit

                    is DurableCompletionReconciliation.ConflictingDurableRecord -> {
                        emitFailure(
                            requestId = request.id,
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            message = reconciliation.reason,
                            failedStepId = modelStepId,
                            routingMetadata = metadata,
                        )
                        return
                    }

                    is DurableCompletionReconciliation.MissingDurableResponse -> {
                        if (reconciliation.taskStatus != ExecutionTaskStatus.COMPLETED) {
                            recordModelFailureBestEffort(
                                requestId = request.id,
                                stepId = modelStepId,
                                summary = "${route.name} ledger save failed",
                                errorCode = AgentErrorCode.DURABLE_STATE_FAILURE.name,
                                errorSummary = "Model completed, but durable completion persistence failed.",
                            )
                        }
                        emitFailure(
                            requestId = request.id,
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            message = if (reconciliation.taskStatus == ExecutionTaskStatus.COMPLETED) {
                                reconciliation.reason
                            } else {
                                "Model '$modelId' responded, but durable completion persistence failed."
                            },
                            failedStepId = modelStepId,
                            routingMetadata = metadata,
                        )
                        return
                    }

                    is DurableCompletionReconciliation.Inconclusive -> {
                        emitFailure(
                            requestId = request.id,
                            code = AgentErrorCode.DURABLE_STATE_FAILURE,
                            message = "Model '$modelId' responded, but durable completion verification could not read database state.",
                            failedStepId = modelStepId,
                            routingMetadata = metadata,
                        )
                        return
                    }
                }
            }
        }
        emit(
            AgentProgress.Completed(
                AgentResult.Success(
                    requestId = request.id,
                    planId = planId,
                    output = output,
                    completedSteps = listOf(
                        CompletedStep(
                            stepId = completedStepId,
                            toolId = modelId,
                            output = output,
                        )
                    ),
                    routingMetadata = metadata,
                )
            )
        )
    }

    private suspend fun recordModelFailureBestEffort(
        requestId: String,
        stepId: String,
        summary: String,
        errorCode: String?,
        errorSummary: String?,
    ) {
        val repository = taskExecutionRepository ?: return
        runCatching {
            repository.recordStepResult(
                requestId = requestId,
                stepId = stepId,
                status = StepExecutionStatus.FAILED,
                completedStepCount = 0,
                sanitizedSummary = summary,
                errorCode = errorCode,
                updatedAt = clockMs(),
            )
            repository.commitTerminalStatus(
                requestId = requestId,
                targetStatus = ExecutionTaskStatus.FAILED,
                completedStepCount = 0,
                errorCode = errorCode,
                errorSummary = errorSummary,
                updatedAt = clockMs(),
            )
        }
    }

    private sealed interface ModelAttemptOutcome {
        data class Success(val modelId: String, val output: String) : ModelAttemptOutcome
        data class Failure(val modelId: String?, val error: AgentError) : ModelAttemptOutcome
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 5
    }
}
