package com.nabd.agent.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

interface AgentTool {
    val name: String
    val description: String
    val parametersSchema: JsonElement
    suspend fun execute(args: JsonObject): String
}

class ToolRegistry(tools: List<AgentTool>) {
    private val byName = tools.associateBy { it.name }

    init {
        require(byName.size == tools.size) { "Tool names must be unique" }
    }

    fun get(name: String): AgentTool? = byName[name]
    fun all(): List<AgentTool> = byName.values.toList()
}
