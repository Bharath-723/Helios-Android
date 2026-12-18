package com.helios.mobile.domain.agent.model

/**
 * High-level intent classification assigned by a [com.helios.mobile.domain.agent.planner.TaskPlanner].
 */
enum class IntentCategory {
    CAPABILITY_INQUIRY,
    SYSTEM_DEVICE_INFO,
    SYSTEM_BATTERY_STATUS,
    SYSTEM_NETWORK_STATUS,
    SYSTEM_INSTALLED_APPS,
    SYSTEM_APP_LAUNCH,
    SYSTEM_CLIPBOARD_WRITE,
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
