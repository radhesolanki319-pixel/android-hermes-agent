package com.hermes.agent.memory.byterover

import com.hermes.agent.memory.EgressRedaction
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets

/**
 * brv_query / brv_curate / brv_status ke ToolHandler roop —
 * PARITY_LIST §3.
 *
 * Asal roop: memory provider ke tools agent ke tool surface
 * me tabhi ghuste hain jab provider sakriya ho (memory_manager
 * ka provider-tool injection). Android roop: yeh handlers
 * hamesha registry me rehte hain, par [isAvailable] sirf tab
 * true deta hai jab byterover provider hi chuna/resolve hua
 * ho (HermesApp ka supplier MemoryProviderRegistry se yahi
 * jaanchta hai) — asal check_fn wala niyam: uplabdhata
 * reachability/opt-in batati hai, surface session ki hai.
 * Asal kaam provider ka [ByteRoverMemoryProvider.handleToolCall]
 * karta hai — natije ke JSON roop wahi rehte hain.
 */
class BrvQueryTool(
    private val activeProvider: () -> ByteRoverMemoryProvider?
) : ToolHandler {

    override val name: String = ByteRoverSchemas.QUERY_NAME

    override val description: String = ByteRoverSchemas.QUERY_DESCRIPTION

    override val schemaJson: String = ByteRoverSchemas.QUERY_PARAMETERS_JSON

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("ByteRover memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}

/** brv_curate — [BrvQueryTool] ki tarah, dusra tool. */
class BrvCurateTool(
    private val activeProvider: () -> ByteRoverMemoryProvider?
) : ToolHandler {

    override val name: String = ByteRoverSchemas.CURATE_NAME

    override val description: String = ByteRoverSchemas.CURATE_DESCRIPTION

    override val schemaJson: String = ByteRoverSchemas.CURATE_PARAMETERS_JSON

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("ByteRover memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}

/** brv_status — [BrvQueryTool] ki tarah, teesra tool (bina arg wala). */
class BrvStatusTool(
    private val activeProvider: () -> ByteRoverMemoryProvider?
) : ToolHandler {

    override val name: String = ByteRoverSchemas.STATUS_NAME

    override val description: String = ByteRoverSchemas.STATUS_DESCRIPTION

    override val schemaJson: String = ByteRoverSchemas.STATUS_PARAMETERS_JSON

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("ByteRover memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}
