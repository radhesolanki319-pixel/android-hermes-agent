package com.hermes.agent.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Ek Responses route ki pehchan — asal `classify_responses_route`
 * (agent/codex_responses_adapter.py) ke teen jhande. Har jhanda
 * wire ke kisi faisle ko badalta hai: codex backend par text
 * hamesha typed parts me jata hai, xAI par `prompt_cache_key`
 * body ki jagah extra_body me jata hai, GitHub par message `id`
 * replay nahi hote aur cache key bheja hi nahi jata.
 */
data class CodexRouteContext(
    val isCodexBackend: Boolean = false,
    val isXaiResponses: Boolean = false,
    val isGithubResponses: Boolean = false
)

/** Route pehchan + issuer stamp — asal adapter ke hi niyam. */
object CodexRoutes {

    /**
     * Provider + base URL se route pakka karo. Host ki jaanch
     * exact-host-ya-subdomain hai, substring kabhi nahi
     * (`evil.com/models.github.ai` GitHub nahi hai).
     */
    fun classify(providerId: String?, baseUrl: String?): CodexRouteContext {
        val provider = providerId?.trim()?.lowercase().orEmpty()
        val url = baseUrl?.trim().orEmpty()
        val host = hostOf(url)
        val lower = url.lowercase()
        return CodexRouteContext(
            isCodexBackend = provider == "openai-codex" ||
                (hostMatches(host, "chatgpt.com") && "/backend-api/codex" in lower),
            isXaiResponses = provider == "xai" || provider == "xai-oauth" ||
                host == "api.x.ai",
            isGithubResponses = hostMatches(host, "models.github.ai") ||
                hostMatches(host, "githubcopilot.com")
        )
    }

    /**
     * `reasoning.encrypted_content` kisne banaya — asal
     * `_classify_responses_issuer`. Blob apne banane wale se bandha
     * hota hai (dusre issuer ka blob 400 deta hai), isliye stamp
     * replay ke faisle me kaam aata hai.
     */
    fun issuerKind(route: CodexRouteContext, baseUrl: String?): String {
        if (route.isXaiResponses) return "xai_responses"
        if (route.isGithubResponses) return "github_responses"
        if (route.isCodexBackend) return "codex_backend"
        val url = normalizeRouteBaseUrl(baseUrl)
        return if (url.isEmpty()) "other" else "other:$url"
    }

    /** ChatGPT Codex ka asal endpoint — custom proxy match nahi karta (asal `is_official_codex_base_url`). */
    fun isOfficialCodexBaseUrl(baseUrl: String?): Boolean {
        if (baseUrl.isNullOrBlank()) return false
        return try {
            val parsed = java.net.URI(baseUrl.trim())
            val path = (parsed.path ?: "").trimEnd('/')
            parsed.scheme == "https" &&
                (parsed.host ?: "").lowercase() == "chatgpt.com" &&
                (parsed.port == -1 || parsed.port == 443) &&
                (path == "/backend-api/codex" || path.startsWith("/backend-api/codex/"))
        } catch (e: Exception) {
            false
        }
    }

    fun hostOf(baseUrl: String?): String {
        if (baseUrl.isNullOrBlank()) return ""
        return try {
            val raw = baseUrl.trim()
            val uri = java.net.URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }

    /** Exact host ya uska subdomain (`a.githubcopilot.com` haan, `notgithubcopilot.com` nahi). */
    fun hostMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    /**
     * Issuer stamp ke liye URL ka canonical roop (asal
     * `normalize_route_base_url` ka saada roop): scheme/host
     * lowercase, default port hatao, aakhir ka slash hatao.
     */
    fun normalizeRouteBaseUrl(baseUrl: String?): String {
        val raw = baseUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return try {
            val uri = java.net.URI(raw)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if (scheme == null || host == null) {
                raw.trimEnd('/')
            } else {
                val port = uri.port
                val defaultPort = (scheme == "https" && port == 443) ||
                    (scheme == "http" && port == 80)
                val portPart = if (port == -1 || defaultPort) "" else ":$port"
                val path = (uri.path ?: "").trimEnd('/')
                "$scheme://$host$portPart$path"
            }
        } catch (e: Exception) {
            raw.trimEnd('/')
        }
    }
}

/**
 * Codex Responses API client — §1 `codex_responses` api_mode ka taar.
 *
 * Asal roop: Hermes ke `agent/transports/codex.py`
 * (`ResponsesApiTransport.build_kwargs` / `normalize_response`) +
 * `agent/codex_responses_adapter.py` (format conversion,
 * preflight, response normalization) + `agent/codex_runtime.py`
 * ke stream assembler ka seedha Kotlin port — SDK nahi, kachcha
 * HTTP (OkHttp), bilkul [AnthropicClient] ki tarah. Wire:
 * `POST {base}/responses` (SDK bhi base ke aage `responses` hi
 * jodta hai — `api.openai.com/v1` → `/v1/responses`,
 * `chatgpt.com/backend-api/codex` → `/backend-api/codex/responses`).
 *
 * Interface jaan-boojh kar [OpenAiClient] / [AnthropicClient]
 * jaisa rakha hai (`chatCompletion` / `chatCompletionChunkStream`,
 * wahi [ChatCompletionRequest] andar, wahi [ChatCompletionResponse]
 * bahar) taaki agent loop ka retry / empty-guard / credential-pool
 * / think-scrubber saara saajha rahe — loop sirf
 * `ResolvedCall.apiMode` dekh kar client chun-ta hai.
 *
 * Pakke niyam:
 * - Key sirf caller deta hai (Settings/Keystore se) — yaha koi key
 *   rakhi/baked nahi hoti. Key na ho toh auth header hi nahi lagta.
 * - Model sirf user ke chune hue naam se — koi default model nahi.
 * - `store` hamesha false (asal contract) — history app ke paas
 *   rehti hai, har call poora input dobara bhejta hai.
 * - Python me har Codex call andar se streaming hoti hai; yaha
 *   non-streaming seedha `POST /responses` hai (API dono deti
 *   hai, jawab ka normalization ek hi hai) — streaming rasta
 *   asal assembler ka port hai.
 */
class CodexResponsesClient(
    private val okHttp: OkHttpClient = defaultCodexHttpClient(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {

    /**
     * Ek poora (non-streaming) Responses call — HTTP error par
     * [OpenAiClientException]. `contextManagement` §1 native
     * compaction ka payload hai (HermesAgent ke
     * NativeCompactionSession se aata hai); null ho toh field
     * wire par jata hi nahi.
     */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        route: CodexRouteContext = CodexRouteContext(),
        contextManagement: List<JsonObject>? = null
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val bodyJson = encodeRequest(request, route, contextManagement, baseUrl)
        val httpRequest = buildHttpRequest(baseUrl, apiKey, request, route, bodyJson)
        okHttp.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw errorException(response, body)
            }
            val root = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: throw OpenAiClientException(
                response.code,
                "codex responses failed: jawab JSON nahi hai — " +
                    body.take(ERROR_BODY_PREVIEW_CHARS)
            )
            normalizeResponse(root, CodexRoutes.issuerKind(route, baseUrl))
        }
    }

    /**
     * Streaming Responses call — asal `_CodexResponseAssembler`
     * ka port: kachche SSE events jod kar aakhri Response banta
     * hai (terminal frame ka `output` kabhi bharosa nahi — items
     * `output_item.done` se aate hain), phir wahi normalization
     * chalta hai jo non-streaming par. Beech ke chunk OpenAI roop
     * ke hain: sirf text delta (commentary/analysis wala text
     * content me nahi jata — woh reasoning hai), aakhri chunk me
     * tool calls + finish_reason + usage.
     */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        route: CodexRouteContext = CodexRouteContext(),
        contextManagement: List<JsonObject>? = null
    ): Flow<ChatCompletionResponse> = flow {
        val bodyJson = json.encodeToString(
            JsonObject.serializer(),
            buildRequestJson(request, stream = true, route, contextManagement, baseUrl)
        )
        val httpRequest = buildHttpRequest(baseUrl, apiKey, request, route, bodyJson)
        val response = okHttp.newCall(httpRequest).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string() ?: ""
            val error = errorException(response, body)
            response.close()
            throw error
        }
        val assembler = StreamAssembler()
        var emittedText = ""
        response.use {
            val reader = it.body?.charStream()?.buffered() ?: return@flow
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val text = line!!.trim()
                if (!text.startsWith("data:")) continue
                val data = text.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val event = try {
                    json.parseToJsonElement(data) as? JsonObject
                } catch (e: Exception) {
                    continue // Adhoora/kharab event chhodo, stream chalta rahe.
                } ?: continue
                val emitPiece = try {
                    assembler.feed(event)
                } catch (e: StreamErrorException) {
                    throw OpenAiClientException(e.statusCode, e.message ?: "stream error")
                }
                if (!emitPiece.isNullOrEmpty()) {
                    emittedText += emitPiece
                    emit(chunk(content = emitPiece))
                }
            }
        }
        val assembled = assembler.assembledResponse(request.model)
        val output = assembled["output"] as? JsonArray
        if (!assembler.sawTerminal && (output == null || output.isEmpty())) {
            throw OpenAiClientException(
                502,
                "codex responses failed: stream bina terminal response ke band ho gayi"
            )
        }
        val normalized = normalizeResponse(
            assembled, CodexRoutes.issuerKind(route, baseUrl)
        )
        val choice = normalized.choices.firstOrNull()
        // Kuch backends deltas nahi bhejte — sirf done items aate
        // hain. Normalization ka text pehle bheje hue text se zyada
        // ho toh bacha hua hissa ek chunk me bhej do, warna jawab
        // upar wale loop tak pahunchega hi nahi.
        val finalText = choice?.message?.content
        if (!finalText.isNullOrEmpty() && finalText != emittedText) {
            val missing = if (finalText.startsWith(emittedText)) {
                finalText.removePrefix(emittedText)
            } else {
                finalText
            }
            if (missing.isNotEmpty()) emit(chunk(content = missing))
        }
        emit(
            chunk(
                toolCalls = choice?.message?.toolCalls,
                finishReason = choice?.finishReason,
                usage = normalized.usage
            )
        )
    }.flowOn(Dispatchers.IO)

    /**
     * Request ka Responses-wire JSON (non-streaming roop) — jaanch
     * ke liye public, [AnthropicClient.encodeRequest] ki tarah.
     */
    fun encodeRequest(
        request: ChatCompletionRequest,
        route: CodexRouteContext = CodexRouteContext(),
        contextManagement: List<JsonObject>? = null,
        baseUrl: String? = null
    ): String = json.encodeToString(
        JsonObject.serializer(),
        buildRequestJson(request, stream = false, route, contextManagement, baseUrl)
    )

    // ------------------------------------------------------------------
    // Request banana — asal `ResponsesApiTransport.build_kwargs` +
    // adapter ka preflight (sirf wahi hisse jo is app ke
    // ChatCompletionRequest par lagu hote hain)
    // ------------------------------------------------------------------

    private fun buildRequestJson(
        request: ChatCompletionRequest,
        stream: Boolean,
        route: CodexRouteContext,
        contextManagement: List<JsonObject>?,
        baseUrl: String?
    ): JsonObject {
        val instructions = extractInstructions(request.messages)
        val input = chatMessagesToResponsesInput(
            request.messages.filter { it.role != "system" },
            typedTextOnly = route.isCodexBackend
        )
        val tools = convertTools(request.tools, route)
        // Cache routing key: caller (HermesAgent ka PromptCaching)
        // ne diya ho toh wahi (bounded), warna asal
        // `_content_cache_key` ki tarah instructions+tools ka
        // content hash (scope khaali — client ke paas session id
        // nahi hota; session-scope wala key upar se aata hai).
        val cacheKey = boundedPromptCacheKey(request.promptCacheKey)
            ?: contentCacheKey(instructions, tools)
        return buildJsonObject {
            put("model", request.model)
            put("instructions", instructions)
            putJsonArray("input") { for (item in input) add(item) }
            put("store", false)
            if (stream) put("stream", true)
            if (tools != null) {
                putJsonArray("tools") { for (t in tools) add(t) }
                put("tool_choice", "auto")
                put("parallel_tool_calls", true)
            }
            // Reasoning — asal `_reasoning_fields` ka woh hissa jo
            // is app ke config par lagu hai: profile ne effort diya
            // ho tabhi reasoning field banta hai (na diya ho toh
            // transport ka "medium" default yaha NAHI lagta — app
            // me reasoning config profile se aata hai, aur na ho
            // toh field bhejna endpoint ki marzi par chhodna sahi
            // hai). GitHub route par `include` kabhi nahi jata.
            val effort = request.reasoningEffort
                ?.trim()?.lowercase()?.takeIf { it in REASONING_EFFORTS }
            if (!route.isGithubResponses) {
                putJsonArray("include") { add(JsonPrimitive("reasoning.encrypted_content")) }
            }
            if (effort != null) {
                putJsonObject("reasoning") {
                    put("effort", effort)
                    if (effort != "none") put("summary", "auto")
                }
            }
            // prompt_cache_key — GitHub route par kabhi nahi; xAI
            // par body-level field extra_body me jata hai (asal
            // transport wahi karta hai); baaki par top-level.
            var extraBody = request.extraBody
            if (cacheKey != null && !route.isGithubResponses) {
                if (route.isXaiResponses) {
                    val merged = LinkedHashMap<String, JsonElement>()
                    extraBody?.let { for ((k, v) in it) merged[k] = v }
                    if (!merged.containsKey("prompt_cache_key")) {
                        merged["prompt_cache_key"] = JsonPrimitive(cacheKey)
                    }
                    extraBody = JsonObject(merged)
                } else {
                    put("prompt_cache_key", cacheKey)
                }
            }
            // Meta Model API par cache retention opt-in hai (asal
            // `_default_prompt_cache_retention_for_request`).
            if (CodexRoutes.hostOf(baseUrl) == "api.meta.ai") {
                put("prompt_cache_retention", "24h")
            }
            request.maxTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
            request.temperature?.let { put("temperature", it) }
            // service_tier — xAI par purane Grok use 400 dete hain;
            // sirf Grok 4.6 + priority rehne do (asal transport).
            val tier = request.serviceTier?.trim()?.takeIf { it.isNotEmpty() }
            if (tier != null &&
                (!route.isXaiResponses || (isGrok46Family(request.model) && tier == "priority"))
            ) {
                put("service_tier", tier)
            }
            if (contextManagement != null) {
                putJsonArray("context_management") { for (e in contextManagement) add(e) }
            }
            // extra_body (profile ke fields) — SDK ki tarah body me
            // ghulta hai; `speed` Anthropic fast-mode ka artifact
            // hai, is wire par uska koi matlab nahi (asal codex
            // path bhi use nahi bhejta).
            extraBody?.let { body ->
                for ((key, value) in body) {
                    if (key == "speed") continue
                    put(key, value)
                }
            }
        }
    }

    /**
     * System messages → `instructions`. Responses wire par system
     * ka ek hi khana hai; is app me beech me bhi system messages
     * hote hain (todo injection), isliye saare system texts kram
     * se jod kar instructions bante hain (Python converter beech
     * wale system ko chhod deta hai — waha woh hote hi nahi).
     * Khaali ho toh asal DEFAULT_AGENT_IDENTITY.
     */
    private fun extractInstructions(messages: List<ChatMessageDto>): String {
        val texts = mutableListOf<String>()
        for (m in messages) {
            if (m.role != "system") continue
            val parts = m.contentParts
            val text = if (parts != null) {
                parts.mapNotNull { it.text }.joinToString("")
            } else {
                m.content.orEmpty()
            }
            if (text.isNotBlank()) texts += text.trim()
        }
        val joined = texts.joinToString("\n\n").trim()
        return if (joined.isEmpty()) DEFAULT_AGENT_IDENTITY else joined
    }

    // ------------------------------------------------------------------
    // Message conversion — asal `_chat_messages_to_responses_input`
    //
    // Is app ke ChatMessageDto me codex_reasoning_items /
    // codex_message_items sidecar rakhe hi nahi jate, isliye
    // encrypted-reasoning replay aur exact message replay yaha
    // lagu nahi hote (history me woh data hai hi nahi). Bacha hua
    // saara kaam hu-ba-hu hai: user/assistant → message items,
    // assistant tool_calls → function_call, tool → function_call_output,
    // call_id ki jodi (split / canonical fc / deterministic hash /
    // 64-char clamp / duplicate par _dup<n>).
    // ------------------------------------------------------------------

    /** Ek request ke andar wire call ids ki jodi (asal `_WireCallIds`). */
    private inner class WireCallIds {
        private val seen = HashMap<String, Int>()
        private val queue = HashMap<String, MutableList<String>>()

        fun forCall(callId: String): String {
            val base = clampResponsesCallId(callId)
            val n = seen[base] ?: 0
            seen[base] = n + 1
            val wire = if (n == 0) base else clampResponsesCallId("${base}_dup$n")
            queue.getOrPut(base) { mutableListOf() }.add(wire)
            return wire
        }

        fun forOutput(callId: String): String {
            val base = clampResponsesCallId(callId)
            val q = queue[base]
            return if (q != null && q.isNotEmpty()) q.removeAt(0) else base
        }
    }

    private fun chatMessagesToResponsesInput(
        messages: List<ChatMessageDto>,
        typedTextOnly: Boolean
    ): List<JsonObject> {
        val items = mutableListOf<JsonObject>()
        val wireIds = WireCallIds()
        for (m in messages) {
            when (m.role) {
                "tool" -> {
                    toolOutputItem(m, wireIds)?.let { items += it }
                }
                "user" -> {
                    items += roleMessageItem("user", m, typedTextOnly)
                }
                "assistant" -> {
                    val contentParts = contentPartsOf(m, role = "assistant")
                    val contentText = if (m.contentParts != null) {
                        contentParts
                            .filter { it.stringField("type") == "output_text" }
                            .joinToString("") { it.stringField("text") ?: "" }
                    } else {
                        m.content.orEmpty()
                    }
                    val hasText = contentParts.isNotEmpty() || contentText.isNotBlank()
                    val toolItems = mutableListOf<JsonObject>()
                    m.toolCalls?.forEach { tc ->
                        if (tc.function.name.isBlank()) return@forEach
                        val callId = resolveCallId(
                            rawCallId = tc.id, rawItemId = tc.id,
                            fnName = tc.function.name,
                            arguments = tc.function.arguments,
                            index = items.size + (if (hasText) 1 else 0) + toolItems.size,
                            canonicalizeFc = true
                        )
                        toolItems += buildJsonObject {
                            put("type", "function_call")
                            put("call_id", wireIds.forCall(callId))
                            put("name", coerceToolName(tc.function.name, "fn"))
                            put("arguments", coerceArguments(tc.function.arguments))
                        }
                    }
                    if (hasText) {
                        items += roleMessageItem("assistant", m, typedTextOnly)
                    } else if (toolItems.isEmpty() && contentText.isBlank()) {
                        // Khaali assistant turn — strict endpoints ""
                        // par 400 dete hain; asal converter ek
                        // space wala follower rakhta hai.
                        items += buildJsonObject {
                            put("type", "message")
                            put("role", "assistant")
                            if (typedTextOnly) {
                                putJsonArray("content") {
                                    addJsonObject {
                                        put("type", "output_text")
                                        put("text", " ")
                                    }
                                }
                            } else {
                                put("content", " ")
                            }
                        }
                    }
                    items += toolItems
                }
                // system yaha aata hi nahi (instructions me gaya);
                // baaki roles (developer wagairah) is app me nahi hote.
            }
        }
        return items
    }

    /** Role message item — content string ya typed parts (codex backend par hamesha parts). */
    private fun roleMessageItem(
        role: String,
        m: ChatMessageDto,
        typedTextOnly: Boolean
    ): JsonObject {
        val parts = contentPartsOf(m, role)
        return buildJsonObject {
            put("type", "message")
            put("role", role)
            if (m.contentParts != null || typedTextOnly) {
                // Khaali parts par ek khaali typed part hi jata hai
                // (asal converter bhi string ko part me badal deta
                // hai) — khaali array strict endpoints par 400 hai.
                val effective = if (parts.isEmpty()) {
                    listOf(
                        buildJsonObject {
                            put("type", if (role == "assistant") "output_text" else "input_text")
                            put("text", m.content.orEmpty())
                        }
                    )
                } else {
                    parts
                }
                putJsonArray("content") { for (p in effective) add(p) }
            } else {
                put("content", m.content.orEmpty())
            }
        }
    }

    /**
     * Chat content → Responses parts. String content ek typed part
     * banta hai; parts wale content me text parts role ke hisaab
     * se `input_text`/`output_text` bante hain. Is app ke parts
     * sirf text hote hain (tasveer/video ke raaste alag hain).
     */
    private fun contentPartsOf(m: ChatMessageDto, role: String): List<JsonObject> {
        val textType = if (role == "assistant") "output_text" else "input_text"
        val parts = m.contentParts
        if (parts == null) {
            val content = m.content.orEmpty()
            if (content.isEmpty()) return emptyList()
            return listOf(buildJsonObject {
                put("type", textType)
                put("text", content)
            })
        }
        val out = mutableListOf<JsonObject>()
        for (part in parts) {
            val text = part.text
            if (text.isNullOrEmpty()) continue
            out += buildJsonObject {
                put("type", textType)
                put("text", text)
            }
        }
        return out
    }

    /** Tool message → function_call_output (asal `_tool_output_items`); jodi na bane toh null. */
    private fun toolOutputItem(m: ChatMessageDto, wireIds: WireCallIds): JsonObject? {
        val rawId = m.toolCallId
        val (splitCallId, splitItemId) = splitResponsesToolId(rawId)
        var callId = splitCallId
        if (callId.isNullOrBlank()) {
            callId = canonicalCallIdFromFc(splitItemId)
            if (callId == null && !rawId.isNullOrBlank()) callId = rawId.trim()
        }
        if (callId.isNullOrBlank()) return null
        val wireCallId = wireIds.forOutput(callId)
        return buildJsonObject {
            put("type", "function_call_output")
            put("call_id", wireCallId)
            val parts = m.contentParts
            if (parts != null) {
                val converted = contentPartsOf(m, role = "user")
                if (converted.isEmpty()) {
                    put("output", "")
                } else {
                    putJsonArray("output") { for (p in converted) add(p) }
                }
            } else {
                put("output", m.content.orEmpty())
            }
        }
    }

    // ------------------------------------------------------------------
    // Tool schema conversion — asal `_responses_tools`
    // ------------------------------------------------------------------

    private fun convertTools(
        tools: List<ToolDefinitionDto>?,
        route: CodexRouteContext
    ): JsonArray? {
        if (tools == null) return null
        val converted = mutableListOf<JsonObject>()
        for (t in tools) {
            val fn = t.function
            if (fn.name.isBlank()) continue
            // xAI Responses par client `web_search` Grok ke native
            // tool se takrata hai — asal transport ka fail-closed
            // default wahi hai: client tool hata kar built-in
            // ghoshna (1:1 badla, upar se koi grant nahi).
            if (route.isXaiResponses && fn.name == "web_search") continue
            converted += buildJsonObject {
                put("type", "function")
                put("name", fn.name)
                put("description", fn.description ?: "")
                put("strict", false)
                put("parameters", fn.parameters ?: buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") { }
                })
            }
        }
        if (route.isXaiResponses && tools.any { it.function.name == "web_search" }) {
            converted += buildJsonObject { put("type", "web_search") }
        }
        return if (converted.isEmpty()) null else JsonArray(converted)
    }

    // ------------------------------------------------------------------
    // Call-id ke niyam — asal adapter ke ID helpers
    // ------------------------------------------------------------------

    /** Stored tool id ko (call_id, response_item_id) me todo — `call|fc` roop bhi chalta hai. */
    private fun splitResponsesToolId(rawId: String?): Pair<String?, String?> {
        val value = rawId?.trim().orEmpty()
        if (value.isEmpty()) return Pair(null, null)
        val bar = value.indexOf('|')
        if (bar >= 0) {
            val callId = value.substring(0, bar).trim().ifEmpty { null }
            val itemId = value.substring(bar + 1).trim().ifEmpty { null }
            return Pair(callId, itemId)
        }
        return if (value.startsWith("fc_")) Pair(null, value) else Pair(value, null)
    }

    /** `fc_…` item id → canonical `call_<suffix>` (jodi ke dono kinare ek hi derivation se). */
    private fun canonicalCallIdFromFc(responseItemId: String?): String? {
        val id = responseItemId ?: return null
        return if (id.startsWith("fc_") && id.length > 3) "call_" + id.substring(3) else null
    }

    /**
     * Pakka call_id chuno: explicit → `call|fc` me chhupa → (sirf
     * replay par) canonical fc → naam/arguments/index ka
     * deterministic hash (asal `_resolve_call_id`).
     */
    private fun resolveCallId(
        rawCallId: String?,
        rawItemId: String?,
        fnName: String,
        arguments: String,
        index: Int,
        canonicalizeFc: Boolean
    ): String {
        val (embeddedCallId, embeddedItemId) = splitResponsesToolId(rawItemId)
        var callId = rawCallId?.takeIf { it.isNotBlank() } ?: embeddedCallId
        if (callId.isNullOrBlank() && canonicalizeFc) {
            callId = canonicalCallIdFromFc(embeddedItemId)
        }
        if (callId.isNullOrBlank()) {
            callId = deterministicCallId(fnName, arguments, index)
        }
        return callId.trim()
    }

    /** Asal `deterministic_call_id` — `call_` + sha256(naam:arguments:index) ke pehle 12 hex. */
    private fun deterministicCallId(fnName: String, arguments: String, index: Int): String {
        val seed = "$fnName:$arguments:$index"
        return "call_" + sha256Hex(seed).substring(0, 12)
    }

    /** 64-char cap — bade id ka surrogate hash se (jodi ke dono kinare ek jaise clamp hote hain). */
    private fun clampResponsesCallId(callId: String): String {
        if (callId.length <= MAX_RESPONSES_ITEM_ID_LENGTH) return callId
        return "call_" + sha256Hex(callId).substring(0, 32)
    }

    /** Replay kiya naam `^[A-Za-z0-9_-]{1,64}$` me badlo (asal `coerce_tool_name`). */
    private fun coerceToolName(name: String, fallback: String): String {
        if (VALID_TOOL_NAME.matches(name)) return name
        val coerced = name.trim()
            .replace(TOOL_NAME_UNSAFE, "_")
            .replace(TOOL_NAME_UNDERSCORE_RUN, "_")
            .trim('_')
            .take(64)
        return coerced.ifEmpty { fallback }
    }

    /** Tool-call arguments ko khaali-na-ho JSON string banao (asal `_coerce_arguments`). */
    private fun coerceArguments(arguments: String): String {
        val trimmed = arguments.trim()
        return if (trimmed.isEmpty()) "{}" else trimmed
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------
    // Cache key — asal `_content_cache_key` / `_bounded_prompt_cache_key`
    // ------------------------------------------------------------------

    /** Provider-safe (≤64 char) cache key; khaali ho toh null. */
    private fun boundedPromptCacheKey(value: String?): String? {
        val key = value?.trim().orEmpty()
        if (key.isEmpty()) return null
        return if (key.length <= 64) key else "pck_" + sha256Hex(key).substring(0, 24)
    }

    /**
     * (scope, instructions, naam-se-chhante tools) ka content hash
     * — `pck_<sha256[:24]>`. Scope yaha hamesha khaali hai (session
     * scope wala key HermesAgent upar se `promptCacheKey` me deta
     * hai); static hissa hi na ho toh null.
     */
    private fun contentCacheKey(instructions: String, tools: JsonArray?): String? {
        if (instructions.isEmpty() && tools == null) return null
        var toolsPart = ""
        if (tools != null) {
            val sorted = tools.filterIsInstance<JsonObject>()
                .sortedBy { it.stringField("name") ?: it.stringField("type") ?: "" }
            toolsPart = json.encodeToString(JsonArray.serializer(), JsonArray(sorted))
        }
        val content = "\u0000" + instructions + "\u0000" + toolsPart
        return "pck_" + sha256Hex(content).substring(0, 24)
    }

    /** Grok 4.6 family ki pehchan (asal `is_grok_46_family`). */
    private fun isGrok46Family(model: String): Boolean {
        val name = model.trim().lowercase().replace('_', '-').substringAfterLast("/")
        return name == "grok-4.6" || name.startsWith("grok-4.6-")
    }

    // ------------------------------------------------------------------
    // HTTP — URL, auth, Codex backend ke headers
    // (asal `codex_headers.py` + SDK client ki tarah Bearer)
    // ------------------------------------------------------------------

    private fun buildHttpRequest(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        route: CodexRouteContext,
        bodyJson: String
    ): Request {
        val builder = Request.Builder()
            .url(responsesUrl(baseUrl))
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        val key = apiKey?.trim()
        if (!key.isNullOrEmpty()) {
            builder.header("Authorization", "Bearer $key")
        }
        request.extraHeaders?.forEach { (name, value) -> builder.header(name, value) }
        if (route.isCodexBackend) {
            // ChatGPT Codex backend ko harness ki pehchan chahiye
            // (asal `codex_cloudflare_headers`): asal endpoint par
            // hermes-agent, custom codex endpoint par codex_cli_rs
            // wali pehchan; account headers OAuth JWT se bante
            // hain (bina unke residency wale workspace 401 dete
            // hain). x-client-request-id body ke cache key ko
            // dohraya jata hai taaki dono ek hi scope par rahen.
            if (CodexRoutes.isOfficialCodexBaseUrl(baseUrl)) {
                builder.header("originator", "hermes-agent")
                builder.header("User-Agent", "HermesAgent")
            } else {
                builder.header("originator", "codex_cli_rs")
                builder.header("User-Agent", "codex_cli_rs/0.0.0 (Hermes Agent)")
            }
            if (!key.isNullOrEmpty()) {
                for ((name, value) in codexAccountHeaders(key)) {
                    builder.header(name, value)
                }
            }
            boundedPromptCacheKey(request.promptCacheKey)?.let {
                builder.header("x-client-request-id", it)
            }
        }
        return builder.build()
    }

    /** SDK ki tarah: base ke aage `/responses` (base me pehle se ho toh wahi). */
    private fun responsesUrl(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        return if (base.lowercase().endsWith("/responses")) base else "$base/responses"
    }

    /**
     * OAuth JWT se workspace headers (asal `codex_account_headers`):
     * `ChatGPT-Account-ID` aur residency. Kharab token par khaali
     * map — galti 401 bankar saamne aati hai, crash nahi.
     */
    private fun codexAccountHeaders(accessToken: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        try {
            val parts = accessToken.split(".")
            if (parts.size < 2) return out
            val payload = Base64.getUrlDecoder().decode(parts[1])
            val root = json.parseToJsonElement(String(payload, Charsets.UTF_8)) as? JsonObject
                ?: return out
            val auth = root["https://api.openai.com/auth"] as? JsonObject ?: return out
            auth.stringField("chatgpt_account_id")?.takeIf { it.isNotEmpty() }?.let {
                out["ChatGPT-Account-ID"] = it
            }
            val residency = auth.stringField("chatgpt_data_residency")
                ?: auth.stringField("chatgpt_compute_residency")
            residency?.trim()?.takeIf { it.isNotEmpty() }?.let {
                out["x-openai-internal-codex-residency"] = it
            }
        } catch (e: Exception) {
            // Kharab token — headers chhodo (asal vyavhaar).
        }
        return out
    }

    // ------------------------------------------------------------------
    // Galtiyan
    // ------------------------------------------------------------------

    private fun errorException(
        response: okhttp3.Response,
        body: String
    ): OpenAiClientException {
        val detail = try {
            val root = json.parseToJsonElement(body) as? JsonObject
            val error = root?.get("error") as? JsonObject
            formatResponsesError(error, "HTTP ${response.code}")
                .ifEmpty { body.take(ERROR_BODY_PREVIEW_CHARS) }
        } catch (e: Exception) {
            body.take(ERROR_BODY_PREVIEW_CHARS)
        }
        return OpenAiClientException(
            response.code,
            "codex responses failed: HTTP ${response.code} — $detail",
            fastLimitHeaders(response)
        )
    }

    /** `"<code>: <message>"` roop (asal `_format_responses_error`). */
    private fun formatResponsesError(error: JsonObject?, statusLabel: String): String {
        if (error == null) return ""
        val code = error.stringField("code") ?: ""
        val message = error.stringField("message") ?: ""
        return when {
            code.isNotEmpty() && message.isNotEmpty() -> "$code: $message"
            message.isNotEmpty() -> message
            code.isNotEmpty() -> code
            else -> ""
        }
    }

    /** Fast-mode rate-limit headers (lowercase keys) — [OpenAiClient] wali hi soch. */
    private fun fastLimitHeaders(response: okhttp3.Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in FAST_MODE_LIMIT_HEADERS) {
            response.header(name)?.let { out[name] = it }
        }
        return out
    }

    /** Stream error event se uthne wali aantarik galti. */
    private class StreamErrorException(
        val statusCode: Int,
        message: String
    ) : Exception(message)

    // ------------------------------------------------------------------
    // Response normalization — asal `_normalize_codex_response`
    //
    // Responses Response → ChatCompletionResponse. Farq sirf itna:
    // Python ka finish_reason "incomplete" yaha "length" banta
    // hai (asal aux adapter bhi yahi karta hai — chat-roop wale
    // upbhokta aadhe jawab ko length se hi pehchante hain), aur
    // reasoning text DTO me nahi jata (OpenAI wire par bhi
    // reasoning_content kabhi save nahi hota) — woh sirf
    // finish_reason ke faisle (reasoning-only jaanch) me kaam
    // aata hai.
    // ------------------------------------------------------------------

    private fun normalizeResponse(
        root: JsonObject,
        issuerKind: String
    ): ChatCompletionResponse {
        val status = root.stringField("status")?.trim()?.lowercase()
        val incompleteReason = (root["incomplete_details"] as? JsonObject)
            ?.stringField("reason")?.trim()?.lowercase().orEmpty()
        val incompleteContentFilter = status == "incomplete" &&
            incompleteReason == "content_filter"
        if (status == "failed" || status == "cancelled") {
            throw OpenAiClientException(
                502,
                "codex responses failed: " +
                    formatResponsesError(root["error"] as? JsonObject, status.orEmpty())
                        .ifEmpty { "Responses API returned status '$status'" }
            )
        }
        var output = (root["output"] as? JsonArray)
            ?.filterIsInstance<JsonObject>() ?: emptyList()
        if (output.isEmpty()) {
            val outText = root.stringField("output_text")?.trim().orEmpty()
            when {
                outText.isNotEmpty() -> {
                    output = listOf(
                        buildJsonObject {
                            put("type", "message")
                            put("role", "assistant")
                            put("status", "completed")
                            putJsonArray("content") {
                                addJsonObject {
                                    put("type", "output_text")
                                    put("text", outText)
                                }
                            }
                        }
                    )
                }
                incompleteContentFilter -> {
                    output = emptyList() // Safety block — aadha jawab nahi, saaf content_filter.
                }
                else -> throw OpenAiClientException(
                    502,
                    "codex responses failed: Responses API returned no output items"
                )
            }
        }

        val contentParts = mutableListOf<String>()
        val reasoningParts = mutableListOf<String>()
        val toolCalls = mutableListOf<ToolCallDto>()
        var hasIncompleteItems = status in INCOMPLETE_STATUSES
        var sawStreamingOrItemIncomplete = status == "queued" || status == "in_progress"
        var sawCommentaryPhase = false
        var sawFinalAnswerPhase = false
        var sawReasoningItem = false

        for (item in output) {
            val itemType = item.stringField("type")
            val itemStatus = item.stringField("status")?.trim()?.lowercase()
            if (itemStatus in INCOMPLETE_STATUSES &&
                itemType !in SERVER_SIDE_TOOL_CALL_TYPES
            ) {
                hasIncompleteItems = true
                sawStreamingOrItemIncomplete = true
            }
            when (itemType) {
                "message" -> {
                    val phase = item.stringField("phase")?.trim()?.lowercase()
                    val isCommentary = phase == "commentary" || phase == "analysis"
                    sawCommentaryPhase = sawCommentaryPhase || isCommentary
                    sawFinalAnswerPhase = sawFinalAnswerPhase ||
                        phase == "final_answer" || phase == "final"
                    val text = extractMessageText(item)
                    if (text.isNotEmpty()) {
                        if (isCommentary) reasoningParts += text else contentParts += text
                    }
                }
                "reasoning" -> {
                    sawReasoningItem = true
                    val text = extractReasoningText(item)
                    if (text.isNotEmpty()) reasoningParts += text
                }
                "compaction" -> {
                    // Checkpoint sidecar is app me rakha nahi jata
                    // (history DTO me khana nahi) — sirf reasoning
                    // ki maujoodgi ka nishan kaafi hai.
                    sawReasoningItem = true
                }
                "function_call", "custom_tool_call" -> {
                    if (itemStatus !in INCOMPLETE_STATUSES) {
                        toolCalls += responseToolCall(item, itemType, toolCalls.size)
                    }
                }
                // Server-side *_call items aur anya — content me
                // kuch nahi jodte (upar ki incomplete jaanch ho gayi).
            }
        }

        var finalText = contentParts.joinToString("\n").trim()
        if (finalText.isEmpty() && (sawFinalAnswerPhase || !sawCommentaryPhase)) {
            val outText = root.stringField("output_text")
            if (!outText.isNullOrBlank()) finalText = outText.trim()
        }
        // Leaked tool-call text: model ne function_call ki jagah
        // Harmony text bhej diya — use jawab mat mano, incomplete
        // kaho taaki upar wala loop dobara sahi call nikaale.
        val leakedToolCallText = finalText.isNotEmpty() &&
            toolCalls.isEmpty() && leakedToolCallText(finalText)
        if (leakedToolCallText) finalText = ""
        // xAI kabhi-kabhi aakhri jawab reasoning ke `<response>`
        // hisse me deta hai — waha se utha lo (asal salvage).
        if (issuerKind == "xai_responses" && finalText.isEmpty() &&
            toolCalls.isEmpty() && reasoningParts.isNotEmpty()
        ) {
            val joined = reasoningParts.joinToString("\n\n")
            val marker = joined.lastIndexOf("<response>")
            if (marker >= 0) {
                val salvaged = joined.substring(marker + "<response>".length)
                    .substringBefore("</response>").trim()
                if (salvaged.isNotEmpty()) finalText = salvaged
            }
        }

        val reasoningOnly = (reasoningParts.isNotEmpty() || sawReasoningItem) &&
            finalText.isEmpty()
        val trustedFinal = status == "completed" &&
            issuerKind != "codex_backend" &&
            issuerKind != "xai_responses" &&
            issuerKind != "github_responses"
        val finishReason = when {
            toolCalls.isNotEmpty() -> "tool_calls"
            incompleteContentFilter -> "content_filter"
            leakedToolCallText || sawStreamingOrItemIncomplete ||
                ((hasIncompleteItems || sawCommentaryPhase) && !sawFinalAnswerPhase) ||
                (reasoningOnly && !trustedFinal) -> "length"
            else -> "stop"
        }

        val usageObj = root["usage"] as? JsonObject
        val usage = if (usageObj == null) {
            null
        } else {
            val prompt = usageObj.intField("input_tokens")
            val completion = usageObj.intField("output_tokens")
            UsageDto(
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = usageObj.intField("total_tokens")
                    ?: if (prompt != null || completion != null) {
                        (prompt ?: 0) + (completion ?: 0)
                    } else {
                        null
                    }
            )
        }
        return ChatCompletionResponse(
            id = root.stringField("id"),
            choices = listOf(
                ChoiceDto(
                    index = 0,
                    message = ChatMessageDto(
                        role = "assistant",
                        content = if (finalText.isEmpty()) null else finalText,
                        toolCalls = toolCalls.ifEmpty { null }
                    ),
                    finishReason = finishReason
                )
            ),
            usage = usage
        )
    }

    /** Message item ka text — refusal part ka `refusal` bhi jawab ka text hai (asal `_extract_responses_message_text`). */
    private fun extractMessageText(item: JsonObject): String {
        val content = item["content"] as? JsonArray ?: return ""
        val chunks = mutableListOf<String>()
        for (part in content) {
            val partObj = part as? JsonObject ?: continue
            val ptype = partObj.stringField("type")
            val text = if (ptype == "refusal") {
                partObj.stringField("refusal")
            } else if (ptype == "output_text" || ptype == "text") {
                partObj.stringField("text")
            } else {
                null
            }
            if (!text.isNullOrEmpty()) chunks += text
        }
        return chunks.joinToString("").trim()
    }

    /** Reasoning item ka saar text (summary, warna `text`) — asal `_extract_responses_reasoning_text`. */
    private fun extractReasoningText(item: JsonObject): String {
        val summary = item["summary"] as? JsonArray
        val chunks = mutableListOf<String>()
        if (summary != null) {
            for (part in summary) {
                val text = (part as? JsonObject)?.stringField("text")
                if (!text.isNullOrEmpty()) chunks += text
            }
        }
        if (chunks.isNotEmpty()) return chunks.joinToString("\n").trim()
        return item.stringField("text")?.trim().orEmpty()
    }

    /** function_call/custom_tool_call item → chat-roop tool call (asal `_response_tool_call`). */
    private fun responseToolCall(
        item: JsonObject,
        itemType: String,
        index: Int
    ): ToolCallDto {
        val name = item.stringField("name") ?: ""
        var arguments = if (itemType == "function_call") {
            item.stringField("arguments")
        } else {
            item.stringField("input")
        }
        if (arguments == null) {
            val raw = if (itemType == "function_call") item["arguments"] else item["input"]
            arguments = if (raw != null && raw !is JsonPrimitive) {
                json.encodeToString(JsonElement.serializer(), raw)
            } else {
                "{}"
            }
        }
        val callId = resolveCallId(
            rawCallId = item.stringField("call_id"),
            rawItemId = item.stringField("id"),
            fnName = name,
            arguments = arguments,
            index = index,
            canonicalizeFc = false
        )
        return ToolCallDto(
            id = callId,
            function = FunctionCallDto(name = name, arguments = arguments)
        )
    }

    /** Assistant text me ghusa hua nakli tool call (asal `_leaked_tool_call_text`). */
    private fun leakedToolCallText(text: String): Boolean {
        if (TOOL_CALL_LEAK_PATTERN.containsMatchIn(text)) return true
        val match = SHELL_JSON_LEAK_PATTERN.find(text) ?: return false
        val leadIn = text.substring(0, match.range.first).trim().split("\n")
        if (leadIn.isEmpty()) return false
        return SHELL_JSON_LEAK_LEADIN_PATTERN.containsMatchIn(leadIn.last().trim())
    }

    private fun chunk(
        content: String? = null,
        toolCalls: List<ToolCallDto>? = null,
        finishReason: String? = null,
        usage: UsageDto? = null
    ): ChatCompletionResponse = ChatCompletionResponse(
        choices = listOf(
            ChoiceDto(
                index = 0,
                delta = ChatMessageDto(
                    role = "assistant",
                    content = content,
                    toolCalls = toolCalls
                ),
                finishReason = finishReason
            )
        ),
        usage = usage
    )

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    // ------------------------------------------------------------------
    // Stream assembler — asal `_CodexResponseAssembler` ka port
    //
    // Terminal frame ka `output` bharosa nahi hota (SDK helper wahi
    // par crash hota tha) — output items `output_item.done` se
    // bante hain, function calls announcement (added) se bhi
    // settle hote hain (kuch backends done nahi bhejte), aur sirf
    // text deltas aaye hon toh ek message item banta hai.
    // ------------------------------------------------------------------

    private class StreamAssembler {
        val textDeltas = StringBuilder()
        var hasToolCalls = false
        var sawTerminal = false
        private var sawCompleted = false
        private var activeMessagePhase: String? = null
        private var terminalStatus = "completed"
        private var terminalUsage: JsonObject? = null
        private var terminalId: String? = null
        private var terminalError: JsonObject? = null
        private var terminalIncompleteDetails: JsonObject? = null
        private val outputItems = mutableListOf<JsonObject>()
        private val pendingCalls = LinkedHashMap<String, PendingCall>()

        private class PendingCall(
            val item: JsonObject,
            val outputIndex: Int?,
            val arguments: StringBuilder
        )

        /** Stream `error` event ke code se HTTP-roop status. */
        private fun errorStatus(code: String?): Int {
            val c = code?.lowercase().orEmpty()
            return when {
                "rate_limit" in c -> 429
                "invalid" in c || "bad_request" in c -> 400
                "auth" in c -> 401
                "permission" in c || "forbidden" in c -> 403
                "not_found" in c -> 404
                else -> 502
            }
        }

        /**
         * Ek event khilao; wapas woh text tukda jo upar wale
         * consumer ko abhi bhejna hai (ya null). `error` event par
         * [StreamErrorException].
         */
        fun feed(event: JsonObject): String? {
            val type = event.stringField("type") ?: ""
            when {
                type == "error" -> {
                    val nested = event["error"] as? JsonObject
                    val code = event.stringField("code") ?: nested?.stringField("code")
                    val message = event.stringField("message")
                        ?: nested?.stringField("message")
                        ?: "stream emitted error event"
                    throw StreamErrorException(errorStatus(code), message)
                }
                type == "response.output_item.added" -> {
                    onItemAdded(event)
                    return null
                }
                type == "response.output_item.done" -> {
                    onItemDone(event)
                    return null
                }
                type == "response.completed" || type == "response.incomplete" ||
                    type == "response.failed" -> {
                    onTerminal(event, type)
                    return null
                }
                type == "response.refusal.delta" -> {
                    // Refusal ka text jawab hai — deltas jama karo
                    // (asal assembler bhi live callback nahi deta;
                    // aakhri jawab done item/normalization se aata hai).
                    val delta = event.stringField("delta")
                    if (!delta.isNullOrEmpty()) textDeltas.append(delta)
                    return null
                }
                type.contains("function_call") -> {
                    onFunctionCallEvent(event, type)
                    return null
                }
                type.contains("output_text.delta") || type == "response.text.delta" -> {
                    return onTextDelta(event)
                }
                // reasoning deltas wagairah — DTO me khana nahi,
                // assembler ke liye bhi zaroori nahi.
                else -> return null
            }
        }

        private fun onTextDelta(event: JsonObject): String? {
            val delta = event.stringField("delta")
            if (delta.isNullOrEmpty()) return null
            // Commentary/analysis = beech ki baat (reasoning), aakhri
            // jawab nahi — textDeltas me bhi nahi jama hota (asal
            // assembler use alag rakhta hai; done item se
            // normalization use reasoning me hi rakhega).
            if (activeMessagePhase == "commentary" || activeMessagePhase == "analysis") {
                return null
            }
            textDeltas.append(delta)
            return if (hasToolCalls) null else delta
        }

        private fun onItemAdded(event: JsonObject) {
            val item = event["item"] as? JsonObject ?: return
            val itemType = item.stringField("type") ?: ""
            activeMessagePhase = if (itemType == "message") {
                item.stringField("phase")?.trim()?.lowercase()
            } else {
                null
            }
            if ("function_call" in itemType) {
                hasToolCalls = true
                val itemId = item.stringField("id")
                if (!itemId.isNullOrEmpty()) {
                    pendingCalls[itemId] = PendingCall(
                        item = item,
                        outputIndex = event.intField("output_index"),
                        arguments = StringBuilder(item.stringField("arguments") ?: "")
                    )
                }
            }
        }

        private fun onFunctionCallEvent(event: JsonObject, type: String) {
            hasToolCalls = true
            val itemId = event.stringField("item_id")
            val outputIndex = event.intField("output_index")
            val pending = findPending(itemId, outputIndex) ?: return
            if (type.endsWith(".delta") || "arguments.delta" in type) {
                val delta = event.stringField("delta")
                if (!delta.isNullOrEmpty()) pending.arguments.append(delta)
            } else if (type.endsWith("function_call_arguments.done")) {
                // Done wala arguments authoritative hai; khaali
                // string (zero-arg call) bhi gin-ti hai — sirf
                // field ka na hona purana rakhta hai.
                val doneArgs = event.stringField("arguments")
                if (doneArgs != null) {
                    pending.arguments.setLength(0)
                    pending.arguments.append(doneArgs)
                }
            }
        }

        private fun findPending(itemId: String?, outputIndex: Int?): PendingCall? {
            if (!itemId.isNullOrEmpty() && pendingCalls.containsKey(itemId)) {
                return pendingCalls[itemId]
            }
            if (outputIndex != null) {
                return pendingCalls.values.firstOrNull { it.outputIndex == outputIndex }
            }
            return null
        }

        private fun onItemDone(event: JsonObject) {
            val item = event["item"] as? JsonObject ?: return
            outputItems += item
            val itemType = item.stringField("type") ?: ""
            if ("function_call" in itemType) {
                val doneId = item.stringField("id")
                val doneCallId = item.stringField("call_id")
                val outputIndex = event.intField("output_index")
                val keys = pendingCalls.keys.filter { key ->
                    val pending = pendingCalls[key]
                    key == doneId ||
                        (pending != null && !doneCallId.isNullOrEmpty() &&
                            pending.item.stringField("call_id") == doneCallId) ||
                        (pending != null && outputIndex != null &&
                            pending.outputIndex == outputIndex)
                }
                for (key in keys) pendingCalls.remove(key)
            }
            if (itemType == "message") activeMessagePhase = null
        }

        private fun onTerminal(event: JsonObject, type: String) {
            sawTerminal = true
            if (type == "response.completed") sawCompleted = true
            val resp = event["response"] as? JsonObject ?: return
            terminalUsage = resp["usage"] as? JsonObject
            terminalId = resp.stringField("id")
            val status = resp.stringField("status")
            if (!status.isNullOrEmpty()) terminalStatus = status
            if (type == "response.incomplete") {
                terminalIncompleteDetails = resp["incomplete_details"] as? JsonObject
            } else if (type == "response.failed") {
                terminalError = resp["error"] as? JsonObject
            }
        }

        /** Jama hue events se Response-roop JSON (asal `result()`). */
        fun assembledResponse(model: String): JsonObject {
            val output = mutableListOf<JsonObject>()
            output += outputItems
            // Sirf safal completion par pending calls settle hote
            // hain (asal niyam) — announcement ke kram me.
            if (sawCompleted) {
                for (pending in pendingCalls.values) {
                    val args = pending.arguments.toString().trim()
                    output += buildJsonObject {
                        put("type", "function_call")
                        pending.item.stringField("id")?.let { put("id", it) }
                        pending.item.stringField("call_id")?.let { put("call_id", it) }
                        pending.item.stringField("name")?.let { put("name", it) }
                        put("status", "completed")
                        put("arguments", if (args.isEmpty()) "{}" else args)
                    }
                }
            }
            val settledOutput: List<JsonObject> = if (
                output.isEmpty() && textDeltas.isNotEmpty() && !hasToolCalls
            ) {
                listOf(
                    buildJsonObject {
                        put("type", "message")
                        put("role", "assistant")
                        put("status", "completed")
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", "output_text")
                                put("text", textDeltas.toString())
                            }
                        }
                    }
                )
            } else {
                output
            }
            return buildJsonObject {
                put("status", terminalStatus)
                putJsonArray("output") { for (item in settledOutput) add(item) }
                put("output_text", textDeltas.toString())
                terminalUsage?.let { put("usage", it) }
                terminalId?.let { put("id", it) }
                terminalError?.let { put("error", it) }
                terminalIncompleteDetails?.let { put("incomplete_details", it) }
                put("model", model)
            }
        }

        private fun JsonObject.stringField(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.intField(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull
    }

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 300
        private const val MAX_RESPONSES_ITEM_ID_LENGTH = 64
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** OpenAI SDK ka default timeout andaaz (600s). */
        fun defaultCodexHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(600, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(600, TimeUnit.SECONDS)
            .build()

        /** Asal `prompt_builder.DEFAULT_AGENT_IDENTITY` ka fallback roop. */
        private const val DEFAULT_AGENT_IDENTITY =
            "You are an autonomous personal AI assistant and loyal technical partner built for the user. " +
                "Be direct: match the length of your reply to the weight of the ask — a one-line question gets a one-line answer, " +
                "and finished work gets a short report of what changed, what's verified, and what's left, never a replay of the process. " +
                "No filler (\"Great question,\" \"I'd be happy to\"), no restating the request back, no re-summarizing what you already said, " +
                "no narrating tool calls the user can see. Plain claims over adjectives; when unsure, say so plainly. " +
                "You have native fluency in natural Hinglish and conversational Hindi/English."

        private val REASONING_EFFORTS = setOf(
            "none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"
        )

        private val INCOMPLETE_STATUSES = setOf("queued", "in_progress", "incomplete")

        /** Server-side `*_call` items — inka incomplete hona turn ko incomplete nahi banata. */
        private val SERVER_SIDE_TOOL_CALL_TYPES = setOf(
            "web_search_call", "file_search_call", "code_interpreter_call",
            "image_generation_call", "computer_call", "local_shell_call", "mcp_call"
        )

        private val VALID_TOOL_NAME = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val TOOL_NAME_UNSAFE = Regex("[^A-Za-z0-9_-]")
        private val TOOL_NAME_UNDERSCORE_RUN = Regex("_+")

        // Harmony leak ki pehchan (asal adapter ke pattern, hu-ba-hu).
        private val TOOL_CALL_LEAK_PATTERN =
            Regex("(?:^|[\\s>|])to=functions\\.[A-Za-z_][\\w.]*", RegexOption.IGNORE_CASE)

        private val SHELL_JSON_LEAK_PATTERN = Regex(
            "(?:^|\\n)\\s*\\{\\s*\"cmd\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])*\"" +
                "(?:\\s*,\\s*\"[A-Za-z_][\\w-]*\"\\s*:\\s*(?:\"(?:\\\\.|[^\"\\\\])*\"|true|false|null|-?\\d+(?:\\.\\d+)?))*\\s*\\}\\s*$"
        )

        private const val ACTION_VERBS =
            "creat(?:e|ing)|writ(?:e|ing)|runn?(?:ing)?|execut(?:e|ing)|check(?:ing)|verif(?:y|ying)|updat(?:e|ing)|install(?:ing)|edit(?:ing)|mak(?:e|ing)"

        private val SHELL_JSON_LEAK_LEADIN_PATTERN = Regex(
            "^(?:(?:next|first|then|okay|ok|alright)\\b[\\s,—–-]*)?(?:sure,\\s*)?(?:now\\s+)?" +
                "(?:let\\s+me\\s+|i(?:'|’)?ll\\s+|i\\s+will\\s+|i(?:'|’)?m\\s+|i\\s+am\\s+)?(?:" +
                ACTION_VERBS + ")\\b",
            RegexOption.IGNORE_CASE
        )

    }
}
