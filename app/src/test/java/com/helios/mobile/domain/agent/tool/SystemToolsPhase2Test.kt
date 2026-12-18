package com.helios.mobile.domain.agent.tool

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.policy.PendingConfirmation
import com.helios.mobile.domain.agent.policy.PolicyDecision
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.repository.ChatRepository
import com.helios.mobile.presentation.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SystemToolsPhase2Test {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakePhase2Gateway(
        var appsResult: SystemReadResult<List<InstalledAppSummary>> = SystemReadResult.Success(
            listOf(
                InstalledAppSummary("Calculator", "com.android.calculator2", "com.android.calculator2.Calculator"),
                InstalledAppSummary("Settings", "com.android.settings", "com.android.settings.Settings"),
                InstalledAppSummary("Camera", "com.oplus.camera", "com.oplus.camera.CameraActivity"),
                InstalledAppSummary("YouTube", "com.google.android.youtube", "com.google.android.youtube.HomeActivity"),
                InstalledAppSummary("Music", "com.heytap.music", "com.heytap.music.MainActivity"),
                InstalledAppSummary("Music", "com.alt.music", "com.alt.music.PlayerActivity"),
            )
        ),
        var nextLaunchOutcome: AppLaunchOutcome? = null,
    ) : SystemToolsGateway {
        val launchedTargets = mutableListOf<Pair<String, String>>()

        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> =
            SystemReadResult.Unavailable("unused")

        override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> = appsResult

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            launchedTargets.add(packageName to activityName)
            nextLaunchOutcome?.let { return it }
            val currentApps = (appsResult as? SystemReadResult.Success)?.value.orEmpty()
            val match = currentApps.firstOrNull { it.packageName == packageName && it.activityName == activityName }
                ?: return AppLaunchOutcome.Failed("Missing launcher activity for $packageName")
            return AppLaunchOutcome.Launched(match)
        }
    }

    private class InMemoryChatRepository : ChatRepository {
        private val messagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())
        override fun observeMessages(): Flow<List<ChatMessage>> = messagesFlow
        override suspend fun saveMessage(message: ChatMessage) {
            messagesFlow.value = messagesFlow.value + message
        }
        fun currentMessages(): List<ChatMessage> = messagesFlow.value
    }

    private fun buildOrchestrator(
        gateway: FakePhase2Gateway,
        coordinator: InMemoryExecutionApprovalCoordinator = InMemoryExecutionApprovalCoordinator(),
        clockMs: () -> Long = { System.currentTimeMillis() },
        localExecutor: LocalModelExecutor? = null,
        cloudExecutor: CloudModelExecutor? = null,
        allowCloud: Boolean = false,
    ): Pair<DefaultAgentOrchestrator, InMemoryExecutionApprovalCoordinator> {
        val registry = DefaultToolRegistry(
            listOf(
                CapabilityInfoTool(),
                InstalledAppsTool(gateway),
                LaunchAppTool(gateway),
            )
        )
        val policy = DefaultExecutionPolicy()
        val verifier = DefaultResultVerifier()
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = policy,
            resultVerifier = verifier,
            maxSteps = 5,
            approvalCoordinator = coordinator,
            clockMs = clockMs,
        )
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(installedAppsProvider = { gateway.listInstalledApps() }),
            toolRegistry = registry,
            executionPolicy = policy,
            resultVerifier = verifier,
            routingContextProvider = DefaultRoutingContextProvider(
                localModelExecutor = localExecutor ?: com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
                cloudModelExecutor = cloudExecutor ?: com.helios.mobile.domain.agent.execution.UnavailableCloudModelExecutor(),
                networkStatusProvider = object : NetworkStatusProvider {
                    override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available()
                },
                defaultConstraints = RoutingConstraints(allowCloudProcessing = allowCloud, allowUnclassifiedInCloud = allowCloud),
            ),
            localModelExecutor = localExecutor ?: com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor(),
            cloudModelExecutor = cloudExecutor ?: com.helios.mobile.domain.agent.execution.UnavailableCloudModelExecutor(),
            toolExecutionAdapter = adapter,
        )
        return orchestrator to coordinator
    }

    @Test
    fun installedAppsTool_handlesDiscoveryDuplicatesEmptyAndUnavailableStates() = runTest {
        val gateway = FakePhase2Gateway()
        val tool = InstalledAppsTool(gateway)

        assertEquals(RiskLevel.READ_ONLY, tool.riskLevel)
        assertFalse(tool.requiresConfirmation)

        val listResult = tool.execute("s1", ToolInput.InstalledAppsQuery()) as ToolResult.Success
        assertTrue(listResult.output.contains("Installed launchable applications (6):"))
        assertTrue(listResult.output.contains("Music (com.heytap.music)"))
        assertTrue(listResult.output.contains("Music (com.alt.music)"))

        val filtered = tool.execute("s2", ToolInput.InstalledAppsQuery(filter = "calc")) as ToolResult.Success
        assertTrue(filtered.output.contains("Calculator"))

        gateway.appsResult = SystemReadResult.Success(emptyList())
        val emptyResult = tool.execute("s3", ToolInput.None) as ToolResult.Success
        assertTrue(emptyResult.output.contains("No launchable applications were found"))

        gateway.appsResult = SystemReadResult.Unavailable("PackageManager unavailable")
        val unavailable = tool.execute("s4", ToolInput.None) as ToolResult.Failure
        assertEquals("PackageManager unavailable", unavailable.reason)
    }

    @Test
    fun launchPlanner_resolvesUniqueAmbiguousDuplicateAndMissingAppsAndPreservesCompoundNoMatch() = runTest {
        val gateway = FakePhase2Gateway()
        val planner = RuleBasedTaskPlanner(installedAppsProvider = { gateway.listInstalledApps() })
        val analyzer = RuleBasedRequestAnalyzer()

        val calcReq = AgentRequest("r-calc", "Open Calculator")
        val calcPlan = planner.plan(calcReq) as PlanningResult.Planned
        assertEquals(IntentCategory.SYSTEM_APP_LAUNCH, calcPlan.intent.category)
        val step = calcPlan.plan.steps.single()
        assertEquals(LaunchAppTool.TOOL_ID, step.toolId)
        assertTrue(step.requiresConfirmation)
        assertEquals(
            ToolInput.LaunchApp("Calculator", "com.android.calculator2", "com.android.calculator2.Calculator"),
            step.input
        )
        // Both discovery and launch are marked SENSITIVE so they remain local-only in CAHRA.
        assertEquals(PrivacyLevel.SENSITIVE, analyzer.analyze(calcReq, calcPlan).privacyLevel)

        val listReq = AgentRequest("r-list", "Show installed apps")
        val listPlan = planner.plan(listReq) as PlanningResult.Planned
        assertEquals(PrivacyLevel.SENSITIVE, analyzer.analyze(listReq, listPlan).privacyLevel)

        val dupReq = AgentRequest("r-dup", "Open Music")
        val dupResult = planner.plan(dupReq) as PlanningResult.ClarificationNeeded
        assertTrue(dupResult.prompt.contains("com.heytap.music"))
        assertTrue(dupResult.prompt.contains("com.alt.music"))

        val exactPkgReq = AgentRequest("r-pkg", "Open com.alt.music")
        val exactPkgPlan = planner.plan(exactPkgReq) as PlanningResult.Planned
        assertEquals("com.alt.music", (exactPkgPlan.plan.steps.single().input as ToolInput.LaunchApp).packageName)

        val missingReq = AgentRequest("r-miss", "Open NonExistentApp")
        val missingResult = planner.plan(missingReq) as PlanningResult.Unsupported
        assertTrue(missingResult.message.contains("NonExistentApp", ignoreCase = true))

        val compoundReq = AgentRequest("r-comp", "Open YouTube and play music")
        assertTrue(planner.plan(compoundReq) is PlanningResult.NoToolMatch)
    }

    @Test
    fun confirmationArchitecture_requiresApprovalAndRejectsMismatchReplayStaleAndCancelledApprovals() = runTest {
        val gateway = FakePhase2Gateway()
        var nowMs = 10_000L
        val clock: () -> Long = { nowMs }
        val coordinator = InMemoryExecutionApprovalCoordinator(clockMs = clock, approvalTtlMs = 60_000L)
        val (orchestrator, _) = buildOrchestrator(gateway, coordinator, clockMs = clock)

        // Phase A: request pauses at ConfirmationRequired without launching.
        val phaseAEvents = orchestrator.execute(AgentRequest("req-1", "Open Calculator")).toList()
        val confirmationEvent = phaseAEvents.last() as AgentProgress.ConfirmationRequired
        val pending = confirmationEvent.confirmation
        assertEquals(LaunchAppTool.TOOL_ID, pending.toolId)
        assertEquals("com.android.calculator2", pending.targetPackageName)
        assertTrue(gateway.launchedTargets.isEmpty())

        // Direct fail-closed policy validation without approval remains denied.
        val launchTool = LaunchAppTool(gateway)
        val directPolicy = DefaultExecutionPolicy().validateStep(pending.plan.steps.single(), launchTool)
        assertTrue(directPolicy is PolicyDecision.Denied)

        // Mismatched requestId/stepId/toolId cannot mint approval.
        assertTrue(
            coordinator.approveFromUser(pending.confirmationId, "wrong-req", pending.stepId, pending.toolId)
                is ApprovalIssueResult.Rejected
        )
        assertTrue(
            coordinator.approveFromUser(pending.confirmationId, pending.requestId, "wrong-step", pending.toolId)
                is ApprovalIssueResult.Rejected
        )
        assertTrue(
            coordinator.approveFromUser(pending.confirmationId, pending.requestId, pending.stepId, "wrong_tool")
                is ApprovalIssueResult.Rejected
        )

        // Valid approval executes target exactly once.
        val issued = coordinator.approveFromUser(
            pending.confirmationId,
            pending.requestId,
            pending.stepId,
            pending.toolId
        ) as ApprovalIssueResult.Approved

        val phaseBEvents = orchestrator.executeConfirmed(pending, issued.token).toList()
        val completed = phaseBEvents.last() as AgentProgress.Completed
        assertEquals("Launched Calculator (com.android.calculator2).", completed.result.output)
        assertEquals(listOf("com.android.calculator2" to "com.android.calculator2.Calculator"), gateway.launchedTargets)

        // Duplicate approval and token replay are rejected.
        assertTrue(
            coordinator.approveFromUser(pending.confirmationId, pending.requestId, pending.stepId, pending.toolId)
                is ApprovalIssueResult.Rejected
        )
        val replayEvents = orchestrator.executeConfirmed(pending, issued.token).toList()
        val replayFailed = replayEvents.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, replayFailed.result.error.code)
        assertEquals(1, gateway.launchedTargets.size)

        // Mismatched target package on already-pending confirmation is rejected before execution.
        val phaseA2 = orchestrator.execute(AgentRequest("req-2", "Open Settings")).toList()
        val pending2 = (phaseA2.last() as AgentProgress.ConfirmationRequired).confirmation
        val issued2 = coordinator.approveFromUser(
            pending2.confirmationId, pending2.requestId, pending2.stepId, pending2.toolId
        ) as ApprovalIssueResult.Approved
        val tamperedPending = pending2.copy(
            plan = pending2.plan.copy(
                steps = listOf(
                    pending2.plan.steps.single().copy(
                        input = ToolInput.LaunchApp("YouTube", "com.google.android.youtube", "com.google.android.youtube.HomeActivity")
                    )
                )
            )
        )
        val tamperedEvents = orchestrator.executeConfirmed(tamperedPending, issued2.token).toList()
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, (tamperedEvents.last() as AgentProgress.Failed).result.error.code)
        assertEquals(1, gateway.launchedTargets.size)

        // Stale / expired confirmation is rejected.
        val phaseA3 = orchestrator.execute(AgentRequest("req-3", "Open Camera")).toList()
        val pending3 = (phaseA3.last() as AgentProgress.ConfirmationRequired).confirmation
        nowMs += 65_000L
        assertTrue(
            coordinator.approveFromUser(pending3.confirmationId, pending3.requestId, pending3.stepId, pending3.toolId)
                is ApprovalIssueResult.Rejected
        )
    }

    @Test
    fun cancellationBeforeOrAfterApproval_andActivityOrLaunchFailures_areHandledSafely() = runTest {
        val gateway = FakePhase2Gateway()
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val (orchestrator, _) = buildOrchestrator(gateway, coordinator)

        // Cancel before approval.
        val ev1 = orchestrator.execute(AgentRequest("r-c1", "Open Calculator")).toList()
        val p1 = (ev1.last() as AgentProgress.ConfirmationRequired).confirmation
        coordinator.cancel(p1.confirmationId)
        assertTrue(
            coordinator.approveFromUser(p1.confirmationId, p1.requestId, p1.stepId, p1.toolId)
                is ApprovalIssueResult.Rejected
        )

        // Cancel after approval but before execution.
        val ev2 = orchestrator.execute(AgentRequest("r-c2", "Open Calculator")).toList()
        val p2 = (ev2.last() as AgentProgress.ConfirmationRequired).confirmation
        val approved2 = coordinator.approveFromUser(p2.confirmationId, p2.requestId, p2.stepId, p2.toolId)
            as ApprovalIssueResult.Approved
        coordinator.cancel(p2.confirmationId)
        val cancelledExec = orchestrator.executeConfirmed(p2, approved2.token).toList()
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, (cancelledExec.last() as AgentProgress.Failed).result.error.code)
        assertTrue(gateway.launchedTargets.isEmpty())

        // Foreground Activity unavailable at execution time.
        gateway.nextLaunchOutcome = AppLaunchOutcome.Failed("HELIOS must be open in the foreground to launch Calculator.")
        val ev3 = orchestrator.execute(AgentRequest("r-bg", "Open Calculator")).toList()
        val p3 = (ev3.last() as AgentProgress.ConfirmationRequired).confirmation
        val approved3 = coordinator.approveFromUser(p3.confirmationId, p3.requestId, p3.stepId, p3.toolId)
            as ApprovalIssueResult.Approved
        val bgFailed = orchestrator.executeConfirmed(p3, approved3.token).toList().last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, bgFailed.result.error.code)
        assertTrue(bgFailed.result.error.message.contains("foreground"))

        // Missing launcher activity or runtime launch failure.
        gateway.nextLaunchOutcome = AppLaunchOutcome.Failed("Unable to start Calculator: launcher activity not found.")
        val ev4 = orchestrator.execute(AgentRequest("r-miss-act", "Open Calculator")).toList()
        val p4 = (ev4.last() as AgentProgress.ConfirmationRequired).confirmation
        val approved4 = coordinator.approveFromUser(p4.confirmationId, p4.requestId, p4.stepId, p4.toolId)
            as ApprovalIssueResult.Approved
        val launchFailed = orchestrator.executeConfirmed(p4, approved4.token).toList().last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, launchFailed.result.error.code)
        assertTrue(launchFailed.result.error.message.contains("launcher activity not found"))
    }

    @Test
    fun phase2RequestsNeverInvokeLocalOrCloudModelsWhenCloudIsAvailable() = runTest {
        val gateway = FakePhase2Gateway()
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
        val (orchestrator, coordinator) = buildOrchestrator(
            gateway = gateway,
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            allowCloud = true
        )

        val listCompleted = orchestrator.execute(AgentRequest("m-1", "Show installed apps")).toList().last()
            as AgentProgress.Completed
        assertEquals(ExecutionRoute.TOOL_EXECUTION, listCompleted.result.routingMetadata?.actualRoute)

        val confirmEvent = orchestrator.execute(AgentRequest("m-2", "Open Settings")).toList().last()
            as AgentProgress.ConfirmationRequired
        val approved = coordinator.approveFromUser(
            confirmEvent.confirmation.confirmationId,
            confirmEvent.confirmation.requestId,
            confirmEvent.confirmation.stepId,
            confirmEvent.confirmation.toolId
        ) as ApprovalIssueResult.Approved
        orchestrator.executeConfirmed(confirmEvent.confirmation, approved.token).toList()

        orchestrator.execute(AgentRequest("m-3", "Open NonExistentApp")).toList()
        orchestrator.execute(AgentRequest("m-4", "Open Music")).toList()
        orchestrator.execute(AgentRequest("m-5", "Read my notifications.")).toList()

        assertEquals(0, localCalls)
        assertEquals(0, cloudCalls)
    }

    @Test
    fun chatViewModel_twoPhaseConfirmationFlowApprovesDeniesAndInvalidatesStalePrompts() = runTest {
        val gateway = FakePhase2Gateway()
        val coordinator = InMemoryExecutionApprovalCoordinator()
        val (orchestrator, _) = buildOrchestrator(gateway, coordinator)
        val repo = InMemoryChatRepository()
        val viewModel = ChatViewModel(
            chatRepository = repo,
            agentOrchestrator = orchestrator,
            approvalCoordinator = coordinator
        )
        val collectorJob = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        // 1. Launch request shows confirmation UI without launching yet.
        assertTrue(viewModel.sendMessage("Open Calculator"))
        advanceUntilIdle()
        val stateAfterPlan = viewModel.uiState.first()
        val pending = stateAfterPlan.pendingConfirmation
        assertNotNull(pending)
        assertEquals("Calculator", pending?.targetDisplayName)
        assertTrue(gateway.launchedTargets.isEmpty())

        // 2. Explicit UI approval executes target once and persists outcome.
        viewModel.approvePendingConfirmation(requireNotNull(pending).confirmationId)
        advanceUntilIdle()
        assertNull(viewModel.uiState.first().pendingConfirmation)
        assertEquals(1, gateway.launchedTargets.size)
        assertTrue(repo.currentMessages().any { it.text.contains("Launched Calculator (com.android.calculator2).") })

        // Replaying old confirmationId in ViewModel does nothing.
        viewModel.approvePendingConfirmation(pending.confirmationId)
        advanceUntilIdle()
        assertEquals(1, gateway.launchedTargets.size)

        // 3. Explicit UI denial prevents launch and clears confirmation.
        assertTrue(viewModel.sendMessage("Open Settings"))
        advanceUntilIdle()
        val pendingDeny = viewModel.uiState.first().pendingConfirmation
        assertNotNull(pendingDeny)
        viewModel.denyPendingConfirmation(requireNotNull(pendingDeny).confirmationId)
        advanceUntilIdle()
        assertNull(viewModel.uiState.first().pendingConfirmation)
        assertEquals(1, gateway.launchedTargets.size)
        assertTrue(repo.currentMessages().any { it.text.contains("Cancelled opening Settings") })

        // 4. Sending a new prompt cancels prior unapproved confirmation so it cannot execute later.
        assertTrue(viewModel.sendMessage("Open Camera"))
        advanceUntilIdle()
        val stalePending = viewModel.uiState.first().pendingConfirmation
        assertNotNull(stalePending)
        assertTrue(viewModel.sendMessage("Show installed apps"))
        advanceUntilIdle()
        assertNull(viewModel.uiState.first().pendingConfirmation)
        assertTrue(
            coordinator.approveFromUser(
                requireNotNull(stalePending).confirmationId,
                stalePending.requestId,
                stalePending.stepId,
                stalePending.toolId
            ) is ApprovalIssueResult.Rejected
        )
        assertEquals(1, gateway.launchedTargets.size)

        collectorJob.cancel()
    }
}
