package com.hermes.agent.memory.retaindb

import com.hermes.agent.memory.EgressRedaction
import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets

/**
 * RetainDB ke 10 tools ke ToolHandler roop — PARITY_LIST §3.
 *
 * Asal roop: memory provider ke tools agent ke tool surface
 * me tabhi ghuste hain jab provider sakriya ho
 * (memory_manager ka provider-tool injection). Android
 * roop: yeh handlers hamesha registry me rehte hain, par
 * [isAvailable] sirf tab true deta hai jab retaindb
 * provider hi chuna/resolve hua ho (HermesApp ka supplier
 * MemoryProviderRegistry se yahi jaanchta hai) — asal
 * check_fn wala niyam. Asal kaam provider ka
 * [RetainDbMemoryProvider.handleToolCall] karta hai —
 * natije ke JSON roop wahi rehte hain.
 *
 * Saare tools ek hi aadhaar ([RetainDbToolBase]) par hain;
 * har tool sirf apna naam/bayan/parameters deta hai.
 */
abstract class RetainDbToolBase(
    private val activeProvider: () -> RetainDbMemoryProvider?
) : ToolHandler {

    override val toolsets: Set<String> = setOf(Toolsets.MEMORY)

    override fun isAvailable(): Boolean = activeProvider() != null

    override suspend fun execute(argsJson: String): String {
        val provider = activeProvider()
            ?: return ToolJson.error("RetainDB memory provider is not active")
        return provider.handleToolCall(name, EgressRedaction.redactToolArgsJson(argsJson))
    }
}

/** retaindb_profile — [RetainDbToolBase] par bana tool. */
class RetainDbProfileTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.PROFILE_NAME
    override val description: String = RetainDbSchemas.PROFILE_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.PROFILE_PARAMETERS_JSON
}

/** retaindb_search — [RetainDbToolBase] par bana tool. */
class RetainDbSearchTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.SEARCH_NAME
    override val description: String = RetainDbSchemas.SEARCH_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.SEARCH_PARAMETERS_JSON
}

/** retaindb_context — [RetainDbToolBase] par bana tool. */
class RetainDbContextTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.CONTEXT_NAME
    override val description: String = RetainDbSchemas.CONTEXT_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.CONTEXT_PARAMETERS_JSON
}

/** retaindb_remember — [RetainDbToolBase] par bana tool. */
class RetainDbRememberTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.REMEMBER_NAME
    override val description: String = RetainDbSchemas.REMEMBER_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.REMEMBER_PARAMETERS_JSON
}

/** retaindb_forget — [RetainDbToolBase] par bana tool. */
class RetainDbForgetTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.FORGET_NAME
    override val description: String = RetainDbSchemas.FORGET_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.FORGET_PARAMETERS_JSON
}

/** retaindb_upload_file — [RetainDbToolBase] par bana tool. */
class RetainDbUploadFileTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.UPLOAD_FILE_NAME
    override val description: String = RetainDbSchemas.UPLOAD_FILE_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.UPLOAD_FILE_PARAMETERS_JSON
}

/** retaindb_list_files — [RetainDbToolBase] par bana tool. */
class RetainDbListFilesTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.LIST_FILES_NAME
    override val description: String = RetainDbSchemas.LIST_FILES_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.LIST_FILES_PARAMETERS_JSON
}

/** retaindb_read_file — [RetainDbToolBase] par bana tool. */
class RetainDbReadFileTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.READ_FILE_NAME
    override val description: String = RetainDbSchemas.READ_FILE_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.READ_FILE_PARAMETERS_JSON
}

/** retaindb_ingest_file — [RetainDbToolBase] par bana tool. */
class RetainDbIngestFileTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.INGEST_FILE_NAME
    override val description: String = RetainDbSchemas.INGEST_FILE_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.INGEST_FILE_PARAMETERS_JSON
}

/** retaindb_delete_file — [RetainDbToolBase] par bana tool. */
class RetainDbDeleteFileTool(
    activeProvider: () -> RetainDbMemoryProvider?
) : RetainDbToolBase(activeProvider) {
    override val name: String = RetainDbSchemas.DELETE_FILE_NAME
    override val description: String = RetainDbSchemas.DELETE_FILE_DESCRIPTION
    override val schemaJson: String = RetainDbSchemas.DELETE_FILE_PARAMETERS_JSON
}
