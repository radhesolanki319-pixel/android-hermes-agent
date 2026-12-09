package com.hermes.agent.memory.byterover

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * brv_query / brv_curate / brv_status ke tool schemas — asal
 * `plugins/memory/byterover/__init__.py` ke QUERY_SCHEMA /
 * CURATE_SCHEMA / STATUS_SCHEMA hu-ba-hu (naam, bayan,
 * parameters — asal `_schema()` helper ki shakal:
 * {"type": "object", "properties": {...}, "required": [...]}).
 * [parametersJson] alag rakha hai kyunki app ke ToolHandler ko
 * sirf parameters wala hissa chahiye; poora schema
 * [schemaJson] se banta hai (MemoryProvider.getToolSchemas ka
 * roop: {"name", "description", "parameters"}).
 */
object ByteRoverSchemas {

    const val QUERY_NAME: String = "brv_query"

    const val QUERY_DESCRIPTION: String =
        "Search ByteRover's persistent knowledge tree for relevant context. Returns memories, " +
            "project knowledge, architectural decisions, and patterns from previous sessions. " +
            "Use for any question where past context would help."

    const val QUERY_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "query": {"type": "string", "description": "What to search for."}
      },
      "required": ["query"]
    }
    """

    const val CURATE_NAME: String = "brv_curate"

    const val CURATE_DESCRIPTION: String =
        "Store important information in ByteRover's persistent knowledge tree. Use for " +
            "architectural decisions, bug fixes, user preferences, project patterns — anything " +
            "worth remembering across sessions. ByteRover's LLM automatically categorizes and " +
            "organizes the memory."

    const val CURATE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "content": {"type": "string", "description": "The information to remember."}
      },
      "required": ["content"]
    }
    """

    const val STATUS_NAME: String = "brv_status"

    const val STATUS_DESCRIPTION: String =
        "Check ByteRover status — CLI version, context tree stats, cloud sync state."

    const val STATUS_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {},
      "required": []
    }
    """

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

    val querySchemaJson: String by lazy {
        schemaJson(QUERY_NAME, QUERY_DESCRIPTION, QUERY_PARAMETERS_JSON)
    }

    val curateSchemaJson: String by lazy {
        schemaJson(CURATE_NAME, CURATE_DESCRIPTION, CURATE_PARAMETERS_JSON)
    }

    val statusSchemaJson: String by lazy {
        schemaJson(STATUS_NAME, STATUS_DESCRIPTION, STATUS_PARAMETERS_JSON)
    }
}
