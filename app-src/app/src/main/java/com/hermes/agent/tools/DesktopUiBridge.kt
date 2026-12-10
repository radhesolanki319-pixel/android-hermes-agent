package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Desktop-UI event bridge — PARITY_LIST §11.
 *
 * Asal roop: `tools/desktop_ui.py` — desktop-only tools renderer
 * events bhej kar kaam karte hain. Waha ek module-level emitter
 * hota hai jo desktop gateway lagata hai; emitter na ho toh har
 * tool "desktop only" wali saaf galti deta hai — nakli kamyabi
 * kabhi nahi.
 *
 * Android roop: app khud hi GUI hai. Wiring (HermesApp) ek
 * `DesktopUiEmitter` laga sakta hai jo events ko app ki apni UI
 * haalat (preview pane, pane focus, layout) se jodta hai. Emitter
 * na laga ho toh [emit] false lautata hai aur tools asal wali
 * saaf "uplabdh nahi" galti dete hain — bilkul asal vyavhaar.
 *
 * Routing (asal jaisa): window-level events (pane.reveal,
 * preview.open) UI session par jate hain; session-scoped events
 * (sirf `message.reaction`) chat session par, na mile toh UI
 * session par. Android me ek hi app window hai, isliye tools
 * dispatch wala session id dono ke liye dete hain.
 */
object DesktopUi {

    /** Ek renderer event ka sink — wiring lagata hai. */
    fun interface DesktopUiEmitter {
        fun emit(sessionId: String, event: String, payload: JsonObject)
    }

    /** Wiring ka lagaya hua sink; null = koi UI surface nahi. */
    @Volatile
    var emitter: DesktopUiEmitter? = null

    /** Chat-session par jaane wale events (asal _SESSION_SCOPED_EVENTS). */
    val SESSION_SCOPED_EVENTS: Set<String> = setOf("message.reaction")

    /** True jab UI surface wired hai (asal `available()`). */
    fun available(): Boolean = emitter != null

    /**
     * `event` ko is turn ki window/session par bhejo; emitter na
     * ho toh false. Asal routing: session-scoped event ke liye
     * pehle chat session id, khaali ho toh UI session id; baaki
     * events ke liye UI session id.
     */
    fun emit(
        event: String,
        payload: JsonObject,
        sessionId: String = "",
        uiSessionId: String = sessionId
    ): Boolean {
        val sink = emitter ?: return false
        val sid = if (event in SESSION_SCOPED_EVENTS) {
            sessionId.ifEmpty { uiSessionId }
        } else {
            uiSessionId
        }
        sink.emit(sid, event, payload)
        return true
    }

    /**
     * Asal `emit_or_error`: emit kamyab ho toh `result` JSON;
     * emitter exception de toh failPrefix wali galti; emitter hi
     * na ho toh `notAvailable` galti.
     */
    fun emitOrError(
        event: String,
        payload: JsonObject,
        failPrefix: String,
        notAvailable: String,
        result: JsonObject,
        sessionId: String = "",
        uiSessionId: String = sessionId
    ): String {
        val ok = try {
            emit(event, payload, sessionId, uiSessionId)
        } catch (e: Exception) {
            return ToolJson.error("$failPrefix${e.message ?: e.toString()}")
        }
        return if (ok) encodeJsonElement(result) else ToolJson.error(notAvailable)
    }

    /**
     * Asal `passthrough_json`: UI ka jawab JSON ho toh waisa hi
     * aage; na ho toh raw text ko {"text": ...} me lapet kar.
     * (kotlinx parser bare shabdon ko bhi literal maan leta hai,
     * isliye pehle JSON jaisi shuruaat jaanchte hain — Python ka
     * json.loads bare shabd par fail hota hai.)
     */
    fun passthroughJson(raw: String): String {
        val trimmed = raw.trim()
        val looksJson = trimmed.startsWith("{") || trimmed.startsWith("[") ||
            trimmed.startsWith("\"") || trimmed == "true" || trimmed == "false" ||
            trimmed == "null" || trimmed.toDoubleOrNull() != null
        if (looksJson) {
            try {
                val parsed = Json.parseToJsonElement(raw)
                return Json.encodeToString(JsonElement.serializer(), parsed)
            } catch (e: Exception) {
                // Neeche text wrap par gir jao.
            }
        }
        return encodeJsonElement(buildJsonObject { put("text", raw) })
    }

    /**
     * Asal `user_enabled`: `display.<setting>` wala Appearance
     * switch padho. `displayValue` config se woh setting laata hai
     * (na mile ya padh na sake toh null) — null par `default`
     * lautta hai, taaki shipped-on feature ek transient read
     * galti par gayab na ho.
     */
    fun userEnabled(setting: String, default: Boolean, displayValue: (String) -> Boolean?): Boolean {
        val value = try {
            displayValue(setting)
        } catch (e: Exception) {
            null
        }
        return value ?: default
    }
}

/** JsonObject ko JSON string me badlo (explicit serializer). */
internal fun encodeJsonElement(element: JsonElement): String =
    Json.encodeToString(JsonElement.serializer(), element)
