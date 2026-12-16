package com.helios.mobile.domain.agent.orchestrator

import com.helios.mobile.domain.agent.model.AgentProgress
import com.helios.mobile.domain.agent.model.AgentRequest
import kotlinx.coroutines.flow.Flow

/**
 * Executes HELIOS's end-to-end request pipeline (planning, policy validation,
 * sequential tool execution, and result verification) and streams progress events.
 */
interface AgentOrchestrator {
    fun execute(request: AgentRequest): Flow<AgentProgress>
}
