package com.hermes.agent.plugins.platforms.slack

// Slack auth — asal `adapter.py` ke token/allowlist hisse ka Android roop.
//
// Tokens sirf Keystore/config se aate hain (kabhi code me nahi):
//  - `SLACK_BOT_TOKEN` (xoxb-, comma-separated = multi-workspace)
//  - `SLACK_APP_TOKEN` (xapp-, Socket Mode, scope connections:write)
// Asal `slack_tokens.json` (saved OAuth tokens) ka Android roop:
// Keystore/config me saved `{team_id: token}` map (HermesApp deta hai).
// Scoped read: doosri profile ka token default profile se kabhi nahi leta.

/** Ek workspace ka bot token + pehchan. */
data class SlackWorkspaceToken(
    val token: String,
    val teamId: String? = null,
    val teamName: String? = null
)

/**
 * Asal `_load_slack_bot_tokens` — comma-separated bot token + saved
 * OAuth tokens (deduped, file order). Android par saved tokens Keystore/
 * config map se aate hain; `quiet` hone par koi warning nahi.
 */
fun loadSlackBotTokens(
    rawToken: String,
    savedTokens: Map<String, SlackWorkspaceToken> = emptyMap()
): List<String> {
    val tokens = rawToken.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    for ((_, entry) in savedTokens) {
        if (entry.token.isNotBlank() && entry.token !in tokens) tokens.add(entry.token)
    }
    return tokens
}

/** Asal `_is_slack_cdn_url` — Slack CDN file URL ki pehchan. */
fun isSlackCdnUrl(url: String): Boolean {
    if (url.isBlank()) return false
    return try {
        val host = java.net.URL(url).host.lowercase()
        host == "files.slack.com" || host.endsWith(".slack.com") || host.endsWith(".slack-msgs.com")
    } catch (e: Exception) {
        false
    }
}

/** CSV string ko set me badlo (asal `_extra_or_env_channel_set` jaisa). */
fun slackCsvSet(csv: String?): Set<String> {
    if (csv.isNullOrBlank()) return emptySet()
    return csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/** List ya CSV dono se set banao — asal config `extra` list/CSV dono deta hai. */
fun slackExtraSet(value: Any?): Set<String> {
    return when (value) {
        is Collection<*> -> value.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }.toSet()
        is String -> slackCsvSet(value)
        else -> emptySet()
    }
}

/** Allowlist context — asal `DiscordAuthContext` ka Slack roop. */
data class SlackAuthContext(
    val allowedUsers: Set<String> = emptySet(),
    val allowedChannels: Set<String> = emptySet(),
    val ignoredChannels: Set<String> = emptySet(),
    val freeResponseChannels: Set<String> = emptySet(),
    val requireMentionChannels: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    val gatewayAllowAllUsers: Boolean = false,
    val gatewayAllowedUsers: Set<String> = emptySet(),
    val allowBots: String = SLACK_ALLOW_BOTS_NONE,
    val requireMention: Boolean = true,
    val threadRequireMention: Boolean = false,
    val strictMention: Boolean = false,
    val ignoreOtherUserMentions: Boolean = false,
    val disableDms: Boolean = false,
    val mentionPatterns: List<Regex> = emptyList()
) {
    /** Asal `_early_reject_unauthorized` — user allowlist check. */
    fun isUserAuthorized(userId: String?, isBot: Boolean): Boolean {
        if (userId.isNullOrBlank()) return false
        if (allowAllUsers || gatewayAllowAllUsers) return true
        if (userId in allowedUsers || userId in gatewayAllowedUsers) return true
        return false
    }

    /** Asal `_is_ignored_channel` — ignored channel me kabhi jawab nahi. */
    fun isIgnoredChannel(channelId: String): Boolean = channelId in ignoredChannels

    /** Asal allowed_channels gate — set ho toh baaki channels ignore. */
    fun isChannelAllowed(channelId: String, isDm: Boolean): Boolean {
        if (isDm) return true
        if (allowedChannels.isEmpty()) return true
        return channelId in allowedChannels
    }

    /** Asal `_slack_is_free_channel` — @mention ke bina jawab. */
    fun isFreeChannel(channelId: String): Boolean =
        slackIsFreeChannel(channelId, freeResponseChannels, requireMentionChannels, requireMention)

    /** Asal `_slack_allow_bots` — bot messages ka mode. */
    fun botMessagesAllowed(isMentioned: Boolean): Boolean = when (allowBots) {
        SLACK_ALLOW_BOTS_ALL -> true
        SLACK_ALLOW_BOTS_MENTIONS -> isMentioned
        else -> false
    }

    /** Wake-word patterns — asal `_slack_message_matches_mention_patterns`. */
    fun matchesMentionPatterns(text: String): Boolean =
        text.isNotEmpty() && mentionPatterns.any { it.containsMatchIn(text) }
}

/** Config se auth context banao — HermesApp wiring me use hota hai. */
fun slackAuthContextFromConfig(config: SlackAdapterConfig): SlackAuthContext {
    val patterns = config.mentionPatterns.mapNotNull { pattern ->
        runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
    }
    return SlackAuthContext(
        allowedUsers = slackCsvSet(config.allowedUsersCsv),
        allowedChannels = slackCsvSet(config.allowedChannelsCsv),
        ignoredChannels = slackCsvSet(config.ignoredChannelsCsv),
        freeResponseChannels = slackCsvSet(config.freeResponseChannelsCsv),
        requireMentionChannels = slackCsvSet(config.requireMentionChannelsCsv),
        allowAllUsers = config.allowAllUsers,
        gatewayAllowAllUsers = config.gatewayAllowAllUsers,
        gatewayAllowedUsers = slackCsvSet(config.gatewayAllowedUsersCsv),
        allowBots = config.allowBots,
        requireMention = config.requireMention,
        threadRequireMention = config.threadRequireMention,
        strictMention = config.strictMention,
        ignoreOtherUserMentions = config.ignoreOtherUserMentions,
        disableDms = config.disableDms,
        mentionPatterns = patterns
    )
}

/**
 * Asal `classify_connect_exception` — connect galti ka code + retryable.
 * `invalid_auth` / `token_revoked` kabhi retry nahi; 429/5xx retry layak.
 */
fun classifySlackConnectError(errorText: String, code: Int = 0, slackError: String? = null): SlackConnectError {
    val lower = errorText.lowercase()
    return when {
        slackError in setOf("invalid_auth", "not_authed", "token_revoked", "account_inactive") ||
            code == 401 || code == 403 ->
            SlackConnectError("invalid_auth", "Slack token galat ya revoke hua hai.", retryable = false)
        slackError == "invalid_app_token" || "xapp" in lower && "invalid" in lower ->
            SlackConnectError("invalid_app_token", "Slack app token galat hai (xapp-...).", retryable = false)
        code == 429 || slackError == "rate_limited" ->
            SlackConnectError("rate_limited", "Slack rate limit — thodi der baad retry.", retryable = true)
        code >= 500 || "service unavailable" in lower || "temporarily unavailable" in lower ->
            SlackConnectError("service_unavailable", "Slack service down — retry layak.", retryable = true)
        "timeout" in lower || "connection" in lower || "network" in lower ->
            SlackConnectError("transient", "Network galti — retry layak.", retryable = true)
        else -> SlackConnectError("unknown", errorText.ifBlank { "Slack connect galti." }, retryable = true)
    }
}

/** Asal `_resolve_slack_proxy_url` — proxy sirf http(s) + NO_PROXY check. */
fun resolveSlackProxyUrl(proxyUrl: String?, noProxyHosts: Set<String> = emptySet()): String? {
    if (proxyUrl.isNullOrBlank()) return null
    val normalized = proxyUrl.trim().lowercase()
    if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) return null
    if (SLACK_PROXY_HOSTS.any { it in noProxyHosts }) return null
    return proxyUrl.trim()
}
