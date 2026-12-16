package com.helios.mobile.domain.agent.model

/**
 * Execution risk level associated with a tool or planned step.
 */
enum class RiskLevel {
    READ_ONLY,
    LOW,
    MEDIUM,
    HIGH
}

/**
 * Strongly typed input payload passed from a [PlanStep] to an [com.helios.mobile.domain.agent.tool.AgentTool].
 * Avoids unstructured `Any` values while remaining extensible across future tool contracts.
 */
sealed interface ToolInput {
    data object None : ToolInput
    data class CapabilityQuery(val queryText: String) : ToolInput
    data class KeyValue(val parameters: Map<String, String>) : ToolInput
}

/**
 * A single ordered step inside a [TaskPlan].
 * Notice there is intentionally no planner-controlled confirmation-grant field:
 * planners may flag [requiresConfirmation], but authorisation is governed strictly by
 * [com.helios.mobile.domain.agent.policy.ExecutionPolicy] and trusted tool metadata.
 */
data class PlanStep(
    val id: String,
    val toolId: String,
    val input: ToolInput = ToolInput.None,
    val requiresConfirmation: Boolean = false
)

/**
 * Ordered execution plan produced by a [com.helios.mobile.domain.agent.planner.TaskPlanner].
 */
data class TaskPlan(
    val id: String,
    val requestId: String,
    val steps: List<PlanStep>,
    val explanation: String
)
