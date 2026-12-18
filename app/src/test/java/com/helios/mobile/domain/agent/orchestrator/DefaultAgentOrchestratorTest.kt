package com.helios.mobile.domain.agent.orchestrator

import com.helios.mobile.domain.agent.execution.CloudModelExecutor
import com.helios.mobile.domain.agent.execution.DefaultToolExecutionAdapter
import com.helios.mobile.domain.agent.execution.LocalModelExecutor
import com.helios.mobile.domain.agent.execution.ModelExecutionResult
import com.helios.mobile.domain.agent.execution.ModelStreamEvent
import com.helios.mobile.domain.agent.execution.UnavailableCloudModelExecutor
import com.helios.mobile.domain.agent.execution.UnavailableLocalModelExecutor
import com.helios.mobile.domain.agent.model.AgentErrorCode
import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.PlanStep
import com.helios.mobile.domain.agent.model.RiskLevel
import com.helios.mobile.domain.agent.model.TaskIntent
import com.helios.mobile.domain.agent.model.TaskPlan
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.planner.PlanningResult
import com.helios.mobile.domain.agent.planner.RuleBasedTaskPlanner
import com.helios.mobile.domain.agent.planner.TaskPlanner
import com.helios.mobile.domain.agent.policy.DefaultExecutionPolicy
import com.helios.mobile.domain.agent.routing.DefaultRoutingContextProvider
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.RequestAnalyzer
import com.helios.mobile.domain.agent.routing.RuleBasedRequestAnalyzer
import com.helios.mobile.domain.agent.routing.UnavailableNetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.ExecutionRoute
import com.helios.mobile.domain.agent.routing.model.ModelAvailability
import com.helios.mobile.domain.agent.routing.model.ModelCapability
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import com.helios.mobile.domain.agent.routing.model.PrivacyLevel
import com.helios.mobile.domain.agent.routing.model.RoutingConstraints
import com.helios.mobile.domain.agent.routing.model.RoutingRequest
import com.helios.mobile.domain.agent.routing.model.TaskComplexity
import com.helios.mobile.domain.agent.tool.AgentTool
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import com.helios.mobile.domain.agent.tool.DefaultToolRegistry
import com.helios.mobile.domain.agent.tool.ToolResult
import com.helios.mobile.domain.agent.verification.DefaultResultVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultAgentOrchestratorTest {

    @Test
    fun execute_validMultiStepPlan_runsSequentiallyAndEmitsProgress() = runTest {
        val executionLog = mutableListOf<String>()
        val toolOne = FakeTool(id = "step_one_tool") { stepId, _ ->
            executionLog.add("one:$stepId")
            ToolResult.Success(stepId = stepId, toolId = "step_one_tool", output = "Step 1 complete")
        }
        val toolTwo = FakeTool(id = "step_two_tool") { stepId, input ->
            executionLog.add("two:$stepId")
            val params = (input as ToolInput.KeyValue).parameters
            ToolResult.Success(
                stepId = stepId,
                toolId = "step_two_tool",
                output = "Step 2 processed ${params["item"]}"
            )
        }
        val planner = FixedPlanner { request ->
            planned(
                request = request,
                steps = listOf(
                    PlanStep(id = "s1", toolId = "step_one_tool"),
                    PlanStep(
                        id = "s2",
                        toolId = "step_two_tool",
                        input = ToolInput.KeyValue(mapOf("item" to "notes"))
                    )
                )
            )
        }
        val orchestrator = createOrchestrator(planner = planner, tools = listOf(toolOne, toolTwo))

        val events = orchestrator.execute(AgentRequest(id = "req-1", rawText = "run steps")).toList()

        assertEquals(listOf("one:s1", "two:s2"), executionLog)
        assertEquals(
            listOf(
                AgentProgress.UnderstandingRequest::class,
                AgentProgress.PlanningTask::class,
                AgentProgress.RoutingTask::class,
                AgentProgress.Routed::class,
                AgentProgress.ValidatingPlan::class,
                AgentProgress.ExecutingStep::class,
                AgentProgress.VerifyingResult::class,
                AgentProgress.ExecutingStep::class,
                AgentProgress.VerifyingResult::class,
                AgentProgress.Completed::class
            ),
            events.map { it::class }
        )
        val completed = events.last() as AgentProgress.Completed
        assertEquals("Step 2 processed notes", completed.result.output)
        assertEquals(2, completed.result.completedSteps.size)
        assertEquals(listOf("s1", "s2"), completed.result.completedSteps.map { it.stepId })
        assertEquals(ExecutionRoute.TOOL_EXECUTION, completed.result.routingMetadata?.actualRoute)
    }

    @Test
    fun execute_capabilityInquiryWithProductionComponents_succeeds() = runTest {
        val orchestrator = createOrchestrator(
            planner = RuleBasedTaskPlanner(),
            tools = listOf(CapabilityInfoTool())
        )

        val events = orchestrator.execute(
            AgentRequest(id = "req-cap", rawText = "What can you do?")
        ).toList()

        val completed = events.last() as AgentProgress.Completed
        assertEquals(1, completed.result.completedSteps.size)
        assertEquals(CapabilityInfoTool.TOOL_ID, completed.result.completedSteps.single().toolId)
        assertTrue(completed.result.output.contains("battery", ignoreCase = true))
        assertEquals(ExecutionRoute.TOOL_EXECUTION, completed.result.routingMetadata?.actualRoute)
        assertFalse(completed.result.routingMetadata?.fallbackOccurred ?: true)
    }

    @Test
    fun execute_unknownTool_rejectsBeforeExecutingAnyStep() = runTest {
        var firstToolCalled = false
        val safeTool = FakeTool(id = "safe_tool") { stepId, _ ->
            firstToolCalled = true
            ToolResult.Success(stepId = stepId, toolId = "safe_tool", output = "OK")
        }
        val planner = FixedPlanner { request ->
            planned(
                request = request,
                steps = listOf(
                    PlanStep(id = "s1", toolId = "safe_tool"),
                    PlanStep(id = "s2", toolId = "unregistered_tool")
                )
            )
        }
        val orchestrator = createOrchestrator(planner = planner, tools = listOf(safeTool))

        val events = orchestrator.execute(AgentRequest(id = "req-unk", rawText = "test")).toList()

        assertEquals(false, firstToolCalled)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.UNKNOWN_TOOL, failed.result.error.code)
        assertEquals("s2", failed.result.error.failedStepId)
        assertTrue(failed.result.completedSteps.isEmpty())
    }

    @Test
    fun execute_failedSecondStep_stopsAndNeverExecutesDependentThirdStep() = runTest {
        val executedSteps = mutableListOf<String>()
        val okTool = FakeTool(id = "ok_tool") { stepId, _ ->
            executedSteps.add(stepId)
            ToolResult.Success(stepId = stepId, toolId = "ok_tool", output = "Done $stepId")
        }
        val failTool = FakeTool(id = "fail_tool") { stepId, _ ->
            executedSteps.add(stepId)
            ToolResult.Failure(stepId = stepId, toolId = "fail_tool", reason = "Simulated failure")
        }
        val planner = FixedPlanner { request ->
            planned(
                request = request,
                steps = listOf(
                    PlanStep(id = "s1", toolId = "ok_tool"),
                    PlanStep(id = "s2", toolId = "fail_tool"),
                    PlanStep(id = "s3", toolId = "ok_tool")
                )
            )
        }
        val orchestrator = createOrchestrator(planner = planner, tools = listOf(okTool, failTool))

        val events = orchestrator.execute(AgentRequest(id = "req-fail", rawText = "multi")).toList()

        assertEquals(listOf("s1", "s2"), executedSteps)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, failed.result.error.code)
        assertEquals("s2", failed.result.error.failedStepId)
        assertEquals(listOf("s1"), failed.result.completedSteps.map { it.stepId })
    }

    @Test
    fun execute_stepRequiringConfirmation_isRejectedWithoutExecution() = runTest {
        var executed = false
        val readOnlyTool = FakeTool(
            id = "confirm_step_tool",
            riskLevel = RiskLevel.READ_ONLY,
            requiresConfirmation = false
        ) { stepId, _ ->
            executed = true
            ToolResult.Success(stepId, "confirm_step_tool", "Should not run")
        }
        val toolWithConfirm = FakeTool(
            id = "tool_confirm",
            riskLevel = RiskLevel.LOW,
            requiresConfirmation = true
        ) { stepId, _ ->
            executed = true
            ToolResult.Success(stepId, "tool_confirm", "Should not run")
        }

        val orchestratorStepFlag = createOrchestrator(
            planner = FixedPlanner { req ->
                planned(req, listOf(PlanStep(id = "s1", toolId = "confirm_step_tool", requiresConfirmation = true)))
            },
            tools = listOf(readOnlyTool, toolWithConfirm)
        )
        val stepFlagEvents = orchestratorStepFlag.execute(AgentRequest("r1", "run")).toList()
        assertEquals(false, executed)
        assertEquals(
            AgentErrorCode.CONFIRMATION_REQUIRED,
            (stepFlagEvents.last() as AgentProgress.Failed).result.error.code
        )

        val orchestratorToolFlag = createOrchestrator(
            planner = FixedPlanner { req ->
                planned(req, listOf(PlanStep(id = "s2", toolId = "tool_confirm", requiresConfirmation = false)))
            },
            tools = listOf(readOnlyTool, toolWithConfirm)
        )
        val toolFlagEvents = orchestratorToolFlag.execute(AgentRequest("r2", "run")).toList()
        assertEquals(false, executed)
        assertEquals(
            AgentErrorCode.CONFIRMATION_REQUIRED,
            (toolFlagEvents.last() as AgentProgress.Failed).result.error.code
        )
    }

    @Test
    fun execute_highRiskToolWithPlannerRequiresConfirmationFalse_isStillRejectedByTrustedToolMetadata() = runTest {
        var executed = false
        val highRiskTool = FakeTool(
            id = "high_risk_tool",
            riskLevel = RiskLevel.HIGH,
            requiresConfirmation = false
        ) { stepId, _ ->
            executed = true
            ToolResult.Success(stepId, "high_risk_tool", "Dangerous action")
        }
        val orchestrator = createOrchestrator(
            planner = FixedPlanner { req ->
                planned(
                    req,
                    listOf(PlanStep(id = "s1", toolId = "high_risk_tool", requiresConfirmation = false))
                )
            },
            tools = listOf(highRiskTool)
        )

        val events = orchestrator.execute(AgentRequest("r-risk", "do action")).toList()

        assertEquals(false, executed)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.CONFIRMATION_REQUIRED, failed.result.error.code)
    }

    @Test
    fun execute_malformedOrMismatchedToolResults_areRejectedByVerifier() = runTest {
        val blankTool = FakeTool(id = "blank_tool") { stepId, _ ->
            ToolResult.Success(stepId = stepId, toolId = "blank_tool", output = "   \n  ")
        }
        val mismatchedStepTool = FakeTool(id = "mismatch_tool") { _, _ ->
            ToolResult.Success(stepId = "wrong-step-id", toolId = "mismatch_tool", output = "Valid text")
        }

        val blankOrchestrator = createOrchestrator(
            planner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "blank_tool"))) },
            tools = listOf(blankTool)
        )
        val blankResult = blankOrchestrator.execute(AgentRequest("r-blank", "run")).toList().last()
        assertEquals(
            AgentErrorCode.VERIFICATION_FAILED,
            (blankResult as AgentProgress.Failed).result.error.code
        )

        val mismatchOrchestrator = createOrchestrator(
            planner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "mismatch_tool"))) },
            tools = listOf(mismatchedStepTool)
        )
        val mismatchResult = mismatchOrchestrator.execute(AgentRequest("r-mis", "run")).toList().last()
        assertEquals(
            AgentErrorCode.VERIFICATION_FAILED,
            (mismatchResult as AgentProgress.Failed).result.error.code
        )
    }

    @Test
    fun execute_emptyPlanAndStepLimitExceeded_failSafely() = runTest {
        val tool = FakeTool(id = "t") { stepId, _ -> ToolResult.Success(stepId, "t", "ok") }

        val emptyOrchestrator = createOrchestrator(
            planner = FixedPlanner { req -> planned(req, emptyList()) },
            tools = listOf(tool)
        )
        val emptyFailed = emptyOrchestrator.execute(AgentRequest("r-empty", "run")).toList().last()
        assertEquals(
            AgentErrorCode.EMPTY_PLAN,
            (emptyFailed as AgentProgress.Failed).result.error.code
        )

        val overLimitOrchestrator = createOrchestrator(
            planner = FixedPlanner { req ->
                planned(
                    req,
                    listOf(
                        PlanStep("s1", "t"),
                        PlanStep("s2", "t"),
                        PlanStep("s3", "t")
                    )
                )
            },
            tools = listOf(tool),
            maxSteps = 2
        )
        val limitFailed = overLimitOrchestrator.execute(AgentRequest("r-limit", "run")).toList().last()
        assertEquals(
            AgentErrorCode.STEP_LIMIT_EXCEEDED,
            (limitFailed as AgentProgress.Failed).result.error.code
        )
    }

    @Test
    fun execute_plannerException_returnsStructuredFailureWithoutToolExecution() = runTest {
        var toolCalled = false
        val tool = FakeTool(id = "t") { stepId, _ ->
            toolCalled = true
            ToolResult.Success(stepId, "t", "ok")
        }
        val throwingPlanner = object : TaskPlanner {
            override suspend fun plan(request: AgentRequest): PlanningResult {
                throw IllegalStateException("Planner boom")
            }
        }
        val orchestrator = createOrchestrator(planner = throwingPlanner, tools = listOf(tool))

        val events = orchestrator.execute(AgentRequest("r-plan-ex", "hello")).toList()

        assertEquals(false, toolCalled)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.INTERNAL_ERROR, failed.result.error.code)
        assertEquals("Planner boom", failed.result.error.message)
    }

    @Test
    fun execute_toolException_stopsDependentStepsAndReturnsStructuredFailure() = runTest {
        var secondCalled = false
        val throwingTool = FakeTool(id = "boom_tool") { _, _ ->
            throw RuntimeException("Tool crashed")
        }
        val secondTool = FakeTool(id = "second_tool") { stepId, _ ->
            secondCalled = true
            ToolResult.Success(stepId, "second_tool", "ok")
        }
        val orchestrator = createOrchestrator(
            planner = FixedPlanner { req ->
                planned(req, listOf(PlanStep("s1", "boom_tool"), PlanStep("s2", "second_tool")))
            },
            tools = listOf(throwingTool, secondTool)
        )

        val events = orchestrator.execute(AgentRequest("r-tool-ex", "hello")).toList()

        assertEquals(false, secondCalled)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TOOL_EXECUTION_FAILED, failed.result.error.code)
        assertEquals("s1", failed.result.error.failedStepId)
        assertEquals("Tool crashed", failed.result.error.message)
    }

    @Test
    fun execute_cancellationException_isPropagatedFromPlannerAndTool() = runTest {
        val cancellingPlanner = object : TaskPlanner {
            override suspend fun plan(request: AgentRequest): PlanningResult {
                throw CancellationException("Planner cancelled")
            }
        }
        val plannerOrchestrator = createOrchestrator(planner = cancellingPlanner, tools = emptyList())
        var plannerCancelled = false
        try {
            plannerOrchestrator.execute(AgentRequest("r-c1", "hi")).toList()
        } catch (_: CancellationException) {
            plannerCancelled = true
        }
        assertTrue(plannerCancelled)

        val cancellingTool = FakeTool(id = "cancel_tool") { _, _ ->
            throw CancellationException("Tool cancelled")
        }
        val toolOrchestrator = createOrchestrator(
            planner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "cancel_tool"))) },
            tools = listOf(cancellingTool)
        )
        var toolCancelled = false
        try {
            toolOrchestrator.execute(AgentRequest("r-c2", "hi")).toList()
        } catch (_: CancellationException) {
            toolCancelled = true
        }
        assertTrue(toolCancelled)
    }

    @Test
    fun execute_recollectingSameProgressFlow_throwsAndPreventsDuplicateExecution() = runTest {
        var executionCount = 0
        val countingTool = FakeTool(id = "counting_tool") { stepId, _ ->
            executionCount++
            ToolResult.Success(stepId, "counting_tool", "Executed once")
        }
        val orchestrator = createOrchestrator(
            planner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "counting_tool"))) },
            tools = listOf(countingTool)
        )

        val flow = orchestrator.execute(AgentRequest("r-once", "run once"))
        flow.toList()

        var threwOnSecondCollect = false
        try {
            flow.toList()
        } catch (_: IllegalStateException) {
            threwOnSecondCollect = true
        }

        assertTrue(threwOnSecondCollect)
        assertEquals(1, executionCount)
    }

    // --- M5 CAHRA Routing + Model Execution Tests ---

    @Test
    fun execute_noToolMatch_routesToLocalModelAndRecordsRoutingMetadata() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { req ->
                ModelExecutionResult.Success(req.id, "local-gemma-2b", "Local response")
            }
        )
        val cloudExecutor = FakeCloudExecutor(availability = complexModel("cloud-llm"))
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true
        )

        val events = orchestrator.execute(AgentRequest("r-local", "Summarize my notes")).toList()

        assertEquals(1, localExecutor.calls)
        assertEquals(0, cloudExecutor.calls)

        val completed = events.last() as AgentProgress.Completed
        assertEquals("Local response", completed.result.output)
        val metadata = completed.result.routingMetadata
        assertNotNull(metadata)
        assertEquals(ExecutionRoute.LOCAL_MODEL, metadata?.decision?.selectedRoute)
        assertEquals(ExecutionRoute.LOCAL_MODEL, metadata?.actualRoute)
        assertEquals("local-gemma-2b", metadata?.actualExecutorId)
        assertEquals(false, metadata?.fallbackOccurred)
    }

    @Test
    fun execute_localFailsWithAuthorizedCloudFallback_runsCloudOnceAndMarksFallback() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { req ->
                ModelExecutionResult.Failure(req.id, "local-gemma-2b", "OOM on device")
            }
        )
        val cloudExecutor = FakeCloudExecutor(
            availability = complexModel("cloud-llm"),
            onExecute = { req ->
                ModelExecutionResult.Success(req.id, "cloud-llm", "Cloud fallback answer")
            }
        )
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true
        )

        val events = orchestrator.execute(AgentRequest("r-fb", "Summarize article")).toList()

        assertEquals(1, localExecutor.calls)
        assertEquals(1, cloudExecutor.calls)

        val completed = events.last() as AgentProgress.Completed
        assertEquals("Cloud fallback answer", completed.result.output)
        val metadata = completed.result.routingMetadata!!
        assertEquals(ExecutionRoute.LOCAL_MODEL, metadata.decision.selectedRoute)
        assertEquals(ExecutionRoute.CLOUD_MODEL, metadata.actualRoute)
        assertEquals("cloud-llm", metadata.actualExecutorId)
        assertTrue(metadata.fallbackOccurred)
    }

    @Test
    fun execute_sensitiveLocalFailure_neverFallsBackToCloud() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { req ->
                ModelExecutionResult.Failure(req.id, "local-gemma-2b", "Local failure")
            }
        )
        val cloudExecutor = FakeCloudExecutor(
            availability = complexModel("cloud-llm"),
            onExecute = { req ->
                ModelExecutionResult.Success(req.id, "cloud-llm", "Should never execute")
            }
        )
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            privacyLevel = PrivacyLevel.SENSITIVE,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true
        )

        val events = orchestrator.execute(AgentRequest("r-sens-fail", "Read password note")).toList()

        assertEquals(1, localExecutor.calls)
        assertEquals(0, cloudExecutor.calls)
        val failed = events.last() as AgentProgress.Failed
        assertEquals(false, failed.result.routingMetadata?.fallbackOccurred)
    }

    @Test
    fun execute_invalidModelOutputOrMismatchedId_isRejectedAndTriggersApprovedFallbackWithoutExposingBadOutput() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = complexModel("local-gemma-2b"),
            onExecute = { req ->
                ModelExecutionResult.Success(req.id, "local-gemma-2b", "Local fallback output")
            }
        )
        val badCloudExecutor = FakeCloudExecutor(
            availability = complexModel("cloud-llm"),
            onExecute = { req ->
                ModelExecutionResult.Success(req.id, "wrong-model-id", "Untrusted output")
            }
        )
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = badCloudExecutor,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.COMPLEX,
            allowCloud = true
        )

        val events = orchestrator.execute(AgentRequest("r-bad-model", "Analyze topic")).toList()

        assertEquals(1, badCloudExecutor.calls)
        assertEquals(1, localExecutor.calls)
        val completed = events.last() as AgentProgress.Completed
        assertEquals("Local fallback output", completed.result.output)
        assertTrue(completed.result.routingMetadata?.fallbackOccurred == true)
    }

    @Test
    fun execute_blankModelOutputAndMismatchedRequestId_areRejectedByVerifier() = runTest {
        val blankExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { req -> ModelExecutionResult.Success(req.id, "local-gemma-2b", "   \n ") }
        )
        val blankOrchestrator = createCahraOrchestrator(
            localExecutor = blankExecutor,
            cloudExecutor = UnavailableCloudModelExecutor(),
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = false
        )
        val blankEvents = blankOrchestrator.execute(AgentRequest("r-blank-out", "Summarize")).toList()
        val blankFailed = blankEvents.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, blankFailed.result.error.code)

        val mismatchedRequestExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { _ -> ModelExecutionResult.Success("other-req-id", "local-gemma-2b", "Valid output") }
        )
        val mismatchOrchestrator = createCahraOrchestrator(
            localExecutor = mismatchedRequestExecutor,
            cloudExecutor = UnavailableCloudModelExecutor(),
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = false
        )
        val mismatchEvents = mismatchOrchestrator.execute(AgentRequest("r-expected-id", "Summarize")).toList()
        val mismatchFailed = mismatchEvents.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.VERIFICATION_FAILED, mismatchFailed.result.error.code)
    }

    @Test
    fun execute_bothPrimaryAndFallbackFail_attemptsOnlyOneFallback() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { _ -> throw RuntimeException("Local exception") }
        )
        val cloudExecutor = FakeCloudExecutor(
            availability = complexModel("cloud-llm"),
            onExecute = { req -> ModelExecutionResult.Failure(req.id, "cloud-llm", "Cloud timeout") }
        )
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true
        )

        val events = orchestrator.execute(AgentRequest("r-both-fail", "Summarize")).toList()

        assertEquals(1, localExecutor.calls)
        assertEquals(1, cloudExecutor.calls)
        val failed = events.last() as AgentProgress.Failed
        assertTrue(failed.result.routingMetadata?.fallbackOccurred == true)
        assertTrue(failed.result.error.message.contains("Local exception"))
        assertTrue(failed.result.error.message.contains("Cloud timeout"))
    }

    @Test
    fun execute_modelThrowsCancellationException_propagatesWithoutFallback() = runTest {
        val localExecutor = FakeLocalExecutor(
            availability = simpleModel("local-gemma-2b"),
            onExecute = { _ -> throw CancellationException("Model cancelled") }
        )
        val cloudExecutor = FakeCloudExecutor(
            availability = complexModel("cloud-llm"),
            onExecute = { req -> ModelExecutionResult.Success(req.id, "cloud-llm", "Should not run") }
        )
        val orchestrator = createCahraOrchestrator(
            localExecutor = localExecutor,
            cloudExecutor = cloudExecutor,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true
        )

        var cancelled = false
        try {
            orchestrator.execute(AgentRequest("r-model-cancel", "Summarize")).toList()
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertEquals(0, cloudExecutor.calls)
    }

    @Test
    fun execute_noToolMatchAndAllRoutesUnavailable_evaluatesAllRoutesBeforeReturningUnsupported() = runTest {
        val orchestrator = createOrchestrator(
            planner = RuleBasedTaskPlanner(),
            tools = listOf(CapabilityInfoTool())
        )

        val events = orchestrator.execute(
            AgentRequest(id = "r-unsup", rawText = "Open YouTube")
        ).toList()

        val unsupported = events.last() as AgentProgress.Unsupported
        val metadata = unsupported.result.routingMetadata!!
        assertEquals(ExecutionRoute.UNSUPPORTED, metadata.actualRoute)
        assertEquals(
            setOf(
                ExecutionRoute.TOOL_EXECUTION,
                ExecutionRoute.LOCAL_MODEL,
                ExecutionRoute.CLOUD_MODEL
            ),
            metadata.decision.rejectedRoutes.map { it.route }.toSet()
        )
    }

    @Test
    fun execute_streamingLocalExecutor_forwardsVerifiedTokenDeltasInOrder() = runTest {
        val streamingLocal = object : LocalModelExecutor {
            override fun availability(): ModelAvailability = simpleModel("local-gemma")
            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Failure(request.id, "local-gemma", "Should stream")

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                emit(ModelStreamEvent.TokenChunk(request.id, "local-gemma", "Paris "))
                emit(ModelStreamEvent.TokenChunk("wrong-req", "local-gemma", "DROP_ME "))
                emit(ModelStreamEvent.TokenChunk(request.id, "wrong-model", "DROP_ME_2 "))
                emit(ModelStreamEvent.TokenChunk(request.id, "local-gemma", "is France's capital."))
                emit(
                    ModelStreamEvent.Completed(
                        ModelExecutionResult.Success(request.id, "local-gemma", "Paris is France's capital.")
                    )
                )
            }
        }
        val orchestrator = createCahraOrchestrator(
            localExecutor = streamingLocal,
            cloudExecutor = UnavailableCloudModelExecutor(),
            privacyLevel = PrivacyLevel.UNCLASSIFIED,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = false,
        )

        val events = orchestrator.execute(AgentRequest("r-stream", "Capital of France")).toList()
        val deltas = events.filterIsInstance<AgentProgress.ModelTokenDelta>()
        val completed = events.last() as AgentProgress.Completed

        assertEquals(listOf("Paris ", "is France's capital."), deltas.map { it.deltaText })
        assertTrue(deltas.all { it.modelId == "local-gemma" && !it.isFallback })
        assertEquals("Paris is France's capital.", completed.result.output)
    }

    @Test
    fun execute_streamingLocalFailsThenAuthorizedFallbackStreams_separatesAttemptsCleanly() = runTest {
        val streamingLocal = object : LocalModelExecutor {
            override fun availability(): ModelAvailability = simpleModel("local-gemma")
            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Failure(request.id, "local-gemma", "Failed")

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                emit(ModelStreamEvent.TokenChunk(request.id, "local-gemma", "Partial local..."))
                emit(
                    ModelStreamEvent.Failure(
                        ModelExecutionResult.Failure(request.id, "local-gemma", "Decode aborted")
                    )
                )
            }
        }
        val streamingCloud = object : CloudModelExecutor {
            override fun availability(): ModelAvailability = complexModel("cloud-llm")
            override suspend fun execute(request: AgentRequest): ModelExecutionResult =
                ModelExecutionResult.Failure(request.id, "cloud-llm", "Should stream")

            override fun executeStream(request: AgentRequest): Flow<ModelStreamEvent> = flow {
                emit(ModelStreamEvent.TokenChunk(request.id, "cloud-llm", "Verified cloud reply."))
                emit(
                    ModelStreamEvent.Completed(
                        ModelExecutionResult.Success(request.id, "cloud-llm", "Verified cloud reply.")
                    )
                )
            }
        }
        val orchestrator = createCahraOrchestrator(
            localExecutor = streamingLocal,
            cloudExecutor = streamingCloud,
            privacyLevel = PrivacyLevel.STANDARD,
            complexity = TaskComplexity.SIMPLE,
            allowCloud = true,
        )

        val events = orchestrator.execute(AgentRequest("r-fb-stream", "Summarize")).toList()
        val executingEvents = events.filterIsInstance<AgentProgress.ExecutingModel>()
        val deltas = events.filterIsInstance<AgentProgress.ModelTokenDelta>()
        val completed = events.last() as AgentProgress.Completed

        assertEquals(2, executingEvents.size)
        assertFalse(executingEvents[0].isFallback)
        assertTrue(executingEvents[1].isFallback)
        assertEquals(2, deltas.size)
        assertFalse(deltas[0].isFallback)
        assertTrue(deltas[1].isFallback)
        assertEquals("Verified cloud reply.", completed.result.output)
    }

    private fun simpleModel(id: String) = ModelAvailability.Available(
        modelId = id,
        capability = ModelCapability(
            supportedComplexities = setOf(TaskComplexity.TRIVIAL, TaskComplexity.SIMPLE),
            maxContextTokens = 2048
        ),
        estimatedLatencyMs = 300L
    )

    private fun complexModel(id: String) = ModelAvailability.Available(
        modelId = id,
        capability = ModelCapability(
            supportedComplexities = setOf(
                TaskComplexity.TRIVIAL,
                TaskComplexity.SIMPLE,
                TaskComplexity.COMPLEX
            ),
            maxContextTokens = 32768
        ),
        estimatedLatencyMs = 800L
    )

    private fun createCahraOrchestrator(
        localExecutor: LocalModelExecutor,
        cloudExecutor: CloudModelExecutor,
        privacyLevel: PrivacyLevel,
        complexity: TaskComplexity,
        allowCloud: Boolean
    ): DefaultAgentOrchestrator {
        val analyzer = object : RequestAnalyzer {
            override fun analyze(request: AgentRequest, planningResult: PlanningResult): RoutingRequest =
                RoutingRequest(
                    requestId = request.id,
                    rawText = request.rawText,
                    complexity = complexity,
                    privacyLevel = privacyLevel,
                    estimatedContextTokens = 32,
                    hasMatchingTool = false
                )
        }
        val contextProvider = DefaultRoutingContextProvider(
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor,
            networkStatusProvider = object : NetworkStatusProvider {
                override fun currentAvailability(): NetworkAvailability = NetworkAvailability.Available()
            },
            defaultConstraints = RoutingConstraints(allowCloudProcessing = allowCloud)
        )
        return DefaultAgentOrchestrator(
            taskPlanner = RuleBasedTaskPlanner(),
            toolRegistry = DefaultToolRegistry(listOf(CapabilityInfoTool())),
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            requestAnalyzer = analyzer,
            routingContextProvider = contextProvider,
            localModelExecutor = localExecutor,
            cloudModelExecutor = cloudExecutor
        )
    }

    private fun createOrchestrator(
        planner: TaskPlanner,
        tools: List<AgentTool>,
        maxSteps: Int = DefaultAgentOrchestrator.DEFAULT_MAX_STEPS
    ): DefaultAgentOrchestrator = DefaultAgentOrchestrator(
        taskPlanner = planner,
        toolRegistry = DefaultToolRegistry(tools),
        executionPolicy = DefaultExecutionPolicy(),
        resultVerifier = DefaultResultVerifier(),
        maxSteps = maxSteps
    )

    private fun planned(request: AgentRequest, steps: List<PlanStep>): PlanningResult.Planned =
        PlanningResult.Planned(
            intent = TaskIntent(
                category = IntentCategory.CAPABILITY_INQUIRY,
                extractedTask = request.rawText,
                support = IntentSupport.Supported
            ),
            plan = TaskPlan(
                id = "plan-${request.id}",
                requestId = request.id,
                steps = steps,
                explanation = "Test plan"
            )
        )

    private class FixedPlanner(
        private val block: (AgentRequest) -> PlanningResult
    ) : TaskPlanner {
        override suspend fun plan(request: AgentRequest): PlanningResult = block(request)
    }

    private class FakeTool(
        override val id: String,
        override val riskLevel: RiskLevel = RiskLevel.READ_ONLY,
        override val requiresConfirmation: Boolean = false,
        private val onExecute: suspend (String, ToolInput) -> ToolResult
    ) : AgentTool {
        override val description: String = "Test fake tool $id"
        override suspend fun execute(stepId: String, input: ToolInput): ToolResult =
            onExecute(stepId, input)
    }

    private class FakeLocalExecutor(
        private val availability: ModelAvailability,
        val onExecute: suspend (AgentRequest) -> ModelExecutionResult = { req ->
            ModelExecutionResult.Failure(req.id, null, "Not configured")
        }
    ) : LocalModelExecutor {
        var calls: Int = 0
            private set

        override fun availability(): ModelAvailability = availability

        override suspend fun execute(request: AgentRequest): ModelExecutionResult {
            calls++
            return onExecute(request)
        }
    }

    private class FakeCloudExecutor(
        private val availability: ModelAvailability,
        private val onExecute: suspend (AgentRequest) -> ModelExecutionResult = { req ->
            ModelExecutionResult.Failure(req.id, null, "Not configured")
        }
    ) : CloudModelExecutor {
        var calls: Int = 0
            private set

        override fun availability(): ModelAvailability = availability

        override suspend fun execute(request: AgentRequest): ModelExecutionResult {
            calls++
            return onExecute(request)
        }
    }

    @Test
    fun execute_hungToolTimesOutAndReturnsStructuredToolFailure() = runTest {
        val hangingTool = FakeTool(id = "slow_tool") { stepId, _ ->
            delay(5_000L)
            ToolResult.Success(stepId, "slow_tool", "late output")
        }
        val registry = DefaultToolRegistry(listOf(hangingTool))
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            toolTimeoutMs = 50L
        )
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "slow_tool"))) },
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            toolExecutionAdapter = adapter
        )

        val events = orchestrator.execute(AgentRequest("r-timeout", "run slow")).toList()

        val failed = events.last() as AgentProgress.Failed
        assertEquals(AgentErrorCode.TIMEOUT, failed.result.error.code)
        assertEquals("s1", failed.result.error.failedStepId)
        assertTrue(failed.result.error.message.contains("timed out after 50ms"))
    }

    @Test
    fun execute_afterToolTimeout_subsequentToolRequestStillSucceeds() = runTest {
        var shouldHang = true
        val flakyTool = FakeTool(id = "flaky_tool") { stepId, _ ->
            if (shouldHang) {
                delay(5_000L)
            }
            ToolResult.Success(stepId, "flaky_tool", "Recovered output")
        }
        val registry = DefaultToolRegistry(listOf(flakyTool))
        val adapter = DefaultToolExecutionAdapter(
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            maxSteps = 5,
            toolTimeoutMs = 50L
        )
        val orchestrator = DefaultAgentOrchestrator(
            taskPlanner = FixedPlanner { req -> planned(req, listOf(PlanStep("s1", "flaky_tool"))) },
            toolRegistry = registry,
            executionPolicy = DefaultExecutionPolicy(),
            resultVerifier = DefaultResultVerifier(),
            toolExecutionAdapter = adapter
        )

        val firstEvents = orchestrator.execute(AgentRequest("r-t1", "first")).toList()
        assertTrue(firstEvents.last() is AgentProgress.Failed)

        shouldHang = false
        val secondEvents = orchestrator.execute(AgentRequest("r-t2", "second")).toList()
        val completed = secondEvents.last() as AgentProgress.Completed
        assertEquals("Recovered output", completed.result.output)
    }
}
