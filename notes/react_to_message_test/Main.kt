// react_to_message oracle test — Kotlin vs asal Python.
//
// Seed (dono taraf ek jaisa; fresh DB par row ids 1..7):
//   s1: 1=user "how do i center a div"  (seeded: user ❤️)
//       2=assistant "use flexbox"       (seeded: agent 🔥 + display_metadata {"foo":"bar"})
//       3=user "thanks!"                (koi reaction nahi)
//       4=user "   "                    (whitespace — latestMessageRowId skip kare)
//       5=user "old joke"               (inactive — react nahi ho sakta)
//       7=user "broken meta"           (display_metadata corrupt — "not-json{{{")
//   s2: 6=user "elsewhere"             (doosri session — foreign)
// Cases ek hi kram me shared state par chalte hain (donon taraf).
//
// `at` timestamps dono taraf 0 kar diye jate hain (Python time.time()
// har run alag hota hai; Kotlin fixed clock 1700000000.0 istemal karta hai).
// Galti wala natija Kotlin envelope {"success":false,"error":...} me aata hai
// (ToolJson.error — ghar ka convention; Python tool_error me success key
// nahi hoti — oracle.py wahi normalize karta hai).
package com.hermes.agent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val FIXED_NOW = 1700000000.0

class FakeReactionStore : ReactionStore {
    data class Row(
        val sessionId: String,
        val role: String,
        val content: String?,
        var active: Int,
        var metadataJson: String
    )

    val rows = LinkedHashMap<Long, Row>()

    init {
        rows[1L] = Row("s1", "user", "how do i center a div", 1, """{"display_metadata":{"reactions":[{"emoji":"❤️","author":"user","at":1700000000.0}]}}""")
        rows[2L] = Row("s1", "assistant", "use flexbox", 1, """{"display_metadata":{"foo":"bar","reactions":[{"emoji":"🔥","author":"agent","at":1700000000.0}]}}""")
        rows[3L] = Row("s1", "user", "thanks!", 1, "{}")
        rows[4L] = Row("s1", "user", "   ", 1, "{}")
        rows[5L] = Row("s1", "user", "old joke", 0, "{}")
        rows[6L] = Row("s2", "user", "elsewhere", 1, "{}")
    }

    /** Broken-meta row — aakhir me jodte hain (warna default cases me yeh latest user ban jata). */
    fun addBrokenMetaRow() {
        rows[7L] = Row("s1", "user", "broken meta", 1, """{"display_metadata":"not-json{{{"}""")
    }

    override suspend fun latestMessageRowId(sessionId: String, role: String, offset: Int): Long? {
        val ids = rows.entries
            .filter { it.value.sessionId == sessionId && it.value.role == role && it.value.active == 1 }
            .filter { !it.value.content.isNullOrBlank() }
            .map { it.key }.sortedDescending()
        return ids.getOrNull(offset)
    }

    override suspend fun getMessageRole(sessionId: String, rowId: Long): String? {
        val row = rows[rowId] ?: return null
        return if (row.sessionId == sessionId && row.active == 1) row.role else null
    }

    override suspend fun getMessageById(rowId: Long): ReactionMessage? {
        val row = rows[rowId] ?: return null
        return ReactionMessage(row.sessionId, row.active, row.metadataJson)
    }

    override suspend fun updateMessageMetadata(rowId: Long, metadataJson: String) {
        rows[rowId]?.metadataJson = metadataJson
    }

    /** display_metadata object (raw) — meta CASE ke liye (`at` 0 karke). */
    fun displayMetadataRaw(rowId: Long): String {
        val meta = try {
            Json.Default.parseToJsonElement(rows[rowId]?.metadataJson ?: "{}").jsonObject
        } catch (e: Exception) {
            return "{}"
        }
        val display = meta["display_metadata"]
        if (display !is JsonObject) return "{}"
        // `at` zero karo — seed wali reactions me fixed clock hai.
        val zeroed = buildJsonObject {
            for ((key, value) in display) {
                if (key == "reactions" && value is JsonArray) {
                    put(
                        "reactions",
                        JsonArray(
                            value.map { element ->
                                val obj = element.jsonObject
                                buildJsonObject {
                                    for ((k, v) in obj) {
                                        if (k == "at") put("at", 0) else put(k, v)
                                    }
                                }
                            }
                        )
                    )
                } else {
                    put(key, value)
                }
            }
        }
        return canonStr(zeroed)
    }
}

/** Canonical JSON — keys sorted, compact (oracle.py ka json.dumps sort_keys jaisa). */
fun canonStr(element: JsonElement): String = when (element) {
    is JsonObject -> "{" + element.entries.sortedBy { it.key }
        .joinToString(",") { (k, v) -> "\"$k\":${canonStr(v)}" } + "}"
    is JsonArray -> "[" + element.joinToString(",") { canonStr(it) } + "]"
    is JsonPrimitive -> when {
        element is JsonNull -> "null"
        element.contentOrNull == null -> "null"
        element.isString -> Json.Default.encodeToString(JsonElement.serializer(), element)
        else -> element.content
    }
    else -> Json.Default.encodeToString(JsonElement.serializer(), element)
}

fun canonJson(text: String): String = try {
    canonStr(Json.Default.parseToJsonElement(text))
} catch (e: Exception) {
    text
}

/** Natije se `at` timestamps hatao (0 kar do) — dono taraf barabar. */
fun normalizeResult(raw: String): String {
    val parsed = try {
        Json.Default.parseToJsonElement(raw).jsonObject
    } catch (e: Exception) {
        return raw
    }
    val reactions = parsed["reactions"] as? JsonArray ?: return canonStr(parsed)
    val zeroed = buildJsonObject {
        for ((key, value) in parsed) {
            if (key == "reactions") {
                put(
                    "reactions",
                    JsonArray(
                        reactions.map { element ->
                            val obj = element.jsonObject
                            buildJsonObject {
                                for ((k, v) in obj) {
                                    if (k == "at") put("at", 0) else put(k, v)
                                }
                            }
                        }
                    )
                )
            } else {
                put(key, value)
            }
        }
    }
    return canonStr(zeroed)
}

fun case(key: String, rawResult: String) {
    println("CASE|react|$key|${normalizeResult(rawResult)}")
}

fun caseRaw(key: String, value: String) {
    println("CASE|react|$key|$value")
}

fun main() = runBlocking {
    val store = FakeReactionStore()
    val tool = ReactToMessageTool(store, isEnabled = { true }) { FIXED_NOW }

    // Seed lock: row ids + roles dono taraf ek jaise hon.
    caseRaw(
        "seed",
        store.rows.entries.joinToString(",") { "${it.key}:${it.value.role}" }
    )

    // 1. default — sabse taaza user message (row 3; row 4 whitespace skip).
    // session_id dispatch se aata hai — yaha seedha execute me dete hain.
    case("default", tool.execute("""{"emoji":"👍","session_id":"s1"}"""))
    // 2. wahi emoji dobara — clear.
    case("same-again", tool.execute("""{"emoji":"👍","session_id":"s1"}"""))
    // 3. alag emoji — replace (khaali se jodo).
    case("replace", tool.execute("""{"emoji":"❤️","session_id":"s1"}"""))
    // 4. khaali emoji — clear.
    case("clear-empty", tool.execute("""{"emoji":"","session_id":"s1"}"""))
    // 5. emoji key hi na ho — "" jaisa (clear, kuch nahi).
    case("missing-emoji", tool.execute("""{"session_id":"s1"}"""))
    // 6. messages_back=1 — row 1 (user ❤️ pehle se hai — dono authors).
    case("back1", tool.execute("""{"emoji":"😂","messages_back":1,"session_id":"s1"}"""))
    // 7. back1 par replace — user ❤️ rehta hai, agent 🔥 ban jata hai.
    case("back1-replace", tool.execute("""{"emoji":"🔥","messages_back":1,"session_id":"s1"}"""))
    // 8. messages_back=2 — aur peeche koi user message nahi.
    case("back2", tool.execute("""{"emoji":"👍","messages_back":2,"session_id":"s1"}"""))
    // 9. messages_back=-1 — 0 par clamp, row 3.
    case("back-neg", tool.execute("""{"emoji":"👍","messages_back":-1,"session_id":"s1"}"""))
    // 10. explicit assistant row — row 2 (seeded agent 🔥 → 🎉; foo:bar bachta hai).
    case("explicit-assistant", tool.execute("""{"emoji":"🎉","message_row_id":2,"session_id":"s1"}"""))
    caseRaw("meta-row2", store.displayMetadataRaw(2L))
    // 11. foreign row (doosri session).
    case("explicit-foreign", tool.execute("""{"emoji":"👍","message_row_id":6,"session_id":"s1"}"""))
    // 12. inactive row.
    case("explicit-inactive", tool.execute("""{"emoji":"👍","message_row_id":5,"session_id":"s1"}"""))
    // 13. row hai hi nahi.
    case("explicit-missing-row", tool.execute("""{"emoji":"👍","message_row_id":999,"session_id":"s1"}"""))
    // 14. session hi nahi (dispatch bina sessionId ke — yaha seedha execute bina session_id).
    case("no-session", tool.execute("""{"emoji":"👍"}"""))
    // 15. corrupt display_metadata wali row — react chale, metadata dobara valid bane.
    // Row 7 abhi banti hai (is se pehle default cases me yeh latest user ban jata).
    store.addBrokenMetaRow()
    case("broken-meta", tool.execute("""{"emoji":"👍","message_row_id":7,"session_id":"s1"}"""))
    caseRaw("meta-row7", store.displayMetadataRaw(7L))

    // ---- Kotlin-only checks (kt_ lines) ----
    val registry = ToolRegistry()
    registry.register(ReactToMessageTool(store, isEnabled = { true }) { FIXED_NOW })
    // Registry dispatch session_id inject karta hai (needsSessionId).
    val injected = registry.dispatch(
        "react_to_message", """{"emoji":"😀"}""", sessionId = "s1"
    )
    val injectedObj = Json.Default.parseToJsonElement(injected).jsonObject
    check(injectedObj["success"]?.jsonPrimitive?.contentOrNull == "true") {
        "kt_registry_inject: $injected"
    }
    check(injectedObj["row_id"]?.jsonPrimitive?.contentOrNull == "7") {
        "kt_registry_inject row: $injected"
    }
    val noSession = registry.dispatch("react_to_message", """{"emoji":"😀"}""")
    check("No active session" in noSession) { "kt_registry_nosession: $noSession" }
    println("kt_registry_inject|ok")
    println("kt_registry_nosession|ok")

    // Toolsets: DESKTOP_UI API_SERVER + ALL me; definitions me dikhe.
    check(Toolsets.DESKTOP_UI in Toolsets.API_SERVER) { "kt_toolsets api" }
    check(Toolsets.DESKTOP_UI in Toolsets.ALL) { "kt_toolsets all" }
    val defs = registry.definitions(setOf(Toolsets.DESKTOP_UI))
    check(defs.any { it.function.name == "react_to_message" }) { "kt_definitions desktop_ui" }
    val fileDefs = registry.definitions(setOf(Toolsets.FILE))
    check(fileDefs.none { it.function.name == "react_to_message" }) { "kt_definitions file" }
    println("kt_toolsets|ok")

    // Schema: required + properties.
    val schema = Json.Default.parseToJsonElement(
        ReactToMessageTool(store, isEnabled = { true }).schemaJson
    ).jsonObject
    val required = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }
    check(required == listOf("emoji")) { "kt_schema required: $required" }
    val props = schema["properties"]?.jsonObject?.keys ?: emptySet()
    check(props == setOf("emoji", "message_row_id", "messages_back")) {
        "kt_schema props: $props"
    }
    println("kt_schema|ok")

    // ToolCallTool forwarding: tool_call ke andar react_to_message ko
    // sessionId mile (dispatch → ToolCallTool → inner dispatch).
    val registry2 = ToolRegistry()
    val reactTool = ReactToMessageTool(store, isEnabled = { true }) { FIXED_NOW }
    registry2.register(reactTool)
    val config = ToolSearch.ToolSearchConfig.fromRaw(
        mapOf(
            "enabled" to "auto",
            "threshold_pct" to 5,
            "search_default_limit" to 5,
            "max_search_limit" to 25,
            "listing" to "auto",
            "listing_max_tokens" to 4000,
            "defer" to listOf("react_to_message")
        )
    )
    registry2.register(ToolCallTool(registry2) { config })
    val forwarded = registry2.dispatch(
        "tool_call",
        """{"calls":[{"name":"react_to_message","arguments":{"emoji":"🙏"}}]}""",
        sessionId = "s1"
    )
    val forwardedObj = Json.Default.parseToJsonElement(forwarded).jsonObject
    check(forwardedObj["success"]?.jsonPrimitive?.contentOrNull == "true") {
        "kt_toolcall_forward: $forwarded"
    }
    val notForwarded = registry2.dispatch(
        "tool_call",
        """{"calls":[{"name":"react_to_message","arguments":{"emoji":"🙏"}}]}"""
    )
    check("No active session" in notForwarded) { "kt_toolcall_nosession: $notForwarded" }
    println("kt_toolcall_forward|ok")
    println("kt_toolcall_nosession|ok")
}
