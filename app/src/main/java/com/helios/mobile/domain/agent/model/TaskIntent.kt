package com.helios.mobile.domain.agent.model

/**
 * High-level intent classification assigned by a [com.helios.mobile.domain.agent.planner.TaskPlanner].
 */
enum class IntentCategory {
    CAPABILITY_INQUIRY,
    UNSUPPORTED,
    INVALID_INPUT
}

/**
 * Indicates whether HELIOS can fulfill a classified intent with currently available tools.
 */
sealed interface IntentSupport {
    data object Supported : IntentSupport
    data class Unsupported(val reason: String) : IntentSupport
    data class ClarificationRequired(val prompt: String) : IntentSupport
}

/**
 * Structured output of intent classification for an [AgentRequest].
 */
data class TaskIntent(
    val category: IntentCategory,
    val extractedTask: String,
    val support: IntentSupport
)
