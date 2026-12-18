package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput

/**
 * Read-only tool checking Wi-Fi, mobile data, VPN, metered, and internet validation status.
 * Deliberately excludes Wi-Fi SSID, BSSID, and private IP addresses.
 */
class NetworkStatusTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Checks current Wi-Fi, mobile data, VPN, metered status, and validated internet connectivity."

    override val riskLevel: RiskLevel = RiskLevel.READ_ONLY

    override val requiresConfirmation: Boolean = false

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        val aspect = when (input) {
            ToolInput.None -> NetworkQueryAspect.OVERVIEW
            is ToolInput.NetworkQuery -> input.aspect
            else -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        val snapshot = when (val result = gateway.readNetworkStatus()) {
            is SystemReadResult.Success -> result.value
            is SystemReadResult.Unavailable -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = result.reason,
            )
        }

        val validationSummary = when {
            !snapshot.isConnected -> "offline (no active network)"
            snapshot.isValidated -> "validated internet access"
            snapshot.hasInternetCapability -> "internet capability reported (unvalidated)"
            else -> "no internet routing capability"
        }
        val transportName = formatTransport(snapshot.activeTransport)
        val vpnNote = if (snapshot.isVpnActive) " VPN is active." else ""

        val output = when (aspect) {
            NetworkQueryAspect.WIFI -> {
                if (snapshot.isConnected && snapshot.activeTransport == NetworkTransportKind.WIFI) {
                    "Yes, Wi-Fi is connected ($validationSummary).$vpnNote"
                } else if (!snapshot.isConnected) {
                    "No, Wi-Fi is not connected (the device has no active network)."
                } else {
                    "No, Wi-Fi is not the active connection (currently using $transportName, $validationSummary).$vpnNote"
                }
            }

            NetworkQueryAspect.MOBILE_DATA -> {
                if (snapshot.isConnected && snapshot.activeTransport == NetworkTransportKind.CELLULAR) {
                    "Yes, mobile data is connected ($validationSummary).$vpnNote"
                } else if (!snapshot.isConnected) {
                    "No, mobile data is not connected (the device has no active network)."
                } else {
                    "No, mobile data is not the active connection (currently using $transportName, $validationSummary).$vpnNote"
                }
            }

            NetworkQueryAspect.OVERVIEW -> buildString {
                if (!snapshot.isConnected) {
                    append("Network status: Disconnected (no active network connection).")
                } else {
                    appendLine("Network status:")
                    appendLine("• Connected transport: $transportName")
                    appendLine("• Connectivity: $validationSummary")
                    appendLine("• Metered: ${if (snapshot.isMetered) "Yes" else "No"}")
                    append("• VPN: ${if (snapshot.isVpnActive) "Active" else "Inactive"}")
                }
            }
        }

        return ToolResult.Success(
            stepId = stepId,
            toolId = id,
            output = output,
            metadata = ToolResultMetadata.NetworkStatus(
                aspect = aspect,
                isConnected = snapshot.isConnected,
            ),
        )
    }

    private fun formatTransport(kind: NetworkTransportKind): String = when (kind) {
        NetworkTransportKind.WIFI -> "Wi-Fi"
        NetworkTransportKind.CELLULAR -> "Mobile data (Cellular)"
        NetworkTransportKind.ETHERNET -> "Ethernet"
        NetworkTransportKind.VPN -> "VPN"
        NetworkTransportKind.OTHER -> "Other network"
        NetworkTransportKind.NONE -> "None"
    }

    companion object {
        const val TOOL_ID = "network_status"
    }
}
