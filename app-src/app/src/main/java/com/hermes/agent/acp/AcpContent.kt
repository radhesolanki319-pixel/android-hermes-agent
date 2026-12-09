package com.hermes.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.net.URLDecoder
import java.util.Base64

/**
 * ACP prompt blocks → Hermes/OpenAI user-content — asal `content.py` ka port.
 *
 * Niyam (asal jaisa):
 * - Sirf text ho toh jawab ek string rehta hai (slash commands aur
 *   text-only provider isi par chalte hain); media aate hi list banta hai.
 * - Resource (file link) ko padh kar text me lapeta jata hai; image ho
 *   toh data URL banta hai; binary ko chhoda jata hai.
 * - Cap 512 KiB hai — usse badi cheez ka sirf note jata hai, poora file nahi.
 */
object AcpContent {

    /** Ek resource kitna bada ho sakta hai (512 KiB — asal jaisa). */
    const val MAX_RESOURCE_BYTES = 512 * 1024

    private val textResourceMimes = setOf(
        "application/json",
        "application/javascript",
        "application/typescript",
        "application/xml",
        "application/x-yaml",
        "application/yaml",
        "application/toml",
        "application/sql",
    )

    private val imageSuffixMime = mapOf(
        ".png" to "image/png",
        ".jpg" to "image/jpeg",
        ".jpeg" to "image/jpeg",
        ".gif" to "image/gif",
        ".webp" to "image/webp",
        ".bmp" to "image/bmp",
        ".svg" to "image/svg+xml",
    )

    /** Blocks se saada text nikalo (display/commands ke liye). */
    fun extractText(prompt: List<AcpPromptBlock>): String {
        val parts = ArrayList<String>()
        for (block in prompt) {
            if (block is AcpPromptBlock.Text && block.text.isNotEmpty()) parts += block.text
        }
        return parts.joinToString("\n")
    }

    /**
     * Blocks ko OpenAI user-content me badlo: sirf text ho toh String,
     * media ho toh parts ki list. Khali prompt par khali string.
     */
    fun contentBlocksToUserContent(prompt: List<AcpPromptBlock>): Any {
        val parts = ArrayList<JsonObject>()
        val textParts = ArrayList<String>()
        for (block in prompt) {
            when (block) {
                is AcpPromptBlock.Text -> {
                    if (block.text.isNotEmpty()) {
                        parts += textPart(block.text)
                        textParts += block.text
                    }
                }
                is AcpPromptBlock.Image -> {
                    val part = imageBlockToPart(block)
                    if (part != null) parts += part
                }
                is AcpPromptBlock.Audio -> {
                    // Audio ka koi OpenAI part nahi hai — asal ki tarah
                    // use text note me badlo, taaki turn ko pata chale.
                    val label = block.uri ?: "audio"
                    val note = "[Attached audio: $label]"
                    parts += textPart(note)
                    textParts += note
                }
                is AcpPromptBlock.ResourceLink -> {
                    val newParts = resourceLinkToParts(block)
                    for (part in newParts) {
                        parts += part
                        if ((part["type"] as? JsonPrimitive)?.content == "text") {
                            textParts += (part["text"] as? JsonPrimitive)?.content ?: ""
                        }
                    }
                }
                is AcpPromptBlock.EmbeddedResource -> {
                    val newParts = embeddedResourceToParts(block)
                    for (part in newParts) {
                        parts += part
                        if ((part["type"] as? JsonPrimitive)?.content == "text") {
                            textParts += (part["text"] as? JsonPrimitive)?.content ?: ""
                        }
                    }
                }
            }
        }
        if (parts.isEmpty()) return extractText(prompt)
        if (parts.all { (it["type"] as? JsonPrimitive)?.content == "text" }) {
            return textParts.joinToString("\n")
        }
        return parts
    }

    private fun textPart(text: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("text"))
        put("text", JsonPrimitive(text))
    }

    private fun imageUrlPart(url: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("image_url"))
        put("image_url", buildJsonObject {
            put("url", JsonPrimitive(url))
        })
    }

    /** ACP image block → OpenAI image_url part (data URL ya uri). */
    fun imageBlockToPart(block: AcpPromptBlock.Image): JsonObject? {
        val data = block.data?.trim().orEmpty()
        val uri = block.uri?.trim().orEmpty()
        val mime = block.mimeType?.trim().takeIf { it?.isNotEmpty() == true } ?: "image/png"
        val url = when {
            data.isNotEmpty() -> if (data.startsWith("data:")) data else "data:$mime;base64,$data"
            uri.isNotEmpty() -> uri
            else -> return null
        }
        return imageUrlPart(url)
    }

    /** Attachment ka dikhaya naam — title, phir name, phir file naam. */
    fun resourceDisplayName(uri: String, name: String? = null, title: String? = null): String {
        val rawName = name?.trim().orEmpty()
        val rawTitle = title?.trim().orEmpty()
        if (rawTitle.isNotEmpty() && rawName.isNotEmpty() && rawTitle != rawName) {
            return "$rawTitle ($rawName)"
        }
        if (rawTitle.isNotEmpty() || rawName.isNotEmpty()) return rawTitle.ifEmpty { rawName }
        val candidate = try {
            val parsed = java.net.URI(uri)
            parsed.path ?: uri
        } catch (e: Exception) {
            uri
        }
        return File(URLDecoder.decode(candidate, "UTF-8")).name.ifEmpty { uri.ifEmpty { "resource" } }
    }

    private fun mimeMain(mimeType: String?): String =
        (mimeType ?: "").substringBefore(";").trim().lowercase()

    private fun isTextResource(mimeType: String?): Boolean {
        val mime = mimeMain(mimeType)
        return mime.startsWith("text/") || mime in textResourceMimes
    }

    private fun isImageResource(mimeType: String?): Boolean =
        mimeMain(mimeType).startsWith("image/")

    /**
     * ACP client se aaye file URI/path ko readable File me badlo.
     * Windows drive roop (`C:\...` ya `file:///C:/...`) asal ki tarah
     * `/mnt/<drive>/...` banta hai — Android par WSL mount nahi hota,
     * isliye aise path aam taur par padhe nahi jayenge; yeh sirf parse hai.
     */
    fun pathFromFileUri(uri: String): File? {
        val raw = uri.trim()
        if (raw.isEmpty()) return null
        var work = raw
        if (work.length >= 3 && work[0].isLetter() && work[1] == ':' && (work[2] == '/' || work[2] == '\\')) {
            work = "file:///" + work.replace('\\', '/')
        }
        val parsed = try {
            java.net.URI(work)
        } catch (e: Exception) {
            return null
        }
        if (parsed.scheme != null && parsed.scheme != "file") return null
        if (parsed.scheme == "file" && parsed.host != null && parsed.host !in setOf("", "localhost")) return null
        val pathText = if (parsed.scheme == "file") {
            URLDecoder.decode(parsed.path ?: "", "UTF-8")
        } else {
            URLDecoder.decode(raw, "UTF-8")
        }
        if (pathText.length >= 3 && pathText[0] == '/' && pathText[2] == ':' && pathText[1].isLetter()) {
            val drive = pathText[1]
            val rest = pathText.substring(3).trimStart('/', '\\').replace('\\', '/')
            return File("/mnt/${drive.lowercase()}/$rest")
        }
        if (pathText.length >= 2 && pathText[1] == ':' && pathText[0].isLetter()) {
            val drive = pathText[0]
            val rest = pathText.substring(2).trimStart('/', '\\').replace('\\', '/')
            return File("/mnt/${drive.lowercase()}/$rest")
        }
        return File(pathText)
    }

    /** Bytes ko text me badlo; binary (NUL wala, non-text mime) par null. */
    fun decodeTextBytes(data: ByteArray, mimeType: String?): String? {
        if (data.contains(0.toByte()) && !isTextResource(mimeType)) return null
        // Java ka UTF-8 decode galat bytes ko replacement char se badal
        // deta hai (kabhi throw nahi karta) — asal ki utf-8-sig/utf-8/
        // latin-1 kadi ka wahi natija hai. BOM ho toh hatao.
        val text = String(data, Charsets.UTF_8)
        return text.removePrefix("\uFEFF")
    }

    private fun formatResourceText(
        uri: String,
        body: String,
        name: String? = null,
        title: String? = null,
        note: String? = null,
    ): String {
        val display = resourceDisplayName(uri, name = name, title = title)
        var header = "[Attached file: $display]"
        if (note != null) header += " ($note)"
        return "$header\nURI: $uri\n\n$body"
    }

    private fun textParts(uri: String, body: String, name: String? = null, title: String? = null, note: String? = null): List<JsonObject> =
        listOf(textPart(formatResourceText(uri = uri, body = body, name = name, title = title, note = note)))

    private fun imageParts(uri: String, display: String, data: ByteArray, mime: String): List<JsonObject> {
        val header = "[Attached image: $display]" + if (uri.isNotEmpty()) "\nURI: $uri" else ""
        val base64 = Base64.getEncoder().encodeToString(data)
        return listOf(textPart(header), imageUrlPart("data:$mime;base64,$base64"))
    }

    /** Resource link → OpenAI parts (image ho toh data URL, warna inlined text). */
    fun resourceLinkToParts(block: AcpPromptBlock.ResourceLink): List<JsonObject> {
        val uri = block.uri.trim()
        if (uri.isEmpty()) return emptyList()
        val path = pathFromFileUri(uri)
        val ident = Triple(uri, block.name, block.title)
        if (path == null) {
            return textParts(
                uri = ident.first, body = "[Resource link only; Hermes cannot read non-file ACP resource URIs directly.]",
                name = ident.second, title = ident.third,
            )
        }
        val suffix = "." + path.name.substringAfterLast(".", "").lowercase()
        val imageMime = if (isImageResource(block.mimeType)) block.mimeType else imageSuffixMime[suffix]
        if (imageMime != null && isImageResource(imageMime)) {
            return try {
                val size = path.length()
                if (size > MAX_RESOURCE_BYTES) {
                    return textParts(
                        uri = uri,
                        body = "[Image too large to inline: $size bytes, cap=$MAX_RESOURCE_BYTES]",
                        name = block.name, title = block.title,
                    )
                }
                val data = path.readBytes()
                imageParts(uri, resourceDisplayName(uri, name = block.name, title = block.title), data, imageMime)
            } catch (e: Exception) {
                textParts(uri = uri, body = "[Could not read attached image: $e]", name = block.name, title = block.title)
            }
        }
        return try {
            val size = path.length()
            val data = path.readBytes().copyOf(minOf(size, MAX_RESOURCE_BYTES.toLong()).toInt())
            val text = decodeTextBytes(data, block.mimeType)
            if (text == null) {
                return textParts(
                    uri = uri,
                    body = "[Binary file omitted: $size bytes, mime=${block.mimeType ?: "unknown"}]",
                    name = block.name, title = block.title,
                )
            }
            val note = if (size > MAX_RESOURCE_BYTES) "truncated to $MAX_RESOURCE_BYTES of $size bytes" else null
            textParts(uri = uri, body = text, name = block.name, title = block.title, note = note)
        } catch (e: Exception) {
            textParts(uri = uri, body = "[Could not read attached file: $e]", name = block.name, title = block.title)
        }
    }

    /** Embedded resource → OpenAI parts (text/blob, image ho toh data URL). */
    fun embeddedResourceToParts(block: AcpPromptBlock.EmbeddedResource): List<JsonObject> {
        val uri = block.uri
        val mimeType = block.mimeType
        if (block.text != null) {
            return textParts(uri = uri, body = block.text)
        }
        val blob = block.blob ?: return emptyList()
        val data = try {
            Base64.getDecoder().decode(blob)
        } catch (e: Exception) {
            blob.toByteArray(Charsets.UTF_8)
        }
        if (isImageResource(mimeType)) {
            if (data.size > MAX_RESOURCE_BYTES) {
                return textParts(
                    uri = uri,
                    body = "[Embedded image too large to inline: ${data.size} bytes, cap=$MAX_RESOURCE_BYTES]",
                )
            }
            return imageParts(uri, resourceDisplayName(uri), data, mimeType ?: "image/png")
        }
        var body = decodeTextBytes(data.copyOf(minOf(data.size, MAX_RESOURCE_BYTES)), mimeType)
        if (body == null) {
            body = "[Binary embedded file omitted: ${data.size} bytes, mime=${mimeType ?: "unknown"}]"
        } else if (data.size > MAX_RESOURCE_BYTES) {
            body += "\n\n[Truncated to $MAX_RESOURCE_BYTES of ${data.size} bytes]"
        }
        return textParts(uri = uri, body = body)
    }
}
