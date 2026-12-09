package com.hermes.agent.persona

import android.content.Context
import android.content.SharedPreferences

/**
 * Persona (pehchan) — FINAL_PLAN Kadam 7.
 *
 * Asal roop: root `persona_config.py` (81 lines, poora padha) + SOUL.md
 * (notes/memory-persona §2). Dono roop chalenge taaki bani hui pehchan
 * waisi ki waisi aa jaye:
 * - **Settings** (app ki apni) — naam, user naam, tone, bhasha,
 *   system_brief, SOUL text, Gemini-3-only niyam.
 * - **Import** — `persona.yaml` / `SOUL.md` file se (asal
 *   `~/.hermes/persona.yaml` wala roop). Android par env vars nahi
 *   hote, isliye asal ki env→yaml precedence ki jagah yaha **saaf
 *   import-action** hai: user file chunta hai, values settings me
 *   likh jati hain, uske baad settings hi sach hain.
 *
 * Asal system prompt me pehchan ka kram (`agent/system_prompt.py`
 * `_identity_parts`): **SOUL.md ho toh woh primary**, na ho toh
 * `load_persona().format_identity_prompt()` wala default block.
 * Yahi kram yaha `buildPromptBlock` me hai.
 *
 * Gemini-3-only wala chhupa niyam (`agent/agent_init.py` ~2404):
 * Gemini 1.x/2.x model milte hi 3-series me badal dena. Yaha woh
 * code me chhupa NAHI hai — ek **saaf on/off setting** hai
 * (`geminiOnlyRuleEnabled`, default BAND) jo user band kar sake
 * (FINAL_PLAN §2). Asal niyam [GeminiModelRule] me hai.
 *
 * ⚠️ notes/memory-persona §6 Q4: asal `format_identity_prompt` me
 * `tone` field seedha NAHI ghulta (sirf `system_brief` dikhta hai).
 * Isiliye yaha bhi `formatIdentityPrompt()` hu-ba-hu hai (tone ke
 * bina), aur user ka **badla hua** tone `buildPromptBlock` me alag
 * "Tone: ..." line se judta hai — default tone badle bina waisa hi
 * rehta hai jaisa asal me tha.
 */

/** Bhasha ka tareeka — asal `language_mode` hu-ba-hu. */
enum class LanguageMode(val id: String, val label: String) {
    HINGLISH_NATURAL("hinglish_natural", "Hinglish (natural)"),
    ENGLISH("english", "English"),
    HINDI("hindi", "Hindi");

    companion object {
        fun fromId(id: String?): LanguageMode =
            values().firstOrNull { it.id == id?.trim()?.lowercase() }
                ?: HINGLISH_NATURAL
    }
}

/** Ek pehchan — asal `PersonaConfig` dataclass ka Kotlin roop. */
data class Persona(
    val agentName: String,
    val userName: String,
    val tone: String,
    val languageMode: LanguageMode,
    val systemBrief: String,
    /** SOUL.md ka text — ho toh pehchan ka primary block yahi hoga. */
    val soulText: String = "",
    /** Gemini-3-only niyam — saaf config, default BAND. */
    val geminiOnlyRuleEnabled: Boolean = false
) {
    companion object {
        /** Asal defaults — `persona_config.py` se akshar-dar-akshar. */
        val DEFAULT = Persona(
            agentName = "JARVIS",
            userName = "Boss",
            tone = "witty, sharp, loyal, highly competent autonomous personal AI assistant, direct and proactive",
            languageMode = LanguageMode.HINGLISH_NATURAL,
            systemBrief = "Be direct, sharp, and natural. Match the length of your reply to the weight of the ask. " +
                "No corporate filler or pleasantries. Plain claims over adjectives. " +
                "Support natural Hinglish and Hindi seamlessly when spoken to in Hinglish/Hindi."
        )
    }
}

/**
 * Persona ki settings — saaf SharedPreferences (secret nahi hai).
 * User ki saved persona kabhi khud reset nahi hoti: sirf settings se
 * badlegi, ya user ke "Defaults wapas lao" par (FINAL_PLAN §3b ka niyam
 * provider/key par bhi, persona par bhi).
 */
class PersonaStore(
    private val context: Context,
    private val prefsName: String = PREFS_NAME
) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    }

    fun load(): Persona = Persona(
        agentName = prefs.getString(KEY_AGENT_NAME, null)
            ?.takeIf { it.isNotBlank() } ?: Persona.DEFAULT.agentName,
        userName = prefs.getString(KEY_USER_NAME, null)
            ?.takeIf { it.isNotBlank() } ?: Persona.DEFAULT.userName,
        tone = prefs.getString(KEY_TONE, null)
            ?.takeIf { it.isNotBlank() } ?: Persona.DEFAULT.tone,
        languageMode = LanguageMode.fromId(prefs.getString(KEY_LANGUAGE_MODE, null)),
        systemBrief = prefs.getString(KEY_SYSTEM_BRIEF, null)
            ?.takeIf { it.isNotBlank() } ?: Persona.DEFAULT.systemBrief,
        soulText = prefs.getString(KEY_SOUL_TEXT, null).orEmpty(),
        geminiOnlyRuleEnabled = prefs.getBoolean(
            KEY_GEMINI_ONLY_RULE, Persona.DEFAULT.geminiOnlyRuleEnabled
        )
    )

    fun save(persona: Persona) {
        prefs.edit()
            .putString(KEY_AGENT_NAME, persona.agentName.trim())
            .putString(KEY_USER_NAME, persona.userName.trim())
            .putString(KEY_TONE, persona.tone.trim())
            .putString(KEY_LANGUAGE_MODE, persona.languageMode.id)
            .putString(KEY_SYSTEM_BRIEF, persona.systemBrief.trim())
            .putString(KEY_SOUL_TEXT, persona.soulText.trim())
            .putBoolean(KEY_GEMINI_ONLY_RULE, persona.geminiOnlyRuleEnabled)
            .apply()
    }

    /** Sirf user ke bole par — saari fields asal defaults par. */
    fun resetToDefaults() = save(Persona.DEFAULT)

    companion object {
        /** Default profile ki prefs file — profile-wise naam [ProfileRegistry] deta hai (§4). */
        const val PREFS_NAME = "hermes_persona"
        private const val KEY_AGENT_NAME = "agent_name"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_TONE = "tone"
        private const val KEY_LANGUAGE_MODE = "language_mode"
        private const val KEY_SYSTEM_BRIEF = "system_brief"
        private const val KEY_SOUL_TEXT = "soul_text"
        private const val KEY_GEMINI_ONLY_RULE = "gemini_only_rule"
    }
}

/** `persona.yaml` ka chhota scalar parser — sirf `key: value` roop. */
object PersonaYaml {

    /** Text se scalar map — galat/khaali file par khaali map (crash nahi). */
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var currentKey: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd()
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            if (line.trim() == "---" || line.trim() == "...") continue
            // Aage badhti hui line (indent wali) — pichli value se judti hai.
            if ((line.startsWith(" ") || line.startsWith("\t")) && currentKey != null) {
                val prev = out[currentKey].orEmpty()
                out[currentKey] = (prev + " " + line.trim()).trim()
                continue
            }
            val colon = line.indexOf(':')
            if (colon < 0) {
                currentKey = null
                continue
            }
            val key = line.substring(0, colon).trim()
            if (key.isEmpty()) {
                currentKey = null
                continue
            }
            val value = unquote(line.substring(colon + 1).trim())
            out[key] = value
            currentKey = key
        }
        return out
    }

    /** Persona ko `persona.yaml` roop me — backup/share ke liye. */
    fun export(persona: Persona): String = buildString {
        appendLine("assistant_name: ${quote(persona.agentName)}")
        appendLine("user_name: ${quote(persona.userName)}")
        appendLine("tone: ${quote(persona.tone)}")
        appendLine("language_mode: ${persona.languageMode.id}")
        appendLine("system_brief: ${quote(persona.systemBrief)}")
        if (persona.soulText.isNotBlank()) {
            appendLine("soul_text: ${quote(persona.soulText)}")
        }
        appendLine("gemini_only_rule: ${persona.geminiOnlyRuleEnabled}")
    }

    private fun unquote(value: String): String {
        if (value.length >= 2) {
            val first = value.first()
            val last = value.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length - 1)
            }
        }
        return value
    }

    private fun quote(value: String): String {
        // Quote sirf tab jab zaroori ho — saaf YAML, aasan padhne ke liye.
        if (value.contains(':') || value.contains('#') || value.startsWith(" ") ||
            value.contains('\n')
        ) {
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n") + "\""
        }
        return value
    }
}

class PersonaManager(
    private val context: Context,
    prefsName: String = PersonaStore.PREFS_NAME
) {

    private val store = PersonaStore(context, prefsName)

    /** Rakhi hui persona — na ho toh asal defaults. */
    fun load(): Persona = store.load()

    fun save(persona: Persona) = store.save(persona)

    fun resetToDefaults(): Persona {
        store.resetToDefaults()
        return Persona.DEFAULT
    }

    /**
     * `persona.yaml` file ka text import karo — mile hue keys hi
     * badalte hain, baaki settings waisi ki waisi rehti hain.
     * Asal keys: assistant_name, user_name, tone, language_mode,
     * system_brief. `soul_text` bhi chalta hai (SOUL.md ka text).
     */
    fun importPersonaYaml(text: String): Persona {
        val data = PersonaYaml.parse(text)
        val current = store.load()
        val updated = current.copy(
            agentName = data["assistant_name"]?.takeIf { it.isNotBlank() }
                ?: current.agentName,
            userName = data["user_name"]?.takeIf { it.isNotBlank() }
                ?: current.userName,
            tone = data["tone"]?.takeIf { it.isNotBlank() } ?: current.tone,
            languageMode = data["language_mode"]?.let { LanguageMode.fromId(it) }
                ?: current.languageMode,
            systemBrief = data["system_brief"]?.takeIf { it.isNotBlank() }
                ?: current.systemBrief,
            soulText = data["soul_text"]?.takeIf { it.isNotBlank() }
                ?: current.soulText,
            geminiOnlyRuleEnabled = data["gemini_only_rule"]
                ?.equals("true", ignoreCase = true)
                ?: current.geminiOnlyRuleEnabled
        )
        store.save(updated)
        return updated
    }

    /** SOUL.md ka text import karo — yeh pehchan ka primary block banega. */
    fun importSoulMd(text: String): Persona {
        val updated = store.load().copy(soulText = text.trim())
        store.save(updated)
        return updated
    }

    /**
     * Pehchan wala prompt-block — har turn ke system prompt ki neev.
     * Asal kram (`_identity_parts`): SOUL.md ho toh woh, warna
     * `formatIdentityPrompt()`. User ka badla hua tone alag line se
     * judta hai (default tone par kuch nahi judta — §6 Q4 wali baat).
     */
    fun buildPromptBlock(persona: Persona): String {
        val base = persona.soulText.takeIf { it.isNotBlank() }
            ?: formatIdentityPrompt(persona)
        if (persona.tone.isBlank() || persona.tone == Persona.DEFAULT.tone) {
            return base
        }
        return "$base\nTone: ${persona.tone}"
    }

    /**
     * `PersonaConfig.format_identity_prompt()` ka hu-ba-hu port —
     * bhasha-hidayat samet, akshar-dar-akshar.
     */
    fun formatIdentityPrompt(persona: Persona): String {
        val langDirective = when (persona.languageMode) {
            LanguageMode.HINGLISH_NATURAL ->
                " You have native fluency in natural Hinglish and conversational Hindi/English; " +
                    "speak naturally like a close partner, never forced or robotic."
            LanguageMode.HINDI ->
                " Speak primarily in clear and natural conversational Hindi."
            LanguageMode.ENGLISH -> ""
        }
        return "You are ${persona.agentName}, a deeply capable, loyal, and proactive personal AI assistant " +
            "created specifically for ${persona.userName}. ${persona.systemBrief}$langDirective " +
            "You run natively on the user's personal hardware with zero unnecessary background overhead."
    }
}
