package com.hermes.agent.core

import com.hermes.agent.tools.ToolHandler
import com.hermes.agent.tools.ToolJson
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * `session_search` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/session_search_tool.py` — purani baat-cheet yaad
 * karna (FTS5). Chaar roop, args se chune jate hain (asal schema
 * jaisa):
 * - `query` = discovery — milte-julte sessions (default 3, zyada se
 *   zyada 10); pehla natija poora khulta hai (adaptive), baaki sirf
 *   anchor message; `detail: "full"` par har natija poora khulta hai.
 * - `session_id` + `around_message_id` = scroll — us message ke
 *   aas-paas ki khidki (window default 5, 1–20).
 * - `session_id` akela = poori session padhna.
 * - kuch nahi = taaza sessions dekhna (browse).
 *
 * Natije asal DB ke messages hain, model ka andaza nahi. Khoj sirf
 * baat-cheet ke itihaas me hoti hai — user ne koi seedha srot diya ho
 * (URL, file, live system) toh pehle wahi dekho; itihaas me "nahi
 * mila" ka matlab yeh nahi ki woh cheez hai hi nahi.
 *
 * Android wali seema (saaf likhi):
 * - `profile` (dusre profile ka DB) nahi hai — app me ek hi profile
 *   hai; diya gaya toh saaf galti.
 * - FTS5 tokenizer unicode61 hai (asal trigram nahi — SessionDB dekho);
 *   poore shabdo ki khoj waisi hi, chhote tukdo ki kamzor.
 * - Compaction summary wale messages yaha saade messages ki tarah
 *   dikhte hain (alag nishan nahi).
 */
class SessionSearchTool(private val sessionManager: SessionManager) : ToolHandler {

    override val name: String = "session_search"

    override val toolsets: Set<String> = setOf(Toolsets.SESSION_SEARCH)

    override val description: String =
        "Recall past conversations: search or read old Hermes sessions (FTS5), or " +
            "scroll inside one. Four shapes, picked by args: `query` = discovery " +
            "(top-N matching sessions, top result fully hydrated); `session_id` + " +
            "`around_message_id` = scroll (window of messages around an anchor); " +
            "`session_id` alone = read a whole session; no args = browse recent sessions. " +
            "Searches conversation history ONLY — when the user gave a direct source " +
            "(URL, file, contact, live system), inspect that first; never conclude " +
            "'not found' from history alone."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "query": {
              "type": "string",
              "description": "Search query (discovery shape). Keywords, phrases, or boolean expressions to find in past sessions. Omit to browse recent sessions. Ignored when session_id + around_message_id are set (scroll shape)."
            },
            "limit": {
              "type": "integer",
              "description": "Discovery shape only. Max sessions to return (default 3, max 10). Bump to 5-10 when the topic likely spans several sessions.",
              "default": 3
            },
            "sort": {
              "type": "string",
              "enum": ["newest", "oldest"],
              "description": "Discovery shape only. Temporal bias on top of FTS5 ranking: omit for relevance-only, 'newest' for \"where did we leave X\", 'oldest' for \"how did X start\"."
            },
            "detail": {
              "type": "string",
              "enum": ["adaptive", "full"],
              "description": "Discovery shape only. 'adaptive' (default) fully hydrates the top-ranked result and returns only the exact anchor message for lower-ranked results. 'full' returns the anchored window for every result.",
              "default": "adaptive"
            },
            "after": {
              "type": "string",
              "description": "Discovery shape only. Inclusive lower bound on session start time. ISO date/datetime (e.g. 2026-06-01) or relative duration (7d, 24h, 2w = within the last N). Use only when the user names a time frame."
            },
            "before": {
              "type": "string",
              "description": "Discovery shape only. Exclusive upper bound on session start time. ISO date/datetime (a date-only value is midnight UTC that day) or relative duration (7d = older than a week). Use only when the user names a time frame."
            },
            "exclude_session_ids": {
              "type": "array",
              "items": {"type": "string"},
              "description": "Discovery shape only. Session ids already inspected this task. Those sessions and their lineage are omitted. Cap 20."
            },
            "session_id": {
              "type": "string",
              "description": "Scroll shape. Session to read inside. Use the session_id returned from a prior discovery call. Must be paired with around_message_id."
            },
            "around_message_id": {
              "type": "integer",
              "description": "Scroll shape. Message id to center the window on — use match_message_id from a discovery result, or any id from a prior window."
            },
            "window": {
              "type": "integer",
              "description": "Scroll shape only. Messages to return on each side of the anchor (anchor itself always included). Clamped to [1, 20]. Default 5.",
              "default": 5
            },
            "role_filter": {
              "type": "string",
              "description": "Optional. Comma-separated roles to include. Discovery defaults to 'user,assistant' (tool output is usually noise). Pass 'user,assistant,tool' to include tool output or 'tool' to search tool output only."
            },
            "profile": {
              "type": "string",
              "description": "Optional. Read sessions from another Hermes profile's database. Android app me ek hi profile hai — diya gaya toh saaf galti milegi."
            }
          },
          "required": []
        }
    """.trimIndent()

    /** SQLite state DB chahiye — app me hamesha hai (asal check_fn jaisa). */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val profile = with(ToolJson) { args.string("profile") }?.trim().orEmpty()
        if (profile.isNotEmpty()) {
            return ToolJson.error(
                "session_search: dusre profile ka DB Android app me nahi hai — " +
                    "app me ek hi profile hai, 'profile' mat do"
            )
        }
        val sessionId = with(ToolJson) { args.string("session_id") }?.trim().orEmpty()
        val aroundId = with(ToolJson) { args.long("around_message_id") }
        val query = with(ToolJson) { args.string("query") }?.trim().orEmpty()
        return try {
            when {
                sessionId.isNotEmpty() && aroundId != null -> scroll(sessionId, aroundId, args)
                sessionId.isNotEmpty() -> readSession(sessionId)
                query.isNotEmpty() -> discover(query, args)
                else -> browse(args)
            }
        } catch (e: Exception) {
            ToolJson.error("session_search fail: ${e.message ?: e::class.simpleName}")
        }
    }

    // ---- Chaar roop ----

    /** Discovery — FTS5 se mile sessions, rank kram me. */
    private suspend fun discover(
        query: String,
        args: kotlinx.serialization.json.JsonObject
    ): String {
        val limit = (with(ToolJson) { args.int("limit") } ?: DEFAULT_LIMIT)
            .coerceIn(1, MAX_LIMIT)
        val sort = with(ToolJson) { args.string("sort") }?.trim()?.lowercase().orEmpty()
        val detail = with(ToolJson) { args.string("detail") }?.trim()?.lowercase()
            ?: "adaptive"
        val window = (with(ToolJson) { args.int("window") } ?: DEFAULT_WINDOW)
            .coerceIn(1, MAX_WINDOW)
        val roles = parseRoles(with(ToolJson) { args.string("role_filter") })
        val afterMillis = parseTimeBound(with(ToolJson) { args.string("after") })
        val beforeMillis = parseTimeBound(with(ToolJson) { args.string("before") })
        val excluded = parseExcluded(args)

        // FTS5 rank kram me messages — ek session me kai match ho sakte
        // hain; pehla match (sabse upar rank) anchor hai.
        val hits = try {
            sessionManager.search(query, SEARCH_FETCH_LIMIT)
        } catch (e: Exception) {
            return ToolJson.error(
                "session_search: khoj nahi chali — sawal ko aasan shabdo me likho " +
                    "(FTS5: '${e.message ?: e::class.simpleName}')"
            )
        }
        val bySession = LinkedHashMap<String, MutableList<MessageEntity>>()
        for (hit in hits) {
            if (hit.role.lowercase() !in roles) continue
            bySession.getOrPut(hit.sessionId) { ArrayList() }.add(hit)
        }
        var sessions = bySession.entries.mapNotNull { (id, messages) ->
            if (id in excluded) return@mapNotNull null
            val meta = sessionManager.getSession(id) ?: return@mapNotNull null
            // Lineage bahar: excluded session ki shaakha bhi bahar.
            if (lineageOf(meta).any { it in excluded }) return@mapNotNull null
            // Waqt ki seema — session ke shuru hone par.
            val startedMillis = (meta.startedAt * 1000).toLong()
            if (afterMillis != null && startedMillis < afterMillis) return@mapNotNull null
            if (beforeMillis != null && startedMillis >= beforeMillis) return@mapNotNull null
            meta to messages.first()
        }
        sessions = when (sort) {
            "newest" -> sessions.sortedByDescending { it.first.startedAt }
            "oldest" -> sessions.sortedBy { it.first.startedAt }
            else -> sessions // relevance — FTS5 rank kram
        }.take(limit)

        // Khidkiyaan pehle se bana lo — buildJsonObject ke andar
        // suspend call nahi chal sakti (CI build fail se seekha).
        val windows = HashMap<String, kotlinx.serialization.json.JsonArray>()
        for ((index, pair) in sessions.withIndex()) {
            val (meta, anchor) = pair
            if (detail == "full" || index == 0) {
                windows[meta.id] = windowJson(meta.id, anchor.id, window)
            }
        }

        return ToolJson.ok {
            put("shape", "discovery")
            put("query", query)
            put("count", sessions.size)
            put("sessions", buildJsonArray {
                for ((index, pair) in sessions.withIndex()) {
                    val (meta, anchor) = pair
                    val hydrate = detail == "full" || index == 0
                    add(buildJsonObject {
                        put("session_id", meta.id)
                        put("title", meta.title)
                        put("started_at", iso(meta.startedAt))
                        put("message_count", meta.messageCount)
                        put("match_message_id", anchor.id)
                        put("anchor", messageJson(anchor))
                        if (hydrate) {
                            windows[meta.id]?.let { put("window", it) }
                        }
                        }
                    })
                }
            })
            if (sessions.isEmpty()) {
                put("message", "Is sawal par koi purani baat-cheet nahi mili.")
            }
        }
    }

    /** Scroll — ek message ke aas-paas ki khidki. */
    private suspend fun scroll(
        sessionId: String,
        aroundId: Long,
        args: kotlinx.serialization.json.JsonObject
    ): String {
        val window = (with(ToolJson) { args.int("window") } ?: DEFAULT_WINDOW)
            .coerceIn(1, MAX_WINDOW)
        val meta = sessionManager.getSession(sessionId)
            ?: return ToolJson.error("session_search: session '$sessionId' nahi mili")
        val messages = sessionManager.getMessages(sessionId)
        val anchorIdx = messages.indexOfFirst { it.id == aroundId }
        if (anchorIdx < 0) {
            return ToolJson.error(
                "session_search: message id $aroundId is session me nahi mila — " +
                    "discovery se mila match_message_id istemal karo"
            )
        }
        val from = (anchorIdx - window).coerceAtLeast(0)
        val to = (anchorIdx + window).coerceAtMost(messages.size - 1)
        return ToolJson.ok {
            put("shape", "scroll")
            put("session_id", meta.id)
            put("title", meta.title)
            put("anchor_message_id", aroundId)
            put("message_count", messages.size)
            put("messages", buildJsonArray {
                for (m in messages.subList(from, to + 1)) add(messageJson(m))
            })
        }
    }

    /** Read — poori session (200 messages ki seema ke saath). */
    private suspend fun readSession(sessionId: String): String {
        val meta = sessionManager.getSession(sessionId)
            ?: return ToolJson.error("session_search: session '$sessionId' nahi mili")
        val messages = sessionManager.getMessages(sessionId)
        val shown = messages.take(MAX_READ_MESSAGES)
        return ToolJson.ok {
            put("shape", "read")
            put("session_id", meta.id)
            put("title", meta.title)
            put("started_at", iso(meta.startedAt))
            put("message_count", messages.size)
            put("truncated", messages.size > MAX_READ_MESSAGES)
            put("messages", buildJsonArray {
                for (m in shown) add(messageJson(m))
            })
        }
    }

    /** Browse — taaza sessions ki soochi. */
    private suspend fun browse(args: kotlinx.serialization.json.JsonObject): String {
        val limit = (with(ToolJson) { args.int("limit") } ?: DEFAULT_LIMIT)
            .coerceIn(1, MAX_LIMIT)
        val sessions = sessionManager.listRecent(limit)
        return ToolJson.ok {
            put("shape", "browse")
            put("count", sessions.size)
            put("sessions", buildJsonArray {
                for (meta in sessions) {
                    add(buildJsonObject {
                        put("session_id", meta.id)
                        put("title", meta.title)
                        put("started_at", iso(meta.startedAt))
                        put("message_count", meta.messageCount)
                    })
                }
            })
        }
    }

    // ---- Sahayak ----

    /** Ek message ka JSON — content 1200 chars par kata (asal max_content_len). */
    private fun messageJson(m: MessageEntity) = buildJsonObject {
        put("id", m.id)
        put("role", m.role)
        put("content", m.content?.take(MAX_CONTENT_CHARS))
        put("timestamp", iso(m.timestamp))
        if (m.toolName != null) put("tool_name", m.toolName)
    }

    /** Anchor ke aas-paas ki khidki (discovery hydration ke liye). */
    private suspend fun windowJson(sessionId: String, anchorId: Long, window: Int) =
        buildJsonArray {
            val messages = sessionManager.getMessages(sessionId)
            val anchorIdx = messages.indexOfFirst { it.id == anchorId }
            if (anchorIdx < 0) return@buildJsonArray
            val from = (anchorIdx - window).coerceAtLeast(0)
            val to = (anchorIdx + window).coerceAtMost(messages.size - 1)
            for (m in messages.subList(from, to + 1)) add(messageJson(m))
        }

    /** Session ki lineage — khud + saare parents (exclude ke liye). */
    private suspend fun lineageOf(meta: SessionEntity): Set<String> {
        val ids = HashSet<String>()
        var current: SessionEntity? = meta
        var guard = 0
        while (current != null && guard++ < 100) {
            ids += current.id
            current = current.parentSessionId
                ?.let { sessionManager.getSession(it) }
        }
        return ids
    }

    private fun parseRoles(raw: String?): Set<String> {
        val roles = raw?.split(",")?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }?.toSet()
        return if (roles.isNullOrEmpty()) setOf("user", "assistant") else roles
    }

    private fun parseExcluded(args: kotlinx.serialization.json.JsonObject): Set<String> {
        val arr = try {
            args["exclude_session_ids"]
                ?.let { it as? JsonArray }
                ?.mapNotNull { el -> el.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return arr.take(MAX_EXCLUDED).toSet()
    }

    /**
     * Waqt ki seema — ISO date/datetime ya relative ("7d", "24h",
     * "2w", "30m"). Date-only ka matlab us din ki aadhi raat UTC
     * (asal jaisa). Na parse ho toh null (seema nahi lagti — galti
     * par poori khoj rokne se behtar hai; model ko natije me
     * dikhega nahi, isliye yeh sirf halka fallback hai).
     */
    private fun parseTimeBound(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val relative = Regex("""^(\d+)([mhdw])$""").matchEntire(text)
        if (relative != null) {
            val amount = relative.groupValues[1].toLong()
            val millis = when (relative.groupValues[2]) {
                "m" -> amount * 60_000L
                "h" -> amount * 3_600_000L
                "d" -> amount * 86_400_000L
                else -> amount * 7 * 86_400_000L // w
            }
            return System.currentTimeMillis() - millis
        }
        return try {
            Instant.parse(text).toEpochMilli()
        } catch (e: Exception) {
            try {
                LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC)
                    .toInstant().toEpochMilli()
            } catch (e2: Exception) {
                try {
                    LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
                } catch (e3: Exception) {
                    null
                }
            }
        }
    }

    /** Epoch seconds (Double, DB wala roop) → ISO string. */
    private fun iso(epochSeconds: Double): String =
        Instant.ofEpochMilli((epochSeconds * 1000).toLong()).toString()

    companion object {
        /** Asal default: discovery me 3 sessions. */
        const val DEFAULT_LIMIT = 3

        /** Asal seema: discovery me zyada se zyada 10 sessions. */
        const val MAX_LIMIT = 10

        /** Scroll/window default: anchor ke dono taraf 5 messages. */
        const val DEFAULT_WINDOW = 5

        /** Scroll/window seema: [1, 20] (asal jaisi). */
        const val MAX_WINDOW = 20

        /** Discovery ke liye FTS5 se kitne messages uthaye (sessions me baantne ke liye). */
        const val SEARCH_FETCH_LIMIT = 50

        /** Read shape me zyada se zyada kitne messages. */
        const val MAX_READ_MESSAGES = 200

        /** Ek message ka content — asal max_content_len (1200). */
        const val MAX_CONTENT_CHARS = 1200

        /** exclude_session_ids ki seema (asal: cap 20). */
        const val MAX_EXCLUDED = 20
    }
}
