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

enum class DeviceInfoAspect {
    OVERVIEW,
    ANDROID_VERSION,
}

enum class BatteryQueryAspect {
    OVERVIEW,
    LEVEL,
    CHARGING_STATUS,
}

enum class NetworkQueryAspect {
    OVERVIEW,
    WIFI,
    MOBILE_DATA,
}

/**
 * Strongly typed input payload passed from a [PlanStep] to an [com.helios.mobile.domain.agent.tool.AgentTool].
 * Avoids unstructured `Any` values while remaining extensible across future tool contracts.
 */
sealed interface ToolInput {
    data object None : ToolInput
    data class CapabilityQuery(val queryText: String) : ToolInput
    data class DeviceInfoQuery(val aspect: DeviceInfoAspect = DeviceInfoAspect.OVERVIEW) : ToolInput
    data class BatteryQuery(val aspect: BatteryQueryAspect = BatteryQueryAspect.OVERVIEW) : ToolInput
    data class NetworkQuery(val aspect: NetworkQueryAspect = NetworkQueryAspect.OVERVIEW) : ToolInput
    data class InstalledAppsQuery(val filter: String? = null) : ToolInput
    data class LaunchApp(
        val displayName: String,
        val packageName: String,
        val activityName: String,
    ) : ToolInput
    data class ClipboardWrite(val text: String) : ToolInput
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
