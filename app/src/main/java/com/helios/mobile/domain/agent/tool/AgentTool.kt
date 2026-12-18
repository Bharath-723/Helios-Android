package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.memory.ExecutionSideEffectClass
import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Typed structured outcome metadata emitted by deterministic tools for verification without
 * brittle string parsing or exposing sensitive clipboard payloads.
 */
sealed interface ToolResultMetadata {
    data class LaunchApp(
        val packageName: String,
        val activityName: String,
    ) : ToolResultMetadata

    data class ClipboardWrite(
        val characterCount: Int,
    ) : ToolResultMetadata

    data class DeviceInfo(
        val aspect: DeviceInfoAspect,
        val manufacturer: String,
        val model: String,
        val androidVersion: String,
        val sdkInt: Int,
        val cpuCores: Int,
    ) : ToolResultMetadata

    data class BatteryStatus(
        val aspect: BatteryQueryAspect,
        val levelPercent: Int,
    ) : ToolResultMetadata

    data class NetworkStatus(
        val aspect: NetworkQueryAspect,
        val isConnected: Boolean,
    ) : ToolResultMetadata

    data class InstalledApps(
        val totalCount: Int,
        val displayedCount: Int,
    ) : ToolResultMetadata
}

/**
 * Structured output returned by an [AgentTool] execution.
 */
sealed interface ToolResult {
    data class Success(
        val stepId: String,
        val toolId: String,
        val output: String,
        val metadata: ToolResultMetadata? = null,
    ) : ToolResult

    data class Failure(
        val stepId: String,
        val toolId: String,
        val reason: String,
        val isTimeout: Boolean = false,
    ) : ToolResult
}

/**
 * Contract for allowlisted tools executable by the HELIOS orchestrator.
 * Trusted metadata ([riskLevel], [requiresConfirmation], [sideEffectClass]) lives on the
 * registered tool itself rather than being controlled by the planner.
 */
interface AgentTool {
    val id: String
    val description: String
    val riskLevel: RiskLevel
    val requiresConfirmation: Boolean
        get() = false
    val sideEffectClass: ExecutionSideEffectClass
        get() = if (requiresConfirmation || riskLevel == RiskLevel.MEDIUM || riskLevel == RiskLevel.HIGH) {
            ExecutionSideEffectClass.NON_IDEMPOTENT_SIDE_EFFECT
        } else {
            ExecutionSideEffectClass.READ_ONLY_IDEMPOTENT
        }

    suspend fun execute(stepId: String, input: ToolInput): ToolResult
}
