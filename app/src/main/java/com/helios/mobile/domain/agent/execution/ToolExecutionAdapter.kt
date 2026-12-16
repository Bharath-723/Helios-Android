package com.helios.mobile.domain.agent.execution

import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.policy.ExecutionPolicy
import com.helios.mobile.domain.agent.policy.PolicyDecision
import com.helios.mobile.domain.agent.routing.model.RoutingMetadata
import com.helios.mobile.domain.agent.tool.ToolRegistry
import com.helios.mobile.domain.agent.tool.ToolResult
import com.helios.mobile.domain.agent.verification.ResultVerifier
import com.helios.mobile.domain.agent.verification.VerificationResult
import kotlinx.coroutines.CancellationException

/**
 * Executes a deterministic [TaskPlan] through M4's policy validation, sequential tool
 * invocation, and result verification rules.
 */
interface ToolExecutionAdapter {
    suspend fun executePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult
}

class DefaultToolExecutionAdapter(
    private val toolRegistry: ToolRegistry,
    private val executionPolicy: ExecutionPolicy,
    private val resultVerifier: ResultVerifier,
    private val maxSteps: Int
) : ToolExecutionAdapter {

    init {
        require(maxSteps > 0) { "maxSteps must be positive." }
    }

    override suspend fun executePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?,
        onProgress: suspend (AgentProgress) -> Unit
    ): AgentResult {
        onProgress(AgentProgress.ValidatingPlan)

        validatePlan(request, plan, routingMetadata)?.let { failure ->
            return failure
        }

        val completedSteps = mutableListOf<CompletedStep>()
        val totalSteps = plan.steps.size

        for ((index, step) in plan.steps.withIndex()) {
            val stepNumber = index + 1
            val tool = toolRegistry.findTool(step.toolId)
            when (val decision = executionPolicy.validateStep(step, tool)) {
                is PolicyDecision.Allowed -> Unit
                is PolicyDecision.Denied -> {
                    return AgentResult.Failure(
                        requestId = request.id,
                        error = AgentError(
                            code = decision.code,
                            message = decision.reason,
                            failedStepId = step.id
                        ),
                        completedSteps = completedSteps.toList(),
                        routingMetadata = routingMetadata
                    )
                }
            }

            onProgress(
                AgentProgress.ExecutingStep(
                    stepIndex = stepNumber,
                    totalSteps = totalSteps,
                    toolId = step.toolId
                )
            )

            val toolResult = try {
                requireNotNull(tool).execute(stepId = step.id, input = step.input)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                ToolResult.Failure(
                    stepId = step.id,
                    toolId = step.toolId,
                    reason = exception.message?.takeIf { it.isNotBlank() }
                        ?: "Tool '${step.toolId}' threw an unexpected exception."
                )
            }

            onProgress(
                AgentProgress.VerifyingResult(
                    stepIndex = stepNumber,
                    totalSteps = totalSteps,
                    toolId = step.toolId
                )
            )

            when (val verification = resultVerifier.verify(step, tool, toolResult)) {
                is VerificationResult.Verified -> completedSteps.add(verification.completedStep)
                is VerificationResult.Rejected -> {
                    return AgentResult.Failure(
                        requestId = request.id,
                        error = verification.error,
                        completedSteps = completedSteps.toList(),
                        routingMetadata = routingMetadata
                    )
                }
            }
        }

        return AgentResult.Success(
            requestId = request.id,
            planId = plan.id,
            output = completedSteps.last().output,
            completedSteps = completedSteps.toList(),
            routingMetadata = routingMetadata
        )
    }

    private fun validatePlan(
        request: AgentRequest,
        plan: TaskPlan,
        routingMetadata: RoutingMetadata?
    ): AgentResult.Failure? {
        if (plan.requestId != request.id) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Task plan request ID does not match the active request."
                ),
                routingMetadata = routingMetadata
            )
        }

        if (plan.steps.isEmpty()) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.EMPTY_PLAN,
                    message = "Task plan contains no executable steps."
                ),
                routingMetadata = routingMetadata
            )
        }

        if (plan.steps.size > maxSteps) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.STEP_LIMIT_EXCEEDED,
                    message = "Task plan has ${plan.steps.size} steps, exceeding the maximum of $maxSteps."
                ),
                routingMetadata = routingMetadata
            )
        }

        val uniqueStepIds = plan.steps.map { it.id }.toSet()
        if (uniqueStepIds.size != plan.steps.size) {
            return AgentResult.Failure(
                requestId = request.id,
                error = AgentError(
                    code = AgentErrorCode.INVALID_PLAN,
                    message = "Task plan contains duplicate step IDs."
                ),
                routingMetadata = routingMetadata
            )
        }

        for (step in plan.steps) {
            val tool = toolRegistry.findTool(step.toolId)
            val decision = executionPolicy.validateStep(step, tool)
            if (decision is PolicyDecision.Denied) {
                return AgentResult.Failure(
                    requestId = request.id,
                    error = AgentError(
                        code = decision.code,
                        message = decision.reason,
                        failedStepId = step.id
                    ),
                    routingMetadata = routingMetadata
                )
            }
        }

        return null
    }
}
