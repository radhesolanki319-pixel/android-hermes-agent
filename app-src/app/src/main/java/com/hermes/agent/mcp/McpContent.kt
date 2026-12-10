package com.hermes.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64

/**
 * MCP tool-result rendering — content blocks ko model-facing text me.
 *
 * Asal: `tools/mcp_tool_content.py` (`_render_content_blocks`,
 * `_render_call_tool_result`, `_truncate_mcp_text_result`,
 * `_strip_reserved_meta_keys`, `_render_mcp_resource_block`,
 * `_render_mcp_dropped_block_notice`, `_cache_mcp_image_block`,
 * `_cache_mcp_audio_block`) + `tools/mcp_tool_handlers.py`
 * (`_render_call_tool_result`, `_error_result_text`,
 * `_content_dual_emits_structured`).
 *
 * Niyam (asal se):
 * - Text seedha; image/audio blocks cache hokar `MEDIA:<path>` tag
 *   bante hain (media cache seam — gateway ka cache, na ho toh marker);
 * - resource blocks materialize hote hain, kabhi chhup kar drop nahi;
 * - unsupported block par inline drop notice (kimi-code#3227);
 * - `structuredContent` tab bhi milta hai jab text me uski JSON copy
 *   na ho (dual-emit drop, kimi-code#3234); khaali text par
 *   `structuredContent` hi `result` banta hai;
 * - `_meta` se protocol-reserved keys hat ti hain (kimi-code#2600);
 * - ek text payload par hard cap 2,000,000 chars (40% head / 60% tail).
 */

/** Ek MCP text payload par hard ceiling (asal 2,000,000 chars). */
const val MCP_HARD_RESULT_CAP_CHARS: Int = 2_000_000

/** Ek decoded resource block par cap (asal 50 MiB). */
const val MCP_RESOURCE_MAX_BYTES: Int = 50 * 1024 * 1024

/** Native image attach ki seema (asal 4 per result, 16 candidates). */
const val MCP_NATIVE_IMAGE_MAX: Int = 4
const val MCP_NATIVE_IMAGE_CANDIDATES: Int = 16

private val mcpContentJson = Json { ignoreUnknownKeys = true }

/**
 * Lamba text head/tail me kaato — 40% head / 60% tail (asal
 * `truncate_head_tail` ka shape; spillover layer ke liye data bachta hai).
 */
fun truncateHeadTail(text: String, maxChars: Int = MCP_HARD_RESULT_CAP_CHARS): String {
    if (text.length <= maxChars) return text
    val headChars = (maxChars * 0.4).toInt()
    val tailChars = maxChars - headChars
    val marker = "\n... [truncated ${text.length - maxChars} chars] ...\n"
    val head = text.take(headChars)
    val tail = text.takeLast(tailChars)
    return head + marker + tail
}

/** Ek MCP text payload ko hard-cap karo (asal `_truncate_mcp_text_result`). */
fun truncateMcpTextResult(text: String, maxChars: Int = MCP_HARD_RESULT_CAP_CHARS): String {
    return truncateHeadTail(text, maxChars)
}

/**
 * Protocol-reserved `_meta` key? (asal `_is_reserved_mcp_meta_key`,
 * kimi-code#2600): `modelcontextprotocol` ya `mcp` label ke baad kam se
 * kam ek aur label ho (slash se pehle). Trailing vendor namespace
 * (`com.example.mcp/...`) reserved nahi hai.
 */
fun isReservedMcpMetaKey(key: String): Boolean {
    val slash = key.indexOf("/")
    if (slash <= 0) return false
    val labels = key.substring(0, slash).split(".")
    return labels.withIndex().any { (i, label) ->
        (label == "modelcontextprotocol" || label == "mcp") && i < labels.size - 1
    }
}

/** `_meta` se reserved keys hatao; kuch na bache toh null. */
fun stripReservedMetaKeys(meta: JsonObject?): JsonObject? {
    if (meta == null) return null
    val out = meta.entries.filter { (k, _) -> !isReservedMcpMetaKey(k) }
        .associate { (k, v) -> k to v }
    return if (out.isEmpty()) null else JsonObject(out)
}

/** MIME string ka `type/subtype` (parameters hatakar, lowercase). */
fun baseMime(mimeType: String?): String {
    return (mimeType ?: "").substringBefore(";").trim().lowercase()
}

/** MCP image MIME → file extension (`.png` fallback). */
fun mcpImageExtensionForMimeType(mimeType: String): String {
    return when (baseMime(mimeType)) {
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/png" -> ".png"
        "image/gif" -> ".gif"
        "image/webp" -> ".webp"
        "image/svg+xml" -> ".svg"
        "image/bmp" -> ".bmp"
        else -> ".png"
    }
}

/** Audio MIME → extension (WAV map, warna guess). */
fun mcpAudioExtensionForMimeType(mimeType: String): String {
    return when (baseMime(mimeType)) {
        "audio/wav", "audio/x-wav", "audio/wave" -> ".wav"
        "audio/mpeg", "audio/mp3" -> ".mp3"
        "audio/ogg" -> ".ogg"
        "audio/mp4", "audio/aac" -> ".m4a"
        "audio/flac" -> ".flac"
        else -> ".ogg"
    }
}

/**
 * Media cache seam — gateway ka cache (asal
 * `gateway.platforms.base.cache_image_from_bytes` /
 * `cache_audio_from_bytes` / `cache_document_from_bytes`).
 * Na ho toh (cron bina gateway ke) marker lautata hai.
 */
interface McpMediaCache {
    /** Bytes cache karo → path, ya null (cache nahi ho paya). */
    fun cacheImage(bytes: ByteArray, extension: String): String?
    fun cacheAudio(bytes: ByteArray, extension: String): String?
    fun cacheDocument(bytes: ByteArray, filename: String): String?
}

/** Base64 decode karo — cap se pehle b64 lambai, baad me decoded size. */
fun decodeBlockBase64(
    data: String?,
    capWhat: String? = null,
): Pair<ByteArray?, String> {
    if (data == null) return null to ""
    val maxB64Chars = MCP_RESOURCE_MAX_BYTES * 4 / 3 + 4
    if (capWhat != null && data.length > maxB64Chars) {
        return null to "[MCP $capWhat too large to cache: ~${data.length * 3 / 4} bytes]"
    }
    val bytes = try {
        Base64.getDecoder().decode(data)
    } catch (e: IllegalArgumentException) {
        return null to ""
    }
    if (capWhat != null && bytes.size > MCP_RESOURCE_MAX_BYTES) {
        return null to "[MCP $capWhat too large to cache: ${bytes.size} bytes]"
    }
    return bytes to ""
}

/** Image block cache karo → `MEDIA:<path>` tag (fail par khaali/marker). */
fun cacheMcpImageBlock(block: McpContentBlock.Image, mediaCache: McpMediaCache?): String {
    val (bytes, err) = decodeBlockBase64(block.data, capWhat = "image")
    if (bytes == null) return err
    val cache = mediaCache ?: return ""
    val path = cache.cacheImage(bytes, mcpImageExtensionForMimeType(block.mimeType)) ?: return ""
    return "MEDIA:$path"
}

/** Audio block cache karo → `MEDIA:<path>` tag. */
fun cacheMcpAudioBlock(block: McpContentBlock.Audio, mediaCache: McpMediaCache?): String {
    val (bytes, err) = decodeBlockBase64(block.data, capWhat = "audio resource")
    if (bytes == null) return err
    val cache = mediaCache ?: return ""
    val path = cache.cacheAudio(bytes, mcpAudioExtensionForMimeType(block.mimeType)) ?: return ""
    return "MEDIA:$path"
}

/** URI se safe display filename (asal `_mcp_resource_filename`). */
fun mcpResourceFilename(uri: String, mimeType: String): String {
    var name = ""
    try {
        val path = uri.substringBefore("?").substringBefore("#")
        name = path.substringAfterLast("/")
    } catch (e: Exception) {
        name = ""
    }
    name = name.filter { it.code >= 0x20 && it.code != 0x7f }.trim()
    if (name.length > 150) {
        val dot = name.lastIndexOf(".")
        name = if (dot > 0 && name.length - dot - 1 in 1..12) {
            name.substring(0, 150 - (name.length - dot)) + name.substring(dot)
        } else {
            name.take(150)
        }
    }
    if (name.isEmpty() || name == "." || name == "..") {
        val ext = when (baseMime(mimeType)) {
            "text/plain" -> ".txt"
            "text/html" -> ".html"
            "application/json" -> ".json"
            "application/pdf" -> ".pdf"
            else -> ".bin"
        }
        name = "resource$ext"
    }
    return name
}

/** Unsupported block ka inline notice (asal kimi-code#3227). */
fun renderMcpDroppedBlockNotice(block: McpContentBlock.Unknown): String {
    val details = mutableListOf("type=${block.type}")
    block.mimeType?.let { details.add("mimeType=$it") }
    block.uri?.let { details.add("uri=$it") }
    block.size?.let { details.add("size=$it") }
    block.name?.let { details.add("name=$it") }
    return "[MCP content dropped: unsupported block (${details.joinToString(", ")})]"
}

/**
 * Resource block render karo (asal `_render_mcp_resource_block`):
 * link → URI + read_resource pointer (fetch yahi nahi hota); embedded
 * text → text; embedded blob → decode karke document cache me.
 */
fun renderMcpResourceBlock(
    block: McpContentBlock,
    serverName: String,
    mediaCache: McpMediaCache?,
): String {
    when (block) {
        is McpContentBlock.ResourceLink -> {
            if (block.uri.isEmpty()) return ""
            val details = buildString {
                append("uri=${block.uri}")
                if (block.name.isNotEmpty()) append(", name=${block.name}")
                if (block.mimeType.isNotEmpty()) append(", mimeType=${block.mimeType}")
            }
            val reader = if (serverName.isNotEmpty()) {
                mcpPrefixedToolName(serverName, "read_resource")
            } else {
                "the MCP server's read_resource tool"
            }
            return "[MCP resource link: $details — fetch it with $reader]"
        }
        is McpContentBlock.EmbeddedResource -> {
            if (block.text != null) return block.text
            val blob = block.blob ?: return ""
            val (bytes, err) = decodeBlockBase64(
                blob, capWhat = "embedded resource",
            )
            if (bytes == null) {
                return err.ifEmpty { "[MCP embedded resource could not be decoded: ${block.mimeType.ifEmpty { block.uri }}]" }
            }
            val kind = block.mimeType.ifEmpty { "unknown type" }
            val cache = mediaCache
            if (cache == null) {
                return "[MCP embedded resource received (${bytes.size} bytes, $kind) but document cache unavailable in this process]"
            }
            val path = cache.cacheDocument(bytes, mcpResourceFilename(block.uri, block.mimeType))
                ?: return "[MCP embedded resource could not be cached: ${block.mimeType.ifEmpty { block.uri }}]"
            return "[MCP resource saved to $path ($kind, ${bytes.size} bytes) — read it with read_file or terminal tools]"
        }
        else -> return ""
    }
}

/** Content blocks → (text, usableParts, imagePaths) — asal `_render_content_blocks`. */
fun renderContentBlocks(
    result: McpCallToolResult,
    serverName: String,
    mediaCache: McpMediaCache?,
): Triple<String, Int, List<String>> {
    val parts = mutableListOf<String>()
    var usableParts = 0
    val imagePaths = mutableListOf<String>()
    for (block in result.content) {
        when (block) {
            is McpContentBlock.Text -> {
                parts.add(block.text)
                if (block.text.isNotBlank()) usableParts++
            }
            is McpContentBlock.Image -> {
                val tag = cacheMcpImageBlock(block, mediaCache)
                if (tag.startsWith("MEDIA:")) imagePaths.add(tag.removePrefix("MEDIA:"))
                if (tag.isNotEmpty()) {
                    parts.add(tag)
                    usableParts++
                }
            }
            is McpContentBlock.Audio -> {
                val tag = cacheMcpAudioBlock(block, mediaCache)
                if (tag.isNotEmpty()) {
                    parts.add(tag)
                    usableParts++
                }
            }
            is McpContentBlock.ResourceLink, is McpContentBlock.EmbeddedResource -> {
                val rendered = renderMcpResourceBlock(block, serverName, mediaCache)
                if (rendered.isNotEmpty()) {
                    parts.add(rendered)
                    usableParts++
                }
            }
            is McpContentBlock.Unknown -> {
                if (block.type in setOf("text", "resource", "audio", "image")) {
                    // Benign khaali render — kuch nahi.
                } else {
                    parts.add(renderMcpDroppedBlockNotice(block))
                }
            }
        }
    }
    return Triple(truncateMcpTextResult(parts.joinToString("\n")), usableParts, imagePaths)
}

/** `isError` result ke text blocks ko jodo (asal `_error_result_text`). */
fun errorResultText(result: McpCallToolResult): String {
    return result.content.filterIsInstance<McpContentBlock.Text>()
        .joinToString("") { it.text }
}

/**
 * Kya koi text block `structuredContent` ki JSON copy hai? (asal
 * `_content_dual_emits_structured` — parsed JSON se compare, whitespace/
 * key order se farak nahi padta.)
 */
fun contentDualEmitsStructured(result: McpCallToolResult, structured: JsonElement): Boolean {
    for (block in result.content) {
        if (block !is McpContentBlock.Text) continue
        try {
            val parsed = mcpContentJson.parseToJsonElement(block.text)
            if (parsed == structured) return true
        } catch (e: Exception) {
            continue
        }
    }
    return false
}

/** `structuredContent` ko cap karo — over-cap par truncated string. */
fun cappedStructuredContent(result: McpCallToolResult): JsonElement? {
    val structured = result.structuredContent ?: return null
    return try {
        val asJson = mcpContentJson.encodeToString(JsonElement.serializer(), structured)
        if (asJson.length > MCP_HARD_RESULT_CAP_CHARS) {
            JsonPrimitive(truncateMcpTextResult(asJson))
        } else {
            structured
        }
    } catch (e: Exception) {
        structured
    }
}

/**
 * `CallToolResult` → handler JSON string (asal `_render_call_tool_result`).
 * `imagePaths` (di gayi ho toh) me is call ki cached image files judti hain.
 */
fun renderCallToolResult(
    result: McpCallToolResult,
    serverName: String,
    mediaCache: McpMediaCache? = null,
    imagePaths: MutableList<String>? = null,
): String {
    if (result.isError) {
        val text = errorResultText(result).ifEmpty { "MCP tool returned an error" }
        return toolErrorJson(sanitizeError(truncateMcpTextResult(text)))
    }
    val (textResult, usableParts, cachedImages) = renderContentBlocks(result, serverName, mediaCache)
    imagePaths?.addAll(cachedImages)
    var structured = cappedStructuredContent(result)
    val meta = stripReservedMetaKeys(result.meta)
    if (structured != null && usableParts > 0 &&
        (structured is JsonPrimitive || contentDualEmitsStructured(result, structured))
    ) {
        structured = null
    }
    if (structured == null && meta == null) {
        return mcpContentJson.encodeToString(
            JsonElement.serializer(),
            buildJsonObject { put("result", textResult) },
        )
    }
    val payload = buildJsonObject {
        var hasResult = false
        if (textResult.isNotEmpty()) {
            put("result", textResult)
            hasResult = true
        }
        if (structured != null) {
            if (textResult.isNotEmpty()) {
                put("structuredContent", structured)
            } else {
                put("result", structured)
                hasResult = true
            }
        }
        if (meta != null) put("_meta", meta)
        if (!hasResult) put("result", textResult)
    }
    return try {
        mcpContentJson.encodeToString(JsonElement.serializer(), payload)
    } catch (e: Exception) {
        mcpContentJson.encodeToString(
            JsonElement.serializer(),
            buildJsonObject { put("result", textResult) },
        )
    }
}

/** Handler-style error JSON — asal `registry.tool_error` ka roop. */
fun toolErrorJson(message: String): String {
    return mcpContentJson.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("success", false)
            put("error", message)
        },
    )
}

/** Handler-style success JSON. */
fun toolOkJson(text: String): String {
    return mcpContentJson.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("success", true)
            put("result", text)
        },
    )
}
