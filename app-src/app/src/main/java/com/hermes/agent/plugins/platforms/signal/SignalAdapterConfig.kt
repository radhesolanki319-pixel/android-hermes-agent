package com.hermes.agent.plugins.platforms.signal

/**
 * Signal adapter config — asal `PlatformConfig.extra` + env wale keys.
 * Token sirf Keystore/config se; kabhi code me nahi likha jata.
 */
data class SignalAdapterConfig(
    /** Signal HTTP URL — asal SIGNAL_HTTP_URL env variable. */
    val httpUrl: String,
    /** Signal account (phone number or ACID) — asal SIGNAL_ACCOUNT env variable. */
    val account: String,
    /** Allowlist — `SIGNAL_ALLOWED_USERS` CSV; null = koi allowlist nahi. */
    val allowedUsersCsv: String? = null,
    val allowAllUsers: Boolean = false,
    /** Home channel for cron/notification delivery. */
    val homeChannel: String? = null,
    /** Cold boot par pending queue chhodo (asal default True). */
    val dropPendingOnColdBoot: Boolean = true,
    /** Group me @mention zaroori (asal default True). */
    val requireMention: Boolean = true,
    val allowedChats: Set<String> = emptySet(),
    val freeResponseChats: Set<String> = emptySet(),
    val freeResponseTopics: Set<String> = emptySet(),
    val guestMode: Boolean = false,
    val exclusiveBotMentions: Boolean = false,
    val botsRequireMention: Boolean = true,
    val ignoredThreads: Set<Long> = emptySet()
)