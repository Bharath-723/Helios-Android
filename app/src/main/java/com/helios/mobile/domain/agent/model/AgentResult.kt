package com.helios.mobile.domain.agent.model

import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.RoutingDecision
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata

/**
 * Record of a single step that executed and passed result verification.
 */
data class CompletedStep(
    val stepId: String,
    val toolId: String,
    val output: String
)

/**
 * Categorized failure codes emitted by the orchestration engine.
 */
enum class AgentErrorCode {
    INVALID_REQUEST,
    INVALID_PLAN,
    EMPTY_PLAN,
    STEP_LIMIT_EXCEEDED,
    UNKNOWN_TOOL,
    CONFIRMATION_REQUIRED,
    POLICY_VIOLATION,
    TOOL_EXECUTION_FAILED,
    VERIFICATION_FAILED,
    INTERNAL_ERROR
}

/**
 * Structured error information explaining why orchestration failed.
 */
data class AgentError(
    val code: AgentErrorCode,
    val message: String,
    val failedStepId: String? = null
)

/**
 * Terminal outcome produced by [com.helios.mobile.domain.agent.orchestrator.AgentOrchestrator].
 */
sealed interface AgentResult {
    val requestId: String
    val completedSteps: List<CompletedStep>
    val routingMetadata: RoutingMetadata?

    data class Success(
        override val requestId: String,
        val planId: String,
        val output: String,
        override val completedSteps: List<CompletedStep>,
        override val routingMetadata: RoutingMetadata? = null
    ) : AgentResult

    data class Unsupported(
        override val requestId: String,
        val reason: String,
        val suggestedGuidance: String,
        override val completedSteps: List<CompletedStep> = emptyList(),
        override val routingMetadata: RoutingMetadata? = null
    ) : AgentResult

    data class Failure(
        override val requestId: String,
        val error: AgentError,
        override val completedSteps: List<CompletedStep> = emptyList(),
        override val routingMetadata: RoutingMetadata? = null
    ) : AgentResult
}

/**
 * Live progress events emitted during a single orchestration run.
 */
sealed interface AgentProgress {
    data object UnderstandingRequest : AgentProgress
    data object PlanningTask : AgentProgress
    data object RoutingTask : AgentProgress
    data class Routed(val decision: RoutingDecision) : AgentProgress
    data object ValidatingPlan : AgentProgress
    data class ExecutingStep(
        val stepIndex: Int,
        val totalSteps: Int,
        val toolId: String
    ) : AgentProgress

    data class ExecutingModel(
        val route: ExecutionRoute,
        val modelId: String,
        val isFallback: Boolean = false
    ) : AgentProgress

    data class ModelTokenDelta(
        val requestId: String,
        val route: ExecutionRoute,
        val modelId: String,
        val deltaText: String,
        val isFallback: Boolean = false,
    ) : AgentProgress

    data class VerifyingResult(
        val stepIndex: Int,
        val totalSteps: Int,
        val toolId: String
    ) : AgentProgress

    data class Completed(val result: AgentResult.Success) : AgentProgress
    data class Unsupported(val result: AgentResult.Unsupported) : AgentProgress
    data class Failed(val result: AgentResult.Failure) : AgentProgress
}
