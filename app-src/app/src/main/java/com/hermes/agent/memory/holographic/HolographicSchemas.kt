package com.hermes.agent.memory.holographic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * fact_store / fact_feedback ke tool schemas — asal
 * `plugins/memory/holographic/__init__.py` ke FACT_STORE_SCHEMA
 * aur FACT_FEEDBACK_SCHEMA hu-ba-hu (naam, bayan, parameters).
 * [parametersJson] alag rakha hai kyunki app ke ToolHandler ko
 * sirf parameters wala hissa chahiye; poora schema
 * [schemaJson] se banta hai (MemoryProvider.getToolSchemas ka
 * roop: {"name", "description", "parameters"}).
 */
object HolographicSchemas {

    const val FACT_STORE_NAME: String = "fact_store"

    const val FACT_STORE_DESCRIPTION: String =
        "Deep structured memory with algebraic reasoning. Use alongside the memory tool — memory for always-on " +
            "context, fact_store for deep recall and compositional queries.\n\nACTIONS (simple → powerful):\n" +
            "• add — Store a fact the user would expect you to remember.\n" +
            "• search — Keyword lookup ('editor config', 'deploy process').\n" +
            "• probe — Entity recall: ALL facts about a person/thing.\n" +
            "• related — What connects to an entity? Structural adjacency.\n" +
            "• reason — Compositional: facts connected to MULTIPLE entities simultaneously.\n" +
            "• contradict — Memory hygiene: find facts making conflicting claims.\n" +
            "• update/remove/list — CRUD operations.\n\n" +
            "IMPORTANT: Before answering questions about the user, ALWAYS probe or reason first."

    const val FACT_STORE_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "action": {"type": "string", "enum": ["add", "search", "probe", "related", "reason", "contradict", "update", "remove", "list"]},
        "content": {"type": "string", "description": "Fact content (required for 'add')."},
        "query": {"type": "string", "description": "Search query (required for 'search')."},
        "entity": {"type": "string", "description": "Entity name for 'probe'/'related'."},
        "entities": {"type": "array", "items": {"type": "string"}, "description": "Entity names for 'reason'."},
        "fact_id": {"type": "integer", "description": "Fact ID for 'update'/'remove'."},
        "category": {"type": "string", "enum": ["user_pref", "project", "tool", "general"]},
        "tags": {"type": "string", "description": "Comma-separated tags."},
        "trust_delta": {"type": "number", "description": "Trust adjustment for 'update'."},
        "min_trust": {"type": "number", "description": "Minimum trust filter (default: 0.3)."},
        "limit": {"type": "integer", "description": "Max results (default: 10)."}
      },
      "required": ["action"]
    }
    """

    const val FACT_FEEDBACK_NAME: String = "fact_feedback"

    const val FACT_FEEDBACK_DESCRIPTION: String =
        "Rate a fact after using it. Mark 'helpful' if accurate, 'unhelpful' if outdated. " +
            "This trains the memory — good facts rise, bad facts sink."

    const val FACT_FEEDBACK_PARAMETERS_JSON: String = """
    {
      "type": "object",
      "properties": {
        "action": {"type": "string", "enum": ["helpful", "unhelpful"]},
        "fact_id": {"type": "integer", "description": "The fact ID to rate."}
      },
      "required": ["action", "fact_id"]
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

    val factStoreSchemaJson: String by lazy {
        schemaJson(FACT_STORE_NAME, FACT_STORE_DESCRIPTION, FACT_STORE_PARAMETERS_JSON)
    }

    val factFeedbackSchemaJson: String by lazy {
        schemaJson(FACT_FEEDBACK_NAME, FACT_FEEDBACK_DESCRIPTION, FACT_FEEDBACK_PARAMETERS_JSON)
    }
}
