package com.helios.mobile.domain.agent.verification

import com.helios.mobile.domain.agent.model.AgentError
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.CompletedStep
import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.tool.AgentTool
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.ToolResult
import com.helios.mobile.domain.agent.tool.ToolResultMetadata

/**
 * Outcome of verifying an executed tool step against its [PlanStep] contract.
 */
sealed interface VerificationResult {
    data class Verified(val completedStep: CompletedStep) : VerificationResult
    data class Rejected(val error: AgentError) : VerificationResult
}

/**
 * Validates that a tool execution step completed cleanly, returned a structured result
 * matching its requested contract, and distinguishes timeouts from runtime failures.
 */
interface ResultVerifier {
    fun verify(step: PlanStep, tool: AgentTool?, result: ToolResult): VerificationResult
}

class DefaultResultVerifier : ResultVerifier {

    override fun verify(step: PlanStep, tool: AgentTool?, result: ToolResult): VerificationResult {
        if (tool == null) {
            return VerificationResult.Rejected(
                AgentError(
                    code = AgentErrorCode.UNKNOWN_TOOL,
                    message = "Expected tool '${step.toolId}' is missing from the registry.",
                    failedStepId = step.id
                )
            )
        }

        return when (result) {
            is ToolResult.Failure -> VerificationResult.Rejected(
                AgentError(
                    code = if (result.isTimeout) AgentErrorCode.TIMEOUT else AgentErrorCode.TOOL_EXECUTION_FAILED,
                    message = result.reason.ifBlank {
                        "Tool '${step.toolId}' failed without providing a reason."
                    },
                    failedStepId = step.id
                )
            )

            is ToolResult.Success -> {
                if (result.stepId != step.id || result.toolId != step.toolId) {
                    return VerificationResult.Rejected(
                        AgentError(
                            code = AgentErrorCode.VERIFICATION_FAILED,
                            message = "Tool result does not match expected step '${step.id}' (${step.toolId}).",
                            failedStepId = step.id
                        )
                    )
                }

                val trimmedOutput = result.output.trim()
                if (trimmedOutput.isEmpty()) {
                    return VerificationResult.Rejected(
                        AgentError(
                            code = AgentErrorCode.VERIFICATION_FAILED,
                            message = "Tool '${step.toolId}' returned an empty or malformed output.",
                            failedStepId = step.id
                        )
                    )
                }

                verifyToolSpecificSemantics(step = step, output = trimmedOutput, metadata = result.metadata)
                    ?.let { failureReason ->
                        return VerificationResult.Rejected(
                            AgentError(
                                code = AgentErrorCode.VERIFICATION_FAILED,
                                message = failureReason,
                                failedStepId = step.id
                            )
                        )
                    }

                VerificationResult.Verified(
                    CompletedStep(
                        stepId = step.id,
                        toolId = step.toolId,
                        output = trimmedOutput
                    )
                )
            }
        }
    }

    private fun verifyToolSpecificSemantics(
        step: PlanStep,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        return when (step.toolId) {
            LaunchAppTool.TOOL_ID -> verifyLaunchApp(step.input, output, metadata)
            ClipboardWriteTool.TOOL_ID -> verifyClipboardWrite(step.input, output, metadata)
            DeviceInfoTool.TOOL_ID -> verifyDeviceInfo(step.input, output, metadata)
            BatteryStatusTool.TOOL_ID -> verifyBatteryStatus(step.input, output, metadata)
            NetworkStatusTool.TOOL_ID -> verifyNetworkStatus(step.input, output, metadata)
            InstalledAppsTool.TOOL_ID -> verifyInstalledApps(output, metadata)
            else -> null
        }
    }

    private fun verifyLaunchApp(
        input: ToolInput,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        if (input !is ToolInput.LaunchApp) {
            return "Launch verification requires a valid LaunchApp input contract."
        }
        return when (metadata) {
            is ToolResultMetadata.LaunchApp -> {
                if (metadata.packageName.isBlank() || metadata.packageName != input.packageName) {
                    "Launched package '${metadata.packageName}' does not match approved target '${input.packageName}'."
                } else if (metadata.activityName != input.activityName) {
                    "Launched activity does not match approved target '${input.packageName}'."
                } else {
                    null
                }
            }

            null -> {
                if (!output.contains("(${input.packageName})")) {
                    "Launch output did not confirm approved target package '${input.packageName}'."
                } else {
                    null
                }
            }

            else -> "Mismatched structured result metadata for launch_app."
        }
    }

    private fun verifyClipboardWrite(
        input: ToolInput,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        if (input !is ToolInput.ClipboardWrite) {
            return "Clipboard verification requires a valid ClipboardWrite input contract."
        }
        val expectedLength = input.text.length
        return when (metadata) {
            is ToolResultMetadata.ClipboardWrite -> {
                if (metadata.characterCount != expectedLength) {
                    "Clipboard write count (${metadata.characterCount}) does not match expected $expectedLength character(s)."
                } else {
                    null
                }
            }

            null -> {
                val parsedCount = CLIPBOARD_COUNT_REGEX.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
                when {
                    parsedCount == null -> "Clipboard write output did not report a verified character count."
                    parsedCount != expectedLength ->
                        "Clipboard write count ($parsedCount) does not match expected $expectedLength character(s)."
                    else -> null
                }
            }

            else -> "Mismatched structured result metadata for clipboard_write."
        }
    }

    private fun verifyDeviceInfo(
        input: ToolInput,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        val aspect = (input as? ToolInput.DeviceInfoQuery)?.aspect
        return when (metadata) {
            is ToolResultMetadata.DeviceInfo -> {
                when {
                    aspect != null && metadata.aspect != aspect ->
                        "Device info result aspect mismatch."
                    metadata.manufacturer.isBlank() ||
                        metadata.model.isBlank() ||
                        metadata.androidVersion.isBlank() ||
                        metadata.sdkInt <= 0 ||
                        metadata.cpuCores <= 0 ->
                        "Device info result is missing required device fields."
                    else -> null
                }
            }

            null -> {
                val validLegacy = when (aspect) {
                    DeviceInfoAspect.ANDROID_VERSION ->
                        output.contains("Android ") && output.contains("API ")
                    DeviceInfoAspect.OVERVIEW, null ->
                        output.contains("Device information:") &&
                            output.contains("• Device:") &&
                            output.contains("• OS:") &&
                            output.contains("• CPU:")
                }
                if (!validLegacy) "Device info output is missing required structured fields." else null
            }

            else -> "Mismatched structured result metadata for device_info."
        }
    }

    private fun verifyBatteryStatus(
        input: ToolInput,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        val aspect = (input as? ToolInput.BatteryQuery)?.aspect
        return when (metadata) {
            is ToolResultMetadata.BatteryStatus -> {
                when {
                    aspect != null && metadata.aspect != aspect ->
                        "Battery status result aspect mismatch."
                    metadata.levelPercent !in 0..100 ->
                        "Battery percentage (${metadata.levelPercent}) is outside valid bounds (0..100)."
                    else -> null
                }
            }

            null -> {
                val hasPercent = output.contains("%")
                val validAspect = when (aspect) {
                    BatteryQueryAspect.LEVEL -> hasPercent && output.contains("Battery level", ignoreCase = true)
                    BatteryQueryAspect.CHARGING_STATUS ->
                        hasPercent && (output.contains("charging", ignoreCase = true) ||
                            output.contains("charged", ignoreCase = true))
                    BatteryQueryAspect.OVERVIEW, null ->
                        hasPercent && output.contains("Battery status:") &&
                            output.contains("• Level:") &&
                            output.contains("• State:")
                }
                if (!validAspect) "Battery status output is missing required structured fields." else null
            }

            else -> "Mismatched structured result metadata for battery_status."
        }
    }

    private fun verifyNetworkStatus(
        input: ToolInput,
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        val aspect = (input as? ToolInput.NetworkQuery)?.aspect
        return when (metadata) {
            is ToolResultMetadata.NetworkStatus -> {
                if (aspect != null && metadata.aspect != aspect) {
                    "Network status result aspect mismatch."
                } else {
                    null
                }
            }

            null -> {
                val validLegacy = when (aspect) {
                    NetworkQueryAspect.WIFI -> output.contains("Wi-Fi", ignoreCase = true)
                    NetworkQueryAspect.MOBILE_DATA -> output.contains("mobile data", ignoreCase = true)
                    NetworkQueryAspect.OVERVIEW, null -> output.contains("Network status", ignoreCase = true)
                }
                if (!validLegacy) "Network status output is missing required connectivity fields." else null
            }

            else -> "Mismatched structured result metadata for network_status."
        }
    }

    private fun verifyInstalledApps(
        output: String,
        metadata: ToolResultMetadata?,
    ): String? {
        return when (metadata) {
            is ToolResultMetadata.InstalledApps -> {
                when {
                    metadata.totalCount < 0 -> "Installed apps total count cannot be negative."
                    metadata.displayedCount !in 0..metadata.totalCount ->
                        "Installed apps displayed count is inconsistent with total count."
                    metadata.totalCount > 0 && metadata.displayedCount == 0 ->
                        "Installed apps reported non-zero apps with zero displayed entries."
                    else -> null
                }
            }

            null -> {
                if (!output.contains("launchable applications", ignoreCase = true)) {
                    "Installed apps output is missing required discovery summary fields."
                } else {
                    null
                }
            }

            else -> "Mismatched structured result metadata for installed_apps."
        }
    }

    private companion object {
        val CLIPBOARD_COUNT_REGEX = Regex("Copied\\s+(\\d+)\\s+character\\(s\\)")
    }
}
