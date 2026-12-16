package com.helios.mobile.domain.agent.planner

import com.helios.mobile.domain.agent.model.AgentRequest
import com.helios.mobile.domain.agent.model.IntentCategory
import com.helios.mobile.domain.agent.model.IntentSupport
import com.helios.mobile.domain.agent.model.ToolInput
import com.helios.mobile.domain.agent.tool.CapabilityInfoTool
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleBasedTaskPlannerTest {

    private val planner = RuleBasedTaskPlanner()

    @Test
    fun plan_supportedCapabilityRequest_returnsPlannedCapabilityStep() = runTest {
        val variants = listOf(
            "What can you do?",
            "  what can you do  ",
            "WHAT ARE YOUR CAPABILITIES?!"
        )

        for (rawText in variants) {
            val request = AgentRequest(id = "req-1", rawText = rawText)
            val result = planner.plan(request)

            assertTrue("Expected Planned for '$rawText'", result is PlanningResult.Planned)
            val planned = result as PlanningResult.Planned
            assertEquals(IntentCategory.CAPABILITY_INQUIRY, planned.intent.category)
            assertEquals(IntentSupport.Supported, planned.intent.support)
            assertEquals("req-1", planned.plan.requestId)
            assertEquals(1, planned.plan.steps.size)

            val step = planned.plan.steps.single()
            assertEquals(CapabilityInfoTool.TOOL_ID, step.toolId)
            assertFalse(step.requiresConfirmation)
            assertEquals(ToolInput.CapabilityQuery(rawText.trim()), step.input)
        }
    }

    @Test
    fun plan_nonToolRequest_returnsNoToolMatchForCahraEvaluation() = runTest {
        val request = AgentRequest(id = "req-2", rawText = "Open YouTube and play music")

        val result = planner.plan(request)

        assertTrue(result is PlanningResult.NoToolMatch)
        val noToolMatch = result as PlanningResult.NoToolMatch
        assertEquals(IntentCategory.UNSUPPORTED, noToolMatch.intent.category)
        assertTrue(noToolMatch.intent.support is IntentSupport.Unsupported)
        assertTrue(noToolMatch.reason.contains("Open YouTube and play music"))
    }

    @Test
    fun plan_blankInput_returnsInvalidRequest() = runTest {
        val emptyResult = planner.plan(AgentRequest(id = "req-3", rawText = ""))
        val whitespaceResult = planner.plan(AgentRequest(id = "req-4", rawText = "   \n\t  "))

        assertTrue(emptyResult is PlanningResult.InvalidRequest)
        assertTrue(whitespaceResult is PlanningResult.InvalidRequest)
    }
}
