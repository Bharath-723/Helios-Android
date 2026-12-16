package com.helios.mobile.domain.agent.orchestrator

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.execution.ToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.UnavailableCloudModelExecutor
import com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor
import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.ExecutionPolicy
import com.helios.mobile.domain.agent.routing.CahraRouter
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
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
    private val toolExecutionAdapter: ToolExecutionAdapter = DefaultToolExecutionAdapter(
        toolRegistry = toolRegistry,
        executionPolicy = executionPolicy,
        resultVerifier = resultVerifier,
        maxSteps = maxSteps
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

        emit(AgentProgress.PlanningTask)
        val planningResult = try {
            taskPlanner.plan(request)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            emitFailure(
                requestId = request.id,
                code = AgentErrorCode.INTERNAL_ERROR,
                message = exception.message?.takeIf { it.isNotBlank() }
                    ?: "Task planning failed unexpectedly."
            )
            return
        }

        when (planningResult) {
            is PlanningResult.InvalidRequest -> {
                emitFailure(
                    requestId = request.id,
                    code = AgentErrorCode.INVALID_REQUEST,
                    message = planningResult.reason
                )
                return
            }

            is PlanningResult.Unsupported -> {
                emit(
                    AgentProgress.Unsupported(
                        AgentResult.Unsupported(
                            requestId = request.id,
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
                        request = request,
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
        val routingRequest = requestAnalyzer.analyze(request, planningResult)
        val routingContext = routingContextProvider.currentContext()
        val decision = cahraRouter.route(routingRequest, routingContext)
        emit(AgentProgress.Routed(decision))

        when (decision.selectedRoute) {
            ExecutionRoute.TOOL_EXECUTION -> {
                val planned = planningResult as? PlanningResult.Planned
                if (planned == null) {
                    emitFailure(
                        requestId = request.id,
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
                val result = toolExecutionAdapter.executePlan(
                    request = request,
                    plan = planned.plan,
                    routingMetadata = metadata,
                    onProgress = { emit(it) }
                )
                emitTerminalResult(result)
            }

            ExecutionRoute.LOCAL_MODEL,
            ExecutionRoute.CLOUD_MODEL -> {
                executeModelWithApprovedFallback(request, decision)
            }

            ExecutionRoute.CLARIFICATION -> {
                val metadata = RoutingMetadata(
                    decision = decision,
                    actualRoute = ExecutionRoute.CLARIFICATION,
                    actualExecutorId = null,
                    fallbackOccurred = false
                )
                emit(
                    AgentProgress.Unsupported(
                        AgentResult.Unsupported(
                            requestId = request.id,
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
                emit(
                    AgentProgress.Unsupported(
                        AgentResult.Unsupported(
                            requestId = request.id,
                            reason = "$baseReason No local or cloud model route is eligible right now.",
                            suggestedGuidance = "Right now I can only describe my capabilities. Try asking \"What can you do?\".",
                            routingMetadata = metadata
                        )
                    )
                )
            }
        }
    }

    private suspend fun FlowCollector<AgentProgress>.executeModelWithApprovedFallback(
        request: AgentRequest,
        decision: RoutingDecision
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
            emit(
                AgentProgress.Completed(
                    AgentResult.Success(
                        requestId = request.id,
                        planId = "route-${primaryRoute.name.lowercase()}",
                        output = primaryOutcome.output,
                        completedSteps = listOf(
                            CompletedStep(
                                stepId = "model-${primaryRoute.name.lowercase()}",
                                toolId = primaryOutcome.modelId,
                                output = primaryOutcome.output
                            )
                        ),
                        routingMetadata = metadata
                    )
                )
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
            emit(
                AgentProgress.Failed(
                    AgentResult.Failure(
                        requestId = request.id,
                        error = primaryError,
                        routingMetadata = metadata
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
            emit(
                AgentProgress.Failed(
                    AgentResult.Failure(
                        requestId = request.id,
                        error = primaryError,
                        routingMetadata = metadata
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
                emit(
                    AgentProgress.Completed(
                        AgentResult.Success(
                            requestId = request.id,
                            planId = "route-${fallbackRoute.name.lowercase()}-fallback",
                            output = fallbackOutcome.output,
                            completedSteps = listOf(
                                CompletedStep(
                                    stepId = "model-${fallbackRoute.name.lowercase()}-fallback",
                                    toolId = fallbackOutcome.modelId,
                                    output = fallbackOutcome.output
                                )
                            ),
                            routingMetadata = metadata
                        )
                    )
                )
            }

            is ModelAttemptOutcome.Failure -> {
                val metadata = RoutingMetadata(
                    decision = decision,
                    actualRoute = fallbackRoute,
                    actualExecutorId = fallbackOutcome.modelId,
                    fallbackOccurred = true
                )
                emit(
                    AgentProgress.Failed(
                        AgentResult.Failure(
                            requestId = request.id,
                            error = AgentError(
                                code = fallbackOutcome.error.code,
                                message = "Primary ($primaryRoute) failed: ${primaryError.message}. " +
                                    "Fallback ($fallbackRoute) failed: ${fallbackOutcome.error.message}"
                            ),
                            routingMetadata = metadata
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
                    routingMetadata = routingMetadata
                )
            )
        )
    }

    private sealed interface ModelAttemptOutcome {
        data class Success(val modelId: String, val output: String) : ModelAttemptOutcome
        data class Failure(val modelId: String?, val error: AgentError) : ModelAttemptOutcome
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 5
    }
}
