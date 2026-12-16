package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Structured output returned by an [AgentTool] execution.
 */
sealed interface ToolResult {
    data class Success(
        val stepId: String,
        val toolId: String,
        val output: String
    ) : ToolResult

    data class Failure(
        val stepId: String,
        val toolId: String,
        val reason: String
    ) : ToolResult
}

/**
 * Contract for allowlisted tools executable by the HELIOS orchestrator.
 * Trusted metadata ([riskLevel], [requiresConfirmation]) lives on the registered tool itself
 * rather than being controlled by the planner.
 */
interface AgentTool {
    val id: String
    val description: String
    val riskLevel: RiskLevel
    val requiresConfirmation: Boolean
        get() = false

    suspend fun execute(stepId: String, input: ToolInput): ToolResult
}
