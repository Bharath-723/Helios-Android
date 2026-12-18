package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput
import java.util.Locale

/**
 * Read-only tool reading current battery percentage, charging state, power source, and power-save mode.
 */
class BatteryStatusTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Reads current battery level, charging status, power source, and battery saver state."

    override val riskLevel: RiskLevel = RiskLevel.READ_ONLY

    override val requiresConfirmation: Boolean = false

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        val aspect = when (input) {
            ToolInput.None -> BatteryQueryAspect.OVERVIEW
            is ToolInput.BatteryQuery -> input.aspect
            else -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        val snapshot = when (val result = gateway.readBatteryStatus()) {
            is SystemReadResult.Success -> result.value
            is SystemReadResult.Unavailable -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = result.reason,
            )
        }

        val chargeDescription = describeCharging(snapshot)
        val saverSuffix = when (snapshot.isPowerSaveMode) {
            true -> " Battery Saver is ON."
            false -> " Battery Saver is OFF."
            null -> ""
        }

        val output = when (aspect) {
            BatteryQueryAspect.LEVEL -> {
                "Battery level is ${snapshot.levelPercent}% ($chargeDescription).$saverSuffix"
            }

            BatteryQueryAspect.CHARGING_STATUS -> {
                val chargingReply = when (snapshot.chargeState) {
                    BatteryChargeState.CHARGING -> "Yes, your device is charging ($chargeDescription)."
                    BatteryChargeState.FULL -> "Your battery is fully charged at ${snapshot.levelPercent}% ($chargeDescription)."
                    BatteryChargeState.DISCHARGING,
                    BatteryChargeState.NOT_CHARGING -> "No, your device is not charging ($chargeDescription)."
                    BatteryChargeState.UNKNOWN -> "Charging status is currently unknown ($chargeDescription)."
                }
                "$chargingReply Battery level: ${snapshot.levelPercent}%.$saverSuffix"
            }

            BatteryQueryAspect.OVERVIEW -> buildString {
                appendLine("Battery status:")
                appendLine("• Level: ${snapshot.levelPercent}%")
                appendLine("• State: $chargeDescription")
                snapshot.temperatureCelsius?.let { temp ->
                    appendLine("• Temperature: ${String.format(Locale.US, "%.1f", temp)} °C")
                }
                appendLine("• Health: ${snapshot.health.name.lowercase(Locale.US)}")
                val saverLabel = when (snapshot.isPowerSaveMode) {
                    true -> "On"
                    false -> "Off"
                    null -> "Unavailable"
                }
                append("• Battery Saver: $saverLabel")
            }
        }

        return ToolResult.Success(
            stepId = stepId,
            toolId = id,
            output = output,
            metadata = ToolResultMetadata.BatteryStatus(
                aspect = aspect,
                levelPercent = snapshot.levelPercent,
            ),
        )
    }

    private fun describeCharging(snapshot: BatteryStatusSnapshot): String {
        val stateLabel = when (snapshot.chargeState) {
            BatteryChargeState.CHARGING -> "Charging"
            BatteryChargeState.DISCHARGING -> "Discharging"
            BatteryChargeState.FULL -> "Full"
            BatteryChargeState.NOT_CHARGING -> "Not charging"
            BatteryChargeState.UNKNOWN -> "Unknown state"
        }
        val sourceLabel = when (snapshot.powerSource) {
            PowerSource.AC -> "via AC adapter"
            PowerSource.USB -> "via USB"
            PowerSource.WIRELESS -> "via wireless charger"
            PowerSource.BATTERY -> "on battery"
            PowerSource.UNKNOWN -> "unknown power source"
        }
        return "$stateLabel ($sourceLabel)"
    }

    companion object {
        const val TOOL_ID = "battery_status"
    }
}
