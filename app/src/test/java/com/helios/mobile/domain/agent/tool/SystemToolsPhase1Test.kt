package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.BatteryQueryAspect
import com.helios.mobile.domain.agent.model.DeviceInfoAspect
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.NetworkQueryAspect
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.PolicyDecision
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.agent.verification.VerificationResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemToolsPhase1Test {

    private class FakeSystemToolsGateway(
        var deviceResult: SystemReadResult<DeviceInfoSnapshot> = SystemReadResult.Success(
            DeviceInfoSnapshot(
                manufacturer = "realme",
                brand = "realme",
                model = "RMX3521",
                androidVersion = "14",
                sdkInt = 34,
                securityPatch = "2024-05-05",
                supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
                totalRamBytes = 8L * 1024L * 1024L * 1024L,
                availableRamBytes = 3L * 1024L * 1024L * 1024L,
                lowMemory = false,
                internalStorageTotalBytes = 128L * 1024L * 1024L * 1024L,
                internalStorageAvailableBytes = 64L * 1024L * 1024L * 1024L,
                cpuCores = 8
            )
        ),
        var batteryResult: SystemReadResult<BatteryStatusSnapshot> = SystemReadResult.Success(
            BatteryStatusSnapshot(
                levelPercent = 82,
                chargeState = BatteryChargeState.CHARGING,
                powerSource = PowerSource.AC,
                isPowerSaveMode = false,
                temperatureCelsius = 31.5,
                health = BatteryHealthStatus.GOOD
            )
        ),
        var networkResult: SystemReadResult<NetworkStatusSnapshot> = SystemReadResult.Success(
            NetworkStatusSnapshot(
                isConnected = true,
                activeTransport = NetworkTransportKind.WIFI,
                hasInternetCapability = true,
                isValidated = true,
                isMetered = false,
                isVpnActive = false
            )
        )
    ) : SystemToolsGateway {
        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> = deviceResult
        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> = batteryResult
        override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> = networkResult
    }

    @Test
    fun deviceInfoTool_returnsAndroidVersionAndOverviewAndHandlesUnavailable() = runTest {
        val gateway = FakeSystemToolsGateway()
        val tool = DeviceInfoTool(gateway)

        assertEquals(RiskLevel.READ_ONLY, tool.riskLevel)
        assertFalse(tool.requiresConfirmation)

        val versionRes = tool.execute("s1", ToolInput.DeviceInfoQuery(DeviceInfoAspect.ANDROID_VERSION))
            as ToolResult.Success
        assertTrue(versionRes.output.contains("Android 14"))
        assertTrue(versionRes.output.contains("API 34"))
        assertTrue(versionRes.output.contains("RMX3521"))

        val overviewRes = tool.execute("s2", ToolInput.None) as ToolResult.Success
        assertTrue(overviewRes.output.contains("8.00 GB total"))
        assertTrue(overviewRes.output.contains("64.00 GB free"))
        assertTrue(overviewRes.output.contains("arm64-v8a"))

        val badInput = tool.execute("s3", ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL))
        assertTrue(badInput is ToolResult.Failure)

        gateway.deviceResult = SystemReadResult.Unavailable("System service missing")
        val unavailable = tool.execute("s4", ToolInput.DeviceInfoQuery(DeviceInfoAspect.OVERVIEW))
            as ToolResult.Failure
        assertEquals("System service missing", unavailable.reason)
    }

    @Test
    fun batteryStatusTool_returnsLevelChargingOverviewAndHandlesUnavailable() = runTest {
        val gateway = FakeSystemToolsGateway()
        val tool = BatteryStatusTool(gateway)

        assertEquals(RiskLevel.READ_ONLY, tool.riskLevel)
        assertFalse(tool.requiresConfirmation)

        val levelRes = tool.execute("s1", ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL))
            as ToolResult.Success
        assertTrue(levelRes.output.contains("82%"))
        assertTrue(levelRes.output.contains("Charging (via AC adapter)"))

        val chargingRes = tool.execute("s2", ToolInput.BatteryQuery(BatteryQueryAspect.CHARGING_STATUS))
            as ToolResult.Success
        assertTrue(chargingRes.output.contains("Yes, your device is charging"))

        gateway.batteryResult = SystemReadResult.Success(
            BatteryStatusSnapshot(
                levelPercent = 47,
                chargeState = BatteryChargeState.DISCHARGING,
                powerSource = PowerSource.BATTERY,
                isPowerSaveMode = true,
                temperatureCelsius = 29.0,
                health = BatteryHealthStatus.GOOD
            )
        )
        val dischargingRes = tool.execute("s3", ToolInput.BatteryQuery(BatteryQueryAspect.CHARGING_STATUS))
            as ToolResult.Success
        assertTrue(dischargingRes.output.contains("No, your device is not charging"))
        assertTrue(dischargingRes.output.contains("Battery Saver is ON"))

        val overviewRes = tool.execute("s4", ToolInput.None) as ToolResult.Success
        assertTrue(overviewRes.output.contains("Level: 47%"))
        assertTrue(overviewRes.output.contains("Battery Saver: On"))

        val badInput = tool.execute("s5", ToolInput.NetworkQuery(NetworkQueryAspect.WIFI))
        assertTrue(badInput is ToolResult.Failure)

        gateway.batteryResult = SystemReadResult.Unavailable("Battery broadcast unavailable")
        val unavailable = tool.execute("s6", ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL))
            as ToolResult.Failure
        assertEquals("Battery broadcast unavailable", unavailable.reason)
    }

    @Test
    fun networkStatusTool_returnsWifiMobileOverviewDisconnectedAndExcludesSensitiveFields() = runTest {
        val gateway = FakeSystemToolsGateway()
        val tool = NetworkStatusTool(gateway)

        assertEquals(RiskLevel.READ_ONLY, tool.riskLevel)
        assertFalse(tool.requiresConfirmation)

        val wifiRes = tool.execute("s1", ToolInput.NetworkQuery(NetworkQueryAspect.WIFI))
            as ToolResult.Success
        assertTrue(wifiRes.output.contains("Yes, Wi-Fi is connected"))
        assertTrue(wifiRes.output.contains("validated internet access"))

        val mobileWhenWifiRes = tool.execute("s2", ToolInput.NetworkQuery(NetworkQueryAspect.MOBILE_DATA))
            as ToolResult.Success
        assertTrue(mobileWhenWifiRes.output.contains("No, mobile data is not the active connection"))

        gateway.networkResult = SystemReadResult.Success(
            NetworkStatusSnapshot(
                isConnected = true,
                activeTransport = NetworkTransportKind.CELLULAR,
                hasInternetCapability = true,
                isValidated = true,
                isMetered = true,
                isVpnActive = true
            )
        )
        val mobileRes = tool.execute("s3", ToolInput.NetworkQuery(NetworkQueryAspect.MOBILE_DATA))
            as ToolResult.Success
        assertTrue(mobileRes.output.contains("Yes, mobile data is connected"))
        assertTrue(mobileRes.output.contains("VPN is active"))

        val overviewRes = tool.execute("s4", ToolInput.None) as ToolResult.Success
        assertTrue(overviewRes.output.contains("Mobile data (Cellular)"))
        assertTrue(overviewRes.output.contains("Metered: Yes"))
        assertTrue(overviewRes.output.contains("VPN: Active"))

        gateway.networkResult = SystemReadResult.Success(
            NetworkStatusSnapshot(
                isConnected = false,
                activeTransport = NetworkTransportKind.NONE,
                hasInternetCapability = false,
                isValidated = false,
                isMetered = false,
                isVpnActive = false
            )
        )
        val offlineRes = tool.execute("s5", ToolInput.NetworkQuery(NetworkQueryAspect.WIFI))
            as ToolResult.Success
        assertTrue(offlineRes.output.contains("No, Wi-Fi is not connected"))

        val badInput = tool.execute("s6", ToolInput.DeviceInfoQuery(DeviceInfoAspect.OVERVIEW))
        assertTrue(badInput is ToolResult.Failure)

        gateway.networkResult = SystemReadResult.Unavailable("ConnectivityManager unavailable")
        val unavailable = tool.execute("s7", ToolInput.NetworkQuery(NetworkQueryAspect.OVERVIEW))
            as ToolResult.Failure
        assertEquals("ConnectivityManager unavailable", unavailable.reason)
    }

    @Test
    fun registryAndPolicy_allowPhase1ReadOnlyToolsAndRejectUnauthorizedOrPrivilegedSteps() {
        val gateway = FakeSystemToolsGateway()
        val tools = listOf(
            CapabilityInfoTool(),
            DeviceInfoTool(gateway),
            BatteryStatusTool(gateway),
            NetworkStatusTool(gateway)
        )
        val registry = DefaultToolRegistry(tools)
        val policy = DefaultExecutionPolicy()

        assertEquals(
            setOf("capability_info", "device_info", "battery_status", "network_status"),
            registry.listTools().map { it.id }.toSet()
        )
        tools.forEach { tool ->
            val step = PlanStep(id = "step-${tool.id}", toolId = tool.id, input = ToolInput.None)
            assertTrue(policy.validateStep(step, registry.findTool(tool.id)) is PolicyDecision.Allowed)
        }

        val unknownDenied = policy.validateStep(
            step = PlanStep(id = "s-missing", toolId = "installed_apps"),
            registeredTool = registry.findTool("installed_apps")
        ) as PolicyDecision.Denied
        assertEquals(AgentErrorCode.UNKNOWN_TOOL, unknownDenied.code)

        val confirmTool = object : AgentTool {
            override val id = "launch_app"
            override val description = "requires confirmation"
            override val riskLevel = RiskLevel.READ_ONLY
            override val requiresConfirmation = true
            override suspend fun execute(stepId: String, input: ToolInput): ToolResult =
                ToolResult.Success(stepId, id, "never")
        }
        val confirmDenied = policy.validateStep(
            step = PlanStep(id = "s-confirm", toolId = "launch_app"),
            registeredTool = confirmTool
        ) as PolicyDecision.Denied
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, confirmDenied.code)
    }

    @Test
    fun resultVerifier_verifiesValidOutputsAndRejectsEmptyOrMismatchedToolOutputs() {
        val tool = BatteryStatusTool(FakeSystemToolsGateway())
        val step = PlanStep("s1", BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL))
        val verifier = DefaultResultVerifier()

        val ok = verifier.verify(step, tool, ToolResult.Success("s1", BatteryStatusTool.TOOL_ID, "Battery level is 82%"))
        assertTrue(ok is VerificationResult.Verified)

        val blank = verifier.verify(step, tool, ToolResult.Success("s1", BatteryStatusTool.TOOL_ID, "   "))
        assertTrue(blank is VerificationResult.Rejected)

        val mismatch = verifier.verify(step, tool, ToolResult.Success("s1", DeviceInfoTool.TOOL_ID, "oops"))
        assertTrue(mismatch is VerificationResult.Rejected)
    }

    @Test
    fun plannerAndCahra_routeSystemToolQueriesAndHandleClarificationAndUnsupported() = runTest {
        val planner = RuleBasedTaskPlanner()
        val analyzer = RuleBasedRequestAnalyzer()
        val router = DefaultCahraRouter()
        val constraints = RoutingConstraints()
        val emptyContext = RoutingContext(
            localModel = ModelAvailability.Unavailable("Not loaded"),
            cloudModel = ModelAvailability.Unavailable("Disabled"),
            network = NetworkAvailability.Unavailable("Offline"),
            constraints = constraints
        )

        val cases = listOf(
            "What is my battery status?" to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.OVERVIEW)),
            "What's my battery status?" to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.OVERVIEW)),
            "Show my battery status." to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.OVERVIEW)),
            "Battery status" to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.OVERVIEW)),
            "What is my battery level?" to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.LEVEL)),
            "Is my phone charging?" to Triple(IntentCategory.SYSTEM_BATTERY_STATUS, BatteryStatusTool.TOOL_ID, ToolInput.BatteryQuery(BatteryQueryAspect.CHARGING_STATUS)),
            "Is Wi-Fi connected?" to Triple(IntentCategory.SYSTEM_NETWORK_STATUS, NetworkStatusTool.TOOL_ID, ToolInput.NetworkQuery(NetworkQueryAspect.WIFI)),
            "Is mobile data connected?" to Triple(IntentCategory.SYSTEM_NETWORK_STATUS, NetworkStatusTool.TOOL_ID, ToolInput.NetworkQuery(NetworkQueryAspect.MOBILE_DATA)),
            "Show my Android version." to Triple(IntentCategory.SYSTEM_DEVICE_INFO, DeviceInfoTool.TOOL_ID, ToolInput.DeviceInfoQuery(DeviceInfoAspect.ANDROID_VERSION)),
            "Show my device information." to Triple(IntentCategory.SYSTEM_DEVICE_INFO, DeviceInfoTool.TOOL_ID, ToolInput.DeviceInfoQuery(DeviceInfoAspect.OVERVIEW))
        )

        cases.forEachIndexed { idx, (prompt, expected) ->
            val request = AgentRequest("req-$idx", prompt)
            val planningResult = planner.plan(request) as PlanningResult.Planned
            assertEquals(expected.first, planningResult.intent.category)
            val step = planningResult.plan.steps.single()
            assertEquals(expected.second, step.toolId)
            assertEquals(expected.third, step.input)

            val routingReq = analyzer.analyze(request, planningResult)
            assertTrue(routingReq.hasMatchingTool)
            val decision = router.route(routingReq, emptyContext)
            assertEquals(ExecutionRoute.TOOL_EXECUTION, decision.selectedRoute)
        }

        val ambiguousReq = AgentRequest("req-ambig", "Check status.")
        val ambiguousPlan = planner.plan(ambiguousReq)
        assertTrue(ambiguousPlan is PlanningResult.ClarificationNeeded)
        val ambiguousRouting = analyzer.analyze(ambiguousReq, ambiguousPlan)
        assertEquals(ExecutionRoute.CLARIFICATION, router.route(ambiguousRouting, emptyContext).selectedRoute)

        val notifReq = AgentRequest("req-notif", "Read my notifications.")
        val notifPlan = planner.plan(notifReq)
        assertTrue(notifPlan is PlanningResult.Unsupported)
        val notifRouting = analyzer.analyze(notifReq, notifPlan)
        assertEquals(ExecutionRoute.UNSUPPORTED, router.route(notifRouting, emptyContext).selectedRoute)

        val generalReq = AgentRequest("req-gen", "Explain Kotlin coroutines")
        assertTrue(planner.plan(generalReq) is PlanningResult.NoToolMatch)
    }

    @Test
    fun orchestratorEndToEnd_executesPhase1SystemToolsAndReportsRoutingMetadata() = runTest {
        val gateway = FakeSystemToolsGateway()
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(
                listOf(
                    CapabilityInfoTool(),
                    DeviceInfoTool(gateway),
                    BatteryStatusTool(gateway),
                    NetworkStatusTool(gateway)
                )
            ),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier()
        )

        val batteryEvents = orchestrator.execute(AgentRequest("e2e-1", "What is my battery level?")).toList()
        val batteryCompleted = batteryEvents.last() as AgentProgress.Completed
        assertEquals(BatteryStatusTool.TOOL_ID, batteryCompleted.result.completedSteps.single().toolId)
        assertTrue(batteryCompleted.result.output.contains("82%"))
        assertEquals(ExecutionRoute.TOOL_EXECUTION, batteryCompleted.result.routingMetadata?.actualRoute)

        val wifiEvents = orchestrator.execute(AgentRequest("e2e-2", "Is Wi-Fi connected?")).toList()
        val wifiCompleted = wifiEvents.last() as AgentProgress.Completed
        assertEquals(NetworkStatusTool.TOOL_ID, wifiCompleted.result.completedSteps.single().toolId)
        assertTrue(wifiCompleted.result.output.contains("Yes, Wi-Fi is connected"))
        assertEquals(ExecutionRoute.TOOL_EXECUTION, wifiCompleted.result.routingMetadata?.actualRoute)

        val androidEvents = orchestrator.execute(AgentRequest("e2e-3", "Show my Android version.")).toList()
        val androidCompleted = androidEvents.last() as AgentProgress.Completed
        assertEquals(DeviceInfoTool.TOOL_ID, androidCompleted.result.completedSteps.single().toolId)
        assertTrue(androidCompleted.result.output.contains("Android 14"))
        assertEquals(ExecutionRoute.TOOL_EXECUTION, androidCompleted.result.routingMetadata?.actualRoute)

        gateway.batteryResult = SystemReadResult.Unavailable("Power service unavailable")
        val failedEvents = orchestrator.execute(AgentRequest("e2e-4", "What is my battery level?")).toList()
        val failed = failedEvents.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, failed.result.error.code)
        assertEquals("Power service unavailable", failed.result.error.message)
    }

    @Test
    fun orchestrator_batteryStatusVariantsAndNotificationsNeverInvokeModelsWhenCloudIsAvailable() = runTest {
        val gateway = FakeSystemToolsGateway()
        var localCalls = 0
        var cloudCalls = 0
        val availableModel = ModelAvailability.Available(
            modelId = "cloud-gemini",
            capability = ModelCapability(
                supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
                maxContextTokens = 32768
            ),
            estimatedLatencyMs = 500L
        )
        val localExecutor = object : LocalModelExecutor {
            override fun availability(): ModelAvailability = ModelAvailability.Unavailable("Not loaded")
            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                localCalls++
                return ModelExecutionResult.Failure(request.id, null, "Unexpected local call")
            }
        }
        val cloudExecutor = object : CloudModelExecutor {
            override fun availability(): ModelAvailability = availableModel
            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                cloudCalls++
                return ModelExecutionResult.Failure(request.id, "cloud-gemini", "Unexpected cloud call")
            }
        }
        val contextProvider = DefaultRoutingContextProvider(
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor,
            networkStatusProvider = object : NetworkStatusProvider {
                override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available()
            },
            defaultConstraints = RoutingConstraints(allowCloudProcessing = true, allowUnclassifiedInCloud = true)
        )
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(
                listOf(
                    CapabilityInfoTool(),
                    DeviceInfoTool(gateway),
                    BatteryStatusTool(gateway),
                    NetworkStatusTool(gateway)
                )
            ),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            routingContextProvider = contextProvider,
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor
        )

        val statusPrompts = listOf(
            "What is my battery status?",
            "What's my battery status?",
            "Show my battery status."
        )
        statusPrompts.forEachIndexed { idx, prompt ->
            val events = orchestrator.execute(AgentRequest("bat-$idx", prompt)).toList()
            val completed = events.last() as AgentProgress.Completed
            assertEquals(BatteryStatusTool.TOOL_ID, completed.result.completedSteps.single().toolId)
            assertEquals(ExecutionRoute.TOOL_EXECUTION, completed.result.routingMetadata?.actualRoute)
            assertTrue(completed.result.output.contains("Battery status:"))
        }

        val notifEvents = orchestrator.execute(AgentRequest("notif-1", "Read my notifications.")).toList()
        val notifUnsupported = notifEvents.last() as AgentProgress.Unsupported
        assertTrue(notifUnsupported.result.reason.contains("Notification access is not supported"))
        assertEquals(0, localCalls)
        assertEquals(0, cloudCalls)
    }
}
