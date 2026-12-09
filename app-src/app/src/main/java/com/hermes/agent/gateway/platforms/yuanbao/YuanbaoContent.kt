package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.PlatformJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URL

// Inbound content — asal `gateway/platforms/yuanbao.py` ke
// `ExtractContentMiddleware`, `ForwardedRecordsParseMiddleware`,
// `ClassifyMessageTypeMiddleware`, `QuoteContextMiddleware`,
// `OwnerCommandMiddleware`, `GroupAtGuardMiddleware` (mention hissa),
// `PatchAnchorsMiddleware` aur `MessageSender.truncate_message` /
// `strip_cron_wrapper` ka port.
//
// MsgBody JSON roop: [{"msg_type": "...", "msg_content": {...}}] —
// proto decode ke baad `YuanbaoMsgBodyElement` me bhi yahi shape hai.

/** Cron wrapper markers — asal `CRON_WRAPPER_*` (cron/scheduler_delivery.py se milte hain). */
const val YUANBAO_CRON_WRAPPER_HEADER_PREFIX = "Cronjob Response: "
const val YUANBAO_CRON_WRAPPER_DIVIDER = "\n-------------\n\n"
const val YUANBAO_CRON_WRAPPER_FOOTER_PREFIX = "\n\nTo stop or manage this job, send me a new message (e.g. \"stop reminder '"

/** Transcript anchors — asal `_YB_RES_REF_RE` / `_YB_LOCAL_MEDIA_RE`. */
val YUANBAO_RES_REF_REGEX = Regex("\\[(image|voice|video|file(?::[^|\\]]*)?)\\|ybres:([A-Za-z0-9_\\-]+)\\]")
val YUANBAO_LOCAL_MEDIA_REGEX = Regex("\\[(\\w+):[^\\]]*?(/[^\\]]+?)\\s*\\]")

/** Model context me daale jaane wale kinds — asal `_RESOLVABLE_MEDIA_KINDS`. */
val YUANBAO_RESOLVABLE_MEDIA_KINDS = setOf("image", "file", "video")

/** Page indicators `(1/3)` — asal `_INDICATOR_RE`. */
val YUANBAO_PAGE_INDICATOR_REGEX = Regex("\\s*\\(\\d+/\\d+\\)$")

/** Text elem type — asal `_TEXT_ELEM_TYPE`. */
const val YUANBAO_TEXT_ELEM_TYPE = "TIMTextElem"

/** Skippable placeholders — asal `PlaceholderFilterMiddleware.SKIPPABLE_PLACEHOLDERS`. */
val YUANBAO_SKIPPABLE_PLACEHOLDERS = setOf(
    "[image]", "[图片]", "[file]", "[文件]", "[video]", "[视频]", "[voice]", "[语音]"
)

/** Owner slash commands (group me, sirf bot owner) — asal `OwnerCommandMiddleware.ALLOWLIST`. */
val YUANBAO_OWNER_COMMAND_ALLOWLIST = setOf(
    "/new", "/reset", "/retry", "/undo", "/stop", "/approve", "/deny", "/bg", "/btw", "/queue", "/q"
)

/** Recall callback commands — asal `RecallGuardMiddleware._RECALL_COMMANDS`. */
val YUANBAO_RECALL_COMMANDS = setOf(
    "Group.CallbackAfterRecallMsg", "C2C.CallbackAfterMsgWithDraw"
)

/** Redacted recall text — asal `RecallGuardMiddleware._REDACTED`. */
const val YUANBAO_RECALL_REDACTED_TEXT =
    "[This message was recalled/withdrawn by the sender; original content removed]"

/** Slow-response notice — asal `slow_response_message()` (locales/zh.yaml + en.yaml). */
const val YUANBAO_SLOW_RESPONSE_NOTICE_ZH = "任务有点复杂，正在努力处理中，请耐心等待..."
const val YUANBAO_SLOW_RESPONSE_NOTICE_EN = "This task is a bit involved — still working on it, please hang on..."

/** Owner-command denial — asal `t("platform.yuanbao.owner_command_denied")` (locales/zh.yaml). */
fun yuanbaoOwnerCommandDeniedText(command: String): String =
    "⚠️ $command 仅在私聊模式下对创建者可用"

/** Truncated suffix — asal `t("platform.shared.truncated_suffix")`. */
const val YUANBAO_TRUNCATED_SUFFIX = "\n...(truncated)"

/** Media ref — asal `_media_ref` (kind + url, name sirf non-empty ho toh). */
data class YuanbaoMediaRef(val kind: String, val url: String, val name: String = "")

/** ybres anchor — (rid, kind, filename). */
data class YuanbaoYbresRef(val rid: String, val kind: String, val filename: String)

/** `msg_body` ko JSON roop se element list me badlo — asal `convert_json_msg_body`. */
fun yuanbaoConvertJsonMsgBody(rawBody: JsonArray?): List<YuanbaoMsgBodyElement> {
    val out = mutableListOf<YuanbaoMsgBodyElement>()
    for (item in rawBody ?: JsonArray(emptyList())) {
        val obj = item as? JsonObject ?: continue
        val msgType = obj["msg_type"]?.jsonPrimitive?.contentOrNull
            ?: obj["MsgType"]?.jsonPrimitive?.contentOrNull ?: ""
        val rawContent = obj["msg_content"] ?: obj["MsgContent"] ?: continue
        val content = when (rawContent) {
            is JsonObject -> yuanbaoMsgContentFromJson(rawContent)
            is JsonPrimitive -> {
                val text = rawContent.contentOrNull ?: ""
                try {
                    yuanbaoMsgContentFromJson(PlatformJson.parseToJsonElement(text) as JsonObject)
                } catch (e: Exception) {
                    YuanbaoMsgContent(text = text)
                }
            }
            else -> YuanbaoMsgContent()
        }
        out.add(YuanbaoMsgBodyElement(msgType, content))
    }
    return out
}

/** JsonObject se MsgContent — JSON push (PascalCase/snake_case) ke liye. */
fun yuanbaoMsgContentFromJson(obj: JsonObject): YuanbaoMsgContent {
    fun str(vararg keys: String): String {
        for (k in keys) {
            val v = obj[k]?.jsonPrimitive?.contentOrNull
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }
    fun num(vararg keys: String): Long {
        for (k in keys) {
            val v = obj[k]?.jsonPrimitive?.longOrNull
            if (v != null) return v
        }
        return 0L
    }
    val imgs = (obj["image_info_array"] as? JsonArray)?.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        YuanbaoImageInfo(
            type = o["type"]?.jsonPrimitive?.intOrNull ?: 0,
            size = o["size"]?.jsonPrimitive?.longOrNull ?: 0L,
            width = o["width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = o["height"]?.jsonPrimitive?.intOrNull ?: 0,
            url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
    } ?: emptyList()
    val extMap = (obj["ext_map"] as? JsonObject)?.entries?.associate { (k, v) ->
        k to (v.jsonPrimitive.contentOrNull.orEmpty())
    } ?: emptyMap()
    return YuanbaoMsgContent(
        text = str("text"),
        uuid = str("uuid"),
        imageFormat = num("image_format").toInt(),
        data = str("data"),
        desc = str("desc"),
        ext = str("ext"),
        sound = str("sound"),
        imageInfoArray = imgs,
        index = num("index"),
        url = str("url"),
        fileSize = num("file_size"),
        fileName = str("file_name", "fileName", "filename"),
        extMap = extMap
    )
}

/** MsgContent ko JSON roop me badlo (proto encode ke bahar debug/send ke liye). */
fun yuanbaoMsgContentToJson(content: YuanbaoMsgContent): JsonObject = buildJsonObject {
    if (content.text.isNotEmpty()) put("text", content.text)
    if (content.uuid.isNotEmpty()) put("uuid", content.uuid)
    if (content.imageFormat != 0) put("image_format", content.imageFormat)
    if (content.data.isNotEmpty()) put("data", content.data)
    if (content.desc.isNotEmpty()) put("desc", content.desc)
    if (content.ext.isNotEmpty()) put("ext", content.ext)
    if (content.sound.isNotEmpty()) put("sound", content.sound)
    if (content.imageInfoArray.isNotEmpty()) {
        put("image_info_array", kotlinx.serialization.json.buildJsonArray {
            for (img in content.imageInfoArray) {
                add(buildJsonObject {
                    put("type", img.type)
                    put("size", img.size)
                    put("width", img.width)
                    put("height", img.height)
                    put("url", img.url)
                })
            }
        })
    }
    if (content.index != 0L) put("index", content.index)
    if (content.url.isNotEmpty()) put("url", content.url)
    if (content.fileSize != 0L) put("file_size", content.fileSize)
    if (content.fileName.isNotEmpty()) put("file_name", content.fileName)
    if (content.extMap.isNotEmpty()) {
        put("ext_map", buildJsonObject {
            for ((k, v) in content.extMap) put(k, v)
        })
    }
}

/** MsgBodyElement ko JSON roop me badlo. */
fun yuanbaoMsgBodyElementToJson(element: YuanbaoMsgBodyElement): JsonObject = buildJsonObject {
    put("msg_type", element.msgType)
    put("msg_content", yuanbaoMsgContentToJson(element.msgContent))
}

/**
 * JSON push → InboundPush jaisa roop — asal `DecodeMiddleware.parse_json_push`.
 * Callback format (callback_command/from_account/msg_body) aur legacy keys
 * (GroupId/MsgSeq/MsgKey/MsgBody) dono chalte hain. Naamumkin push par null.
 */
fun yuanbaoParseJsonPush(rawJson: JsonObject): YuanbaoInboundPush? {
    fun str(vararg keys: String): String {
        for (k in keys) {
            val v = rawJson[k]?.jsonPrimitive?.contentOrNull
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }
    fun num(vararg keys: String): Long {
        for (k in keys) {
            val v = rawJson[k]?.jsonPrimitive?.longOrNull
            if (v != null) return v
        }
        return 0L
    }
    val fromAccount = str("from_account", "From_Account")
    val groupCode = str("group_code", "GroupId", "group_id")
    val msgBody = yuanbaoConvertJsonMsgBody(
        (rawJson["msg_body"] as? JsonArray) ?: (rawJson["MsgBody"] as? JsonArray)
    )
    if (fromAccount.isEmpty() && msgBody.isEmpty() && str("callback_command").isEmpty()) return null
    val recallList = (rawJson["recall_msg_seq_list"] as? JsonArray)?.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        YuanbaoRecallEntry(
            msgSeq = o["msg_seq"]?.jsonPrimitive?.longOrNull ?: 0L,
            msgId = o["msg_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
    }
    val logExt = rawJson["log_ext"] as? JsonObject
    return YuanbaoInboundPush(
        callbackCommand = str("callback_command"),
        fromAccount = fromAccount,
        toAccount = str("to_account", "To_Account"),
        senderNickname = str("sender_nickname", "nick_name"),
        groupCode = groupCode,
        groupName = str("group_name"),
        msgSeq = num("msg_seq", "MsgSeq"),
        msgId = str("msg_id", "msg_key", "MsgKey"),
        msgBody = msgBody,
        cloudCustomData = str("cloud_custom_data", "CloudCustomData"),
        botOwnerId = str("bot_owner_id", "botOwnerId"),
        recallMsgSeqList = recallList,
        traceId = logExt?.get("trace_id")?.jsonPrimitive?.contentOrNull.orEmpty()
    )
}

/** JSON frame se sender key — asal `DecodeMiddleware.json_sender_fields`. */
fun yuanbaoJsonSenderFields(rawJson: JsonObject): Pair<String, String> {
    fun str(vararg keys: String): String {
        for (k in keys) {
            val v = rawJson[k]?.jsonPrimitive?.contentOrNull
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }
    return str("from_account", "From_Account") to str("group_code", "GroupId", "group_id")
}

/** Resource URL se resourceId nikalo — asal `_parse_resource_id`. */
fun yuanbaoParseResourceId(url: String): String {
    if (url.isEmpty()) return ""
    return try {
        val query = URL(url).query ?: return ""
        val params = query.split("&").mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq < 0) null else part.substring(0, eq) to part.substring(eq + 1)
        }.toMap()
        (params["resourceId"] ?: params["resourceid"] ?: "").let {
            java.net.URLDecoder.decode(it, "UTF-8").trim()
        }
    } catch (e: Exception) {
        ""
    }
}

/** Image URL chuno — asal `_pick_image_url` (medium image index 1, warna 0). */
fun yuanbaoPickImageUrl(content: YuanbaoMsgContent): String {
    val arr = content.imageInfoArray
    val info = when {
        arr.size > 1 -> arr[1]
        arr.isNotEmpty() -> arr[0]
        else -> null
    }
    return info?.url?.trim().orEmpty()
}

/** TIMCustomElem iterate karo — asal `_iter_custom_elems` (data JSON parse ho toh). */
fun yuanbaoIterCustomElems(msgBody: List<YuanbaoMsgBodyElement>): List<Pair<JsonObject, YuanbaoMsgContent>> {
    val out = mutableListOf<Pair<JsonObject, YuanbaoMsgContent>>()
    for (elem in msgBody) {
        if (elem.msgType != "TIMCustomElem") continue
        val dataStr = elem.msgContent.data
        if (dataStr.isEmpty()) continue
        try {
            val parsed = PlatformJson.parseToJsonElement(dataStr) as? JsonObject ?: continue
            out.add(parsed to elem.msgContent)
        } catch (e: Exception) {
            // parse nahi hua — chhodo (asal `contextlib.suppress` jaisa)
        }
    }
    return out
}

/** Share card (elem_type 1010) → bracket text — asal `_format_shared_link`. */
fun yuanbaoFormatSharedLink(custom: JsonObject): String {
    val title = custom["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val link = custom["link"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val lines = mutableListOf(if (link.isNotEmpty()) "[share_card: $title | $link]" else "[share_card: $title]")
    val preview = listOf(
        custom["card_content"]?.jsonPrimitive?.contentOrNull,
        custom["wechat_des"]?.jsonPrimitive?.contentOrNull
    ).firstOrNull { !it.isNullOrEmpty() }
    if (preview != null) {
        lines.add(
            if (preview.length > 1000) "Preview: ${preview.take(1000)}...(truncated)"
            else "Preview: $preview"
        )
    }
    if (link.isNotEmpty()) lines.add("[visit link for full content]")
    return lines.joinToString("\n")
}

/** Link-understanding card (elem_type 1007) → bracket text — asal `_format_link_understanding`. */
fun yuanbaoFormatLinkUnderstanding(custom: JsonObject): String? {
    val content = custom["content"]?.jsonPrimitive?.contentOrNull ?: return null
    val link = try {
        val parsed = PlatformJson.parseToJsonElement(content) as? JsonObject
        parsed?.get("link")?.jsonPrimitive?.contentOrNull
    } catch (e: Exception) {
        null
    }
    return if (!link.isNullOrEmpty()) "[link: $link | visit link for full content]" else null
}

/**
 * TIMCustomElem ka text — asal `_custom_elem_text`: 1002 mention, 1010
 * share card, 1007 link card, 1009 forwarded chat-record summary;
 * kharab JSON waisa ka waisa.
 */
fun yuanbaoCustomElemText(dataVal: String): String {
    if (dataVal.isEmpty()) return "[unsupported message type]"
    val custom = try {
        PlatformJson.parseToJsonElement(dataVal) as? JsonObject
    } catch (e: Exception) {
        return dataVal
    } ?: return "[unsupported message type]"
    val ctype = custom["elem_type"]?.jsonPrimitive?.longOrNull
    return when (ctype) {
        1002L -> custom["text"]?.jsonPrimitive?.contentOrNull ?: "[mention]"
        1009L -> custom["text"]?.jsonPrimitive?.contentOrNull ?: "[chat record]"
        1010L -> yuanbaoFormatSharedLink(custom)
        1007L -> yuanbaoFormatLinkUnderstanding(custom) ?: "[unsupported message type]"
        else -> "[unsupported message type]"
    }
}

/**
 * MsgBody se plain text — asal `ExtractContentMiddleware._extract_text`:
 * text elems waisi ki waisi; media `[kind|ybres:RID]` / `[kind]` (file:
 * `[file:{name}|ybres:RID]`); TIMFaceElem `[emoji: name]`; custom elems
 * elem_type se. Parts space se jude hote hain.
 */
fun yuanbaoExtractText(msgBody: List<YuanbaoMsgBodyElement>): String {
    val parts = mutableListOf<String>()
    for (elem in msgBody) {
        val content = elem.msgContent
        when (elem.msgType) {
            YUANBAO_TEXT_ELEM_TYPE -> if (content.text.isNotEmpty()) parts.add(content.text)
            "TIMImageElem", "TIMSoundElem", "TIMVideoFileElem" -> {
                val kind = when (elem.msgType) {
                    "TIMImageElem" -> "image"
                    "TIMSoundElem" -> "voice"
                    else -> "video"
                }
                val url = if (kind == "image") yuanbaoPickImageUrl(content) else content.url.trim()
                val rid = yuanbaoParseResourceId(url)
                parts.add(if (rid.isNotEmpty()) "[$kind|ybres:$rid]" else "[$kind]")
            }
            "TIMFileElem" -> {
                val filename = content.fileName
                val rid = yuanbaoParseResourceId(content.url.trim())
                when {
                    rid.isNotEmpty() && filename.isNotEmpty() -> parts.add("[file:$filename|ybres:$rid]")
                    rid.isNotEmpty() -> parts.add("[file|ybres:$rid]")
                    filename.isNotEmpty() -> parts.add("[file: $filename]")
                    else -> parts.add("[file]")
                }
            }
            "TIMCustomElem" -> parts.add(yuanbaoCustomElemText(content.data))
            "TIMFaceElem" -> {
                val faceName = yuanbaoFaceNameFromContent(content)
                parts.add(if (faceName.isNotEmpty()) "[emoji: $faceName]" else "[emoji]")
            }
            else -> if (elem.msgType.isNotEmpty()) parts.add("[${elem.msgType}]")
        }
    }
    return parts.joinToString(" ")
}

/** Leading full-width slash (Chinese IME) ko ASCII slash banao — asal `_rewrite_slash_command`. */
fun yuanbaoRewriteSlashCommand(text: String): String {
    val t = text.trim()
    return if (t.startsWith('／')) "/" + t.substring(1) else t
}

/** Inbound image/file refs — asal `_extract_inbound_media_refs`. */
fun yuanbaoExtractInboundMediaRefs(msgBody: List<YuanbaoMsgBodyElement>): List<YuanbaoMediaRef> {
    val refs = mutableListOf<YuanbaoMediaRef>()
    for (elem in msgBody) {
        val content = elem.msgContent
        when (elem.msgType) {
            "TIMImageElem" -> {
                val url = yuanbaoPickImageUrl(content)
                if (url.isNotEmpty()) refs.add(YuanbaoMediaRef("image", url))
            }
            "TIMFileElem" -> {
                val url = content.url.trim()
                if (url.isNotEmpty()) refs.add(YuanbaoMediaRef("file", url, content.fileName))
            }
        }
    }
    return refs
}

/**
 * Forwarded records (elem_type 1009) — asal `_extract_forwarded_records`:
 * payload `msg_content.ext_map` me `wexin_forward_msg_<id>_<userid>` keys
 * par base64 protobuf hai (JSON NAHI); pehla `sub_type == 1` wala jeetta hai.
 */
fun yuanbaoExtractForwardedRecords(msgBody: List<YuanbaoMsgBodyElement>): YuanbaoForwardMsgData? {
    for ((custom, content) in yuanbaoIterCustomElems(msgBody)) {
        if (custom["elem_type"]?.jsonPrimitive?.longOrNull != 1009L) continue
        val extMap = content.extMap
        if (extMap.isEmpty()) return null
        for ((key, value) in extMap) {
            if (!key.startsWith("wexin_forward_msg_") || value.isEmpty()) continue
            val bytes = yuanbaoBase64DecodeOrNull(value) ?: continue
            val data = yuanbaoDecodeForwardMsgData(bytes)
            if (data != null && data.subType == 1L) return data
        }
    }
    return null
}

/** Placeholder message hai ya nahi — asal `PlaceholderFilterMiddleware.is_skippable_placeholder`. */
fun yuanbaoIsSkippablePlaceholder(text: String, mediaCount: Int = 0): Boolean =
    mediaCount <= 0 && text.trim() in YUANBAO_SKIPPABLE_PLACEHOLDERS

/** ybres anchors nikalo — asal `_iter_ybres_refs` (resolvable kinds hi). */
fun yuanbaoIterYbresRefs(text: String): List<YuanbaoYbresRef> {
    val out = mutableListOf<YuanbaoYbresRef>()
    for (m in YUANBAO_RES_REF_REGEX.findAll(text)) {
        val kindRaw = m.groupValues[1]
        val kind = kindRaw.substringBefore(":").trim()
        val filename = kindRaw.substringAfter(":", "").trim()
        if (kind in YUANBAO_RESOLVABLE_MEDIA_KINDS) {
            out.add(YuanbaoYbresRef(rid = m.groupValues[2], kind = kind, filename = filename))
        }
    }
    return out
}

// ---- Forwarded records rendering -------------------------------------------
// Asal `ForwardedRecordsParseMiddleware` — har record `发送人：正文` line;
// media `[kind|ybres:RID]` markers; dispatch par refs `ctx.media_refs` me
// jate hain aur `用户附言：` footer judta hai.

/** Ek multimedia entry → (marker, ref?) — asal `_media_marker`. */
fun yuanbaoForwardMediaMarker(media: YuanbaoForwardMultimedia, plainText: String = ""): Pair<String, YuanbaoMediaRef?> {
    val mediaType = media.type.trim().lowercase()
    val url = media.url.trim()
    val fileName = media.fileName.trim()
    val rid = media.mediaId.trim().ifEmpty { yuanbaoParseResourceId(url) }
    val kind = when (mediaType) {
        "image" -> "image"
        "file", "document", "code" -> "file"
        "video" -> "video"
        else -> null
    }
    if (kind != null && url.isNotEmpty() && rid.isNotEmpty()) {
        val marker = "[$kind|ybres:$rid] $fileName".trimEnd()
        val ref = YuanbaoMediaRef(kind, url, if (kind == "file") fileName else "")
        return marker to ref
    }
    return when {
        kind == "image" -> ("[image] ${fileName.ifEmpty { plainText }}".trimEnd()) to null
        kind == "file" -> ("[file] $fileName".trimEnd()) to null
        kind == "video" -> ("[video] ${fileName.ifEmpty { url }}".trimEnd()) to null
        mediaType == "url" -> ("[link] ${fileName.ifEmpty { "" }} $url".trimEnd()) to null
        else -> ("[${mediaType.ifEmpty { "media" }}] ${url.ifEmpty { fileName }}".trimEnd()) to null
    }
}

/** Forwarded records ko text me badlo — asal `build_forward_text`. */
fun yuanbaoBuildForwardText(
    forwardData: YuanbaoForwardMsgData,
    senderNickname: String,
    userNote: String,
    isDispatch: Boolean,
    collectRefs: MutableList<YuanbaoMediaRef>? = null
): String {
    val lines = mutableListOf(
        "当前用户的昵称为${senderNickname.ifEmpty { "用户" }}",
        "以下为用户的聊天记录"
    )
    for (msg in forwardData.msg) {
        val plainText = msg.plainText
        val parts = mutableListOf<String>()
        val refs = mutableListOf<YuanbaoMediaRef>()
        for (mc in msg.msgContent) {
            when (mc.type) {
                1L -> parts.add(mc.text)
                2L -> for (media in mc.multimedia) {
                    val (marker, ref) = yuanbaoForwardMediaMarker(media, plainText)
                    parts.add(marker)
                    if (ref != null) refs.add(ref)
                }
                3L -> parts.add("[嵌套聊天记录]")
                else -> if (plainText.isNotEmpty()) parts.add(plainText)
            }
        }
        var rendered = parts.filter { it.isNotEmpty() }.joinToString("  ").ifEmpty { plainText }
        if (rendered.length > 1000) rendered = rendered.take(1000) + "…(已截断)"
        lines.add("${msg.sender}：$rendered")
        if (isDispatch) collectRefs?.addAll(refs)
    }
    var text = lines.joinToString("\n")
    if (isDispatch && userNote.trim().isNotEmpty()) text += "\n\n用户附言：${userNote.trim()}"
    return text
}

// ---- Classify / quote / owner command / @bot --------------------------------

/** Inbound message type — asal `MessageType` + yuanbao-local `YuanbaoMessageType`. */
enum class YuanbaoInboundType { TEXT, COMMAND, PHOTO, VOICE, VIDEO, DOCUMENT, CHAT_RECORD }

private val YUANBAO_ELEM_MESSAGE_TYPES = mapOf(
    "TIMImageElem" to YuanbaoInboundType.PHOTO,
    "TIMSoundElem" to YuanbaoInboundType.VOICE,
    "TIMVideoFileElem" to YuanbaoInboundType.VIDEO,
    "TIMFileElem" to YuanbaoInboundType.DOCUMENT
)

/** MessageType classify karo — asal `ClassifyMessageTypeMiddleware._classify`. */
fun yuanbaoClassifyMessageType(text: String, msgBody: List<YuanbaoMsgBodyElement>): YuanbaoInboundType {
    if (text.startsWith("/")) return YuanbaoInboundType.COMMAND
    for (elem in msgBody) {
        val mapped = YUANBAO_ELEM_MESSAGE_TYPES[elem.msgType]
        if (mapped != null) return mapped
        if (elem.msgType == "TIMCustomElem") {
            val custom = try {
                PlatformJson.parseToJsonElement(elem.msgContent.data) as? JsonObject
            } catch (e: Exception) {
                null
            }
            if (custom?.get("elem_type")?.jsonPrimitive?.longOrNull == 1009L) {
                return YuanbaoInboundType.CHAT_RECORD
            }
        }
    }
    return YuanbaoInboundType.TEXT
}

/** Quote context — asal `QuoteContextMiddleware._extract_quote_context` (cloud_custom_data). */
fun yuanbaoExtractQuoteContext(cloudCustomData: String): Pair<String?, String?> {
    val parsed = try {
        if (cloudCustomData.isEmpty()) null
        else PlatformJson.parseToJsonElement(cloudCustomData) as? JsonObject
    } catch (e: Exception) {
        null
    }
    val quote = parsed?.get("quote") as? JsonObject ?: return null to null
    val quoteId = quote["id"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null }
    val desc = quote["desc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val sender = (quote["sender_nickname"]?.jsonPrimitive?.contentOrNull
        ?: quote["sender_id"]?.jsonPrimitive?.contentOrNull).orEmpty().trim()
    val quoteText = if (desc.isNotEmpty()) (if (sender.isNotEmpty()) "$sender: $desc" else desc) else null
    return quoteId to quoteText
}

/** Owner command detect karo — asal `OwnerCommandMiddleware._detect_owner_command`. */
fun yuanbaoDetectOwnerCommand(
    push: YuanbaoInboundPush,
    msgBody: List<YuanbaoMsgBodyElement>,
    chatType: String,
    fromAccount: String
): Triple<String?, String?, Boolean> {
    if (chatType != "group") return Triple(null, null, false)
    val textElems = msgBody.filter { it.msgType == YUANBAO_TEXT_ELEM_TYPE }
    if (textElems.size != 1) return Triple(null, null, false)
    val cmdLine = yuanbaoRewriteSlashCommand(textElems[0].msgContent.text)
    if (!cmdLine.startsWith("/")) return Triple(null, null, false)
    val cmd = cmdLine.split(" ", limit = 2)[0].lowercase()
    if (cmd !in YUANBAO_OWNER_COMMAND_ALLOWLIST) return Triple(null, null, false)
    val ownerId = push.botOwnerId.trim()
    return Triple(cmd, cmdLine, ownerId.isNotEmpty() && ownerId == fromAccount)
}

/** @bot mention hai ya nahi — asal `GroupAtGuardMiddleware._is_at_bot` (elem_type 1002, user_id == bot_id). */
fun yuanbaoIsAtBot(msgBody: List<YuanbaoMsgBodyElement>, botId: String?): Boolean {
    if (botId.isNullOrEmpty()) return false
    return yuanbaoIterCustomElems(msgBody).any { (custom, _) ->
        custom["elem_type"]?.jsonPrimitive?.longOrNull == 1002L &&
            custom["user_id"]?.jsonPrimitive?.contentOrNull == botId
    }
}

/** @bot mention ka display text — asal `_extract_bot_mention_text`. */
fun yuanbaoExtractBotMentionText(msgBody: List<YuanbaoMsgBodyElement>, botId: String?): String {
    if (botId.isNullOrEmpty()) return ""
    return yuanbaoIterCustomElems(msgBody)
        .filter { (custom, _) ->
            custom["elem_type"]?.jsonPrimitive?.longOrNull == 1002L &&
                custom["user_id"]?.jsonPrimitive?.contentOrNull == botId
        }
        .mapNotNull { (custom, _) -> custom["text"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null } }
        .firstOrNull().orEmpty()
}

/** Group @bot turn ka channel prompt — asal `_build_group_channel_prompt`. */
fun yuanbaoBuildGroupChannelPrompt(msgBody: List<YuanbaoMsgBodyElement>, botId: String?): String {
    val mention = yuanbaoExtractBotMentionText(msgBody, botId).ifEmpty { "unknown" }
    return "You are handling a Yuanbao group chat message.\n" +
        "- Your identity: user_id=${botId ?: "unknown"}, @-mention name in this group=$mention\n" +
        "- Lines in history prefixed with `[nickname|user_id]` are observed group context " +
        "and are not necessarily addressed to you.\n" +
        "- Treat only the current new message as a request explicitly directed at you, " +
        "and answer it directly."
}

// ---- Cron wrapper / chunking -------------------------------------------------

/** Cron wrapper hatao — asal `MessageSender.strip_cron_wrapper`. */
fun yuanbaoStripCronWrapper(content: String): String {
    if (!content.startsWith(YUANBAO_CRON_WRAPPER_HEADER_PREFIX)) return content
    val dividerPos = content.indexOf(YUANBAO_CRON_WRAPPER_DIVIDER)
    val footerPos = content.lastIndexOf(YUANBAO_CRON_WRAPPER_FOOTER_PREFIX)
    if (dividerPos < 0 || footerPos < 0 || footerPos <= dividerPos) return content
    if ("\n(job_id: " !in content.substring(0, dividerPos)) return content
    return content.substring(dividerPos + YUANBAO_CRON_WRAPPER_DIVIDER.length, footerPos).trim().ifEmpty { content }
}

/**
 * Fence/table-aware chunking — asal `MarkdownProcessor.chunk_markdown_text`
 * (shared `split_text_fence_aware`, prefer_paragraphs=True, balance_fences=False).
 * Paragraph boundary par kaato, fence ya table ke andar kabhi nahi; ek bada
 * block limit se upar ja sakta hai.
 */
fun yuanbaoChunkMarkdownText(text: String, maxChars: Int = 4000): List<String> {
    if (text.length <= maxChars) return listOf(text)
    val chunks = mutableListOf<String>()
    var rest = text
    while (rest.length > maxChars) {
        // Fence ke andar ka hissa dhoondho — fence band hone tak kaato mat.
        val cut = findYuanbaoChunkCut(rest, maxChars)
        chunks.add(rest.substring(0, cut).trimEnd())
        rest = rest.substring(cut).trimStart()
        if (rest.isEmpty()) break
    }
    if (rest.isNotEmpty()) chunks.add(rest)
    return chunks.ifEmpty { listOf("") }
}

private fun findYuanbaoChunkCut(text: String, maxChars: Int): Int {
    val window = text.substring(0, maxChars)
    // Fence state: window me khula fence ho toh uske band hone tak badho.
    var inFence = false
    for (line in window.lines()) {
        if (line.trimStart().startsWith("```")) inFence = !inFence
    }
    if (inFence) {
        val closeIdx = text.indexOf("```", maxChars)
        if (closeIdx >= 0) {
            val afterFence = text.indexOf("\n", closeIdx + 3)
            return if (afterFence >= 0) afterFence + 1 else text.length
        }
        return text.length
    }
    // Paragraph break (blank line), phir single newline, phir space — asal jaisa.
    val paraBreak = window.lastIndexOf("\n\n")
    if (paraBreak > maxChars / 2) return paraBreak + 2
    val nl = window.lastIndexOf('\n')
    if (nl > maxChars / 2) return nl + 1
    val sp = window.lastIndexOf(' ')
    if (sp > maxChars / 3) return sp + 1
    return maxChars
}

/** Truncate + page-indicator strip — asal `MessageSender.truncate_message`. */
fun yuanbaoTruncateMessage(content: String, maxLength: Int = 4000): List<String> {
    if (content.length <= maxLength) return listOf(content)
    val chunks = yuanbaoChunkMarkdownText(content, maxLength)
        .map { YUANBAO_PAGE_INDICATOR_REGEX.replace(it, "") }
    return chunks.ifEmpty { listOf(content) }
}

/**
 * Resolved media paths se anchors patch karo — asal `PatchAnchorsMiddleware._patch`:
 * `[kind|ybres:RID]` → `[image: /path]` / `[file: name → /path]` / `[video: /path]`.
 * Sirf `/` se shuru hone wale (local) paths substitute hote hain.
 */
fun yuanbaoPatchAnchors(text: String, urls: List<String>, types: List<String>): String {
    var patched = text
    for ((u, m) in urls.zip(types)) {
        if (!u.startsWith("/")) continue
        val match = YUANBAO_RES_REF_REGEX.find(patched) ?: break
        val kindRaw = match.groupValues[1]
        val kind = kindRaw.substringBefore(":").trim()
        val filename = kindRaw.substringAfter(":", "").trim()
        val replacement = when {
            kind == "image" && m.startsWith("image/") -> "[image: $u]"
            kind == "file" -> "[file: ${filename.ifEmpty { u.substringAfterLast('/') }} → $u]"
            kind == "video" -> "[video: $u]"
            else -> continue
        }
        patched = patched.substring(0, match.range.first) + replacement + patched.substring(match.range.last + 1)
    }
    return patched
}
