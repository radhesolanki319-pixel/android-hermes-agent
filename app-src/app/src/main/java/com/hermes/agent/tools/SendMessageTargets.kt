package com.hermes.agent.tools

/**
 * Send-message target parsing — PARITY_LIST §6a (`send_message` tool).
 *
 * Asal roop: `tools/send_message_targets.py` (target parsing + resolution)
 * aur `gateway/channel_directory.py` ke pure hisse
 * (`resolve_channel_name`, `format_directory_for_display`,
 * `_normalize_channel_query`, `_channel_target_name`).
 *
 * Android roop ke niyam (pakka):
 * - Regex asal jaise — Python `fullmatch` ka Kotlin roop `matches()`
 *   hai (anchors `^`/`$` hataye gaye hain; `$` ki trailing-newline
 *   wali khaasiyat se bachne ke liye).
 * - Channel directory aur platform registry **seam** hain (interface):
 *   asal me yeh disk (`channel_directory.json`) aur plugin registry
 *   se aate hain; app me directory app files me JSON se bharegi aur
 *   registry §10/§13 adapters se.
 * - `resolveSendTarget` ka faisla-kram asal jaisa: plugin parser →
 *   platform parser → channel directory → (pass-unresolved ho toh
 *   adapter ko kachcha) → hint wali galti.
 */

/** Asal `Platform` enum values (`gateway/config.py`) — built-in platforms. */
val BUILTIN_SEND_PLATFORMS: Set<String> = setOf(
    "local", "telegram", "discord", "whatsapp", "whatsapp_cloud", "slack",
    "signal", "mattermost", "matrix", "email", "sms", "dingtalk",
    "api_server", "webhook", "msgraph_webhook", "feishu", "wecom",
    "wecom_callback", "weixin", "bluebubbles", "qqbot", "yuanbao", "relay"
)

/** Asal `_HOME_CHANNEL_ENV_OVERRIDES` — `<PLATFORM>_HOME_CHANNEL` ke exceptions (email → EMAIL_HOME_ADDRESS). */
val HOME_CHANNEL_ENV_OVERRIDES: Map<String, String> = mapOf("email" to "EMAIL_HOME_ADDRESS")

/** Channel directory ki ek entry (asal dict: id/name/guild/type/thread_id). */
data class ChannelEntry(
    val id: String,
    val name: String,
    val guild: String? = null,
    val type: String? = null,
    val threadId: String? = null
)

/** Channel directory seam — asal `load_directory()["platforms"]` ka roop. */
fun interface ChannelDirectoryStore {
    fun platforms(): Map<String, List<ChannelEntry>>
}

/** Platform registry entry seam — asal `PlatformEntry` ke wahi hisse jo target resolution istemal karta hai. */
data class SendPlatformEntry(
    /** "plugin" ya "builtin" — asal `entry.source`. */
    val source: String = "builtin",
    /** Plugin ka target parser — asal `entry.parse_target_ref_fn`. */
    val parseTargetRefFn: ((String) -> Pair<String, String?>?)? = null,
    /** Plugin ka target validator — asal `entry.validate_target_ref_fn` (true = ok, String = detail). */
    val validateTargetRefFn: ((String) -> Any?)? = null,
    /** Platform ki max message length — asal `entry.max_message_length` (chunking ke liye). */
    val maxMessageLength: Int = 0,
    /** Left-core hint — asal `platform_install_hint` (unknown platform galti me judta hai). */
    val installHint: String = "",
    /**
     * Plugin ka standalone sender — asal `entry.send_message_handler`:
     * `(pconfig, chatId, message, threadId, mediaFiles, caption, forceDocument)`.
     * Caption alag arg hai (asal signature me bhi); live adapter na ho toh yahi chalta hai.
     */
    val sendMessageHandler: ((SendPlatformConfig, String, String, String?, List<Pair<String, Boolean>>, String?, Boolean) -> Map<String, Any?>)? = null
)

/** Platform registry seam — asal `platform_registry` ka roop. */
fun interface SendMessagePlatformRegistry {
    fun entry(platformName: String): SendPlatformEntry?
}

// --- regexes (asal `send_message_targets.py` se, `^`/`$` hatakar — `matches()` hi full match hai) ---

private val TELEGRAM_TOPIC_TARGET_RE = Regex("\\s*(-?\\d+)(?::(\\d+))?\\s*")
private val FEISHU_TARGET_RE = Regex("\\s*((?:oc|ou|on|chat|open)_[-A-Za-z0-9]+)(?::([-A-Za-z0-9_]+))?\\s*")
private val SLACK_TARGET_RE = Regex("\\s*([CGD][A-Z0-9]{8,})\\s*")
private val SLACK_USER_ID_RE = Regex("\\s*(U[A-Z0-9]{8,})\\s*")
private val SLACK_USER_NAME_RE = Regex("\\s*@([A-Za-z0-9._-]{1,80})\\s*")
private val SLACK_MENTION_RE = Regex("\\s*<@(U[A-Z0-9]{8,})(?:\\|[^>]+)?>\\s*")
private val SLACK_THREAD_TARGET_RE = Regex("\\s*([CGD][A-Z0-9]{8,}):([^\\s:]+)\\s*")
private val WEIXIN_TARGET_RE = Regex("\\s*((?:wxid|gh|v\\d+|wm|wb)_[A-Za-z0-9_-]+|[A-Za-z0-9._-]+@chatroom|filehelper)\\s*")
private val YUANBAO_TARGET_RE = Regex("\\s*((?:group|direct):[^:]+)\\s*")
private val E164_TARGET_RE = Regex("\\s*\\+(\\d{7,15})\\s*")
private val PHOTON_DM_GUID_RE = Regex("any;-;\\+\\d{6,}")
private val WHATSAPP_JID_RE = Regex("\\s*[\\w-]+@(?:g\\.us|s\\.whatsapp\\.net|lid|broadcast|newsletter)\\s*", RegexOption.IGNORE_CASE)
private val BUZZ_UUID_RE = Regex("\\s*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\s*", RegexOption.IGNORE_CASE)
private val EMAIL_TARGET_RE = Regex("\\s*[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\s*")

/** E.164 phone recipients wale platforms — `+` rakh kar explicit target banta hai. */
private val PHONE_PLATFORMS: Set<String> = setOf("photon", "signal", "sms", "whatsapp")

/** Sentinel: parsing ruko, target explicit NAHI hai (generic rules skip karo) — asal `_UNRESOLVED`. */
private object UnresolvedTarget

/** Ek parser ka natija: `(chat_id, thread_id)`, null = agle rule par jao, [UnresolvedTarget] = ruko. */
private typealias TargetParser = (String) -> Any?

/** Asal `_parse_regex_groups` — full match ho toh chat_id = group 1, thread = group 2 (ya null). */
private fun parseRegexGroups(regex: Regex, threadGroup: Boolean = true): TargetParser = { ref ->
    val m = regex.matchEntire(ref)
    if (m == null) null else m.groupValues[1] to (if (threadGroup) m.groupValues[2].ifEmpty { null } else null)
}

/** Asal `_parse_regex_stripped` — full match ho toh stripped ref verbatim. */
private fun parseRegexStripped(regex: Regex): TargetParser = { ref ->
    if (regex.matches(ref)) ref.trim() to null else null
}

/** Asal `_parse_nonempty` — khaali na ho toh explicit. */
private fun parseNonempty(ref: String): Pair<String, String?>? {
    val stripped = ref.trim()
    return if (stripped.isNotEmpty()) stripped to null else null
}

/** Asal `_parse_telegram` — `"<chat_id>[:<topic_id>]"` ya `@username` (force-int nahi). */
private fun parseTelegram(ref: String): Any? {
    val parsed = parseRegexGroups(TELEGRAM_TOPIC_TARGET_RE)(ref)
    if (parsed != null) return parsed
    return parseNonempty(parseTelegramUsernameTarget(ref) ?: "")
}

/** Slack forms — thread form pehle, phir bare id (asal `_SLACK_FORMS`). */
private val SLACK_FORMS: List<Triple<Regex, String, Boolean>> = listOf(
    Triple(SLACK_THREAD_TARGET_RE, "{}", true),
    Triple(SLACK_TARGET_RE, "{}", false),
    Triple(SLACK_USER_ID_RE, "user:{}", false),
    Triple(SLACK_MENTION_RE, "user:{}", false),
    Triple(SLACK_USER_NAME_RE, "user_name:{}", false)
)

/** Asal `_parse_slack`. */
private fun parseSlack(ref: String): Pair<String, String?>? {
    for ((regex, template, hasThread) in SLACK_FORMS) {
        val m = regex.matchEntire(ref) ?: continue
        val chatId = template.replace("{}", m.groupValues[1])
        return chatId to (if (hasThread) m.groupValues[2] else null)
    }
    return null
}

/** Asal `_parse_matrix` — `"<room>:$<event_id>"` thread hai (room ids me `:` hota hai, isliye rfind). */
private fun parseMatrix(ref: String): Pair<String, String?>? {
    val trimmed = ref.trim()
    val splitIdx = trimmed.lastIndexOf(":\$")
    return if (splitIdx > 0) trimmed.substring(0, splitIdx) to trimmed.substring(splitIdx + 1) else null
}

/** Asal `_parse_yuanbao` — `"group:<code>"` / `"direct:<id>"`; khaali number group code hai (kabhi generic rules nahi). */
private fun parseYuanbao(ref: String): Any? {
    val m = YUANBAO_TARGET_RE.matchEntire(ref)
    if (m != null) return m.groupValues[1] to null
    return if (ref.trim().all { it.isDigit() } && ref.trim().isNotEmpty()) "group:${ref.trim()}" to null else UnresolvedTarget
}

/** Asal `_parse_signal` — `"group:<id>"` native group target hai; khaali id explicit nahi. */
private fun parseSignal(ref: String): Any? {
    val stripped = ref.trim()
    if (!stripped.startsWith("group:")) return null
    val groupId = stripped.removePrefix("group:").trim()
    return if (groupId.isNotEmpty()) "group:$groupId" to null else UnresolvedTarget
}

private val PLATFORM_PARSERS: Map<String, TargetParser> = mapOf(
    "telegram" to ::parseTelegram,
    "feishu" to parseRegexGroups(FEISHU_TARGET_RE),
    "discord" to parseRegexGroups(TELEGRAM_TOPIC_TARGET_RE), // "<channel>[:<thread>]" snowflakes
    "slack" to ::parseSlack,
    "matrix" to ::parseMatrix,
    "weixin" to parseRegexGroups(WEIXIN_TARGET_RE, threadGroup = false),
    "yuanbao" to ::parseYuanbao,
    "ntfy" to ::parseNonempty,
    "email" to parseRegexStripped(EMAIL_TARGET_RE),
    "whatsapp" to parseRegexStripped(WHATSAPP_JID_RE),
    "buzz" to parseRegexStripped(BUZZ_UUID_RE),
    "signal" to ::parseSignal,
    "wecom" to ::parseNonempty,
    "photon" to parseRegexStripped(PHOTON_DM_GUID_RE)
)

/**
 * Asal `_parse_target_ref` — `(chat_id, thread_id, explicit)`: pehle
 * platform parser, phir E.164 phone numbers (`+` samet), khaali numeric
 * ids, Matrix `!room`/`@user`, XMPP JIDs. Baaki channel-directory par jata hai.
 */
fun parseTargetRef(platformName: String, targetRef: String): Triple<String?, String?, Boolean> {
    val parser = PLATFORM_PARSERS[platformName]
    if (parser != null) {
        val parsed = parser(targetRef)
        if (parsed === UnresolvedTarget) return Triple(null, null, false)
        if (parsed != null) {
            @Suppress("UNCHECKED_CAST")
            val pair = parsed as Pair<String, String?>
            return Triple(pair.first, pair.second, true)
        }
    }
    if (platformName in PHONE_PLATFORMS && E164_TARGET_RE.matches(targetRef)) {
        return Triple(targetRef.trim(), null, true)
    }
    val stripped = targetRef.trim()
    val numPart = targetRef.trimStart('-')
    if ((numPart.isNotEmpty() && numPart.all { it.isDigit() }) ||
        (platformName == "matrix" && targetRef.startsWith("!") || platformName == "matrix" && targetRef.startsWith("@")) ||
        (platformName == "xmpp" && "@" in targetRef)
    ) {
        return Triple(targetRef, null, true)
    }
    return Triple(null, null, false)
}

/** Asal `unknown_platform_error` — install hint samet (left-core platforms ke liye). */
fun unknownPlatformError(platformName: String, installHint: String = ""): String =
    "Unknown or unregistered plugin platform: $platformName$installHint"

/**
 * Asal `resolve_send_target` — har caller ke liye ek jaisa target
 * resolution (model tool, CLI, cron). `(chat_id, thread_id, error)`;
 * `error` null ho toh resolution kamyab.
 *
 * `passUnresolvedReferences` (model loop me nahi: cron, react/unreact)
 * built-in platform par ya bina-parser wale plugin par unresolvable
 * target ko adapter ko waisa hi saunp deta hai; parser wala plugin
 * sakht rehta hai. Optional validator ka faisla aakhri hota hai.
 */
fun resolveSendTarget(
    platformName: String,
    targetRef: String,
    registry: SendMessagePlatformRegistry? = null,
    directory: ChannelDirectoryStore? = null,
    passUnresolvedReferences: Boolean = false
): Triple<String?, String?, String?> {
    val entry = registry?.entry(platformName)

    fun validated(chatId: String?, threadId: String?): Triple<String?, String?, String?> {
        if (entry == null || entry.validateTargetRefFn == null) return Triple(chatId, threadId, null)
        val verdict = try {
            entry.validateTargetRefFn.invoke(chatId ?: "")
        } catch (e: Exception) {
            return Triple(null, null, "Target validator failed for platform '$platformName'")
        }
        if (verdict === true) return Triple(chatId, threadId, null)
        val detail = if (verdict is String && verdict.isNotEmpty()) ": $verdict" else ""
        return Triple(null, null, "Invalid target '$targetRef' on $platformName$detail")
    }

    if (entry != null && entry.parseTargetRefFn != null) {
        val parsed = try {
            entry.parseTargetRefFn.invoke(targetRef)
        } catch (e: Exception) {
            return Triple(null, null, "Target parser failed for platform '$platformName'")
        }
        if (parsed != null) {
            if (parsed.first.isEmpty()) {
                return Triple(null, null, "Target parser for platform '$platformName' returned an invalid result")
            }
            return validated(parsed.first, parsed.second)
        }
    }
    val (parsedChatId, parsedThreadId, explicit) = parseTargetRef(platformName, targetRef)
    if (explicit && parsedChatId != null) return validated(parsedChatId, parsedThreadId)
    var resolutionFailed = false
    var resolved: String? = null
    try {
        resolved = directory?.let { resolveChannelName(it.platforms(), platformName, targetRef) }
    } catch (e: Exception) {
        resolved = null
        resolutionFailed = true
    }
    if (resolved != null) {
        val (reChatId, reThreadId, _) = parseTargetRef(platformName, resolved)
        return validated(reChatId ?: resolved, reThreadId)
    }
    val isBuiltin = platformName in BUILTIN_SEND_PLATFORMS
    if (entry == null && !isBuiltin) {
        return Triple(null, null, unknownPlatformError(platformName))
    }
    val isPlugin = entry != null && entry.source == "plugin" && !isBuiltin
    if (passUnresolvedReferences && (!isPlugin || entry?.parseTargetRefFn == null)) {
        // Kachcha target adapter ko waisa hi (woh validate karta hai).
        return validated(targetRef, null)
    }
    val hint = when {
        isPlugin -> "The plugin parser did not recognize it and no channel-directory entry matched."
        resolutionFailed -> "Try using a numeric channel ID instead."
        else -> "Use send_message(action='list') to see available targets."
    }
    return Triple(null, null, "Could not resolve '$targetRef' on $platformName. $hint")
}

// --- channel directory pure functions (asal `gateway/channel_directory.py`) ---

/** Asal `_normalize_channel_query` — `#` hatakar lowercase. */
fun normalizeChannelQuery(value: String): String = value.trimStart('#').trim().lowercase()

/** Asal `_channel_target_name` — channel entry ka human-facing target label. */
fun channelTargetName(platformName: String, channel: ChannelEntry): String {
    if (platformName == "discord") {
        return if (channel.guild != null) "#${channel.name}" else channel.name
    }
    return if (channel.type != null) "${channel.name} (${channel.type})" else channel.name
}

/**
 * Asal `resolve_channel_name` — friendly channel naam (jaise "bot-home",
 * "#bot-home", "GuildName/bot-home", Slack "#engineering") → ID;
 * case-insensitive, pehla match jeetta hai.
 */
fun resolveChannelName(
    platforms: Map<String, List<ChannelEntry>>,
    platformName: String,
    name: String
): String? {
    val channels = platforms[platformName] ?: return null
    if (channels.isEmpty()) return null
    // 0. Exact ID match — case-sensitive, bina normalization.
    val raw = name.trim()
    for (ch in channels) {
        if (ch.id == raw) return ch.id
    }
    val query = normalizeChannelQuery(name)
    // 1. Exact name match (list wale display labels samet).
    for (ch in channels) {
        if (query == normalizeChannelQuery(ch.name) || query == normalizeChannelQuery(channelTargetName(platformName, ch))) {
            return ch.id
        }
    }
    // 2. Guild-qualified match (Discord "GuildName/channel").
    if ("/" in query) {
        val guildPart = query.substringBeforeLast("/")
        val chPart = query.substringAfterLast("/")
        for (ch in channels) {
            val guild = (ch.guild ?: "").trim().lowercase()
            if (guild == guildPart && normalizeChannelQuery(ch.name) == chPart) return ch.id
        }
    }
    // 3. Partial prefix match (sirf jab ek hi ho).
    val matches = channels.filter { normalizeChannelQuery(it.name).startsWith(query) }
    return if (matches.size == 1) matches[0].id else null
}

/** Python `str.title()` — har shabd (lagatar aksharon ka samooh) ka pehla akshar bada, baaki chhote. */
fun pythonTitle(s: String): String {
    val out = StringBuilder()
    var prevIsLetter = false
    for (ch in s) {
        if (ch.isLetter()) {
            out.append(if (prevIsLetter) ch.lowercaseChar() else ch.uppercaseChar())
            prevIsLetter = true
        } else {
            out.append(ch)
            prevIsLetter = false
        }
    }
    return out.toString()
}

/**
 * Asal `format_directory_for_display` — channel directory ko model ke
 * liye human-readable list me badlo.
 */
fun formatDirectoryForDisplay(platforms: Map<String, List<ChannelEntry>>): String {
    if (platforms.isEmpty()) return "No messaging platforms connected or no channels discovered yet."
    val lines = mutableListOf("Available messaging targets:\n")
    for ((platName, channels) in platforms.toSortedMap()) {
        if (channels.isEmpty()) {
            lines.add("${pythonTitle(platName)}:")
            lines.add(
                "  (no channels discovered yet — send directly with " +
                    "$platName:<chat_id>, or bare '$platName' for the home channel)"
            )
        } else if (platName == "discord") {
            // Discord channels guild se group (naam se sort); DMs aakhir me, discovery order me.
            val guilds = sortedMapOf<String, MutableList<ChannelEntry>>()
            val dms = mutableListOf<ChannelEntry>()
            for (ch in channels) {
                if (ch.guild != null) guilds.getOrPut(ch.guild) { mutableListOf() }.add(ch) else dms.add(ch)
            }
            val groups = guilds.map { (g, chs) -> "Discord ($g):" to chs.sortedBy { it.name } }.toMutableList()
            if (dms.isNotEmpty()) groups.add("Discord (DMs):" to dms)
            for ((header, group) in groups) {
                lines.add(header)
                lines.addAll(group.map { "  discord:${channelTargetName(platName, it)}" })
            }
        } else {
            lines.add("${pythonTitle(platName)}:")
            lines.addAll(channels.map { "  $platName:${channelTargetName(platName, it)}" })
        }
        lines.add("")
    }
    lines.add("Use these as the \"target\" parameter when sending.")
    lines.add("Bare platform name (e.g. \"telegram\") sends to home channel.")
    return lines.joinToString("\n")
}
