package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.tools.YUANBAO_STICKER_MAP
import com.hermes.agent.tools.YuanbaoSticker
import com.hermes.agent.tools.buildYuanbaoFaceMsgBody
import com.hermes.agent.tools.buildYuanbaoStickerMsgBody
import com.hermes.agent.tools.getRandomYuanbaoSticker
import com.hermes.agent.tools.getYuanbaoStickerById
import com.hermes.agent.tools.getYuanbaoStickerByName
import com.hermes.agent.tools.searchYuanbaoStickers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Yuanbao sticker (TIMFaceElem) — asal `gateway/platforms/yuanbao_sticker.py`.
//
// ZAROORI BAAT — catalogue dobara nahi likha gaya: 60-sticker table +
// fuzzy search pehle se `com.hermes.agent.tools.YuanbaoStickersKt` me
// port ho chuka hai (asal `_STICKERS` akshar-ba-akshar, package 1003,
// 128x128 png, name == key). Yaha sirf gateway adapter ka hissa hai:
// catalogue lookup ko proto `YuanbaoMsgBodyElement` (TIMFaceElem) me
// badalna — asal `build_face_msg_body` / `build_sticker_msg_body`.
//
// TIMFaceElem wire format: {"msg_type": "TIMFaceElem",
// "msg_content": {"index": 0, "data": "<json>"}} — index hamesha 0
// (Yuanbao convention); data me sticker metadata JSON hoti hai.

/** Sticker catalogue — asal `STICKER_MAP` (tools wala port, dobara nahi likha). */
val yuanbaoStickerMap: Map<String, YuanbaoSticker> get() = YUANBAO_STICKER_MAP

/** Asal `get_sticker_by_name` — exact → substring → description → best search hit. */
fun yuanbaoGetStickerByName(name: String?): YuanbaoSticker? = getYuanbaoStickerByName(name)

/** Asal `get_sticker_by_id`. */
fun yuanbaoGetStickerById(stickerId: String?): YuanbaoSticker? = getYuanbaoStickerById(stickerId)

/** Asal `get_random_sticker` — category ho toh usse match karne walon me se. */
fun yuanbaoGetRandomSticker(category: String? = null): YuanbaoSticker = getRandomYuanbaoSticker(category)

/** Asal `search_stickers` — fuzzy match, name weight description se zyada. */
fun yuanbaoSearchStickers(query: String, limit: Int = 10): List<YuanbaoSticker> =
    searchYuanbaoStickers(query, limit)

/**
 * TIMFaceElem message body — asal `build_face_msg_body`. Yuanbao convention:
 * index hamesha 0 (server `data` se pehchanta hai); face_index > 0 purana
 * QQ emoji id mana jata hai. face_type sirf purani interface ke liye
 * rakha hai, wire format par asar nahi. data null ho toh sirf index.
 */
fun yuanbaoBuildFaceMsgBody(faceIndex: Int, @Suppress("UNUSED_PARAMETER") faceType: Int = 1, data: String? = null): List<YuanbaoMsgBodyElement> {
    val content = YuanbaoMsgContent(index = faceIndex.toLong(), data = data ?: "")
    return listOf(YuanbaoMsgBodyElement("TIMFaceElem", content))
}

/**
 * Sticker dict se TIMFaceElem — asal `build_sticker_msg_body`.
 * `data` field asal JS plugin jaisa JSON hai (key order: sticker_id,
 * package_id, width, height, formats, name).
 */
fun yuanbaoBuildStickerMsgBody(sticker: YuanbaoSticker): List<YuanbaoMsgBodyElement> {
    // Tools wala builder wahi JSON string deta hai; use parse karke
    // proto element me daalo taaki do jagah JSON na bane.
    val json = buildYuanbaoStickerMsgBody(sticker)
    val data = try {
        val obj = Json.parseToJsonElement(json) as? JsonObject
        obj?.get("msg_content")?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull
    } catch (e: Exception) {
        null
    } ?: buildString {
        append("{\"sticker_id\":")
        append(Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(sticker.stickerId)))
        append(",\"package_id\":")
        append(Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(sticker.packageId)))
        append(",\"width\":")
        append(sticker.width)
        append(",\"height\":")
        append(sticker.height)
        append(",\"formats\":")
        append(Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(sticker.formats)))
        append(",\"name\":")
        append(Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(sticker.name)))
        append("}")
    }
    return yuanbaoBuildFaceMsgBody(faceIndex = 0, data = data)
}

/**
 * TIMFaceElem se sticker metadata wapas nikalo (inbound `[emoji: name]`
 * ke liye) — asal `_extract_text` ka FaceElem hissa.
 */
fun yuanbaoFaceNameFromContent(content: YuanbaoMsgContent): String {
    if (content.data.isEmpty()) return ""
    return try {
        val obj = Json.parseToJsonElement(content.data) as? JsonObject
        obj?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    } catch (e: Exception) {
        ""
    }
}

/** Tools wale face-body builder ka seedha istemal (JSON string chahiye ho toh). */
fun yuanbaoBuildFaceMsgBodyJson(faceIndex: Int, data: String? = null): String =
    buildYuanbaoFaceMsgBody(faceIndex, data = data)
