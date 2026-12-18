package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Read-only built-in tool that explains HELIOS's current capabilities and boundaries.
 */
class CapabilityInfoTool : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Provides information about HELIOS capabilities, local persistence, routing, and read-only system tools."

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
            appendLine("Here is what I can do right now:")
            appendLine("• Describe my capabilities (\"What can you do?\").")
            appendLine("• Check read-only device information (\"Show my Android version.\", \"Show my device information.\").")
            appendLine("• Check battery and charging status (\"What is my battery level?\", \"What is my battery status?\", \"Is my phone charging?\").")
            appendLine("• Check network connectivity status (\"Is Wi-Fi connected?\", \"Is mobile data connected?\").")
            appendLine("• List installed launchable apps (\"Show installed apps.\") and launch apps with confirmation (\"Open Settings.\").")
            appendLine("• Copy text to your clipboard with confirmation (\"Copy Hello world to clipboard.\").")
            appendLine("• Persist your conversation history locally on-device using Room.")
            append("• Route general prompts privacy-safely via CAHRA between on-device Gemma and configured Cloud AI.")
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
