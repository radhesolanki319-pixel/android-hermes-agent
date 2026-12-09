package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Session `/yolo` — per-session bypass ka toggle / restore / carry
 * contract (PARITY_LIST §6a: "Approval ke dusre roop").
 *
 * Asal roop: `tools/approval_yolo.py` (`toggle_session_yolo` /
 * `restore_session_yolo` / `transfer_session_yolo` /
 * `with_session_yolo`) + `tools/approval.py` ka in-memory
 * per-key set (`_session_yolo`, `enable/disable_session_yolo`,
 * `is_session_yolo_enabled`, `_YOLO_MODE_FROZEN`).
 *
 * Bypass khud `tools/approval` ke in-memory per-key set me hai, isliye
 * har process khaali shuru hota hai. Har surface use apni jagah
 * persist karta hai: CLI/TUI/Desktop session row par
 * (`model_config.yolo_mode`), messaging gateway routing entry par.
 * Android roop: persist `sessions.metadataJson` ka `yolo_mode`
 * (neeche helpers) — row delete hote hi saaf ho jata hai.
 *
 * Yolo kabhi hardline ko nahi chala sakta — yeh sirf NEEDS_APPROVAL
 * ko bypass karta hai (ApprovalGate dekho).
 */
class SessionYolo(
    /**
     * Process-scoped frozen bypass — asal `_YOLO_MODE_FROZEN`
     * (`HERMES_YOLO_MODE` env se import-time freeze). Android par
     * yeh [ApprovalGate.yoloMode] se aata hai (settings se set).
     */
    var frozen: Boolean = false
) {
    private val enabledSessions = HashSet<String>()

    /**
     * Is session ka yolo on hai? — asal `is_session_yolo_enabled`:
     * SIRF per-session set; frozen process yaha NAHI gina jata
     * (woh [isBypassActive] me aata hai). Khaali key → false.
     */
    @Synchronized
    fun isEnabled(sessionKey: String): Boolean {
        if (sessionKey.isEmpty()) return false
        return enabledSessions.contains(sessionKey)
    }

    /**
     * Bypass active hai? — asal
     * `is_approval_bypass_active_for_session` ka yolo hissa:
     * frozen process `--yolo` YA session toggle. (Mode off gate
     * ki taraf se judta hai — ApprovalGate dekho.)
     */
    @Synchronized
    fun isBypassActive(sessionKey: String): Boolean {
        return frozen || isEnabled(sessionKey)
    }

    /**
     * Bypass flip karo (`enabled=null`) ya set karo; nayi state wapas
     * do. Asal `toggle_session_yolo` jaisa:
     * - `persisted` stored flag hai: restart ke baad sirf wahi set hai
     *   aur user ko ON dikhta hai, isliye toggle use OFF karta hai.
     * - Write LIVE flip se PEHLE hoti hai, taaki beech me restore
     *   hota turn band ho raha bypass dobara zinda na kare.
     * - Persist fail ho toh sirf restore jata hai (best-effort) —
     *   live flag hi authoritative hai.
     */
    @Synchronized
    fun toggle(
        sessionKey: String,
        enabled: Boolean? = null,
        persisted: Boolean = false,
        persist: ((Boolean) -> Unit)? = null
    ): Boolean {
        val newState = enabled ?: !(persisted || isEnabled(sessionKey))
        try {
            persist?.invoke(newState)
        } catch (_: Exception) {
            // Best-effort: live flag hi authoritative hai.
        }
        if (newState) enabledSessions.add(sessionKey) else enabledSessions.remove(sessionKey)
        return newState
    }

    /**
     * Persisted bypass ko naye process me dobara chalu karo; true
     * jab is call ne use on kiya. Frozen process ke neeche skip
     * (woh pehle se hi sab bypass karta hai).
     */
    @Synchronized
    fun restore(sessionKey: String, persisted: Boolean): Boolean {
        if (sessionKey.isEmpty() || !persisted || frozen || isEnabled(sessionKey)) return false
        enabledSessions.add(sessionKey)
        return true
    }

    /**
     * Live bypass ko naye id par le jao (compression rotation,
     * /branch). Nayi row apna flag khud record karti hai
     * ([withSessionYolo]), isliye yaha kuch likha nahi jata.
     */
    @Synchronized
    fun transfer(oldKey: String, newKey: String) {
        if (oldKey.isEmpty() || newKey.isEmpty() || oldKey == newKey ||
            !enabledSessions.contains(oldKey)
        ) {
            return
        }
        enabledSessions.add(newKey)
        enabledSessions.remove(oldKey)
    }

    /**
     * Ban rahi session row ke liye model_config — live bypass ho toh
     * `yolo_mode: true` judta hai. Row pehli turn par lazily banti
     * hai, isliye row banne se pehle ka toggle yahi record hota hai.
     */
    @Synchronized
    fun withSessionYolo(
        modelConfig: Map<String, Any?>?,
        sessionKey: String
    ): Map<String, Any?>? {
        if (!isEnabled(sessionKey)) return modelConfig
        return (modelConfig ?: emptyMap()) + ("yolo_mode" to true)
    }

    /** Session ka saara approval/yolo state hatao (session khatm). */
    @Synchronized
    fun clear(sessionKey: String) {
        enabledSessions.remove(sessionKey)
    }
}

/** `metadataJson` me `yolo_mode` key — session row wala persist roop. */
const val YOLO_MODE_METADATA_KEY: String = "yolo_mode"

private val yoloJson = Json { ignoreUnknownKeys = true }

/**
 * `metadataJson` me `yolo_mode` likho (null = hatao) — baaki metadata
 * waisa ka waisa. Kharab JSON par naya saaf object banta hai (asal
 * `withTitleSource` wali pattern).
 */
fun withYoloMode(metadataJson: String, enabled: Boolean?): String {
    val obj = try {
        yoloJson.parseToJsonElement(metadataJson).jsonObject
    } catch (_: Exception) {
        buildJsonObject { }
    }
    return yoloJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            for ((k, v) in obj) {
                if (k != YOLO_MODE_METADATA_KEY) put(k, v)
            }
            if (enabled != null) put(YOLO_MODE_METADATA_KEY, JsonPrimitive(enabled))
        }
    )
}

/** `metadataJson` se persisted yolo flag padho (na ho/kharab ho toh false). */
fun isYoloMode(metadataJson: String): Boolean {
    return try {
        yoloJson.parseToJsonElement(metadataJson).jsonObject[YOLO_MODE_METADATA_KEY]
            ?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
    } catch (_: Exception) {
        false
    }
}
