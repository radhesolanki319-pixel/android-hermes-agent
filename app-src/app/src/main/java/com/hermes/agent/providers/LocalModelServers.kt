package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Local / self-hosted model servers — §5 (LM Studio / Ollama).
 *
 * Asal roop: `hermes_cli/models_local.py` ("Local / self-hosted model
 * servers") + `agent/lmstudio_reasoning.py` + `hermes_cli/auth.py` ki
 * registry rows. Python me local servers ki khoj profile se alag,
 * isi module me rehti hai — Kotlin me bhi wahi dhancha hai:
 * [LmStudioLocal] aur [OllamaLocal] sirf probe/normalize wale
 * sahayak hain; profiles [LocalServerProfiles.kt] me hain.
 *
 * Pakke niyam:
 * - Koi key yaha nahi hai aur koi key lazmi bhi nahi — local server
 *   bina key ke chalta hai; key ho (user ne Keystore me rakhi ho)
 *   toh sirf `Authorization: Bearer` header bankar jati hai.
 * - Koi provider/model default NAHI banta — yeh sirf diye hue
 *   base URL par server ki soochi khojta hai.
 * - User-Agent asal `_HERMES_USER_AGENT` ki soch: `hermes-cli/...`;
 *   Android par pakka version nahi, isliye sirf `hermes-cli`.
 */

/** Catalog probes ke liye sajha OkHttp client (asal urllib ki jagah). */
internal val localProbeHttpClient: OkHttpClient by lazy { OpenAiClient.defaultHttpClient() }

/** Probe ke liye istemal hone wala User-Agent (asal `_HERMES_USER_AGENT`). */
private const val HERMES_USER_AGENT = "hermes-cli"

/**
 * Local server ne key mana kar diya (HTTP 401/403) — asal
 * `hermes_cli/auth.py` ke `AuthError` ka roop. Python me LM Studio
 * probe yahi uthata hai taaki "galat key" aur "server band hai"
 * alag pehchane ja sakein.
 */
class LocalServerAuthException(
    val providerId: String,
    val statusCode: Int,
    message: String
) : Exception(message)

private val localJson = Json { ignoreUnknownKeys = true }

private fun stripSuffixes(root: String, suffixes: List<String>): String {
    // Asal `_strip_suffixes`: pehla milta suffix kaato, phir trailing "/" bhi.
    for (suffix in suffixes) {
        if (root.endsWith(suffix)) {
            return root.dropLast(suffix.length).trimEnd('/')
        }
    }
    return root
}

private fun hostOfRaw(url: String): String {
    return try {
        val uri = URI(if ("://" in url) url else "//$url")
        (uri.host ?: "").lowercase().trimEnd('.')
    } catch (e: Exception) {
        ""
    }
}

private fun portOfRaw(url: String): Int {
    return try {
        val uri = URI(if ("://" in url) url else "//$url")
        uri.port
    } catch (e: Exception) {
        -1
    }
}

private fun JsonObject.stringField(name: String): String? {
    val el = this[name] as? JsonPrimitive ?: return null
    if (el.isString) return el.content
    return el.contentOrNull
}

private fun positiveIntOf(el: JsonElement?): Int? {
    val prim = el as? JsonPrimitive ?: return null
    if (prim.isString) return null
    val value = prim.contentOrNull?.toIntOrNull() ?: return null
    return if (value > 0) value else null
}

// ------------------------------------------------------------------
// LM Studio — asal `hermes_cli/models_local.py` ka LM Studio hissa
// + `agent/lmstudio_reasoning.py`
// ------------------------------------------------------------------

object LmStudioLocal {

    /**
     * Auth registry row ka default runtime base URL
     * (`hermes_cli/auth.py`: `"lmstudio", "LM Studio",
     * "http://127.0.0.1:1234/v1", ("LM_API_KEY",), "LM_BASE_URL"`).
     */
    const val DEFAULT_RUNTIME_BASE_URL = "http://127.0.0.1:1234/v1"

    /** LM Studio ki apni shabdawali (asal `_LM_VALID_EFFORTS`). */
    val VALID_EFFORTS: List<String> =
        listOf("none", "minimal", "low", "medium", "high", "xhigh")

    // Toggle shabd → request shabd (asal `_LM_EFFORT_ALIASES`)।
    private val EFFORT_ALIASES = mapOf("off" to "none", "on" to "medium")

    // Hermes ki seedhi LM Studio ki chhat se upar gayi (asal `_LM_EFFORT_CLAMP`)।
    private val EFFORT_CLAMP = mapOf("max" to "xhigh", "ultra" to "xhigh")

    /**
     * LM Studio server root: user OpenAI runtime URL (`.../v1`) ya
     * native prefix (`.../api`, `.../api/v1`) chipkata hai; native
     * probes khud `/api/v1/...` jodte hain (asal `_lmstudio_server_root`)।
     */
    fun serverRoot(baseUrl: String?): String? {
        val cleaned = (baseUrl ?: "").trim().trimEnd('/')
        if (cleaned.isEmpty()) return null
        return stripSuffixes(cleaned, listOf("/api/v1", "/api", "/v1"))
            .ifEmpty { null }
    }

    /**
     * Runtime (chat) base URL ka pakka roop — asal
     * `_normalize_lmstudio_runtime_base_url`: native `/api/v1` aur
     * OpenAI `/v1` dono roopon ko `<root>/v1` par lao; khaali ho toh
     * registry default.
     */
    fun normalizeRuntimeBaseUrl(baseUrl: String?): String {
        var root = (baseUrl ?: "").trim().trimEnd('/')
        for (suffix in listOf("/api/v1", "/api", "/v1")) {
            if (root.endsWith(suffix)) {
                root = root.dropLast(suffix.length).trimEnd('/')
                break
            }
        }
        return (root.ifEmpty { "http://127.0.0.1:1234" }) + "/v1"
    }

    /**
     * Asal `resolve_lmstudio_effort`: user ki reasoning setting ko
     * LM Studio ki shabdawali par lao, phir model ke published
     * `allowed_options` se clamp karo. User ne woh level chuna jo
     * model de hi nahi sakta toh null (field bhejo hi mat — server
     * apna declared default lega, chupke se dusra effort nahi).
     * `allowedOptions` khaali/null ho (probe fail) toh clamp nahi.
     */
    fun resolveEffort(
        reasoning: ReasoningConfig?,
        allowedOptions: List<String>?
    ): String? {
        var effort = "medium"
        if (reasoning != null) {
            if (!reasoning.enabled) {
                effort = "none"
            } else {
                var raw = reasoning.effort.trim().lowercase()
                raw = EFFORT_ALIASES[raw] ?: raw
                raw = EFFORT_CLAMP[raw] ?: raw
                if (raw in VALID_EFFORTS) effort = raw
            }
        }
        if (!allowedOptions.isNullOrEmpty()) {
            val allowed = allowedOptions.map { EFFORT_ALIASES[it] ?: it }.toSet()
            if (effort !in allowed) return null
        }
        return effort
    }

    /**
     * LM Studio ke `/api/v1/models` se kachchi model entries —
     * network gadbad / kharab payload par null; HTTP 401/403 par
     * [LocalServerAuthException] (asal `_lmstudio_fetch_raw_models`)।
     */
    suspend fun fetchRawModels(
        http: OkHttpClient,
        apiKey: String?,
        baseUrl: String?,
        timeoutSeconds: Long = 5
    ): List<JsonObject>? = withContext(Dispatchers.IO) {
        val root = serverRoot(baseUrl) ?: return@withContext null
        val client = http.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(root + "/api/v1/models")
            .header("User-Agent", HERMES_USER_AGENT)
            .apply {
                if (!apiKey.isNullOrBlank()) {
                    header("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 401 || response.code == 403) {
                    throw LocalServerAuthException(
                        providerId = "lmstudio",
                        statusCode = response.code,
                        message = "LM Studio rejected the request with HTTP ${response.code}."
                    )
                }
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val payload = try {
                    localJson.parseToJsonElement(body)
                } catch (e: Exception) {
                    return@withContext null
                }
                val rawModels = (payload as? JsonObject)?.get("models") as? JsonArray
                    ?: return@withContext null
                rawModels.mapNotNull { it as? JsonObject }
            }
        } catch (e: LocalServerAuthException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Har failure (auth samet) ko null me badlo — asal `_lmstudio_raw_models_or_none`। */
    suspend fun fetchRawModelsOrNull(
        http: OkHttpClient,
        apiKey: String?,
        baseUrl: String?,
        timeoutSeconds: Long = 5
    ): List<JsonObject>? {
        return try {
            fetchRawModels(http, apiKey, baseUrl, timeoutSeconds)
        } catch (e: Exception) {
            null
        }
    }

    /** Kachchi entries se chat-wale model keys — asal `probe_lmstudio_models` ka chalni hissa। */
    fun chatModelKeys(rawModels: List<JsonObject>): List<String> {
        val keys = mutableListOf<String>()
        for (raw in rawModels) {
            val type = raw.stringField("type")?.trim()?.lowercase()
            if (type == "embedding") continue
            // Asal: `raw.get("key") or raw.get("id")` — khaali key
            // ho toh id hi pehchan hai।
            val key = (raw.stringField("key")?.takeIf { it.isNotBlank() }
                ?: raw.stringField("id"))
                ?.trim()
                .orEmpty()
            if (key.isNotEmpty() && key !in keys) keys.add(key)
        }
        return keys
    }

    /**
     * Chat-capable LM Studio model keys — server pahuncha par koi
     * non-embedding model na ho toh khaali list (sach); server na
     * mile / payload kharab ho toh null (asal `probe_lmstudio_models`)।
     */
    suspend fun probeModels(
        http: OkHttpClient,
        apiKey: String?,
        baseUrl: String?,
        timeoutSeconds: Long = 5
    ): List<String>? {
        val raw = fetchRawModels(http, apiKey, baseUrl, timeoutSeconds)
            ?: return null
        return chatModelKeys(raw)
    }

    /** `key` ya `id` se ek model ki kachchi entry (asal `_lmstudio_entry_for`)। */
    fun entryFor(rawModels: List<JsonObject>, model: String): JsonObject? {
        for (raw in rawModels) {
            if (raw.stringField("key") == model || raw.stringField("id") == model) {
                return raw
            }
        }
        return null
    }

    /**
     * Model ke published reasoning `allowed_options`
     * (`capabilities.reasoning` — asal `lmstudio_model_reasoning_options`);
     * na mile / server na mile toh khaali list।
     */
    fun reasoningOptions(rawModels: List<JsonObject>, model: String): List<String> {
        val raw = entryFor(rawModels, model) ?: return emptyList()
        val caps = raw["capabilities"] as? JsonObject ?: return emptyList()
        val reasoning = caps["reasoning"] as? JsonObject ?: return emptyList()
        val opts = reasoning["allowed_options"] as? JsonArray ?: return emptyList()
        return opts.mapNotNull { el ->
            (el as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    /** Pehla positive `loaded_instances[*].config.context_length` (asal `_lmstudio_loaded_context`)। */
    fun loadedContextLength(entry: JsonObject?): Int? {
        val instances = entry?.get("loaded_instances") as? JsonArray ?: return null
        for (instance in instances) {
            val config = (instance as? JsonObject)?.get("config") as? JsonObject
                ?: continue
            val parsed = positiveIntOf(config["context_length"])
            if (parsed != null) return parsed
        }
        return null
    }

    /** Load koshish ka natija — asal `LMStudioLoadResult`। */
    data class LoadResult(
        val contextLength: Int?,
        val loadAttempted: Boolean = false,
        val rejected: Boolean = false
    )

    /**
     * Model loaded hai, pakka karo; verified runtime context lautao —
     * asal `ensure_lmstudio_model_loaded`. Pehle se loaded instance
     * ka context hi pakka saboot hai; cold load par `context_length`
     * sirf tab bhejte hain jab caller ne saaf override diya ho;
     * lautne wala context server ke echo/refreshed state se aata hai।
     */
    suspend fun ensureModelLoaded(
        http: OkHttpClient,
        model: String,
        baseUrl: String?,
        apiKey: String?,
        targetContextLength: Int?,
        timeoutSeconds: Long = 120
    ): LoadResult = withContext(Dispatchers.IO) {
        val root = serverRoot(baseUrl) ?: return@withContext LoadResult(null)
        val explicit = targetContextLength?.takeIf { it > 0 }
        if (targetContextLength != null && explicit == null) {
            return@withContext LoadResult(null)
        }
        val initialRaw = fetchRawModelsOrNull(http, apiKey, baseUrl, 10)
            ?: emptyList()
        val targetEntry = entryFor(initialRaw, model)
            ?: return@withContext LoadResult(null)

        val maxCtx = positiveIntOf(targetEntry["max_context_length"])
        if (explicit != null && maxCtx != null && explicit > maxCtx) {
            return@withContext LoadResult(null, rejected = true)
        }
        val current = loadedContextLength(targetEntry)
        if (current != null) return@withContext LoadResult(current)

        val loadedInstances = targetEntry["loaded_instances"] as? JsonArray
        if (loadedInstances == null || loadedInstances.isNotEmpty()) {
            return@withContext LoadResult(null)
        }

        val loadPayload = buildJsonObject {
            put("model", model)
            put("echo_load_config", true)
            if (explicit != null) put("context_length", explicit)
        }
        val client = http.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(root + "/api/v1/models/load")
            .header("User-Agent", HERMES_USER_AGENT)
            .apply {
                if (!apiKey.isNullOrBlank()) {
                    header("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            .post(
                localJson.encodeToString(JsonObject.serializer(), loadPayload)
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .build()
        val responseBody = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext LoadResult(null, loadAttempted = true)
                }
                response.body?.string()
            }
        } catch (e: Exception) {
            return@withContext LoadResult(null, loadAttempted = true)
        }

        val responsePayload = responseBody?.let { body ->
            try {
                localJson.parseToJsonElement(body) as? JsonObject
            } catch (e: Exception) {
                null
            }
        }
        val loadConfig = responsePayload?.get("load_config") as? JsonObject
        val applied = loadConfig?.let { positiveIntOf(it["context_length"]) }
        if (applied != null) {
            return@withContext LoadResult(applied, loadAttempted = true)
        }
        val refreshed = fetchRawModelsOrNull(http, apiKey, baseUrl, 10)
            ?: return@withContext LoadResult(null, loadAttempted = true)
        LoadResult(
            loadedContextLength(entryFor(refreshed, model)),
            loadAttempted = true
        )
    }
}

// ------------------------------------------------------------------
// Ollama (local) — asal `hermes_cli/models_local.py` ka Ollama hissa
// ------------------------------------------------------------------

object OllamaLocal {

    /** Ollama ka pakka port (asal `_OLLAMA_DEFAULT_PORT`)। */
    const val DEFAULT_PORT = 11434

    /** Native API ka default root (asal `_get_ollama_base_url` ka aakhri padaav)। */
    const val DEFAULT_NATIVE_ROOT = "http://localhost:11434"

    /** OpenAI-compatible runtime ka default base (native root + `/v1`)। */
    const val DEFAULT_OPENAI_BASE_URL = "http://localhost:11434/v1"

    // Native probe ke cache niyam (asal `_OLLAMA_LOCAL_*`)।
    private const val MODELS_CACHE_TTL_MS = 300_000L // 300s
    private const val PROBE_FAILURE_TTL_MS = 30_000L // 30s
    private const val CACHE_MAX_ENTRIES = 256

    private data class CachedCatalog(val models: List<String>, val atMillis: Long)

    private val modelsCache = HashMap<String, CachedCatalog>()
    private val failureCache = HashMap<String, Long>()
    private val reachableCache = HashMap<String, Boolean>()

    /** OpenAI-style base URL ko istemal-layak roop do (asal `_normalize_openai_base_url`)। */
    fun normalizeOpenAiBaseUrl(baseUrl: String?): String {
        val value = (baseUrl ?: "").trim()
        if (value.startsWith(":")) return "http://127.0.0.1$value"
        if (value.isNotEmpty() && "://" !in value) return "http://$value"
        return value
    }

    /**
     * OpenAI-style Ollama base URL ko native API root me badlo
     * (asal `_root_for_ollama_native_api`): scheme ki kami poori
     * karo, phir `/api/tags`, `/v1/models`, `/api`, `/v1` me se
     * pehla milta suffix kaato।
     */
    fun nativeRoot(baseUrl: String?): String {
        var root = (baseUrl ?: "").trim().trimEnd('/')
        if (root.startsWith(":")) {
            root = "http://127.0.0.1$root"
        } else if (root.isNotEmpty() && "://" !in root) {
            root = "http://$root"
        }
        return stripSuffixes(
            root,
            listOf("/api/tags", "/v1/models", "/api", "/v1")
        )
    }

    /**
     * Ollama ke apne `OLLAMA_HOST` defaulting niyam (asal
     * `_ollama_host_from_env`): port 11434 khud lagega, IPv6 par
     * brackets lagenge. Android par env nahi hota — yeh niyam
     * user ke diye hue bare host (`192.168.1.10`, `:11434`,
     * `2001:db8::1`) ko pakke roop me lane ke kaam aata hai।
     */
    fun normalizeHost(envHost: String): String {
        val host = envHost.trim()
        if (host.isEmpty()) return host
        if (host.startsWith(":") && !host.startsWith("::")) {
            return "127.0.0.1$host"
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            return "$host:$DEFAULT_PORT"
        }
        if ("://" in host) {
            return try {
                val uri = URI(host)
                val hostname = uri.host
                if (hostname != null && uri.port == -1) {
                    val hostPart = if (":" in hostname && !hostname.startsWith("[")) {
                        "[$hostname]"
                    } else {
                        hostname
                    }
                    val userInfo = uri.rawUserInfo?.let { "$it@" } ?: ""
                    val path = uri.rawPath ?: ""
                    val query = uri.rawQuery?.let { "?$it" } ?: ""
                    "${uri.scheme}://$userInfo$hostPart:$DEFAULT_PORT$path$query"
                } else {
                    host
                }
            } catch (e: Exception) {
                host
            }
        }
        if (host.count { it == ':' } > 1 && !host.startsWith("[")) {
            return "[$host]:$DEFAULT_PORT"
        }
        if (":" !in host) return "$host:$DEFAULT_PORT"
        return host
    }

    /**
     * `/api/tags` payload se model ids (asal `_parse_ollama_tags`):
     * shape Ollama ki na ho toh null; beech ka koi item dict na ho
     * toh bhi null; list ho par ek bhi id na mile toh null।
     */
    fun parseTags(payload: JsonElement?): List<String>? {
        val obj = payload as? JsonObject ?: return null
        val rawModels = obj["models"] as? JsonArray ?: return null
        val models = mutableListOf<String>()
        for (item in rawModels) {
            val entry = item as? JsonObject ?: return null
            // Asal: `item.get("model") or item.get("name")` — khaali
            // model ho toh name hi pehchan hai।
            val modelId = (entry.stringField("model")?.takeIf { it.isNotBlank() }
                ?: entry.stringField("name"))
                ?.trim()
                .orEmpty()
            if (modelId.isNotEmpty() && modelId !in models) models.add(modelId)
        }
        if (rawModels.isNotEmpty() && models.isEmpty()) return null
        return models
    }

    private fun cacheKey(root: String, apiKey: String?): String {
        if (apiKey.isNullOrBlank()) return root
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("Bearer ${apiKey.trim()}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$root|headers:$digest"
    }

    @Synchronized
    private fun evictOldestIfFull(newKey: String) {
        // Asal `_remember_ollama_cache` ki jagah-safai soch: cache
        // bhara ho toh sabse purani kunji se jude entries hatao।
        if (newKey in modelsCache || modelsCache.size < CACHE_MAX_ENTRIES) return
        val oldestRoot = modelsCache.keys.firstOrNull() ?: return
        modelsCache.remove(oldestRoot)
        reachableCache.remove(oldestRoot)
        val staleFailures = failureCache.keys.filter {
            it == oldestRoot || it.startsWith("$oldestRoot|timeout:")
        }
        staleFailures.forEach { failureCache.remove(it) }
    }

    /**
     * Local Ollama-compatible models ki native `/api/tags` probe —
     * asal `probe_ollama_local_models`. Yahi Ollama ki pakki local
     * soochi hai (`/v1/models` local server ke liye lazmi nahi)।
     * Server na mile / payload kharab ho toh null; server mila par
     * soochi khaali ho toh khaali list. Safal natija 300s, nakami
     * 30s cache hoti hai (asal TTL niyam)।
     */
    suspend fun probeLocalModels(
        http: OkHttpClient,
        baseUrl: String?,
        apiKey: String? = null,
        timeoutMillis: Long = 2_000
    ): List<String>? = withContext(Dispatchers.IO) {
        val root = nativeRoot(baseUrl ?: DEFAULT_NATIVE_ROOT)
        if (root.isEmpty()) return@withContext null
        val key = cacheKey(root, apiKey)
        val failureKey = "$key|timeout:$timeoutMillis"
        val now = System.currentTimeMillis()
        synchronized(this@OllamaLocal) {
            val cached = modelsCache[key]
            if (cached != null && now - cached.atMillis < MODELS_CACHE_TTL_MS) {
                return@withContext cached.models.toList()
            }
            val failedAt = failureCache[failureKey]
            if (failedAt != null) {
                if (now - failedAt < PROBE_FAILURE_TTL_MS) {
                    return@withContext null
                }
                failureCache.remove(failureKey)
            }
        }
        val client = http.newBuilder()
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder()
            .url(root.trimEnd('/') + "/api/tags")
            .header("User-Agent", HERMES_USER_AGENT)
            .apply {
                if (!apiKey.isNullOrBlank()) {
                    header("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            .get()
            .build()
        val models: List<String>? = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    val body = response.body?.string()
                    val payload = body?.let {
                        try {
                            localJson.parseToJsonElement(it)
                        } catch (e: Exception) {
                            null
                        }
                    }
                    parseTags(payload)
                }
            }
        } catch (e: Exception) {
            null
        }
        synchronized(this@OllamaLocal) {
            if (models == null) {
                evictOldestIfFull(key)
                reachableCache[key] = false
                failureCache[failureKey] = System.currentTimeMillis()
            } else {
                evictOldestIfFull(key)
                reachableCache[key] = true
                failureCache.remove(failureKey)
                modelsCache[key] = CachedCatalog(models, System.currentTimeMillis())
            }
        }
        models
    }

    /** Probe ke baad root pahuncha tha ya nahi (asal `_OLLAMA_LOCAL_PROBE_REACHABLE`)। */
    @Synchronized
    fun wasReachable(baseUrl: String?, apiKey: String? = null): Boolean {
        val root = nativeRoot(baseUrl ?: DEFAULT_NATIVE_ROOT)
        return reachableCache[cacheKey(root, apiKey)] == true
    }

    /** Probe caches saaf karo (asal `force_refresh` wala vyavhaar)। */
    @Synchronized
    fun clearProbeCaches() {
        modelsCache.clear()
        failureCache.clear()
        reachableCache.clear()
    }

    /** Do Ollama/OpenAI-style base URLs ek hi native root ke hain? (asal `_same_ollama_native_root`)। */
    fun sameNativeRoot(left: String, right: String): Boolean {
        val leftRoot = nativeRoot(left).trimEnd('/')
        val rightRoot = nativeRoot(right).trimEnd('/')
        if (leftRoot.isEmpty() || rightRoot.isEmpty()) return false
        return try {
            val l = URI(leftRoot)
            val r = URI(rightRoot)
            val lPort = if (l.port != -1) l.port else defaultPort(l.scheme)
            val rPort = if (r.port != -1) r.port else defaultPort(r.scheme)
            (l.scheme ?: "").lowercase() == (r.scheme ?: "").lowercase() &&
                (l.host ?: "").lowercase() == (r.host ?: "").lowercase() &&
                lPort == rPort &&
                (l.path ?: "").trimEnd('/') == (r.path ?: "").trimEnd('/')
        } catch (e: Exception) {
            false
        }
    }

    private fun defaultPort(scheme: String?): Int {
        return when ((scheme ?: "").lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    // Asal `_NEVER_OLLAMA_PROVIDERS` / `_LOCAL_LIKE_PROVIDERS`।
    private val NEVER_OLLAMA_PROVIDERS = setOf(
        "openrouter", "nous", "anthropic", "openai", "openai-codex",
        "gemini", "ollama-cloud"
    )
    private val LOCAL_LIKE_PROVIDERS = setOf(
        "", "custom", "local", "llamacpp", "llama.cpp", "llama-cpp", "vllm"
    )

    /**
     * Model khoj native `/api/tags` se ho ya nahi — asal
     * `should_use_ollama_native_catalog`: caller ne Ollama saaf
     * manga ho, base URL configured Ollama root se mile, ya
     * ambiguous custom URL Ollama ke pakke port par asal me
     * `/api/tags` deta ho. `ollama.com` host hamesha cloud hai —
     * native kabhi nahi।
     *
     * `configuredBaseUrl` = `providers.ollama.base_url` ka Android
     * roop (ProviderConfigStore ka base-url override); na ho toh null।
     */
    suspend fun shouldUseNativeCatalog(
        providerId: String?,
        baseUrl: String?,
        configuredBaseUrl: String?,
        http: OkHttpClient,
        apiKey: String? = null
    ): Boolean {
        val requested = (providerId ?: "").trim().lowercase()
        val root = nativeRoot(baseUrl ?: "")
        if (root.isNotEmpty()) {
            val host = hostOfRaw(root)
            if (host == "ollama.com" || host.endsWith(".ollama.com")) {
                return false
            }
        }
        if (requested in NEVER_OLLAMA_PROVIDERS) return false

        val configured = (configuredBaseUrl ?: "").trim()
        if (requested == "ollama") {
            if (root.isEmpty()) return false
            if (configured.isNotEmpty() && !sameNativeRoot(root, configured)) {
                return probeLocalModels(http, root, apiKey, timeoutMillis = 500) != null
            }
            return true
        }
        if (configured.isNotEmpty() && sameNativeRoot(root, configured)) {
            return true
        }
        if (root.isEmpty()) return false
        if (requested !in LOCAL_LIKE_PROVIDERS && !requested.startsWith("custom:")) {
            return false
        }
        if (requested == "custom:ollama" || requested.endsWith("-ollama")) {
            return true
        }
        if (portOfRaw(root) != DEFAULT_PORT) return false
        return probeLocalModels(http, root, apiKey, timeoutMillis = 500) != null
    }

    /**
     * `ollama` provider ki catalog — asal `_ollama_local_catalog`:
     * endpoint asal Ollama server ho toh native `/api/tags`, warna
     * configured gateway ki OpenAI-style `/v1/models` (asal
     * `probe_api_models` ki base ± `/v1` wali khoj ke saath)।
     */
    suspend fun localCatalog(
        http: OkHttpClient,
        openAiClient: OpenAiClient,
        providerId: String?,
        baseUrl: String?,
        apiKey: String?,
        configuredBaseUrl: String?
    ): List<String>? {
        val effectiveBase = (baseUrl ?: "").trim().ifEmpty { DEFAULT_OPENAI_BASE_URL }
        if (shouldUseNativeCatalog(providerId, effectiveBase, configuredBaseUrl, http, apiKey)) {
            val native = probeLocalModels(http, effectiveBase, apiKey)
            if (!native.isNullOrEmpty() || wasReachable(effectiveBase, apiKey)) {
                return native ?: emptyList()
            }
        }
        // OpenAI-style fallback: pehle base jaisa hai waisa, phir ± /v1 roop।
        openAiClient.fetchModels(effectiveBase, apiKey)?.let { return it }
        val alternate = if (effectiveBase.trimEnd('/').endsWith("/v1")) {
            effectiveBase.trimEnd('/').dropLast(3).trimEnd('/')
        } else {
            effectiveBase.trimEnd('/') + "/v1"
        }
        if (alternate.isNotEmpty() && alternate != effectiveBase.trimEnd('/')) {
            openAiClient.fetchModels(alternate, apiKey)?.let { return it }
        }
        return null
    }

    /** models.dev wala `:cloud` / `-cloud` suffix kaato (asal `_strip_ollama_cloud_suffix`)। */
    fun stripCloudSuffix(modelId: String): String {
        for (suffix in listOf(":cloud", "-cloud")) {
            if (modelId.endsWith(suffix)) {
                return modelId.dropLast(suffix.length)
            }
        }
        return modelId
    }

    /**
     * Model `thinking` capability deta hai ya nahi — native
     * `/api/show` hi pakka saboot hai (asal
     * `ollama_model_supports_thinking`)। Teen jawab: haan / nahi /
     * null (probe fail — caller "mat bhejo" samjhega)।
     */
    suspend fun modelSupportsThinking(
        http: OkHttpClient,
        model: String,
        baseUrl: String?,
        apiKey: String? = null,
        timeoutSeconds: Long = 5
    ): Boolean? = withContext(Dispatchers.IO) {
        var serverUrl = (baseUrl ?: "").trim().trimEnd('/')
        if (serverUrl.endsWith("/v1")) {
            serverUrl = serverUrl.dropLast(3).trimEnd('/')
        }
        val bareModel = stripCloudSuffix(model.trim())
        if (serverUrl.isEmpty() || bareModel.isEmpty()) {
            return@withContext null
        }
        val client = http.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val payload = buildJsonObject { put("name", bareModel) }
        val request = Request.Builder()
            .url("$serverUrl/api/show")
            .header("User-Agent", HERMES_USER_AGENT)
            .apply {
                if (!apiKey.isNullOrBlank()) {
                    header("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            .post(
                localJson.encodeToString(JsonObject.serializer(), payload)
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val parsed = try {
                    localJson.parseToJsonElement(body) as? JsonObject
                } catch (e: Exception) {
                    return@withContext null
                } ?: return@withContext null
                val caps = parsed["capabilities"] as? JsonArray
                    ?: return@withContext null
                caps.any { el ->
                    (el as? JsonPrimitive)?.takeIf { it.isString }?.content == "thinking"
                }
            }
        } catch (e: Exception) {
            null
        }
    }
}
