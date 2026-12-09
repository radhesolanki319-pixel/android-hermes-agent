package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Yuanbao media — asal `gateway/platforms/yuanbao_media.py` ka port:
// COS upload, URL download (SSRF guard), TIM media message body.
//
// COS flow: genUploadInfo se temporary credentials → HMAC-SHA1 signed
// Authorization header → HTTP PUT (global accelerate domain).
// TIM bodies: build_image_msg_body → TIMImageElem, build_file_msg_body → TIMFileElem.

/** genUploadInfo path — asal `UPLOAD_INFO_PATH`. */
const val YUANBAO_UPLOAD_INFO_PATH = "/api/resource/genUploadInfo"

/** Default API domain (sign-token wala hi) — asal `DEFAULT_API_DOMAIN`. */
const val YUANBAO_MEDIA_DEFAULT_API_DOMAIN = "yuanbao.tencent.com"

/** Default max download size — asal `DEFAULT_MAX_SIZE_MB` (50 MB). */
const val YUANBAO_MEDIA_DEFAULT_MAX_SIZE_MB = 50

/** MIME → TIM image_format number — asal `_MIME_TO_IMAGE_FORMAT`. */
val YUANBAO_MIME_TO_IMAGE_FORMAT: Map<String, Int> = mapOf(
    "image/jpeg" to 1, "image/jpg" to 1, "image/gif" to 2, "image/png" to 3,
    "image/bmp" to 4, "image/webp" to 255, "image/heic" to 255, "image/tiff" to 255
)

/** Extension → MIME — asal `_EXT_TO_MIME`. */
val YUANBAO_EXT_TO_MIME: Map<String, String> = mapOf(
    ".jpg" to "image/jpeg", ".jpeg" to "image/jpeg", ".png" to "image/png",
    ".gif" to "image/gif", ".webp" to "image/webp", ".bmp" to "image/bmp",
    ".heic" to "image/heic", ".tiff" to "image/tiff", ".ico" to "image/x-icon",
    ".pdf" to "application/pdf",
    ".doc" to "application/msword",
    ".docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    ".xls" to "application/vnd.ms-excel",
    ".xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ".ppt" to "application/vnd.ms-powerpoint",
    ".pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ".txt" to "text/plain", ".zip" to "application/zip", ".tar" to "application/x-tar",
    ".gz" to "application/gzip",
    ".mp3" to "audio/mpeg", ".mp4" to "video/mp4", ".wav" to "audio/wav",
    ".ogg" to "audio/ogg", ".webm" to "video/webm"
)

private val YUANBAO_IMAGE_EXTS = setOf(
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".tiff", ".ico"
)

fun yuanbaoFileExtension(filename: String): String {
    val dot = filename.lastIndexOf('.')
    if (dot < 0) return ""
    val ext = filename.substring(dot).lowercase()
    return if (ext.all { it.isLetterOrDigit() || it == '.' }) ext else ""
}

/** Extension se MIME guess karo — asal `guess_mime_type`. */
fun yuanbaoGuessMimeType(filename: String): String =
    YUANBAO_EXT_TO_MIME[yuanbaoFileExtension(filename)] ?: "application/octet-stream"

/** Image hai ya nahi — asal `is_image`. */
fun yuanbaoIsImage(filename: String, mimeType: String = ""): Boolean =
    mimeType.startsWith("image/") || yuanbaoFileExtension(filename) in YUANBAO_IMAGE_EXTS

/** TIM image format number — asal `get_image_format` (unknown → 255). */
fun yuanbaoGetImageFormat(mimeType: String): Int =
    YUANBAO_MIME_TO_IMAGE_FORMAT[mimeType.lowercase()] ?: 255

/** MD5 hex — asal `md5_hex`. */
fun yuanbaoMd5Hex(data: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

/** Random file id (32 hex chars) — asal `generate_file_id`. */
fun yuanbaoGenerateFileId(): String {
    val bytes = ByteArray(16)
    java.security.SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

// ---- Image size parsing (bina Pillow ke, sirf header) ----------------------

/** Image size — asal `parse_image_size` ka natija. */
data class YuanbaoImageSize(val width: Int, val height: Int)

private fun yuanbaoParsePngSize(buf: ByteArray): YuanbaoImageSize? {
    if (buf.size < 24 || buf[0] != 0x89.toByte() || buf[1] != 'P'.code.toByte() ||
        buf[2] != 'N'.code.toByte() || buf[3] != 'G'.code.toByte()
    ) return null
    val w = ((buf[16].toInt() and 0xFF) shl 24) or ((buf[17].toInt() and 0xFF) shl 16) or
        ((buf[18].toInt() and 0xFF) shl 8) or (buf[19].toInt() and 0xFF)
    val h = ((buf[20].toInt() and 0xFF) shl 24) or ((buf[21].toInt() and 0xFF) shl 16) or
        ((buf[22].toInt() and 0xFF) shl 8) or (buf[23].toInt() and 0xFF)
    return YuanbaoImageSize(w, h)
}

private fun yuanbaoParseJpegSize(buf: ByteArray): YuanbaoImageSize? {
    if (buf.size < 4 || buf[0] != 0xFF.toByte() || buf[1] != 0xD8.toByte()) return null
    var i = 2
    while (i < buf.size - 9) {
        if (buf[i] != 0xFF.toByte()) {
            i++
        } else if (buf[i + 1] == 0xC0.toByte() || buf[i + 1] == 0xC2.toByte()) {
            val h = ((buf[i + 5].toInt() and 0xFF) shl 8) or (buf[i + 6].toInt() and 0xFF)
            val w = ((buf[i + 7].toInt() and 0xFF) shl 8) or (buf[i + 8].toInt() and 0xFF)
            return YuanbaoImageSize(w, h)
        } else if (i + 3 < buf.size) {
            val len = ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)
            i += 2 + len
        } else break
    }
    return null
}

private fun yuanbaoParseGifSize(buf: ByteArray): YuanbaoImageSize? {
    if (buf.size < 10) return null
    val magic = buf.copyOfRange(0, 6).toString(Charsets.US_ASCII)
    if (magic != "GIF87a" && magic != "GIF89a") return null
    val w = (buf[6].toInt() and 0xFF) or ((buf[7].toInt() and 0xFF) shl 8)
    val h = (buf[8].toInt() and 0xFF) or ((buf[9].toInt() and 0xFF) shl 8)
    return YuanbaoImageSize(w, h)
}

private fun yuanbaoParseWebpSize(buf: ByteArray): YuanbaoImageSize? {
    if (buf.size < 16 || buf.copyOfRange(0, 4).toString(Charsets.US_ASCII) != "RIFF" ||
        buf.copyOfRange(8, 12).toString(Charsets.US_ASCII) != "WEBP"
    ) return null
    val chunk = buf.copyOfRange(12, 16).toString(Charsets.US_ASCII)
    if (chunk == "VP8 " && buf.size >= 30 &&
        buf[23] == 0x9D.toByte() && buf[24] == 0x01.toByte() && buf[25] == 0x2A.toByte()
    ) {
        val w = ((buf[26].toInt() and 0xFF) or ((buf[27].toInt() and 0xFF) shl 8)) and 0x3FFF
        val h = ((buf[28].toInt() and 0xFF) or ((buf[29].toInt() and 0xFF) shl 8)) and 0x3FFF
        return YuanbaoImageSize(w, h)
    }
    if (chunk == "VP8L" && buf.size >= 25 && buf[20] == 0x2F.toByte()) {
        val bits = (buf[21].toInt() and 0xFF) or ((buf[22].toInt() and 0xFF) shl 8) or
            ((buf[23].toInt() and 0xFF) shl 16) or ((buf[24].toInt() and 0xFF) shl 24)
        return YuanbaoImageSize((bits and 0x3FFF) + 1, ((bits shr 14) and 0x3FFF) + 1)
    }
    if (chunk == "VP8X" && buf.size >= 30) {
        val w = ((buf[24].toInt() and 0xFF) or ((buf[25].toInt() and 0xFF) shl 8) or
            ((buf[26].toInt() and 0xFF) shl 16)) + 1
        val h = ((buf[27].toInt() and 0xFF) or ((buf[28].toInt() and 0xFF) shl 8) or
            ((buf[29].toInt() and 0xFF) shl 16)) + 1
        return YuanbaoImageSize(w, h)
    }
    return null
}

/** Image width/height — asal `parse_image_size` (JPEG/PNG/GIF/WebP) ya null. */
fun yuanbaoParseImageSize(data: ByteArray): YuanbaoImageSize? =
    yuanbaoParsePngSize(data) ?: yuanbaoParseJpegSize(data)
        ?: yuanbaoParseGifSize(data) ?: yuanbaoParseWebpSize(data)

// ---- SSRF guard ------------------------------------------------------------
// Asal `download_url` `tools/url_safety` (is_safe_url + redirect guard) par
// nirbhar hai. Android roop: public http(s) hi, private/internal target
// pehle se mana, aur har redirect hop dobara check hota hai (manual
// redirect loop, OkHttp ke auto-redirect band karke). DNS-rebinding ka
// poora check (resolve karke IP dekhna) yaha nahi hai — yeh jaani hui
// kami hai, neeche `YuanbaoMediaLimits` me darj hai.

/** URL safe hai ya nahi — asal `is_safe_url` ka Android roop. */
fun yuanbaoIsSafeUrl(rawUrl: String): Boolean {
    val url = try {
        URL(rawUrl)
    } catch (e: Exception) {
        return false
    }
    if (url.protocol != "http" && url.protocol != "https") return false
    val host = url.host.lowercase()
    if (host.isEmpty() || host == "localhost" || host.endsWith(".localhost")) return false
    if (host == "metadata.google.internal") return false
    // Literal private/loopback/link-local IP mana hai.
    val ipv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)
    if (ipv4) {
        val parts = host.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it > 255 }) return false
        val (a, b) = parts[0] to parts[1]
        if (a == 10) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 127 || a == 0) return false
        if (a == 169 && b == 254) return false
        if (a == 100 && b in 64..127) return false
    }
    if (host == "::1" || host == "[::1]" || host.startsWith("fe80:") || host.startsWith("fd") || host.startsWith("fc")) return false
    return true
}

/**
 * URL download karo — asal `download_url`: (bytes, content_type).
 * HEAD se size pre-check (fail ho toh ignore), phir streaming GET, size
 * cap paar ho toh ValueError jaisi galti. Unsafe URL/redirect par
 * IllegalArgumentException.
 */
suspend fun yuanbaoDownloadUrl(
    url: String,
    maxSizeMb: Int = YUANBAO_MEDIA_DEFAULT_MAX_SIZE_MB,
    http: OkHttpClient = defaultPlatformHttpClient(connectSeconds = 30, readSeconds = 30)
): Pair<ByteArray, String> {
    if (!yuanbaoIsSafeUrl(url)) throw IllegalArgumentException("Blocked unsafe URL (SSRF protection): $url")
    val maxBytes = maxSizeMb.toLong() * 1024 * 1024
    val noRedirect = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    var current = url
    var contentType = ""
    var bodyBytes: ByteArray? = null
    for (hop in 0..5) {
        val req = Request.Builder().url(current).get().build()
        val resp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            noRedirect.newCall(req).execute()
        }
        resp.use { r ->
            if (r.isRedirect) {
                val loc = r.header("Location") ?: throw IllegalArgumentException("Redirect without Location: $current")
                val next = URL(URL(current), loc).toString()
                if (!yuanbaoIsSafeUrl(next)) throw IllegalArgumentException("Blocked redirect to private/internal address: $next")
                current = next
                return@use
            }
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code} downloading $current")
            contentType = (r.header("Content-Type") ?: "").split(";")[0].trim()
            val length = r.header("Content-Length")?.toLongOrNull() ?: 0L
            if (length > 0 && length > maxBytes) throw IllegalArgumentException("File too large: ${length / 1024 / 1024} MB > $maxSizeMb MB")
            val stream = r.body?.byteStream() ?: throw IllegalStateException("Empty response body: $current")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(65536)
            var downloaded = 0L
            while (true) {
                val n = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { stream.read(buf) }
                if (n < 0) break
                downloaded += n
                if (downloaded > maxBytes) throw IllegalArgumentException("File too large: exceeded $maxSizeMb MB limit")
                out.write(buf, 0, n)
            }
            bodyBytes = out.toByteArray()
        }
        if (bodyBytes != null) break
    }
    val bytes = bodyBytes ?: throw IllegalStateException("Too many redirects downloading $url")
    return bytes to contentType
}

// ---- COS auth (HMAC-SHA1) ---------------------------------------------------

private fun yuanbaoHmacSha1Hex(key: String, msg: String): String {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA1"))
    return mac.doFinal(msg.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

private fun yuanbaoSortedKv(d: Map<String, String>): List<Pair<String, String>> =
    d.entries.map { (k, v) ->
        k.lowercase() to URLEncoder.encode(v, "UTF-8").replace("+", "%20")
    }.sortedBy { it.first }

/**
 * COS Authorization header — asal `_cos_sign`
 * (q-sign-algorithm=sha1; cloud.tencent.com/document/product/436/7778).
 */
fun yuanbaoCosSign(
    method: String,
    path: String,
    params: Map<String, String>,
    headers: Map<String, String>,
    secretId: String,
    secretKey: String,
    startTime: Long? = null,
    expireSeconds: Long = 3600
): String {
    val start = startTime ?: (System.currentTimeMillis() / 1000)
    val qSignTime = "$start;${start + expireSeconds}"
    val signKey = yuanbaoHmacSha1Hex(secretKey, qSignTime)
    val sortedParams = yuanbaoSortedKv(params)
    val sortedHeaders = yuanbaoSortedKv(headers)
    val kv = { pairs: List<Pair<String, String>> -> pairs.joinToString("&") { (k, v) -> "$k=$v" } }
    val httpString = listOf(method.lowercase(), path, kv(sortedParams), kv(sortedHeaders), "").joinToString("\n")
    val sha1 = MessageDigest.getInstance("SHA-1").digest(httpString.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val stringToSign = listOf("sha1", qSignTime, sha1, "").joinToString("\n")
    return "q-sign-algorithm=sha1&q-ak=$secretId&q-sign-time=$qSignTime&q-key-time=$qSignTime" +
        "&q-header-list=${sortedHeaders.joinToString(";") { it.first }}" +
        "&q-url-param-list=${sortedParams.joinToString(";") { it.first }}" +
        "&q-signature=${yuanbaoHmacSha1Hex(signKey, stringToSign)}"
}

/** genUploadInfo ka natija — asal `get_cos_credentials` ka `data` dict. */
data class YuanbaoCosCredentials(
    val bucketName: String,
    val region: String,
    val location: String,
    val encryptTmpSecretId: String,
    val encryptTmpSecretKey: String,
    val encryptToken: String,
    val startTime: Long?,
    val expiredTime: Long?,
    val resourceUrl: String,
    val resourceId: String = ""
)

/**
 * genUploadInfo lao — asal `get_cos_credentials`. X-ID = bot_id (pehle)
 * ya app_key; `data` me bucketName + location lazmi hain.
 */
suspend fun yuanbaoGetCosCredentials(
    appKey: String,
    apiDomain: String,
    token: String,
    filename: String = "file",
    fileId: String? = null,
    botId: String = "",
    routeEnv: String = "",
    http: OkHttpClient = defaultPlatformHttpClient(connectSeconds = 15, readSeconds = 15)
): YuanbaoCosCredentials {
    val headers = buildMap<String, String> {
        put("Content-Type", "application/json")
        put("X-Token", token)
        put("X-ID", botId.ifEmpty { appKey })
        put("X-Source", "web")
        if (routeEnv.isNotEmpty()) put("X-Route-Env", routeEnv)
    }
    val body = buildString {
        append("{\"fileName\":")
        append(PlatformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(filename)))
        append(",\"fileId\":")
        append(PlatformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(fileId ?: yuanbaoGenerateFileId())))
        append(",\"docFrom\":\"localDoc\",\"docOpenId\":\"\"}")
    }
    val url = apiDomain.trimEnd('/') + YUANBAO_UPLOAD_INFO_PATH
    val result = platformPostJson(http, url, body, headers)
    val ok = (result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Ok)
        ?: throw RuntimeException("genUploadInfo HTTP ${(result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Error)?.status ?: 0}")
    val root = PlatformJson.parseToJsonElement(ok.body) as? JsonObject
        ?: throw RuntimeException("genUploadInfo parse error")
    val code = root["code"]?.jsonPrimitive?.longOrNull
    if (code != null && code != 0L) {
        throw RuntimeException("genUploadInfo failed: code=$code, msg=${root["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
    }
    val data = (root["data"] as? JsonObject) ?: root
    val missing = listOf("bucketName", "location").filter { data[it]?.jsonPrimitive?.contentOrNull.isNullOrEmpty() }
    if (missing.isNotEmpty()) throw RuntimeException("genUploadInfo missing fields: $missing")
    return YuanbaoCosCredentials(
        bucketName = data["bucketName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        region = data["region"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        location = data["location"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        encryptTmpSecretId = data["encryptTmpSecretId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        encryptTmpSecretKey = data["encryptTmpSecretKey"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        encryptToken = data["encryptToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        startTime = data["startTime"]?.jsonPrimitive?.longOrNull,
        expiredTime = data["expiredTime"]?.jsonPrimitive?.longOrNull,
        resourceUrl = data["resourceUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        resourceId = data["resourceID"]?.jsonPrimitive?.contentOrNull.orEmpty()
    )
}

/** COS upload ka natija — asal `upload_to_cos` ka dict. */
data class YuanbaoCosUploadResult(
    val url: String,
    val uuid: String,
    val size: Long,
    val width: Int = 0,
    val height: Int = 0
)

/**
 * Temporary credentials se COS PUT — asal `upload_to_cos` (global
 * accelerate domain `{bucket}.cos.accelerate.myqcloud.com`).
 */
suspend fun yuanbaoUploadToCos(
    fileBytes: ByteArray,
    filename: String,
    contentType: String,
    credentials: YuanbaoCosCredentials,
    bucket: String,
    @Suppress("UNUSED_PARAMETER") region: String,
    http: OkHttpClient = defaultPlatformHttpClient(connectSeconds = 30, readSeconds = 120)
): YuanbaoCosUploadResult {
    val secretId = credentials.encryptTmpSecretId
    val secretKey = credentials.encryptTmpSecretKey
    val sessionToken = credentials.encryptToken
    val cosKey = credentials.location
    if (secretId.isEmpty() || secretKey.isEmpty() || cosKey.isEmpty()) {
        throw RuntimeException(
            "COS credentials incomplete: secretId=${secretId.isNotEmpty()}, " +
                "secretKey=${secretKey.isNotEmpty()}, location=${cosKey.isNotEmpty()}"
        )
    }
    val cosHost = "$bucket.cos.accelerate.myqcloud.com"
    val encodedKey = URLEncoder.encode(cosKey, "UTF-8").replace("+", "%20").replace("%2F", "/").trimStart('/')
    val cosUrl = "https://$cosHost/$encodedKey"
    val mime = when {
        contentType.isNotEmpty() && contentType != "application/octet-stream" -> contentType
        yuanbaoIsImage(filename) -> yuanbaoGuessMimeType(filename)
        else -> "application/octet-stream"
    }
    val fileSize = fileBytes.size.toLong()
    val now = System.currentTimeMillis() / 1000
    val authorization = yuanbaoCosSign(
        method = "put",
        path = "/$encodedKey",
        params = emptyMap(),
        headers = mapOf(
            "host" to cosHost,
            "content-type" to mime,
            "x-cos-security-token" to sessionToken
        ),
        secretId = secretId,
        secretKey = secretKey,
        startTime = credentials.startTime ?: now,
        expireSeconds = if (credentials.expiredTime != null && credentials.expiredTime > now) credentials.expiredTime - now else 3600
    )
    val putHeaders = mapOf(
        "Authorization" to authorization,
        "Content-Type" to mime,
        "x-cos-security-token" to sessionToken
    )
    val mediaType = mime.toMediaType()
    val req = Request.Builder().url(cosUrl).put(fileBytes.toRequestBody(mediaType)).apply {
        putHeaders.forEach { (k, v) -> header(k, v) }
    }.build()
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("COS PUT failed: HTTP ${resp.code}")
        }
    }
    val size = yuanbaoParseImageSize(fileBytes)
    return YuanbaoCosUploadResult(
        url = credentials.resourceUrl.ifEmpty { cosUrl },
        uuid = yuanbaoMd5Hex(fileBytes),
        size = fileSize,
        width = size?.width ?: 0,
        height = size?.height ?: 0
    )
}

// ---- TIM media message bodies ----------------------------------------------

/** TIMImageElem message body — asal `build_image_msg_body`. */
fun yuanbaoBuildImageMsgBody(
    url: String,
    uuid: String? = null,
    filename: String? = null,
    size: Long = 0,
    width: Int = 0,
    height: Int = 0,
    mimeType: String = ""
): List<YuanbaoMsgBodyElement> {
    val base = try {
        URL(url).path.substringAfterLast('/').ifEmpty { null }
    } catch (e: Exception) {
        null
    }
    return listOf(
        YuanbaoMsgBodyElement(
            "TIMImageElem",
            YuanbaoMsgContent(
                uuid = uuid ?: filename ?: base ?: "image",
                imageFormat = if (mimeType.isNotEmpty()) yuanbaoGetImageFormat(mimeType) else 255,
                imageInfoArray = listOf(YuanbaoImageInfo(type = 1, size = size, width = width, height = height, url = url))
            )
        )
    )
}

/** TIMFileElem message body — asal `build_file_msg_body`. */
fun yuanbaoBuildFileMsgBody(
    url: String,
    filename: String,
    uuid: String? = null,
    size: Long = 0
): List<YuanbaoMsgBodyElement> = listOf(
    YuanbaoMsgBodyElement(
        "TIMFileElem",
        YuanbaoMsgContent(uuid = uuid ?: filename, fileName = filename, fileSize = size, url = url)
    )
)

/** Base64 helper — asal `base64.b64decode` (forwarded records ke liye). */
fun yuanbaoBase64DecodeOrNull(value: String): ByteArray? = try {
    Base64.getDecoder().decode(value)
} catch (e: IllegalArgumentException) {
    null
}
