package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Confirmation-gated foreground app launcher tool.
 * Marked [RiskLevel.MEDIUM] and `requiresConfirmation = true` so execution cannot proceed
 * without an explicit, single-use UI approval bound to request, step, tool, and package target.
 */
class LaunchAppTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Launches a resolved application in the foreground after explicit user confirmation."

    override val riskLevel: RiskLevel = RiskLevel.MEDIUM

    override val requiresConfirmation: Boolean = true

    override val sideEffectClass: ExecutionSideEffectClass =
        ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        if (input !is ToolInput.LaunchApp) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        if (input.packageName.isBlank() || input.activityName.isBlank()) {
            return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Launch target package and activity must not be blank.",
            )
        }

        return when (val outcome = gateway.launchApplication(input.packageName, input.activityName)) {
            is AppLaunchOutcome.Launched -> ToolResult.Success(
                stepId = stepId,
                toolId = id,
                output = "Launched ${outcome.app.displayName} (${outcome.app.packageName}).",
                metadata = ToolResultMetadata.LaunchApp(
                    packageName = outcome.app.packageName,
                    activityName = outcome.app.activityName,
                ),
            )

            is AppLaunchOutcome.Failed -> ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = outcome.reason,
            )
        }
    }

    companion object {
        const val TOOL_ID = "launch_app"
    }
}
