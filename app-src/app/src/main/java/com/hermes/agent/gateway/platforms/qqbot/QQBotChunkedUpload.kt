package com.hermes.agent.gateway.platforms.qqbot

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

// Chunked upload — asal `gateway/platforms/qqbot/chunked_upload.py`
// ka Android roop. 10 MB se ~100 MB wali files ke liye:
//   1. POST .../upload_prepare → upload_id, block_size, COS part URLs
//   2. har part: PUT bytes COS par, phir POST .../upload_part_finish
//   3. POST .../files {"upload_id"} → `file_info` (RichMedia message ke liye)
// biz_code 40093001 = part_finish retryable (retry_timeout tak);
// 40093002 = daily quota. Asal WideLee qqbot-agent-sdk v1.2.2 se port hai.

/** Daily quota biz code — asal `_BIZ_CODE_DAILY_LIMIT`. */
const val QQBOT_BIZ_CODE_DAILY_LIMIT = 40093002

/** Part-finish retryable biz code — asal `_BIZ_CODE_PART_RETRYABLE`. */
const val QQBOT_BIZ_CODE_PART_RETRYABLE = 40093001

private const val QQBOT_DEFAULT_CONCURRENT_PARTS = 1
private const val QQBOT_MAX_CONCURRENT_PARTS = 10
private const val QQBOT_PART_UPLOAD_TIMEOUT_MILLIS = 300_000L
private const val QQBOT_PART_UPLOAD_MAX_RETRIES = 2
private const val QQBOT_PART_FINISH_RETRY_INTERVAL_MILLIS = 1000L
private const val QQBOT_PART_FINISH_DEFAULT_TIMEOUT_SECONDS = 120.0
private const val QQBOT_PART_FINISH_MAX_TIMEOUT_SECONDS = 600.0
private const val QQBOT_COMPLETE_UPLOAD_MAX_RETRIES = 2
private const val QQBOT_COMPLETE_UPLOAD_BASE_DELAY_MILLIS = 2000L

/** `md5_10m` ke liye pehle N bytes — asal `_MD5_10M_SIZE`. */
const val QQBOT_MD5_10M_SIZE = 10_002_432

/** Upload galti — asal `_UploadError` (file naam + size saath). */
open class QQBotUploadError(
    val fileName: String,
    val fileSize: Long,
    message: String
) : Exception(message) {
    /** Human size — asal `file_size_human`. */
    val fileSizeHuman: String get() = qqBotFormatSize(fileSize)
}

/** Daily quota khatm — asal `UploadDailyLimitExceededError` (40093002). */
class QQBotUploadDailyLimitExceededError(
    fileName: String,
    fileSize: Long,
    message: String = ""
) : QQBotUploadError(
    fileName, fileSize,
    message.ifEmpty { "Daily upload limit exceeded for '$fileName'" }
)

/** File platform limit se badi — asal `UploadFileTooLargeError`. */
class QQBotUploadFileTooLargeError(
    fileName: String,
    fileSize: Long,
    val limitBytes: Long = 0,
    message: String = ""
) : QQBotUploadError(
    fileName, fileSize,
    message.ifEmpty {
        val limit = if (limitBytes > 0) " (${qqBotFormatSize(limitBytes)})" else ""
        "File '$fileName' (${qqBotFormatSize(fileSize)}) exceeds platform limit$limit"
    }
) {
    /** Human limit — asal `limit_human`. */
    val limitHuman: String get() = if (limitBytes > 0) qqBotFormatSize(limitBytes) else "unknown"
}

/** Human-readable size — asal `format_size` (12.3 MB jaisa). */
fun qqBotFormatSize(sizeBytes: Long): String {
    var size = sizeBytes.toDouble()
    for (unit in listOf("B", "KB", "MB", "GB")) {
        if (size < 1024.0) return "%.1f %s".format(size, unit)
        size /= 1024.0
    }
    return "%.1f TB".format(size)
}

/** Ek prepare part — asal `_PreparePart`. */
data class QQBotPreparePart(
    val index: Int,
    val presignedUrl: String,
    val blockSize: Int = 0
)

/** Prepare response — asal `_PrepareResult`. */
data class QQBotPrepareResult(
    val uploadId: String,
    val blockSize: Int,
    val parts: List<QQBotPreparePart>,
    val concurrency: Int = QQBOT_DEFAULT_CONCURRENT_PARTS,
    val retryTimeoutSeconds: Double = 0.0
)

/**
 * upload_prepare response parse karo (bare ya `data` me wrapped) —
 * asal `_parse_prepare_response`. upload_id / parts na hon toh ValueError
 * jaisi IllegalArgumentException.
 */
fun qqBotParsePrepareResponse(raw: JsonObject): QQBotPrepareResult {
    val src = raw["data"]?.jsonObject ?: raw
    val uploadId = src["upload_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    require(uploadId.isNotEmpty()) {
        "upload_prepare response missing upload_id: ${raw.toString().take(200)}"
    }
    val blockSize = src["block_size"]?.jsonPrimitive?.intOrNull ?: 0
    val rawParts = src["parts"]?.jsonArray ?: src["part_list"]?.jsonArray
    require(rawParts != null && rawParts.isNotEmpty()) {
        "upload_prepare response missing parts: ${raw.toString().take(200)}"
    }
    val parts = rawParts.mapNotNull { el ->
        val p = el.jsonObject
        val url = p["presigned_url"]?.jsonPrimitive?.contentOrNull
            ?: p["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        QQBotPreparePart(
            index = p["part_index"]?.jsonPrimitive?.intOrNull
                ?: p["index"]?.jsonPrimitive?.intOrNull ?: 0,
            presignedUrl = url,
            blockSize = p["block_size"]?.jsonPrimitive?.intOrNull ?: 0
        )
    }
    return QQBotPrepareResult(
        uploadId = uploadId,
        blockSize = blockSize,
        parts = parts,
        concurrency = src["concurrency"]?.jsonPrimitive?.intOrNull
            ?.takeIf { it != 0 } ?: QQBOT_DEFAULT_CONCURRENT_PARTS,
        retryTimeoutSeconds = src["retry_timeout"]?.jsonPrimitive?.contentOrNull
            ?.toDoubleOrNull() ?: 0.0
    )
}

/** File hashes — asal `_compute_file_hashes` (ek pass me md5 + sha1 + md5_10m). */
fun qqBotComputeFileHashes(file: File): Map<String, String> {
    val md5 = MessageDigest.getInstance("MD5")
    val sha1 = MessageDigest.getInstance("SHA-1")
    val md5First10m = MessageDigest.getInstance("MD5")
    val fileSize = file.length()
    val need10m = fileSize > QQBOT_MD5_10M_SIZE
    var bytesRead = 0L
    val buf = ByteArray(65536)
    FileInputStream(file).use { input ->
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md5.update(buf, 0, n)
            sha1.update(buf, 0, n)
            if (need10m) {
                val remaining = QQBOT_MD5_10M_SIZE - bytesRead
                if (remaining > 0) md5First10m.update(buf, 0, minOf(n.toLong(), remaining).toInt())
            }
            bytesRead += n
        }
    }
    val fullMd5 = md5.digest().joinToString("") { "%02x".format(it) }
    return mapOf(
        "md5" to fullMd5,
        "sha1" to sha1.digest().joinToString("") { "%02x".format(it) },
        "md5_10m" to if (need10m) md5First10m.digest().joinToString("") { "%02x".format(it) } else fullMd5
    )
}

/** File ka ek chunk padho — asal `_read_file_chunk` (short read par galti). */
fun qqBotReadFileChunk(file: File, offset: Long, length: Int): ByteArray {
    val data = ByteArray(length)
    FileInputStream(file).use { input ->
        input.channel.position(offset)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n < 0) break
            read += n
        }
        require(read == length) {
            "Short read from ${file.path}: expected $length bytes at offset $offset, got $read"
        }
    }
    return data
}

/** Chunked-upload API path — asal `_api_path` (c2c → users, warna groups). */
fun qqBotChunkedApiPath(chatType: String, targetId: String, endpoint: String): String {
    val kind = if (chatType == "c2c") "users" else "groups"
    return "/v2/$kind/$targetId/$endpoint"
}

/**
 * Chunked uploader — asal `ChunkedUploader`.
 *
 * @param apiRequest adapter ka `_api_request` (method, path, body, timeout)
 *   — RuntimeError jaisi galti me biz_code message me hona chahiye.
 * @param httpPut COS PUT — (url, data) → HTTP status code.
 * @param log logger (default chup).
 */
class QQBotChunkedUploader(
    private val apiRequest: suspend (method: String, path: String, body: Map<String, Any?>, timeoutSeconds: Long) -> JsonObject,
    private val httpPut: suspend (url: String, data: ByteArray) -> Int,
    private val log: (String) -> Unit = {}
) {
    private suspend fun post(chatType: String, targetId: String, endpoint: String, body: Map<String, Any?>): JsonObject {
        val path = qqBotChunkedApiPath(chatType, targetId, endpoint)
        return apiRequest("POST", path, body, QQBOT_FILE_UPLOAD_TIMEOUT_SECONDS)
    }

    /**
     * Poora chunked upload chalao — asal `upload`. `chatType` sirf
     * `c2c` ya `group` (guild yahan nahi aata). Complete response
     * wapas (isme `file_info` hota hai).
     */
    suspend fun upload(
        chatType: String,
        targetId: String,
        file: File,
        fileType: Int,
        fileName: String
    ): JsonObject {
        require(chatType == "c2c" || chatType == "group") {
            "ChunkedUploader: unsupported chat_type '$chatType'"
        }
        val fileSize = file.length()
        log("Chunked upload start: file=$fileName size=${qqBotFormatSize(fileSize)} type=$fileType")
        val hashes = qqBotComputeFileHashes(file)
        val prepare = prepare(chatType, targetId, fileType, fileName, fileSize, hashes)
        val maxConcurrent = minOf(prepare.concurrency, QQBOT_MAX_CONCURRENT_PARTS).coerceAtLeast(1)
        val retryTimeout = minOf(
            if (prepare.retryTimeoutSeconds > 0) prepare.retryTimeoutSeconds
            else QQBOT_PART_FINISH_DEFAULT_TIMEOUT_SECONDS,
            QQBOT_PART_FINISH_MAX_TIMEOUT_SECONDS
        )
        log(
            "Prepared: upload_id=${prepare.uploadId} block_size=${qqBotFormatSize(prepare.blockSize.toLong())} " +
                "parts=${prepare.parts.size} concurrency=$maxConcurrent"
        )
        // Asal asyncio.Semaphore(maxConcurrent) jaisa — yahan sequential
        // (OkHttp + Android par ek waqt me ek part; concurrency cap ka
        // asar sirf server-side hota hai, part order same rehta hai).
        var completed = 0
        for (part in prepare.parts) {
            uploadOnePart(chatType, targetId, file, fileSize, prepare, part, retryTimeout)
            completed++
            log("Part ${part.index}/${prepare.parts.size} done ($completed/${prepare.parts.size} total)")
        }
        log("All ${prepare.parts.size} parts uploaded, completing…")
        return complete(chatType, targetId, prepare.uploadId)
    }

    private suspend fun prepare(
        chatType: String,
        targetId: String,
        fileType: Int,
        fileName: String,
        fileSize: Long,
        hashes: Map<String, String>
    ): QQBotPrepareResult {
        val body = mapOf<String, Any?>(
            "file_type" to fileType,
            "file_name" to fileName,
            "file_size" to fileSize,
            "md5" to (hashes["md5"] ?: ""),
            "sha1" to (hashes["sha1"] ?: ""),
            "md5_10m" to (hashes["md5_10m"] ?: "")
        )
        val raw = try {
            post(chatType, targetId, "upload_prepare", body)
        } catch (e: Exception) {
            if (QQBOT_BIZ_CODE_DAILY_LIMIT.toString() in e.message.orEmpty()) {
                throw QQBotUploadDailyLimitExceededError(fileName, fileSize, e.message.orEmpty())
            }
            throw e
        }
        return qqBotParsePrepareResponse(raw)
    }

    private suspend fun uploadOnePart(
        chatType: String,
        targetId: String,
        file: File,
        fileSize: Long,
        prepare: QQBotPrepareResult,
        part: QQBotPreparePart,
        retryTimeoutSeconds: Double
    ) {
        val offset = (part.index - 1).toLong() * prepare.blockSize
        val length = minOf(
            if (part.blockSize > 0) part.blockSize else prepare.blockSize,
            (fileSize - offset).toInt()
        )
        val data = qqBotReadFileChunk(file, offset, length)
        val md5Hex = MessageDigest.getInstance("MD5").digest(data)
            .joinToString("") { "%02x".format(it) }
        putToPresignedUrl(part.presignedUrl, data, part.index, prepare.parts.size)
        partFinishWithRetry(chatType, targetId, prepare.uploadId, part.index, length, md5Hex, retryTimeoutSeconds)
    }

    private suspend fun putToPresignedUrl(url: String, data: ByteArray, partIndex: Int, totalParts: Int) {
        var lastError: Exception? = null
        for (attempt in 0..QQBOT_PART_UPLOAD_MAX_RETRIES) {
            try {
                val status = httpPut(url, data)
                if (status in 200 until 300) return
                throw RuntimeException("COS PUT returned $status")
            } catch (e: Exception) {
                lastError = e
                if (attempt < QQBOT_PART_UPLOAD_MAX_RETRIES) {
                    val wait = 1000L * (1 shl attempt)
                    log("PUT part $partIndex/$totalParts attempt ${attempt + 1} failed, retry in ${wait}ms: $e")
                    delay(wait)
                }
            }
        }
        throw RuntimeException("Part $partIndex/$totalParts upload failed after ${QQBOT_PART_UPLOAD_MAX_RETRIES + 1} attempts: $lastError")
    }

    private suspend fun partFinishWithRetry(
        chatType: String,
        targetId: String,
        uploadId: String,
        partIndex: Int,
        blockSize: Int,
        md5: String,
        retryTimeoutSeconds: Double
    ) {
        val body = mapOf<String, Any?>(
            "upload_id" to uploadId,
            "part_index" to partIndex,
            "block_size" to blockSize,
            "md5" to md5
        )
        val start = System.currentTimeMillis()
        var attempt = 0
        while (true) {
            try {
                post(chatType, targetId, "upload_part_finish", body)
                return
            } catch (e: Exception) {
                if (QQBOT_BIZ_CODE_PART_RETRYABLE.toString() !in e.message.orEmpty()) throw e
                val elapsed = (System.currentTimeMillis() - start) / 1000.0
                if (elapsed >= retryTimeoutSeconds) {
                    throw RuntimeException(
                        "upload_part_finish persistent retry timed out after " +
                            "${retryTimeoutSeconds.toInt()}s ($attempt retries): $e"
                    )
                }
                attempt++
                log("part_finish retryable error, attempt $attempt, elapsed=${elapsed.toInt()}s: $e")
                delay(QQBOT_PART_FINISH_RETRY_INTERVAL_MILLIS)
            }
        }
    }

    private suspend fun complete(chatType: String, targetId: String, uploadId: String): JsonObject {
        var lastError: Exception? = null
        for (attempt in 0..QQBOT_COMPLETE_UPLOAD_MAX_RETRIES) {
            try {
                return post(chatType, targetId, "files", mapOf("upload_id" to uploadId))
            } catch (e: Exception) {
                lastError = e
                if (attempt < QQBOT_COMPLETE_UPLOAD_MAX_RETRIES) {
                    delay(QQBOT_COMPLETE_UPLOAD_BASE_DELAY_MILLIS * (1 shl attempt))
                }
            }
        }
        throw RuntimeException("complete_upload failed after ${QQBOT_COMPLETE_UPLOAD_MAX_RETRIES + 1} attempts: $lastError")
    }
}
