package com.helios.mobile.domain.agent.tool

/**
 * Immutable allowlist implementation of [ToolRegistry].
 */
class DefaultToolRegistry(
    tools: List<AgentTool>
) : ToolRegistry {

    private val allowlist: Map<String, AgentTool>

    init {
        val registered = LinkedHashMap<String, AgentTool>(tools.size)
        for (tool in tools) {
            require(tool.id.isNotBlank()) { "Tool ID must not be blank." }
            require(!registered.containsKey(tool.id)) {
                "Duplicate tool ID registered: ${tool.id}"
            }
            registered[tool.id] = tool
        }
        allowlist = registered.toMap()
    }

    override fun findTool(toolId: String): AgentTool? = allowlist[toolId]

    override fun listTools(): List<AgentTool> = allowlist.values.toList()
}
