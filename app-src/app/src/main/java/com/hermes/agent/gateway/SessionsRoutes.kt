package com.hermes.agent.gateway

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.hermes.agent.core.MessageEntity
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionEntity
import com.hermes.agent.core.SessionManager
import com.hermes.agent.core.SessionUsageTotalsRow
import com.hermes.agent.core.SystemPromptEntity

/**
 * `/api/sessions` ka poora HTTP CRUD — PARITY_LIST §8.
 *
 * Asal roop: `gateway/platforms/api_server.py` ke `_handle_list_sessions`,
 * `_handle_create_session`, `_handle_get_session`, `_handle_patch_session`,
 * `_handle_delete_session`, `_handle_session_messages` aur
 * `_handle_fork_session` (route table lines 90-99, 1737-1746).
 *
 * Endpoints — asal me yahi saat hain:
 * - GET /api/sessions — list (limit/offset/source/title/include_children/
 *   include_hidden; exact-title milaan; `has_more`).
 * - POST /api/sessions — khaali session banao (201; id na do toh
 *   `api_<epoch>_<8 hex>`; system_prompt/model/provider/title).
 * - GET /api/sessions/{id} — ek session (404 na mile toh).
 * - PATCH /api/sessions/{id} — title/end_reason/pinned/archived/hidden/
 *   unread (anjaan field par 400; flag boolean na ho toh 400).
 * - DELETE /api/sessions/{id} — session hatao (messages cascade).
 * - GET /api/sessions/{id}/messages — baat-cheet (limit/offset/order:
 *   oldest/latest; default page = aakhri 500).
 * - POST /api/sessions/{id}/fork — branch banao (201; source ko
 *   "branched" keh kar khatm karo; messages copy).
 *
 * Handler patla hai — HTTP wali parat (body/query padhna, jawab
 * bhejna) yaha hai, asal kaam `internal` logic functions me hai
 * (fixture se jaancha ja sakta hai; RunsRoutes wali shaili).
 * Auth upar interceptor se aata hai (`/api/` bhi key mangta hai —
 * asal `@_require_auth` jaisa; HermesApiServer dekho).
 *
 * Deviations (jaankaar, KDoc me darj):
 * - Native schema v1 me pinned/archived/hidden/unread/model ke
 *   column NAHI hain — yeh flags `metadataJson` me rehte hain
 *   (schema badle bina; Room version 1 hi rehta hai). List me
 *   pinned-backfill nahi hota (pinned SQL window nahi, metadata
 *   flag hai). `last_active` / `preview` / `user_id` jawab me nahi
 *   aate — native me woh data hi nahi hai.
 * - Kram `startedAt` se hai (asal `last_active` se karta hai —
 *   native me last_active column nahi).
 * - `model` / `model_config` (browser_model_lock) `metadataJson`
 *   me rehte hain — native SessionEntity me model column nahi.
 * - Title ki uniqueness native me enforce nahi hoti (asal
 *   `_resolve_title_conflict` ka koi native roop nahi — titles
 *   native DB me unique nahi hain).
 * - Bot Chat resurrection nahi (asal archived canonical session ko
 *   wapas laata hai — native me archived column hi nahi).
 * - Delete par active-turn 409 nahi (asal `SessionActiveWriteGuard`
 *   — native me turn write guard ka concept nahi).
 * - Messages me `include_compacted` sweekar hota hai par asar nahi
 *   karta (native messages table me compaction-carrier ka nishan
 *   nahi; SessionTimeline display alag sambhalta hai). Compression
 *   lineage (root-tip) nahi — native me ancestors ka concept nahi.
 * - Error envelope native `ErrorResponse` (message + type) hai —
 *   asal ke `code` field (session_not_found aadi) ke liye native
 *   me jagah nahi; message wahi rehta hai.
 * - `/api/sessions/{id}/chat`, `/chat/stream` aur `/model` is
 *   file me NAHI hain — session se chat `/v1/chat/completions`
 *   (session_id support) aur `/v1/responses` / `/v1/runs` se
 *   chalta hai; model-lock ka runtime machinery alag §8 hissa hai.
 */
private val sessionsJson = Json { ignoreUnknownKeys = true }

/** Asal `_MAX_SESSION_HEADER_LEN` (api_server.py line 1772). */
internal const val MAX_SESSION_ID_LEN = 256

/** Asal list defaults: limit 50 (max 200), offset 0 (max 1,000,000). */
private const val DEFAULT_LIST_LIMIT = 50
private const val MAX_LIST_LIMIT = 200
private const val MAX_LIST_OFFSET = 1_000_000

/** Messages: default page 500, aur kabhi 500 se zyada nahi. */
private const val MAX_MESSAGES_PAGE = 500

/** Logic se aayi HTTP galti — handler ise ErrorResponse me badalta hai. */
internal class SessionsError(val status: HttpStatusCode, message: String) : Exception(message)

/** Logic ka natija — status + JSON body (create/fork par 201). */
internal data class SessionsResult(val status: HttpStatusCode, val body: JsonObject)

// ---------------------------------------------------------------------------
// Shuddh helpers — fixture se seedha jaanche jaate hain
// ---------------------------------------------------------------------------

/** Asal `_parse_nonnegative_int`: na parse ho / negative ho toh default, max par clamp. */
internal fun parseNonnegativeInt(value: String?, default: Int, maximum: Int): Int {
    val parsed = value?.toIntOrNull() ?: return default
    return if (parsed < 0) default else minOf(parsed, maximum)
}

/**
 * Asal `_coerce_request_bool` (query strings ke liye): "1"/"true"/"yes"/
 * "on" sach, "0"/"false"/"no"/"off" jhooth, baaki par default. Asal
 * `"false"` string ko truthy maanne wali galti se bachata hai.
 */
internal fun coerceRequestBool(value: String?, default: Boolean): Boolean {
    if (value == null) return default
    return when (value.trim().lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> default
    }
}

/** Asal `_normalize_session_source`: allowed set, "browser" ko "hermes_browser", baaki "api_server". */
internal fun normalizeSessionSource(value: String?): String {
    val text = (value ?: "").trim().lowercase()
    val allowed = setOf(
        "api_server", "hermes_browser", "browser", "cli",
        "telegram", "discord", "slack", "desktop", "dashboard"
    )
    if (text !in allowed) return "api_server"
    return if (text == "browser") "hermes_browser" else text
}

/**
 * Asal `gateway/session.py` ka `_is_path_unsafe` (strict): session id
 * file ka naam banta tha, isliye `..`, koi bhi path separator aur
 * Windows drive letter (`X:`) mana hai.
 */
internal fun isPathUnsafeSessionId(value: String): Boolean {
    if (value.isEmpty()) return false
    if (".." in value || "/" in value || "\\" in value) return true
    return value.length >= 2 && value[0].isLetter() && value[1] == ':'
}

/** Title saaf karo: control chars hatao, whitespace ek space me, 200 chars cap; khaali ho toh null. */
internal fun sanitizeSessionTitle(title: String): String? {
    val cleaned = title
        .map { ch -> if (ch.code < 0x20 || ch.code == 0x7F) ' ' else ch }
        .joinToString("")
        .split("\\s+".toRegex())
        .filter { it.isNotEmpty() }
        .joinToString(" ")
        .trim()
    if (cleaned.isEmpty()) return null
    return cleaned.take(200)
}

/** Asal create/fork id: `api_<epoch>_<8 hex>`. */
internal fun newApiSessionId(nowEpoch: Double = System.currentTimeMillis() / 1000.0): String {
    val hex = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
    return "api_${nowEpoch.toLong()}_$hex"
}

/** LIKE needle escape karo (`%`, `_`, `\` — ESCAPE backslash ke saath). */
internal fun escapeLike(needle: String): String {
    val out = StringBuilder()
    for (ch in needle) {
        if (ch == '%' || ch == '_' || ch == '\\') out.append('\\')
        out.append(ch)
    }
    return out.toString()
}

/** Kharab JSON par khaali object — metadata kabhi crash na kare. */
internal fun metadataObject(metadataJson: String): JsonObject {
    return try {
        sessionsJson.parseToJsonElement(metadataJson).jsonObject
    } catch (e: Exception) {
        buildJsonObject { }
    }
}

/** Metadata me boolean flag padho (na ho toh false). */
internal fun metadataFlag(metadataJson: String, key: String): Boolean =
    (metadataObject(metadataJson)[key] as? JsonPrimitive)?.booleanOrNull ?: false

/**
 * Metadata merge karo — null value key hatata hai (pin lagne par
 * hidden hatana, asal `set_session_pinned` jaisa). Baaki keys
 * waisi ki waisi.
 */
internal fun withMetadataFlags(metadataJson: String, updates: Map<String, JsonElement?>): String {
    val current = metadataObject(metadataJson)
    val merged = buildJsonObject {
        for ((key, value) in current) {
            if (key !in updates) put(key, value)
        }
        for ((key, value) in updates) {
            if (value != null) put(key, value)
        }
    }
    return sessionsJson.encodeToString(JsonObject.serializer(), merged)
}

/** JsonObject se string nikalo — missing/JsonNull/non-string par null. */
internal fun JsonObject.stringOrNull(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return (element as? JsonPrimitive)?.contentOrNull
}

/** ModelUsageTotals ko list wali row me badlo (single-GET jawab ke liye). */
internal fun usageRowFor(sessionId: String, totals: com.hermes.agent.core.ModelUsageTotals): SessionUsageTotalsRow =
    SessionUsageTotalsRow(
        sessionId = sessionId,
        apiCallCount = totals.apiCallCount,
        inputTokens = totals.inputTokens,
        outputTokens = totals.outputTokens,
        estimatedCostUsd = totals.estimatedCostUsd,
        actualCostUsd = totals.actualCostUsd
    )

// ---------------------------------------------------------------------------
// Jawab projection — asal `_session_response` / `_message_response`
// ---------------------------------------------------------------------------

/**
 * Asal `_session_response`: client-safe session roop. Sirf wohi keys
 * jo native me maujood hain (safe_keys wali list se): id, source,
 * title, started_at, ended_at, end_reason, message_count,
 * tool_call_count, tokens, parent_session_id, usage/cost (usage ho
 * toh), model (metadata se), pinned/archived/hidden/unread
 * (metadata flags, default false), has_system_prompt,
 * has_model_config, is_internal_child (model_config me
 * `_delegate_from` ho toh). `last_active` / `preview` / `user_id`
 * nahi — native me woh data nahi hai.
 */
internal fun sessionToJson(session: SessionEntity, usage: SessionUsageTotalsRow?): JsonObject {
    val meta = metadataObject(session.metadataJson)
    val modelConfig = meta["model_config"] as? JsonObject
    val delegate = modelConfig?.get("_delegate_from")
    return buildJsonObject {
        put("id", session.id)
        put("source", session.source)
        session.title?.let { put("title", it) }
        put("started_at", session.startedAt)
        session.endedAt?.let { put("ended_at", it) }
        session.endReason?.let { put("end_reason", it) }
        put("message_count", session.messageCount)
        put("tool_call_count", session.toolCallCount)
        put("input_tokens", session.inputTokens)
        put("output_tokens", session.outputTokens)
        put("cache_read_tokens", session.cacheReadTokens)
        put("cache_write_tokens", session.cacheWriteTokens)
        put("reasoning_tokens", session.reasoningTokens)
        session.parentSessionId?.let { put("parent_session_id", it) }
        if (usage != null) {
            put("api_call_count", usage.apiCallCount)
            put("estimated_cost_usd", usage.estimatedCostUsd)
            put("actual_cost_usd", usage.actualCostUsd)
        }
        meta.stringOrNull("model")?.let { put("model", it) }
        put("pinned", metadataFlag(session.metadataJson, "pinned"))
        put("archived", metadataFlag(session.metadataJson, "archived"))
        put("hidden", metadataFlag(session.metadataJson, "hidden"))
        put("unread", metadataFlag(session.metadataJson, "unread"))
        put("has_system_prompt", session.systemPromptHash != null)
        put("has_model_config", modelConfig != null)
        put("is_internal_child", delegate != null && delegate !is JsonNull)
    }
}

/**
 * Asal `_message_response` (+ `_project_client_message` ka hidden-
 * diagnostic niyam): sirf client-safe keys — id, session_id, role,
 * content, tool_call_id, tool_calls (JSON parse ho toh object,
 * warna chhoda), tool_name, timestamp, token_count, finish_reason,
 * reasoning, reasoning_content, display_kind. Diagnostic chhupa
 * message sirf pehchan + khaali content deta hai.
 */
internal fun messageToJson(message: MessageEntity): JsonObject {
    val meta = metadataObject(message.metadataJson)
    val displayKind = meta.stringOrNull("display_kind")
    val notificationCategory =
        (meta["display_metadata"] as? JsonObject)?.stringOrNull("notification_category")
    if (displayKind == "hidden" && notificationCategory == "diagnostic") {
        return buildJsonObject {
            put("id", message.id)
            put("session_id", message.sessionId)
            put("role", message.role)
            put("timestamp", message.timestamp)
            put("display_kind", "hidden")
            meta.stringOrNull("platform_message_id")?.let { put("platform_message_id", it) }
            put("content", "")
        }
    }
    return buildJsonObject {
        put("id", message.id)
        put("session_id", message.sessionId)
        put("role", message.role)
        put("content", message.content)
        message.toolCallId?.let { put("tool_call_id", it) }
        message.toolCalls?.let { raw ->
            runCatching { sessionsJson.parseToJsonElement(raw) }.getOrNull()?.let { put("tool_calls", it) }
        }
        message.toolName?.let { put("tool_name", it) }
        put("timestamp", message.timestamp)
        put("token_count", message.tokenCount)
        meta.stringOrNull("finish_reason")?.let { put("finish_reason", it) }
        message.reasoning?.let { put("reasoning", it) }
        meta.stringOrNull("reasoning_content")?.let { put("reasoning_content", it) }
        displayKind?.let { put("display_kind", it) }
    }
}

// ---------------------------------------------------------------------------
// Logic — HTTP parat se alag, fixture se jaancha ja sakta hai
// ---------------------------------------------------------------------------

private fun dbOr503(dao: SessionDao?): SessionDao =
    dao ?: throw SessionsError(HttpStatusCode.ServiceUnavailable, "Session database unavailable")

private suspend fun existingSessionOr404(dao: SessionDao, sessionId: String): SessionEntity =
    dao.getSession(sessionId)
        ?: throw SessionsError(HttpStatusCode.NotFound, "Session not found: $sessionId")

private fun validateSessionId(sessionId: String) {
    if (sessionId.isEmpty() ||
        sessionId.any { it == '\r' || it == '\n' || it == '\u0000' } ||
        isPathUnsafeSessionId(sessionId)
    ) {
        throw SessionsError(HttpStatusCode.BadRequest, "Invalid session ID")
    }
    if (sessionId.length > MAX_SESSION_ID_LEN) {
        throw SessionsError(HttpStatusCode.BadRequest, "Session ID too long")
    }
}

/** GET /api/sessions — list. */
internal suspend fun listSessions(
    dao: SessionDao?,
    limit: Int,
    offset: Int,
    source: String?,
    includeChildren: Boolean,
    titleFilter: String?,
    includeHidden: Boolean
): SessionsResult {
    val db = dbOr503(dao)
    val titlePattern = titleFilter?.let { "%${escapeLike(it)}%" }
    var rows = db.listSessionsRich(
        source = source,
        titlePattern = titlePattern,
        includeChildren = if (includeChildren) 1 else 0,
        limit = limit,
        offset = offset
    )
    if (titleFilter != null) {
        // Asal jaisa: SQL substring ke baad exact-title milaan.
        rows = rows.filter { (it.title ?: "").trim() == titleFilter }
        if (!includeHidden) {
            rows = rows.filter { !metadataFlag(it.metadataJson, "hidden") }
        }
    }
    val usageBySession = db.getUsageTotalsBySession().associateBy { it.sessionId }
    // Pinned-backfill yaha nahi — has_more seedha window par hai.
    val hasMore = rows.size >= limit
    val body = buildJsonObject {
        put("object", "list")
        putJsonArray("data") {
            for (session in rows) add(sessionToJson(session, usageBySession[session.id]))
        }
        put("limit", limit)
        put("offset", offset)
        put("has_more", hasMore)
    }
    return SessionsResult(HttpStatusCode.OK, body)
}

/** POST /api/sessions — khaali session banao (201). */
internal suspend fun createSession(dao: SessionDao?, body: JsonObject): SessionsResult {
    val db = dbOr503(dao)
    val nowEpoch = System.currentTimeMillis() / 1000.0
    val rawId = body.stringOrNull("id") ?: body.stringOrNull("session_id")
    val sessionId = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: newApiSessionId(nowEpoch)
    validateSessionId(sessionId)
    val systemPromptElement = body["system_prompt"]
    val systemPrompt = when {
        systemPromptElement == null || systemPromptElement is JsonNull -> null
        systemPromptElement is JsonPrimitive && systemPromptElement.isString -> systemPromptElement.content
        else -> throw SessionsError(HttpStatusCode.BadRequest, "system_prompt must be a string")
    }
    val source = normalizeSessionSource(body.stringOrNull("source"))
    val model = body.stringOrNull("model")?.trim()?.takeIf { it.isNotEmpty() }
    val provider = body.stringOrNull("provider")?.trim().orEmpty()
    val modelOptions = body["model_options"] as? JsonObject
    val metadata = buildJsonObject {
        if (model != null) put("model", model)
        if (model != null || provider.isNotEmpty()) {
            putJsonObject("model_config") {
                putJsonObject("browser_model_lock") {
                    put("provider", provider)
                    put("model", model ?: "")
                    if (modelOptions != null) put("model_options", modelOptions)
                    else putJsonObject("model_options") { }
                    put("route_source", "")
                    put("confirmed", false)
                    put("updated_at", nowEpoch)
                }
            }
        }
    }
    val title = body.stringOrNull("title")?.let { sanitizeSessionTitle(it) }
    if (db.getSession(sessionId) != null) {
        throw SessionsError(HttpStatusCode.Conflict, "Session already exists: $sessionId")
    }
    val systemPromptHash = systemPrompt?.let {
        val hash = SessionDB.hashSystemPrompt(it)
        db.insertSystemPrompt(SystemPromptEntity(hash = hash, prompt = it, createdAt = nowEpoch))
        hash
    }
    val session = SessionEntity(
        id = sessionId,
        source = source,
        title = title,
        systemPromptHash = systemPromptHash,
        startedAt = nowEpoch,
        metadataJson = sessionsJson.encodeToString(JsonObject.serializer(), metadata)
    )
    try {
        db.insertSession(session)
    } catch (e: Exception) {
        // Daud me doosri create jeet gayi ho toh 409, warna galti upar jaye.
        if (db.getSession(sessionId) != null) {
            throw SessionsError(HttpStatusCode.Conflict, "Session already exists: $sessionId")
        }
        throw e
    }
    val created = db.getSession(sessionId) ?: session
    val resultBody = buildJsonObject {
        put("object", "hermes.session")
        put("session", sessionToJson(created, null))
    }
    return SessionsResult(HttpStatusCode.Created, resultBody)
}

/** GET /api/sessions/{id} — ek session (+ kul usage). */
internal suspend fun getSessionJson(dao: SessionDao?, sessionId: String): SessionsResult {
    val db = dbOr503(dao)
    val session = existingSessionOr404(db, sessionId)
    val usage = usageRowFor(sessionId, db.getTotalModelUsageForSession(sessionId))
    val body = buildJsonObject {
        put("object", "hermes.session")
        put("session", sessionToJson(session, usage))
    }
    return SessionsResult(HttpStatusCode.OK, body)
}

/** PATCH /api/sessions/{id} — title/end_reason/flags. */
internal suspend fun patchSession(dao: SessionDao?, sessionId: String, body: JsonObject): SessionsResult {
    val db = dbOr503(dao)
    val session = existingSessionOr404(db, sessionId)
    val allowed = setOf("title", "end_reason", "pinned", "archived", "hidden", "unread")
    val unknown = (body.keys - allowed).sorted()
    if (unknown.isNotEmpty()) {
        throw SessionsError(
            HttpStatusCode.BadRequest,
            "Unsupported session fields: ${unknown.joinToString(", ")}"
        )
    }
    for (flag in listOf("pinned", "archived", "hidden", "unread")) {
        val value = body[flag]
        if (value != null && value !is JsonNull &&
            !(value is JsonPrimitive && value.booleanOrNull != null)
        ) {
            throw SessionsError(HttpStatusCode.BadRequest, "'$flag' must be a boolean")
        }
    }
    val manager = SessionManager(db)
    if ("title" in body) {
        val raw = body.stringOrNull("title")
        manager.renameSession(sessionId, raw?.let { sanitizeSessionTitle(it) })
    }
    // Pinned aakhir me: pin lagne par hidden hat jata hai (asal
    // dashboard wala kram — pin, hidden par jeetta hai).
    var metadataJson = db.getSession(sessionId)?.metadataJson ?: session.metadataJson
    val updates = LinkedHashMap<String, JsonElement?>()
    for (flag in listOf("archived", "hidden", "unread")) {
        val value = body[flag]
        if (value != null && value !is JsonNull) {
            updates[flag] = JsonPrimitive((value as JsonPrimitive).booleanOrNull ?: false)
        }
    }
    val pinnedValue = body["pinned"]
    if (pinnedValue != null && pinnedValue !is JsonNull) {
        val pinned = (pinnedValue as JsonPrimitive).booleanOrNull ?: false
        updates["pinned"] = JsonPrimitive(pinned)
        if (pinned) updates["hidden"] = null
    }
    if (updates.isNotEmpty()) {
        metadataJson = withMetadataFlags(metadataJson, updates)
        db.updateMetadata(sessionId, metadataJson)
    }
    val endReason = body.stringOrNull("end_reason")
    if (!endReason.isNullOrBlank()) {
        manager.endSession(sessionId, endReason)
    }
    val updated = db.getSession(sessionId) ?: session
    val usage = usageRowFor(sessionId, db.getTotalModelUsageForSession(sessionId))
    val resultBody = buildJsonObject {
        put("object", "hermes.session")
        put("session", sessionToJson(updated, usage))
    }
    return SessionsResult(HttpStatusCode.OK, resultBody)
}

/** DELETE /api/sessions/{id} — session hatao (messages cascade). */
internal suspend fun deleteSession(dao: SessionDao?, sessionId: String): SessionsResult {
    val db = dbOr503(dao)
    existingSessionOr404(db, sessionId)
    SessionManager(db).deleteSession(sessionId)
    val body = buildJsonObject {
        put("object", "hermes.session.deleted")
        put("id", sessionId)
        put("deleted", true)
    }
    return SessionsResult(HttpStatusCode.OK, body)
}

/** GET /api/sessions/{id}/messages — baat-cheet. */
internal suspend fun sessionMessages(
    dao: SessionDao?,
    sessionId: String,
    rawLimit: String?,
    rawOffset: String?,
    order: String?,
    includeCompacted: Boolean
): SessionsResult {
    val db = dbOr503(dao)
    existingSessionOr404(db, sessionId)
    if (order != null && order != "oldest" && order != "latest") {
        throw SessionsError(
            HttpStatusCode.BadRequest,
            "order must be one of: oldest, latest"
        )
    }
    val offset = rawOffset?.toIntOrNull() ?: if (rawOffset == null) 0 else -1
    val requestedLimit = rawLimit?.toIntOrNull() ?: if (rawLimit == null) null else -1
    if (offset < 0 || (requestedLimit != null && requestedLimit < 0)) {
        throw SessionsError(
            HttpStatusCode.BadRequest,
            "limit and offset must be non-negative integers"
        )
    }
    val defaultPage = requestedLimit == null
    val latestPage = order == "latest" || (order == null && defaultPage)
    val limit = if (defaultPage) MAX_MESSAGES_PAGE else minOf(requestedLimit!!, MAX_MESSAGES_PAGE)
    // include_compacted sweekar hai, asar nahi — native messages me
    // compaction-carrier ka nishan nahi (KDoc dekho). Parameter
    // signature me isliye hai taaki call asal jaisi rahe.
    val all = db.getMessages(sessionId)
    val page = if (latestPage) {
        all.asReversed().drop(offset).take(limit).asReversed()
    } else {
        all.drop(offset).take(limit)
    }
    val body = buildJsonObject {
        put("object", "list")
        put("session_id", sessionId)
        putJsonArray("data") {
            for (message in page) add(messageToJson(message))
        }
        putJsonObject("pagination") {
            put("limit", limit)
            put("offset", offset)
            put("order", order ?: if (defaultPage) "latest" else "oldest")
            put("returned", page.size)
        }
    }
    return SessionsResult(HttpStatusCode.OK, body)
}

/** POST /api/sessions/{id}/fork — branch banao (201). */
internal suspend fun forkSession(dao: SessionDao?, sourceId: String, body: JsonObject): SessionsResult {
    val db = dbOr503(dao)
    val nowEpoch = System.currentTimeMillis() / 1000.0
    val source = existingSessionOr404(db, sourceId)
    val rawId = body.stringOrNull("id") ?: body.stringOrNull("session_id")
    val forkId = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: newApiSessionId(nowEpoch)
    // Asal fork sirf khaali + control-char check karta hai (create
    // wali path/length jaanch yaha nahi — waisa hi rakha hai).
    if (forkId.isEmpty() || forkId.any { it == '\r' || it == '\n' || it == '\u0000' }) {
        throw SessionsError(HttpStatusCode.BadRequest, "Invalid session ID")
    }
    if (db.getSession(forkId) != null) {
        throw SessionsError(HttpStatusCode.Conflict, "Session already exists: $forkId")
    }
    // Child pehle, phir source khatm — fail hone par source bina
    // fork ke khatm na ho (asal CLI /branch semantics, #11030).
    val sourceMeta = metadataObject(source.metadataJson)
    val existingConfig = sourceMeta["model_config"] as? JsonObject ?: buildJsonObject { }
    val childConfig = buildJsonObject {
        for ((key, value) in existingConfig) put(key, value)
        put("_branched_from", sourceId)
    }
    val childMetadata = withMetadataFlags(
        source.metadataJson,
        mapOf("model_config" to childConfig)
    )
    val child = source.copy(
        id = forkId,
        title = null,
        parentSessionId = sourceId,
        startedAt = nowEpoch,
        endedAt = null,
        endReason = null,
        metadataJson = childMetadata
    )
    db.insertSession(child)
    SessionManager(db).endSession(sourceId, "branched")
    for (message in db.getMessages(sourceId)) {
        db.insertMessage(message.copy(id = 0, sessionId = forkId))
    }
    val title = body.stringOrNull("title")?.let { sanitizeSessionTitle(it) }
        ?: "${source.title ?: "fork"} fork"
    db.updateTitle(forkId, title)
    val fork = db.getSession(forkId) ?: child.copy(title = title)
    val resultBody = buildJsonObject {
        put("object", "hermes.session")
        put("session", sessionToJson(fork, null))
    }
    return SessionsResult(HttpStatusCode.Created, resultBody)
}

// ---------------------------------------------------------------------------
// HTTP parat — Ktor route se bulao
// ---------------------------------------------------------------------------

/** `/api/sessions` ka handler — SessionDB na ho toh har call 503 deta hai. */
class SessionsHandler(private val sessionDao: SessionDao?) {

    private suspend fun respondSafely(call: ApplicationCall, block: suspend () -> SessionsResult) {
        try {
            val result = block()
            call.respond(result.status, result.body)
        } catch (e: SessionsError) {
            call.respond(
                e.status,
                ErrorResponse(ErrorBody(e.message ?: "invalid request", "invalid_request_error"))
            )
        }
    }

    private suspend fun readBody(call: ApplicationCall): JsonObject {
        val text = call.receiveText()
        val parsed = runCatching { sessionsJson.parseToJsonElement(text) }.getOrNull()
        if (parsed == null) {
            throw SessionsError(HttpStatusCode.BadRequest, "Invalid JSON in request body")
        }
        if (parsed !is JsonObject) {
            throw SessionsError(HttpStatusCode.BadRequest, "Request body must be a JSON object")
        }
        return parsed
    }

    /** GET /api/sessions */
    suspend fun handleList(call: ApplicationCall) = respondSafely(call) {
        val query = call.request.queryParameters
        val titleFilter = query["title"]?.trim()?.takeIf { it.isNotEmpty() }
        listSessions(
            dao = sessionDao,
            limit = parseNonnegativeInt(query["limit"], DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT),
            offset = parseNonnegativeInt(query["offset"], 0, MAX_LIST_OFFSET),
            source = query["source"]?.trim()?.takeIf { it.isNotEmpty() },
            includeChildren = coerceRequestBool(query["include_children"], false),
            titleFilter = titleFilter,
            includeHidden = titleFilter != null && coerceRequestBool(query["include_hidden"], false)
        )
    }

    /** POST /api/sessions */
    suspend fun handleCreate(call: ApplicationCall) = respondSafely(call) {
        createSession(sessionDao, readBody(call))
    }

    /** GET /api/sessions/{session_id} */
    suspend fun handleGet(call: ApplicationCall) = respondSafely(call) {
        getSessionJson(sessionDao, call.parameters["session_id"].orEmpty())
    }

    /** PATCH /api/sessions/{session_id} */
    suspend fun handlePatch(call: ApplicationCall) = respondSafely(call) {
        patchSession(sessionDao, call.parameters["session_id"].orEmpty(), readBody(call))
    }

    /** DELETE /api/sessions/{session_id} */
    suspend fun handleDelete(call: ApplicationCall) = respondSafely(call) {
        deleteSession(sessionDao, call.parameters["session_id"].orEmpty())
    }

    /** GET /api/sessions/{session_id}/messages */
    suspend fun handleMessages(call: ApplicationCall) = respondSafely(call) {
        val query = call.request.queryParameters
        sessionMessages(
            dao = sessionDao,
            sessionId = call.parameters["session_id"].orEmpty(),
            rawLimit = query["limit"],
            rawOffset = query["offset"],
            order = query["order"],
            includeCompacted = coerceRequestBool(query["include_compacted"], false)
        )
    }

    /** POST /api/sessions/{session_id}/fork */
    suspend fun handleFork(call: ApplicationCall) = respondSafely(call) {
        forkSession(sessionDao, call.parameters["session_id"].orEmpty(), readBody(call))
    }
}
