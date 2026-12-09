package com.hermes.agent.plugins.platforms.slack

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Slack Block Kit + mrkdwn — asal `plugins/platforms/slack/block_kit.py`
// (621 lines) + `adapter.py` ke text helpers ka Android roop.
//
// Do dishaayein:
//  - Bahar (agent → Slack): markdown ko mrkdwn me badlo (`formatSlackMessage`),
//    lamba markdown Block Kit blocks me banao (`renderSlackBlocks`).
//  - Andar (Slack → agent): rich_text blocks ko padhne layak text me
//    badlo (`extractTextFromSlackBlocks`), attachments se text nikalo.

// ── mrkdwn (agent → Slack) ──────────────────────────────────────────────

/** Asal `_SLACK_SPECIAL_MENTION_RE` — broadcast mentions (!everyone/channel/here). */
private val SLACK_SPECIAL_MENTION_RE =
    Regex("<!(?:everyone|channel|here)(?:\\|[^>\\n]*)?>", RegexOption.IGNORE_CASE)

/** Asal `_SLACK_MRKDWN_LINK_RE` — autolink `<scheme:target|label>`. */
private val SLACK_MRKDWN_LINK_RE = Regex("<([a-zA-Z][a-zA-Z0-9+.\\-]*:[^>|]+)(?:\\|([^>]+))?>")

/** Asal `_SLACK_ENTITY_LABEL_RE` — `<@U…|name>` se label hatao. */
private val SLACK_ENTITY_LABEL_RE = Regex("<([@#!][^>|]*)\\|[^>]*>")

/** Asal `_SLACK_FENCED_CODE_RE` — fenced code block. */
private val SLACK_FENCED_CODE_RE = Regex("(?<!`)\\n*```[ \\t]*\\n?(.*?)\\n?[ \\t]*```\\n*(?!`)", RegexOption.DOT_MATCHES_ALL)

/** Asal `_SLACK_INLINE_CODE_RE` — inline code. */
private val SLACK_INLINE_CODE_RE = Regex("`([^`\\n]+)`")

/** Asal `_SLACK_DATE_RE` — `<!date^ts^format^url|fallback>`. */
private val SLACK_DATE_RE = Regex("<!date\\^([^>|]*)(?:\\|([^>]*))?>")

/** Asal `_SLACK_PERMALINK_RE` — permalink ko tail me badlo. */
private val SLACK_PERMALINK_RE = Regex("https?://[^\\s/]+/(archives/[A-Za-z0-9]+/p\\d+)(?:\\?[^\\s)]*)?")

/** Asal `_SLACK_INLINE_STYLE_RE` — `*bold*` / `_ital*` / `~strike~`. */
private val SLACK_INLINE_STYLE_RE = Regex("([*_~])([^\\n]+?)\\1")

/** Asal `_SLACK_HTML_ENTITY_RE` — `&amp;` / `&lt;` / `&gt;`. */
private val SLACK_HTML_ENTITY_RE = Regex("&(amp|lt|gt);")
private val SLACK_HTML_ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">")

/** Asal `_TABLE_SEPARATOR_RE` — GFM table separator line. */
private val SLACK_TABLE_SEPARATOR_RE =
    Regex("^\\s*\\|?\\s*:?-+:?\\s*(?:\\|\\s*:?-+:?\\s*){1,}\\|?\\s*$")

/** Asal `_disp_width` — East-Asian Wide/Full-width chars 2 gino. */
fun slackDisplayWidth(s: String): Int {
    var width = 0
    for (ch in s) {
        val block = Character.UnicodeBlock.of(ch)
        width += if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
        ) 2 else 1
    }
    return width
}

private fun slackPad(cell: String, width: Int): String =
    cell + " ".repeat(maxOf(slackDisplayWidth(cell).let { width - it }, 0))

private fun slackSplitTableRow(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.substring(1)
    if (s.endsWith("|")) s = s.substring(0, s.length - 1)
    return s.split("|").map { it.trim() }
}

private fun slackIsTableRow(line: String): Boolean {
    val stripped = line.trim()
    return stripped.isNotEmpty() && "|" in stripped
}

private fun slackAlignTable(rows: List<String>): List<String> {
    if (rows.size < 2) return rows
    val parsed = rows.map { slackSplitTableRow(it) }.toMutableList()
    val nCols = parsed.maxOf { it.size }
    for (i in parsed.indices) {
        while (parsed[i].size < nCols) parsed[i] = parsed[i] + ""
    }
    parsed[1] = List(nCols) { "---" }
    val widths = (0 until nCols).map { c -> parsed.maxOf { slackDisplayWidth(it[c]) } }
    return parsed.mapIndexed { idx, row ->
        val cells = row.mapIndexed { c, cell ->
            if (idx == 1) "-".repeat(widths[c]) else slackPad(cell, widths[c])
        }
        "| " + cells.joinToString(" | ") + " |"
    }
}

/**
 * Asal `_wrap_markdown_tables` — GFM pipe tables ko ``` fence me lapeto
 * aur columns align karo; pehle se fenced tables ko chhodo.
 */
fun wrapSlackMarkdownTables(text: String): String {
    if (text.isEmpty() || "|" !in text || "-" !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var inFence = false
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.trimStart().startsWith("```")) {
            inFence = !inFence
        } else if (!inFence && "|" in line && i + 1 < lines.size &&
            SLACK_TABLE_SEPARATOR_RE.matches(lines[i + 1])
        ) {
            val block = mutableListOf(line, lines[i + 1])
            var j = i + 2
            while (j < lines.size && slackIsTableRow(lines[j])) {
                block.add(lines[j])
                j++
            }
            out.add("```")
            out.addAll(slackAlignTable(block))
            out.add("```")
            i = j
            continue
        }
        out.add(line)
        i++
    }
    return out.joinToString("\n")
}

/** Asal `_unescape_slack_entities` — `&amp;`/`&lt;`/`&gt;` wapas. */
fun unescapeSlackEntities(text: String): String =
    SLACK_HTML_ENTITY_RE.replace(text) { SLACK_HTML_ENTITIES[it.groupValues[1]] ?: it.value }

/**
 * Asal `_normalize_slack_text_for_dedupe` — flat text ko rendered rich
 * text se compare karne layak canonical roop me badlo.
 */
fun normalizeSlackTextForDedupe(text: String, botUid: String = ""): String {
    var canonical = text
    canonical = unescapeSlackEntities(canonical)
    canonical = SLACK_MRKDWN_LINK_RE.replace(canonical) { match ->
        val url = match.groupValues[1]
        val label = match.groupValues[2]
        if (label.isNotEmpty() && label != url) "$label ($url)" else url
    }
    canonical = SLACK_DATE_RE.replace(canonical) { match ->
        val fallback = match.groupValues[2]
        if (fallback.isNotEmpty()) fallback
        else {
            val parts = match.groupValues[1].split("^")
            if (parts.size > 2) parts[2] else ""
        }
    }
    canonical = SLACK_PERMALINK_RE.replace(canonical, "$1")
    canonical = SLACK_ENTITY_LABEL_RE.replace(canonical, "<${"$1"}>")
    if (botUid.isNotEmpty()) canonical = canonical.replace("<@$botUid>", "")
    canonical = SLACK_FENCED_CODE_RE.replace(canonical, "$1")
    canonical = SLACK_INLINE_CODE_RE.replace(canonical, "$1")
    while (true) {
        val unstyled = SLACK_INLINE_STYLE_RE.replace(canonical, "$2")
        if (unstyled == canonical) break
        canonical = unstyled
    }
    return canonical.replace(Regex("\\s+"), " ").trim()
}

/**
 * Asal `format_message` — standard markdown ko Slack mrkdwn me badlo.
 * Tables pehle fence hoti hain; code baad ke pass se bachaya jata hai;
 * broadcast mentions escape hote hain (bot @channel ping na kare).
 */
fun formatSlackMessage(content: String): String {
    if (content.isEmpty()) return content
    var text = wrapSlackMarkdownTables(content)
    val placeholders = mutableMapOf<String, String>()
    var counter = 0
    fun stash(value: String): String {
        val key = "\u0000SL${counter++}\u0000"
        placeholders[key] = value
        return key
    }
    // Broadcast mentions escape karo — pehle, taaki baad me na badle.
    text = SLACK_SPECIAL_MENTION_RE.replace(text) { it.value.replace("<", "&lt;", ignoreCase = false) }
    // Code fences bachao (language tag hatao — Slack use literal dikhata hai).
    val fenceRe = Regex("```[^\\n]*\\n[\\s\\S]*?```|```[^\\n]*")
    text = fenceRe.replace(text) { match ->
        var block = match.value
        if (block.startsWith("```")) {
            val firstNl = block.indexOf("\n")
            if (firstNl > 0) {
                val lang = block.substring(3, firstNl).trim()
                if (lang.isNotEmpty() && !lang.contains(" ")) block = "```" + block.substring(firstNl)
            }
        }
        stash(block)
    }
    // Inline code bachao.
    text = SLACK_INLINE_CODE_RE.replace(text) { stash(it.value) }
    // Markdown links `[t](u)` → `<u|t>`.
    val mdLinkRe = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)")
    text = mdLinkRe.replace(text) { match ->
        var url = match.groupValues[2].trim()
        if (url.startsWith("<") && url.endsWith(">")) url = url.substring(1, url.length - 1).trim()
        stash("<$url|${match.groupValues[1]}>")
    }
    // Headers `# x` → `*x*`.
    val headerRe = Regex("(?m)^(#{1,6})\\s+(.+)$")
    text = headerRe.replace(text) { match ->
        val inner = match.groupValues[2].trim().replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
        stash("*$inner*")
    }
    // Bold `**x**` → `*x*` (closing * ke pehle non-word char ho toh U+200B jodo).
    val boldRe = Regex("\\*\\*(.+?)\\*\\*")
    text = boldRe.replace(text) { match ->
        val inner = match.groupValues[1]
        val zw = if (inner.isNotEmpty() && !(inner.last().isLetterOrDigit() || inner.last() == '_')) "\u200b" else ""
        stash("*$inner$zw*")
    }
    // Italic `_x_` → `_x_` (Slack me wahi) — kuch nahi karna; strikethrough `~~x~~` → `~x~`.
    text = text.replace(Regex("~~(.+?)~~"), "~$1~")
    // HTML entities escape karo — EK regex pass me (asal jaisa): pehle se
    // maujood `&lt;`/`&gt;`/`&amp;` ko dobara escape nahi karna, warna
    // broadcast escape `&lt;` → `&amp;lt;` ban jata hai.
    text = Regex("&(?!(amp|lt|gt);)").replace(text, "&amp;")
    text = text.replace("<", "&lt;").replace(">", "&gt;")
    // Placeholders wapas lao.
    for ((key, value) in placeholders) text = text.replace(key, value)
    return text
}

// ── Block Kit: andar (Slack → agent) ─────────────────────────────────────

/** Asal `_render_slack_inline_element` — ek Block Kit inline element. */
fun renderSlackInlineElement(el: JsonObject): String {
    val elType = el["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
    fun strField(name: String): String =
        el[name]?.jsonPrimitive?.contentOrNull.orEmpty()
    when (elType) {
        "text" -> return strField("text")
        "color" -> return strField("value")
        "channel" -> return "<#${el["channel_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}>"
        "user" -> return "<@${el["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}>"
        "usergroup" -> return "<!subteam^${el["usergroup_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}>"
        "team" -> return "<!team^${el["team_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}>"
        "emoji" -> return ":${el["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}:"
        "broadcast" -> return "<!${el["range"]?.jsonPrimitive?.contentOrNull?.ifBlank { "here" }}>"
        "date" -> {
            val fallback = strField("fallback")
            if (fallback.isNotEmpty()) return fallback
        }
    }
    val url = strField("url")
    val label = strField("text").ifBlank { strField("fallback") }
    if (url.isEmpty() && elType == "message_mention") {
        val path = slackPermalinkPath(
            el["channel_id"]?.jsonPrimitive?.contentOrNull,
            el["message_ts"]?.jsonPrimitive?.contentOrNull
        )
        if (path.isNotEmpty()) return if (label.isNotEmpty() && label != path) "$label ($path)" else path
    }
    if (url.isNotEmpty()) return if (label.isNotEmpty() && label != url) "$label ($url)" else url
    return label
}

private fun renderSlackInlineElements(elements: JsonArray): String =
    elements.joinToString("") { el ->
        if (el is JsonObject) renderSlackInlineElement(el) else ""
    }

/** Asal `_collect_slack_table_cell_text` — table cell ke text leaves. */
fun collectSlackTableCellText(value: JsonElement): String {
    val parts = mutableListOf<String>()
    fun visit(node: JsonElement) {
        when (node) {
            is JsonArray -> node.forEach { visit(it) }
            is JsonObject -> {
                val text = node["text"]?.jsonPrimitive?.contentOrNull
                if (!text.isNullOrBlank()) parts.add(text)
                node.values.forEach { visit(it) }
            }
            else -> {}
        }
    }
    visit(value)
    return parts.joinToString(" ").trim()
}

/** Asal `_render_slack_table_block` — pasted table ko `cell | cell` lines. */
fun renderSlackTableBlock(block: JsonObject, maxChars: Int = SLACK_TABLE_MAX_CHARS): String {
    val rows = block["rows"]?.jsonArray ?: return ""
    val lines = mutableListOf<String>()
    for (row in rows) {
        if (row !is JsonArray) continue
        val rendered = row.joinToString(" | ") { collectSlackTableCellText(it) }
        if (rendered.trim(' ', '|').isNotEmpty()) lines.add(rendered)
    }
    var text = lines.joinToString("\n")
    if (text.isEmpty()) return ""
    if (text.length > maxChars) text = text.take(maxChars - 20).trimEnd() + "\n[table truncated]"
    return text
}

/**
 * Asal `_extract_text_from_slack_blocks` — `rich_text` blocks ko padhne
 * layak lines me badlo (quotes, lists, code); `table` blocks pipe rows.
 */
fun extractTextFromSlackBlocks(blocks: JsonArray?): String {
    if (blocks == null || blocks.isEmpty()) return ""
    val parts = mutableListOf<String>()
    fun appendLine(text: String, quoteDepth: Int = 0, bullet: String = "") {
        if (text.isBlank()) return
        val prefix = if (quoteDepth > 0) ">".repeat(quoteDepth) + " " else ""
        parts.add("$prefix$bullet${text.trimEnd()}")
    }
    fun walkElements(elements: JsonArray, quoteDepth: Int = 0, bullet: String = "") {
        for (elem in elements) {
            if (elem !is JsonObject) continue
            val elemType = elem["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            when (elemType) {
                "rich_text_section" -> appendLine(
                    renderSlackInlineElements(elem["elements"]?.jsonArray ?: JsonArray(emptyList())),
                    quoteDepth, bullet
                )
                "rich_text_quote" -> walkElements(
                    elem["elements"]?.jsonArray ?: JsonArray(emptyList()), quoteDepth + 1
                )
                "rich_text_list" -> {
                    val style = elem["style"]?.jsonPrimitive?.contentOrNull
                    val items = elem["elements"]?.jsonArray ?: JsonArray(emptyList())
                    items.forEachIndexed { idx, item ->
                        val itemBullet = if (style == "bullet") "• " else "${idx + 1}. "
                        if (item is JsonObject) {
                            walkElements(
                                JsonArray(listOf(item)), quoteDepth, itemBullet
                            )
                        }
                    }
                }
                "rich_text_preformatted" -> {
                    val codeLines = (elem["elements"]?.jsonArray ?: JsonArray(emptyList())).mapNotNull { child ->
                        if (child !is JsonObject) return@mapNotNull null
                        if (child["type"]?.jsonPrimitive?.contentOrNull == "rich_text_section") {
                            renderSlackInlineElements(child["elements"]?.jsonArray ?: JsonArray(emptyList()))
                        } else {
                            renderSlackInlineElements(JsonArray(listOf(child)))
                        }
                    }.filter { it.isNotEmpty() }
                    val codeText = codeLines.joinToString("\n")
                    if (codeText.isNotEmpty()) {
                        val lang = elem["language"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        appendLine("```$lang\n$codeText\n```", quoteDepth, bullet)
                    }
                }
                else -> appendLine(renderSlackInlineElements(JsonArray(listOf(elem))), quoteDepth, bullet)
            }
        }
    }
    for (block in blocks) {
        if (block !is JsonObject) continue
        when (block["type"]?.jsonPrimitive?.contentOrNull) {
            "rich_text" -> walkElements(block["elements"]?.jsonArray ?: JsonArray(emptyList()))
            "table" -> {
                val tableText = renderSlackTableBlock(block)
                if (tableText.isNotEmpty()) parts.add(tableText)
            }
        }
    }
    return parts.joinToString("\n")
}

/** Asal `_extract_text_from_slack_attachments` — legacy attachments se text. */
fun extractTextFromSlackAttachments(attachments: List<SlackAttachment>): String {
    if (attachments.isEmpty()) return ""
    val lines = mutableListOf<String>()
    for (att in attachments) {
        if (att.isMsgUnfurl) continue
        val got = mutableListOf<String>()
        att.pretext?.takeIf { it.isNotBlank() }?.let { got.add(it) }
        att.title?.takeIf { it.isNotBlank() }?.let { got.add(it) }
        att.text?.takeIf { it.isNotBlank() }?.let { got.add(it) }
        for (field in att.fields) {
            field.title?.takeIf { it.isNotBlank() }?.let { got.add(it) }
            field.value?.takeIf { it.isNotBlank() }?.let { got.add(it) }
        }
        val blockText = att.blocks?.let { extractTextFromSlackBlocks(it) }.orEmpty()
        if (blockText.isNotBlank()) got.add(blockText)
        if (got.isEmpty()) att.fallback?.takeIf { it.isNotBlank() }?.let { got.add(it) }
        lines.addAll(got)
    }
    return lines.filter { it.isNotBlank() }.joinToString("\n").trim()
}

/**
 * Asal `_extract_additional_text_from_slack_blocks` — rich-text content
 * jo primary_text me pehle se nahi hai, use jodo (duplicate chhodo).
 */
fun extractAdditionalTextFromSlackBlocks(blocks: JsonArray?, primaryText: String, botUid: String = ""): String {
    val primary = normalizeSlackTextForDedupe(primaryText, botUid)
    val primaryFenced = SLACK_FENCED_CODE_RE.findAll(primaryText)
        .map { normalizeSlackTextForDedupe(it.value, botUid) }.toSet()
    val parts = mutableListOf<String>()
    for (block in blocks ?: JsonArray(emptyList())) {
        if (block !is JsonObject) continue
        val blockType = block["type"]?.jsonPrimitive?.contentOrNull
        if (blockType == "table") {
            val tableText = renderSlackTableBlock(block)
            if (tableText.isNotEmpty()) parts.add(tableText)
            continue
        }
        if (blockType != "rich_text") continue
        for (element in block["elements"]?.jsonArray ?: JsonArray(emptyList())) {
            if (element !is JsonObject) continue
            val elementType = element["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val rendered = extractTextFromSlackBlocks(
                JsonArray(listOf(buildJsonObject {
                    put("type", "rich_text")
                    put("elements", JsonArray(listOf(element)))
                }))
            ).trim()
            if (rendered.isEmpty()) continue
            val normalized = normalizeSlackTextForDedupe(rendered, botUid)
            val isDuplicate = if (elementType == "rich_text_preformatted") {
                normalized in primaryFenced
            } else {
                normalized == primary || normalized in primary
            }
            if (normalized.isNotEmpty() && !isDuplicate) parts.add(rendered)
        }
    }
    return parts.joinToString("\n")
}

/** Asal `_serialize_slack_blocks_for_agent` — non-rich_text blocks ka compact JSON dump. */
fun serializeSlackBlocksForAgent(blocks: JsonArray?, maxChars: Int = 6000): String {
    val inspectable = (blocks ?: JsonArray(emptyList())).filterIsInstance<JsonObject>()
        .filter { it["type"]?.jsonPrimitive?.contentOrNull !in setOf("rich_text", "table") }
    if (inspectable.isEmpty()) return ""
    val scalarKeys = setOf(
        "type", "block_id", "action_id", "style", "dispatch_action",
        "optional", "multiple", "emoji"
    )
    val recursiveKeys = setOf(
        "text", "title", "description", "label", "placeholder", "accessory",
        "fields", "elements", "options", "option_groups", "confirm", "submit", "close", "hint"
    )
    fun sanitize(value: JsonElement): JsonElement? {
        return when (value) {
            is JsonArray -> {
                val cleaned = value.mapNotNull { sanitize(it) }
                    .filter { it !is JsonObject || it.isNotEmpty() }
                JsonArray(cleaned)
            }
            is JsonObject -> {
                val out = mutableMapOf<String, JsonElement>()
                for ((key, item) in value) {
                    if (key in scalarKeys) {
                        out[key] = item
                    } else if (key in recursiveKeys) {
                        val cleaned = sanitize(item)
                        if (cleaned != null && cleaned != JsonNull &&
                            cleaned !is JsonObject || (cleaned is JsonObject && cleaned.isNotEmpty())
                        ) {
                            if (cleaned is JsonArray && cleaned.isEmpty()) continue
                            out[key] = cleaned
                        }
                    }
                }
                JsonObject(out)
            }
            is JsonPrimitive -> value
            else -> JsonPrimitive(value.toString())
        }
    }
    val payload = try {
        SlackJson.encodeToString(
            JsonArray.serializer(),
            JsonArray(inspectable.mapNotNull { sanitize(it) })
        )
    } catch (e: Exception) {
        inspectable.toString()
    }
    val elided = if (payload.length > maxChars) payload.take(maxChars) + "…[truncated]" else payload
    return "[Slack Block Kit payload for this message]\n```json\n$elided\n```"
}

/** Asal `_extract_urls_from_slack_blocks` — Block Kit tree se deduped URLs. */
fun extractUrlsFromSlackBlocks(blocks: JsonArray?): List<String> {
    if (blocks == null) return emptyList()
    val found = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    fun walk(node: JsonElement) {
        when (node) {
            is JsonObject -> {
                for (key in listOf("url", "image_url", "external_url")) {
                    val value = node[key]?.jsonPrimitive?.contentOrNull
                    if (value != null && (value.startsWith("http://") || value.startsWith("https://")) &&
                        value !in seen
                    ) {
                        seen.add(value)
                        found.add(value)
                    }
                }
                node.values.forEach { walk(it) }
            }
            is JsonArray -> node.forEach { walk(it) }
            else -> {}
        }
    }
    walk(blocks)
    return found
}

/** Asal `_collect_slack_block_mentions` — Block Kit-only `<@UID>` mentions. */
fun collectSlackBlockMentions(blocks: JsonArray?): List<String> {
    if (blocks == null) return emptyList()
    val mentions = mutableListOf<String>()
    fun walk(node: JsonElement, inQuote: Boolean) {
        when (node) {
            is JsonArray -> node.forEach { walk(it, inQuote) }
            is JsonObject -> {
                val nodeType = node["type"]?.jsonPrimitive?.contentOrNull
                val quoted = inQuote || nodeType == "rich_text_quote"
                if (nodeType == "user" && !quoted) {
                    val userId = node["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (userId.isNotEmpty()) mentions.add("<@$userId>")
                }
                for (key in listOf("elements", "element")) {
                    node[key]?.let { walk(it, quoted) }
                }
            }
            else -> {}
        }
    }
    try {
        walk(blocks, false)
    } catch (e: Exception) {
        return emptyList()
    }
    return mentions
}

/** Asal `_slack_mention_detection_text` — flat text + Block Kit-only mentions. */
fun slackMentionDetectionText(event: SlackMessage): String {
    val flat = event.text.orEmpty()
    val blocks = event.blocks
    val extra = if (blocks != null) {
        collectSlackBlockMentions(blocks).filter { it !in flat }
    } else emptyList()
    return if (extra.isNotEmpty()) (flat.trim() + "\n" + extra.joinToString(" ")).trim() else flat
}

// ── Block Kit: bahar (agent → Slack) ─────────────────────────────────────

/** Asal `sanitize_blocks` — Block Kit blocks ko Slack ke limits me rakho. */
fun sanitizeSlackBlocks(blocks: List<JsonObject>?): List<JsonObject>? {
    if (blocks == null) return null
    val out = mutableListOf<JsonObject>()
    for (block in blocks) {
        val type = block["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (type.isEmpty()) continue
        val cleaned = mutableMapOf<String, JsonElement>()
        for ((key, value) in block) {
            when (value) {
                is JsonPrimitive -> {
                    val text = value.contentOrNull
                    if (text != null && text.length > 3000) {
                        cleaned[key] = JsonPrimitive(text.take(3000))
                    } else {
                        cleaned[key] = value
                    }
                }
                else -> cleaned[key] = value
            }
        }
        out.add(JsonObject(cleaned))
        if (out.size >= 50) break
    }
    return out.ifEmpty { null }
}

/** Markdown ki ek line se inline Block Kit elements banao (asal `_inline_elements`). */
fun slackInlineElements(text: String): JsonArray {
    val elements = mutableListOf<JsonElement>()
    val linkRe = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)")
    val boldRe = Regex("\\*\\*(.+?)\\*\\*")
    val codeRe = Regex("`([^`]+)`")
    val mentionRe = Regex("<@([A-Z0-9]+)>")
    val combined = Regex(
        "(\\[[^\\]]+\\]\\([^)]+\\))|(\\*\\*.+?\\*\\*)|(`[^`]+`)|(<@[A-Z0-9]+>)"
    )
    var lastEnd = 0
    for (match in combined.findAll(text)) {
        if (match.range.first > lastEnd) {
            val plain = text.substring(lastEnd, match.range.first)
            if (plain.isNotEmpty()) {
                elements.add(buildJsonObject {
                    put("type", "text")
                    put("text", plain)
                })
            }
        }
        val token = match.value
        when {
            token.startsWith("[") -> {
                val m = linkRe.find(token)
                if (m != null) {
                    elements.add(buildJsonObject {
                        put("type", "link")
                        put("url", m.groupValues[2])
                        put("text", m.groupValues[1])
                    })
                }
            }
            token.startsWith("**") -> {
                val m = boldRe.find(token)
                elements.add(buildJsonObject {
                    put("type", "text")
                    put("text", m?.groupValues?.getOrNull(1) ?: token)
                    put("style", buildJsonObject { put("bold", true) })
                })
            }
            token.startsWith("`") -> {
                val m = codeRe.find(token)
                elements.add(buildJsonObject {
                    put("type", "text")
                    put("text", m?.groupValues?.getOrNull(1) ?: token)
                    put("style", buildJsonObject { put("code", true) })
                })
            }
            token.startsWith("<@") -> {
                val m = mentionRe.find(token)
                elements.add(buildJsonObject {
                    put("type", "user")
                    put("user_id", m?.groupValues?.getOrNull(1) ?: "")
                })
            }
        }
        lastEnd = match.range.last + 1
    }
    if (lastEnd < text.length) {
        val plain = text.substring(lastEnd)
        if (plain.isNotEmpty()) {
            elements.add(buildJsonObject {
                put("type", "text")
                put("text", plain)
            })
        }
    }
    if (elements.isEmpty()) {
        elements.add(buildJsonObject {
            put("type", "text")
            put("text", text)
        })
    }
    return JsonArray(elements)
}

private fun slackRichTextSection(text: String): JsonObject = buildJsonObject {
    put("type", "rich_text_section")
    put("elements", slackInlineElements(text))
}

private fun slackRichTextBlock(elements: List<JsonObject>): JsonObject = buildJsonObject {
    put("type", "rich_text")
    put("elements", JsonArray(elements))
}

private fun slackSectionBlock(text: String): JsonObject = buildJsonObject {
    put("type", "section")
    put("text", buildJsonObject {
        put("type", "mrkdwn")
        put("text", formatSlackMessage(text))
    })
}

private fun slackDividerBlock(): JsonObject = buildJsonObject { put("type", "divider") }

private fun slackHeaderBlock(text: String): JsonObject = buildJsonObject {
    put("type", "header")
    put("text", buildJsonObject {
        put("type", "plain_text")
        put("text", text.take(150))
        put("emoji", true)
    })
}

private fun slackPreformattedBlock(text: String): JsonObject = buildJsonObject {
    put("type", "rich_text")
    put("elements", JsonArray(listOf(buildJsonObject {
        put("type", "rich_text_preformatted")
        put("elements", JsonArray(listOf(slackRichTextSection(text))))
    })))
}

private fun slackQuoteBlock(lines: List<String>): JsonObject = buildJsonObject {
    put("type", "rich_text")
    put("elements", JsonArray(listOf(buildJsonObject {
        put("type", "rich_text_quote")
        put("elements", JsonArray(lines.map { slackRichTextSection(it) }))
    })))
}

/**
 * Asal `render_blocks` — markdown ko Block Kit blocks me badlo.
 * Headers → header block, code fences → preformatted, quotes → quote,
 * lists → rich_text_list, tables → rich_text table, baaki → section.
 * `mrkdwn_fn` se section text mrkdwn me badla jata hai.
 */
fun renderSlackBlocks(markdown: String): List<JsonObject>? {
    if (markdown.isBlank()) return null
    val blocks = mutableListOf<JsonObject>()
    val lines = markdown.split("\n")
    var i = 0
    var para = mutableListOf<String>()
    fun flushPara() {
        if (para.isEmpty()) return
        val text = para.joinToString("\n").trim()
        para = mutableListOf()
        if (text.isNotEmpty()) blocks.add(slackSectionBlock(text))
    }
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            trimmed.startsWith("```") -> {
                flushPara()
                val lang = trimmed.removePrefix("```").trim()
                val code = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    code.add(lines[i])
                    i++
                }
                val codeText = code.joinToString("\n")
                blocks.add(
                    if (lang.isNotEmpty()) slackPreformattedBlock(codeText)
                    else slackPreformattedBlock(codeText)
                )
            }
            trimmed.startsWith("# ") || trimmed.startsWith("## ") -> {
                flushPara()
                blocks.add(slackHeaderBlock(trimmed.trimStart('#').trim()))
            }
            trimmed == "---" || trimmed == "***" -> {
                flushPara()
                blocks.add(slackDividerBlock())
            }
            trimmed.startsWith("> ") -> {
                flushPara()
                val quote = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith("> ")) {
                    quote.add(lines[i].trimStart().removePrefix("> ").trim())
                    i++
                }
                blocks.add(slackQuoteBlock(quote))
                continue
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") ||
                Regex("^\\d+\\.\\s").containsMatchIn(trimmed) -> {
                flushPara()
                val items = mutableListOf<String>()
                val ordered = Regex("^\\d+\\.\\s").containsMatchIn(trimmed)
                while (i < lines.size) {
                    val t = lines[i].trim()
                    val isItem = t.startsWith("- ") || t.startsWith("* ") ||
                        Regex("^\\d+\\.\\s").containsMatchIn(t)
                    if (!isItem) break
                    items.add(t.replace(Regex("^(- |\\* |\\d+\\.\\s)"), ""))
                    i++
                }
                blocks.add(buildJsonObject {
                    put("type", "rich_text")
                    put("elements", JsonArray(listOf(buildJsonObject {
                        put("type", "rich_text_list")
                        put("style", if (ordered) "ordered" else "bullet")
                        put("elements", JsonArray(items.map { slackRichTextSection(it) }))
                    })))
                })
                continue
            }
            trimmed.isEmpty() -> flushPara()
            else -> para.add(line)
        }
        i++
    }
    flushPara()
    if (blocks.isEmpty()) return null
    return sanitizeSlackBlocks(blocks)
}

/** Asal `_markdown_block_payload` — native `markdown` block (12k cap). */
fun slackMarkdownBlockPayload(content: String): List<JsonObject>? {
    if (content.isBlank() || content.length > 12000) return null
    return listOf(buildJsonObject {
        put("type", "markdown")
        put("text", content)
    })
}
