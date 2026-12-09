package com.hermes.agent.memory.retaindb

import android.util.Log
import android.webkit.MimeTypeMap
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLConnection
import java.time.Instant

/**
 * RetainDB memory provider — PARITY_LIST §3.
 *
 * Asal roop: `plugins/memory/retaindb/__init__.py` ka
 * `RetainDBMemoryProvider` — cloud memory asal HTTP REST
 * API se (ByteRover ke CLI roop se bilkul alag): semantic
 * search + profile, context overlay, dialectic (user
 * synthesis) + agent self-model prefetch, durable SQLite
 * write-behind queue ([RetainDbWriteQueue]), aur shared
 * file store ke tools. Saara wire vyavhaar [RetainDbClient]
 * me hai; yaha provider ka jeevan-chakkar hai.
 *
 * Config asal ki tarah teeno hisso se banti hai, Android
 * roop me: API key sirf user ki rakhi hui Keystore chaabi
 * ([apiKeyLoader] — asal scoped secret `RETAINDB_API_KEY`
 * ka roop; kabhi hardcoded nahi, kabhi config block me
 * nahi); `base_url`/`project` [config] block se (asal
 * config.yaml `memory.retaindb` ka roop). Uplabdhata asal
 * ki tarah SIRF key ke hone par hai — koi network jaanch
 * nahi. Project ka fallback asal wala hai: config na ho
 * toh hermes home ke profile naam se `hermes-<naam>`,
 * default home par "default" (Android ka default home
 * filesDir hai — uska naam "files" asal ".hermes" ki
 * jagah ka chinh hai, isliye waha bhi "default").
 *
 * SOUL seed: asal initialize hermes home ki `SOUL.md`
 * file padh kar agent identity seed karta hai. Android
 * par SOUL ka text aam taur par PersonaManager me rehta
 * hai (file nahi banti), isliye file na mile toh
 * [soulTextLoader] wahi text deta hai (HermesApp wiring) —
 * maksad asal wala hi hai: user ki SOUL pehchan seed ho.
 *
 * Prefetch asal ki tarah teen background jobs hain
 * (context / dialectic / agent-model) jo turn-end par
 * [queuePrefetch] se chalte hain aur agle turn ke
 * [prefetch] se khaye jate hain; pichhla batch chal raha
 * ho toh naya batch nahi banta. Background kaam provider
 * ke apne coroutine scope par hai (contract ka Android
 * niyam; asal `spawn_context_thread` ki jagah).
 *
 * Ek jaan-bujh kar farak: asal `on_memory_write` mirror
 * add_memory ko synchronously (5s timeout) chalata hai;
 * Android par woh provider scope par background me jata
 * hai taaki memory-tool ki call network par na atke
 * (ByteRover wale Android roop jaisa). Natija wahi hai —
 * mirror likhai RetainDB tak pahunchti hai, galti sirf
 * debug log me.
 */
class RetainDbMemoryProvider(
    private val config: Map<String, String> = emptyMap(),
    private val apiKeyLoader: () -> String? = { null },
    private val apiKeySaver: ((String?) -> Unit)? = null,
    private val configSaver: ((Map<String, String>) -> Unit)? = null,
    private val soulTextLoader: () -> String? = { null }
) : MemoryProvider {

    /** Provider ka apna background scope (asal context-threads ka roop). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var client: RetainDbClient? = null

    @Volatile
    private var writeQueue: RetainDbWriteQueue? = null

    @Volatile
    private var userId: String = "default"

    @Volatile
    private var sessionId: String = ""

    @Volatile
    private var agentId: String = "hermes"

    @Volatile
    private var hermesHome: File? = null

    /** Prefetch caches — asal ke teen cache kheton ka roop; [cacheLock] inki rakhwali karta hai. */
    private val cacheLock = Any()
    private var contextResult: String = ""
    private var dialecticResult: String = ""
    private var agentModelCache: JsonObject? = null

    /** Pichhle prefetch batch ke jobs — naya batch inse takraaye nahi. */
    @Volatile
    private var prefetchJobs: List<Job> = emptyList()

    override val name: String = "retaindb"

    /** Asal is_available: sirf RETAINDB_API_KEY ka hona — network jaanch nahi. */
    override fun isAvailable(): Boolean {
        val key = apiKeyLoader()
        return !key.isNullOrEmpty()
    }

    override fun getConfigSchema(): List<MemoryProviderConfigField> = listOf(
        MemoryProviderConfigField(
            key = "api_key",
            description = "RetainDB API key",
            secret = true,
            required = true,
            envVar = "RETAINDB_API_KEY",
            url = "https://retaindb.com"
        ),
        MemoryProviderConfigField(
            key = "base_url",
            description = "API endpoint",
            default = DEFAULT_BASE_URL
        ),
        MemoryProviderConfigField(
            key = "project",
            description = "Project identifier (optional — uses 'default' project if not set)",
            default = ""
        )
    )

    override suspend fun initialize(sessionId: String, init: MemoryProviderInit) {
        // Gair-secret hisse: config block → default (asal env → config.yaml → default ka Android roop).
        val cfgBaseUrl = config["base_url"]?.trim().orEmpty()
        val baseUrl = cfgBaseUrl.ifEmpty { DEFAULT_BASE_URL }.replace(Regex("/+$"), "")
        // Project: config → hermes-<profile> → "default" (asal kram).
        var project = config["project"]?.trim().orEmpty()
        if (project.isEmpty()) {
            val profileName = init.hermesHome.name
            val isDefaultHome = profileName.isEmpty() || profileName == ".hermes" ||
                profileName == DEFAULT_HOME_DIR_NAME
            project = if (isDefaultHome) "default" else "hermes-$profileName"
        }
        val newClient = RetainDbClient(apiKeyLoader().orEmpty(), baseUrl, project)
        client = newClient
        this.sessionId = sessionId
        this.userId = init.userId?.takeIf { it.isNotEmpty() } ?: "default"
        this.agentId = init.agentIdentity?.takeIf { it.isNotEmpty() } ?: "hermes"
        this.hermesHome = init.hermesHome
        writeQueue = RetainDbWriteQueue(newClient, File(init.hermesHome, QUEUE_DB_NAME))
        // SOUL.md se agent identity seed — background me (asal spawn_context_thread).
        val soul = readSoulText(init.hermesHome)
        if (soul.isNotEmpty()) {
            val seedAgentId = this.agentId
            scope.launch {
                quiet("soul seed") {
                    newClient.seedAgentIdentity(seedAgentId, soul, source = "soul_md")
                }
            }
        }
    }

    override fun systemPromptBlock(): String {
        val project = client?.project ?: "retaindb"
        return "# RetainDB Memory\nActive. Project: $project.\n" +
            "Use retaindb_search to find memories, retaindb_remember to store facts, " +
            "retaindb_profile for a user overview, retaindb_context for current-task context."
    }

    /**
     * Asal queue_prefetch: teen background jobs (context /
     * dialectic / agent-model). Pichhla batch chal raha ho
     * toh pehle 2s-2s intezaar; phir bhi chal raha ho toh
     * naya batch chhod do (asal niyam).
     */
    override fun queuePrefetch(query: String, sessionId: String) {
        val activeClient = client ?: return
        val previous = prefetchJobs
        if (previous.isNotEmpty()) {
            try {
                runBlocking {
                    for (job in previous) {
                        withTimeoutOrNull(PREFETCH_JOIN_TIMEOUT_MS) { job.join() }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "RetainDB prefetch join fail: ${e.message}")
            }
            val anyAlive = previous.any { it.isActive }
            if (anyAlive) {
                Log.d(TAG, "RetainDB prefetch still running; skipping new batch")
                return
            }
        }
        val jobs = ArrayList<Job>(3)
        jobs += scope.launch {
            val value = quiet("context prefetch") { contextOverlay(query) }
            if (value != null) {
                val contextText = (value["context"] as? JsonPrimitive)?.contentOrNull ?: ""
                synchronized(cacheLock) { contextResult = contextText }
            }
        }
        jobs += scope.launch {
            val value = quiet("dialectic prefetch") {
                val payload = activeClient.askUser(
                    userId, query, reasoningLevel = reasoningLevel(query)
                )
                answerText(payload)
            }
            if (value != null) {
                synchronized(cacheLock) { dialecticResult = value }
            }
        }
        jobs += scope.launch {
            val value = quiet("agent model prefetch") {
                val payload = activeClient.getAgentModel(agentId)
                val obj = payload as? JsonObject
                if (obj != null && memoryCountOf(obj) > 0) obj else null
            }
            if (value != null) {
                synchronized(cacheLock) { agentModelCache = value }
            }
        }
        prefetchJobs = jobs
    }

    /** Asal prefetch: caches khao (aur khaali kar do) aur block banao. */
    override fun prefetch(query: String, sessionId: String): String {
        val context: String
        val dialectic: String
        val model: JsonObject?
        synchronized(cacheLock) {
            context = contextResult
            dialectic = dialecticResult
            model = agentModelCache
            contextResult = ""
            dialecticResult = ""
            agentModelCache = null
        }
        val modelLines = ArrayList<String>()
        if (model != null && memoryCountOf(model) > 0) {
            for (field in AGENT_MODEL_FIELD_ORDER) {
                val value = model[field] ?: continue
                if (!isTruthy(value)) continue
                when (field) {
                    "persona" -> modelLines.add("Persona: ${renderValue(value)}")
                    "persistent_instructions" -> {
                        val items = value as? JsonArray
                        if (items != null) {
                            val lines = items.joinToString("\n") { item -> "- ${renderValue(item)}" }
                            modelLines.add("Instructions:\n$lines")
                        } else {
                            modelLines.add("Instructions:\n- ${renderValue(value)}")
                        }
                    }
                    "working_style" -> modelLines.add("Working style: ${renderValue(value)}")
                }
            }
        }
        val parts = ArrayList<String>()
        if (context.isNotEmpty()) parts.add(context)
        if (dialectic.isNotEmpty()) parts.add("[RetainDB User Synthesis]\n$dialectic")
        if (modelLines.isNotEmpty()) {
            parts.add("[RetainDB Agent Self-Model]\n" + modelLines.joinToString("\n"))
        }
        return parts.joinToString("\n\n")
    }

    /**
     * Asal sync_turn: poora turn durable queue me — turant
     * wapas, bhejna writer thread ka kaam hai.
     */
    override fun syncTurn(
        userContent: String,
        assistantContent: String,
        sessionId: String,
        messages: List<ChatMessageDto>?,
        turnAuthor: MemoryTurnAuthor?
    ) {
        val activeQueue = writeQueue ?: return
        if (userContent.isEmpty()) return
        val now = Instant.now().toString()
        val turnMessages = buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", userContent)
                put("timestamp", now)
            })
            add(buildJsonObject {
                put("role", "assistant")
                put("content", assistantContent)
                put("timestamp", now)
            })
        }
        val effectiveSessionId = if (sessionId.isNotEmpty()) sessionId else this.sessionId
        activeQueue.enqueue(userId, effectiveSessionId, turnMessages)
    }

    override fun getToolSchemas(): List<String> = RetainDbSchemas.allSchemaJson

    /**
     * Asal handle_tool_call + `_dispatch`: pehle
     * "not initialized" jaanch, phir `_TOOLS` table —
     * agyaat tool aur ghayab zaroori arg dono
     * {"error": ...} natije hain (exception nahi);
     * asal exception → tool_error usi sandesh ke saath.
     */
    override suspend fun handleToolCall(toolName: String, argsJson: String): String {
        if (client == null) {
            return toolError("RetainDB not initialized")
        }
        val args = ToolJson.parseArgs(argsJson)
        return try {
            val result = withContext(Dispatchers.IO) { dispatch(toolName, args) }
            encodeJson(result)
        } catch (e: Exception) {
            toolError(e.message ?: e.toString())
        }
    }

    /** Asal on_memory_write: built-in "add" likhai ka aaina RetainDB me. */
    override fun onMemoryWrite(
        action: String,
        target: String,
        content: String,
        metadata: Map<String, String>
    ) {
        if (action != "add" || content.isEmpty()) return
        val activeClient = client ?: return
        val memoryType = if (target == "user") "preference" else "factual"
        val mirrorUserId = userId
        val mirrorSessionId = sessionId
        scope.launch {
            quiet("memory mirror") {
                activeClient.addMemory(mirrorUserId, mirrorSessionId, content, memoryType = memoryType)
            }
        }
    }

    /** Asal shutdown: prefetch jobs ka intezaar, phir queue band. */
    override fun shutdown() {
        val jobs = prefetchJobs
        prefetchJobs = emptyList()
        if (jobs.isNotEmpty()) {
            try {
                runBlocking {
                    for (job in jobs) {
                        withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT_MS) { job.join() }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "RetainDB shutdown join fail: ${e.message}")
            }
        }
        val queueToClose = writeQueue
        writeQueue = null
        client = null
        queueToClose?.shutdown()
        scope.cancel()
    }

    /**
     * Setup values likho — asal host vyavhaar ka roop: secret
     * field (api_key) Keystore taraf ([apiKeySaver]), baaki
     * (base_url/project) provider ki config me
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
    // Andar ke hisse — asal _dispatch / _context_overlay /
    // _build_overlay / _compact / _norm / _quiet ke roop.
    // ------------------------------------------------------------------

    private fun requireClient(): RetainDbClient =
        client ?: throw IllegalStateException("RetainDB not initialized")

    /** Asal `_dispatch` — tool naam → natija (JsonElement). */
    private fun dispatch(toolName: String, args: JsonObject): JsonElement {
        val spec = TOOL_SPECS[toolName]
            ?: return buildJsonObject { put("error", "Unknown tool: $toolName") }
        val required = spec.requiredArg
        var requiredValue: String? = null
        if (required != null) {
            val value = with(ToolJson) { args.string(required) }
            if (value.isNullOrEmpty()) {
                return buildJsonObject { put("error", "$required is required") }
            }
            requiredValue = value
        }
        return spec.handler(this, args, requiredValue)
    }

    /** Asal `_context_overlay`: query_context + profile se overlay block + raw natija. */
    private fun contextOverlay(query: String): JsonObject {
        val activeClient = requireClient()
        val queryResult = activeClient.queryContext(userId, sessionId, query)
        val profile = activeClient.getProfile(userId)
        return buildJsonObject {
            put("context", buildOverlay(profile as? JsonObject, queryResult as? JsonObject))
            put("raw", queryResult)
        }
    }

    /**
     * Asal `_build_overlay`: profile + query memories (5-5,
     * compact, paraspar aur local entries se dedupe).
     * Dono khaali toh "".
     */
    private fun buildOverlay(
        profile: JsonObject?,
        queryResult: JsonObject?,
        localEntries: List<String>? = null
    ): String {
        val seen = HashSet<String>()
        for (entry in localEntries.orEmpty()) {
            val normalized = norm(entry)
            if (normalized.isNotEmpty()) seen.add(normalized)
        }
        fun dedupe(items: JsonArray?): List<String> {
            val out = ArrayList<String>()
            if (items == null) return out
            for (item in items.take(OVERLAY_MAX_ITEMS)) {
                val obj = item as? JsonObject ?: continue
                val contentEl = obj["content"] as? JsonPrimitive
                val compacted = compact(contentEl?.contentOrNull ?: "")
                if (compacted.isEmpty()) continue
                val normalized = norm(compacted)
                if (seen.contains(normalized)) continue
                seen.add(normalized)
                out.add(compacted)
            }
            return out
        }
        val profileItems = dedupe(profile?.get("memories") as? JsonArray)
        val queryItems = dedupe(queryResult?.get("results") as? JsonArray)
        if (profileItems.isEmpty() && queryItems.isEmpty()) return ""
        val lines = ArrayList<String>()
        lines.add("[RetainDB Context]")
        lines.add("Profile:")
        if (profileItems.isEmpty()) {
            lines.add("- None")
        } else {
            for (item in profileItems) lines.add("- $item")
        }
        lines.add("Relevant memories:")
        if (queryItems.isEmpty()) {
            lines.add("- None")
        } else {
            for (item in queryItems) lines.add("- $item")
        }
        return lines.joinToString("\n")
    }

    /** Asal `_tool_upload_file` — file jaanch ke baad multipart upload; ingest ho toh saath me. */
    private fun toolUploadFile(args: JsonObject, localPath: String): JsonElement {
        val file = File(localPath)
        if (!file.exists()) {
            return buildJsonObject { put("error", "File not found: $localPath") }
        }
        val blockError = readBlockError(file)
        if (blockError != null) {
            return buildJsonObject { put("error", blockError) }
        }
        val activeClient = requireClient()
        val remotePath = with(ToolJson) { args.string("remote_path") } ?: "/${file.name}"
        val scope = with(ToolJson) { args.string("scope") } ?: "PROJECT"
        val uploaded = activeClient.uploadFile(
            file.readBytes(), file.name, remotePath, mimeTypeOf(file.name), scope, null
        )
        val wantsIngest = with(ToolJson) { args.bool("ingest", false) }
        val uploadedObj = uploaded as? JsonObject ?: return uploaded
        val fileObj = uploadedObj["file"] as? JsonObject
        val newFileId = (fileObj?.get("id") as? JsonPrimitive)?.contentOrNull
        if (!wantsIngest || newFileId.isNullOrEmpty()) {
            return uploaded
        }
        return buildJsonObject {
            for ((key, value) in uploadedObj) put(key, value)
            put("ingest", activeClient.ingestFile(newFileId, userId = userId, agentId = agentId))
        }
    }

    /** Asal `_tool_read_file` — text file ka content (32000 akshar tak), binary par sirf note. */
    private fun toolReadFile(fileId: String): JsonElement {
        val activeClient = requireClient()
        val fileInfo = (activeClient.getFile(fileId) as? JsonObject)
            ?.get("file") as? JsonObject ?: buildJsonObject { }
        val raw = activeClient.readFileContent(fileId)
        val infoName = (fileInfo["name"] as? JsonPrimitive)?.contentOrNull ?: ""
        val infoMime = (fileInfo["mime_type"] as? JsonPrimitive)?.contentOrNull ?: ""
        val isText = infoMime.lowercase().startsWith("text/") ||
            TEXT_EXTS.any { ext -> infoName.endsWith(ext) }
        return buildJsonObject {
            put("file_id", fileId)
            put("rdb_uri", fileInfo["rdb_uri"] ?: JsonNull)
            put("name", fileInfo["name"] ?: JsonNull)
            if (isText) {
                val text = String(raw, Charsets.UTF_8)
                put("content", text.take(READ_FILE_MAX_CHARS))
                put("truncated", text.length > READ_FILE_MAX_CHARS)
            } else {
                put("content", JsonNull)
                put("note", "Binary file — use retaindb_ingest_file to extract text into memory.")
            }
        }
    }

    /**
     * Asal `raise_if_read_blocked` ka Android roop — poora
     * file_safety.py core module hai (is plugin ka hissa
     * nahi); yaha wohi maksad wala chhota roop hai: `.env`
     * credential files (`.env.example` chhod kar) aur app
     * ke apne credential store (shared_prefs) aur is
     * provider ki queue DB ko upload se roko. Yeh asal ki
     * tarah defense-in-depth hai, security boundary nahi.
     */
    private fun readBlockError(file: File): String? {
        val fileName = file.name
        if (fileName == ".env" || (fileName.startsWith(".env.") && fileName != ".env.example")) {
            return "Read blocked: $fileName is a credential file and cannot be read directly."
        }
        val canonical = try {
            file.canonicalPath
        } catch (e: Exception) {
            file.absolutePath
        }
        if (canonical.contains("/shared_prefs/") || canonical.endsWith("/shared_prefs")) {
            return "Read blocked: app credential storage cannot be read directly."
        }
        val home = hermesHome
        if (home != null) {
            val queuePath = try {
                File(home, QUEUE_DB_NAME).canonicalPath
            } catch (e: Exception) {
                null
            }
            if (queuePath != null && canonical == queuePath) {
                return "Read blocked: the RetainDB write queue is an internal file."
            }
        }
        return null
    }

    /** File naam se mime — asal `mimetypes.guess_type` ka Android roop. */
    private fun mimeTypeOf(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        val fromMap = if (ext.isNotEmpty()) {
            try {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        return fromMap ?: URLConnection.guessContentTypeFromName(filename)
            ?: "application/octet-stream"
    }

    /** SOUL text: pehle hermes home ki SOUL.md file (asal), na mile toh PersonaManager wala loader. */
    private fun readSoulText(home: File): String {
        val soulFile = File(home, "SOUL.md")
        val fromFile = try {
            if (soulFile.isFile) {
                soulFile.readText(Charsets.UTF_8).removePrefix(BOM).trim()
            } else {
                ""
            }
        } catch (e: Exception) {
            ""
        }
        if (fromFile.isNotEmpty()) return fromFile
        return soulTextLoader()?.trim().orEmpty()
    }

    /** Dialectic jawab ka text — asal `str(answer or "") or None` ka roop. */
    private fun answerText(payload: JsonElement): String? {
        val obj = payload as? JsonObject ?: return null
        val answer = obj["answer"] ?: return null
        val text = when (answer) {
            is JsonPrimitive -> if (answer is JsonNull) "" else answer.contentOrNull ?: ""
            else -> answer.toString()
        }
        return if (text.isEmpty()) null else text
    }

    /** Agent-model ka memory_count (asal `.get("memory_count", 0)`). */
    private fun memoryCountOf(model: JsonObject): Int {
        val el = model["memory_count"] as? JsonPrimitive ?: return 0
        val asInt = el.intOrNull
        if (asInt != null) return asInt
        val asDouble = el.doubleOrNull
        if (asDouble != null) return asDouble.toInt()
        return 0
    }

    /** Python truthiness ka chhota roop (model fields ki jaanch ke liye). */
    private fun isTruthy(element: JsonElement): Boolean {
        return when (element) {
            is JsonNull -> false
            is JsonObject -> element.isNotEmpty()
            is JsonArray -> element.isNotEmpty()
            is JsonPrimitive -> {
                if (element.isString) {
                    element.contentOrNull?.isNotEmpty() == true
                } else {
                    val asBool = element.booleanOrNull
                    if (asBool != null) {
                        asBool
                    } else {
                        val asDouble = element.doubleOrNull
                        if (asDouble != null) asDouble != 0.0 else true
                    }
                }
            }
        }
    }

    /** Model field ko line me dikhane wala text (asal f-string ka roop). */
    private fun renderValue(element: JsonElement): String {
        if (element is JsonPrimitive && element.isString) {
            return element.contentOrNull ?: ""
        }
        if (element is JsonNull) return "None"
        return element.toString()
    }

    /** Asal `_reasoning_level`: sawal ki lambai se low/medium/high. */
    private fun reasoningLevel(query: String): String {
        return if (query.length < 120) {
            "low"
        } else if (query.length < 400) {
            "medium"
        } else {
            "high"
        }
    }

    /** Asal `_quiet`: galti par debug log + null. */
    private fun <T> quiet(label: String, fn: () -> T): T? {
        return try {
            fn()
        } catch (e: Exception) {
            Log.d(TAG, "RetainDB $label failed: ${e.message}")
            null
        }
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

    /** Ek tool ki pankti — asal `_TOOLS` table ka (zaroori arg, handler) joda. */
    private class ToolSpec(
        val requiredArg: String?,
        val handler: (RetainDbMemoryProvider, JsonObject, String?) -> JsonElement
    )

    companion object {
        private const val TAG = "RetainDbMemory"

        /** Asal _DEFAULT_BASE_URL. */
        private const val DEFAULT_BASE_URL: String = "https://api.retaindb.com"

        /** Asal queue DB file ka naam (hermes home me). */
        private const val QUEUE_DB_NAME: String = "retaindb_queue.db"

        /** Android ke default hermes home (filesDir) ke naam ka chinh. */
        private const val DEFAULT_HOME_DIR_NAME: String = "files"

        /** UTF-8 BOM — asal utf-8-sig reading BOM kha jati hai. */
        private const val BOM: String = "\uFEFF"

        /** Asal queue_prefetch ka per-thread join (2.0s) aur shutdown ka (3.0s), ms me. */
        private const val PREFETCH_JOIN_TIMEOUT_MS: Long = 2000
        private const val SHUTDOWN_JOIN_TIMEOUT_MS: Long = 3000

        /** Asal overlay ki hadd: profile/query se 5-5 items. */
        private const val OVERLAY_MAX_ITEMS: Int = 5

        /** Asal _tool_read_file ki 32000-akshar katauti. */
        private const val READ_FILE_MAX_CHARS: Int = 32000

        /** Asal _MAX_TOOL_ERROR_CHARS (tools.registry ka bound). */
        private const val MAX_TOOL_ERROR_CHARS: Int = 2048

        /** Text pehchan wale extensions — asal _TEXT_EXTS. */
        private val TEXT_EXTS: List<String> = listOf(
            ".txt", ".md", ".json", ".csv", ".yaml", ".yml", ".xml", ".html"
        )

        /** Agent self-model ke kheton ka asal kram (_AGENT_MODEL_FIELDS). */
        private val AGENT_MODEL_FIELD_ORDER: List<String> = listOf(
            "persona",
            "persistent_instructions",
            "working_style"
        )

        /** saveConfig ke woh keys jo config block me jate hain (secret alag). */
        private val PLAIN_CONFIG_KEYS: List<String> = listOf("base_url", "project")

        /** Asal `_compact`: whitespace dabao, trim, 320 akshar. */
        fun compact(value: String): String =
            WHITESPACE_REGEX.replace(value, " ").trim().take(320)

        /** Asal `_norm`: compact + lowercase + [a-z0-9 ] ke siwa sab hatao. */
        fun norm(value: String): String =
            NON_NORM_REGEX.replace(compact(value).lowercase(), "")

        private val WHITESPACE_REGEX: Regex = Regex("\\s+")
        private val NON_NORM_REGEX: Regex = Regex("[^a-z0-9 ]")

        /**
         * JSON arg ko int me badlo — asal `int(a.get(key, default))`
         * ka roop: ghayab → default, number → kata hua int,
         * kharab → exception (asal ValueError ki tarah, jo
         * handle_tool_call tool_error bana deta hai).
         */
        fun intArg(args: JsonObject, key: String, default: Int): Int {
            val element = args[key] ?: return default
            val prim = element as? JsonPrimitive
                ?: throw IllegalArgumentException("$key must be an integer")
            val asInt = prim.intOrNull
            if (asInt != null) return asInt
            val asDouble = prim.doubleOrNull
            if (asDouble != null) return asDouble.toInt()
            throw IllegalArgumentException("$key must be an integer")
        }

        /** JSON arg ko double me badlo — asal `float(a.get(key, default))` ka roop. */
        fun doubleArg(args: JsonObject, key: String, default: Double): Double {
            val element = args[key] ?: return default
            val prim = element as? JsonPrimitive
                ?: throw IllegalArgumentException("$key must be a number")
            val asDouble = prim.doubleOrNull
            if (asDouble != null) return asDouble
            throw IllegalArgumentException("$key must be a number")
        }

        /** Asal `_TOOLS` — tool naam → (zaroori arg ya null, handler). */
        private val TOOL_SPECS: Map<String, ToolSpec> = mapOf(
            RetainDbSchemas.PROFILE_NAME to ToolSpec(
                requiredArg = null,
                handler = { provider, _, _ ->
                    provider.requireClient().getProfile(provider.userId)
                }
            ),
            RetainDbSchemas.SEARCH_NAME to ToolSpec(
                requiredArg = "query",
                handler = { provider, args, query ->
                    val topK = minOf(intArg(args, "top_k", 8), 20)
                    provider.requireClient().search(
                        provider.userId, provider.sessionId, query ?: "", topK = topK
                    )
                }
            ),
            RetainDbSchemas.CONTEXT_NAME to ToolSpec(
                requiredArg = "query",
                handler = { provider, _, query ->
                    provider.contextOverlay(query ?: "")
                }
            ),
            RetainDbSchemas.REMEMBER_NAME to ToolSpec(
                requiredArg = "content",
                handler = { provider, args, content ->
                    val memoryType = with(ToolJson) { args.string("memory_type") } ?: "factual"
                    val importance = doubleArg(args, "importance", 0.7)
                    provider.requireClient().addMemory(
                        provider.userId, provider.sessionId, content ?: "",
                        memoryType = memoryType, importance = importance
                    )
                }
            ),
            RetainDbSchemas.FORGET_NAME to ToolSpec(
                requiredArg = "memory_id",
                handler = { provider, _, memoryId ->
                    provider.requireClient().deleteMemory(memoryId ?: "")
                }
            ),
            RetainDbSchemas.UPLOAD_FILE_NAME to ToolSpec(
                requiredArg = "local_path",
                handler = { provider, args, localPath ->
                    provider.toolUploadFile(args, localPath ?: "")
                }
            ),
            RetainDbSchemas.LIST_FILES_NAME to ToolSpec(
                requiredArg = null,
                handler = { provider, args, _ ->
                    val prefix = with(ToolJson) { args.string("prefix") }
                    val limit = intArg(args, "limit", 50)
                    provider.requireClient().listFiles(prefix = prefix, limit = limit)
                }
            ),
            RetainDbSchemas.READ_FILE_NAME to ToolSpec(
                requiredArg = "file_id",
                handler = { provider, _, fileId ->
                    provider.toolReadFile(fileId ?: "")
                }
            ),
            RetainDbSchemas.INGEST_FILE_NAME to ToolSpec(
                requiredArg = "file_id",
                handler = { provider, _, fileId ->
                    provider.requireClient().ingestFile(
                        fileId ?: "", userId = provider.userId, agentId = provider.agentId
                    )
                }
            ),
            RetainDbSchemas.DELETE_FILE_NAME to ToolSpec(
                requiredArg = "file_id",
                handler = { provider, _, fileId ->
                    provider.requireClient().deleteFile(fileId ?: "")
                }
            )
        )
    }
}
