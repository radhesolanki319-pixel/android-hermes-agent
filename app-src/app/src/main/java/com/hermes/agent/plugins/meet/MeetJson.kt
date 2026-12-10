package com.hermes.agent.plugins.meet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File

/**
 * Meet plugin ke JSON file helpers — asal `plugins/google_meet/_jsonfile.py`
 * ka `read_json` + `utils.atomic_json_write` ka Android roop.
 *
 * Asal me bot, process manager, node registry aur node server ke beech
 * IPC sirf files se hota hai (status.json / .active.json / nodes.json /
 * say_queue.jsonl) — Android roop me bhi wahi file-anushaasan rakha hai,
 * taaki ek hi data do jagah se padha ja sake aur aadhi-likhi file kabhi
 * na dikhe (likhna temp file par, phir rename).
 */

internal val meetJson: Json = Json { ignoreUnknownKeys = true }

/**
 * Asal `read_json` — parsed JSON, ya null jab file na ho / padh na
 * sake / bigdi ho. UTF-8 BOM (asal `utf-8-sig`) hata kar padhta hai.
 */
fun readJsonFile(file: File): JsonElement? {
    if (!file.isFile) return null
    return try {
        val text = file.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF")
        meetJson.parseToJsonElement(text)
    } catch (e: Exception) {
        null
    }
}

/** [readJsonFile] ka object-roop — object na ho toh null. */
fun readJsonObjectFile(file: File): JsonObject? = readJsonFile(file) as? JsonObject

/**
 * Asal `atomic_json_write` ka roop — pehle temp file, phir rename,
 * taaki padhne wale ko hamesha poori file mile.
 */
fun atomicWriteJsonFile(file: File, element: JsonElement) {
    val text = Json.encodeToString(JsonElement.serializer(), element)
    val parent = file.parentFile
    if (parent == null) {
        file.writeText(text, Charsets.UTF_8)
        return
    }
    parent.mkdirs()
    val tmp = File(parent, file.name + ".tmp")
    tmp.writeText(text, Charsets.UTF_8)
    if (!tmp.renameTo(file)) {
        file.writeText(text, Charsets.UTF_8)
        tmp.delete()
    }
}

/** JsonObject se string field — string na ho toh bhi content (asal dict.get jaisa naram roop). */
fun JsonObject.meetString(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/** JsonObject se double field — int / float / string teeno roop kabul. */
fun JsonObject.meetDouble(key: String): Double? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.doubleOrNull
        ?: primitive.longOrNull?.toDouble()
        ?: primitive.contentOrNull?.toDoubleOrNull()
}

/** JsonObject se int field. */
fun JsonObject.meetInt(key: String): Int? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.intOrNull
        ?: primitive.longOrNull?.toInt()
        ?: primitive.contentOrNull?.toIntOrNull()
}

/** JsonObject se boolean field — asal bool hi, string nahi. */
fun JsonObject.meetBool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
