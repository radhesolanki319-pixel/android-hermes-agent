package com.hermes.agent.memory.retaindb

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * RetainDB ke 10 tools ke schemas — asal
 * `plugins/memory/retaindb/__init__.py` ke `_SCHEMAS`
 * hu-ba-hu (naam, bayan, parameters — asal `_schema()` /
 * `_p()` helpers ki shakal: {"type": "object",
 * "properties": {...}, "required": [...]}, aur har
 * property {"type": ..., [enum], "description": ...}).
 * [parametersJson] alag rakha hai kyunki app ke
 * ToolHandler ko sirf parameters wala hissa chahiye;
 * poora schema [schemaJson] se banta hai
 * (MemoryProvider.getToolSchemas ka roop:
 * {"name", "description", "parameters"}).
 */
object RetainDbSchemas {

    const val PROFILE_NAME: String = "retaindb_profile"

    const val PROFILE_DESCRIPTION: String =
        "Get the user's stable profile — preferences, facts, and patterns recalled from long-term memory."

    const val PROFILE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {},
      "required": []
    }
    """

    const val SEARCH_NAME: String = "retaindb_search"

    const val SEARCH_DESCRIPTION: String =
        "Semantic search across stored memories. Returns ranked results with relevance scores."

    const val SEARCH_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "query": {"type": "string", "description": "What to search for."},
        "top_k": {"type": "integer", "description": "Max results (default: 8, max: 20)."}
      },
      "required": ["query"]
    }
    """

    const val CONTEXT_NAME: String = "retaindb_context"

    const val CONTEXT_DESCRIPTION: String =
        "Synthesized context block — what matters most for the current task, pulled from long-term memory."

    const val CONTEXT_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "query": {"type": "string", "description": "Current task or question."}
      },
      "required": ["query"]
    }
    """

    const val REMEMBER_NAME: String = "retaindb_remember"

    const val REMEMBER_DESCRIPTION: String =
        "Persist an explicit fact, preference, or decision to long-term memory."

    const val REMEMBER_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "content": {"type": "string", "description": "The fact to remember."},
        "memory_type": {"type": "string", "enum": ["factual", "preference", "goal", "instruction", "event", "opinion"], "description": "Category (default: factual)."},
        "importance": {"type": "number", "description": "Importance 0-1 (default: 0.7)."}
      },
      "required": ["content"]
    }
    """

    const val FORGET_NAME: String = "retaindb_forget"

    const val FORGET_DESCRIPTION: String =
        "Delete a specific memory by ID."

    const val FORGET_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "memory_id": {"type": "string", "description": "Memory ID to delete."}
      },
      "required": ["memory_id"]
    }
    """

    const val UPLOAD_FILE_NAME: String = "retaindb_upload_file"

    const val UPLOAD_FILE_DESCRIPTION: String =
        "Upload a file to the shared RetainDB file store. Returns an rdb:// URI any agent can reference."

    const val UPLOAD_FILE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "local_path": {"type": "string", "description": "Local file path to upload."},
        "remote_path": {"type": "string", "description": "Destination path, e.g. /reports/q1.pdf"},
        "scope": {"type": "string", "enum": ["USER", "PROJECT", "ORG"], "description": "Access scope (default: PROJECT)."},
        "ingest": {"type": "boolean", "description": "Also extract memories from file after upload (default: false)."}
      },
      "required": ["local_path"]
    }
    """

    const val LIST_FILES_NAME: String = "retaindb_list_files"

    const val LIST_FILES_DESCRIPTION: String =
        "List files in the shared file store."

    const val LIST_FILES_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "prefix": {"type": "string", "description": "Path prefix to filter by, e.g. /reports/"},
        "limit": {"type": "integer", "description": "Max results (default: 50)."}
      },
      "required": []
    }
    """

    const val READ_FILE_NAME: String = "retaindb_read_file"

    const val READ_FILE_DESCRIPTION: String =
        "Read the text content of a stored file by its file ID."

    const val READ_FILE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "file_id": {"type": "string", "description": "File ID returned from upload or list."}
      },
      "required": ["file_id"]
    }
    """

    const val INGEST_FILE_NAME: String = "retaindb_ingest_file"

    const val INGEST_FILE_DESCRIPTION: String =
        "Chunk, embed, and extract memories from a stored file. Makes its contents searchable."

    const val INGEST_FILE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "file_id": {"type": "string", "description": "File ID to ingest."}
      },
      "required": ["file_id"]
    }
    """

    const val DELETE_FILE_NAME: String = "retaindb_delete_file"

    const val DELETE_FILE_DESCRIPTION: String =
        "Delete a stored file."

    const val DELETE_FILE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "file_id": {"type": "string", "description": "File ID to delete."}
      },
      "required": ["file_id"]
    }
    """

    /** Saare tool naam, asal `_SCHEMAS` ke kram me. */
    val ALL_TOOL_NAMES: List<String> = listOf(
        PROFILE_NAME, SEARCH_NAME, CONTEXT_NAME, REMEMBER_NAME, FORGET_NAME,
        UPLOAD_FILE_NAME, LIST_FILES_NAME, READ_FILE_NAME, INGEST_FILE_NAME, DELETE_FILE_NAME
    )

    /** Poora schema object ({"name", "description", "parameters"}) — provider contract ka roop. */
    fun schemaJson(name: String, description: String, parametersJson: String): String {
        val parameters = Json.parseToJsonElement(parametersJson)
        val full = buildJsonObject {
            put("name", name)
            put("description", description)
            put("parameters", parameters)
        }
        return Json.encodeToString(JsonElement.serializer(), full)
    }

    /** Provider ke getToolSchemas() ke liye saare 10 poore schemas, asal kram me. */
    val allSchemaJson: List<String> by lazy {
        listOf(
            schemaJson(PROFILE_NAME, PROFILE_DESCRIPTION, PROFILE_PARAMETERS_JSON),
            schemaJson(SEARCH_NAME, SEARCH_DESCRIPTION, SEARCH_PARAMETERS_JSON),
            schemaJson(CONTEXT_NAME, CONTEXT_DESCRIPTION, CONTEXT_PARAMETERS_JSON),
            schemaJson(REMEMBER_NAME, REMEMBER_DESCRIPTION, REMEMBER_PARAMETERS_JSON),
            schemaJson(FORGET_NAME, FORGET_DESCRIPTION, FORGET_PARAMETERS_JSON),
            schemaJson(UPLOAD_FILE_NAME, UPLOAD_FILE_DESCRIPTION, UPLOAD_FILE_PARAMETERS_JSON),
            schemaJson(LIST_FILES_NAME, LIST_FILES_DESCRIPTION, LIST_FILES_PARAMETERS_JSON),
            schemaJson(READ_FILE_NAME, READ_FILE_DESCRIPTION, READ_FILE_PARAMETERS_JSON),
            schemaJson(INGEST_FILE_NAME, INGEST_FILE_DESCRIPTION, INGEST_FILE_PARAMETERS_JSON),
            schemaJson(DELETE_FILE_NAME, DELETE_FILE_DESCRIPTION, DELETE_FILE_PARAMETERS_JSON)
        )
    }
}
