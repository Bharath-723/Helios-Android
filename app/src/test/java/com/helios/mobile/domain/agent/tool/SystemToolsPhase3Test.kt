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
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import com.helios.mobile.domain.model.ChatMessage
import com.helios.mobile.domain.model.MessageRole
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
class SystemToolsPhase3Test {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeClipboardGateway(
        var appsResult: SystemReadResult<List<InstalledAppSummary>> = SystemReadResult.Success(
            listOf(
                InstalledAppSummary("Settings", "com.android.settings", "com.android.settings.Settings"),
            )
        ),
        var nextClipboardOutcome: ClipboardWriteOutcome? = null,
    ) : SystemToolsGateway {
        val writtenClipboardValues = mutableListOf<String>()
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
            val apps = (appsResult as? SystemReadResult.Success)?.value.orEmpty()
            val target = apps.firstOrNull { it.packageName == packageName && it.activityName == activityName }
                ?: return AppLaunchOutcome.Failed("Missing app")
            return AppLaunchOutcome.Launched(target)
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
            nextClipboardOutcome?.let { return it }
            writtenClipboardValues.add(text)
            return ClipboardWriteOutcome.Copied(text.length)
        }
    }

    private class RecordingChatRepository : ChatRepository {
        private val flow = MutableStateFlow<List<ChatMessage>>(emptyList())
        override fun observeMessages(): Flow<List<ChatMessage>> = flow
        override suspend fun saveMessage(message: ChatMessage) {
            flow.value = flow.value + message
        }
        fun assistantMessages(): List<ChatMessage> = flow.value.filter { it.role == MessageRole.ASSISTANT }
    }

    private fun buildOrchestrator(
        gateway: FakeClipboardGateway,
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
                ClipboardWriteTool(gateway),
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
    fun clipboardWriteTool_validatesEmptyMaxLengthExactNoTruncationAndUnavailableService() = runTest {
        val gateway = FakeClipboardGateway()
        val tool = ClipboardWriteTool(gateway)

        assertEquals(RiskLevel.MEDIUM, tool.riskLevel)
        assertTrue(tool.requiresConfirmation)

        val badInput = tool.execute("s1", ToolInput.None)
        assertTrue(badInput is ToolResult.Failure)

        val blankInput = tool.execute("s2", ToolInput.ClipboardWrite("   \n  ")) as ToolResult.Failure
        assertTrue(blankInput.reason.contains("blank", ignoreCase = true))
        assertTrue(gateway.writtenClipboardValues.isEmpty())

        val exactMax = "A".repeat(ClipboardWriteTool.MAX_TEXT_LENGTH)
        val okMax = tool.execute("s3", ToolInput.ClipboardWrite(exactMax)) as ToolResult.Success
        assertEquals(listOf(exactMax), gateway.writtenClipboardValues)
        assertTrue(okMax.output.contains("4000 character(s)"))
        assertFalse(okMax.output.contains(exactMax))

        val tooLong = "B".repeat(ClipboardWriteTool.MAX_TEXT_LENGTH + 1)
        val failMax = tool.execute("s4", ToolInput.ClipboardWrite(tooLong)) as ToolResult.Failure
        assertTrue(failMax.reason.contains("maximum allowed length"))
        assertEquals(1, gateway.writtenClipboardValues.size)

        gateway.nextClipboardOutcome = ClipboardWriteOutcome.Failed("Clipboard service is unavailable.")
        val unavailable = tool.execute("s5", ToolInput.ClipboardWrite("SecretToken")) as ToolResult.Failure
        assertEquals("Clipboard service is unavailable.", unavailable.reason)
        assertFalse(unavailable.reason.contains("SecretToken"))
    }

    @Test
    fun planner_handlesClipboardPhrasesMissingTextClarificationOversizedAndCompoundIsolation() = runTest {
        val gateway = FakeClipboardGateway()
        val planner = RuleBasedTaskPlanner(installedAppsProvider = { gateway.listInstalledApps() })
        val analyzer = RuleBasedRequestAnalyzer()
        val router = DefaultCahraRouter()
        val offlineCtx = RoutingContext(
            localModel = ModelAvailability.Unavailable("No model"),
            cloudModel = ModelAvailability.Unavailable("Disabled"),
            network = NetworkAvailability.Unavailable("Offline"),
            constraints = RoutingConstraints()
        )

        val req1 = AgentRequest("c-1", "Copy Hello World! to clipboard.")
        val plan1 = planner.plan(req1) as PlanningResult.Planned
        assertEquals(IntentCategory.SYSTEM_CLIPBOARD_WRITE, plan1.intent.category)
        val step1 = plan1.plan.steps.single()
        assertEquals(ClipboardWriteTool.TOOL_ID, step1.toolId)
        assertTrue(step1.requiresConfirmation)
        assertEquals(ToolInput.ClipboardWrite("Hello World!"), step1.input)
        val routingReq1 = analyzer.analyze(req1, plan1)
        assertEquals(PrivacyLevel.SENSITIVE, routingReq1.privacyLevel)
        assertEquals(ExecutionRoute.TOOL_EXECUTION, router.route(routingReq1, offlineCtx).selectedRoute)

        val req2 = AgentRequest("c-2", "Copy to clipboard: Meet at 14:30")
        val plan2 = planner.plan(req2) as PlanningResult.Planned
        assertEquals(ToolInput.ClipboardWrite("Meet at 14:30"), plan2.plan.steps.single().input)

        val req3 = AgentRequest("c-3", "Copy \"Alpha Beta\" to my clipboard")
        val plan3 = planner.plan(req3) as PlanningResult.Planned
        assertEquals(ToolInput.ClipboardWrite("Alpha Beta"), plan3.plan.steps.single().input)

        val missingVariants = listOf("Copy to clipboard", "copy", "clipboard", "Copy \"   \" to clipboard")
        missingVariants.forEachIndexed { idx, prompt ->
            val r = AgentRequest("cm-$idx", prompt)
            val planned = planner.plan(r)
            assertTrue("Expected ClarificationNeeded for '$prompt'", planned is PlanningResult.ClarificationNeeded)
            assertEquals(ExecutionRoute.CLARIFICATION, router.route(analyzer.analyze(r, planned), offlineCtx).selectedRoute)
        }

        val oversizedReq = AgentRequest("c-big", "Copy to clipboard: ${"x".repeat(4001)}")
        assertTrue(planner.plan(oversizedReq) is PlanningResult.Unsupported)

        val compound1 = planner.plan(AgentRequest("cmp-1", "Copy Hello to clipboard and open Settings"))
        assertTrue(compound1 is PlanningResult.NoToolMatch)
        val compound2 = planner.plan(AgentRequest("cmp-2", "Copy to clipboard Hello and open Settings"))
        assertTrue(compound2 is PlanningResult.NoToolMatch)
    }

    @Test
    fun crossToolTamperedExpiredAndReplayedApprovalsAreRejected() = runTest {
        val gateway = FakeClipboardGateway()
        var nowMs = 10_000L
        val clock: () -> Long = { nowMs }
        val coordinator = InMemoryExecutionApprovalCoordinator(clockMs = clock, approvalTtlMs = 60_000L)
        val (orchestrator, _) = buildOrchestrator(gateway, coordinator, clockMs = clock)

        val clipPending = (orchestrator.execute(AgentRequest("clip-1", "Copy Secret123 to clipboard.")).toList().last()
            as AgentProgress.ConfirmationRequired).confirmation
        val launchPending = (orchestrator.execute(AgentRequest("app-1", "Open Settings.")).toList().last()
            as AgentProgress.ConfirmationRequired).confirmation

        assertTrue(clipPending.warningNote?.contains("replace the current clipboard contents", ignoreCase = true) == true)
        assertEquals("Approve & Copy", clipPending.approveButtonLabel)
        assertFalse(clipPending.actionSummary.contains("Secret123"))

        val clipIssued = coordinator.approveFromUser(
            clipPending.confirmationId,
            clipPending.requestId,
            clipPending.stepId,
            clipPending.toolId,
        ) as ApprovalIssueResult.Approved
        assertFalse(clipIssued.token.toString().contains("Secret123"))

        // Cross-tool rejection: clipboard token cannot authorize launch_app!
        val crossToolLaunch = orchestrator.executeConfirmed(launchPending, clipIssued.token).toList().last()
            as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, crossToolLaunch.result.error.code)
        assertTrue(gateway.launchedTargets.isEmpty())

        // Clipboard token tampered to different text digest is rejected.
        val tamperedClipPending = clipPending.copy(
            plan = clipPending.plan.copy(
                steps = listOf(clipPending.plan.steps.single().copy(input = ToolInput.ClipboardWrite("Tampered")))
            )
        )
        val tamperedFail = orchestrator.executeConfirmed(tamperedClipPending, clipIssued.token).toList().last()
            as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, tamperedFail.result.error.code)
        assertTrue(gateway.writtenClipboardValues.isEmpty())

        // Legitimate clipboard execution consumes token once.
        val clipOk = orchestrator.executeConfirmed(clipPending, clipIssued.token).toList().last()
            as AgentProgress.Completed
        assertEquals(listOf("Secret123"), gateway.writtenClipboardValues)
        assertFalse(clipOk.result.output.contains("Secret123"))

        // Replaying consumed token fails closed.
        val replayFail = orchestrator.executeConfirmed(clipPending, clipIssued.token).toList().last()
            as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, replayFail.result.error.code)
        assertEquals(1, gateway.writtenClipboardValues.size)

        // Launch token cannot authorize clipboard_write either.
        val launchIssued = coordinator.approveFromUser(
            launchPending.confirmationId,
            launchPending.requestId,
            launchPending.stepId,
            launchPending.toolId,
        ) as ApprovalIssueResult.Approved

        val clipPending2 = (orchestrator.execute(AgentRequest("clip-2", "Copy SecondText to clipboard.")).toList().last()
            as AgentProgress.ConfirmationRequired).confirmation
        val crossToolClip = orchestrator.executeConfirmed(clipPending2, launchIssued.token).toList().last()
            as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, crossToolClip.result.error.code)
        assertEquals(1, gateway.writtenClipboardValues.size)

        // Expiry rejection.
        nowMs += 65_000L
        assertTrue(
            coordinator.approveFromUser(
                clipPending2.confirmationId,
                clipPending2.requestId,
                clipPending2.stepId,
                clipPending2.toolId,
            ) is ApprovalIssueResult.Rejected
        )
    }

    @Test
    fun clipboardWriteNeverInvokesModelsLogsOrPersistsClipboardSecrets() = runTest {
        val gateway = FakeClipboardGateway()
        val coordinator = InMemoryExecutionApprovalCoordinator()
        var localCalls = 0
        var cloudCalls = 0
        val cloudModel = ModelAvailability.Available(
            modelId = "cloud-gemini",
            capability = ModelCapability(setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE), 32768),
            estimatedLatencyMs = 400L
        )
        val localExecutor = object : LocalModelExecutor {
            override fun availability(): ModelAvailability = ModelAvailability.Unavailable("Not loaded")
            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                localCalls++
                return ModelExecutionResult.Failure(request.id, null, "Unexpected local")
            }
        }
        val cloudExecutor = object : CloudModelExecutor {
            override fun availability(): ModelAvailability = cloudModel
            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                cloudCalls++
                return ModelExecutionResult.Failure(request.id, "cloud-gemini", "Unexpected cloud")
            }
        }
        val (orchestrator, _) = buildOrchestrator(
            gateway = gateway,
            coordinator = coordinator,
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            allowCloud = true,
        )
        val repo = RecordingChatRepository()
        val telemetryLines = mutableListOf<String>()
        val viewModel = ChatViewModel(
            chatRepository = repo,
            agentOrchestrator = orchestrator,
            telemetryLogger = { telemetryLines.add(it) },
            approvalCoordinator = coordinator,
        )
        val job = launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        val secretPayload = "TopSecretClipValue-991"
        assertTrue(viewModel.sendMessage("Copy $secretPayload to clipboard"))
        advanceUntilIdle()
        val pending = viewModel.uiState.first().pendingConfirmation
        assertNotNull(pending)
        assertTrue(pending?.warningNote?.contains("replace the current clipboard contents", ignoreCase = true) == true)
        assertEquals("Approve & Copy", pending?.approveButtonLabel)
        assertFalse(pending?.actionSummary.orEmpty().contains(secretPayload))

        // Approve & execute.
        viewModel.approvePendingConfirmation(requireNotNull(pending).confirmationId)
        advanceUntilIdle()
        assertNull(viewModel.uiState.first().pendingConfirmation)
        assertEquals(listOf(secretPayload), gateway.writtenClipboardValues)
        assertEquals(0, localCalls)
        assertEquals(0, cloudCalls)
        assertTrue(telemetryLines.none { it.contains(secretPayload) })
        val assistantTexts = repo.assistantMessages().map { it.text }
        assertTrue(assistantTexts.any { it.contains("Copied 22 character(s)") })
        assertTrue(assistantTexts.none { it.contains(secretPayload) })

        // Denial & stale replacement leave clipboard untouched and do not leak secret.
        assertTrue(viewModel.sendMessage("Copy DoNotCopyMe to clipboard"))
        advanceUntilIdle()
        val denyPending = requireNotNull(viewModel.uiState.first().pendingConfirmation)
        viewModel.denyPendingConfirmation(denyPending.confirmationId)
        advanceUntilIdle()
        assertEquals(listOf(secretPayload), gateway.writtenClipboardValues)
        assertTrue(repo.assistantMessages().last().text.contains("Cancelled replacing Android clipboard contents"))
        assertFalse(repo.assistantMessages().last().text.contains("DoNotCopyMe"))

        job.cancel()
    }
}
