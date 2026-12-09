package com.hermes.agent.tools

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Yuanbao tools — PARITY_LIST §6a (kul 5 tools).
 *
 * Asal roop: `tools/yuanbao_tools.py` — `yb_query_group_info`,
 * `yb_query_group_members`, `yb_send_dm`, `yb_search_sticker`,
 * `yb_send_sticker` (toolset `hermes-yuanbao`).
 *
 * Android roop ke niyam (pakka):
 * - **Adapter seam** — asal tools `gateway.platforms.yuanbao.YuanbaoAdapter`
 *   singleton par tikte hain (WebSocket + protobuf transport — woh §9
 *   messaging adapter ka kaam hai, yaha nahi). Android roop me wahi
 *   seam `YuanbaoAdapter` interface hai; transport aane par §9 adapter
 *   use `YuanbaoAdapterHolder` me set karega. Adapter na ho toh har
 *   tool asal jaisi galti deta hai ("Yuanbao adapter is not connected").
 * - **Session env seam** — asal `_session_env` gateway session context
 *   (`HERMES_SESSION_CHAT_ID` / `HERMES_SESSION_PLATFORM`) padhta hai;
 *   Android roop me `YuanbaoSessionEnvStore` hai (future §9 adapter
 *   session aate hi bharega; abhi khaali = koi active Yuanbao session
 *   nahi, isliye `send_sticker` bina `chat_id` ke asal galti deta hai).
 * - **Natije ka aakaar asal jaisa** — asal `tool_result(dict)` seedha
 *   dict JSON lautata hai (koi `success` wrapper nahi); kamyabi wale
 *   dicts me `success: true` pehle hota hai, galti wale `_YbError`
 *   payload `{"success": false, "error": ...}` hote hain (candidates
 *   samet). Key order asal dict order jaisa hi rakha gaya hai.
 * - **Sticker catalogue** — `YuanbaoStickers.kt` (asal
 *   `yuanbao_sticker.py` ka poora port: 60 stickers + fuzzy search).
 * - **MEDIA tags** — `send_dm` ka `extract_media` + path validation
 *   `YuanbaoMediaTags.kt` me hai (asal `gateway/platforms/base.py`).
 * - **`isAvailable()`** — asal `_check_yuanbao`: Yuanbao gateway
 *   session ho ya adapter judaa ho, tabhi tool dikhta hai.
 * - **Jaani hui kami:** `send_dm` me `[[as_document]]` sirf strip
 *   hota hai (asal me bhi dispatch site par detect hota hai, yaha
 *   document/image ka faisla sirf extension se hota hai); `send_dm`
 *   ka text asal `DM_MAX_CHARS` cap adapter ke andar lagta hai (is
 *   file me nahi — §9 adapter ki zimmedari).
 */

/** Asal `SendResult` (gateway/platforms/base.py) ka chhota roop. */
data class YuanbaoSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null
)

/**
 * Yuanbao gateway adapter ka seam — asal `YuanbaoAdapter` ke woh
 * methods jo tools istemal karte hain. Transport (§9) inhe implement
 * karega (WebSocket + protobuf); tools ko transport ki parwah nahi.
 */
interface YuanbaoAdapter {
    /** Asal `query_group_info` — fail par null. */
    suspend fun queryGroupInfo(groupCode: String): Map<String, Any?>?

    /** Asal `get_group_member_list` — fail par null; `members` list deta hai. */
    suspend fun getGroupMemberList(groupCode: String, offset: Int = 0, limit: Int = 200): Map<String, Any?>?

    /** Asal `send_sticker` — sticker_name ya face_index se TIMFaceElem bhejta hai. */
    suspend fun sendSticker(
        chatId: String,
        stickerName: String?,
        faceIndex: Int?,
        replyTo: String?
    ): YuanbaoSendResult

    /** Asal `send_dm` — C2C DM (text cap adapter ke andar). */
    suspend fun sendDm(userId: String, text: String, groupCode: String = ""): YuanbaoSendResult

    /** Asal `send_image_file` — local image file bhejta hai. */
    suspend fun sendImageFile(chatId: String, imagePath: String, groupCode: String = ""): YuanbaoSendResult

    /** Asal `send_document` — local file document ki tarah bhejta hai. */
    suspend fun sendDocument(chatId: String, filePath: String, groupCode: String = ""): YuanbaoSendResult
}

/** Active Yuanbao adapter ka holder — asal `YuanbaoAdapter.get_active()` ka Android roop. */
class YuanbaoAdapterHolder {
    @Volatile
    var adapter: YuanbaoAdapter? = null

    fun getActive(): YuanbaoAdapter? = adapter
}

/** Gateway session env ka seam — asal `gateway.session_context.get_session_env`. */
fun interface YuanbaoSessionEnv {
    fun get(name: String): String
}

/** Session env ka chhota store — §9 adapter session aate hi `set` karega. */
class YuanbaoSessionEnvStore : YuanbaoSessionEnv {
    private val env = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun get(name: String): String = env[name] ?: ""

    fun set(name: String, value: String) {
        if (value.isEmpty()) env.remove(name) else env[name] = value
    }

    fun clear() = env.clear()
}

const val YUANBAO_MENTION_HINT: String =
    "To @mention a user, you MUST use the format: space + @ + nickname + space (e.g. \" @Alice \")."

private val YUANBAO_USER_TYPE_LABEL: Map<Int, String> = mapOf(
    0 to "unknown", 1 to "user", 2 to "yuanbao_ai", 3 to "bot"
)

/** Asal `_YbError` payload — `{"success": false, "error": msg, **extra}`. */
internal fun yuanbaoError(message: String, extras: JsonObject? = null): String {
    val obj = buildJsonObject {
        put("success", false)
        put("error", message)
        extras?.forEach { (key, value) -> put(key, value) }
    }
    return Json.encodeToString(JsonObject.serializer(), obj)
}

/** Kamyabi wala dict — asal `tool_result({...})` jaisa seedha JSON (key order barkaraar). */
internal fun yuanbaoResult(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String {
    val obj = buildJsonObject {
        put("success", true)
        build()
    }
    return Json.encodeToString(JsonObject.serializer(), obj)
}

/** Asal `_nick` — nickname, warna nick_name, warna default. */
internal fun yuanbaoNick(member: Map<String, Any?>, default: String = ""): String {
    val nickname = member["nickname"] as? String
    if (!nickname.isNullOrEmpty()) return nickname
    val nickName = member["nick_name"] as? String
    if (!nickName.isNullOrEmpty()) return nickName
    return default
}

internal fun Any?.toYbJson(): kotlinx.serialization.json.JsonElement = when (this) {
    null -> JsonNull
    is String -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Map<*, *> -> buildJsonObject {
        for ((key, value) in this@toYbJson) put(key.toString(), value.toYbJson())
    }
    is List<*> -> buildJsonArray { for (item in this@toYbJson) add(item.toYbJson()) }
    else -> JsonPrimitive(this.toString())
}

internal fun Map<String, Any?>.stringOr(key: String, default: String = ""): String =
    (this[key] as? String) ?: default

internal fun Map<String, Any?>.intOr(key: String, default: Int = 0): Int =
    (this[key] as? Number)?.toInt() ?: default

/** Python `repr(str)` ka chhota roop — "Sticker not found: {raw!r}" ke liye. */
internal fun pythonRepr(value: String): String {
    if ('\'' !in value) return "'$value'"
    if ('"' !in value) return "\"$value\""
    return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
}

/** Saare tools ka sajha base — adapter + session env + media validation seams. */
abstract class YuanbaoToolBase(
    protected val holder: YuanbaoAdapterHolder,
    protected val sessionEnv: YuanbaoSessionEnv
) : ToolHandler {
    override val toolsets: Set<String> = setOf(Toolsets.YUANBAO)

    /** Asal `_check_yuanbao` — Yuanbao session ho ya adapter judaa ho. */
    override fun isAvailable(): Boolean =
        sessionEnv.get("HERMES_SESSION_PLATFORM") == "yuanbao" || holder.getActive() != null

    protected fun adapterOrError(): YuanbaoAdapter? = holder.getActive()

    /** Asal `_yb_tool` decorator — `_YbError` → payload, baaki exception → error envelope. */
    protected suspend fun runYb(block: suspend () -> String): String = try {
        block()
    } catch (e: YuanbaoToolError) {
        yuanbaoError(e.message ?: "Yuanbao tool failed", e.extras)
    } catch (e: Exception) {
        yuanbaoError(e.message ?: e::class.simpleName ?: "Yuanbao tool failed")
    }
}

/** Asal `_YbError` — tool-level failure, payload ke saath. */
class YuanbaoToolError(message: String, val extras: JsonObject? = null) : Exception(message)

/** Asal `_members` — adapter se member list; null par galti. */
internal suspend fun YuanbaoAdapter.yuanbaoMembers(groupCode: String): List<Map<String, Any?>> {
    val raw = getGroupMemberList(groupCode)
        ?: throw YuanbaoToolError("get_group_member_list returned None")
    val members = raw["members"] as? List<*>
        ?: throw YuanbaoToolError("get_group_member_list returned None")
    @Suppress("UNCHECKED_CAST")
    return members.filterIsInstance<Map<String, Any?>>()
}

/**
 * Asal `_resolve_dm_recipient` — naam se (user_id, nickname); >1 partial
 * match par candidates ke saath galti (guess nahi).
 */
internal suspend fun YuanbaoAdapter.resolveDmRecipient(
    groupCode: String,
    name: String
): Pair<String, String> {
    if (groupCode.isEmpty()) throw YuanbaoToolError("group_code is required when user_id is not provided")
    if (name.isEmpty()) throw YuanbaoToolError("name is required when user_id is not provided")
    val filt = name.trim().lowercase()
    val matched = yuanbaoMembers(groupCode).filter { member ->
        val nick = yuanbaoNick(member)
        filt in nick.lowercase()
    }
    if (matched.isEmpty()) {
        throw YuanbaoToolError("No member matching \"$name\" found in group $groupCode.")
    }
    if (matched.size > 1) {
        val candidates = buildJsonArray {
            for (member in matched) {
                add(buildJsonObject {
                    put("user_id", member.stringOr("user_id"))
                    put("nickname", yuanbaoNick(member))
                })
            }
        }
        throw YuanbaoToolError(
            "Multiple members match \"$name\". Please specify which one.",
            buildJsonObject { put("candidates", candidates) }
        )
    }
    val member = matched[0]
    return member.stringOr("user_id") to yuanbaoNick(member, name)
}

/** `yb_query_group_info` — asal schema akshar-ba-akshar. */
class YbQueryGroupInfoTool(holder: YuanbaoAdapterHolder, sessionEnv: YuanbaoSessionEnv) :
    YuanbaoToolBase(holder, sessionEnv) {
    override val name: String = "yb_query_group_info"
    override val description: String =
        "Query basic info about a group (called '派/Pai' in the app), " +
            "including group name, owner, and member count."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "group_code": {"type": "string", "description": "The unique group identifier (group_code)."}
          },
          "required": ["group_code"]
        }
    """.trimIndent()

    override suspend fun execute(argsJson: String): String = runYb {
        val args = ToolJson.parseArgs(argsJson)
        val groupCode = (with(ToolJson) { args.string("group_code") } ?: "")
        if (groupCode.isEmpty()) throw YuanbaoToolError("group_code is required")
        val adapter = adapterOrError() ?: throw YuanbaoToolError("Yuanbao adapter is not connected")
        val gi = adapter.queryGroupInfo(groupCode)
            ?: throw YuanbaoToolError("query_group_info returned None")
        yuanbaoResult {
            put("group_code", groupCode)
            put("group_name", gi.stringOr("group_name"))
            put("member_count", gi.intOr("member_count"))
            put("owner", buildJsonObject {
                put("user_id", gi.stringOr("owner_id"))
                put("nickname", gi.stringOr("owner_nickname"))
            })
            put("note", "The group is called \"派 (Pai)\" in the app.")
        }
    }
}

/** `yb_query_group_members` — asal schema akshar-ba-akshar. */
class YbQueryGroupMembersTool(holder: YuanbaoAdapterHolder, sessionEnv: YuanbaoSessionEnv) :
    YuanbaoToolBase(holder, sessionEnv) {
    override val name: String = "yb_query_group_members"
    override val description: String =
        "Query members of a group (called '派/Pai' in the app). " +
            "Use this tool when you need to @mention someone, find a user by name, " +
            "list bots (including Yuanbao AI), or list all members. " +
            "IMPORTANT: You MUST call this tool before @mentioning any user, " +
            "because you need the exact nickname to construct the @mention format."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "group_code": {"type": "string", "description": "The unique group identifier (group_code)."},
            "action": {
              "type": "string",
              "enum": ["find", "list_bots", "list_all"],
              "description": "find — search a user by name (use when you need to @mention or look up someone); list_bots — list bots and Yuanbao AI assistants; list_all — list all members."
            },
            "name": {"type": "string", "description": "User name to search (partial match, case-insensitive). Required for 'find'. Use the name the user mentioned in the conversation."},
            "mention": {"type": "boolean", "description": "Set to true when you need to @mention/at someone in your reply. The response will include the exact @mention format to use."}
          },
          "required": ["group_code", "action"]
        }
    """.trimIndent()

    override suspend fun execute(argsJson: String): String = runYb {
        val args = ToolJson.parseArgs(argsJson)
        val groupCode = (with(ToolJson) { args.string("group_code") } ?: "")
        val name = (with(ToolJson) { args.string("name") } ?: "")
        val action = (with(ToolJson) { args.string("action") } ?: "list_all")
        if (groupCode.isEmpty()) throw YuanbaoToolError("group_code is required")
        val adapter = adapterOrError() ?: throw YuanbaoToolError("Yuanbao adapter is not connected")
        val allMembers = adapter.yuanbaoMembers(groupCode).map { member ->
            val userType = member["user_type"] ?: member["role"] ?: 0
            val role = if (userType is Int) YUANBAO_USER_TYPE_LABEL[userType] ?: "unknown" else "unknown"
            buildJsonObject {
                put("user_id", member.stringOr("user_id"))
                put("nickname", yuanbaoNick(member))
                put("role", role)
            }
        }
        if (allMembers.isEmpty()) throw YuanbaoToolError("No members found in this group.")
        val hint = if (with(ToolJson) { args.bool("mention") }) {
            buildJsonObject { put("mention_hint", YUANBAO_MENTION_HINT) }
        } else {
            null
        }
        fun listing(ok: Boolean, msg: String, members: JsonArray): String {
            val obj = buildJsonObject {
                put("success", ok)
                put("msg", msg)
                put("members", members)
                hint?.forEach { (key, value) -> put(key, value) }
            }
            return Json.encodeToString(JsonObject.serializer(), obj)
        }
        if (action == "list_bots") {
            val bots = allMembers.filter { member ->
                val role = member["role"]?.jsonPrimitive?.contentOrNull
                role == "yuanbao_ai" || role == "bot"
            }
            if (bots.isEmpty()) throw YuanbaoToolError("No bots found in this group.")
            return@runYb listing(
                true, "Found ${bots.size} bot(s).",
                buildJsonArray { for (bot in bots) add(bot) }
            )
        }
        if (action == "find" && name.isNotEmpty()) {
            val filt = name.trim().lowercase()
            val matched = allMembers.filter { member ->
                val nick = member["nickname"]?.jsonPrimitive?.contentOrNull ?: ""
                filt in nick.lowercase()
            }
            if (matched.isNotEmpty()) {
                return@runYb listing(
                    true, "Found ${matched.size} member(s) matching \"$name\".",
                    buildJsonArray { for (member in matched) add(member) }
                )
            }
            return@runYb listing(
                false, "No match for \"$name\". All members listed below.",
                buildJsonArray { for (member in allMembers) add(member) }
            )
        }
        return@runYb listing(
            true, "Found ${allMembers.size} member(s).",
            buildJsonArray { for (member in allMembers) add(member) }
        )
    }
}

/** `yb_search_sticker` — asal schema akshar-ba-akshar. */
class YbSearchStickerTool(holder: YuanbaoAdapterHolder, sessionEnv: YuanbaoSessionEnv) :
    YuanbaoToolBase(holder, sessionEnv) {
    override val name: String = "yb_search_sticker"
    override val description: String =
        "Search the built-in Yuanbao sticker (TIM face / 表情包) catalogue by keyword. " +
            "Returns the top matching candidates with sticker_id, name, and description. " +
            "Use this BEFORE yb_send_sticker to discover the right sticker_id. " +
            "Sticker = 贴纸 = TIM face — NOT a message reaction. " +
            "Prefer sending a sticker over bare Unicode emoji when reacting/expressing emotion."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "query": {"type": "string", "description": "Search keyword (Chinese or English, e.g. '666', '比心', 'cool', '吃瓜'). Empty string returns the first N stickers."},
            "limit": {"type": "integer", "description": "Max number of candidates to return (default 10, max 50)."}
          },
          "required": []
        }
    """.trimIndent()

    override suspend fun execute(argsJson: String): String = runYb {
        val args = ToolJson.parseArgs(argsJson)
        val query = (with(ToolJson) { args.string("query") } ?: "")
        val limitRaw = with(ToolJson) { args.int("limit") }
        val safeLimit = try {
            val limit = limitRaw ?: 10
            maxOf(1, minOf(50, limit))
        } catch (e: Exception) {
            10
        }
        val matches = searchYuanbaoStickers(query, limit = safeLimit)
        yuanbaoResult {
            put("query", query)
            put("count", matches.size)
            put("results", buildJsonArray {
                for (sticker in matches) {
                    add(buildJsonObject {
                        put("sticker_id", sticker.stickerId)
                        put("name", sticker.name)
                        put("description", sticker.description)
                        put("package_id", sticker.packageId)
                    })
                }
            })
        }
    }
}

/** `yb_send_sticker` — asal schema akshar-ba-akshar. */
class YbSendStickerTool(holder: YuanbaoAdapterHolder, sessionEnv: YuanbaoSessionEnv) :
    YuanbaoToolBase(holder, sessionEnv) {
    override val name: String = "yb_send_sticker"
    override val description: String =
        "Send a built-in sticker (TIMFaceElem / 贴纸表情) to the current Yuanbao chat. " +
            "Call yb_search_sticker first if you don't know the sticker_id/name. " +
            "Sticker = 贴纸 = TIM face — NOT a message reaction. " +
            "CRITICAL: Whenever the user asks you to send a sticker / 贴纸 / 表情包, you MUST " +
            "use this tool. DO NOT draw a PNG via execute_code / Pillow / matplotlib and " +
            "then call send_image_file — that produces a fake 'sticker' image instead of a " +
            "real TIM face and is the WRONG path. If no suitable sticker_id is known, call " +
            "yb_search_sticker first. When the recent thread shows users sending stickers, " +
            "prefer matching that tone by replying with a sticker instead of (or in " +
            "addition to) text."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "sticker": {"type": "string", "description": "Sticker name (e.g. '六六六', '比心', 'ok') or numeric sticker_id (e.g. '278'). Empty string sends a random built-in sticker."},
            "chat_id": {"type": "string", "description": "Target chat. Defaults to the current session. Format: 'direct:{account_id}', 'group:{group_code}', or bare account_id."},
            "reply_to": {"type": "string", "description": "Optional ref_msg_id to quote-reply (group chat only)."}
          },
          "required": []
        }
    """.trimIndent()

    override suspend fun execute(argsJson: String): String = runYb {
        val args = ToolJson.parseArgs(argsJson)
        val target = (with(ToolJson) { args.string("chat_id") } ?: "").trim()
            .ifEmpty { sessionEnv.get("HERMES_SESSION_CHAT_ID") }
        if (target.isEmpty()) {
            throw YuanbaoToolError("chat_id is required (no active yuanbao session detected)")
        }
        val adapter = adapterOrError() ?: throw YuanbaoToolError("Yuanbao adapter is not connected")
        val raw = (with(ToolJson) { args.string("sticker") } ?: "").trim()
        val stickerObj = if (raw.isEmpty()) {
            getRandomYuanbaoSticker()
        } else {
            val byId = if (raw.all { it.isDigit() }) getYuanbaoStickerById(raw) else null
            byId ?: getYuanbaoStickerByName(raw)
        } ?: throw YuanbaoToolError(
            "Sticker not found: ${pythonRepr(raw)}. Use search_sticker first to discover available stickers."
        )
        val replyTo = (with(ToolJson) { args.string("reply_to") } ?: "").ifEmpty { null }
        val result = adapter.sendSticker(
            chatId = target, stickerName = stickerObj.name, faceIndex = null, replyTo = replyTo
        )
        if (!result.success) {
            throw YuanbaoToolError(result.error ?: "send_sticker failed")
        }
        yuanbaoResult {
            put("chat_id", target)
            put("sticker", buildJsonObject {
                put("sticker_id", stickerObj.stickerId)
                put("name", stickerObj.name)
            })
            put("message_id", result.messageId?.let { JsonPrimitive(it) } ?: JsonNull)
            put(
                "note",
                "Sticker delivered to the chat. If you have additional text to say, reply now; " +
                    "otherwise end your turn without generating text."
            )
        }
    }
}

/** `yb_send_dm` — asal schema akshar-ba-akshar. */
class YbSendDmTool(
    holder: YuanbaoAdapterHolder,
    sessionEnv: YuanbaoSessionEnv,
    private val mediaValidate: (String) -> String? = { validateMediaDeliveryPath(it) }
) : YuanbaoToolBase(holder, sessionEnv) {
    override val name: String = "yb_send_dm"
    override val description: String =
        "Send a private/direct message (DM) to a user in a group, with optional media files. " +
            "This tool automatically looks up the user by name in the group member list " +
            "and sends the message. Use this when someone asks to privately message / 私信 / DM a user. " +
            "Supports text, images, and file attachments. " +
            "You can also provide user_id directly if already known."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "group_code": {"type": "string", "description": "The group where the target user belongs. Extract from chat_id: 'group:328306697' → '328306697'. Required when user_id is not provided."},
            "name": {"type": "string", "description": "Target user's display name (partial match, case-insensitive). Required when user_id is not provided."},
            "message": {"type": "string", "description": "The message text to send as a DM. Can be empty if only sending media."},
            "user_id": {"type": "string", "description": "Target user's account ID. If provided, skips the member lookup. Usually obtained from a previous yb_query_group_members call."},
            "media_files": {
              "type": "array",
              "description": "Optional list of media files to send along with the DM. Images (.jpg/.png/.gif/.webp/.bmp) are sent as image messages; other files are sent as document attachments.",
              "items": {
                "type": "object",
                "properties": {
                  "path": {"type": "string", "description": "Absolute local file path of the media to send."},
                  "is_voice": {"type": "boolean", "description": "Whether this file is a voice message (default false)."}
                },
                "required": ["path"]
              }
            }
          },
          "required": []
        }
    """.trimIndent()

    override suspend fun execute(argsJson: String): String = runYb {
        val args = ToolJson.parseArgs(argsJson)
        var groupCode = (with(ToolJson) { args.string("group_code") } ?: "")
        if (groupCode.isEmpty()) {
            val chatId = sessionEnv.get("HERMES_SESSION_CHAT_ID")
            if (chatId.startsWith("group:")) groupCode = chatId.substringAfter(":")
        }
        val mediaFiles = mutableListOf<Pair<String, Boolean>>()
        val mediaArg = args["media_files"]?.jsonArray
        if (mediaArg != null) {
            for (item in mediaArg) {
                when {
                    item is JsonObject -> {
                        val path = item["path"]?.jsonPrimitive?.contentOrNull ?: ""
                        val isVoice = item["is_voice"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                        mediaFiles.add(path to isVoice)
                    }
                    item is JsonArray && item.size >= 2 -> {
                        val path = item[0].jsonPrimitive.contentOrNull ?: ""
                        val isVoice = item[1].jsonPrimitive.contentOrNull?.toBooleanStrictOrNull() ?: false
                        mediaFiles.add(path to isVoice)
                    }
                }
            }
        }
        val messageArg = (with(ToolJson) { args.string("message") } ?: "")
        val (embeddedMedia, message) = extractMediaTags(messageArg, validate = mediaValidate)
        val allMedia = filterMediaDeliveryPaths(mediaFiles + embeddedMedia, validate = mediaValidate)
        if (message.isEmpty() && allMedia.isEmpty()) {
            throw YuanbaoToolError("message or media_files is required")
        }
        val adapter = adapterOrError() ?: throw YuanbaoToolError("Yuanbao adapter is not connected")
        val name = (with(ToolJson) { args.string("name") } ?: "")
        val userIdArg = (with(ToolJson) { args.string("user_id") } ?: "").trim()
        val (resolvedUserId, resolvedNickname) = if (userIdArg.isNotEmpty()) {
            userIdArg to name.trim()
        } else {
            adapter.resolveDmRecipient(groupCode, name)
        }
        if (resolvedUserId.isEmpty()) throw YuanbaoToolError("Could not resolve user_id")
        val chatId = "direct:$resolvedUserId"
        var lastResult: YuanbaoSendResult? = null
        val errors = mutableListOf<String>()
        if (message.isNotEmpty() && message.trim().isNotEmpty()) {
            lastResult = adapter.sendDm(resolvedUserId, message, groupCode)
            if (!lastResult.success) errors.add(lastResult.error ?: "text send failed")
        }
        for ((mediaPath, _) in allMedia) {
            val ext = File(mediaPath).extension.lowercase().let { if (it.isEmpty()) "" else ".$it" }
            lastResult = if (ext in YUANBAO_IMAGE_EXTS) {
                adapter.sendImageFile(chatId, mediaPath, groupCode)
            } else {
                adapter.sendDocument(chatId, mediaPath, groupCode)
            }
            if (!lastResult.success) errors.add(lastResult.error ?: "media send failed")
        }
        val last = lastResult ?: throw YuanbaoToolError("No deliverable text or media remained")
        if (errors.isNotEmpty() && !last.success) {
            throw YuanbaoToolError(errors.joinToString("; "))
        }
        var note = "DM sent to \"$resolvedNickname\" successfully."
        if (errors.isNotEmpty()) note += " (partial failure: ${errors.joinToString("; ")})"
        yuanbaoResult {
            put("user_id", resolvedUserId)
            put("nickname", resolvedNickname)
            put("message_id", last.messageId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("note", note)
        }
    }
}

/** Paacho Yuanbao tools ek saath (HermesApp registration ke liye). */
object YuanbaoTools {
    fun all(
        holder: YuanbaoAdapterHolder,
        sessionEnv: YuanbaoSessionEnv,
        mediaValidate: (String) -> String? = { validateMediaDeliveryPath(it) }
    ): List<ToolHandler> = listOf(
        YbQueryGroupInfoTool(holder, sessionEnv),
        YbQueryGroupMembersTool(holder, sessionEnv),
        YbSendDmTool(holder, sessionEnv, mediaValidate),
        YbSearchStickerTool(holder, sessionEnv),
        YbSendStickerTool(holder, sessionEnv)
    )
}
