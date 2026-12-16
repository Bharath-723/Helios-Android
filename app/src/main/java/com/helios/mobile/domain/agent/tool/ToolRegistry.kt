package com.helios.mobile.domain.agent.tool

/**
 * Allowlist-backed registry used by the orchestrator and safety policy to resolve tools.
 */
interface ToolRegistry {
    fun findTool(toolId: String): AgentTool?
    fun listTools(): List<AgentTool>
}
