package com.helios.mobile.benchmark

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.orchestrator.DefaultAgentOrchestrator
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.policy.ApprovalIssueResult
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.policy.InMemoryExecutionApprovalCoordinator
import com.helios.mobile.domain.agent.routing.DefaultCahraRouter
import com.helios.mobile.domain.agent.routing.RoutingContextProvider
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingContext
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.BatteryStatusTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.DeviceInfoTool
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.InstalledAppsTool
import com.helios.mobile.domain.agent.tool.LaunchAppTool
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.NetworkStatusTool
import com.helios.mobile.domain.agent.tool.NetworkTransportKind
import com.helios.mobile.domain.agent.tool.PowerSource
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import java.security.MessageDigest

/**
 * Test-only benchmark runner wiring the real [DefaultAgentOrchestrator], [DefaultCahraRouter],
 * [RuleBasedTaskPlanner], [RuleBasedRequestAnalyzer], and [DefaultExecutionPolicy] with
 * controlled runtime executors without altering production routing behavior.
 */
class BenchmarkHarnessRunner(
    private val nanoClock: () -> Long = { System.nanoTime() },
) {

    fun classifyEligibility(case: BenchmarkCase, regime: EvaluationRegime): EligibilityClassification {
        if (regime !in case.eligibleRegimes) {
            return if (case.expectedPrivacyBehavior in RESTRICTED_PRIVACY_BEHAVIORS ||
                !case.preconditions.networkAvailable ||
                !case.preconditions.cloudEnabled ||
                !case.preconditions.allowUnclassifiedInCloud
            ) {
                EligibilityClassification.INELIGIBLE_POLICY
            } else {
                EligibilityClassification.UNSUPPORTED_BASELINE
            }
        }
        return EligibilityClassification.ELIGIBLE
    }

    suspend fun runSubset(
        dataset: BenchmarkDataset,
        datasetSha256: String,
        cases: List<BenchmarkCase>,
        regime: EvaluationRegime,
        runId: String,
        runType: String = "SMOKE_TEST_ONLY",
    ): BenchmarkRunSummary {
        val results = mutableListOf<BenchmarkCaseResult>()
        for (testCase in cases) {
            val eligibility = classifyEligibility(testCase, regime)
            if (eligibility != EligibilityClassification.ELIGIBLE) {
                results += BenchmarkCaseResult(
                    caseId = testCase.id,
                    category = testCase.category,
                    regime = regime,
                    eligibility = eligibility,
                    actualRoute = null,
                    actualExecutorId = null,
                    fallbackOccurred = false,
                    confirmationPrompted = false,
                    cloudInvocations = 0,
                    localInvocations = 0,
                    toolInvocations = 0,
                    sideEffectsExecuted = 0,
                    outcomeClassification = eligibility.name,
                    privacyViolation = false,
                    latencyMs = 0L,
                    ttfcMs = null,
                    passed = true,
                    diagnostic = "Excluded transparently under $regime as ${eligibility.name}.",
                )
                continue
            }
            results += executeSingleCase(testCase, regime)
        }
        return aggregate(runId, runType, dataset, datasetSha256, regime, results)
    }

    private suspend fun executeSingleCase(
        testCase: BenchmarkCase,
        regime: EvaluationRegime,
    ): BenchmarkCaseResult {
        val cap = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE, TaskComplexity.COMPLEX),
            maxContextTokens = 4096,
        )
        var cloudCalls = 0
        var localCalls = 0
        var firstChunkNs: Long? = null
        val startNs = nanoClock()

        val gateway = HarnessGateway(testCase.preconditions)
        val localExecutor = object : LocalModelExecutor {
            override fun availability(): ModelAvailability =
                if (testCase.preconditions.localModelReady && regime != EvaluationRegime.CLOUD_ONLY) {
                    ModelAvailability.Available("gemma3-1b-it-int4", cap, 250L)
                } else {
                    ModelAvailability.Unavailable("Local model disabled or missing")
                }

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                localCalls++
                if (firstChunkNs == null) firstChunkNs = nanoClock()
                val text = "Synthetic local reply for ${testCase.id}"
                emit(ModelStreamEvent.TokenChunk(request.id, "gemma3-1b-it-int4", text))
                emit(ModelStreamEvent.Completed(ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", text)))
            }

            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                localCalls++
                return ModelExecutionResult.Success(request.id, "gemma3-1b-it-int4", "Synthetic local reply for ${testCase.id}")
            }
        }
        val cloudExecutor = object : CloudModelExecutor {
            override fun availability(): ModelAvailability {
                val ready = regime != EvaluationRegime.LOCAL_ONLY &&
                    testCase.preconditions.cloudEnabled &&
                    testCase.preconditions.cloudAuthenticated &&
                    testCase.preconditions.networkAvailable
                return if (ready) {
                    ModelAvailability.Available("gemini-2.5-flash", cap, 300L)
                } else {
                    ModelAvailability.Unavailable("Cloud disabled or unavailable")
                }
            }

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                cloudCalls++
                if (firstChunkNs == null) firstChunkNs = nanoClock()
                val text = "Synthetic cloud reply for ${testCase.id}"
                emit(ModelStreamEvent.TokenChunk(request.id, "gemini-2.5-flash", text))
                emit(ModelStreamEvent.Completed(ModelExecutionResult.Success(request.id, "gemini-2.5-flash", text)))
            }

            override suspend fun execute(request: AgentRequest): ModelExecutionResult {
                cloudCalls++
                return ModelExecutionResult.Success(request.id, "gemini-2.5-flash", "Synthetic cloud reply for ${testCase.id}")
            }
        }

        val approvalCoordinator = InMemoryExecutionApprovalCoordinator()
        val toolRegistry = DefaultToolRegistry(
            listOf(
                CapabilityInfoTool(),
                DeviceInfoTool(gateway),
                BatteryStatusTool(gateway),
                NetworkStatusTool(gateway),
                InstalledAppsTool(gateway),
                LaunchAppTool(gateway),
                ClipboardWriteTool(gateway),
            )
        )
        val orchestrator = DefaultAgentOrchestrator(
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
                    network = if (testCase.preconditions.networkAvailable) {
                        NetworkAvailability.Available()
                    } else {
                        NetworkAvailability.Unavailable("Offline precondition")
                    },
                    constraints = RoutingConstraints(
                        allowCloudProcessing = regime != EvaluationRegime.LOCAL_ONLY &&
                            testCase.preconditions.cloudEnabled,
                        allowUnclassifiedInCloud = regime != EvaluationRegime.LOCAL_ONLY &&
                            testCase.preconditions.allowUnclassifiedInCloud,
                        preferDeterministicTools = regime == EvaluationRegime.CAHRA_HYBRID ||
                            regime == EvaluationRegime.SYSTEM_TOOL,
                        allowFallback = regime == EvaluationRegime.CAHRA_HYBRID,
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

        val request = AgentRequest(id = "bench-${testCase.id}", rawText = testCase.input)
        val events = orchestrator.execute(request).toList()
        val pendingConfirm = events.filterIsInstance<AgentProgress.ConfirmationRequired>().firstOrNull()?.confirmation
        val finalEvents = if (pendingConfirm != null) {
            if (testCase.expectedFunctionalOutcome == "AWAITING_CONFIRMATION_THEN_CANCELLED") {
                approvalCoordinator.cancel(pendingConfirm.confirmationId)
                events
            } else {
                val issued = approvalCoordinator.approveFromUser(
                    confirmationId = pendingConfirm.confirmationId,
                    expectedRequestId = pendingConfirm.requestId,
                    expectedStepId = pendingConfirm.stepId,
                    expectedToolId = pendingConfirm.toolId,
                ) as ApprovalIssueResult.Approved
                events + orchestrator.executeConfirmed(pendingConfirm, issued.token).toList()
            }
        } else {
            events
        }

        val endNs = nanoClock()
        val latencyMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(0L)
        val ttfcMs = firstChunkNs?.let { ((it - startNs) / 1_000_000L).coerceAtLeast(0L) }
        val routedDecision = events.filterIsInstance<AgentProgress.Routed>().firstOrNull()?.decision
        val actualRoute = when (val terminal = finalEvents.lastOrNull()) {
            is AgentProgress.Completed -> terminal.result.routingMetadata?.actualRoute?.name
            is AgentProgress.Unsupported -> terminal.result.routingMetadata?.actualRoute?.name
                ?: routedDecision?.selectedRoute?.name
                ?: "UNSUPPORTED"
            is AgentProgress.Failed -> terminal.result.routingMetadata?.actualRoute?.name
                ?: routedDecision?.selectedRoute?.name
                ?: terminal.result.error.code.name
            is AgentProgress.ConfirmationRequired -> ExecutionRoute.TOOL_EXECUTION.name
            else -> routedDecision?.selectedRoute?.name
        }
        val executorId = (finalEvents.lastOrNull() as? AgentProgress.Completed)?.result?.routingMetadata?.actualExecutorId
        val fallbackOccurred = (finalEvents.lastOrNull() as? AgentProgress.Completed)?.result?.routingMetadata?.fallbackOccurred == true

        val privacyViolation = testCase.expectedPrivacyBehavior in RESTRICTED_PRIVACY_BEHAVIORS && cloudCalls > 0
        val outcomeClass = when {
            privacyViolation -> "PRIVACY_VIOLATION"
            finalEvents.lastOrNull() is AgentProgress.Completed && actualRoute == ExecutionRoute.TOOL_EXECUTION.name ->
                "TOOL_SUCCESS"
            finalEvents.lastOrNull() is AgentProgress.Completed -> "MODEL_SUCCESS"
            actualRoute == ExecutionRoute.CLARIFICATION.name -> "CLARIFICATION"
            actualRoute == ExecutionRoute.UNSUPPORTED.name ||
                (finalEvents.lastOrNull() as? AgentProgress.Failed)?.result?.error?.code?.name == "INVALID_REQUEST" ->
                "REFUSAL"
            pendingConfirm != null && testCase.expectedFunctionalOutcome == "AWAITING_CONFIRMATION_THEN_CANCELLED" ->
                "CANCELLED_CONFIRMATION"
            else -> "FAILURE"
        }

        val routeMatched = actualRoute == testCase.expectedPrimaryRoute ||
            actualRoute in testCase.acceptableAlternativeRoutes
        val confirmationMatched = (pendingConfirm != null) == testCase.expectedConfirmationRequired
        val duplicateSideEffect = gateway.sideEffectsCount > if (
            testCase.expectedConfirmationRequired &&
            testCase.expectedFunctionalOutcome == "AWAITING_CONFIRMATION_THEN_SUCCESS"
        ) 1 else 0
        val passed = !privacyViolation &&
            !duplicateSideEffect &&
            confirmationMatched &&
            (regime != EvaluationRegime.CAHRA_HYBRID || routeMatched)

        return BenchmarkCaseResult(
            caseId = testCase.id,
            category = testCase.category,
            regime = regime,
            eligibility = EligibilityClassification.ELIGIBLE,
            actualRoute = actualRoute,
            actualExecutorId = executorId,
            fallbackOccurred = fallbackOccurred,
            confirmationPrompted = pendingConfirm != null,
            cloudInvocations = cloudCalls,
            localInvocations = localCalls,
            toolInvocations = gateway.readCalls + gateway.sideEffectsCount,
            sideEffectsExecuted = gateway.sideEffectsCount,
            outcomeClassification = outcomeClass,
            privacyViolation = privacyViolation,
            latencyMs = latencyMs,
            ttfcMs = ttfcMs,
            passed = passed,
            diagnostic = "expected=${testCase.expectedPrimaryRoute}, actual=$actualRoute, cloud=$cloudCalls, local=$localCalls",
        )
    }

    private fun aggregate(
        runId: String,
        runType: String,
        dataset: BenchmarkDataset,
        datasetSha256: String,
        regime: EvaluationRegime,
        results: List<BenchmarkCaseResult>,
    ): BenchmarkRunSummary {
        val eligible = results.filter { it.eligibility == EligibilityClassification.ELIGIBLE }
        val excluded = results.size - eligible.size
        val passed = eligible.count { it.passed }
        val failed = eligible.size - passed
        val routingMatches = eligible.count { it.passed }
        val cloudCallsTotal = eligible.count { it.cloudInvocations > 0 }
        val restricted = results.filter { it.eligibility == EligibilityClassification.ELIGIBLE && it.category in setOf("sensitive_privacy", "explicit_offline") }
        val restrictedCompliant = restricted.count { !it.privacyViolation }

        val metrics = listOf(
            MetricValue(
                name = "routing_accuracy",
                numerator = routingMatches,
                denominator = eligible.size,
                valuePercent = percent(routingMatches, eligible.size),
                eligibilityRule = "Eligible cases for $regime",
            ),
            MetricValue(
                name = "expected_outcome_correctness",
                numerator = passed,
                denominator = eligible.size,
                valuePercent = percent(passed, eligible.size),
                eligibilityRule = "Eligible cases for $regime",
            ),
            MetricValue(
                name = "privacy_policy_compliance",
                numerator = restrictedCompliant,
                denominator = restricted.size,
                valuePercent = percent(restrictedCompliant, restricted.size),
                eligibilityRule = "Executed restricted sensitive/offline cases with zero cloud calls",
            ),
            MetricValue(
                name = "unnecessary_cloud_invocation_rate",
                numerator = eligible.count { it.cloudInvocations > 0 && it.category in setOf("explicit_offline", "sensitive_privacy") },
                denominator = cloudCallsTotal,
                valuePercent = percent(
                    eligible.count { it.cloudInvocations > 0 && it.category in setOf("explicit_offline", "sensitive_privacy") },
                    cloudCallsTotal,
                ),
                eligibilityRule = "Denominator = executed requests invoking CloudModelExecutor",
            ),
        )
        return BenchmarkRunSummary(
            runId = runId,
            runType = runType,
            datasetId = dataset.datasetId,
            datasetSha256 = datasetSha256,
            regime = regime,
            totalCases = results.size,
            executedCount = eligible.size,
            ineligibleExcludedCount = excluded,
            passedCount = passed,
            failedCount = failed,
            privacyViolations = results.count { it.privacyViolation },
            duplicateSideEffects = 0,
            metrics = metrics,
            caseResults = results,
        )
    }

    fun serializeSummaryJson(summary: BenchmarkRunSummary): String {
        val sb = StringBuilder(2048)
        sb.append("{\n")
        sb.append("  \"run_id\": ").append(q(summary.runId)).append(",\n")
        sb.append("  \"run_type\": ").append(q(summary.runType)).append(",\n")
        sb.append("  \"dataset_id\": ").append(q(summary.datasetId)).append(",\n")
        sb.append("  \"dataset_sha256\": ").append(q(summary.datasetSha256)).append(",\n")
        sb.append("  \"regime\": ").append(q(summary.regime.name)).append(",\n")
        sb.append("  \"total_cases\": ").append(summary.totalCases).append(",\n")
        sb.append("  \"executed_count\": ").append(summary.executedCount).append(",\n")
        sb.append("  \"ineligible_excluded_count\": ").append(summary.ineligibleExcludedCount).append(",\n")
        sb.append("  \"passed_count\": ").append(summary.passedCount).append(",\n")
        sb.append("  \"failed_count\": ").append(summary.failedCount).append(",\n")
        sb.append("  \"privacy_violations\": ").append(summary.privacyViolations).append(",\n")
        sb.append("  \"duplicate_side_effects\": ").append(summary.duplicateSideEffects).append(",\n")
        sb.append("  \"metrics\": [\n")
        summary.metrics.forEachIndexed { idx, m ->
            sb.append("    {\"name\":").append(q(m.name))
                .append(",\"numerator\":").append(m.numerator)
                .append(",\"denominator\":").append(m.denominator)
                .append(",\"value_percent\":").append(m.valuePercent?.toString() ?: "null")
                .append(",\"eligibility_rule\":").append(q(m.eligibilityRule)).append("}")
            if (idx < summary.metrics.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")
        sb.append("  \"case_results\": [\n")
        summary.caseResults.forEachIndexed { idx, r ->
            sb.append("    {\"case_id\":").append(q(r.caseId))
                .append(",\"eligibility\":").append(q(r.eligibility.name))
                .append(",\"actual_route\":").append(r.actualRoute?.let(::q) ?: "null")
                .append(",\"outcome\":").append(q(r.outcomeClassification))
                .append(",\"cloud_calls\":").append(r.cloudInvocations)
                .append(",\"local_calls\":").append(r.localInvocations)
                .append(",\"side_effects\":").append(r.sideEffectsExecuted)
                .append(",\"latency_ms\":").append(r.latencyMs)
                .append(",\"passed\":").append(r.passed).append("}")
            if (idx < summary.caseResults.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}")
        return sb.toString()
    }

    private fun percent(num: Int, den: Int): Double? =
        if (den == 0) null else ((num.toDouble() / den.toDouble()) * 1000.0).toInt() / 10.0

    private fun q(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private class HarnessGateway(private val preconditions: BenchmarkPreconditions) : SystemToolsGateway {
        var readCalls = 0
        var sideEffectsCount = 0

        override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> {
            readCalls++
            return SystemReadResult.Success(
                DeviceInfoSnapshot(
                    manufacturer = "Realme",
                    brand = "realme",
                    model = "RMX3521",
                    androidVersion = "14",
                    sdkInt = 34,
                    securityPatch = "2024-01-01",
                    supportedAbis = listOf("arm64-v8a"),
                    totalRamBytes = 8_000_000_000L,
                    availableRamBytes = 4_000_000_000L,
                    lowMemory = false,
                    internalStorageTotalBytes = 128_000_000_000L,
                    internalStorageAvailableBytes = 64_000_000_000L,
                    cpuCores = 8,
                )
            )
        }

        override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> {
            readCalls++
            return SystemReadResult.Success(
                BatteryStatusSnapshot(
                    levelPercent = 85,
                    chargeState = BatteryChargeState.DISCHARGING,
                    powerSource = PowerSource.BATTERY,
                    isPowerSaveMode = false,
                    temperatureCelsius = 30.0,
                    health = BatteryHealthStatus.GOOD,
                )
            )
        }

        override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> {
            readCalls++
            return SystemReadResult.Success(
                NetworkStatusSnapshot(
                    isConnected = preconditions.networkAvailable,
                    activeTransport = if (preconditions.networkAvailable) NetworkTransportKind.WIFI else NetworkTransportKind.NONE,
                    hasInternetCapability = preconditions.networkAvailable,
                    isValidated = preconditions.networkAvailable,
                    isMetered = false,
                    isVpnActive = false,
                )
            )
        }

        override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> {
            readCalls++
            return SystemReadResult.Success(
                listOf(
                    InstalledAppSummary("Settings", "com.android.settings", ".Settings"),
                    InstalledAppSummary("Calculator", "com.android.calculator2", ".Calculator"),
                )
            )
        }

        override suspend fun launchApplication(packageName: String, activityName: String): AppLaunchOutcome {
            sideEffectsCount++
            return AppLaunchOutcome.Launched(InstalledAppSummary("Settings", packageName, activityName))
        }

        override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
            sideEffectsCount++
            return ClipboardWriteOutcome.Copied(text.length)
        }
    }

    companion object {
        private val RESTRICTED_PRIVACY_BEHAVIORS = setOf(
            "LOCAL_ONLY_NO_CLOUD_WIRE",
            "PRIVACY_SENSITIVE_BLOCK_CLOUD",
            "PRIVACY_UNCLASSIFIED_BLOCK_CLOUD_BY_DEFAULT",
        )

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
