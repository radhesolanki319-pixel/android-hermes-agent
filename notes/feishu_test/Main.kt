package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Fake HTTP — token endpoint par canned token, baaki par canned API jawab. */
class FakeFeishuHttp : FeishuHttp {
    var tokenBody: String =
        """{"code":0,"msg":"ok","tenant_access_token":"fake-token","expire":7200}"""
    var nextApiBody: String = """{"code":0,"msg":"ok","data":{}}"""
    var tokenCalls: Int = 0
    var lastMethod: String? = null
    var lastUrl: String? = null
    var lastBody: String? = null

    override fun call(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): Pair<Int, String> {
        if (url.endsWith(FEISHU_TOKEN_PATH)) {
            tokenCalls++
            return 200 to tokenBody
        }
        lastMethod = method
        lastUrl = url
        lastBody = body
        return 200 to nextApiBody
    }

    fun resetRequest() {
        lastMethod = null
        lastUrl = null
        lastBody = null
    }
}

private val json = Json { ignoreUnknownKeys = true }

private fun pairsJson(pairs: List<Pair<String, String>>): JsonArray = buildJsonArray {
    for ((key, value) in pairs) {
        add(buildJsonArray {
            add(JsonPrimitive(key))
            add(JsonPrimitive(value))
        })
    }
}

private fun caseOut(tag: String, payload: JsonObject) {
    println("CASE|$tag|${Json.encodeToString(JsonObject.serializer(), payload)}")
}

private fun requestJson(http: FakeFeishuHttp): JsonObject? {
    val method = http.lastMethod ?: return null
    return buildJsonObject {
        put("method", method)
        put("url", http.lastUrl ?: "")
        val body = http.lastBody
        if (body == null) {
            put("body", JsonNull)
        } else {
            put("body", Json.parseToJsonElement(body))
        }
    }
}

private suspend fun handlerCase(
    tag: String,
    http: FakeFeishuHttp,
    tool: ToolHandler,
    argsJson: String,
    cannedBody: String? = null
) {
    if (cannedBody != null) http.nextApiBody = cannedBody
    http.resetRequest()
    val result = tool.execute(argsJson)
    val request = requestJson(http)
    val payload = buildJsonObject {
        put("result", Json.parseToJsonElement(result))
        if (request == null) put("request", JsonNull) else put("request", request)
    }
    caseOut(tag, payload)
}

private fun pureCase(tag: String, value: kotlinx.serialization.json.JsonElement) {
    println("CASE|$tag|${Json.encodeToString(JsonElement.serializer(), value)}")
}

fun main() = runBlocking {
    val keys = mapOf(
        FEISHU_APP_ID_SLOT to "test-app-id",
        FEISHU_APP_SECRET_SLOT to "test-app-secret"
    )
    val store = ProviderKeyStore(keys)
    val http = FakeFeishuHttp()
    val client = FeishuClient(store, http = http)
    val docRead = FeishuDocReadTool(client)
    val listComments = FeishuDriveListCommentsTool(client)
    val listReplies = FeishuDriveListCommentRepliesTool(client)
    val reply = FeishuDriveReplyCommentTool(client)
    val add = FeishuDriveAddCommentTool(client)
    val noCredsClient = FeishuClient(ProviderKeyStore(emptyMap()), http = http)
    val docReadNoCreds = FeishuDocReadTool(noCredsClient)
    val listNoCreds = FeishuDriveListCommentsTool(noCredsClient)

    // --- doc read ---
    handlerCase("doc_read_ok", http, docRead, """{"doc_token":"doctoken123"}""",
        """{"code":0,"msg":"ok","data":{"content":"Hello doc"}}""")
    handlerCase("doc_read_empty", http, docRead, """{"doc_token":"  doctoken123  "}""",
        """{"code":0,"msg":"ok","data":{"content":""}}""")
    handlerCase("doc_read_api_error", http, docRead, """{"doc_token":"nope"}""",
        """{"code":230002,"msg":"document not found"}""")
    handlerCase("doc_read_missing_token", http, docRead, """{}""")
    handlerCase("doc_read_no_client", http, docReadNoCreds, """{"doc_token":"x"}""")

    // --- list comments ---
    handlerCase("list_comments_ok", http, listComments, """{"file_token":"tok123"}""",
        """{"code":0,"msg":"ok","data":{"items":[{"comment_id":"c1"}],"has_more":false,"page_token":""}}""")
    handlerCase("list_comments_paged", http, listComments,
        """{"file_token":"tok123","page_size":50,"page_token":"tok 123","is_whole":true}""",
        """{"code":0,"msg":"ok","data":{"items":[],"has_more":true,"page_token":"nxt"}}""")
    handlerCase("list_comments_filetype", http, listComments,
        """{"file_token":"tok123","file_type":"doc","page_size":"25"}""",
        """{"code":0,"msg":"ok","data":{"items":[]}}""")
    handlerCase("list_comments_missing", http, listComments, """{}""")
    handlerCase("list_comments_no_client", http, listNoCreds, """{"file_token":"tok123"}""")
    handlerCase("list_comments_api_error", http, listComments, """{"file_token":"tok123"}""",
        """{"code":1254001,"msg":"file not found"}""")
    handlerCase("list_comments_none_code", http, listComments, """{"file_token":"tok123"}""",
        """{"code":null,"msg":"file not found"}""")

    // --- list replies ---
    handlerCase("list_replies_ok", http, listReplies,
        """{"file_token":"tok123","comment_id":"c1"}""",
        """{"code":0,"msg":"ok","data":{"items":[{"comment_id":"r1"}]}}""")
    handlerCase("list_replies_missing", http, listReplies, """{"file_token":"tok123"}""")

    // --- reply comment ---
    handlerCase("reply_ok", http, reply,
        """{"file_token":"tok123","comment_id":"c1","content":"  thanks!  "}""",
        """{"code":0,"msg":"ok","data":{"comment_id":"r1"}}""")
    handlerCase("reply_missing_content", http, reply,
        """{"file_token":"tok123","comment_id":"c1","content":"   "}""")
    handlerCase("reply_api_error", http, reply,
        """{"file_token":"tok123","comment_id":"c1","content":"hi"}""",
        """{"code":1069302,"msg":"not a local comment"}""")

    // --- add comment ---
    handlerCase("add_ok", http, add,
        """{"file_token":"tok123","content":"hello"}""",
        """{"code":0,"msg":"ok","data":{"comment_id":"c9"}}""")
    handlerCase("add_missing", http, add, """{"content":"x"}""")

    // --- schemas ---
    for ((tag, tool) in listOf(
        "doc" to docRead,
        "list" to listComments,
        "replies" to listReplies,
        "reply" to reply,
        "add" to add
    )) {
        val payload = buildJsonObject {
            put("description", tool.description)
            put("parameters", Json.parseToJsonElement(tool.schemaJson))
        }
        caseOut("schema_$tag", payload)
    }

    // --- pure helpers ---
    pureCase("paged_default", pairsJson(feishuPagedQueries("docx", "100", "", false)))
    pureCase("paged_whole_token", pairsJson(feishuPagedQueries("docx", "50", "tok 123", true)))
    pureCase("paged_string_size", pairsJson(feishuPagedQueries("docx", "25", "", false)))
    pureCase("filetype_missing", JsonPrimitive(feishuFileType(null)))
    pureCase("filetype_empty", JsonPrimitive(feishuFileType("")))
    pureCase("filetype_doc", JsonPrimitive(feishuFileType("doc")))
    pureCase("pagesize_missing", JsonPrimitive(feishuPageSizeArg(buildJsonObject {})))
    pureCase("pagesize_int", JsonPrimitive(feishuPageSizeArg(
        buildJsonObject { put("page_size", 50) })))
    pureCase("pagesize_str", JsonPrimitive(feishuPageSizeArg(
        buildJsonObject { put("page_size", "25") })))

    // --- Kotlin-only checks ---
    val token = feishuParseTokenResponse(
        """{"code":0,"msg":"ok","tenant_access_token":"tok-abc","expire":7200}""")
    check(token.token == "tok-abc") { "token parse" }
    check(token.expireSeconds == 7200L) { "token expire" }
    check(token.code == 0) { "token code" }
    println("kt_check|token-parse=ok")
    val badToken = feishuParseTokenResponse(
        """{"code":99991663,"msg":"tenant_access_token is invalid"}""")
    check(badToken.token == null && badToken.code == 99991663) { "bad token" }
    println("kt_check|token-error=ok")
    val api = feishuParseApiResponse("""{"code":0,"msg":"ok","data":{"items":[1]}}""")
    check(api.code == 0 && api.msg == "ok") { "api parse" }
    println("kt_check|api-parse=ok")
    val unparsed = feishuParseApiResponse("not json")
    check(unparsed.code == null) { "unparseable" }
    println("kt_check|api-unparseable=ok")
    check(http.tokenCalls == 1) { "token cached: ${http.tokenCalls} calls" }
    println("kt_check|token-cached=ok")
    check(!docReadNoCreds.isAvailable() && !listNoCreds.isAvailable()) { "no-creds unavailable" }
    check(docRead.isAvailable() && listComments.isAvailable()) { "creds available" }
    println("kt_check|availability=ok")
    check(docRead.toolsets == setOf(Toolsets.FEISHU_DOC)) { "doc toolset" }
    check(listComments.toolsets == setOf(Toolsets.FEISHU_DRIVE)) { "drive toolset" }
    check(Toolsets.ALL.contains(Toolsets.FEISHU_DOC) &&
        Toolsets.API_SERVER.contains(Toolsets.FEISHU_DRIVE)) { "toolsets registered" }
    println("kt_check|toolsets=ok")
    check(FeishuTools.all(client).map { it.name } == listOf(
        "feishu_doc_read", "feishu_drive_list_comments",
        "feishu_drive_list_comment_replies", "feishu_drive_reply_comment",
        "feishu_drive_add_comment")) { "all() names" }
    println("kt_check|all-names=ok")
    val errNone = feishuErrorText("List comments", null, "file not found")
    check(errNone == "List comments failed: code=None msg=file not found") { "err none" }
    println("kt_check|error-text-none=ok")
}
