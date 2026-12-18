package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool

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
        val directive = OfflineDirectiveParser.parse(request.rawText)
        val explicitOffline = request.explicitOfflineOnly || directive.explicitOfflineOnly
        val analysisText = if (directive.explicitOfflineOnly) {
            directive.effectivePrompt
        } else {
            request.rawText.trim()
        }
        val estimatedTokens = estimateTokens(analysisText)
        val privacyLevel = classifyPrivacy(analysisText, planningResult)
        val complexity = classifyComplexity(analysisText, planningResult)

        return when (planningResult) {
            is PlanningResult.Planned -> RoutingRequest(
                requestId = request.id,
                rawText = analysisText,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = true,
                matchedToolIds = planningResult.plan.steps.map { it.toolId },
                explicitOfflineOnly = explicitOffline,
            )

            is PlanningResult.ClarificationNeeded -> RoutingRequest(
                requestId = request.id,
                rawText = analysisText,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = false,
                needsClarification = true,
                clarificationPrompt = planningResult.prompt,
                explicitOfflineOnly = explicitOffline,
            )

            else -> RoutingRequest(
                requestId = request.id,
                rawText = analysisText,
                complexity = complexity,
                privacyLevel = privacyLevel,
                estimatedContextTokens = estimatedTokens,
                hasMatchingTool = false,
                explicitOfflineOnly = explicitOffline,
            )
        }
    }

    private fun classifyPrivacy(trimmed: String, planningResult: PlanningResult): PrivacyLevel {
        val lower = trimmed.lowercase()
        if (SENSITIVE_KEYWORDS.any { keyword -> lower.contains(keyword) }) {
            return PrivacyLevel.SENSITIVE
        }
        if (planningResult is PlanningResult.Planned) {
            val isPrivacySensitiveSystemTool =
                planningResult.intent.category == IntentCategory.SYSTEM_INSTALLED_APPS ||
                    planningResult.intent.category == IntentCategory.SYSTEM_APP_LAUNCH ||
                    planningResult.intent.category == IntentCategory.SYSTEM_CLIPBOARD_WRITE ||
                    planningResult.plan.steps.any {
                        it.toolId == InstalledAppsTool.TOOL_ID ||
                            it.toolId == LaunchAppTool.TOOL_ID ||
                            it.toolId == ClipboardWriteTool.TOOL_ID
                    }
            return if (isPrivacySensitiveSystemTool) PrivacyLevel.SENSITIVE else PrivacyLevel.PUBLIC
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
