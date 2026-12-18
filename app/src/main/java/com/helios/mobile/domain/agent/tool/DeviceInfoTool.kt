package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput
import java.util.Locale

/**
 * Read-only tool returning non-identifying Android version, hardware, RAM, and storage info.
 */
class DeviceInfoTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Reads non-identifying device model, Android OS version, RAM, and storage information."

    override val riskLevel: RiskLevel = RiskLevel.READ_ONLY

    override val requiresConfirmation: Boolean = false

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        val aspect = when (input) {
            ToolInput.None -> DeviceInfoAspect.OVERVIEW
            is ToolInput.DeviceInfoQuery -> input.aspect
            else -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        val snapshot = when (val result = gateway.readDeviceInfo()) {
            is SystemReadResult.Success -> result.value
            is SystemReadResult.Unavailable -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = result.reason,
            )
        }

        val output = when (aspect) {
            DeviceInfoAspect.ANDROID_VERSION -> buildString {
                append("Android ${snapshot.androidVersion} (API ${snapshot.sdkInt})")
                snapshot.securityPatch?.let { patch ->
                    append(", security patch $patch")
                }
                append(" on ${snapshot.manufacturer} ${snapshot.model}.")
            }

            DeviceInfoAspect.OVERVIEW -> buildString {
                appendLine("Device information:")
                appendLine("• Device: ${snapshot.manufacturer} ${snapshot.model} (brand: ${snapshot.brand})")
                val patchSuffix = snapshot.securityPatch?.let { ", patch $it" }.orEmpty()
                appendLine("• OS: Android ${snapshot.androidVersion} (API ${snapshot.sdkInt}$patchSuffix)")
                if (snapshot.totalRamBytes != null && snapshot.availableRamBytes != null) {
                    val availText = formatBytes(snapshot.availableRamBytes)
                    val totalText = formatBytes(snapshot.totalRamBytes)
                    val lowRamTag = if (snapshot.lowMemory == true) " [low memory]" else ""
                    appendLine("• RAM: $availText available / $totalText total$lowRamTag")
                } else {
                    appendLine("• RAM: unavailable")
                }
                if (snapshot.internalStorageTotalBytes != null && snapshot.internalStorageAvailableBytes != null) {
                    appendLine(
                        "• Internal storage: ${formatBytes(snapshot.internalStorageAvailableBytes)} free / " +
                            "${formatBytes(snapshot.internalStorageTotalBytes)} total"
                    )
                } else {
                    appendLine("• Internal storage: unavailable")
                }
                val abiSummary = snapshot.supportedAbis.takeIf { it.isNotEmpty() }?.joinToString()
                    ?: "unknown"
                append("• CPU: ${snapshot.cpuCores} cores (ABIs: $abiSummary)")
            }
        }

        return ToolResult.Success(
            stepId = stepId,
            toolId = id,
            output = output,
            metadata = ToolResultMetadata.DeviceInfo(
                aspect = aspect,
                manufacturer = snapshot.manufacturer,
                model = snapshot.model,
                androidVersion = snapshot.androidVersion,
                sdkInt = snapshot.sdkInt,
                cpuCores = snapshot.cpuCores,
            ),
        )
    }

    private fun formatBytes(bytes: Long): String {
        val gib = bytes / (1024.0 * 1024.0 * 1024.0)
        if (gib >= 1.0) {
            return String.format(Locale.US, "%.2f GB", gib)
        }
        val mib = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.0f MB", mib)
    }

    companion object {
        const val TOOL_ID = "device_info"
    }
}
