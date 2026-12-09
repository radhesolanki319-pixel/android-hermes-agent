package com.hermes.agent.memory.holographic

import com.hermes.agent.memory.EgressRedaction
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets

/**
 * fact_store / fact_feedback ke ToolHandler roop — PARITY_LIST §3.
 *
 * Asal roop: memory provider ke tools agent ke tool surface me
 * tabhi ghuste hain jab provider sakriya ho (memory_manager ka
 * provider-tool injection). Android roop: yeh handlers hamesha
 * registry me rehte hain, par [isAvailable] sirf tab true deta
 * hai jab holographic provider hi chuna/resolve hua ho
 * (HermesApp ka supplier MemoryProviderRegistry se yahi
 * jaanchta hai) — asal check_fn wala niyam: uplabdhata
 * reachability/opt-in batati hai, surface session ki hai.
 * Asal kaam provider ka [HolographicMemoryProvider.handleToolCall]
 * karta hai — natije ke JSON roop wahi rehte hain.
 */
class FactStoreTool(
    private val activeProvider: () -> HolographicMemoryProvider?
) : ToolHandler {

    override val name: String = HolographicSchemas.FACT_STORE_NAME

    override val description: String = HolographicSchemas.FACT_STORE_DESCRIPTION

    override val schemaJson: String = HolographicSchemas.FACT_STORE_PARAMETERS_JSON

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("Holographic memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}

/** fact_feedback — [FactStoreTool] ki tarah, dusra tool. */
class FactFeedbackTool(
    private val activeProvider: () -> HolographicMemoryProvider?
) : ToolHandler {

    override val name: String = HolographicSchemas.FACT_FEEDBACK_NAME

    override val description: String = HolographicSchemas.FACT_FEEDBACK_DESCRIPTION

    override val schemaJson: String = HolographicSchemas.FACT_FEEDBACK_PARAMETERS_JSON

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("Holographic memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}
