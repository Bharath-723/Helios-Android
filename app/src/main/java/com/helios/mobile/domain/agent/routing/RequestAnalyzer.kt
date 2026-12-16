package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.TaskComplexity

/**
 * Extracts routing features ([TaskComplexity], [PrivacyLevel], approximate context token budget,
 * and tool-match status) from an [AgentRequest] and its [PlanningResult].
 */
interface RequestAnalyzer {
    fun analyze(request: AgentRequest, planningResult: PlanningResult): RoutingRequest
}

/**
 * Initial deterministic heuristic analyzer for M5.
 *
 * Important limitation: This rule-based analyzer is NOT a complete sensitive-information or PII
 * detector. Prompts without obvious sensitive markers default conservatively to
 * [PrivacyLevel.UNCLASSIFIED] (which prohibits cloud routing by default) rather than assuming
 * they are safe for external processing. Exact tokenization is deferred to M6.
 */
class RuleBasedRequestAnalyzer : RequestAnalyzer {

    override fun analyze(request: AgentRequest, planningResult: PlanningResult): RoutingRequest {
        val trimmed = request.rawText.trim()
        val estimatedTokens = estimateTokens(trimmed)
        val privacyLevel = classifyPrivacy(trimmed, planningResult)
        val complexity = classifyComplexity(trimmed, planningResult)

        return when (planningResult) {
            is PlanningResult.Planned -> RoutingRequest(
                requestId = request.id,
                rawText = trimmed,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = true,
                matchedToolIds = planningResult.plan.steps.map { it.toolId }
            )

            is PlanningResult.ClarificationNeeded -> RoutingRequest(
                requestId = request.id,
                rawText = trimmed,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = false,
                needsClarification = true,
                clarificationPrompt = planningResult.prompt
            )

            else -> RoutingRequest(
                requestId = request.id,
                rawText = trimmed,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = false
            )
        }
    }

    private fun classifyPrivacy(trimmed: String, planningResult: PlanningResult): PrivacyLevel {
        val lower = trimmed.lowercase()
        if (SENSITIVE_KEYWORDS.any { keyword -> lower.contains(keyword) }) {
            return PrivacyLevel.SENSITIVE
        }
        if (planningResult is PlanningResult.Planned) {
            return PrivacyLevel.PUBLIC
        }
        // Conservative default when no sensitive markers match; prohibits cloud by default.
        return PrivacyLevel.UNCLASSIFIED
    }

    private fun classifyComplexity(trimmed: String, planningResult: PlanningResult): TaskComplexity {
        if (planningResult is PlanningResult.Planned) {
            return TaskComplexity.TRIVIAL
        }
        val wordCount = if (trimmed.isEmpty()) 0 else trimmed.split(WHITESPACE_REGEX).size
        val lower = trimmed.lowercase()
        return when {
            wordCount > 25 || COMPLEX_HINTS.any { lower.contains(it) } -> TaskComplexity.COMPLEX
            else -> TaskComplexity.SIMPLE
        }
    }

    private fun estimateTokens(trimmed: String): Int {
        if (trimmed.isEmpty()) return 0
        // Rough ~4 chars/token heuristic for pre-M6 context checks; real tokenizers arrive in M6.
        return (trimmed.length / 4).coerceAtLeast(1)
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
        val SENSITIVE_KEYWORDS = listOf(
            "password",
            "passcode",
            "otp",
            "pin",
            "secret",
            "token",
            "ssn",
            "aadhaar",
            "pan card",
            "bank account",
            "credit card",
            "cvv",
            "medical",
            "diagnosis",
            "private"
        )
        val COMPLEX_HINTS = listOf(
            "analyze",
            "compare",
            "architect",
            "synthesize",
            "explain in detail",
            "step by step"
        )
    }
}
