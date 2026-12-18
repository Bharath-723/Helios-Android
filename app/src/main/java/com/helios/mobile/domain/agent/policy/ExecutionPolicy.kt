package com.helios.mobile.domain.agent.policy

import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.tool.AgentTool

/**
 * Policy evaluation outcome for a single planned step.
 */
sealed interface PolicyDecision {
    data object Allowed : PolicyDecision
    data class Denied(
        val code: AgentErrorCode,
        val reason: String
    ) : PolicyDecision
}

/**
 * Enforces execution safety rules before any tool is invoked.
 */
interface ExecutionPolicy {
    fun validateStep(step: PlanStep, registeredTool: AgentTool?): PolicyDecision

    fun validateAuthorizedStep(
        requestId: String,
        step: PlanStep,
        registeredTool: AgentTool?,
        approval: ExecutionApprovalToken?,
        approvalCoordinator: ExecutionApprovalCoordinator?,
    ): PolicyDecision = validateStep(step, registeredTool)
}

/**
 * M4 fail-closed execution policy.
 * - Rejects unregistered tools.
 * - Rejects any step or tool requiring user confirmation (no approval UI exists yet in M4).
 * - Enforces risk limits strictly from the registered tool's trusted metadata.
 */
class DefaultExecutionPolicy : ExecutionPolicy {

    override fun validateStep(step: PlanStep, registeredTool: AgentTool?): PolicyDecision {
        if (step.id.isBlank()) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.INVALID_PLAN,
                reason = "Plan step ID must not be blank."
            )
        }

        if (registeredTool == null) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.UNKNOWN_TOOL,
                reason = "Tool '${step.toolId}' is not registered in the allowlist."
            )
        }

        if (step.requiresConfirmation || registeredTool.requiresConfirmation) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                reason = "Tool '${registeredTool.id}' requires user confirmation, which is not yet available."
            )
        }

        if (registeredTool.riskLevel == RiskLevel.MEDIUM || registeredTool.riskLevel == RiskLevel.HIGH) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                reason = "Tool '${registeredTool.id}' (${registeredTool.riskLevel}) cannot run without user approval."
            )
        }

        return PolicyDecision.Allowed
    }

    override fun validateAuthorizedStep(
        requestId: String,
        step: PlanStep,
        registeredTool: AgentTool?,
        approval: ExecutionApprovalToken?,
        approvalCoordinator: ExecutionApprovalCoordinator?,
    ): PolicyDecision {
        if (step.id.isBlank()) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.INVALID_PLAN,
                reason = "Plan step ID must not be blank."
            )
        }

        if (registeredTool == null) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.UNKNOWN_TOOL,
                reason = "Tool '${step.toolId}' is not registered in the allowlist."
            )
        }

        if (registeredTool.riskLevel == RiskLevel.HIGH) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                reason = "Tool '${registeredTool.id}' (${registeredTool.riskLevel}) is blocked by execution policy."
            )
        }

        val needsApproval = step.requiresConfirmation ||
            registeredTool.requiresConfirmation ||
            registeredTool.riskLevel == RiskLevel.MEDIUM

        if (!needsApproval) {
            return PolicyDecision.Allowed
        }

        if (approvalCoordinator == null) {
            return PolicyDecision.Denied(
                code = AgentErrorCode.CONFIRMATION_REQUIRED,
                reason = "Tool '${registeredTool.id}' requires user confirmation, which is unavailable."
            )
        }

        return approvalCoordinator.consumeAuthorizedApproval(
            token = approval,
            requestId = requestId,
            step = step,
            registeredTool = registeredTool,
        )
    }
}
