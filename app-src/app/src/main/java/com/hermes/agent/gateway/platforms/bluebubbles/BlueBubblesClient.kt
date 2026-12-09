package com.hermes.agent.gateway.platforms.bluebubbles

import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

// BlueBubbles server REST client — asal `BlueBubblesAdapter` ke
// `_api_url` / `_api_json` / `_api_get` / `_api_post` /
// `_send_attachment` / `_download_attachment` ka Android roop.
//
// Auth: password query param me jata hai (`?password=<urlencoded>`)
// — BlueBubbles server custom header nahi leta, isliye yahi ek
// rasta hai. Password kabhi log me nahi aata (client.redact jaisa
// yaha `redactBlueBubblesLog` + URL se query hatana).
//
// Endpoints (asal bluebubbles.py se, verbatim):
//  - GET  /api/v1/ping
//  - GET  /api/v1/server/info            → data.private_api / helper_connected
//  - GET  /api/v1/webhook                → registered webhooks ki list
//  - POST /api/v1/webhook                → {url, events: [new-message, updated-message]}
//  - DELETE /api/v1/webhook/{id}
//  - POST /api/v1/chat/query             → {limit, offset} — chat GUID dhoondho
//  - POST /api/v1/chat/new               → {addresses, message, tempGuid}
//  - POST /api/v1/message/text           → {chatGuid, tempGuid, message, ...}
//  - POST /api/v1/message/attachment     → multipart {chatGuid, name, tempGuid, ...}
//  - GET  /api/v1/attachment/{guid}/download
//  - GET  /api/v1/chat/{guid}?with=participants
//  - POST /api/v1/chat/{guid}/typing  |  DELETE .../typing  |  POST .../read
//    (sirf private API + helper connected ho toh)

/** Asal `connect()` ka 30s timeout (httpx AsyncClient). */
const val BLUEBUBBLES_API_TIMEOUT_SECONDS = 30L

/** Asal private-API call timeout — 5s. */
const val BLUEBUBBLES_PRIVATE_API_TIMEOUT_SECONDS = 5L

/** Asal attachment upload timeout — 120s. */
const val BLUEBUBBLES_ATTACHMENT_TIMEOUT_SECONDS = 120L

/** Asal attachment download timeout — 60s. */
const val BLUEBUBBLES_ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS = 60L

/** Asal `_api_url` — path + `?password=` (ya `&password=`). */
fun blueBubblesApiUrl(serverUrl: String, password: String, path: String): String {
    val sep = if ('?' in path) '&' else '?'
    return "$serverUrl$path$sep" + "password=" + URLEncoder.encode(password, "UTF-8")
}

/** Log ke liye URL — query (password) hatakar. */
fun blueBubblesSafeUrlForLog(url: String): String = url.substringBefore('?')

/** BlueBubbles REST client — OkHttp ke upar. */
class BlueBubblesClient(
    private val serverUrl: String,
    private val password: String,
    http: OkHttpClient? = null
) {
    private val http: OkHttpClient = http ?: defaultPlatformHttpClient(
        connectSeconds = BLUEBUBBLES_API_TIMEOUT_SECONDS,
        readSeconds = BLUEBUBBLES_API_TIMEOUT_SECONDS
    )

    private fun apiUrl(path: String): String = blueBubblesApiUrl(serverUrl, password, path)

    /** Asal `_api_json` — HTTP error par throw, JSON object wapas. */
    suspend fun apiJson(method: String, path: String, payload: JsonObject? = null): JsonObject {
        val url = apiUrl(path)
        val result: PlatformHttpResult = when (method.uppercase()) {
            "GET" -> platformGet(http, url)
            "POST" -> platformPostJson(
                http, url,
                PlatformJson.encodeToString(
                    JsonObject.serializer(),
                    payload ?: buildJsonObject {}
                )
            )
            "DELETE" -> platformDelete(http, url)
            else -> throw IllegalArgumentException("Unsupported method: $method")
        }
        when (result) {
            is PlatformHttpResult.Ok -> {
                return result.jsonObjectOrNull()
                    ?: throw RuntimeException("BlueBubbles: invalid JSON response")
            }
            is PlatformHttpResult.Error -> {
                throw RuntimeException(
                    "BlueBubbles HTTP ${result.status}: ${result.message.take(200)}"
                )
            }
        }
    }

    /** Asal `_api_get`. */
    suspend fun apiGet(path: String): JsonObject = apiJson("GET", path)

    /** Asal `_api_post`. */
    suspend fun apiPost(path: String, payload: JsonObject): JsonObject =
        apiJson("POST", path, payload)

    /** Asal `_post_message` ka HTTP hissa — `data.guid` / `data.messageGuid` nikalo. */
    suspend fun postMessage(path: String, payload: JsonObject): BlueBubblesSendOutcome {
        return try {
            val res = apiPost(path, payload)
            val data = res["data"] as? JsonObject
            val msgId = data?.blueBubblesString("guid")
                ?: data?.blueBubblesString("messageGuid")
                ?: "ok"
            BlueBubblesSendOutcome(success = true, messageId = msgId, rawResponse = res)
        } catch (e: Exception) {
            BlueBubblesSendOutcome(
                success = false,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    /**
     * Asal `_send_attachment` — multipart upload. `data` fields:
     * chatGuid, name, tempGuid, (isAudioMessage=true). File part
     * ka naam `attachment`, content-type `application/octet-stream`.
     * Asal: status 200 ho toh `data.guid` message id hai.
     */
    suspend fun postAttachment(
        chatGuid: String,
        file: File,
        fileName: String,
        isAudioMessage: Boolean = false,
        tempGuid: String
    ): BlueBubblesSendOutcome {
        if (!file.isFile) {
            return BlueBubblesSendOutcome(success = false, error = "File not found: ${file.path}")
        }
        return try {
            val bytes = file.readBytes()
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chatGuid", chatGuid)
                .addFormDataPart("name", fileName)
                .addFormDataPart("tempGuid", tempGuid)
                .apply {
                    if (isAudioMessage) addFormDataPart("isAudioMessage", "true")
                }
                .addFormDataPart(
                    "attachment", fileName,
                    bytes.toRequestBody("application/octet-stream".toMediaType())
                )
                .build()
            val req = Request.Builder()
                .url(apiUrl("/api/v1/message/attachment"))
                .post(body)
                .build()
            val client = http.newBuilder()
                .readTimeout(BLUEBUBBLES_ATTACHMENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(BLUEBUBBLES_ATTACHMENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val (status, text) = client.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string().orEmpty())
            }
            if (status !in 200..299) {
                return BlueBubblesSendOutcome(
                    success = false,
                    error = "BlueBubbles HTTP $status: ${text.take(200)}"
                )
            }
            val obj = PlatformJson.parseToJsonElement(text) as? JsonObject
                ?: return BlueBubblesSendOutcome(success = false, error = "BlueBubbles: invalid JSON response")
            if ((obj["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0) != 200) {
                return BlueBubblesSendOutcome(
                    success = false,
                    error = obj.blueBubblesString("message") ?: "Attachment upload failed"
                )
            }
            val data = obj["data"] as? JsonObject
            val msgId = if (data != null) data.blueBubblesString("guid") else null
            BlueBubblesSendOutcome(success = true, messageId = msgId, rawResponse = obj)
        } catch (e: Exception) {
            BlueBubblesSendOutcome(success = false, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Asal `_download_attachment` ka HTTP hissa — bytes wapas.
     * Redirect follow hota hai (asal `follow_redirects=True`).
     */
    suspend fun downloadAttachment(attGuid: String): ByteArray? {
        return try {
            val req = Request.Builder()
                .url(apiUrl("/api/v1/attachment/${urlEncodePath(attGuid)}/download"))
                .get()
                .build()
            val client = http.newBuilder()
                .readTimeout(BLUEBUBBLES_ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Asal `_private_api_chat_call` ka HTTP hissa — typing/read.
     * Sirf tabhi bulao jab private API + helper on ho (adapter
     * check karta hai). 5s timeout; galti chup-chaap false.
     */
    suspend fun privateApiChatCall(chatGuid: String, action: String, method: String): Boolean {
        return try {
            val url = apiUrl("/api/v1/chat/${urlEncodePath(chatGuid)}/$action")
            val result = when (method.uppercase()) {
                "POST" -> platformPostJson(http, url, "{}")
                "DELETE" -> platformDelete(http, url)
                else -> return false
            }
            result.isOk
        } catch (e: Exception) {
            false
        }
    }

    /** DELETE — `platformGet`/`platformPostJson` jaisa, PlatformCommon me nahi hai. */
    private suspend fun platformDelete(http: OkHttpClient, url: String): PlatformHttpResult =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url).delete().build()
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) PlatformHttpResult.Ok(resp.code, text)
                    else PlatformHttpResult.Error(resp.code, text.take(500).ifEmpty { "HTTP ${resp.code}" })
                }
            } catch (e: Exception) {
                PlatformHttpResult.Error(0, e.message ?: e.javaClass.simpleName)
            }
        }

    private fun urlEncodePath(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

/** Asal `SendResult` ka BlueBubbles roop — base.py contract. */
data class BlueBubblesSendOutcome(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val rawResponse: JsonObject? = null
) {
    companion object {
        fun failed(error: String): BlueBubblesSendOutcome =
            BlueBubblesSendOutcome(success = false, error = error)
    }
}

/** Server info — asal `/api/v1/server/info` ka `data`. */
data class BlueBubblesServerInfo(
    val privateApiEnabled: Boolean,
    val helperConnected: Boolean
)

/** Webhook registration entry — asal `/api/v1/webhook` list ka ek item. */
data class BlueBubblesWebhookEntry(
    val id: String?,
    val url: String?
)

/** GET /api/v1/server/info → ServerInfo. */
suspend fun BlueBubblesClient.fetchServerInfo(): BlueBubblesServerInfo {
    val res = apiGet("/api/v1/server/info")
    val data = (res["data"] as? JsonObject) ?: buildJsonObject {}
    return BlueBubblesServerInfo(
        privateApiEnabled = data.blueBubblesBool("private_api") == true,
        helperConnected = data.blueBubblesBool("helper_connected") == true
    )
}

/** GET /api/v1/ping — server zinda hai ya nahi. */
suspend fun BlueBubblesClient.ping(): Boolean {
    return try {
        apiGet("/api/v1/ping")
        true
    } catch (e: Exception) {
        false
    }
}

/** GET /api/v1/webhook → list (asal `_find_registered_webhooks` ka source). */
suspend fun BlueBubblesClient.listWebhooks(): List<BlueBubblesWebhookEntry> {
    return try {
        val res = apiGet("/api/v1/webhook")
        val data = res["data"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        data.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            BlueBubblesWebhookEntry(
                id = obj["id"]?.jsonPrimitive?.contentOrNull,
                url = obj.blueBubblesString("url")
            )
        }
    } catch (e: Exception) {
        emptyList()
    }
}
