package com.hermes.agent.memory.byterover

import android.util.Log
import com.hermes.agent.memory.MemoryProvider
import com.hermes.agent.memory.MemoryProviderConfigField
import com.hermes.agent.memory.MemoryProviderInit
import com.hermes.agent.memory.MemoryTurnAuthor
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.tools.ToolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * ByteRover memory provider — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/byterover/__init__.py` ka
 * `ByteRoverMemoryProvider` — persistent memory `brv` CLI ke
 * zariye (hierarchical context tree, tiered retrieval:
 * fuzzy text → LLM-driven search), local-first aur optional
 * cloud sync (`BRV_API_KEY`) ke saath. Saara asal vyavhaar
 * [BrvCliClient] se chalta hai — asal me koi HTTP API hai hi
 * nahi; teen "endpoints" CLI subcommands hain (query /
 * curate / status) aur unki shakal/timeout yaha hu-ba-hu
 * rakhe gaye hain.
 *
 * Config asal me `memory.byterover` block se aati hai
 * (purani `memory.provider_config` wali fallback Android par
 * nahi hai — ProviderConfigStore sirf byterover block deta
 * hai); `auto_extract` construction par snapshot banta hai,
 * asal ki tarah. Cloud chaabi config block me NAHI rehti:
 * asal me woh secret scope / `BRV_API_KEY` env se aati hai —
 * Android par [apiKeyLoader] use ProviderKeyStore ke
 * Keystore-encrypted hisse se deta hai (user ki rakhi hui
 * key; kabhi hardcoded nahi). Key optional hai (sirf cloud
 * sync ke liye) — uplabdhata asal ki tarah sirf `brv` CLI
 * ke milne par hai.
 *
 * Background curate asal `spawn_context_thread` ki jagah is
 * provider ke apne coroutine scope par chalta hai (contract
 * ka Android niyam); sync_turn ka "pichhla sync khatm hone
 * ka intezaar (5s tak)" wala vyavhaar bhi rakha hai.
 */
class ByteRoverMemoryProvider(
    private val config: Map<String, String> = emptyMap(),
    private val apiKeyLoader: () -> String? = { null },
    private val apiKeySaver: ((String?) -> Unit)? = null,
    private val configSaver: ((Map<String, String>) -> Unit)? = null,
    homeDir: File? = null
) : MemoryProvider {

    private val client = BrvCliClient(homeDir, apiKeyLoader)

    /** Asal `_auto_extract` — config se coerce kiya hua, default true. */
    private val autoExtract: Boolean = coerceBool(config["auto_extract"], default = true)

    /** Provider ka apna background scope (asal context-thread ka roop). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cwd: File? = null

    @Volatile
    private var sessionId: String = ""

    @Volatile
    private var turnCount: Int = 0

    @Volatile
    private var syncJob: Job? = null

    override val name: String = "byterover"

    /** Asal is_available: brv CLI mila ya nahi — koi network call nahi. */
    override fun isAvailable(): Boolean = client.resolveBrvPath() != null

    override fun unavailableReason(): String =
        if (isAvailable()) "" else "brv CLI not found. Install: npm install -g byterover-cli"

    override fun getConfigSchema(): List<MemoryProviderConfigField> = listOf(
        MemoryProviderConfigField(
            key = "api_key",
            description = "ByteRover API key (optional, for cloud sync)",
            secret = true,
            envVar = "BRV_API_KEY",
            url = "https://app.byterover.dev"
        ),
        MemoryProviderConfigField(
            key = "auto_extract",
            description = "Automatically curate completed turns and compression/memory hooks",
            default = "true",
            choices = listOf("true", "false")
        )
    )

    override suspend fun initialize(sessionId: String, init: MemoryProviderInit) {
        val dir = File(init.hermesHome, BrvCliClient.BYTEROVER_DIR_NAME)
        try {
            dir.mkdirs()
        } catch (e: Exception) {
            Log.d(TAG, "ByteRover cwd mkdirs fail: ${e.message}")
        }
        cwd = dir
        this.sessionId = sessionId
        turnCount = 0
    }

    override fun systemPromptBlock(): String {
        if (client.resolveBrvPath() == null) return ""
        return "# ByteRover Memory\n" +
            "Active. Persistent knowledge tree with hierarchical context.\n" +
            "Use brv_query to search past knowledge, brv_curate to store important facts, brv_status to check state."
    }

    /**
     * Asal prefetch: brv query synchronously chalti hai (10s
     * tak block) taaki context pehle LLM call se pehle taiyaar
     * ho; chhota sawal ya patla natija → khaali.
     */
    override fun prefetch(query: String, sessionId: String): String {
        if (query.isEmpty() || query.trim().length < MIN_QUERY_LEN) return ""
        val result = client.query(query, cwd)
        val output = if (result.success) result.output.trim() else ""
        return if (output.length > MIN_OUTPUT_LEN) "## ByteRover Context\n$output" else ""
    }

    /** Asal queue_prefetch: no-op — prefetch turn-start par synchronously chalta hai. */
    override fun queuePrefetch(query: String, sessionId: String) {
    }

    /**
     * Asal sync_turn: poora turn background me curate hota
     * hai (non-blocking); sirf substantive turns. Pichhla
     * sync chal raha ho toh 5s tak intezaar — curate pile-up
     * na ho.
     */
    override fun syncTurn(
        userContent: String,
        assistantContent: String,
        sessionId: String,
        messages: List<ChatMessageDto>?,
        turnAuthor: MemoryTurnAuthor?
    ) {
        turnCount += 1
        if (!autoExtractEnabled("sync_turn")) return
        if (userContent.trim().length < MIN_QUERY_LEN) return
        val previous = syncJob
        if (previous != null && previous.isActive) {
            try {
                runBlocking {
                    withTimeoutOrNull(SYNC_JOIN_TIMEOUT_MS) { previous.join() }
                }
            } catch (e: Exception) {
                Log.d(TAG, "ByteRover sync join fail: ${e.message}")
            }
        }
        val content = "User: ${userContent.take(MAX_TURN_PART_CHARS)}\n" +
            "Assistant: ${assistantContent.take(MAX_TURN_PART_CHARS)}"
        syncJob = curateInBackground(content, what = "sync")
    }

    /** Asal on_memory_write: built-in memory likhai ka aaina ByteRover me. */
    override fun onMemoryWrite(
        action: String,
        target: String,
        content: String,
        metadata: Map<String, String>
    ) {
        if (!autoExtractEnabled("memory mirror")) return
        if (action != "add" && action != "replace") return
        if (content.isEmpty()) return
        val label = if (target == "user") "User profile" else "Agent memory"
        curateInBackground("[$label] $content", what = "memory mirror")
    }

    /**
     * Asal on_pre_compress: compression se pehle aakhri 10
     * user/assistant messages ki khaas baatein curate kar do;
     * jawab hamesha khaali (asal bhi "" deta hai).
     */
    override fun onPreCompress(messages: List<ChatMessageDto>): String {
        if (!autoExtractEnabled("pre-compression flush")) return ""
        if (messages.isEmpty()) return ""
        val parts = ArrayList<String>()
        for (msg in messages.takeLast(PRE_COMPRESS_MESSAGE_COUNT)) {
            if (msg.role != "user" && msg.role != "assistant") continue
            val content = msg.content ?: continue
            if (content.isBlank()) continue
            parts += "${msg.role}: ${content.take(PRE_COMPRESS_PART_CHARS)}"
        }
        if (parts.isNotEmpty()) {
            curateInBackground(
                "[Pre-compression context]\n" + parts.joinToString("\n"),
                what = "pre-compression flush",
                onDone = "ByteRover pre-compression flush: ${parts.size} messages"
            )
        }
        return ""
    }

    override fun getToolSchemas(): List<String> = listOf(
        ByteRoverSchemas.querySchemaJson,
        ByteRoverSchemas.curateSchemaJson,
        ByteRoverSchemas.statusSchemaJson
    )

    /**
     * Asal handle_tool_call + `_TOOLS` table: har tool ka
     * (zaroori arg, fail-sandesh, run, on_ok) chauka yahi
     * bandha hai. Safal natija asal dict-roop JSON me; galti
     * asal `tool_error` roop {"error": "..."} me.
     */
    override suspend fun handleToolCall(toolName: String, argsJson: String): String {
        val spec = TOOL_SPECS[toolName] ?: return toolError("Unknown tool: $toolName")
        val args = ToolJson.parseArgs(argsJson)
        val value = if (spec.argKey != null) {
            val argValue = with(ToolJson) { args.string(spec.argKey) }
            if (argValue.isNullOrEmpty()) {
                return toolError("${spec.argKey} is required")
            }
            argValue
        } else {
            null
        }
        val result = spec.run(this, value)
        return if (result.success) {
            encodeJson(spec.onOk(result.output))
        } else {
            toolError(if (result.error.isNotEmpty()) result.error else spec.failMessage)
        }
    }

    /**
     * Asal shutdown: chal raha sync 10s tak khatm hone do,
     * phir background scope band.
     */
    override fun shutdown() {
        val job = syncJob
        if (job != null && job.isActive) {
            try {
                runBlocking {
                    withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT_MS) { job.join() }
                }
            } catch (e: Exception) {
                Log.d(TAG, "ByteRover shutdown join fail: ${e.message}")
            }
        }
        scope.cancel()
    }

    /**
     * Setup values likho — asal host vyavhaar ka roop: secret
     * field (api_key) Keystore taraf jata hai ([apiKeySaver]),
     * baaki (auto_extract) provider ki config me
     * ([configSaver]). Khaali api_key = key mitana.
     */
    override fun saveConfig(values: Map<String, String>, hermesHome: File) {
        if (values.containsKey("api_key")) {
            apiKeySaver?.invoke(values["api_key"]?.takeIf { it.isNotBlank() })
        }
        val plain = LinkedHashMap<String, String>()
        for (key in PLAIN_CONFIG_KEYS) {
            val value = values[key]
            if (value != null) plain[key] = value
        }
        if (plain.isNotEmpty()) {
            configSaver?.invoke(plain)
        }
    }

    // ------------------------------------------------------------------
    // Andar ke hisse — asal _query/_curate/_curate_in_background.
    // ------------------------------------------------------------------

    private fun queryBrv(query: String): BrvCliClient.BrvResult = client.query(query, cwd)

    private fun curateBrv(content: String): BrvCliClient.BrvResult = client.curate(content, cwd)

    private fun statusBrv(): BrvCliClient.BrvResult = client.status(cwd)

    /**
     * Background curate — asal `_curate_in_background`:
     * nakamiyabi sirf debug log me, kabhi upar nahi uthti.
     */
    private fun curateInBackground(
        content: String,
        what: String,
        onDone: String? = null
    ): Job = scope.launch {
        try {
            curateBrv(content)
            if (onDone != null) {
                Log.i(TAG, onDone)
            }
        } catch (e: Exception) {
            Log.d(TAG, "ByteRover $what failed: ${e.message}")
        }
    }

    /** Asal `_auto_extract_enabled` — band ho toh debug khabar ke saath false. */
    private fun autoExtractEnabled(what: String): Boolean {
        if (!autoExtract) {
            Log.d(TAG, "ByteRover $what skipped (auto_extract disabled)")
        }
        return autoExtract
    }

    private fun encodeJson(element: JsonElement): String =
        Json.encodeToString(JsonElement.serializer(), element)

    /** Asal tool_error: {"error": "..."} — error body 2048 akshar par bandha. */
    private fun toolError(message: String): String {
        val bounded = if (message.length <= MAX_TOOL_ERROR_CHARS) {
            message
        } else {
            message.substring(0, MAX_TOOL_ERROR_CHARS) + "… [truncated]"
        }
        return encodeJson(buildJsonObject { put("error", bounded) })
    }

    /** Ek tool ka chauka — asal `_TOOLS` table ki ek pankti. */
    private class ToolSpec(
        val argKey: String?,
        val failMessage: String,
        val run: (ByteRoverMemoryProvider, String?) -> BrvCliClient.BrvResult,
        val onOk: (String) -> JsonObject
    )

    companion object {
        private const val TAG = "ByteRoverMemory"

        /** Asal _MIN_QUERY_LEN — isse chhota sawal/turn shor hai. */
        private const val MIN_QUERY_LEN: Int = 10

        /** Asal _MIN_OUTPUT_LEN — isse patli output khaali mani jati hai. */
        private const val MIN_OUTPUT_LEN: Int = 20

        /** Asal sync_turn ki 2000-akshar katauti (user/assistant dono par). */
        private const val MAX_TURN_PART_CHARS: Int = 2000

        /** Asal _format_query_output ki 8000-akshar katauti. */
        private const val MAX_QUERY_OUTPUT_CHARS: Int = 8000

        /** Asal on_pre_compress: aakhri 10 messages, har ek 500 akshar tak. */
        private const val PRE_COMPRESS_MESSAGE_COUNT: Int = 10
        private const val PRE_COMPRESS_PART_CHARS: Int = 500

        /** Asal sync_turn ka join timeout (5.0s) aur shutdown ka (10.0s), ms me. */
        private const val SYNC_JOIN_TIMEOUT_MS: Long = 5000
        private const val SHUTDOWN_JOIN_TIMEOUT_MS: Long = 10000

        /** Asal _MAX_TOOL_ERROR_CHARS (tools.registry ka bound). */
        private const val MAX_TOOL_ERROR_CHARS: Int = 2048

        /** saveConfig ke woh keys jo config block me jate hain (secret alag). */
        private val PLAIN_CONFIG_KEYS: List<String> = listOf("auto_extract")

        private val TRUE_WORDS: Set<String> = setOf("1", "true", "yes", "on")
        private val FALSE_WORDS: Set<String> = setOf("0", "false", "no", "off")

        /**
         * Asal `_coerce_bool` ka string roop: jaane-hue shabd
         * parse hote hain, baaki sab par default. (Asal bool/
         * number bhi leta hai — Android config map string-only
         * hai, isliye wahi hisa yaha chahiye.)
         */
        fun coerceBool(value: String?, default: Boolean): Boolean {
            val normalized = value?.trim()?.lowercase() ?: return default
            return if (normalized in TRUE_WORDS) {
                true
            } else if (normalized in FALSE_WORDS) {
                false
            } else {
                default
            }
        }

        /** Asal `_TOOLS` — tool naam → (arg, fail-sandesh, run, on_ok). */
        private val TOOL_SPECS: Map<String, ToolSpec> = mapOf(
            ByteRoverSchemas.QUERY_NAME to ToolSpec(
                argKey = "query",
                failMessage = "Query failed",
                run = { provider, value -> provider.queryBrv(value ?: "") },
                onOk = { output ->
                    buildJsonObject { put("result", formatQueryResultText(output)) }
                }
            ),
            ByteRoverSchemas.CURATE_NAME to ToolSpec(
                argKey = "content",
                failMessage = "Curate failed",
                run = { provider, value -> provider.curateBrv(value ?: "") },
                onOk = { _ -> buildJsonObject { put("result", "Memory curated successfully.") } }
            ),
            ByteRoverSchemas.STATUS_NAME to ToolSpec(
                argKey = null,
                failMessage = "Status check failed",
                run = { provider, _ -> provider.statusBrv() },
                onOk = { output -> buildJsonObject { put("status", output) } }
            )
        )

        /** Asal `_format_query_output` ka result-text hissa (companion se bandha hua). */
        private fun formatQueryResultText(output: String): String {
            val trimmed = output.trim()
            if (trimmed.length < MIN_OUTPUT_LEN) return "No relevant memories found."
            return if (trimmed.length > MAX_QUERY_OUTPUT_CHARS) {
                trimmed.substring(0, MAX_QUERY_OUTPUT_CHARS) + "\n\n[... truncated]"
            } else {
                trimmed
            }
        }
    }
}
