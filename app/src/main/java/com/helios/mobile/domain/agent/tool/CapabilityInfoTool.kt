package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Read-only built-in tool that explains HELIOS's current capabilities and boundaries.
 */
class CapabilityInfoTool : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Provides information about what HELIOS currently supports."

    override val riskLevel: RiskLevel = RiskLevel.READ_ONLY

    override val requiresConfirmation: Boolean = false

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        if (input !is ToolInput.CapabilityQuery && input !is ToolInput.None) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for capability_info tool."
            )
        }

        val summary = buildString {
            appendLine("Here is what I can do right now (Milestone M4):")
            appendLine("• Answer questions about my capabilities (\"What can you do?\").")
            appendLine("• Persist your conversation history locally on-device using Room.")
            appendLine("• Validate requests, plan steps safely, and verify orchestration results.")
            append("Device actions and LLM-powered reasoning will be added in upcoming milestones.")
        }

        return ToolResult.Success(
            stepId = stepId,
            toolId = id,
            output = summary
        )
    }

    companion object {
        const val TOOL_ID = "capability_info"
    }
}
