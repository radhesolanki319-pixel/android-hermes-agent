package com.hermes.agent.tools

/** Test stub — real ToolHandler (ToolRegistry.kt) ki jagah; wahi shape. */
interface ToolHandler {
    val name: String
    val description: String
        get() = ""
    val schemaJson: String
    val toolsets: Set<String>
        get() = emptySet()
    fun isAvailable(): Boolean
    suspend fun execute(argsJson: String): String
}
