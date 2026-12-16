package com.helios.mobile.domain.agent.planner

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import java.util.UUID

/**
 * Deterministic rule-based [TaskPlanner] used before LLM planning is integrated.
 * Recognises deterministic tool-backed inquiries and emits [PlanningResult.NoToolMatch]
 * for other valid requests so CAHRA can evaluate model execution routes.
 */
class RuleBasedTaskPlanner : TaskPlanner {

    override suspend fun plan(request: AgentRequest): PlanningResult {
        val trimmed = request.rawText.trim()
        if (trimmed.isEmpty()) {
            return PlanningResult.InvalidRequest("Request cannot be empty.")
        }

        val normalized = trimmed
            .lowercase()
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

        if (normalized in CAPABILITY_PHRASES) {
            val intent = TaskIntent(
                category = IntentCategory.CAPABILITY_INQUIRY,
                extractedTask = "Describe HELIOS current capabilities",
                support = IntentSupport.Supported
            )
            val step = PlanStep(
                id = UUID.randomUUID().toString(),
                toolId = CapabilityInfoTool.TOOL_ID,
                input = ToolInput.CapabilityQuery(queryText = trimmed),
                requiresConfirmation = false
            )
            val plan = TaskPlan(
                id = UUID.randomUUID().toString(),
                requestId = request.id,
                steps = listOf(step),
                explanation = "Answer the capability inquiry using the read-only capability info tool."
            )
            return PlanningResult.Planned(intent = intent, plan = plan)
        }

        val noToolReason = "No deterministic tool matches \"$trimmed\"."
        val intent = TaskIntent(
            category = IntentCategory.UNSUPPORTED,
            extractedTask = trimmed,
            support = IntentSupport.Unsupported(noToolReason)
        )
        return PlanningResult.NoToolMatch(
            intent = intent,
            reason = noToolReason
        )
    }

    private companion object {
        val CAPABILITY_PHRASES = setOf(
            "what can you do",
            "what are your capabilities"
        )
        val TRAILING_PUNCTUATION_REGEX = Regex("[?.!]+$")
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
