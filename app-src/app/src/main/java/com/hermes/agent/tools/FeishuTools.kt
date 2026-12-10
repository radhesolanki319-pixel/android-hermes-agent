package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Feishu tools — PARITY_LIST §6a (kul 5 tools).
 *
 * Asal roop: `tools/feishu_doc_tool.py` + `tools/feishu_drive_tool.py` +
 * `tools/feishu_lark.py` — Feishu/Lark document padhna aur document
 * comments (list/reply/add) — `feishu_doc_read`,
 * `feishu_drive_list_comments`, `feishu_drive_list_comment_replies`,
 * `feishu_drive_reply_comment`, `feishu_drive_add_comment`.
 *
 * Android roop ke niyam (pakka):
 * - **SDK nahi, seedha REST** — asal `lark_oapi` Python SDK Android
 *   par hai hi nahi; wahi Feishu Open API endpoints OkHttp se seedha
 *   bulaye jate hain (tenant access token ke saath). URI, query kram,
 *   body aakaar aur galti sandesh asal jaisi hi hain.
 * - **Key sirf Settings se** — Feishu app ke `app_id` + `app_secret`
 *   `ProviderKeyStore` ke alag slots (`feishu_app_id` /
 *   `feishu_app_secret`, AES-256-GCM encrypted) me rehte hain; koi
 *   baked/default credentials nahi. Tenant token
 *   `POST /open-apis/auth/v3/tenant_access_token/internal/` se milta
 *   hai aur memory me cache hota hai (expire se 60s pehle refresh).
 *   Settings UI (§4 config) se yeh slots bharenge — abhi tool bina
 *   credentials ke dikhta hi nahi (`isAvailable()`).
 * - **Asal client model ka Android matlab** — asal me client sirf
 *   Feishu comment context me inject hota tha (`get_client()` null
 *   hone par "Feishu client not available"); Android par iska matlab
 *   hai credentials configured hona. Galti sandesh akshar-ba-akshar
 *   wahi rakhe gaye hain.
 * - **Natije ka aakaar asal jaisa** — reads aur writes DONO seedha
 *   data JSON lautate hain (koi `success` wrapper nahi): asal
 *   `_comment_op` ka `flag_success=True` asal me kuch karta hi nahi
 *   (oracle ne pakda — `tool_result(success=True, data=data)` me
 *   `data=` positional param ko bharta hai, isliye `success=True`
 *   kwargs me chup-chaap kho jata hai; handler hamesha raw data
 *   lautata hai). Sirf `feishu_doc_read` `{"success": true,
 *   "content": ...}` deta hai (waha `content=` kwarg hai, isliye
 *   success bachta hai). Galti par app ka aam `ToolJson.error`
 *   (`{"success": false, "error": ...}`) — asal `tool_error` ke
 *   `{"error": ...}` se envelope alag hai, par sandesh ka text
 *   akshar-ba-akshar wahi hai (app ke agent loop ko `success:
 *   false` chahiye — `HermesAgent.detectToolFailure`).
 * - **Jaani hui seema:** domain hamesha Feishu (`open.feishu.cn`)
 *   hai — Lark (`open.larksuite.com`) wala switch config ke saath
 *   aayega. Token expire hone par dobara fetch hota hai (expire
 *   margin se); beech me revoke hua token saaf galti deta hai,
 *   dobara try nahi karta (asal me bhi retry nahi tha). `data`
 *   object na ho toh `{}` mana jata hai (asal list-data wala edge
 *   yaha nahi).
 */

const val FEISHU_BASE_URL: String = "https://open.feishu.cn"
const val FEISHU_APP_ID_SLOT: String = "feishu_app_id"
const val FEISHU_APP_SECRET_SLOT: String = "feishu_app_secret"
const val FEISHU_TOKEN_PATH: String = "/open-apis/auth/v3/tenant_access_token/internal/"
const val FEISHU_DOC_RAW_CONTENT_PATH: String =
    "/open-apis/docx/v1/documents/:document_id/raw_content"
const val FEISHU_COMMENTS_PATH: String =
    "/open-apis/drive/v1/files/:file_token/comments"
const val FEISHU_REPLIES_PATH: String =
    "/open-apis/drive/v1/files/:file_token/comments/:comment_id/replies"
const val FEISHU_ADD_COMMENT_PATH: String =
    "/open-apis/drive/v1/files/:file_token/new_comments"

/** Feishu API jawab — `code` 0 = kamyabi; `data` hamesha object (na ho toh `{}`). */
data class FeishuApiResult(val code: Int?, val msg: String, val data: JsonObject)

/** Tenant token jawab — token + expire seconds + code/msg. */
data class FeishuTokenResult(
    val token: String?,
    val expireSeconds: Long,
    val code: Int?,
    val msg: String
)

/**
 * HTTP ka chhota darwaza — asal call OkHttp se; jaanch me fake.
 * `(HTTP status, response body)` lautata hai; transport fail par
 * exception phenkta hai (tool use pakad kar `ToolJson.error` banata hai).
 */
fun interface FeishuHttp {
    fun call(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String>
}

/** Asal OkHttp wala darwaza. */
class OkHttpFeishuHttp : FeishuHttp {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    override fun call(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): Pair<Int, String> {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val builder = Request.Builder().url(url)
        for ((key, value) in headers) builder.header(key, value)
        val requestBody = body?.toRequestBody(mediaType)
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post(requestBody ?: "{}".toRequestBody(mediaType))
            else -> builder.method(method, requestBody)
        }
        client.newCall(builder.build()).execute().use { response ->
            return response.code to (response.body?.string() ?: "")
        }
    }
}

/** Asal `_file_type` — khaali/missing par `docx`, warna jaisa hai waisa. */
internal fun feishuFileType(raw: String?): String =
    if (raw.isNullOrEmpty()) "docx" else raw

/** Asal `_paged_queries` — kram: file_type, user_id_type, page_size, [is_whole], [page_token]. */
internal fun feishuPagedQueries(
    fileType: String,
    pageSize: String,
    pageToken: String,
    isWhole: Boolean
): List<Pair<String, String>> {
    val queries = ArrayList<Pair<String, String>>()
    queries.add("file_type" to fileType)
    queries.add("user_id_type" to "open_id")
    queries.add("page_size" to pageSize)
    if (isWhole) queries.add("is_whole" to "true")
    if (pageToken.isNotEmpty()) queries.add("page_token" to pageToken)
    return queries
}

/**
 * Asal `_comment_op` ka page_size — missing par `"100"`, warna jaisa
 * hai waisa (int 50 → `"50"`, string `"25"` → `"25"`).
 */
internal fun feishuPageSizeArg(args: JsonObject): String {
    val element = args["page_size"] ?: return "100"
    if (element is JsonNull) return "100"
    return (element as? JsonPrimitive)?.contentOrNull ?: "100"
}

/** Asal reply body — rich `content.elements[text_run]` aakaar. */
internal fun feishuReplyBody(content: String): JsonObject = buildJsonObject {
    put("content", buildJsonObject {
        put("elements", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject {
                put("type", "text_run")
                put("text_run", buildJsonObject { put("text", content) })
            })
        })
    })
}

/** Asal add-comment body — flat `reply_elements[text]` aakaar, file_type body me. */
internal fun feishuAddCommentBody(fileType: String, content: String): JsonObject = buildJsonObject {
    put("file_type", fileType)
    put("reply_elements", kotlinx.serialization.json.buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", content)
        })
    })
}

/** Asal `_comment_op` ki galti — `"<label> failed: code=<code> msg=<msg>"` (None bhi waisa hi). */
internal fun feishuErrorText(label: String, code: Int?, msg: String): String =
    "$label failed: code=${code?.toString() ?: "None"} msg=$msg"

/** `:param` jagah path params se bharo (URL-encode; space `%20` banta hai, `+` nahi). */
internal fun feishuSubstitutePath(template: String, params: Map<String, String>): String {
    var out = template
    for ((key, value) in params) {
        val encoded = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        out = out.replace(":$key", encoded)
    }
    return out
}

/** Base + path + `?k=v&...` (dono taraf URL-encode; khaali queries par `?` nahi). */
internal fun feishuBuildUrl(
    base: String,
    path: String,
    queries: List<Pair<String, String>>
): String {
    val sb = StringBuilder(base.trimEnd('/')).append(path)
    if (queries.isNotEmpty()) {
        sb.append('?')
        sb.append(queries.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, "UTF-8").replace("+", "%20") +
                "=" + URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        })
    }
    return sb.toString()
}

/** API jawab parse karo — `code`/`msg`/`data` (data object na ho toh `{}`). */
internal fun feishuParseApiResponse(body: String): FeishuApiResult {
    val parsed = try {
        Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        return FeishuApiResult(null, "Feishu reply was not JSON", buildJsonObject {})
    }
    val code = (parsed["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val msg = (parsed["msg"] as? JsonPrimitive)?.contentOrNull ?: ""
    val data = parsed["data"] as? JsonObject ?: buildJsonObject {}
    return FeishuApiResult(code, msg, data)
}

/** Token jawab parse karo — token/expire top-level fields hain (data ke andar nahi). */
internal fun feishuParseTokenResponse(body: String): FeishuTokenResult {
    val parsed = try {
        Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        return FeishuTokenResult(null, 0, null, "Feishu reply was not JSON")
    }
    val code = (parsed["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val msg = (parsed["msg"] as? JsonPrimitive)?.contentOrNull ?: ""
    val token = (parsed["tenant_access_token"] as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it.isNotEmpty() }
    val expire = (parsed["expire"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0
    return FeishuTokenResult(token, expire, code, msg)
}

/**
 * Feishu REST client — tenant token + API calls.
 *
 * Token memory me cache hota hai; expire se 60s pehle refresh.
 * Token na mile toh `call` code=null wala natija deta hai (msg me
 * wajah) — tool use `"<label> failed: code=None msg=..."` banata hai.
 */
class FeishuClient(
    private val providerKeyStore: ProviderKeyStore,
    private val baseUrl: String = FEISHU_BASE_URL,
    private val http: FeishuHttp = OkHttpFeishuHttp()
) {
    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenExpiresAtMs: Long = 0

    @Volatile
    private var lastTokenError: String? = null

    /** Credentials configured hain ya nahi (value dekhe bina — sirf maujoodgi). */
    fun hasCredentials(): Boolean =
        !providerKeyStore.getApiKey(FEISHU_APP_ID_SLOT).isNullOrBlank() &&
            !providerKeyStore.getApiKey(FEISHU_APP_SECRET_SLOT).isNullOrBlank()

    /** Tenant token lao (cache ya naya) — na mile toh null. */
    suspend fun tenantToken(forceRefresh: Boolean = false): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedToken != null && now < cachedTokenExpiresAtMs) {
            return@withContext cachedToken
        }
        val appId = providerKeyStore.getApiKey(FEISHU_APP_ID_SLOT)?.trim().orEmpty()
        val appSecret = providerKeyStore.getApiKey(FEISHU_APP_SECRET_SLOT)?.trim().orEmpty()
        if (appId.isEmpty() || appSecret.isEmpty()) {
            lastTokenError = "Feishu client not available (not in a Feishu comment context)"
            return@withContext null
        }
        val body = buildJsonObject {
            put("app_id", appId)
            put("app_secret", appSecret)
        }
        val (_, respBody) = http.call(
            "POST",
            baseUrl.trimEnd('/') + FEISHU_TOKEN_PATH,
            mapOf("Content-Type" to "application/json; charset=utf-8"),
            Json.encodeToString(JsonObject.serializer(), body)
        )
        val parsed = feishuParseTokenResponse(respBody)
        if (parsed.code != 0 || parsed.token.isNullOrBlank()) {
            cachedToken = null
            cachedTokenExpiresAtMs = 0
            lastTokenError = "Failed to get Feishu tenant token: " +
                "code=${parsed.code?.toString() ?: "None"} msg=${parsed.msg}"
            return@withContext null
        }
        cachedToken = parsed.token
        val ttlSeconds = if (parsed.expireSeconds > 120) parsed.expireSeconds - 60 else parsed.expireSeconds
        cachedTokenExpiresAtMs = now + ttlSeconds.coerceAtLeast(60) * 1000
        lastTokenError = null
        parsed.token
    }

    /** Ek Feishu API call — token, URL, headers, body sab yahi banta hai. */
    suspend fun call(
        method: String,
        pathTemplate: String,
        pathParams: Map<String, String> = emptyMap(),
        queries: List<Pair<String, String>> = emptyList(),
        body: JsonObject? = null
    ): FeishuApiResult = withContext(Dispatchers.IO) {
        val token = tenantToken()
            ?: return@withContext FeishuApiResult(
                null,
                lastTokenError ?: "Feishu client not available",
                buildJsonObject {}
            )
        val url = feishuBuildUrl(baseUrl, feishuSubstitutePath(pathTemplate, pathParams), queries)
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json; charset=utf-8"
        )
        val bodyString = body?.let { Json.encodeToString(JsonObject.serializer(), it) }
        val (_, respBody) = http.call(method, url, headers, bodyString)
        feishuParseApiResponse(respBody)
    }
}

/**
 * `feishu_doc_read` — asal `FEISHU_DOC_READ_SCHEMA` akshar-ba-akshar.
 */
class FeishuDocReadTool(private val client: FeishuClient) : ToolHandler {
    override val name: String = "feishu_doc_read"

    override val description: String =
        "Read the full content of a Feishu/Lark document as plain text. " +
            "Useful when you need more context beyond the quoted text in a comment."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "doc_token": {"type": "string", "description": "The document token (from the document URL or comment context)."}
          },
          "required": ["doc_token"]
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.FEISHU_DOC)

    override fun isAvailable(): Boolean = client.hasCredentials()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val docToken = with(ToolJson) { args.string("doc_token") }?.trim().orEmpty()
        if (docToken.isEmpty()) return ToolJson.error("doc_token is required")
        if (!client.hasCredentials()) {
            return ToolJson.error("Feishu client not available (not in a Feishu comment context)")
        }
        val result = try {
            client.call("GET", FEISHU_DOC_RAW_CONTENT_PATH, mapOf("document_id" to docToken))
        } catch (e: Exception) {
            return ToolJson.error(e.message ?: e::class.simpleName ?: "Feishu request failed")
        }
        if (result.code != 0) {
            return ToolJson.error(
                "Failed to read document: code=${result.code?.toString() ?: "None"} msg=${result.msg}"
            )
        }
        val content = (result.data["content"] as? JsonPrimitive)?.contentOrNull ?: ""
        return ToolJson.ok { put("content", content) }
    }
}

/**
 * Drive comment tools ka sajha dhancha — asal `_comment_op` jaisa:
 * client jaanch pehle, phir required keys (strip karke), phir call,
 * code != 0 par `"<label> failed: code=<code> msg=<msg>"`.
 * Natija hamesha seedha data JSON hota hai (asal `flag_success`
 * no-op hai — upar header dekho).
 */
private suspend fun feishuCommentOp(
    client: FeishuClient,
    args: JsonObject,
    keys: List<String>,
    missingMsg: String,
    label: String,
    method: String,
    pathTemplate: String,
    queries: List<Pair<String, String>>,
    body: JsonObject?
): String {
    val values = keys.map { key -> (with(ToolJson) { args.string(key) } ?: "").trim() }
    if (!client.hasCredentials()) return ToolJson.error("Feishu client not available")
    if (values.any { it.isEmpty() }) return ToolJson.error(missingMsg)
    val pathParams = keys.zip(values)
        .filter { (key, _) -> key != "content" }
        .toMap()
    val result = try {
        client.call(method, pathTemplate, pathParams, queries, body)
    } catch (e: Exception) {
        return ToolJson.error(e.message ?: e::class.simpleName ?: "Feishu request failed")
    }
    if (result.code != 0) {
        return ToolJson.error(feishuErrorText(label, result.code, result.msg))
    }
    return Json.encodeToString(JsonObject.serializer(), result.data)
}

/** `feishu_drive_list_comments` — asal `FEISHU_DRIVE_LIST_COMMENTS_SCHEMA` akshar-ba-akshar. */
class FeishuDriveListCommentsTool(private val client: FeishuClient) : ToolHandler {
    override val name: String = "feishu_drive_list_comments"

    override val description: String =
        "List comments on a Feishu document. " +
            "Use is_whole=true to list whole-document comments only."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "file_token": {"type": "string", "description": "The document file token."},
            "file_type": {"type": "string", "description": "File type (default: docx).", "default": "docx"},
            "is_whole": {"type": "boolean", "description": "If true, only return whole-document comments.", "default": false},
            "page_size": {"type": "integer", "description": "Number of comments per page (max 100).", "default": 100},
            "page_token": {"type": "string", "description": "Pagination token for next page."}
          },
          "required": ["file_token"]
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.FEISHU_DRIVE)

    override fun isAvailable(): Boolean = client.hasCredentials()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val fileType = feishuFileType(with(ToolJson) { args.string("file_type") })
        val queries = feishuPagedQueries(
            fileType = fileType,
            pageSize = feishuPageSizeArg(args),
            pageToken = (with(ToolJson) { args.string("page_token") } ?: "").trim(),
            isWhole = with(ToolJson) { args.bool("is_whole") }
        )
        return feishuCommentOp(
            client = client,
            args = args,
            keys = listOf("file_token"),
            missingMsg = "file_token is required",
            label = "List comments",
            method = "GET",
            pathTemplate = FEISHU_COMMENTS_PATH,
            queries = queries,
            body = null
        )
    }
}

/** `feishu_drive_list_comment_replies` — asal `FEISHU_DRIVE_LIST_REPLIES_SCHEMA` akshar-ba-akshar. */
class FeishuDriveListCommentRepliesTool(private val client: FeishuClient) : ToolHandler {
    override val name: String = "feishu_drive_list_comment_replies"

    override val description: String = "List all replies in a comment thread on a Feishu document."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "file_token": {"type": "string", "description": "The document file token."},
            "comment_id": {"type": "string", "description": "The comment ID to list replies for."},
            "file_type": {"type": "string", "description": "File type (default: docx).", "default": "docx"},
            "page_size": {"type": "integer", "description": "Number of replies per page (max 100).", "default": 100},
            "page_token": {"type": "string", "description": "Pagination token for next page."}
          },
          "required": ["file_token", "comment_id"]
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.FEISHU_DRIVE)

    override fun isAvailable(): Boolean = client.hasCredentials()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val fileType = feishuFileType(with(ToolJson) { args.string("file_type") })
        val queries = feishuPagedQueries(
            fileType = fileType,
            pageSize = feishuPageSizeArg(args),
            pageToken = (with(ToolJson) { args.string("page_token") } ?: "").trim(),
            isWhole = false
        )
        return feishuCommentOp(
            client = client,
            args = args,
            keys = listOf("file_token", "comment_id"),
            missingMsg = "file_token and comment_id are required",
            label = "List replies",
            method = "GET",
            pathTemplate = FEISHU_REPLIES_PATH,
            queries = queries,
            body = null
        )
    }
}

/** `feishu_drive_reply_comment` — asal `FEISHU_DRIVE_REPLY_SCHEMA` akshar-ba-akshar. */
class FeishuDriveReplyCommentTool(private val client: FeishuClient) : ToolHandler {
    override val name: String = "feishu_drive_reply_comment"

    override val description: String =
        "Reply to a local comment thread on a Feishu document. " +
            "Use this for local (quoted-text) comments. " +
            "For whole-document comments, use feishu_drive_add_comment instead."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "file_token": {"type": "string", "description": "The document file token."},
            "comment_id": {"type": "string", "description": "The comment ID to reply to."},
            "content": {"type": "string", "description": "The reply text content (plain text only, no markdown)."},
            "file_type": {"type": "string", "description": "File type (default: docx).", "default": "docx"}
          },
          "required": ["file_token", "comment_id", "content"]
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.FEISHU_DRIVE)

    override fun isAvailable(): Boolean = client.hasCredentials()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val fileType = feishuFileType(with(ToolJson) { args.string("file_type") })
        val content = (with(ToolJson) { args.string("content") } ?: "").trim()
        val queries = listOf("file_type" to fileType)
        return feishuCommentOp(
            client = client,
            args = args,
            keys = listOf("file_token", "comment_id", "content"),
            missingMsg = "file_token, comment_id, and content are required",
            label = "Reply comment",
            method = "POST",
            pathTemplate = FEISHU_REPLIES_PATH,
            queries = queries,
            body = feishuReplyBody(content)
        )
    }
}

/** `feishu_drive_add_comment` — asal `FEISHU_DRIVE_ADD_COMMENT_SCHEMA` akshar-ba-akshar. */
class FeishuDriveAddCommentTool(private val client: FeishuClient) : ToolHandler {
    override val name: String = "feishu_drive_add_comment"

    override val description: String =
        "Add a new whole-document comment on a Feishu document. " +
            "Use this for whole-document comments or as a fallback when " +
            "reply_comment fails with code 1069302."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "file_token": {"type": "string", "description": "The document file token."},
            "content": {"type": "string", "description": "The comment text content (plain text only, no markdown)."},
            "file_type": {"type": "string", "description": "File type (default: docx).", "default": "docx"}
          },
          "required": ["file_token", "content"]
        }
    """.trimIndent()

    override val toolsets: Set<String> = setOf(Toolsets.FEISHU_DRIVE)

    override fun isAvailable(): Boolean = client.hasCredentials()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val fileType = feishuFileType(with(ToolJson) { args.string("file_type") })
        val content = (with(ToolJson) { args.string("content") } ?: "").trim()
        return feishuCommentOp(
            client = client,
            args = args,
            keys = listOf("file_token", "content"),
            missingMsg = "file_token and content are required",
            label = "Add comment",
            method = "POST",
            pathTemplate = FEISHU_ADD_COMMENT_PATH,
            queries = emptyList(),
            body = feishuAddCommentBody(fileType, content)
        )
    }
}

/** Paacho Feishu tools ek saath (HermesApp registration ke liye). */
object FeishuTools {
    fun all(client: FeishuClient): List<ToolHandler> = listOf(
        FeishuDocReadTool(client),
        FeishuDriveListCommentsTool(client),
        FeishuDriveListCommentRepliesTool(client),
        FeishuDriveReplyCommentTool(client),
        FeishuDriveAddCommentTool(client)
    )
}
