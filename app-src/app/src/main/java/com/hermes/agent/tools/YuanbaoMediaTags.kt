package com.hermes.agent.tools

import java.io.File

/**
* MEDIA tag extraction — PARITY_LIST §6a (Yuanbao tools; `send_dm` ke liye).
*
* Asal roop: `gateway/platforms/base.py` ke `BasePlatformAdapter.extract_media`,
* `filter_media_delivery_paths`, `validate_media_delivery_path` + unke
* saare helpers (`_mask_protected_spans`, `_mask_json_string_media`,
* `_blank_spans`, `_delete_spans`, `_mask_media_scan_text`,
* `_deliverable_tag_spans`, `MEDIA_TAG_CLEANUP_RE`,
* `_normalize_media_tag_path`, `_terminal_sentinel_start`).
*
* Android roop ke niyam (pakka):
* - **Tag regex asal jaisa** — `MEDIA_TAG_CLEANUP_RE` (known-extension
* wale tags; `MEDIA_DELIVERY_EXTS` ki poori list, lambi extension
* pehle) akshar-ba-akshar port hua hai, `IGNORECASE` ke saath.
* Quoted/backticked path, spaced path, CJK terminators, glued-tag
* boundary (`MEDIA:` lookahead) sab waisa hi.
* - **Masking asal jaisa** — fenced code / inline code / blockquote
* spans blank hote hain (inline code me asal MEDIA tag ka exception
* samet), JSON string values me MEDIA tags blank hote hain, aur
* aakhri `<|eos|>` sentinel blank hota hai — taaki example/stored
* tag kabhi deliver na ho.
* - **Voice flag** — `[[audio_as_voice]]` ho aur extension audio ho
* (ogg/opus/mp3/m2a/wav/m4a/flac) toh hi `is_voice=true`.
* - **Path validation (default non-strict branch)** — `~` expand,
* absolute hona, symlink resolve, regular file hona, aur denied
* prefixes (`/etc`, `/proc`, `/sys`, `/dev`, `~/.ssh`) se bahar
* hona. Allowed roots (app ke apne cache/files folders) hamesha
* trusted hain.
* - **Jaani hui kami (jaan-bujh kar):** extension-less / unknown-extension
* wale tags (`MEDIA_EXTENSIONLESS_TAG_RE` + `_match_extensionless_path`
* — spaced unknown-ext path recovery) NAHI port hue — woh tags text
* me reh jate hain (asal me bhi woh "bare-path detector" ke liye
* chhode jate hain). Strict mode (`HERMES_MEDIA_DELIVERY_STRICT`),
* Docker container path translation aur remote-sandbox fetch bhi
* nahi hain — Android app me Docker/remote sandbox ka koi matlab
* nahi. `validateMediaDeliveryPath` ka `allowedRoots` param app ke
* cache/files folders se bhara jata hai (HermesApp).
*/

/** Asal `MEDIA_DELIVERY_EXTS` — deliverable extensions ki poori list. */
val MEDIA_DELIVERY_EXTS: List<String> = listOf(
".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".tiff", ".svg",
".mp4", ".mov", ".avi", ".mkv", ".webm", ".3gp",
".mp3", ".m2a", ".wav", ".ogg", ".opus", ".m4a", ".flac",
".pdf", ".docx", ".doc", ".odt", ".rtf", ".txt", ".md", ".epub",
".xlsx", ".xls", ".ods", ".csv", ".tsv", ".json", ".xml", ".yaml", ".yml",
".kmz", ".kml", ".geojson", ".gpx",
".pptx", ".ppt", ".odp", ".key",
".zip", ".tar", ".gz", ".tgz", ".bz2", ".xz", ".7z", ".rar", ".apk", ".ipa",
".html", ".htm"
)

/** Asal `_AUDIO_EXTS` — sirf in extensions par voice flag lagta hai. */
val MEDIA_AUDIO_EXTS: Set<String> = setOf(".ogg", ".opus", ".mp3", ".m2a", ".wav", ".m4a", ".flac")

/** Asal `_IMAGE_EXTS` (yuanbao_tools.py) — image wale media `send_image_file` se jate hain. */
val YUANBAO_IMAGE_EXTS: Set<String> = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")

/** Asal `_MEDIA_CJK_TERMINATORS` — MEDIA path khatm karne wale CJK nishan. */
const val MEDIA_CJK_TERMINATORS: String = "（）〈〉《》：，。；！？、\u201c\u201d\u2018\u2019"

private val MEDIA_EXT_ALTERNATION: String =
MEDIA_DELIVERY_EXTS.map { it.removePrefix(".")}.sortedByDescending { it.length}.joinToString("|")

/**
* Asal `MEDIA_TAG_CLEANUP_RE` — `re.IGNORECASE` ke saath.
* Java regex me named group `(?<path>...)` hai (Python `(?P<path>...)` ke barabar).
*/
val MEDIA_TAG_CLEANUP_RE: Regex = Regex(
"[`\"'*_]{0,3}MEDIA:\\s*" +
"(?<path>`[^`\\n]+?`|\"[^\"\\n]+?\"|'[^'\\n]+?'|" +
"(?:~/|/|[A-Za-z]:[/\\\\])\\S+?(?:[^\\S\\n]+\\S+?)*?\\.(?:$MEDIA_EXT_ALTERNATION))" +
"(?=[\\s`\"'*_,;:)\\]}\\[$MEDIA_CJK_TERMINATORS]|MEDIA:|\\.(?:\\s|$)|$)[`\"'*_]{0,3}\\.?",
RegexOption.IGNORE_CASE
)

private val FENCED_CODE_RE = Regex("```[^\\n]*\\n.*?```", setOf(RegexOption.DOT_MATCHES_ALL))
private val INLINE_CODE_RE = Regex("`[^`\\n]+`")
private val BLOCKQUOTE_RE = Regex("^>.*$", RegexOption.MULTILINE)
private val JSON_STRING_MEDIA_RE = Regex("(?<=[:,{\\[])\\s*\"((?:[^\"\\\\\\n]|\\\\.)*)\"")
private val MEDIA_BARE_PATH_RE = Regex("MEDIA:\\s*(?:~/|/|[A-Za-z]:[/\\\\])")

/** Asal `_normalize_media_tag_path` — quotes hatana + aakhri nishan kaatna. */
fun normalizeMediaTagPath(raw: String?): String {
var path = (raw?: "").trim()
if (path.length >= 2 && path.first() == path.last() && path.first() in "`\"'") {
path = path.substring(1, path.length - 1).trim()
}
path = path.trimStart('`', '"', '\'')
path = path.trimEnd('`', '"', '\'', '.', ',', ';', ':', ')', '}', ']')
return path
}

/** Asal `_blank_spans` — span ke andar newline chhod kar har char ko space banana. */
internal fun blankSpans(text: String, spans: List<Pair<Int, Int>>): String {
if (spans.isEmpty()) return text
val chars = text.toCharArray()
for ((start, end) in spans) {
for (i in start.coerceAtLeast(0) until end.coerceAtMost(chars.size)) {
if (chars[i]!= '\n') chars[i] = ' '
}
}
return chars.concatToString()
}

/** Asal `_delete_spans` — overlapping spans mila kar delete karna. */
internal fun deleteSpans(text: String, spans: List<Pair<Int, Int>>): String {
if (spans.isEmpty()) return text
val merged = mutableListOf<Pair<Int, Int>>()
for ((s, e) in spans.sortedBy { it.first}) {
if (merged.isNotEmpty() && s <= merged.last().second) {
val last = merged.removeAt(merged.lastIndex)
merged.add(last.first to maxOf(last.second, e))
} else {
merged.add(s to e)
}
}
val out = StringBuilder()
var cursor = 0
for ((s, e) in merged) {
if (s > cursor) out.append(text.substring(cursor, s.coerceAtMost(text.length)))
cursor = maxOf(cursor, e)
}
if (cursor < text.length) out.append(text.substring(cursor))
return out.toString()
}

/** Asal `_terminal_sentinel_start` — aakhri `<|eos|>` run ki shuruaat, warna -1. */
internal fun terminalSentinelStart(text: String): Int {
val sentinel = "<|eos|>"
var end = text.length
while (end > 0 && text[end - 1].isWhitespace()) end--
var start = end
while (start >= sentinel.length && text.substring(start - sentinel.length, start) == sentinel) {
start -= sentinel.length
}
return if (start < end) start else -1
}

/**
* Asal `_mask_protected_spans` — fenced code + inline code (MEDIA exception
* samet) + blockquote spans blank karna. `validate` wahi `validateMediaDeliveryPath`
* hai (inline code me asal MEDIA tag ko scannable rehne deta hai).
*/
internal fun maskProtectedSpans(content: String, validate: (String) -> String?): String {
val spans = mutableListOf<Pair<Int, Int>>()
for (m in FENCED_CODE_RE.findAll(content)) spans.add(m.range.first to m.range.last + 1)
for (m in INLINE_CODE_RE.findAll(content)) {
val start = m.range.first
if (Regex("MEDIA:\\s*$").containsMatchIn(content.substring(maxOf(0, start - 20), start))) {
continue
}
val inner = m.value.substring(1, m.value.length - 1).trim()
if (inner.uppercase().startsWith("MEDIA:")) {
val candidate = normalizeMediaTagPath(inner.substring(6))
if (candidate.isNotEmpty() && validate(candidate)!= null) continue
}
spans.add(m.range.first to m.range.last + 1)
}
for (m in BLOCKQUOTE_RE.findAll(content)) spans.add(m.range.first to m.range.last + 1)
return blankSpans(content, spans)
}

/** Asal `_mask_json_string_media` — JSON string values ke andar MEDIA tags blank karna. */
internal fun maskJsonStringMedia(content: String): String {
if (!content.contains('"') || !content.contains("MEDIA:")) return content
val spans = mutableListOf<Pair<Int, Int>>()
for (m in JSON_STRING_MEDIA_RE.findAll(content)) {
val inner = m.groupValues[1]
if (MEDIA_BARE_PATH_RE.containsMatchIn(inner)) {
val g = m.groups[1]?: continue
spans.add(g.range.first to g.range.last + 1)
}
}
return blankSpans(content, spans)
}

/** Asal `_mask_media_scan_text` — protected + JSON masking + terminal sentinel. */
internal fun maskMediaScanText(text: String, validate: (String) -> String?): String {
var masked = maskJsonStringMedia(maskProtectedSpans(text, validate))
val start = terminalSentinelStart(text)
if (start >= 0) masked = blankSpans(masked, listOf(start to text.trimEnd().length))
return masked
}

/** Asal `_deliverable_tag_spans` — masked copy par deliverable tags ke spans (+ sentinel). */
internal fun deliverableTagSpans(text: String, validate: (String) -> String?): List<Pair<Int, Int>> {
val masked = maskMediaScanText(text, validate)
val spans = MEDIA_TAG_CLEANUP_RE.findAll(masked).map { it.range.first to it.range.last + 1}.toMutableList()
val start = terminalSentinelStart(text)
if (spans.isNotEmpty() && start >= 0) spans.add(start to text.trimEnd().length)
return spans
}

/** `~` expand karna — Python `os.path.expanduser` ka chhota roop (`~/` aur `~` ke liye). */
fun expandUserPath(path: String): String {
if (path == "~") return System.getProperty("user.home")?: path
if (path.startsWith("~/")) return (System.getProperty("user.home")?: "~") + path.substring(1)
return path
}

/**
 * Asal `validate_media_delivery_path` ka default (non-strict) branch.
 * `allowedRoots` — app ke apne cache/files folders (hamesha trusted).
 * Denied prefixes asal `_MEDIA_DELIVERY_DENIED_PREFIXES` +
 * `_MEDIA_DELIVERY_DENIED_HOME_SUBPATHS` hain; `credentialRoots` ke
 * neeche asal `_ROOT_CREDENTIAL_PATHS` (.env, auth.json, sessions,
 * state.db samet) bhi denied hain — HermesApp waha profile home deta
 * hai. Ek denied prefix jo khud user ka home ho, woh nahi gina jata
 * (asal `_path_under_denied_prefix` ka home exception).
 */
fun validateMediaDeliveryPath(
    path: String,
    allowedRoots: List<String> = emptyList(),
    credentialRoots: List<String> = emptyList()
): String? {
    val candidate = normalizeMediaTagPath(path)
    if (candidate.isEmpty()) return null
    val expanded = try {
        expandUserPath(candidate)
    } catch (e: Exception) {
        return null
    }
    val file = File(expanded)
    if (!file.isAbsolute) return null
    val resolved = try {
        file.canonicalFile
    } catch (e: Exception) {
        return null
    }
    if (!resolved.isFile) return null
    for (root in allowedRoots) {
        val rootFile = try {
            File(root).canonicalFile
        } catch (e: Exception) {
            continue
        }
        if (isPathWithin(resolved, rootFile)) return resolved.path
    }
    if (isPathUnderDeniedPrefix(resolved, credentialRoots)) return null
    return resolved.path
}

internal fun isPathWithin(path: File, root: File): Boolean {
    var current: File? = path
    while (current != null) {
        if (current == root) return true
        current = current.parentFile
    }
    return false
}

/** Asal `_path_under_denied_prefix` — system prefixes + home subpaths + credential paths. */
internal fun isPathUnderDeniedPrefix(resolved: File, credentialRoots: List<String> = emptyList()): Boolean {
    val home = System.getProperty("user.home") ?: ""
    val denied = mutableListOf(
        "/etc", "/proc", "/sys", "/dev", "/root", "/boot", "/var/log", "/var/lib", "/var/run"
    )
    if (home.isNotEmpty()) {
        denied += listOf(
            ".ssh", ".aws", ".gnupg", ".kube", ".docker", ".config", ".azure", ".gcloud",
            "Library/Keychains"
        ).map { "$home/$it" }
    }
    for (root in credentialRoots) {
        denied += MEDIA_CREDENTIAL_SUBPATHS.map { "$root/$it" }
    }
    val path = resolved.path
    for (prefix in denied) {
        if (prefix.isEmpty()) continue
        // Home khud denied prefix ho toh woh exception hai (asal: `resolved_denied != home`).
        if (home.isNotEmpty() && prefix == home) continue
        if (path == prefix || path.startsWith("$prefix/")) return true
    }
    return false
}

/** Asal `_ROOT_CREDENTIAL_PATHS` — credential roots ke neeche denied subpaths. */
val MEDIA_CREDENTIAL_SUBPATHS: List<String> = listOf(
    ".env", "auth.json", "auth.lock", "credentials", "config.yaml", ".anthropic_oauth.json",
    "google_token.json", "google_oauth_pending.json", "auth/google_oauth.json",
    "webhook_subscriptions.json", "cache/bws_cache.json", "cache/bws_cache.enc.json",
    "pairing", "mcp-tokens", "sessions", "browser-profile",
    "state.db", "state.db-wal", "state.db-shm", "state.db-journal",
    "kanban.db", "kanban.db-wal", "kanban.db-shm", "kanban.db-journal"
)

/**
* Asal `BasePlatformAdapter.extract_media` — `MEDIA:<path>` tags nikaalna +
* `[[audio_as_voice]]` / `[[as_document]]` hatana.
* `validate` — path validation seam (asal `validate_media_delivery_path`).
* Returns `([(path, is_voice),...], cleaned_text)`.
*/
fun extractMediaTags(
content: String,
validate: (String) -> String? = { validateMediaDeliveryPath(it)}
): Pair<List<Pair<String, Boolean>>, String> {
val media = mutableListOf<Pair<String, Boolean>>()
val hasVoiceTag = "[[audio_as_voice]]" in content
var cleaned = content.replace("[[audio_as_voice]]", "").replace("[[as_document]]", "")
val scanContent = maskMediaScanText(content, validate)
val seenPaths = mutableSetOf<String>()
fun add(path: String) {
if (path!in seenPaths) {
seenPaths.add(path)
val ext = File(path).extension.lowercase().let { if (it.isEmpty()) "" else ".$it"}
media.add(path to (hasVoiceTag && ext in MEDIA_AUDIO_EXTS))
}
}
for (match in MEDIA_TAG_CLEANUP_RE.findAll(scanContent)) {
val path = normalizeMediaTagPath(match.groups["path"]?.value?: "")
if (path.isNotEmpty()) {
try {
add(expandUserPath(path))
} catch (e: Exception) {
continue
}
}
}
if (media.isNotEmpty()) {
val spans = deliverableTagSpans(cleaned, validate)
if (spans.isNotEmpty()) {
cleaned = Regex("\\n{3,}").replace(deleteSpans(cleaned, spans), "\n\n").let { pythonStrip(it)}
}
}
return media to cleaned
}

/**
* Asal `BasePlatformAdapter.filter_media_delivery_paths` — unsafe MEDIA
* paths hatana, accepted paths normalize karna.
*/
fun filterMediaDeliveryPaths(
mediaFiles: List<Pair<String, Boolean>>,
validate: (String) -> String? = { validateMediaDeliveryPath(it)}
): List<Pair<String, Boolean>> {
val out = mutableListOf<Pair<String, Boolean>>()
for ((mediaPath, isVoice) in mediaFiles) {
val safePath = validate(mediaPath)?: continue
out.add(safePath to isVoice)
}
return out
}
