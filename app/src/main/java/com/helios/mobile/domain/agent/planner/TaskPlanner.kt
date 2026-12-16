package com.helios.mobile.domain.agent.planner

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan

/**
 * Result of classifying and planning an [AgentRequest].
 */
sealed interface PlanningResult {
    data class Planned(
        val intent: TaskIntent,
        val plan: TaskPlan
    ) : PlanningResult

    /**
     * Indicates that no deterministic tool plan matched this request, so CAHRA should
     * evaluate local or cloud model routes before declaring the request unsupported.
     */
    data class NoToolMatch(
        val intent: TaskIntent,
        val reason: String
    ) : PlanningResult

    data class Unsupported(
        val intent: TaskIntent,
        val message: String,
        val suggestedGuidance: String
    ) : PlanningResult

    data class ClarificationNeeded(
        val intent: TaskIntent,
        val prompt: String
    ) : PlanningResult

    data class InvalidRequest(
        val reason: String
    ) : PlanningResult
}

/**
 * Provider-agnostic planner abstraction.
 * Future LLM-backed planners can implement this interface without changing the orchestrator.
 */
interface TaskPlanner {
    suspend fun plan(request: AgentRequest): PlanningResult
}
