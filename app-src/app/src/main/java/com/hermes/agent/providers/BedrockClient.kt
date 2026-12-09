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
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Bedrock guardrail ki pehchan (asal `bedrock_guardrail_config` —
 * config.yaml `bedrock.guardrail` ka Android roop; Settings §4 se
 * aayega, abhi [ProviderConfigStore] me rakha jata hai)।
 */
data class BedrockGuardrail(
    val identifier: String,
    val version: String,
    /** Converse ka `streamProcessingMode` — rakha ho toh waisa hi jata hai. */
    val streamProcessingMode: String? = null,
    /** `trace` ki setting ("ENABLED" / "DISABLED" / asal config value)। */
    val trace: String? = null
)

/**
 * Bedrock ke URL/region/model pehchan wale niyam — asal
 * `agent/bedrock_adapter.py` ke route hisse ka port।
 */
object BedrockRoutes {

    /** Geo/global cross-region inference-profile prefixes (asal `_BEDROCK_PROFILE_PREFIXES` + OpenAI wale `in`)। */
    private val PROFILE_PREFIXES = setOf(
        "global", "us", "eu", "apac", "ap", "au", "jp", "ca", "sa", "me", "af", "in"
    )

    /** Bedrock-hosted OpenAI GPT models (bare in-region IDs) — asal `BEDROCK_OPENAI_RESPONSES_MODEL_IDS`। */
    val OPENAI_RESPONSES_MODEL_IDS: Set<String> = setOf(
        "openai.gpt-6-astra", "openai.gpt-6.1-sol", "openai.gpt-6-sol", "openai.gpt-6-luna",
        "openai.gpt-5.5", "openai.gpt-5.6-sol", "openai.gpt-5.6-terra", "openai.gpt-5.6-luna"
    )

    private val MANTLE_HOST_REGEX =
        Regex("^bedrock-mantle\\.([a-z0-9-]+)\\.api\\.aws$", RegexOption.IGNORE_CASE)

    private val RUNTIME_REGION_REGEX =
        Regex("bedrock-runtime\\.([a-z0-9-]+)\\.", RegexOption.IGNORE_CASE)

    /** Asal default region (`resolve_bedrock_region` ka aakhri padaav)। */
    const val DEFAULT_REGION = "us-east-1"

    /**
     * `bedrock-runtime.<region>.amazonaws.com` URL se region
     * (asal `bedrock_region_from_runtime_url`; na mile toh
     * [DEFAULT_REGION])।
     */
    fun regionFromRuntimeUrl(baseUrl: String?): String {
        val match = RUNTIME_REGION_REGEX.find(baseUrl ?: "") ?: return DEFAULT_REGION
        return match.groupValues[1].lowercase()
    }

    /** Base URL Bedrock runtime ka host hai ya nahi (ladder ke host niyam jaisa)। */
    fun isBedrockRuntimeBaseUrl(baseUrl: String?): Boolean {
        val host = hostOf(baseUrl)
        return host.startsWith("bedrock-runtime.") &&
            (host == "amazonaws.com" || host.endsWith(".amazonaws.com"))
    }

    /**
     * Bedrock-hosted OpenAI model ki pehchan (asal
     * `parse_bedrock_openai_model_id`): `(bareId, profilePrefix)`
     * ya null। Bare ID par prefix "" hota hai।
     */
    fun parseBedrockOpenAiModelId(modelId: String?): Pair<String, String>? {
        var normalized = (modelId ?: "").trim().lowercase()
        var prefix = ""
        val dot = normalized.indexOf('.')
        if (dot > 0) {
            val head = normalized.substring(0, dot)
            val rest = normalized.substring(dot + 1)
            if (head in PROFILE_PREFIXES && rest.startsWith("openai.")) {
                normalized = rest
                prefix = head
            }
        }
        return if (normalized in OPENAI_RESPONSES_MODEL_IDS) Pair(normalized, prefix) else null
    }

    /** Asal `bedrock_openai_uses_mantle` — bare in-region ID hi Mantle par jata hai। */
    fun bedrockOpenAiUsesMantle(modelId: String?): Boolean {
        val parsed = parseBedrockOpenAiModelId(modelId) ?: return false
        return parsed.second.isEmpty()
    }

    /** Mantle host se region (asal `bedrock_openai_region_from_base_url`); na ho toh null। */
    fun bedrockOpenAiRegionFromBaseUrl(baseUrl: String?): String? {
        val host = hostOf(baseUrl)
        val match = MANTLE_HOST_REGEX.matchEntire(host) ?: return null
        return match.groupValues[1].lowercase()
    }

    /** Asal `is_bedrock_openai_base_url` — Mantle host + khaali/`/openai`/`/openai/v1` path। */
    fun isBedrockOpenAiBaseUrl(baseUrl: String?): Boolean {
        if (bedrockOpenAiRegionFromBaseUrl(baseUrl) == null) return false
        val path = try {
            URI((baseUrl ?: "").trim()).path ?: ""
        } catch (e: Exception) {
            ""
        }.trimEnd('/').lowercase()
        return path.isEmpty() || path == "/openai" || path == "/openai/v1"
    }

    /** Asal `bedrock_openai_base_url` — Mantle ka OpenAI-compatible base। */
    fun bedrockOpenAiBaseUrl(region: String): String {
        val resolved = region.trim().ifEmpty { DEFAULT_REGION }
        return "https://bedrock-mantle.$resolved.api.aws/openai/v1"
    }

    private fun hostOf(baseUrl: String?): String {
        val raw = (baseUrl ?: "").trim()
        if (raw.isEmpty()) return ""
        return try {
            val uri = URI(if ("://" in raw) raw else "//$raw")
            (uri.host ?: "").lowercase().trimEnd('.')
        } catch (e: Exception) {
            ""
        }
    }
}

/**
 * AWS Signature Version 4 signing — asal boto3/botocore ke
 * `SigV4Auth` ka seedha port (wahi canonical request, wahi
 * HMAC-SHA256 ki chain)। Sirf utne headers sign hote hain jo
 * request me asal me bheje jate hain (content-type, host,
 * x-amz-date, x-amz-security-token) — botocore bhi bheje hue
 * headers hi sign karta hai।
 */
object AwsSigV4 {

    private val AMZ_DATE_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val DATE_STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

    /**
     * Ek HTTP request ke liye signed headers banao. Lauta hua map
     * asal request me lagana hai — isme `Authorization`,
     * `X-Amz-Date` aur (session token ho toh)
     * `X-Amz-Security-Token` hote hain।
     */
    fun signedHeaders(
        method: String,
        url: String,
        contentType: String?,
        body: ByteArray,
        credentials: AwsCredentials,
        region: String,
        service: String,
        now: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC)
    ): Map<String, String> {
        val uri = URI(url)
        val host = if (uri.port > 0) "${uri.host}:${uri.port}" else (uri.host ?: "")
        val amzDate = AMZ_DATE_FORMAT.format(now)
        val dateStamp = DATE_STAMP_FORMAT.format(now)

        val headers = sortedMapOf<String, String>()
        if (contentType != null) headers["content-type"] = contentType
        headers["host"] = host
        headers["x-amz-date"] = amzDate
        val sessionToken = credentials.sessionToken?.trim()?.takeIf { it.isNotEmpty() }
        if (sessionToken != null) headers["x-amz-security-token"] = sessionToken

        val canonicalHeaders = headers.entries.joinToString("") { "${it.key}:${it.value.trim()}\n" }
        val signedHeaderNames = headers.keys.joinToString(";")
        val payloadHash = sha256Hex(body)
        val canonicalUri = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val canonicalRequest = listOf(
            method.uppercase(), canonicalUri, "", canonicalHeaders, signedHeaderNames, payloadHash
        ).joinToString("\n")

        val scope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = listOf(
            "AWS4-HMAC-SHA256", amzDate, scope, sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
        ).joinToString("\n")

        var key = hmacSha256("AWS4${credentials.secretAccessKey}".toByteArray(Charsets.UTF_8), dateStamp)
        key = hmacSha256(key, region)
        key = hmacSha256(key, service)
        key = hmacSha256(key, "aws4_request")
        val signature = hex(hmacSha256(key, stringToSign))

        val out = LinkedHashMap<String, String>()
        out["X-Amz-Date"] = amzDate
        if (sessionToken != null) out["X-Amz-Security-Token"] = sessionToken
        out["Authorization"] =
            "AWS4-HMAC-SHA256 Credential=${credentials.accessKeyId}/$scope, " +
            "SignedHeaders=$signedHeaderNames, Signature=$signature"
        return out
    }

    internal fun sha256Hex(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }
}

/**
 * AWS Bedrock Converse client — §1 `bedrock_converse` api_mode ka taar।
 *
 * Asal roop: `agent/bedrock_adapter.py` ka seedha Kotlin port —
 * boto3 ki jagah kachcha HTTPS (OkHttp): `POST
 * {bedrock-runtime host}/model/{modelId}/converse` aur streaming
 * ke liye `/converse-stream` (AWS EventStream binary framing,
 * jise boto3 andar se parsta hai — yaha [EventStreamReader])।
 * Interface [OpenAiClient] jaisa rakha hai (`chatCompletion` /
 * `chatCompletionChunkStream`, wahi [ChatCompletionRequest]
 * andar, wahi [ChatCompletionResponse] bahar) taaki agent loop
 * ka saara saajha dimag (retry, empty guard, pool rotation,
 * think scrubber) is wire par bhi waisa hi chale।
 *
 * Auth (asal credential chain ka Android roop):
 * - Pehle [AwsCredentials] (access key + secret, Keystore me
 *   user ke rakhe hue) — SigV4 signing, bilkul boto3 ki tarah।
 * - Woh na hon toh caller ki di hui key Bedrock API key
 *   (bearer token, asal `AWS_BEARER_TOKEN_BEDROCK`) ki tarah
 *   `Authorization: Bearer` me jati hai।
 * - Dono na hon toh saaf 401 galti — koi baked credential
 *   kabhi nahi, aur boto3 ka ambient chain (env / ~/.aws /
 *   instance metadata) Android par hai hi nahi (imaandari se:
 *   yahi is roop ki seema hai)।
 * Model sirf user ke chune hue naam se — koi default nahi।
 * Region: config override > base URL ke host se > `us-east-1`
 * (asal `resolve_bedrock_region` ka aakhri padaav)।
 */
class BedrockClient(
    private val okHttp: OkHttpClient = defaultBedrockHttpClient(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
) {

    // ---------------------------------------------------------------
    // Public surface (OpenAiClient jaisa)
    // ---------------------------------------------------------------

    /**
     * Ek poora (non-streaming) Converse call — HTTP error par
     * [OpenAiClientException]। cachePoint ki server-verdict par
     * ek baar marker gir akar dobara (asal
     * `recover_from_cache_point_rejection`)।
     */
    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        credentials: AwsCredentials? = null,
        regionOverride: String? = null,
        guardrail: BedrockGuardrail? = null
    ): ChatCompletionResponse = withContext(Dispatchers.IO) {
        val region = resolveRegion(baseUrl, regionOverride)
        val body = buildConverseBody(request, guardrail, rejectedPlacements(request.model))
        try {
            val raw = postConverse(baseUrl, region, request.model, body, stream = false, apiKey, credentials)
            return@withContext normalizeConverseResponse(parseJsonObject(raw, "bedrock converse"))
        } catch (e: OpenAiClientException) {
            // cachePoint ki server-verdict: marker gira kar ek
            // baar dobara (asal `call_converse` ki recovery)।
            val placement = cachePointRejectionPlacement(e.message)
            val stripped = placement?.let { stripCachePoints(body, it) }
            if (placement == null || stripped == null) throw e
            noteCachePointRejection(request.model, placement)
            val raw = postConverse(baseUrl, region, request.model, stripped, stream = false, apiKey, credentials)
            return@withContext normalizeConverseResponse(parseJsonObject(raw, "bedrock converse"))
        }
    }

    /**
     * Streaming Converse call — EventStream events ko
     * OpenAI-chunk roop me badal kar Flow me deta hai:
     * - text delta → content delta (asal Python callback
     *   toolUse ke baad text delta rokta hai; is app me delta
     *   hi aakhri jawab banta hai, isliye saara text jata hai
     *   — aakhri normalized jawab se mel khata hua),
     * - toolUse start/input delta → wahi block index par
     *   tool-call delta,
     * - messageStop + metadata → finish_reason + usage wala
     *   aakhri chunk।
     * Stream `messageStop` se pehle khatm ho toh 502
     * (asal `EmptyStreamError`)। IAM ne streaming mana kiya
     * ho toh ek baar non-streaming converse se jawab
     * (asal `_fall_back_to_converse`)।
     */
    fun chatCompletionChunkStream(
        baseUrl: String,
        apiKey: String?,
        request: ChatCompletionRequest,
        credentials: AwsCredentials? = null,
        regionOverride: String? = null,
        guardrail: BedrockGuardrail? = null
    ): Flow<ChatCompletionResponse> = flow {
        val region = resolveRegion(baseUrl, regionOverride)
        var body = buildConverseBody(request, guardrail, rejectedPlacements(request.model))
        var recovered = false
        while (true) {
            val httpRequest = buildHttpRequest(
                baseUrl, region, request.model, body, stream = true, apiKey, credentials
            )
            val response = okHttp.newCall(httpRequest).execute()
            if (!response.isSuccessful) {
                val raw = response.body?.string() ?: ""
                val error = errorException(response.code, raw, "bedrock converse stream")
                response.close()
                // Asal kram: pehle cachePoint recovery, phir
                // streaming-denied par non-streaming fallback।
                if (!recovered) {
                    val placement = cachePointRejectionPlacement(error.message)
                    if (placement != null) {
                        val stripped = stripCachePoints(body, placement)
                        if (stripped != null) {
                            noteCachePointRejection(request.model, placement)
                            body = stripped
                            recovered = true
                            continue
                        }
                    }
                }
                if (isStreamingAccessDenied(error)) {
                    val full = chatCompletion(baseUrl, apiKey, request, credentials, regionOverride, guardrail)
                    for (chunk in responseAsChunks(full)) emit(chunk)
                    return@flow
                }
                throw error
            }
            response.use {
                val stream = it.body?.byteStream()?.buffered()
                    ?: throw OpenAiClientException(502, "bedrock converse stream: jawab ka body khaali hai")
                val assembler = StreamAssembler()
                assembler.consume(stream) { chunk -> emit(chunk) }
                emit(assembler.finishChunk())
            }
            return@flow
        }
    }.flowOn(Dispatchers.IO)

    /** Converse request body ka JSON (modelId URL me jata hai, body me nahi) — jaanch ke liye khula। */
    fun encodeRequest(request: ChatCompletionRequest, guardrail: BedrockGuardrail? = null): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildConverseBody(request, guardrail, rejectedPlacements(request.model))
        )

    // ---------------------------------------------------------------
    // HTTP + auth
    // ---------------------------------------------------------------

    private fun resolveRegion(baseUrl: String, regionOverride: String?): String {
        val explicit = regionOverride?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        if (BedrockRoutes.isBedrockRuntimeBaseUrl(baseUrl)) {
            return BedrockRoutes.regionFromRuntimeUrl(baseUrl)
        }
        return BedrockRoutes.DEFAULT_REGION
    }

    private fun converseUrl(baseUrl: String, region: String, model: String, stream: Boolean): String {
        val root = baseUrl.trim().trimEnd('/').ifEmpty {
            "https://bedrock-runtime.$region.amazonaws.com"
        }
        val suffix = if (stream) "converse-stream" else "converse"
        return "$root/model/${encodePathSegment(model)}/$suffix"
    }

    private fun buildHttpRequest(
        baseUrl: String,
        region: String,
        model: String,
        body: JsonObject,
        stream: Boolean,
        apiKey: String?,
        credentials: AwsCredentials?
    ): Request {
        val bodyBytes = json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8)
        val url = converseUrl(baseUrl, region, model, stream)
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
        if (stream) {
            builder.header("Accept", "application/vnd.amazon.eventstream")
        }
        val aws = credentials?.takeIf {
            it.accessKeyId.isNotBlank() && it.secretAccessKey.isNotBlank()
        }
        when {
            aws != null -> {
                val signed = AwsSigV4.signedHeaders(
                    method = "POST",
                    url = url,
                    contentType = "application/json",
                    body = bodyBytes,
                    credentials = aws,
                    region = region,
                    service = "bedrock"
                )
                for ((name, value) in signed) builder.header(name, value)
            }
            !apiKey.isNullOrBlank() -> builder.header("Authorization", "Bearer ${apiKey.trim()}")
            else -> throw OpenAiClientException(
                401,
                "bedrock: koi credential nahi — Settings me AWS access key + secret rakho, " +
                    "ya Bedrock API key (bearer token) provider ki key me do"
            )
        }
        return builder.build()
    }

    private suspend fun postConverse(
        baseUrl: String,
        region: String,
        model: String,
        body: JsonObject,
        stream: Boolean,
        apiKey: String?,
        credentials: AwsCredentials?
    ): String {
        val httpRequest = buildHttpRequest(baseUrl, region, model, body, stream, apiKey, credentials)
        return okHttp.newCall(httpRequest).execute().use { response ->
            val raw = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw errorException(response.code, raw, "bedrock converse")
            }
            raw
        }
    }

    /**
     * Poora (non-streaming) jawab streaming roop ke chunks me —
     * streaming-denied fallback ke liye: agent ka accumulator
     * sirf delta padhta hai, isliye pehle chunk me poora
     * content + tool calls (index ke saath), dusre me
     * finish_reason + usage।
     */
    private fun responseAsChunks(response: ChatCompletionResponse): List<ChatCompletionResponse> {
        val choice = response.choices.firstOrNull() ?: return listOf(response)
        val message = choice.message
        val deltaCalls = message?.toolCalls?.mapIndexed { index, tc ->
            ToolCallDto(
                id = tc.id,
                type = "function",
                index = index,
                function = tc.function
            )
        }
        val contentChunk = ChatCompletionResponse(
            choices = listOf(
                ChoiceDto(
                    index = 0,
                    delta = ChatMessageDto(
                        role = "assistant",
                        content = message?.content,
                        toolCalls = deltaCalls
                    )
                )
            )
        )
        val finishChunk = ChatCompletionResponse(
            choices = listOf(
                ChoiceDto(
                    index = 0,
                    delta = ChatMessageDto(role = "assistant", content = null),
                    finishReason = choice.finishReason
                )
            ),
            usage = response.usage
        )
        return listOf(contentChunk, finishChunk)
    }

    private fun parseJsonObject(raw: String, what: String): JsonObject {
        return try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: throw OpenAiClientException(502, "$what: jawab JSON nahi hai — ${raw.take(ERROR_BODY_PREVIEW_CHARS)}")
    }

    /** AWS ki galti wali body (`__type`/`message`) se saaf exception। */
    private fun errorException(statusCode: Int, rawBody: String, what: String): OpenAiClientException {
        var type: String? = null
        var message: String? = null
        try {
            val obj = json.parseToJsonElement(rawBody) as? JsonObject
            if (obj != null) {
                type = obj.stringField("__type") ?: obj.stringField("code")
                message = obj.stringField("message") ?: obj.stringField("Message")
            }
        } catch (e: Exception) {
            // Body JSON nahi — preview hi kaafi hai।
        }
        val detail = when {
            type != null && message != null -> "$type: $message"
            message != null -> message
            else -> rawBody.take(ERROR_BODY_PREVIEW_CHARS)
        }
        return OpenAiClientException(statusCode, "$what failed: HTTP $statusCode — $detail")
    }

    /** Asal `is_streaming_access_denied_error` — IAM ne InvokeModelWithResponseStream mana kiya। */
    private fun isStreamingAccessDenied(error: OpenAiClientException): Boolean {
        val msg = (error.message ?: "").lowercase()
        if ("invokemodelwithresponsestream" !in msg) return false
        if (error.statusCode == 403) return true
        return "not authorized" in msg || "accessdenied" in msg
    }

    /** RFC 3986 path segment encoding (unreserved set ke bahar sab %XX)। */
    private fun encodePathSegment(value: String): String {
        val sb = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val v = byte.toInt() and 0xFF
            val c = v.toChar()
            val unreserved = (v in 0x41..0x5A) || (v in 0x61..0x7A) || (v in 0x30..0x39) ||
                c == '-' || c == '_' || c == '.' || c == '~'
            if (unreserved) {
                sb.append(c)
            } else {
                sb.append('%').append(String.format("%02X", v))
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------
    // Request conversion — asal convert_messages_to_converse /
    // convert_tools_to_converse / build_converse_kwargs
    // ---------------------------------------------------------------

    private fun buildConverseBody(
        request: ChatCompletionRequest,
        guardrail: BedrockGuardrail?,
        suppressedPlacements: Set<String>
    ): JsonObject {
        val model = request.model
        val (systemBlocks, converseMessages) = convertMessagesToConverse(request.messages)
        val cacheAt = if (modelSupportsPromptCache(model)) {
            CACHE_POINT_PLACEMENTS - suppressedPlacements
        } else {
            emptySet()
        }

        val body = buildJsonObject {
            putJsonArray("messages") { for (m in converseMessages) add(m) }
            if (systemBlocks != null) {
                putJsonArray("system") {
                    for (b in systemBlocks) add(b)
                    if ("system" in cacheAt) add(CACHE_POINT_BLOCK)
                }
            }
            // inferenceConfig — khaali ho toh bheja hi nahi jata
            // (asal build_converse_kwargs ka aakhri niyam)।
            val inference = buildJsonObject {
                request.maxTokens?.let { put("maxTokens", it) }
                val temperature = request.temperature
                if (temperature != null &&
                    !forbidsSamplingParams(model) &&
                    !GROK_NO_SAMPLING_REGEX.containsMatchIn(model)
                ) {
                    put("temperature", temperature)
                }
            }
            if (inference.isNotEmpty()) put("inferenceConfig", inference)
            val tools = request.tools
            if (!tools.isNullOrEmpty() && modelSupportsToolUse(model)) {
                putJsonObject("toolConfig") {
                    putJsonArray("tools") {
                        for (t in tools) add(toolToConverse(t))
                        if ("tools" in cacheAt) add(CACHE_POINT_BLOCK)
                    }
                }
            }
            if (guardrail != null) {
                putJsonObject("guardrailConfig") {
                    put("guardrailIdentifier", guardrail.identifier)
                    put("guardrailVersion", guardrail.version)
                    guardrail.streamProcessingMode?.takeIf { it.isNotBlank() }
                        ?.let { put("streamProcessingMode", it) }
                    guardrail.trace?.takeIf { it.isNotBlank() }?.let { put("trace", it) }
                }
            }
        }
        if ("messages" in cacheAt && converseMessages.size >= 2) {
            return addMessageCachePoint(body)
        }
        return body
    }

    /**
     * Dusri-nayi message ke content ke aakhir me cachePoint
     * (asal `build_converse_kwargs` ka messages wala hissa —
     * body JSON banne ke baad naya object bana kar)।
     */
    private fun addMessageCachePoint(body: JsonObject): JsonObject {
        val messages = body["messages"] as? JsonArray ?: return body
        if (messages.size < 2) return body
        val targetIndex = messages.size - 2
        val target = messages[targetIndex] as? JsonObject ?: return body
        val content = target["content"] as? JsonArray ?: return body
        if (content.isEmpty()) return body
        val newContent = JsonArray(content + CACHE_POINT_BLOCK)
        val newTarget = JsonObject(target + ("content" to newContent))
        val newMessages = JsonArray(messages.mapIndexed { i, m -> if (i == targetIndex) newTarget else m })
        return JsonObject(body + ("messages" to newMessages))
    }

    /** OpenAI tool def → Converse `{"toolSpec": {...}}` (asal `convert_tools_to_converse`)। */
    private fun toolToConverse(tool: ToolDefinitionDto): JsonObject = buildJsonObject {
        putJsonObject("toolSpec") {
            put("name", tool.function.name)
            put("description", tool.function.description ?: "")
            putJsonObject("inputSchema") {
                put(
                    "json",
                    tool.function.parameters
                        ?: buildJsonObject {
                            put("type", "object")
                            putJsonObject("properties") {}
                        }
                )
            }
        }
    }

    /**
     * OpenAI messages → (system blocks ya null, Converse messages)
     * — asal `convert_messages_to_converse`: tool results user
     * turn me `toolResult` bante hain; ek jaise role wale padosi
     * ghul jate hain; shuru/aakhir me user turn lazmi (na ho toh
     * placeholder pad)।
     *
     * Seema: is app ke DTO me reasoning/redacted blocks ka khana
     * hi nahi hai, isliye asal ka `bedrock_content_blocks`
     * sidecar replay yaha nahi hai (Anthropic raaste par bhi
     * thinking replay nahi hota — wahi seema)। Tasveer wale
     * parts bhi DTO me nahi hain (sirf text parts), isliye
     * image block ka badlav yaha lagu nahi।
     */
    private fun convertMessagesToConverse(
        messages: List<ChatMessageDto>
    ): Pair<List<JsonObject>?, List<JsonObject>> {
        val systemBlocks = mutableListOf<JsonObject>()
        val converse = mutableListOf<JsonObject>()
        val converseContents = mutableListOf<MutableList<JsonObject>>()

        fun appendTurn(role: String, blocks: List<JsonObject>) {
            if (converse.isNotEmpty() &&
                (converse.last()["role"] as? JsonPrimitive)?.contentOrNull == role
            ) {
                converseContents.last().addAll(blocks)
                val last = converse.last()
                converse[converse.lastIndex] = buildJsonObject {
                    put("role", role)
                    putJsonArray("content") { for (b in converseContents.last()) add(b) }
                }
            } else {
                val content = blocks.toMutableList()
                converseContents.add(content)
                converse.add(buildJsonObject {
                    put("role", role)
                    putJsonArray("content") { for (b in content) add(b) }
                })
            }
        }

        for (msg in messages) {
            when (msg.role) {
                "system" -> systemBlocks.addAll(systemBlocksOf(msg))
                "tool" -> appendTurn(
                    "user",
                    listOf(buildJsonObject {
                        putJsonObject("toolResult") {
                            put("toolUseId", msg.toolCallId ?: "")
                            putJsonArray("content") {
                                add(buildJsonObject { put("text", safeText(msg.content)) })
                            }
                        }
                    })
                )
                "assistant" -> {
                    val blocks = assistantBlocksOf(msg)
                    appendTurn("assistant", blocks.ifEmpty { listOf(PLACEHOLDER_BLOCK) })
                }
                "user" -> appendTurn("user", contentBlocksOf(msg))
                else -> appendTurn("user", contentBlocksOf(msg))
            }
        }
        if (converse.isNotEmpty() &&
            (converse.first()["role"] as? JsonPrimitive)?.contentOrNull != "user"
        ) {
            converse.add(
                0,
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") { add(PLACEHOLDER_BLOCK) }
                }
            )
        }
        if (converse.isNotEmpty() &&
            (converse.last()["role"] as? JsonPrimitive)?.contentOrNull != "user"
        ) {
            converse.add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") { add(PLACEHOLDER_BLOCK) }
                }
            )
        }
        return Pair(systemBlocks.ifEmpty { null }, converse)
    }

    /** System content → text blocks; khaali hisse gir jate hain (asal `_system_blocks`)। */
    private fun systemBlocksOf(msg: ChatMessageDto): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        val parts = msg.contentParts
        if (parts != null) {
            for (part in parts) {
                val text = part.text ?: continue
                if (text.isNotBlank()) out.add(buildJsonObject { put("text", text) })
            }
        } else {
            val text = msg.content ?: ""
            if (text.isNotBlank()) out.add(buildJsonObject { put("text", text) })
        }
        return out
    }

    /** User content → Converse blocks (asal `_convert_content_to_converse`; DTO me sirf text parts hain)। */
    private fun contentBlocksOf(msg: ChatMessageDto): List<JsonObject> {
        val parts = msg.contentParts
        val blocks = mutableListOf<JsonObject>()
        if (parts != null) {
            for (part in parts) {
                if (part.type == "text") {
                    blocks.add(buildJsonObject { put("text", safeText(part.text)) })
                }
                // Aur kisi type ke part ka data DTO me hai hi
                // nahi (image_url ka URL khana nahi) — chhoda।
            }
        } else if (msg.content != null) {
            blocks.add(buildJsonObject { put("text", safeText(msg.content)) })
        }
        return blocks.ifEmpty { listOf(PLACEHOLDER_BLOCK) }
    }

    /** Assistant message → blocks: pehle text, phir tool calls (asal `_assistant_blocks`)। */
    private fun assistantBlocksOf(msg: ChatMessageDto): List<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        val parts = msg.contentParts
        if (parts != null) {
            // List roop: har text part safeText ke saath (asal
            // `_convert_content_to_converse`)।
            for (part in parts) {
                if (part.type == "text") {
                    blocks.add(buildJsonObject { put("text", safeText(part.text)) })
                }
            }
        } else {
            // String roop: sirf non-blank text hi block banta hai।
            val text = msg.content
            if (!text.isNullOrBlank()) {
                blocks.add(buildJsonObject { put("text", text) })
            }
        }
        for (tc in msg.toolCalls ?: emptyList()) {
            blocks.add(buildJsonObject {
                putJsonObject("toolUse") {
                    put("toolUseId", tc.id)
                    put("name", tc.function.name)
                    put("input", parseToolArgs(tc.function.arguments))
                }
            })
        }
        return blocks
    }

    /** Tool ke arguments (JSON string) → JsonElement; kharab par {} (asal `_parse_tool_args`)। */
    private fun parseToolArgs(args: String?): JsonElement {
        if (args.isNullOrBlank()) return JsonObject(emptyMap())
        return try {
            json.parseToJsonElement(args)
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    /** Khaali/whitespace text → placeholder (asal `_safe_text`; Converse khaali text block mana karta hai)। */
    private fun safeText(text: String?): String {
        val value = text ?: ""
        return if (value.isBlank()) EMPTY_TEXT_PLACEHOLDER else value
    }

    // ---------------------------------------------------------------
    // Response conversion — asal normalize_converse_response
    // ---------------------------------------------------------------

    private fun normalizeConverseResponse(root: JsonObject): ChatCompletionResponse {
        val parts = ResponseParts()
        val content = ((root["output"] as? JsonObject)
            ?.get("message") as? JsonObject)
            ?.get("content") as? JsonArray
        if (content != null) {
            for (element in content) {
                val block = element as? JsonObject ?: continue
                val text = block.stringField("text")
                val toolUse = block["toolUse"] as? JsonObject
                if (text != null) {
                    parts.textParts.add(text)
                } else if (toolUse != null) {
                    val input = toolUse["input"] as? JsonObject ?: JsonObject(emptyMap())
                    parts.toolCalls.add(
                        ToolCallDto(
                            id = toolUse.stringField("toolUseId") ?: "",
                            type = "function",
                            function = FunctionCallDto(
                                name = toolUse.stringField("name") ?: "",
                                arguments = json.encodeToString(JsonObject.serializer(), input)
                            )
                        )
                    )
                }
                // reasoningContent: DTO me reasoning ka khana
                // nahi — gira diya (asal Python use
                // reasoning_content me rakhta hai; app ki wahi
                // seema jo Anthropic raaste par hai)।
            }
        }
        val usageData = usageInts(root["usage"] as? JsonObject)
        return parts.build(usageData, root.stringField("stopReason") ?: "end_turn")
    }

    private fun usageInts(usage: JsonObject?): Map<String, Int> {
        if (usage == null) return emptyMap()
        val out = HashMap<String, Int>()
        for (key in listOf("inputTokens", "outputTokens", "cacheReadInputTokens", "cacheWriteInputTokens")) {
            out[key] = usage.intField(key) ?: 0
        }
        return out
    }

    /** Sync/stream dono normalizers ka saajha jod (asal `_ResponseParts`)। */
    private inner class ResponseParts {
        val textParts = mutableListOf<String>()
        val toolCalls = mutableListOf<ToolCallDto>()

        fun build(usageData: Map<String, Int>, stopReason: String): ChatCompletionResponse {
            val cacheRead = usageData["cacheReadInputTokens"] ?: 0
            val cacheWrite = usageData["cacheWriteInputTokens"] ?: 0
            val outputTokens = usageData["outputTokens"] ?: 0
            // Converse ka inputTokens cache tokens ko alag
            // rakhta hai; OpenAI ka prompt_tokens unhe jod kar
            // aata hai (asal build() ka hisaab)।
            val promptTokens = (usageData["inputTokens"] ?: 0) + cacheRead + cacheWrite
            var finish = STOP_REASON_TO_FINISH[stopReason] ?: "stop"
            if (toolCalls.isNotEmpty() && finish == "stop") finish = "tool_calls"
            val message = ChatMessageDto(
                role = "assistant",
                content = if (textParts.isEmpty()) null else textParts.joinToString("\n"),
                toolCalls = toolCalls.ifEmpty { null }
            )
            return ChatCompletionResponse(
                choices = listOf(
                    ChoiceDto(index = 0, message = message, finishReason = finish)
                ),
                usage = UsageDto(
                    promptTokens = promptTokens,
                    completionTokens = outputTokens,
                    totalTokens = promptTokens + outputTokens
                )
            )
        }
    }

    // ---------------------------------------------------------------
    // Streaming — asal stream_converse_with_callbacks ka Flow roop
    // ---------------------------------------------------------------

    /**
     * EventStream events ko jod kar OpenAI chunks banata hai।
     * Blocks `contentBlockIndex` se pehchane jate hain (asal
     * wala niyam — text blocks ko contentBlockStart nahi milta,
     * isliye index hi pehchan hai, starts ki ginati nahi)।
     */
    private inner class StreamAssembler {
        private val parts = ResponseParts()
        private val textBuffers = HashMap<Int, StringBuilder>()
        private val toolArgs = HashMap<Int, StringBuilder>()
        private val toolMeta = HashMap<Int, Pair<String, String>>()
        private val seenBlockIndices = HashSet<Int>()
        private var currentBlockIndex: Int? = null
        private var currentToolIndex: Int? = null
        private var stopReason: String? = null
        private var usageData: Map<String, Int> = emptyMap()

        suspend fun consume(stream: InputStream, emit: suspend (ChatCompletionResponse) -> Unit) {
            val reader = EventStreamReader(stream)
            while (true) {
                val event = reader.next() ?: break
                handle(event, emit)
            }
            if (stopReason == null) {
                throw OpenAiClientException(
                    502,
                    "bedrock converse stream: stream messageStop se pehle khatm ho gaya; jawab adhoora hai"
                )
            }
        }

        fun finishChunk(): ChatCompletionResponse =
            parts.build(usageData, stopReason ?: "end_turn")

        private suspend fun handle(
            event: EventStreamReader.Event,
            emit: suspend (ChatCompletionResponse) -> Unit
        ) {
            val messageType = event.headers[":message-type"]
            if (messageType == "exception" || messageType == "error") {
                val type = event.headers[":exception-type"]
                    ?: event.headers[":error-code"] ?: "UnknownError"
                val payloadText = String(event.payload, Charsets.UTF_8)
                var detail = payloadText.take(ERROR_BODY_PREVIEW_CHARS)
                try {
                    val obj = json.parseToJsonElement(payloadText) as? JsonObject
                    val msg = obj?.stringField("message") ?: obj?.stringField("Message")
                    if (msg != null) detail = msg
                } catch (e: Exception) {
                    // Payload JSON nahi — preview hi rakho।
                }
                throw OpenAiClientException(
                    exceptionStatus(type),
                    "bedrock converse stream $type: $detail"
                )
            }
            val eventType = event.headers[":event-type"] ?: return
            val payload = try {
                json.parseToJsonElement(String(event.payload, Charsets.UTF_8)) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return
            when (eventType) {
                "contentBlockStart" -> {
                    val idx = blockIndex(payload, newBlock = true)
                    currentBlockIndex = idx
                    val start = payload["start"] as? JsonObject
                    val toolUse = start?.get("toolUse") as? JsonObject
                    if (toolUse != null) {
                        val id = toolUse.stringField("toolUseId") ?: ""
                        val name = toolUse.stringField("name") ?: ""
                        toolMeta[idx] = Pair(id, name)
                        toolArgs[idx] = StringBuilder()
                        currentToolIndex = idx
                        emit(toolDeltaChunk(idx, id, name, ""))
                    }
                }
                "contentBlockDelta" -> {
                    val idx = blockIndex(payload, newBlock = false)
                    currentBlockIndex = idx
                    val delta = payload["delta"] as? JsonObject ?: return
                    val text = delta.stringField("text")
                    val toolUse = delta["toolUse"] as? JsonObject
                    when {
                        text != null -> {
                            val buffer = textBuffers.getOrPut(idx) { StringBuilder() }
                            buffer.append(text)
                            emit(textDeltaChunk(text))
                        }
                        toolUse != null -> {
                            // Asal: toolUse delta sirf tab jab
                            // koi tool block khula ho।
                            val target = currentToolIndex
                            val inputDelta = toolUse.stringField("input") ?: ""
                            if (target != null && inputDelta.isNotEmpty()) {
                                toolArgs.getOrPut(target) { StringBuilder() }.append(inputDelta)
                                emit(toolDeltaChunk(target, "", "", inputDelta))
                            }
                        }
                        else -> {
                            // reasoningContent delta — DTO me
                            // khana nahi, gira diya।
                        }
                    }
                }
                "contentBlockStop" -> {
                    val idx = blockIndex(payload, newBlock = false)
                    currentBlockIndex = null
                    val meta = toolMeta[idx]
                    if (meta != null && currentToolIndex == idx) {
                        val inputRaw = toolArgs[idx]?.toString() ?: ""
                        val input = parseToolArgs(inputRaw)
                        val inputObject = input as? JsonObject ?: JsonObject(emptyMap())
                        parts.toolCalls.add(
                            ToolCallDto(
                                id = meta.first,
                                type = "function",
                                function = FunctionCallDto(
                                    name = meta.second,
                                    arguments = json.encodeToString(
                                        JsonObject.serializer(), inputObject
                                    )
                                )
                            )
                        )
                        currentToolIndex = null
                    } else {
                        val buffer = textBuffers[idx]
                        if (buffer != null && buffer.isNotEmpty()) {
                            parts.textParts.add(buffer.toString())
                            buffer.setLength(0)
                        }
                    }
                }
                "messageStop" -> {
                    stopReason = payload.stringField("stopReason") ?: "end_turn"
                }
                "metadata" -> {
                    usageData = usageInts(payload["usage"] as? JsonObject)
                }
                else -> {
                    // messageStart / baaki events — is roop me
                    // istemal nahi।
                }
            }
        }

        private fun blockIndex(payload: JsonObject, newBlock: Boolean): Int {
            val idx = payload.intField("contentBlockIndex")
            if (idx != null) {
                seenBlockIndices.add(idx)
                return idx
            }
            // contentBlockIndex na ho (proxy/test double): start
            // naya slot kholta hai, delta/stop chalu wala rakhta
            // hai (asal `block_index`)।
            if (newBlock || currentBlockIndex == null) {
                val next = seenBlockIndices.size
                seenBlockIndices.add(next)
                return next
            }
            return currentBlockIndex!!
        }

        private fun exceptionStatus(type: String): Int = when {
            "ThrottlingException" in type -> 429
            "ValidationException" in type -> 400
            "AccessDeniedException" in type -> 403
            else -> 500
        }

        private fun textDeltaChunk(text: String): ChatCompletionResponse =
            ChatCompletionResponse(
                choices = listOf(
                    ChoiceDto(
                        index = 0,
                        delta = ChatMessageDto(role = "assistant", content = text)
                    )
                )
            )

        private fun toolDeltaChunk(
            index: Int,
            id: String,
            name: String,
            argumentsDelta: String
        ): ChatCompletionResponse =
            ChatCompletionResponse(
                choices = listOf(
                    ChoiceDto(
                        index = 0,
                        delta = ChatMessageDto(
                            role = "assistant",
                            content = null,
                            toolCalls = listOf(
                                ToolCallDto(
                                    id = id,
                                    type = "function",
                                    index = index,
                                    function = FunctionCallDto(
                                        name = name,
                                        arguments = argumentsDelta
                                    )
                                )
                            )
                        )
                    )
                )
            )
    }

    // ---------------------------------------------------------------
    // AWS EventStream binary framing (boto3 andar se yahi parsta hai)
    // ---------------------------------------------------------------

    /**
     * `application/vnd.amazon.eventstream` ke frames padhta
     * hai: prelude (total length + headers length + CRC),
     * typed headers, JSON payload, message CRC। Dono CRC
     * jaanche jate hain (botocore bhi karta hai)।
     */
    private class EventStreamReader(private val input: InputStream) {

        class Event(val headers: Map<String, String>, val payload: ByteArray)

        /** Agla frame, ya stream khatm hone par null। */
        fun next(): Event? {
            val prelude = ByteArray(PRELUDE_LENGTH)
            if (!readFully(prelude, allowEofAtStart = true)) return null
            val totalLengthRaw = u32(prelude, 0)
            val headersLengthRaw = u32(prelude, 4)
            val preludeCrc = u32(prelude, 8)
            if (crc32(prelude, 0, 8) != preludeCrc) {
                throw IOException("bedrock event-stream: prelude CRC nahi mila")
            }
            if (totalLengthRaw < MIN_FRAME_LENGTH ||
                totalLengthRaw > MAX_FRAME_LENGTH ||
                headersLengthRaw > totalLengthRaw - MIN_FRAME_LENGTH
            ) {
                throw IOException("bedrock event-stream: kharab frame length $totalLengthRaw")
            }
            val totalLength = totalLengthRaw.toInt()
            val headersLength = headersLengthRaw.toInt()
            val restLength = totalLength - PRELUDE_LENGTH
            val rest = ByteArray(restLength)
            readFully(rest, allowEofAtStart = false)
            val messageCrc = u32(rest, restLength - 4)
            val crc = CRC32()
            crc.update(prelude, 0, PRELUDE_LENGTH)
            crc.update(rest, 0, restLength - 4)
            if (crc.value != messageCrc) {
                throw IOException("bedrock event-stream: message CRC nahi mila")
            }
            val headers = parseHeaders(rest, 0, headersLength)
            val payload = rest.copyOfRange(headersLength, restLength - 4)
            return Event(headers, payload)
        }

        /** Poora bhardo; shuru me hi EOF ho toh false (sirf pehle frame ke liye)। */
        private fun readFully(buffer: ByteArray, allowEofAtStart: Boolean): Boolean {
            var offset = 0
            while (offset < buffer.size) {
                val read = input.read(buffer, offset, buffer.size - offset)
                if (read < 0) {
                    if (offset == 0 && allowEofAtStart) return false
                    throw IOException("bedrock event-stream: stream beech me khatm ho gaya")
                }
                offset += read
            }
            return true
        }

        private fun parseHeaders(bytes: ByteArray, start: Int, length: Int): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            var i = start
            val end = start + length
            while (i < end) {
                val nameLength = bytes[i].toInt() and 0xFF
                i += 1
                val name = String(bytes, i, nameLength, Charsets.UTF_8)
                i += nameLength
                val type = bytes[i].toInt() and 0xFF
                i += 1
                when (type) {
                    0 -> out[name] = "true"
                    1 -> out[name] = "false"
                    2 -> {
                        out[name] = (bytes[i].toInt()).toString()
                        i += 1
                    }
                    3 -> {
                        out[name] = i16(bytes, i).toString()
                        i += 2
                    }
                    4 -> {
                        out[name] = u32(bytes, i).toInt().toString()
                        i += 4
                    }
                    5, 8 -> {
                        out[name] = i64(bytes, i).toString()
                        i += 8
                    }
                    6, 7 -> {
                        val len = u16(bytes, i)
                        i += 2
                        out[name] = String(bytes, i, len, Charsets.UTF_8)
                        i += len
                    }
                    9 -> i += 16 // UUID — istemal nahi।
                    else -> throw IOException("bedrock event-stream: anjaana header type $type")
                }
            }
            return out
        }

        private fun u16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

        private fun i16(bytes: ByteArray, offset: Int): Int {
            val v = u16(bytes, offset)
            return if (v >= 0x8000) v - 0x10000 else v
        }

        private fun u32(bytes: ByteArray, offset: Int): Long =
            ((bytes[offset].toLong() and 0xFF) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                (bytes[offset + 3].toLong() and 0xFF)

        private fun i64(bytes: ByteArray, offset: Int): Long {
            var v = 0L
            for (j in 0 until 8) {
                v = (v shl 8) or (bytes[offset + j].toLong() and 0xFF)
            }
            return v
        }

        private fun crc32(bytes: ByteArray, offset: Int, length: Int): Long {
            val crc = CRC32()
            crc.update(bytes, offset, length)
            return crc.value
        }

        companion object {
            private const val PRELUDE_LENGTH = 12
            private const val MIN_FRAME_LENGTH = 16

            /** Kharab/hostile length se bachav — asal frames isse kahin chhote hote hain। */
            private const val MAX_FRAME_LENGTH = 64 * 1024 * 1024
        }
    }

    // ---------------------------------------------------------------
    // cachePoint ke server-verdict (asal bedrock_adapter ka
    // CACHE_POINT wala hissa) — process-bhar ki registry
    // ---------------------------------------------------------------

    private fun rejectedPlacements(model: String): Set<String> =
        synchronized(cachePointRejections) {
            cachePointRejections[model.lowercase()]?.toSet() ?: emptySet()
        }

    private fun noteCachePointRejection(model: String, placement: String) {
        if (placement !in CACHE_POINT_PLACEMENTS) return
        synchronized(cachePointRejections) {
            cachePointRejections.getOrPut(model.lowercase()) { mutableSetOf() }.add(placement)
        }
    }

    /** Asal `cache_point_rejection_placement` — ValidationException ke JSON pointer se section। */
    private fun cachePointRejectionPlacement(errorMessage: String?): String? {
        val msg = errorMessage ?: return null
        val lowered = msg.lowercase()
        if ("cachepoint" !in lowered) return null
        if ("not permitted" !in lowered && "extraneous" !in lowered) return null
        val path = CACHE_POINT_PATH_REGEX.find(msg)?.groupValues?.get(1)?.lowercase() ?: ""
        if ("toolconfig" in path || "tools" in path) return "tools"
        for (placement in listOf("system", "messages")) {
            if (placement in path) return placement
        }
        return "tools"
    }

    /** Asal `strip_cache_points` — us section ke cachePoint blocks hataya hua body; kuch na hate toh null। */
    private fun stripCachePoints(body: JsonObject, placement: String): JsonObject? {
        return when (placement) {
            "system" -> {
                val system = body["system"] as? JsonArray ?: return null
                val cleaned = withoutCachePoints(system) ?: return null
                JsonObject(body + ("system" to cleaned))
            }
            "tools" -> {
                val toolConfig = body["toolConfig"] as? JsonObject ?: return null
                val tools = toolConfig["tools"] as? JsonArray ?: return null
                val cleaned = withoutCachePoints(tools) ?: return null
                JsonObject(body + ("toolConfig" to JsonObject(toolConfig + ("tools" to cleaned))))
            }
            "messages" -> {
                val messages = body["messages"] as? JsonArray ?: return null
                var changed = false
                val newMessages = messages.map { element ->
                    val msg = element as? JsonObject ?: return@map element
                    val content = msg["content"] as? JsonArray ?: return@map element
                    val cleaned = withoutCachePoints(content) ?: return@map element
                    changed = true
                    JsonObject(msg + ("content" to cleaned))
                }
                if (!changed) null else JsonObject(body + ("messages" to JsonArray(newMessages)))
            }
            else -> null
        }
    }

    /** Sirf `{"cachePoint": ...}` wale blocks hataya hua array; kuch na hate toh null (asal `_without_cache_points`)। */
    private fun withoutCachePoints(blocks: JsonArray): JsonArray? {
        val cleaned = mutableListOf<JsonElement>()
        var removed = false
        for (element in blocks) {
            val obj = element as? JsonObject
            val isCachePointOnly = obj != null && obj.keys == setOf("cachePoint")
            if (isCachePointOnly) {
                removed = true
            } else {
                cleaned.add(element)
            }
        }
        return if (!removed) null else JsonArray(cleaned)
    }

    // ---------------------------------------------------------------
    // Model ki salahiyatein (asal bedrock_adapter ke niyam)
    // ---------------------------------------------------------------

    /** Asal `_model_supports_tool_use` — denylist; anjaan model ko haan। */
    private fun modelSupportsToolUse(model: String): Boolean {
        val lowered = model.lowercase()
        return NON_TOOL_CALLING_PATTERNS.none { it in lowered }
    }

    /** Asal `_model_supports_prompt_cache` — allowlist (Claude/Nova); anjaan ko na। */
    private fun modelSupportsPromptCache(model: String): Boolean {
        val lowered = model.lowercase()
        return CACHE_POINT_PATTERNS.any { it in lowered }
    }

    /**
     * Asal `_forbids_sampling_params` (anthropic_adapter se) —
     * naye Claude temperature/topP par 400 dete hain; legacy
     * aur 4.6 parivaar abhi lete hain। `forbidsSamplingParams`
     * ka Bedrock wala istemal (AnthropicClient ke paas apni
     * copy hai — wahi chhote helper dohraane ka purana andaaz)।
     */
    private fun forbidsSamplingParams(model: String): Boolean {
        if ("claude" !in model.lowercase()) return false
        val allowed = NO_XHIGH_CLAUDE_SUBSTRINGS + LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS
        return allowed.none { it in model.lowercase() }
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val ERROR_BODY_PREVIEW_CHARS = 512

        /**
         * Charset ke bina — SigV4 isi exact `content-type`
         * value ko sign karta hai, aur OkHttp wire par body
         * ka media type hi bhejta hai; dono ka ek hona lazmi
         * hai warna AWS signature mismatch dega। Body bytes
         * UTF-8 se bante hain।
         */
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        /** Converse khaali text block mana karta hai — placeholder whitespace bhi nahi chalega (asal `_EMPTY_TEXT_PLACEHOLDER`)। */
        private const val EMPTY_TEXT_PLACEHOLDER = "(empty)"
        private val PLACEHOLDER_BLOCK: JsonObject = buildJsonObject {
            put("text", EMPTY_TEXT_PLACEHOLDER)
        }
        private val CACHE_POINT_BLOCK: JsonObject = buildJsonObject {
            putJsonObject("cachePoint") { put("type", "default") }
        }

        /** Asal `CACHE_POINT_PLACEMENTS`। */
        private val CACHE_POINT_PLACEMENTS = setOf("tools", "system", "messages")
        private val CACHE_POINT_PATH_REGEX = Regex("#/([A-Za-z0-9_./\\[\\]-]*)", RegexOption.IGNORE_CASE)

        /** Process-bhar ki cachePoint verdict registry (asal `_CACHE_POINT_REJECTIONS`)। */
        private val cachePointRejections = HashMap<String, MutableSet<String>>()

        /** Asal `_STOP_REASON_TO_FINISH_REASON`। */
        private val STOP_REASON_TO_FINISH = mapOf(
            "end_turn" to "stop",
            "stop_sequence" to "stop",
            "tool_use" to "tool_calls",
            "max_tokens" to "length",
            "content_filtered" to "content_filter",
            "guardrail_intervened" to "content_filter"
        )

        /** Asal `_NON_TOOL_CALLING_PATTERNS`। */
        private val NON_TOOL_CALLING_PATTERNS = listOf(
            "deepseek.r1", "deepseek-r1", "stability.", "cohere.embed", "amazon.titan-embed"
        )

        /** Asal `_CACHE_POINT_PATTERNS`। */
        private val CACHE_POINT_PATTERNS = listOf("anthropic.claude", "amazon.nova")

        /** Bedrock-hosted xAI Grok temperature/topP mana karta hai (asal `_BEDROCK_XAI_GROK_NO_SAMPLING_RE`)। */
        private val GROK_NO_SAMPLING_REGEX =
            Regex("^(?:[a-z]+\\.)?xai\\.grok", RegexOption.IGNORE_CASE)

        /** Asal `_LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS`। */
        private val LEGACY_MANUAL_THINKING_CLAUDE_SUBSTRINGS = listOf(
            "claude-3", "claude-opus-4-0", "claude-opus-4.0", "claude-opus-4-1", "claude-opus-4.1",
            "claude-sonnet-4-0", "claude-sonnet-4.0", "claude-opus-4-2025", "claude-sonnet-4-2025",
            "claude-opus-4-5", "claude-opus-4.5", "claude-sonnet-4-5", "claude-sonnet-4.5",
            "claude-haiku-4-5", "claude-haiku-4.5"
        )

        /** Asal `_NO_XHIGH_CLAUDE_SUBSTRINGS`। */
        private val NO_XHIGH_CLAUDE_SUBSTRINGS = listOf(
            "claude-opus-4-6", "claude-opus-4.6", "claude-sonnet-4-6", "claude-sonnet-4.6"
        )

        /** OpenAI SDK ka default timeout andaaz (600s) — Codex client jaisa। */
        fun defaultBedrockHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(600, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(600, TimeUnit.SECONDS)
            .build()
    }
}
