package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput
import java.util.Locale

/**
 * Local-only, privacy-sensitive read-only tool that returns a bounded summary of
 * user-launchable (`MAIN`/`LAUNCHER`) applications on the device.
 */
class InstalledAppsTool(
    private val gateway: SystemToolsGateway,
) : AgentTool {

    override val id: String = TOOL_ID

    override val description: String =
        "Lists user-launchable applications installed on this device using scoped launcher visibility."

    override val riskLevel: RiskLevel = RiskLevel.READ_ONLY

    override val requiresConfirmation: Boolean = false

    override suspend fun execute(stepId: String, input: ToolInput): ToolResult {
        val filter = when (input) {
            ToolInput.None -> null
            is ToolInput.InstalledAppsQuery -> input.filter?.trim()?.takeIf { it.isNotEmpty() }
            else -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = "Unsupported input contract for $TOOL_ID tool.",
            )
        }

        val apps = when (val result = gateway.listInstalledApps()) {
            is SystemReadResult.Success -> result.value
            is SystemReadResult.Unavailable -> return ToolResult.Failure(
                stepId = stepId,
                toolId = id,
                reason = result.reason,
            )
        }

        val filtered = if (filter == null) {
            apps
        } else {
            val queryLower = filter.lowercase(Locale.US)
            apps.filter {
                it.displayName.lowercase(Locale.US).contains(queryLower) ||
                    it.packageName.lowercase(Locale.US).contains(queryLower)
            }
        }

        if (filtered.isEmpty()) {
            val emptyMessage = if (filter == null) {
                "No launchable applications were found on this device."
            } else {
                "No launchable applications matching \"$filter\" were found on this device."
            }
            return ToolResult.Success(
                stepId = stepId,
                toolId = id,
                output = emptyMessage,
                metadata = ToolResultMetadata.InstalledApps(totalCount = 0, displayedCount = 0),
            )
        }

        val labelCounts = filtered.groupingBy { it.displayName.lowercase(Locale.US) }.eachCount()
        val shown = filtered.take(MAX_DISPLAYED_APPS)
        val output = buildString {
            if (filter == null) {
                appendLine("Installed launchable applications (${filtered.size}):")
            } else {
                appendLine("Matching launchable applications for \"$filter\" (${filtered.size}):")
            }
            shown.forEach { app ->
                val isDuplicateLabel = (labelCounts[app.displayName.lowercase(Locale.US)] ?: 0) > 1
                if (isDuplicateLabel) {
                    appendLine("• ${app.displayName} (${app.packageName})")
                } else {
                    appendLine("• ${app.displayName}")
                }
            }
            if (filtered.size > shown.size) {
                append("• ... and ${filtered.size - shown.size} more apps.")
            } else {
                // Trim trailing newline cleanly without altering bullets.
                val lastNewline = lastIndexOf('\n')
                if (lastNewline == length - 1) {
                    deleteCharAt(lastNewline)
                }
            }
        }

        return ToolResult.Success(
            stepId = stepId,
            toolId = id,
            output = output,
            metadata = ToolResultMetadata.InstalledApps(
                totalCount = filtered.size,
                displayedCount = shown.size,
            ),
        )
    }

    companion object {
        const val TOOL_ID = "installed_apps"
        const val MAX_DISPLAYED_APPS = 30
    }
}
