package com.helios.mobile.domain.agent.planner

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.SystemReadResult
import java.util.Locale
import java.util.UUID

/**
 * Deterministic rule-based [TaskPlanner] used before LLM planning is integrated.
 * Recognises deterministic tool-backed inquiries and emits [PlanningResult.NoToolMatch]
 * for other valid requests so CAHRA can evaluate model execution routes.
 */
class RuleBasedTaskPlanner(
    private val installedAppsProvider: (suspend () -> SystemReadResult<List<InstalledAppSummary>>)? = null,
) : TaskPlanner {

    override suspend fun plan(request: AgentRequest): PlanningResult {
        val trimmed = request.rawText.trim()
        if (trimmed.isEmpty()) {
            return PlanningResult.InvalidRequest("Request cannot be empty.")
        }

        val normalized = trimmed
            .lowercase()
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

        if (normalized in CAPABILITY_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.CAPABILITY_INQUIRY,
                extractedTask = "Describe HELIOS current capabilities",
                toolId = CapabilityInfoTool.TOOL_ID,
                input = ToolInput.CapabilityQuery(queryText = trimmed),
                explanation = "Answer the capability inquiry using the read-only capability info tool."
            )
        }

        if (normalized in BATTERY_OVERVIEW_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_BATTERY_STATUS,
                extractedTask = "Read current battery status",
                toolId = BatteryStatusTool.TOOL_ID,
                input = ToolInput.BatteryQuery(aspect = BatteryQueryAspect.OVERVIEW),
                explanation = "Read device battery overview using the read-only battery status tool."
            )
        }

        if (normalized in BATTERY_LEVEL_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_BATTERY_STATUS,
                extractedTask = "Read current battery level",
                toolId = BatteryStatusTool.TOOL_ID,
                input = ToolInput.BatteryQuery(aspect = BatteryQueryAspect.LEVEL),
                explanation = "Read device battery level and status using the read-only battery status tool."
            )
        }

        if (normalized in CHARGING_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_BATTERY_STATUS,
                extractedTask = "Check whether the device is charging",
                toolId = BatteryStatusTool.TOOL_ID,
                input = ToolInput.BatteryQuery(aspect = BatteryQueryAspect.CHARGING_STATUS),
                explanation = "Check charging state and power source using the read-only battery status tool."
            )
        }

        if (normalized in WIFI_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_NETWORK_STATUS,
                extractedTask = "Check Wi-Fi connectivity status",
                toolId = NetworkStatusTool.TOOL_ID,
                input = ToolInput.NetworkQuery(aspect = NetworkQueryAspect.WIFI),
                explanation = "Check Wi-Fi connectivity using the read-only network status tool."
            )
        }

        if (normalized in MOBILE_DATA_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_NETWORK_STATUS,
                extractedTask = "Check mobile data connectivity status",
                toolId = NetworkStatusTool.TOOL_ID,
                input = ToolInput.NetworkQuery(aspect = NetworkQueryAspect.MOBILE_DATA),
                explanation = "Check cellular data connectivity using the read-only network status tool."
            )
        }

        if (normalized in NETWORK_OVERVIEW_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_NETWORK_STATUS,
                extractedTask = "Check network connectivity status",
                toolId = NetworkStatusTool.TOOL_ID,
                input = ToolInput.NetworkQuery(aspect = NetworkQueryAspect.OVERVIEW),
                explanation = "Read network connectivity status using the read-only network status tool."
            )
        }

        if (normalized in ANDROID_VERSION_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_DEVICE_INFO,
                extractedTask = "Show Android version details",
                toolId = DeviceInfoTool.TOOL_ID,
                input = ToolInput.DeviceInfoQuery(aspect = DeviceInfoAspect.ANDROID_VERSION),
                explanation = "Read OS version details using the read-only device info tool."
            )
        }

        if (normalized in DEVICE_OVERVIEW_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_DEVICE_INFO,
                extractedTask = "Show device hardware and OS information",
                toolId = DeviceInfoTool.TOOL_ID,
                input = ToolInput.DeviceInfoQuery(aspect = DeviceInfoAspect.OVERVIEW),
                explanation = "Read device specifications using the read-only device info tool."
            )
        }

        if (normalized in INSTALLED_APPS_PHRASES) {
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_INSTALLED_APPS,
                extractedTask = "List launchable installed applications",
                toolId = InstalledAppsTool.TOOL_ID,
                input = ToolInput.InstalledAppsQuery(filter = null),
                explanation = "Discover launchable apps using scoped PackageManager visibility."
            )
        }

        FIND_APP_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val filter = match.groupValues[1].trim()
            if (filter.isEmpty()) {
                val prompt = "Which application name would you like to search for?"
                return PlanningResult.ClarificationNeeded(
                    intent = TaskIntent(
                        category = IntentCategory.SYSTEM_INSTALLED_APPS,
                        extractedTask = trimmed,
                        support = IntentSupport.ClarificationRequired(prompt)
                    ),
                    prompt = prompt
                )
            }
            return singleStepPlan(
                request = request,
                category = IntentCategory.SYSTEM_INSTALLED_APPS,
                extractedTask = "Search installed applications matching \"$filter\"",
                toolId = InstalledAppsTool.TOOL_ID,
                input = ToolInput.InstalledAppsQuery(filter = filter),
                explanation = "Search launchable apps matching \"$filter\" using scoped PackageManager visibility."
            )
        }

        if (normalized in AMBIGUOUS_CLIPBOARD_PHRASES) {
            val prompt = "What text would you like me to copy to your clipboard? For example: \"Copy Hello world to clipboard\"."
            return PlanningResult.ClarificationNeeded(
                intent = TaskIntent(
                    category = IntentCategory.SYSTEM_CLIPBOARD_WRITE,
                    extractedTask = trimmed,
                    support = IntentSupport.ClarificationRequired(prompt)
                ),
                prompt = prompt
            )
        }

        extractClipboardText(trimmed)?.let { candidate ->
            if (!COMPOUND_TRAILING_ACTION_REGEX.containsMatchIn(candidate)) {
                return planClipboardWrite(request = request, rawText = candidate)
            }
        }

        if (normalized in AMBIGUOUS_LAUNCH_PHRASES) {
            val prompt = "Which application would you like to open?"
            return PlanningResult.ClarificationNeeded(
                intent = TaskIntent(
                    category = IntentCategory.SYSTEM_APP_LAUNCH,
                    extractedTask = trimmed,
                    support = IntentSupport.ClarificationRequired(prompt)
                ),
                prompt = prompt
            )
        }

        if (installedAppsProvider != null) {
            LAUNCH_APP_REGEX.matchEntire(normalized)?.let { match ->
                val appQuery = match.groupValues[1].trim()
                // Preserve compound multi-action phrases (e.g. "Open YouTube and play music") as NoToolMatch.
                if (!appQuery.contains(" and ")) {
                    return planApplicationLaunch(
                        request = request,
                        trimmed = trimmed,
                        appQuery = appQuery,
                        provider = installedAppsProvider
                    )
                }
            }
        }

        if (normalized in AMBIGUOUS_STATUS_PHRASES) {
            val prompt = "Which status would you like to check: device information, battery status, or network connectivity?"
            return PlanningResult.ClarificationNeeded(
                intent = TaskIntent(
                    category = IntentCategory.UNSUPPORTED,
                    extractedTask = trimmed,
                    support = IntentSupport.ClarificationRequired(prompt)
                ),
                prompt = prompt
            )
        }

        if (normalized in UNSUPPORTED_SYSTEM_PHRASES) {
            val reason = "Notification access is not supported in HELIOS."
            return PlanningResult.Unsupported(
                intent = TaskIntent(
                    category = IntentCategory.UNSUPPORTED,
                    extractedTask = trimmed,
                    support = IntentSupport.Unsupported(reason)
                ),
                message = reason,
                suggestedGuidance = "Ask for device information, battery status, or network connectivity instead."
            )
        }

        val noToolReason = "No deterministic tool matches \"$trimmed\"."
        val intent = TaskIntent(
            category = IntentCategory.UNSUPPORTED,
            extractedTask = trimmed,
            support = IntentSupport.Unsupported(noToolReason)
        )
        return PlanningResult.NoToolMatch(
            intent = intent,
            reason = noToolReason
        )
    }

    private fun extractClipboardText(trimmed: String): String? {
        val rawExtract = CLIPBOARD_TO_REGEX.matchEntire(trimmed)?.groupValues?.getOrNull(1)
            ?: CLIPBOARD_COLON_REGEX.matchEntire(trimmed)?.groupValues?.getOrNull(1)
            ?: return null
        val cleaned = rawExtract.trim()
        if (cleaned.length >= 2 &&
            ((cleaned.startsWith('"') && cleaned.endsWith('"')) ||
                (cleaned.startsWith('\'') && cleaned.endsWith('\'')))
        ) {
            return cleaned.substring(1, cleaned.length - 1)
        }
        return cleaned
    }

    private fun planClipboardWrite(
        request: AgentRequest,
        rawText: String,
    ): PlanningResult {
        if (rawText.isBlank()) {
            val prompt = "What text would you like me to copy to your clipboard?"
            return PlanningResult.ClarificationNeeded(
                intent = TaskIntent(
                    category = IntentCategory.SYSTEM_CLIPBOARD_WRITE,
                    extractedTask = request.rawText.trim(),
                    support = IntentSupport.ClarificationRequired(prompt)
                ),
                prompt = prompt
            )
        }

        if (rawText.length > ClipboardWriteTool.MAX_TEXT_LENGTH) {
            val reason = "Clipboard text exceeds the maximum allowed length of ${ClipboardWriteTool.MAX_TEXT_LENGTH} characters."
            return PlanningResult.Unsupported(
                intent = TaskIntent(
                    category = IntentCategory.SYSTEM_CLIPBOARD_WRITE,
                    extractedTask = "Copy ${rawText.length} characters to clipboard",
                    support = IntentSupport.Unsupported(reason)
                ),
                message = reason,
                suggestedGuidance = "Shorten the text to ${ClipboardWriteTool.MAX_TEXT_LENGTH} characters or fewer and try again."
            )
        }

        return singleStepPlan(
            request = request,
            category = IntentCategory.SYSTEM_CLIPBOARD_WRITE,
            extractedTask = "Copy ${rawText.length} characters to Android clipboard",
            toolId = ClipboardWriteTool.TOOL_ID,
            input = ToolInput.ClipboardWrite(text = rawText),
            explanation = "Replace the current clipboard contents after explicit user confirmation.",
            requiresConfirmation = true
        )
    }

    private suspend fun planApplicationLaunch(
        request: AgentRequest,
        trimmed: String,
        appQuery: String,
        provider: suspend () -> SystemReadResult<List<InstalledAppSummary>>,
    ): PlanningResult {
        val apps = when (val discovery = provider()) {
            is SystemReadResult.Success -> discovery.value
            is SystemReadResult.Unavailable -> {
                return PlanningResult.Unsupported(
                    intent = TaskIntent(
                        category = IntentCategory.SYSTEM_APP_LAUNCH,
                        extractedTask = trimmed,
                        support = IntentSupport.Unsupported(discovery.reason)
                    ),
                    message = discovery.reason,
                    suggestedGuidance = "Application launching is unavailable right now."
                )
            }
        }

        val matches = resolveLaunchCandidates(appQuery, apps)
        return when {
            matches.isEmpty() -> {
                val reason = "No launchable application matching \"$appQuery\" was found on this device."
                PlanningResult.Unsupported(
                    intent = TaskIntent(
                        category = IntentCategory.SYSTEM_APP_LAUNCH,
                        extractedTask = trimmed,
                        support = IntentSupport.Unsupported(reason)
                    ),
                    message = reason,
                    suggestedGuidance = "Ask \"Show installed apps\" to see available launchable apps."
                )
            }

            matches.size == 1 -> {
                val target = matches.single()
                singleStepPlan(
                    request = request,
                    category = IntentCategory.SYSTEM_APP_LAUNCH,
                    extractedTask = "Launch ${target.displayName} (${target.packageName})",
                    toolId = LaunchAppTool.TOOL_ID,
                    input = ToolInput.LaunchApp(
                        displayName = target.displayName,
                        packageName = target.packageName,
                        activityName = target.activityName
                    ),
                    explanation = "Launch ${target.displayName} in the foreground after explicit user confirmation.",
                    requiresConfirmation = true
                )
            }

            else -> {
                val options = matches
                    .take(MAX_CLARIFICATION_CANDIDATES)
                    .joinToString(separator = ", ") { "${it.displayName} (${it.packageName})" }
                val prompt = "Multiple apps match \"$appQuery\": $options. Please specify the exact app name or package."
                PlanningResult.ClarificationNeeded(
                    intent = TaskIntent(
                        category = IntentCategory.SYSTEM_APP_LAUNCH,
                        extractedTask = trimmed,
                        support = IntentSupport.ClarificationRequired(prompt)
                    ),
                    prompt = prompt
                )
            }
        }
    }

    private fun resolveLaunchCandidates(
        appQuery: String,
        apps: List<InstalledAppSummary>,
    ): List<InstalledAppSummary> {
        val queryLower = appQuery.lowercase(Locale.US)
        val exactPackage = apps.filter { it.packageName.lowercase(Locale.US) == queryLower }
        if (exactPackage.isNotEmpty()) {
            return exactPackage
        }

        val exactLabel = apps.filter { it.displayName.lowercase(Locale.US) == queryLower }
        if (exactLabel.isNotEmpty()) {
            return exactLabel
        }

        val wordOrPrefix = apps.filter { app ->
            val label = app.displayName.lowercase(Locale.US)
            label.startsWith(queryLower) || label.split(WHITESPACE_REGEX).any { it == queryLower }
        }
        if (wordOrPrefix.isNotEmpty()) {
            return wordOrPrefix
        }

        return apps.filter { app ->
            app.displayName.lowercase(Locale.US).contains(queryLower)
        }
    }

    private fun singleStepPlan(
        request: AgentRequest,
        category: IntentCategory,
        extractedTask: String,
        toolId: String,
        input: ToolInput,
        explanation: String,
        requiresConfirmation: Boolean = false,
    ): PlanningResult.Planned {
        val intent = TaskIntent(
            category = category,
            extractedTask = extractedTask,
            support = IntentSupport.Supported
        )
        val step = PlanStep(
            id = UUID.randomUUID().toString(),
            toolId = toolId,
            input = input,
            requiresConfirmation = requiresConfirmation
        )
        val plan = TaskPlan(
            id = UUID.randomUUID().toString(),
            requestId = request.id,
            steps = listOf(step),
            explanation = explanation
        )
        return PlanningResult.Planned(intent = intent, plan = plan)
    }

    private companion object {
        val CAPABILITY_PHRASES = setOf(
            "what can you do",
            "what are your capabilities"
        )
        val BATTERY_OVERVIEW_PHRASES = setOf(
            "battery status",
            "what is my battery status",
            "what's my battery status",
            "whats my battery status",
            "show my battery status",
            "check my battery",
            "check battery"
        )
        val BATTERY_LEVEL_PHRASES = setOf(
            "what is my battery level",
            "what's my battery level",
            "whats my battery level",
            "what is the battery level",
            "check battery level",
            "battery level",
            "my battery level",
            "how much battery do i have"
        )
        val CHARGING_PHRASES = setOf(
            "is my phone charging",
            "is my device charging",
            "am i charging",
            "is it charging",
            "charging status",
            "check charging status"
        )
        val WIFI_PHRASES = setOf(
            "is wifi connected",
            "is wi-fi connected",
            "is my wifi connected",
            "is my wi-fi connected",
            "check wifi",
            "check wi-fi",
            "wifi status",
            "wi-fi status",
            "check wifi status",
            "check wi-fi status"
        )
        val MOBILE_DATA_PHRASES = setOf(
            "is mobile data connected",
            "is cellular connected",
            "mobile data status",
            "cellular status",
            "check mobile data",
            "check cellular"
        )
        val NETWORK_OVERVIEW_PHRASES = setOf(
            "network status",
            "check network status",
            "check my network status",
            "what is my network status",
            "what's my network status",
            "is internet connected",
            "am i online",
            "check connectivity",
            "connectivity status",
            "network connectivity"
        )
        val ANDROID_VERSION_PHRASES = setOf(
            "show my android version",
            "what is my android version",
            "what's my android version",
            "whats my android version",
            "android version",
            "check android version"
        )
        val DEVICE_OVERVIEW_PHRASES = setOf(
            "show my device information",
            "show my device info",
            "show device information",
            "show device info",
            "device information",
            "device info",
            "what is my device model",
            "what's my device model",
            "device model",
            "show system info",
            "check device info",
            "check device information"
        )
        val INSTALLED_APPS_PHRASES = setOf(
            "show installed apps",
            "list installed apps",
            "installed apps",
            "what apps are installed",
            "show my apps",
            "list my apps",
            "list apps",
            "show apps",
            "show installed applications",
            "list installed applications"
        )
        val AMBIGUOUS_CLIPBOARD_PHRASES = setOf(
            "copy",
            "clipboard",
            "copy to clipboard",
            "copy to my clipboard",
            "copy to the clipboard",
            "copy text to clipboard",
            "copy this to clipboard",
            "copy something to clipboard",
            "write to clipboard",
            "clipboard copy"
        )
        val CLIPBOARD_TO_REGEX = Regex(
            pattern = "^(?:copy|put)\\s+(.+?)\\s+to\\s+(?:my\\s+|the\\s+)?clipboard[.?!]*$",
            option = RegexOption.IGNORE_CASE
        )
        val CLIPBOARD_COLON_REGEX = Regex(
            pattern = "^(?:copy\\s+to\\s+(?:my\\s+|the\\s+)?clipboard|write\\s+to\\s+(?:my\\s+|the\\s+)?clipboard|clipboard\\s+copy)(?:\\s*:\\s*|\\s+)(.+)$",
            option = RegexOption.IGNORE_CASE
        )
        val COMPOUND_TRAILING_ACTION_REGEX = Regex(
            pattern = "\\s+and\\s+(?:open|launch|start|check|show)\\s+",
            option = RegexOption.IGNORE_CASE
        )
        val AMBIGUOUS_LAUNCH_PHRASES = setOf(
            "open",
            "launch",
            "start",
            "open app",
            "launch app",
            "open an app",
            "launch an app"
        )
        val FIND_APP_PREFIX_REGEX = Regex("^(?:find|search)\\s+(?:installed\\s+)?apps?(?:\\s+(.*))?$")
        val LAUNCH_APP_REGEX = Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(?:app\\s+|application\\s+)?(.+)$")
        const val MAX_CLARIFICATION_CANDIDATES = 5
        val AMBIGUOUS_STATUS_PHRASES = setOf(
            "status",
            "check status",
            "show status",
            "check my status",
            "show my status",
            "check device status",
            "show device status",
            "device status",
            "check system status",
            "system status"
        )
        val UNSUPPORTED_SYSTEM_PHRASES = setOf(
            "read my notifications",
            "check my notifications",
            "show my notifications",
            "notifications"
        )
        val TRAILING_PUNCTUATION_REGEX = Regex("[?.!]+$")
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
