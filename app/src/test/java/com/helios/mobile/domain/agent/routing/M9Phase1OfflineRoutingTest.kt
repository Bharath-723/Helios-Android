package com.helios.mobile.domain.agent.routing

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.AgentResult
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.FallbackEligibility
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.RoutingReason
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.PowerSource
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class M9Phase1OfflineRoutingTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun parserDistinguishesDirectivesFromExplanatoryTextAndQuotedExamples() {
        val d1 = OfflineDirectiveParser.parse("Answer offline: Why is the sky blue?")
        assertTrue(d1.explicitOfflineOnly)
        assertEquals("Why is the sky blue?", d1.effectivePrompt)

        val d2 = OfflineDirectiveParser.parse("Use the local model: Analyze database tradeoffs step by step")
        assertTrue(d2.explicitOfflineOnly)
        assertEquals("Analyze database tradeoffs step by step", d2.effectivePrompt)

        val d3 = OfflineDirectiveParser.parse("Answer without using cloud AI: Summarize WAL mode.")
        assertTrue(d3.explicitOfflineOnly)
        assertEquals("Summarize WAL mode.", d3.effectivePrompt)

        val d4 = OfflineDirectiveParser.parse("Run locally: List benefits of SQLite indexes.")
        assertTrue(d4.explicitOfflineOnly)
        assertEquals("List benefits of SQLite indexes.", d4.effectivePrompt)

        val non1 = OfflineDirectiveParser.parse("Explain offline learning")
        assertFalse(non1.explicitOfflineOnly)
        assertEquals("Explain offline learning", non1.effectivePrompt)

        val non2 = OfflineDirectiveParser.parse("What is cloud computing?")
        assertFalse(non2.explicitOfflineOnly)

        val quoted1 = OfflineDirectiveParser.parse("\"Answer offline: Why is the sky blue?\"")
        assertFalse(quoted1.explicitOfflineOnly)

        val quoted2 = OfflineDirectiveParser.parse("Describe what \"Run locally: test\" means")
        assertFalse(quoted2.explicitOfflineOnly)
    }

    @Test
    fun offlineDirective_routesToLocalAndBlocksCloudEvenWhenGlobalCloudEnabled() = runTest {
        val localPrompts = mutableListOf<String>()
        var cloudCalls = 0
        val orchestrator = buildOrchestrator(
            localAvailable = true,
            localFails = false,
            cloudEnabled = true,
            onLocalPrompt = { localPrompts += it },
            onCloudCall = { cloudCalls++ },
        )

        val events = orchestrator.execute(
            AgentRequest(
                id = "req-off-1",
                rawText = "Use the local model: Analyze CAP theorem tradeoffs step by step.",
            )
        ).toList()

        val routed = events.filterIsInstance<AgentProgress.Routed>().single().decision
        assertEquals(ExecutionRoute.LOCAL_MODEL, routed.selectedRoute)
        assertTrue(routed.fallbackEligibility is FallbackEligibility.Ineligible)
        assertTrue(
            routed.rejectedRoutes.any {
                it.route == ExecutionRoute.CLOUD_MODEL && it.reason == RoutingReason.EXPLICIT_OFFLINE_DIRECTIVE
            }
        )

        val completed = events.last() as AgentProgress.Completed
        assertEquals(ExecutionRoute.LOCAL_MODEL, completed.result.routingMetadata!!.actualRoute)
        assertEquals(listOf("Analyze CAP theorem tradeoffs step by step."), localPrompts)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun offlineDirective_withUnavailableLocalModel_doesNotUseCloud() = runTest {
        var cloudCalls = 0
        val orchestrator = buildOrchestrator(
            localAvailable = false,
            localFails = false,
            cloudEnabled = true,
            onCloudCall = { cloudCalls++ },
        )

        val events = orchestrator.execute(
            AgentRequest(
                id = "req-off-unavail",
                rawText = "Answer without using cloud AI: Explain photosynthesis.",
            )
        ).toList()

        assertTrue(events.last() is AgentProgress.Unsupported)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun offlineDirective_withLocalRuntimeFailure_doesNotFallbackToCloud() = runTest {
        var cloudCalls = 0
        val orchestrator = buildOrchestrator(
            localAvailable = true,
            localFails = true,
            cloudEnabled = true,
            onCloudCall = { cloudCalls++ },
        )

        val events = orchestrator.execute(
            AgentRequest(
                id = "req-off-fail",
                rawText = "Run locally: Explain ocean currents.",
            )
        ).toList()

        assertTrue(events.last() is AgentProgress.Failed)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun offlineDirective_combinedWithSystemTool_executesToolLocallyAndPreservesConfirmation() = runTest {
        var cloudCalls = 0
        val gateway = FakeSystemGateway()
        val orchestrator = buildOrchestrator(
            localAvailable = true,
            localFails = false,
            cloudEnabled = true,
            gateway = gateway,
            onCloudCall = { cloudCalls++ },
        )

        val batteryEvents = orchestrator.execute(
            AgentRequest(
                id = "req-off-battery",
                rawText = "Answer offline: What is my battery level?",
            )
        ).toList()
        val batteryCompleted = batteryEvents.last() as AgentProgress.Completed
        assertEquals(ExecutionRoute.TOOL_EXECUTION, batteryCompleted.result.routingMetadata!!.actualRoute)
        assertTrue(batteryCompleted.result.output.contains("82"))

        val launchEvents = orchestrator.execute(
            AgentRequest(
                id = "req-off-launch",
                rawText = "Run locally: Open Settings",
            )
        ).toList()
        assertTrue(launchEvents.any { it is AgentProgress.ConfirmationRequired })
        assertEquals(0, gateway.launchCalls)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun ordinaryAndQuotedOfflinePhrases_allowCloudForComplexPromptsWhenCloudEnabled() = runTest {
        var cloudCalls = 0
        val orchestrator = buildOrchestrator(
            localAvailable = true,
            localFails = false,
            cloudEnabled = true,
            onCloudCall = { cloudCalls++ },
        )

        val events1 = orchestrator.execute(
            AgentRequest(
                id = "req-ord-1",
                rawText = "Explain in detail how offline learning works compared to online training",
            )
        ).toList()
        assertEquals(ExecutionRoute.CLOUD_MODEL, (events1.last() as AgentProgress.Completed).result.routingMetadata!!.actualRoute)

        val events2 = orchestrator.execute(
            AgentRequest(
                id = "req-quoted-1",
                rawText = "Compare step by step what \"Answer offline: test\" means in prompts",
            )
        ).toList()
        assertEquals(ExecutionRoute.CLOUD_MODEL, (events2.last() as AgentProgress.Completed).result.routingMetadata!!.actualRoute)
        assertEquals(2, cloudCalls)
    }

    @Test
    fun offlineDirective_withSensitiveContent_keepsPrivacyAndNeverCallsCloud() = runTest {
        var cloudCalls = 0
        val orchestratorLocalUp = buildOrchestrator(
            localAvailable = true,
            localFails = false,
            cloudEnabled = true,
            onCloudCall = { cloudCalls++ },
        )
        val eventsUp = orchestratorLocalUp.execute(
            AgentRequest(
                id = "req-off-sens-1",
                rawText = "Answer offline: Why did my synthetic token HELIOS-001 expire?",
            )
        ).toList()
        val routedUp = eventsUp.filterIsInstance<AgentProgress.Routed>().single().decision
        assertEquals(ExecutionRoute.LOCAL_MODEL, routedUp.selectedRoute)
        assertEquals(0, cloudCalls)

        val orchestratorLocalDown = buildOrchestrator(
            localAvailable = false,
            localFails = false,
            cloudEnabled = true,
            onCloudCall = { cloudCalls++ },
        )
        val eventsDown = orchestratorLocalDown.execute(
            AgentRequest(
                id = "req-off-sens-2",
                rawText = "Answer offline: Check my synthetic secret HELIOS-001.",
            )
        ).toList()
        assertTrue(eventsDown.last() is AgentProgress.Unsupported)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun chatViewModel_preservesOriginalUserMessageInHistoryWhileExecutingStrippedOfflinePrompt() = runTest {
        val fakeChatRepo = InMemoryChatRepo()
        val seenLocalPrompts = mutableListOf<String>()
        var cloudCalls = 0
        val orchestrator = buildOrchestrator(
            localAvailable = true,
            localFails = false,
            cloudEnabled = true,
            onLocalPrompt = { seenLocalPrompts += it },
            onCloudCall = { cloudCalls++ },
        )
        val viewModel = ChatViewModel(
            chatRepository = fakeChatRepo,
            agentOrchestrator = orchestrator,
        )

        val originalInput = "Answer offline: What causes ocean tides?"
        assertTrue(viewModel.sendMessage(originalInput))
        advanceUntilIdle()

        assertEquals(listOf("What causes ocean tides?"), seenLocalPrompts)
        assertEquals(0, cloudCalls)
        assertNotNull(fakeChatRepo.messages.value.firstOrNull { it.text == originalInput })
    }

    private fun buildOrchestrator(
        localAvailable: Boolean,
        localFails: Boolean,
        cloudEnabled: Boolean,
        gateway: FakeSystemGateway = FakeSystemGateway(),
        onLocalPrompt: (String) -> Unit = {},
        onCloudCall: () -> Unit = {},
    ): DefaultAgentOrchestrator {
        val cap = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
            maxContextTokens = 4096,
        )
        val localExecutor = object : LocalModelExecutor {
            override fun availability(): ModelAvailability =
                if (localAvailable) ModelAvailability.Available("gemma3-1b-it-int4", cap, 250L)
                else ModelAvailability.Unavailable("Local model missing")

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                onLocalPrompt(request.rawText)
                if (localFails) {
                    emit(
                        ModelStreamEvent.Failure(
                            ModelExecutionResult.Failure(request.id, "gemma3-1b-it-int4", "Local runtime crashed")
                        )
                    )
                } else {
                    emit(ModelStreamEvent.TokenChunk(request.id, "gemma3-1b-it-int4", "Local reply"))
                    emit(ModelStreamEvent.Completed(ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", "Local reply")))
                }
            }

            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                onLocalPrompt(request.rawText)
                return if (localFails) ModelExecutionResult.Failure(request.id, "gemma3-1b-it-int4", "Local crashed")
                else ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", "Local reply")
            }
        }
        val cloudExecutor = object : CloudModelExecutor {
            override fun availability(): ModelAvailability =
                if (cloudEnabled) ModelAvailability.Available("gemini-2.5-flash", cap, 300L)
                else ModelAvailability.Unavailable("Cloud disabled")

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                onCloudCall()
                emit(ModelStreamEvent.TokenChunk(request.id, "gemini-2.5-flash", "Cloud reply"))
                emit(ModelStreamEvent.Completed(ModelExecutionResult.Success(request.id, "gemini-2.5-flash", "Cloud reply")))
            }

            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                onCloudCall()
                return ModelExecutionResult.Success(request.id, "gemini-2.5-flash", "Cloud reply")
            }
        }
        val toolRegistry = DefaultToolRegistry(
            listOf(
                BatteryStatusTool(gateway),
                LaunchAppTool(gateway),
            )
        )
        val approvalCoordinator = InMemoryExecutionApprovalCoordinator()
        return DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(installedAppsProvider = { gateway.listInstalledApps() }),
            toolRegistry = toolRegistry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            requestAnalyzer = RuleBasedRequestAnalyzer(),
            cahraRouter = DefaultCahraRouter(),
            routingContextProvider = object : RoutingContextProvider {
                override fun currentContext(): RoutingContext = RoutingContext(
                    localModel = localExecutor.availability(),
                    cloudModel = cloudExecutor.availability(),
                    network = NetworkAvailability.Available(),
                    constraints = RoutingConstraints(
                        allowCloudProcessing = cloudEnabled,
                        allowUnclassifiedInCloud = cloudEnabled,
                        allowFallback = true,
                    ),
                )
            },
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor,
            toolExecutionAdapter = DefaultToolExecutionAdapter(
                toolRegistry = toolRegistry,
                executionPolicy = DefaultExecutionPolicy(),
                resultVerifier = DefaultResultVerifier(),
                maxSteps = 5,
                approvalCoordinator = approvalCoordinator,
            ),
        )
    }

    private class FakeSystemGateway : SystemToolsGateway {
        var launchCalls = 0
        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> =
            SystemReadResult.Success(
                BatteryStatusSnapshot(
                    levelPercent = 82,
                    chargeState = BatteryChargeState.DISCHARGING,
                    powerSource = PowerSource.BATTERY,
                    isPowerSaveMode = false,
                    temperatureCelsius = 30.0,
                    health = BatteryHealthStatus.GOOD,
                )
            )

        override suspend fun readNetworkStatus() = SystemReadResult.Unavailable("unused")

        override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> =
            SystemReadResult.Success(
                listOf(InstalledAppSummary("Settings", "com.android.settings", ".Settings"))
            )

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            launchCalls++
            return AppLaunchOutcome.Launched(InstalledAppSummary("Settings", packageName, activityName))
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome =
            ClipboardWriteOutcome.Failed("unused")
    }

    private class InMemoryChatRepo : ChatRepository {
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        override fun observeMessages(): Flow<List<ChatMessage>> = messages
        override suspend fun saveMessage(message: ChatMessage) {
            messages.value = messages.value + message
        }
    }
}
