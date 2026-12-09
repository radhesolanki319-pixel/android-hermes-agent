package com.hermes.agent.agent

import com.hermes.agent.core.SessionDao
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Session ka title khud banana — PARITY_LIST §1.
 *
 * Asal roop: `agent/title_generator.py` — do charan, dono turn ke
 * aham raaste se bahar:
 * 1. **Turant derived title** — pehle message ki pehli line se,
 *    bina model ke, kabhi fail nahi. Model bulane se PEHLE lagta
 *    hai (provider hi na ho toh bhi yahi title rehta hai).
 * 2. **Model upgrade** — pehle exchange ke BAAD background me ek
 *    chhoti model call se behtar title. Model wahi jo session ke
 *    liye chuna gaya hai (turn ka [ResolvedCall]) — **koi default
 *    model yaha set nahi hota** (pakka niyam). §1 auxiliary layer
 *    ([AuxiliaryModels]) lagi ho toh call usi se hokar jati hai:
 *    user ne title ke liye auxiliary model configure kiya ho toh
 *    woh chalega, warna session ka apna model hi (auto route).
 *
 * Provenance asal jaisa `derived < llm < user`: stage 2 sirf
 * stage 1 ko badalta hai, aur user ka rename (SessionManager
 * `user` nishan lagata hai) kisi se nahi badalta. Nishan schema
 * badle bina `sessions.metadataJson` ke `title_source` me rehta
 * hai. Saare kaam fail-open hain — title ki gadbad turn ko kabhi
 * nahi rokti (asal "Auto-title failed (harmless...)" wali soch).
 */
class SessionTitleGenerator(
    private val sessionDao: SessionDao,
    private val openAiClient: OpenAiClient,
    /** §1 auxiliary layer — ho toh title call uski route se jati hai; na ho toh seedha session call. */
    private val auxiliaryModels: AuxiliaryModels? = null
) {

    /**
     * Charan 1 — derived title lagao (sirf jab session ka title
     * abhi khaali ho). Laga title ya null lautata hai.
     */
    suspend fun applyInstantTitle(sessionId: String, userMessage: String): String? {
        val session = sessionDao.getSession(sessionId) ?: return null
        if (!session.title.isNullOrBlank()) return null
        val derived = deriveTitle(userMessage) ?: return null
        sessionDao.updateTitle(sessionId, derived)
        sessionDao.updateMetadata(
            sessionId,
            withTitleSource(session.metadataJson, SOURCE_DERIVED)
        )
        return derived
    }

    /**
     * Charan 2 — model se title upgrade (background se bulaya jata
     * hai; khud kabhi exception nahi phekta). Sirf tab chalti hai
     * jab maujooda title khaali ho ya `derived` darje ka ho.
     */
    suspend fun upgradeTitle(sessionId: String, userMessage: String, resolved: ResolvedCall) {
        try {
            val session = sessionDao.getSession(sessionId) ?: return
            val source = titleSource(session.metadataJson)
            if (!session.title.isNullOrBlank() && source != SOURCE_DERIVED) return
            val title = generateWithModel(userMessage, resolved) ?: return
            // Race jaanch: model call ke dauraan user ne rename kar
            // diya ho toh uska naam jeetega — dobara padh kar dekho.
            val fresh = sessionDao.getSession(sessionId) ?: return
            val freshSource = titleSource(fresh.metadataJson)
            if (!fresh.title.isNullOrBlank() && freshSource != SOURCE_DERIVED) return
            // "Friendly greeting" placeholder hai — asal ki tarah
            // woh `derived` darje par rehta hai taaki agla asal
            // sawal use upgrade kar sake.
            val newSource = if (isProvisionalGreetingTitle(title)) SOURCE_DERIVED else SOURCE_LLM
            sessionDao.updateTitle(sessionId, title)
            sessionDao.updateMetadata(
                sessionId,
                withTitleSource(fresh.metadataJson, newSource)
            )
        } catch (e: Exception) {
            // Fail-open: title na bane toh derived title hi sahi.
        }
    }

    /**
     * Ek chhoti model call se title — asal `generate_title` ka
     * saar: wahi prompt (niyam + examples), input 1000 akshar cap,
     * JSON-only jawab, phir saaf-suthra + rakshak jaanchein.
     */
    private suspend fun generateWithModel(
        userMessage: String,
        resolved: ResolvedCall
    ): String? {
        if (!isTitleableUserMessage(userMessage)) return null
        val snippet = userMessage.take(MAX_TITLE_INPUT_CHARS)
        if (snippet.isBlank()) return null
        // §1 auxiliary route: user ka configure kiya title-model ho
        // toh wahi, warna session ka apna model (auto) — koi
        // default nahi. Route provider/base URL/key nahi badalti.
        val call = auxiliaryModels?.resolveCall(AuxTask.TITLE, resolved) ?: resolved
        val response = openAiClient.chatCompletion(
            baseUrl = call.baseUrl,
            apiKey = call.apiKey,
            request = ChatCompletionRequest(
                model = call.model,
                messages = listOf(
                    ChatMessageDto(role = "system", content = TITLE_PROMPT),
                    ChatMessageDto(role = "user", content = snippet)
                ),
                maxTokens = TITLE_MAX_TOKENS,
                extraBody = titleExtraBody(call)
            )
        )
        val content = response.firstContent() ?: return null
        val title = cleanTitle(extractTitleText(content)) ?: return null
        // Jawab-aakaar rakshak: 12 shabdo se lamba = model ne title
        // ki jagah jawab de diya — kaato mat, reject karo (asal
        // `generate_title` ki answer-shaped guard).
        if (title.split(Regex("\\s+")).size > MAX_TITLE_WORDS) return null
        // Example-echo rakshak: prompt ke apne example title ko
        // hu-ba-hu dohrana = model ne aalsi jawab diya — reject.
        if (isPromptExampleEcho(title)) return null
        return title
    }

    /**
     * Asal `_TITLE_RESPONSE_FORMAT` — JSON schema wala bandobast,
     * taaki jawab sirf `{"title": ...}` aaye. Profile ke extraBody
     * ke saath mila kar (uska koi field nahi mit-ta).
     */
    private fun titleExtraBody(resolved: ResolvedCall): JsonObject = buildJsonObject {
        resolved.extraBody?.let { base ->
            for ((key, value) in base) put(key, value)
        }
        put("response_format", buildJsonObject {
            put("type", "json_schema")
            put("json_schema", buildJsonObject {
                put("name", "session_title")
                put("strict", true)
                put("schema", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("title", buildJsonObject { put("type", "string") })
                    })
                    put("required", buildJsonArray {
                        add(JsonPrimitive("title"))
                    })
                    put("additionalProperties", false)
                })
            })
        })
    }

    companion object {
        const val SOURCE_DERIVED = "derived"
        const val SOURCE_LLM = "llm"
        const val SOURCE_USER = "user"

        /** Model ko diye jane wale text ki hadd (asal MAX_TITLE_INPUT_CHARS). */
        const val MAX_TITLE_INPUT_CHARS = 1000

        /** Derived title ki hadd (asal MAX_DERIVED_TITLE_CHARS). */
        const val MAX_DERIVED_TITLE_CHARS = 48

        /** Isse lamba model title = jawab-aakaar, reject (asal _MAX_TITLE_WORDS). */
        const val MAX_TITLE_WORDS = 12

        /** Title call ka output budget (asal TITLE_MAX_TOKENS). */
        const val TITLE_MAX_TOKENS = 512

        /**
         * Machine ke likhe opener — inpar title nahi banta
         * (asal _MACHINE_PREFIXES ka woh hissa jo Android par
         * banta hai: compaction handoff, runtime/system notes,
         * model-switch nishan).
         */
        private val MACHINE_PREFIXES = listOf(
            "[CONTEXT COMPACTION",
            "[Runtime note:",
            "[System note:",
            "[SYSTEM]",
            "[System: The active model for this chat has changed to "
        )

        /** Prompt ke example titles — inka echo reject hota hai (asal _EXAMPLE_ECHO_REJECT). */
        private val EXAMPLE_ECHO_REJECT = setOf(
            "fix login button on mobile",
            "postgres connection pool exhaustion",
            "code changes"
        )

        private const val PROVISIONAL_GREETING_TITLE = "friendly greeting"

        /**
         * Asal _TITLE_PROMPT_TEMPLATE — examples hu-ba-hu wahi
         * (guard set aur prompt kabhi alag na hon — asal comment).
         */
        private val TITLE_PROMPT: String =
            "You name chat sessions. Given the user's opening message, write a title " +
                "that lets them find this conversation again in a list.\n\n" +
                "Rules:\n" +
                "- 3 to 7 words, sentence case (capitalize only the first word and proper nouns).\n" +
                "- Name what the user wants DONE, not that they asked a question.\n" +
                "- Keep technical terms, filenames, numbers, and error codes exact.\n" +
                "- Drop filler words: the, this, my, a, an.\n" +
                "- No trailing punctuation, no quotes, no tool names, no 'Title:' prefix.\n" +
                "- Never answer the message. Name it.\n" +
                "- Always produce something, even for a bare greeting.\n" +
                "- Write the title in the same language as the user's message.\n" +
                "Good: {\"title\": \"Fix login button on mobile\"}\n" +
                "Good: {\"title\": \"Postgres connection pool exhaustion\"}\n" +
                "Good: {\"title\": \"Friendly greeting\"}\n" +
                "Too vague: {\"title\": \"Code changes\"}\n" +
                "Too long: {\"title\": \"Investigate and fix the issue where the login button " +
                "does not respond on mobile devices\"}\n\n" +
                "Reply with JSON only: {\"title\": \"...\"}"

        /** Machine-opener ya khaali text par title nahi banta (asal is_titleable_user_message ka saar). */
        fun isTitleableUserMessage(userMessage: String): Boolean {
            if (userMessage.isBlank()) return false
            val trimmed = userMessage.trimStart()
            return MACHINE_PREFIXES.none { trimmed.startsWith(it) }
        }

        /**
         * Turant title: pehli arth-bhari line, shabd-seema par
         * kati hui (asal `derive_title`). Kabhi fail nahi.
         */
        fun deriveTitle(userMessage: String): String? {
            if (!isTitleableUserMessage(userMessage)) return null
            var line = userMessage.lineSequence()
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.replace(Regex("\\s+"), " ")
                .orEmpty()
            if (line.length > MAX_DERIVED_TITLE_CHARS) {
                val cut = line.substring(0, MAX_DERIVED_TITLE_CHARS)
                val space = cut.lastIndexOf(' ')
                val base = if (space > MAX_DERIVED_TITLE_CHARS / 2) {
                    cut.substring(0, space)
                } else {
                    cut
                }
                line = base.trimEnd(' ', ',', '.', ';', ':', '—', '-') + "…"
            }
            return line.takeIf { it.isNotBlank() }
        }

        /** Asal `_clean_title` — saaf karo; 80 akshar se lamba kaato; khaali toh null. */
        fun cleanTitle(text: String?): String? {
            if (text == null) return null
            var title = text.replace(Regex("\\s+"), " ").trim().trim('"', '\'')
            if (title.lowercase().startsWith("title:")) {
                title = title.substring("title:".length).trim()
            }
            title = title.trimEnd('.', '!', ',', ';', ':')
            if (title.length > 80) {
                title = title.substring(0, 77).trimEnd() + "..."
            }
            return title.takeIf { it.isNotBlank() }
        }

        /**
         * Asal `_extract_title_text` — pehle sakht JSON, phir
         * dheela `"title": "..."` scan, phir pehli line ka prose.
         * Kata hua JSON-aakaar (band quote/brace na ho) prose
         * fallback me NAHI jata — tukda title nahi banta.
         */
        fun extractTitleText(content: String): String {
            if (content.isBlank()) return ""
            var raw = content.trim()
            val fenced = Regex("^```(?:json)?\\s*(.*?)\\s*```$", RegexOption.DOT_MATCHES_ALL)
                .matchEntire(raw)
            if (fenced != null) raw = fenced.groupValues[1].trim()
            extractJsonTitle(raw)?.let { return it }
            val truncatedStructured = raw.startsWith("{\"") || raw.startsWith("[\"") ||
                raw.startsWith("[{") ||
                (raw.startsWith("```") && raw.countOccurrences("```") % 2 == 1)
            if (truncatedStructured) return ""
            val firstLine = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            return stripTitlePrefix(firstLine).trim('"', '\'')
        }

        /** Sakht JSON parse, phir dheela scan (asal `_extract_json_title`). */
        private fun extractJsonTitle(raw: String): String? {
            try {
                val parsed = Json.parseToJsonElement(raw)
                if (parsed is JsonObject) {
                    val title = parsed["title"]?.jsonPrimitive?.contentOrNull
                    if (title != null) return title.trim()
                }
            } catch (e: Exception) {
                // Dheela scan neeche hai.
            }
            val match = Regex("\"title\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(raw) ?: return null
            val inner = match.groupValues[1]
            return try {
                Json.parseToJsonElement("\"$inner\"").jsonPrimitive.contentOrNull?.trim()
                    ?: inner.trim()
            } catch (e: Exception) {
                inner.trim()
            }
        }

        private fun stripTitlePrefix(text: String): String =
            if (text.lowercase().startsWith("title:")) text.substring(6).trim() else text

        /** "Friendly greeting" placeholder jaanch (asal _is_provisional_greeting_title). */
        fun isProvisionalGreetingTitle(title: String): Boolean {
            val normalized = title.trim()
                .replace(Regex("^[\\W_]+|[\\W_]+$"), "")
                .lowercase()
            return normalized == PROVISIONAL_GREETING_TITLE ||
                normalized == "$PROVISIONAL_GREETING_TITLE in chat"
        }

        /** Prompt ke example ka hu-ba-hu echo (asal _is_prompt_example_echo). */
        fun isPromptExampleEcho(title: String): Boolean {
            val normalized = title.trim()
                .replace(Regex("^[\\W_]+|[\\W_]+$"), "")
                .lowercase()
            return normalized in EXAMPLE_ECHO_REJECT
        }

        /** `metadataJson` se `title_source` padho; na ho/kharab ho toh null. */
        fun titleSource(metadataJson: String): String? = try {
            Json.parseToJsonElement(metadataJson).jsonObject["title_source"]
                ?.jsonPrimitive?.contentOrNull
        } catch (e: Exception) {
            null
        }

        /** `metadataJson` me `title_source` likho (null = hatao); baaki metadata salamat. */
        fun withTitleSource(metadataJson: String, source: String?): String {
            val parsed: JsonObject = try {
                Json.parseToJsonElement(metadataJson).jsonObject
            } catch (e: Exception) {
                buildJsonObject { }
            }
            val merged = buildJsonObject {
                for ((key, value) in parsed) {
                    if (key != "title_source") put(key, value)
                }
                if (source != null) put("title_source", JsonPrimitive(source))
            }
            return Json.encodeToString(JsonObject.serializer(), merged)
        }

        private fun String.countOccurrences(needle: String): Int =
            split(needle).size - 1
    }
}
