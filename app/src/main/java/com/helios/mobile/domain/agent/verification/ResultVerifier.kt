package com.helios.mobile.domain.agent.verification

import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.tool.AgentTool
import com.helios.mobile.domain.agent.tool.ToolResult

/**
 * Outcome of verifying an executed tool step against its [PlanStep] contract.
 */
sealed interface VerificationResult {
    data class Verified(val completedStep: CompletedStep) : VerificationResult
    data class Rejected(val error: AgentError) : VerificationResult
}

/**
 * Validates that a tool execution step completed cleanly and returned a usable result.
 * Note: In M4 this verifies orchestration contract integrity rather than real-world Android state.
 */
interface ResultVerifier {
    fun verify(step: PlanStep, tool: AgentTool?, result: ToolResult): VerificationResult
}

class DefaultResultVerifier : ResultVerifier {

    override fun verify(step: PlanStep, tool: AgentTool?, result: ToolResult): VerificationResult {
        if (tool == null) {
            return VerificationResult.Rejected(
                AgentError(
                    code = AgentErrorCode.UNKNOWN_TOOL,
                    message = "Expected tool '${step.toolId}' is missing from the registry.",
                    failedStepId = step.id
                )
            )
        }

        return when (result) {
            is ToolResult.Failure -> VerificationResult.Rejected(
                AgentError(
                    code = AgentErrorCode.TOOL_EXECUTION_FAILED,
                    message = result.reason.ifBlank {
                        "Tool '${step.toolId}' failed without providing a reason."
                    },
                    failedStepId = step.id
                )
            )

            is ToolResult.Success -> {
                when {
                    result.stepId != step.id || result.toolId != step.toolId -> {
                        VerificationResult.Rejected(
                            AgentError(
                                code = AgentErrorCode.VERIFICATION_FAILED,
                                message = "Tool result does not match expected step '${step.id}' (${step.toolId}).",
                                failedStepId = step.id
                            )
                        )
                    }

                    result.output.isBlank() -> {
                        VerificationResult.Rejected(
                            AgentError(
                                code = AgentErrorCode.VERIFICATION_FAILED,
                                message = "Tool '${step.toolId}' returned an empty or malformed output.",
                                failedStepId = step.id
                            )
                        )
                    }

                    else -> VerificationResult.Verified(
                        CompletedStep(
                            stepId = step.id,
                            toolId = step.toolId,
                            output = result.output.trim()
                        )
                    )
                }
            }
        }
    }
}
