package com.hermes.agent.tools

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Yuanbao oracle — Kotlin taraf. `oracle.py` wahi cases asal Python par
 * chalata hai; `compare.py` CASE lines ko structural JSON se milata hai.
 * `kt_` lines Kotlin-only hain (random sticker, isAvailable, toolsets).
 */
private val json = Json { ignoreUnknownKeys = true }

private fun emit(tag: String, value: String) {
    println("CASE|$tag|$value")
}

private fun emitJson(tag: String, element: kotlinx.serialization.json.JsonElement) {
    println("CASE|$tag|${Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), element)}")
}

private fun check(name: String, cond: Boolean) {
    println("kt_$name|${if (cond) "PASS" else "FAIL"}")
    if (!cond) throw AssertionError("kt check failed: $name")
}

private val TMPDIR = "/tmp/yuanbao_test_media"

private val MEMBERS: List<Map<String, Any?>> = listOf(
    mapOf("user_id" to "u1", "nickname" to "Alice", "user_type" to 1),
    mapOf("user_id" to "u2", "nickname" to "Bob", "user_type" to 1),
    mapOf("user_id" to "u3", "nickname" to "Yuanbao", "user_type" to 2),
    mapOf("user_id" to "u4", "nick_name" to "HelperBot", "role" to 3),
    mapOf("user_id" to "u5", "nickname" to "Bobby", "user_type" to 1)
)
private val GROUP_INFO: Map<String, Any?> = mapOf(
    "group_name" to "Pai Group", "member_count" to 5, "owner_id" to "u1", "owner_nickname" to "Alice"
)

private class FakeAdapter : YuanbaoAdapter {
    val calls = mutableListOf<List<Any?>>()

    override suspend fun queryGroupInfo(groupCode: String): Map<String, Any?>? {
        if (groupCode == "fail") return null
        return GROUP_INFO
    }

    override suspend fun getGroupMemberList(groupCode: String, offset: Int, limit: Int): Map<String, Any?>? {
        if (groupCode == "fail") return null
        if (groupCode == "empty") return mapOf("members" to emptyList<Map<String, Any?>>())
        return mapOf("members" to MEMBERS)
    }

    override suspend fun sendSticker(chatId: String, stickerName: String?, faceIndex: Int?, replyTo: String?): YuanbaoSendResult {
        calls.add(listOf("send_sticker", chatId, stickerName, replyTo))
        if (chatId == "group:fail") return YuanbaoSendResult(false, error = "sticker send failed (test)")
        return YuanbaoSendResult(true, messageId = "m-sticker")
    }

    override suspend fun sendDm(userId: String, text: String, groupCode: String): YuanbaoSendResult {
        calls.add(listOf("send_dm", userId, text, groupCode))
        if (text.startsWith("FAIL")) return YuanbaoSendResult(false, error = "dm send failed (test)")
        return YuanbaoSendResult(true, messageId = "m-dm")
    }

    override suspend fun sendImageFile(chatId: String, imagePath: String, groupCode: String): YuanbaoSendResult {
        calls.add(listOf("send_image_file", chatId, imagePath))
        return YuanbaoSendResult(true, messageId = "m-img")
    }

    override suspend fun sendDocument(chatId: String, filePath: String, groupCode: String): YuanbaoSendResult {
        calls.add(listOf("send_document", chatId, filePath))
        return YuanbaoSendResult(true, messageId = "m-doc")
    }
}

private fun callsJson(calls: List<List<Any?>>): JsonArray = buildJsonArray {
    for (call in calls) {
        add(buildJsonArray {
            for (item in call) {
                when (item) {
                    null -> add(JsonNull)
                    is String -> add(JsonPrimitive(item))
                    is Number -> add(JsonPrimitive(item))
                    is Boolean -> add(JsonPrimitive(item))
                    else -> add(JsonPrimitive(item.toString()))
                }
            }
        })
    }
}

private fun stickerJson(sticker: YuanbaoSticker?): kotlinx.serialization.json.JsonElement {
    if (sticker == null) return JsonNull
    return buildJsonObject {
        put("sticker_id", sticker.stickerId)
        put("package_id", sticker.packageId)
        put("name", sticker.name)
        put("description", sticker.description)
        put("width", sticker.width)
        put("height", sticker.height)
        put("formats", sticker.formats)
    }
}

private fun stickerResultsJson(stickers: List<YuanbaoSticker>): JsonObject = buildJsonObject {
    put("results", buildJsonArray {
        for (sticker in stickers) add(stickerJson(sticker))
    })
}

fun main() = runBlocking {
    File(TMPDIR).mkdirs()
    for (name in listOf("pic.png", "doc.pdf", "song.mp3")) {
        File(TMPDIR, name).apply { if (!exists()) writeBytes(ByteArray(0)) }
    }
    val fake = FakeAdapter()
    val holder = YuanbaoAdapterHolder().also { it.adapter = fake }
    val noAdapterHolder = YuanbaoAdapterHolder()
    val envStore = YuanbaoSessionEnvStore().also {
        it.set("HERMES_SESSION_CHAT_ID", "group:328306697")
        it.set("HERMES_SESSION_PLATFORM", "")
    }
    val emptyEnv = YuanbaoSessionEnvStore()
    val validate: (String) -> String? = { validateMediaDeliveryPath(it, allowedRoots = listOf(TMPDIR)) }
    val tools = YuanbaoTools.all(holder, envStore, validate).associateBy { it.name }
    val noAdapterTools = YuanbaoTools.all(noAdapterHolder, envStore, validate).associateBy { it.name }

    suspend fun runTool(name: String, args: String, useNoAdapter: Boolean = false): JsonObject {
        fake.calls.clear()
        val tool = if (useNoAdapter) noAdapterTools[name]!! else tools[name]!!
        val result = json.parseToJsonElement(tool.execute(args))
        return buildJsonObject {
            put("result", result)
            put("calls", callsJson(fake.calls))
        }
    }

    fun args(vararg pairs: Pair<String, String>): String = buildJsonObject {
        for ((k, v) in pairs) put(k, v)
    }.toString()

    // --- Sticker catalogue (pure fns) ---
    emitJson("sticker_search_666", stickerResultsJson(searchYuanbaoStickers("666", limit = 10)))
    emitJson("sticker_search_cool", stickerResultsJson(searchYuanbaoStickers("cool", limit = 10)))
    emitJson("sticker_search_empty", stickerResultsJson(searchYuanbaoStickers("", limit = 10)))
    emitJson("sticker_search_id278", stickerResultsJson(searchYuanbaoStickers("278", limit = 10)))
    emitJson("sticker_search_bixin", stickerResultsJson(searchYuanbaoStickers("比心", limit = 10)))
    emitJson("sticker_search_nomatch", stickerResultsJson(searchYuanbaoStickers("zzz-no-match", limit = 10)))
    emitJson("sticker_by_name_bixin", stickerJson(getYuanbaoStickerByName("比心")))
    emitJson("sticker_by_name_666", stickerJson(getYuanbaoStickerByName("666")))
    emitJson("sticker_by_name_missing", stickerJson(getYuanbaoStickerByName("zzz-nope")))
    emitJson("sticker_by_id_278", stickerJson(getYuanbaoStickerById("278")))
    emitJson("sticker_by_id_999", stickerJson(getYuanbaoStickerById("999")))
    emit("sticker_face_body", buildYuanbaoFaceMsgBody(3, data = "x"))
    emit("sticker_msg_body", buildYuanbaoStickerMsgBody(YUANBAO_STICKER_MAP["比心"]!!))

    // --- Tools: group info / members ---
    emitJson("group_info_ok", runTool("yb_query_group_info", args("group_code" to "328306697")))
    emitJson("group_info_missing", runTool("yb_query_group_info", "{}"))
    emitJson("group_info_fail", runTool("yb_query_group_info", args("group_code" to "fail")))
    emitJson("members_list_all", runTool("yb_query_group_members", """{"group_code":"328306697","action":"list_all"}"""))
    emitJson("members_find_bob", runTool("yb_query_group_members", """{"group_code":"328306697","action":"find","name":"bob"}"""))
    emitJson("members_find_alice", runTool("yb_query_group_members", """{"group_code":"328306697","action":"find","name":"alice"}"""))
    emitJson("members_find_nomatch", runTool("yb_query_group_members", """{"group_code":"328306697","action":"find","name":"zzz"}"""))
    emitJson("members_list_bots", runTool("yb_query_group_members", """{"group_code":"328306697","action":"list_bots"}"""))
    emitJson("members_mention", runTool("yb_query_group_members", """{"group_code":"328306697","action":"list_all","mention":true}"""))
    emitJson("members_empty", runTool("yb_query_group_members", """{"group_code":"empty","action":"list_all"}"""))
    emitJson("members_fail", runTool("yb_query_group_members", """{"group_code":"fail","action":"list_all"}"""))
    emitJson("members_no_adapter", runTool("yb_query_group_members", """{"group_code":"328306697","action":"list_all"}""", useNoAdapter = true))

    // --- Tools: stickers via tool ---
    emitJson("send_sticker_name", runTool("yb_send_sticker", """{"sticker":"比心","chat_id":"group:328306697"}"""))
    emitJson("send_sticker_id", runTool("yb_send_sticker", """{"sticker":"278","chat_id":"group:328306697"}"""))
    emitJson("send_sticker_default_chat", runTool("yb_send_sticker", """{"sticker":"ok"}"""))
    emitJson("send_sticker_unknown", runTool("yb_send_sticker", """{"sticker":"zzz-nope","chat_id":"group:328306697"}"""))
    run {
        // No-chat env: alag tools, khaali env store ke saath.
        val noChatTools = YuanbaoTools.all(holder, emptyEnv, validate).associateBy { it.name }
        fake.calls.clear()
        val result = json.parseToJsonElement(noChatTools["yb_send_sticker"]!!.execute("""{"sticker":"ok"}"""))
        emitJson("send_sticker_no_chat", buildJsonObject {
            put("result", result)
            put("calls", callsJson(fake.calls))
        })
    }
    emitJson("send_sticker_fail", runTool("yb_send_sticker", """{"sticker":"ok","chat_id":"group:fail"}"""))

    // --- Tools: DM ---
    emitJson("send_dm_by_name", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"hello"}"""))
    emitJson("send_dm_by_id", runTool("yb_send_dm", """{"user_id":"u2","message":"hi there"}"""))
    emitJson("send_dm_multi_match", runTool("yb_send_dm", """{"group_code":"328306697","name":"bob","message":"hi"}"""))
    emitJson("send_dm_no_match", runTool("yb_send_dm", """{"group_code":"328306697","name":"zzz","message":"hi"}"""))
    emitJson("send_dm_empty", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":""}"""))
    emitJson("send_dm_text_fail", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"FAIL boom"}"""))
    emitJson("send_dm_media_png", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"see this MEDIA:$TMPDIR/pic.png"}"""))
    emitJson("send_dm_media_missing", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"see this MEDIA:$TMPDIR/nope.png"}"""))
    emitJson("send_dm_media_files", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"","media_files":[{"path":"$TMPDIR/doc.pdf","is_voice":false}]}"""))
    emitJson("send_dm_media_voice", runTool("yb_send_dm", """{"group_code":"328306697","name":"Alice","message":"[[audio_as_voice]] listen MEDIA:$TMPDIR/song.mp3"}"""))

    // --- MEDIA extraction (asal base.py ke barabar) ---
    fun extractCase(tag: String, content: String) {
        val (media, cleaned) = extractMediaTags(content, validate = validate)
        emitJson(tag, buildJsonObject {
            put("media", buildJsonArray {
                for ((path, isVoice) in media) {
                    add(buildJsonArray { add(JsonPrimitive(path)); add(JsonPrimitive(isVoice)) })
                }
            })
            put("cleaned", cleaned)
        })
    }
    extractCase("extract_plain", "see this MEDIA:$TMPDIR/pic.png and more")
    extractCase("extract_fenced", "```\nMEDIA:$TMPDIR/pic.png\n```\nreal MEDIA:$TMPDIR/doc.pdf")
    extractCase("extract_inline", "example `MEDIA:$TMPDIR/pic.png` and real MEDIA:$TMPDIR/doc.pdf")
    extractCase("extract_dedupe", "MEDIA:$TMPDIR/pic.png then MEDIA:$TMPDIR/pic.png again")
    extractCase("extract_voice", "[[audio_as_voice]] hear MEDIA:$TMPDIR/song.mp3")
    extractCase("extract_blockquote", "> MEDIA:$TMPDIR/pic.png\nreal MEDIA:$TMPDIR/doc.pdf")
    extractCase("extract_none", "no tags here at all")

    fun filterCase(tag: String, files: List<Pair<String, Boolean>>) {
        val filtered = filterMediaDeliveryPaths(files, validate = validate)
        emitJson(tag, buildJsonObject {
            put("filtered", buildJsonArray {
                for ((path, isVoice) in filtered) {
                    add(buildJsonArray { add(JsonPrimitive(path)); add(JsonPrimitive(isVoice)) })
                }
            })
        })
    }
    filterCase("filter_ok", listOf("$TMPDIR/pic.png" to false, "$TMPDIR/doc.pdf" to false))
    filterCase("filter_missing", listOf("$TMPDIR/pic.png" to false, "$TMPDIR/nope.png" to false))
    filterCase("filter_denied", listOf("/etc/passwd" to false, "$TMPDIR/pic.png" to false))

    fun validateCase(tag: String, path: String) {
        emitJson(tag, buildJsonObject {
            val validated = validateMediaDeliveryPath(path, allowedRoots = listOf(TMPDIR))
            if (validated != null) put("validated", validated) else put("validated", JsonNull)
        })
    }
    validateCase("validate_ok", "$TMPDIR/pic.png")
    validateCase("validate_missing", "$TMPDIR/nope.png")
    validateCase("validate_denied", "/etc/passwd")
    validateCase("validate_relative", "relative/pic.png")

    // --- Kotlin-only checks ---
    check("catalog_size_59", YUANBAO_STICKER_MAP.size == 59)
    check("random_in_catalog", getRandomYuanbaoSticker() in YUANBAO_STICKER_MAP.values)
    check("random_category", getRandomYuanbaoSticker("红包") in YUANBAO_STICKER_MAP.values)
    check("available_with_adapter", tools["yb_send_dm"]!!.isAvailable())
    check("unavailable_without_adapter", !noAdapterTools["yb_send_dm"]!!.isAvailable())
    check("toolsets_yuanbao", tools.values.all { Toolsets.YUANBAO in it.toolsets })
    check("all_five_registered", YuanbaoTools.all(holder, envStore, validate).map { it.name }.toSet() ==
        setOf("yb_query_group_info", "yb_query_group_members", "yb_send_dm", "yb_search_sticker", "yb_send_sticker"))
    check("sticker_msg_body_matches_face", buildYuanbaoStickerMsgBody(YUANBAO_STICKER_MAP["比心"]!!).contains("\"msg_type\":\"TIMFaceElem\""))
}
