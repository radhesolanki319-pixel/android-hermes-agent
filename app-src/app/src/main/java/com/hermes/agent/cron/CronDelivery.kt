package com.hermes.agent.cron

import com.hermes.agent.memory.EgressRedaction
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Cron delivery — PARITY_LIST §10.
 *
 * Asal roop: `cron/scheduler_delivery.py` ka `_deliver_result` + uske
 * saathi (`_resolve_delivery_targets`, `_deliver_via_live_adapter`,
 * `_deliver_standalone`, mirror/seed helpers, `delivery_queue.py`,
 * `bot_chat_delivery.py`). Yaha sirf pure hissa hai — target
 * resolution, message formatting, media nikaalna, redaction, aur
 * delivery ki pushti. Chalana [CronDeliveryRunner] karta hai.
 *
 * Android roop (imaandaar jawab):
 * - Live lane = native messaging adapters ([CronLiveAdapter] seam —
 *   HermesApp usme `MessagingAdapter` bandhta hai). Koi gateway
 *   process nahi, koi alag loop nahi — adapter seedha isi app me hai.
 * - Standalone lane = native `sendToPlatform` (tools) — HermesApp
 *   usko [CronStandaloneSender] seam se bandhta hai.
 * - Relay lane nahi hai (Android par relay adapter ka koi roop nahi);
 *   `isRelay` hamesha false hai, isliye relay wala fail-closed
 *   rasta kabhi nahi chalta.
 * - Bot Chat lane = target profile me in-process agent turn
 *   ([CronBotChatRunner] seam); asal ka `hermes chat` subprocess
 *   phone par chal hi nahi sakta.
 * - Mirror/seed = [CronDeliveryMirror] seam (SessionManager par
 *   user-role message) — asal `gateway/mirror.py` ka roop.
 *
 * Jo nahi hai (saaf likha hai, chhupaya nahi):
 * - Outbound delivery par koi per-user allowlist jaanch nahi hoti —
 *   asal me bhi nahi hoti. Gate job banate waqt hai (operator ne
 *   `deliver` likha) aur origin capture par (job usi chat se bana
 *   jaha se bola gaya). Isliye yaha koi `MessagingAuthorizer` call
 *   nahi hai; target sirf resolution se banta hai.
 * - `CronJob.attachToSession` native me session-id string hai, jabki
 *   asal me `attach_to_session` ek bool mirror opt-in hai. Isliye
 *   mirror ka faisla caller [CronDeliveryConfig.mirrorDelivery] se
 *   deta hai (global `cron.mirror_delivery`), job ke string field
 *   se nahi.
 * - `CronJobTool.normalizeDeliver` abhi sirf local/origin rakhta hai
 *   (baaki local par girte hain) — platform deliver values tabhi
 *   chalenge jab woh gate khule (wiring step, parent ke paas).
 */

/** Pseudo-platform: output ko kisi profile ki "Bot Chat" me inbound turn banao. */
const val BOT_CHAT_PLATFORM: String = "bot-chat"

/** Bot Chat ki warning policy — asal me TUI/Desktop transcript ki policy hai. */
const val BOT_CHAT_POLICY_PLATFORM: String = "tui"

/**
 * User ke likhe delivery platform naam validate karne ke liye — asal
 * `_KNOWN_DELIVERY_PLATFORMS` (crafted naam se env-var enumeration rokna).
 */
val KNOWN_DELIVERY_PLATFORMS: Set<String> = setOf(
    "telegram", "discord", "slack", "whatsapp", "signal",
    "matrix", "mattermost", "dingtalk", "feishu",
    "wecom", "wecom_callback", "weixin", "sms", "email", "webhook", "bluebubbles",
    "qqbot", "yuanbao"
)

/** Gateway platforms jinka adapter `supports_async_delivery = False` rakhta hai. */
val NON_PUSH_ORIGIN_PLATFORMS: Set<String> = setOf("api_server")

/** Platform ke home channel ka env var — asal `_HOME_TARGET_ENV_VARS`. */
val HOME_TARGET_ENV_VARS: Map<String, String> = mapOf(
    "matrix" to "MATRIX_HOME_ROOM",
    "telegram" to "TELEGRAM_HOME_CHANNEL",
    "discord" to "DISCORD_HOME_CHANNEL",
    "slack" to "SLACK_HOME_CHANNEL",
    "signal" to "SIGNAL_HOME_CHANNEL",
    "mattermost" to "MATTERMOST_HOME_CHANNEL",
    "sms" to "SMS_HOME_CHANNEL",
    "email" to "EMAIL_HOME_ADDRESS",
    "dingtalk" to "DINGTALK_HOME_CHANNEL",
    "feishu" to "FEISHU_HOME_CHANNEL",
    "wecom" to "WECOM_HOME_CHANNEL",
    "weixin" to "WEIXIN_HOME_CHANNEL",
    "bluebubbles" to "BLUEBUBBLES_HOME_CHANNEL",
    "qqbot" to "QQBOT_HOME_CHANNEL",
    "whatsapp" to "WHATSAPP_HOME_CHANNEL",
    "whatsapp_cloud" to "WHATSAPP_CLOUD_HOME_CHANNEL"
)

/** Back-compat: primary env var -> purana naam (primary unset ho toh). */
val LEGACY_HOME_TARGET_ENV_VARS: Map<String, String> = mapOf(
    "QQBOT_HOME_CHANNEL" to "QQ_HOME_CHANNEL"
)

val VIDEO_EXTS: Set<String> = setOf(".mp4", ".mov", ".avi", ".mkv", ".webm", ".3gp")
val IMAGE_EXTS: Set<String> = setOf(".jpg", ".jpeg", ".png", ".webp", ".gif")
val AUDIO_EXTS: Set<String> = setOf(".ogg", ".opus", ".mp3", ".m2a", ".wav", ".m4a", ".flac")
val TELEGRAM_AUDIO_ATTACHMENT_EXTS: Set<String> = setOf(".mp3", ".m4a")

/** Dedup OR-merge me mirror provenance rank — asal `_MIRROR_PROVENANCE_RANK`. */
val MIRROR_PROVENANCE_RANK: Map<String, Int> = mapOf(
    "origin" to 3, "origin_fallback" to 2, "home" to 2, "explicit" to 1
)

/**
 * Platform ka adapter in-thread reply par kaun sa chat_type lagata hai —
 * asal `_THREAD_REPLY_CHAT_TYPE`. Discord (aur default) "thread" lane;
 * Slack, Matrix, Telegram (forum topics) parent ka "group".
 */
val THREAD_REPLY_CHAT_TYPE: Map<String, String> = mapOf(
    "slack" to "group", "matrix" to "group", "telegram" to "group"
)

/** Routing tokens — asal `_ROUTING_TOKENS` (`all` = home wale saare platforms). */
val ROUTING_TOKENS: Set<String> = setOf("all")

/** Delivery ki setting — asal `cron.*` config keys. */
data class CronDeliveryConfig(
    /** Global mirror knob — asal `cron.mirror_delivery` (default false). */
    val mirrorDelivery: Boolean = false,
    /** Header/footer wrap — asal `cron.wrap_response` (default true). */
    val wrapResponse: Boolean = true,
    /** Live send ko FINAL mark karo — asal `cron.delivery.notify` (default true). */
    val notify: Boolean = true,
    /** Ek bot-chat delivery turn ka timeout — asal `cron.bot_chat_delivery_timeout_seconds` (600). */
    val botChatTimeoutSeconds: Int = 600,
    /** Ek standalone-lane send ka timeout — asal `cron.standalone_send_timeout_seconds` (60). */
    val standaloneSendTimeoutSeconds: Int = 60,
    /** Live adapter send ki pushti ka wait — asal `_LIVE_SEND_CONFIRM_TIMEOUT_SECS` (60). */
    val liveSendTimeoutSeconds: Int = 60,
    /** Media send ka timeout. */
    val mediaSendTimeoutSeconds: Int = 30,
    /** Media delivery strict mode — asal `gateway.media_delivery_strict`. */
    val mediaStrict: Boolean = false,
    /** Media delivery ke allowed roots — asal `HERMES_MEDIA_ALLOW_DIRS`. */
    val mediaAllowDirs: List<String> = emptyList(),
    /** Strict mode me fresh-file trust window (seconds) — asal default 600. */
    val mediaRecencySeconds: Long = 600
)

/** Ek platform ka home channel (chat + optional thread/topic). */
data class HomeChannel(val chatId: String, val threadId: String? = null)

/** Home channel dene wala seam — HermesApp env mirror + config se bandhta hai. */
fun interface HomeChannelProvider {
    fun homeChannel(platform: String): HomeChannel?
}

/** Job ka origin — asal `job["origin"]` dict (platform + chat_id + ...). */
data class DeliveryOrigin(
    val platform: String,
    val chatId: String,
    val threadId: String? = null,
    val userId: String? = null,
    val chatType: String? = null,
    val chatName: String? = null,
    val scopeId: String? = null
)

/**
 * Job ke `origin` string se origin nikalo. Non-dict origin (provenance
 * string, haath se badla jobs.json) missing mana jata hai — warna har
 * fire `origin.get` par crash karta (asal #18722). Non-push platform
 * (`api_server` — uska send() stub hai) bhi missing mana jata hai.
 */
fun parseDeliveryOrigin(originJson: String?): DeliveryOrigin? {
    val raw = originJson?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val obj: JsonObject = try {
        Json.parseToJsonElement(raw).jsonObject
    } catch (e: Exception) {
        return null
    }
    val platform = obj["platform"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val chatId = obj["chat_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    if (platform.lowercase() in NON_PUSH_ORIGIN_PLATFORMS) return null
    return DeliveryOrigin(
        platform = platform,
        chatId = chatId,
        threadId = obj["thread_id"]?.jsonPrimitive?.contentOrNull,
        userId = obj["user_id"]?.jsonPrimitive?.contentOrNull,
        chatType = obj["chat_type"]?.jsonPrimitive?.contentOrNull,
        chatName = obj["chat_name"]?.jsonPrimitive?.contentOrNull,
        scopeId = obj["scope_id"]?.jsonPrimitive?.contentOrNull
    )
}

/** Ek concrete delivery target — asal `_resolve_delivery_targets` ka dict. */
data class DeliveryTarget(
    val platform: String,
    val chatId: String,
    val threadId: String? = null,
    /** Mirror provenance: "origin" / "origin_fallback" / "home" / "explicit" / null. */
    val resolvedFrom: String? = null
) {
    /** `platform:chat_id[:thread_id]` — failure report me lane ka naam. */
    val where: String
        get() = if (threadId != null) "$platform:$chatId:$threadId" else "$platform:$chatId"
}

/**
 * `deliver` ko canonical comma-separated string banao; falsy ho toh
 * "local". List/tuple (MCP clients, haath se badla jobs.json) flatten
 * hoti hai — `str(["telegram"])` se `"['telegram']"` ban jata aur
 * resolution chupke se fail hoti.
 */
fun normalizeDeliverValue(deliver: String?): String {
    val raw = deliver?.trim().orEmpty()
    if (raw.isEmpty()) return "local"
    return raw
}

/** List roop wali deliver value bhi normalize karo (asal list/tuple flatten). */
fun normalizeDeliverValue(deliver: List<String>?): String {
    if (deliver.isNullOrEmpty()) return "local"
    val parts = deliver.map { it.trim() }.filter { it.isNotEmpty() }
    return if (parts.isEmpty()) "local" else parts.joinToString(",")
}

/**
 * `bot-chat[:<name>]` token parse karo — `""` (own profile), naam, ya
 * null (bot-chat token nahi). Token case-insensitive hai.
 */
fun parseBotChatDeliverToken(part: String): String? {
    val raw = part.trim()
    val lowered = raw.lowercase()
    if (lowered == BOT_CHAT_PLATFORM) return ""
    val prefix = "$BOT_CHAT_PLATFORM:"
    if (lowered.startsWith(prefix)) return raw.substring(prefix.length).trim()
    return null
}

/**
 * Platform config se cron surface mode nikalo — "in_channel" ya "thread"
 * (default). Asal `_resolve_cron_surface_mode`: flat
 * `platforms.<p>.extra.cron_continuable_surface`; relay sub-block pehle,
 * phir flat key.
 */
fun resolveCronSurfaceMode(extra: Map<String, Any?>, logicalPlatform: String): String {
    val sub = extra[logicalPlatform.lowercase()]
    // Sub-block pehle; usme knob na ho toh flat key (asal: "a sub-block that
    // omits the knob falls back to the flat key (deliberate)"). `?:` ko
    // alag line me likho — `if/else ... ?: ...` me `?:` sirf else wali
    // shakha par lagta hai, sub-block khaali ho toh fallback chhoot jata hai.
    val subRaw = if (sub is Map<*, *>) sub["cron_continuable_surface"] else null
    val raw = subRaw ?: extra["cron_continuable_surface"]
    if (raw != null && raw.toString().trim().lowercase() == "in_channel") return "in_channel"
    return "thread"
}

/** Target job ke apne origin conversation se milta hai ya nahi. */
fun targetMatchesOrigin(
    origin: DeliveryOrigin?,
    platformName: String,
    chatId: String,
    threadId: String?
): Boolean {
    if (origin == null) return false
    if (origin.platform.lowercase() != platformName.lowercase()) return false
    if (origin.chatId != chatId) return false
    val originThread = origin.threadId
    return originThread == null || originThread == (threadId ?: "")
}

/**
 * Target ko transcript mirror mil sakta hai ya nahi — asal
 * `_target_mirror_eligible`. Origin targets: hamesha. `origin_fallback`
 * aur `home`: per-job flag pehle, phir global. `explicit`
 * (`platform:chat_id`): sirf per-job opt-in par. Broadcast (`all`)
 * expansion: kabhi nahi.
 */
fun targetMirrorEligible(
    target: DeliveryTarget,
    origin: DeliveryOrigin?,
    attachToSession: Boolean?,
    globalMirror: Boolean
): Boolean {
    val originMatch = targetMatchesOrigin(origin, target.platform, target.chatId, target.threadId)
    if (originMatch) return true
    return when (target.resolvedFrom) {
        "origin_fallback", "home" -> attachToSession ?: globalMirror
        "explicit" -> attachToSession == true
        else -> false
    }
}

/**
 * Flat in_channel seed chal sakta hai ya nahi — asal
 * `_inchannel_seed_allowed`. Group keys user-isolated hain: bina real
 * user_id ke seed orphan session banata hai. DM keys me user_id nahi
 * hota, isliye DM hamesha seedable hai.
 */
fun inchannelSeedAllowed(isDm: Boolean, userId: String?): Boolean = isDm || userId != null

/**
 * Bahar jaane wale text se secret nikalo — asal `_redact_cron_payload`.
 * Fail-closed: redactor fail ho toh poora payload badal do, bina scan
 * kiye kuch bahar na jaye. Khali input waisa ka waisa.
 */
fun redactCronPayload(text: String, redact: (String) -> String): String {
    if (text.isEmpty()) return text
    return try {
        redact(text)
    } catch (e: Exception) {
        "[REDACTED - redaction failed]"
    }
}

/** Job ka naam/id jaisa bahar dikhta hai — naam bhi redact hota hai (user-controlled config). */
fun cronDisplayName(jobName: String, jobId: String, redact: (String) -> String): String {
    val name = jobName.ifBlank { jobId }
    return redactCronPayload(name, redact)
}

/** Mirror me judne wala label — asal `_cron_mirror_message`. */
fun cronMirrorMessage(jobName: String, jobId: String, text: String, redact: (String) -> String): String =
    "[Cron delivery: ${cronDisplayName(jobName, jobId, redact)}]\n$text"

/** Delivery ka wrap — asal `_deliver_result` ka header/footer (wrap_response). */
fun buildDeliveryContent(
    jobName: String,
    jobId: String,
    content: String,
    wrapResponse: Boolean
): String {
    if (!wrapResponse) return content
    return "Cronjob Response: $jobName\n" +
        "(job_id: $jobId)\n" +
        "-------------\n\n" +
        "$content\n\n" +
        "To stop or manage this job, send me a new message " +
        "(e.g. \"stop reminder $jobName\")."
}

/** Failure lane ka raw value — asal `_delivery_lane_value` (NS-788). */
fun deliveryLaneValue(deliver: String, failureDeliver: String?, forFailure: Boolean): String {
    if (forFailure) {
        val fd = failureDeliver?.trim().orEmpty()
        if (fd.isNotEmpty()) return fd
    }
    return deliver
}

/**
 * Slack origin ka thread stale hai ya nahi — asal `_origin_thread_is_stale`.
 * Thread-per-message Slack har top-level message id ko session thread
 * stamp karta hai; purane jobs use origin.thread_id me le aate hain.
 * Origin chat hi Slack home chat ho toh woh stamp artifact hai.
 */
fun originThreadIsStale(origin: DeliveryOrigin?, homeProvider: HomeChannelProvider): Boolean {
    if (origin == null || origin.platform.lowercase() != "slack") return false
    if (origin.threadId.isNullOrEmpty()) return false
    val homeChat = homeProvider.homeChannel("slack")?.chatId.orEmpty()
    return homeChat.isNotEmpty() && origin.chatId == homeChat
}

/** Deliver=origin job ko kaun sa thread istemal karna chahiye (stale stamp hata kar). */
fun originDeliveryThread(origin: DeliveryOrigin?, homeProvider: HomeChannelProvider): String? {
    if (origin == null) return null
    if (originThreadIsStale(origin, homeProvider)) {
        return homeProvider.homeChannel("slack")?.threadId
    }
    return origin.threadId
}

/**
 * Ek concrete target resolve karo — asal `_resolve_single_delivery_target`.
 *
 * - "local" -> null (koi target nahi).
 * - "bot-chat[:profile]" -> bot-chat target (profile maujood hona chahiye).
 * - "origin" -> origin chat; na ho toh pehla configured home channel
 *   (origin_fallback); kuch na ho toh null.
 * - "platform:chat_id" -> explicit target ([resolveSendTarget] seam se;
 *   pass_unresolved_references=true — unknown target adapter ko waisa
 *   hi saunpa jata hai, warna job ka output chupke se kho jata).
 * - bare platform -> uska home channel (user-written = "home"
 *   provenance; broadcast expansion se aaya ho toh koi tag nahi).
 */
fun resolveSingleDeliveryTarget(
    deliverValue: String,
    origin: DeliveryOrigin?,
    homeProvider: HomeChannelProvider,
    resolveSendTarget: (platform: String, targetRef: String) -> Triple<String?, String?, String?>,
    profileExists: (String) -> Boolean,
    normalizeProfileName: (String) -> String,
    fromBroadcast: Boolean = false
): DeliveryTarget? {
    if (deliverValue == "local") return null
    val botChatProfile = parseBotChatDeliverToken(deliverValue)
    if (botChatProfile != null) {
        if (botChatProfile.isEmpty()) {
            return DeliveryTarget(BOT_CHAT_PLATFORM, "", null)
        }
        val canon = normalizeProfileName(botChatProfile)
        if (!profileExists(canon)) return null
        return DeliveryTarget(BOT_CHAT_PLATFORM, canon, null)
    }
    if (deliverValue == "origin") {
        if (origin != null) {
            return DeliveryTarget(
                platform = origin.platform,
                chatId = origin.chatId,
                threadId = originDeliveryThread(origin, homeProvider),
                resolvedFrom = "origin"
            )
        }
        for (platformName in HOME_TARGET_ENV_VARS.keys) {
            val home = homeProvider.homeChannel(platformName) ?: continue
            if (home.chatId.isEmpty()) continue
            return DeliveryTarget(
                platform = platformName,
                chatId = home.chatId,
                threadId = home.threadId,
                resolvedFrom = "origin_fallback"
            )
        }
        return null
    }
    if (":" in deliverValue) {
        val platformName = deliverValue.substringBefore(":")
        val rest = deliverValue.substringAfter(":")
        val platformKey = platformName.lowercase()
        val (chatId, threadId, resolutionError) = resolveSendTarget(platformKey, rest)
        if (resolutionError != null) return null
        if (chatId == null) return null
        var finalThreadId = threadId
        if (finalThreadId == null && platformKey == "slack" && origin != null &&
            origin.platform.lowercase() == platformKey &&
            origin.chatId == chatId && origin.threadId != null &&
            !originThreadIsStale(origin, homeProvider)
        ) {
            finalThreadId = origin.threadId
        }
        return DeliveryTarget(
            platform = platformName,
            chatId = chatId,
            threadId = finalThreadId,
            resolvedFrom = "explicit"
        )
    }
    val platformName = deliverValue
    val homeProvenance: String? = if (fromBroadcast) null else "home"
    if (origin != null && origin.platform == platformName) {
        val home = homeProvider.homeChannel(platformName)
        if (home != null && home.chatId.isNotEmpty()) {
            return DeliveryTarget(
                platform = platformName,
                chatId = home.chatId,
                threadId = home.threadId,
                resolvedFrom = homeProvenance
            )
        }
        return DeliveryTarget(
            platform = platformName,
            chatId = origin.chatId,
            threadId = origin.threadId
        )
    }
    if (platformName.lowercase() !in KNOWN_DELIVERY_PLATFORMS) return null
    val home = homeProvider.homeChannel(platformName) ?: return null
    if (home.chatId.isEmpty()) return null
    return DeliveryTarget(
        platform = platformName,
        chatId = home.chatId,
        threadId = home.threadId,
        resolvedFrom = homeProvenance
    )
}

/** `all` ko har home-target platform par expand karo jiska chat_id configured hai. */
fun expandRoutingTokens(
    part: String,
    homeProvider: HomeChannelProvider
): List<String> {
    if (part.lowercase() !in ROUTING_TOKENS) return listOf(part)
    return HOME_TARGET_ENV_VARS.keys.filter { platform ->
        homeProvider.homeChannel(platform)?.chatId?.isNotEmpty() == true
    }
}

/**
 * Comma-separated `deliver` se saare targets resolve karo — asal
 * `_resolve_delivery_targets`. Dedup (platform, chat_id, thread_id)
 * par; provenance OR-merge me strong tag jeetta hai (origin >
 * origin_fallback/home > explicit), chahe `all` aur `origin` kis
 * order me likhe hon. `for_failure=true` par `failure_deliver` lane
 * se resolve hota hai (na ho toh `deliver` hi).
 */
fun resolveDeliveryTargets(
    deliver: String,
    failureDeliver: String?,
    origin: DeliveryOrigin?,
    forFailure: Boolean,
    homeProvider: HomeChannelProvider,
    resolveSendTarget: (platform: String, targetRef: String) -> Triple<String?, String?, String?>,
    profileExists: (String) -> Boolean,
    normalizeProfileName: (String) -> String = { it.trim().lowercase() }
): List<DeliveryTarget> {
    val laneValue = deliveryLaneValue(deliver, failureDeliver, forFailure)
    val normalized = normalizeDeliverValue(laneValue)
    if (normalized == "local") return emptyList()
    val seen = LinkedHashMap<Triple<String, String, String?>, DeliveryTarget>()
    val targets = mutableListOf<DeliveryTarget>()
    for (raw in normalized.split(",")) {
        val part = raw.trim()
        if (part.isEmpty()) continue
        val fromBroadcast = part.lowercase() in ROUTING_TOKENS
        for (expanded in expandRoutingTokens(part, homeProvider)) {
            val target = resolveSingleDeliveryTarget(
                deliverValue = expanded,
                origin = origin,
                homeProvider = homeProvider,
                resolveSendTarget = resolveSendTarget,
                profileExists = profileExists,
                normalizeProfileName = normalizeProfileName,
                fromBroadcast = fromBroadcast
            ) ?: continue
            val key = Triple(target.platform.lowercase(), target.chatId, target.threadId)
            val kept = seen[key]
            if (kept == null) {
                seen[key] = target
                targets.add(target)
            } else {
                val newRank = MIRROR_PROVENANCE_RANK[target.resolvedFrom] ?: 0
                val keptRank = MIRROR_PROVENANCE_RANK[kept.resolvedFrom] ?: 0
                if (newRank > keptRank) {
                    val idx = targets.indexOf(kept)
                    val upgraded = kept.copy(resolvedFrom = target.resolvedFrom)
                    seen[key] = upgraded
                    if (idx >= 0) targets[idx] = upgraded
                }
            }
        }
    }
    return targets
}

/**
 * Koi target resolve na ho toh outcome — asal `_unresolved_delivery_outcome`.
 * "local" aur origin-less "origin" galti nahi (CLI jobs kabhi origin
 * capture nahi karte — har run par spurious error aata, #43014).
 * Baaki deliver value par error string.
 */
fun unresolvedDeliveryOutcome(deliver: String, failureDeliver: String?, forFailure: Boolean): String? {
    val laneValue = normalizeDeliverValue(deliveryLaneValue(deliver, failureDeliver, forFailure))
    if (laneValue == "local") return null
    if (laneValue == "origin") return null
    return "no delivery target resolved for deliver=$laneValue"
}

/**
 * Cron delivery ke liye platforms ki list (UI ke liye) — asal
 * `cron_delivery_targets`: valid delivery platform AND gateway-configured;
 * `homeTargetSet` batata hai home channel hai ya nahi.
 */
data class CronDeliveryTargetInfo(
    val id: String,
    val name: String,
    val homeTargetSet: Boolean,
    val homeEnvVar: String?
)

fun cronDeliveryTargets(
    connectedPlatforms: Set<String>,
    homeProvider: HomeChannelProvider,
    profileNames: List<String>
): List<CronDeliveryTargetInfo> {
    val targets = mutableListOf<CronDeliveryTargetInfo>()
    for (name in HOME_TARGET_ENV_VARS.keys) {
        if (name !in connectedPlatforms) continue
        if (name.lowercase() !in KNOWN_DELIVERY_PLATFORMS) continue
        val home = homeProvider.homeChannel(name)
        targets.add(
            CronDeliveryTargetInfo(
                id = name,
                name = name.replace("_", " ").split(" ").joinToString(" ") {
                    it.replaceFirstChar { c -> c.uppercaseChar() }
                },
                homeTargetSet = home?.chatId?.isNotEmpty() == true,
                homeEnvVar = HOME_TARGET_ENV_VARS[name]
            )
        )
    }
    for (profileName in profileNames) {
        targets.add(
            CronDeliveryTargetInfo(
                id = "$BOT_CHAT_PLATFORM:$profileName",
                name = "Bot Chat ($profileName)",
                homeTargetSet = true,
                homeEnvVar = null
            )
        )
    }
    return targets
}

// --- Media ---

/** Media file — asal `(path, is_voice)` tuple. */
data class MediaFile(val path: String, val isVoice: Boolean)

/**
 * Ek hi deliverable extension list — asal `MEDIA_DELIVERY_EXTS`
 * (images, video, audio, documents, spreadsheets/data, geo, presentations,
 * archives, web). Cleanup regex bhi isi se banta hai taaki tag sirf tab
 * strip ho jab uski extension deliver ho sakti hai (asal #34517).
 */
val MEDIA_DELIVERY_EXTS: Set<String> = setOf(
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

/** Bare extensions, longest-first — asal `_MEDIA_EXT_ALTERNATION`. */
private val MEDIA_EXT_ALTERNATION: String =
    MEDIA_DELIVERY_EXTS.map { it.removePrefix(".") }
        .sortedByDescending { it.length }.joinToString("|")

/** CJK terminators — asal `_MEDIA_CJK_TERMINATORS`. */
private val MEDIA_CJK_TERMINATORS: String =
    "（）〈〉《》：，。；！？、\u201c\u201d\u2018\u2019【】"

/**
 * Known-extension MEDIA tag — asal `MEDIA_TAG_CLEANUP_RE`. Non-greedy path
 * extension + lookahead se bandha hai (bina lookahead ke `+?` sirf ek
 * akshar pakadta hai); path me space bhi chal sakte hain.
 */
val MEDIA_TAG_CLEANUP_RE: Regex = Regex(
    """[`"'*_]{0,3}MEDIA:\s*(?<path>`[^`\n]+?`|"[^"\n]+?"|'[^'\n]+?'|(?:~/|/|[A-Za-z]:[/\\])\S+?(?:[^\S\n]+\S+?)*?\.(?:$MEDIA_EXT_ALTERNATION))(?=[\s`"'_,;:)\]}\[$MEDIA_CJK_TERMINATORS]|MEDIA:|\.(?:\s|$)|$)[`"'*_]{0,3}\.?""",
    RegexOption.IGNORE_CASE
)

/**
 * Bina-ext / unknown-ext MEDIA tag — asal `MEDIA_EXTENSIONLESS_TAG_RE`.
 * Sirf tab deliver hota hai jab [validateMediaDeliveryPath] maan le
 * (asal #36060); bare form whitespace-bounded hai taaki agla MEDIA tag
 * ya prose path me ghul na jaye (asal #68773).
 */
val MEDIA_EXTENSIONLESS_TAG_RE: Regex = Regex(
    """[`"'*_]{0,3}MEDIA:\s*(?<path>`[^`\n]+`|"[^"\n]+"|'[^'\n]+'|(?:~/|/|[A-Za-z]:[/\\])[^\s\n`"']+?)(?=[`"'\s,;:)\]}\[$MEDIA_CJK_TERMINATORS]|MEDIA:|$)[`"'*_]{0,3}\s*""",
    RegexOption.IGNORE_CASE
)

/**
 * MEDIA tag ka path saaf karo — asal `_normalize_media_tag_path`:
 * milte-julte surrounding quotes hatayein, phir aage se quote chars
 * aur peeche se `` `"',.;:)}] `` hatayein.
 */
fun normalizeMediaTagPath(raw: String): String {
    var path = raw.trim()
    if (path.length >= 2 && path.first() == path.last() && path.first() in "`\"'") {
        path = path.substring(1, path.length - 1).trim()
    }
    path = path.trimStart('`', '"', '\'')
    path = path.trimEnd('`', '"', '\'', '.', ',', ';', ':', ')', '}', ']')
    return path
}

/** Path ki extension MEDIA_DELIVERY_EXTS se bahar hai ya hai hi nahi — asal `_path_lacks_deliverable_extension`. */
fun pathLacksDeliverableExtension(path: String): Boolean {
    val name = path.substringAfterLast("/")
    val suffix = if ("." in name) "." + name.substringAfterLast(".").lowercase() else ""
    return suffix !in MEDIA_DELIVERY_EXTS
}

/**
 * Extensionless tag -> validated on-disk `(safe_path, end_offset)` ya null —
 * asal `_match_extensionless_path` (#24032): pehle captured path, phir
 * single spaces ke paar 8 tokens tak badhate hue (newline ya agle MEDIA:
 * se aage nahi); pehla validating extension jeetta hai.
 *
 * NOTE: maujooda source me token wali line redacted hai
 * (`token=<redacted>`); yahan uske istemal (`tok_end = pos + token.end()`)
 * se `\s*\S+` token ke roop me banaya gaya hai.
 */
fun matchExtensionlessPath(
    scanText: String,
    match: MatchResult,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): Pair<String, Int>? {
    val pathGroup = match.groups["path"] ?: return null
    val path = normalizeMediaTagPath(pathGroup.value)
    if (path.isEmpty()) return null
    validate(path)?.let { return it to pathGroup.range.last + 1 }
    val start = pathGroup.range.first
    var segment = scanText.substring(start).substringBefore("\n")
    val nxt = segment.indexOf("MEDIA:", 1)
    if (nxt != -1) segment = segment.substring(0, nxt)
    var pos = pathGroup.range.last + 1 - start
    val tokenRe = Regex("""\s*\S+""")
    repeat(8) {
        val token = tokenRe.find(segment.substring(pos)) ?: return null
        val tokEnd = pos + token.value.length
        val candidate = normalizeMediaTagPath(segment.substring(0, tokEnd))
        validate(candidate)?.let { return it to start + tokEnd }
        pos = tokEnd
    }
    return null
}

/** Extensionless matches — asal `_extensionless_media_matches`. */
fun extensionlessMediaMatches(
    masked: String,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): List<Triple<MatchResult, String, Int>> {
    val out = mutableListOf<Triple<MatchResult, String, Int>>()
    for (match in MEDIA_EXTENSIONLESS_TAG_RE.findAll(masked)) {
        val path = normalizeMediaTagPath(match.groups["path"]?.value.orEmpty())
        if (path.isNotEmpty() && pathLacksDeliverableExtension(path)) {
            val resolved = matchExtensionlessPath(masked, match, validate)
            if (resolved != null) out.add(Triple(match, resolved.first, resolved.second))
        }
    }
    return out
}

/** Spans ko space se blank karo (offset-preserving) — asal `_blank_spans`. */
fun blankSpans(text: String, spans: List<Pair<Int, Int>>): String {
    val chars = text.toCharArray()
    for ((start, end) in spans) {
        for (j in start.coerceAtLeast(0) until end.coerceAtMost(chars.size)) {
            if (chars[j] != '\n') chars[j] = ' '
        }
    }
    return String(chars)
}

/** Spans delete karo (overlap merge karke) — asal `_delete_spans`. */
fun deleteSpans(text: String, spans: List<Pair<Int, Int>>): String {
    if (spans.isEmpty()) return text
    val merged = mutableListOf<Pair<Int, Int>>()
    for ((s, e) in spans.sortedBy { it.first }) {
        if (merged.isNotEmpty() && s <= merged.last().second) {
            merged[merged.lastIndex] = merged.last().first to maxOf(merged.last().second, e)
        } else {
            merged.add(s to e)
        }
    }
    val chars = text.toCharArray().toMutableList()
    for ((start, end) in merged.asReversed()) {
        val lo = start.coerceIn(0, chars.size)
        val hi = end.coerceIn(0, chars.size)
        repeat(hi - lo) { chars.removeAt(lo) }
    }
    return chars.joinToString("")
}

/**
 * Fenced code, inline code aur blockquotes blank karo — asal
 * `_mask_protected_spans` (#35695): MEDIA path wale backtick quote
 * aur validate hone wala poora inline-code tag scannable rehte hain.
 */
fun maskProtectedSpans(
    content: String,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): String {
    val spans = mutableListOf<Pair<Int, Int>>()
    val fencedRe = Regex("""```[^\n]*\n.*?```""", RegexOption.DOT_MATCHES_ALL)
    for (m in fencedRe.findAll(content)) spans.add(m.range.first to m.range.last + 1)
    val inlineRe = Regex("""`[^`\n]+`""")
    for (m in inlineRe.findAll(content)) {
        val start = m.range.first
        val before = content.substring(maxOf(0, start - 20), start)
        // MEDIA path ka backtick quote hai, inline code nahi.
        if (Regex("""MEDIA:\s*$""").containsMatchIn(before)) continue
        val inner = m.value.substring(1, m.value.length - 1).trim()
        if (inner.uppercase().startsWith("MEDIA:")) {
            val candidate = normalizeMediaTagPath(inner.substring(6))
            if (candidate.isNotEmpty() && validate(candidate) != null) continue
        }
        spans.add(m.range.first to m.range.last + 1)
    }
    val quoteRe = Regex("""^>.*$""", RegexOption.MULTILINE)
    for (m in quoteRe.findAll(content)) spans.add(m.range.first to m.range.last + 1)
    return blankSpans(content, spans)
}

/**
 * JSON string values ke andar ke MEDIA tags blank karo — asal
 * `_mask_json_string_media` (#34375): sirf value-context strings
 * (`:,{[` ke baad wali quote) aur bare paths.
 */
fun maskJsonStringMedia(content: String): String {
    if ('"' !in content || "MEDIA:" !in content) return content
    val valueRe = Regex("""(?<=[:,{\[])\s*"((?:[^"\\\n]|\\.)*)"""")
    val bareRe = Regex("""MEDIA:\s*(?:~/|/|[A-Za-z]:[/\\])""")
    val spans = mutableListOf<Pair<Int, Int>>()
    for (m in valueRe.findAll(content)) {
        val g = m.groups[1] ?: continue
        if (bareRe.containsMatchIn(g.value)) spans.add(g.range.first to g.range.last + 1)
    }
    return blankSpans(content, spans)
}

/** Text ke ant me `<|eos|>` tokens ka run kahan se shuru hota hai, warna -1 — asal `_terminal_sentinel_start`. */
fun terminalSentinelStart(text: String): Int {
    val sentinel = "<|eos|>"
    var end = text.length
    while (end > 0 && text[end - 1].isWhitespace()) end--
    var start = end
    while (start >= sentinel.length && text.substring(start - sentinel.length, start) == sentinel) {
        start -= sentinel.length
    }
    return if (start < end) start else -1
}

/** Scan ke liye masked copy — asal `_mask_media_scan_text` (code/quotes/JSON + terminal sentinel). */
fun maskMediaScanText(
    content: String,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): String {
    var masked = maskJsonStringMedia(maskProtectedSpans(content, validate))
    val start = terminalSentinelStart(content)
    if (start >= 0) {
        val end = content.length - content.reversed().takeWhile { it.isWhitespace() }.length
        masked = blankSpans(masked, listOf(start to end))
    }
    return masked
}

/** Delete karne layak tag spans — asal `_deliverable_tag_spans`. */
fun deliverableTagSpans(
    text: String,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): List<Pair<Int, Int>> {
    val masked = maskMediaScanText(text, validate)
    val spans = mutableListOf<Pair<Int, Int>>()
    for (m in MEDIA_TAG_CLEANUP_RE.findAll(masked)) spans.add(m.range.first to m.range.last + 1)
    for ((match, _, end) in extensionlessMediaMatches(masked, validate)) {
        spans.add(match.range.first to end)
    }
    val start = terminalSentinelStart(text)
    if (spans.isNotEmpty() && start >= 0) {
        val end = text.length - text.reversed().takeWhile { it.isWhitespace() }.length
        spans.add(start to end)
    }
    return spans
}

/**
 * `MEDIA:<path>` tags nikaalo aur text saaf karo — asal
 * `BasePlatformAdapter.extract_media`, poora roop.
 *
 * - `[[audio_as_voice]]` / `[[as_document]]` directives hataye jate hain
 *   (message-global); is_voice sirf audio ext par lagta hai.
 * - Masked copy scan hoti hai (code, quotes, JSON values, terminal
 *   sentinel) — code me likhe example MEDIA path kabhi deliver nahi
 *   hote (asal #35695 / #34375).
 * - Known-ext tag bina disk check ke nikalta hai (file na mile toh send
 *   wale hisse me error aata hai, tag chupke se nahi ghum hota);
 *   bina-ext / unknown-ext tag sirf [validate] maan le tabhi (asal #36060).
 * - Ek hi file do baar likhi ho toh ek baar upload hoti hai (dedupe,
 *   pehli occurrence jeetti hai — asal #29131).
 * - Tag spans masked copy se nikal kar asal text se delete hote hain —
 *   code ke andar wale tag text me bache rehte hain (asal #16434).
 */
fun extractMediaTags(
    content: String,
    validate: (String) -> String? = { validateMediaDeliveryPath(it) }
): Pair<List<MediaFile>, String> {
    val media = mutableListOf<MediaFile>()
    val hasVoiceTag = "[[audio_as_voice]]" in content
    var cleaned = content.replace("[[audio_as_voice]]", "").replace("[[as_document]]", "")
    val scanContent = maskMediaScanText(content, validate)
    val seenPaths = LinkedHashSet<String>()
    fun add(path: String) {
        // is_voice sirf audio ke liye: voice-flagged image photo batch se bahar nikal jati.
        if (path !in seenPaths) {
            seenPaths.add(path)
            val ext = "." + path.substringAfterLast(".", "").lowercase()
            media.add(MediaFile(path, hasVoiceTag && ext in AUDIO_EXTS))
        }
    }
    for (match in MEDIA_TAG_CLEANUP_RE.findAll(scanContent)) {
        val path = normalizeMediaTagPath(match.groups["path"]?.value.orEmpty())
        if (path.isNotEmpty()) {
            try {
                add(expandUserPath(path))
            } catch (e: Exception) {
                continue
            }
        }
    }
    for ((_, safePath, _) in extensionlessMediaMatches(scanContent, validate)) {
        add(safePath)
    }
    if (media.isNotEmpty()) {
        val spans = deliverableTagSpans(cleaned, validate)
        if (spans.isNotEmpty()) {
            cleaned = Regex("\n{3,}").replace(deleteSpans(cleaned, spans), "\n\n").trim()
        }
    }
    return media to cleaned
}

/** `~` ko user home se expand karo (Android par filesDir hi home hota hai — caller path deta hai). */
fun expandUserPath(path: String): String {
    if (!path.startsWith("~/") && path != "~") return path
    val home = System.getProperty("user.home").orEmpty()
    if (home.isEmpty()) return path
    return home + path.substring(1)
}

/**
 * Media delivery ke liye safe absolute path — asal
 * `validate_media_delivery_path` ka roop. Symlink resolve hota hai;
 * file maujood + regular honi chahiye; credential/system denylist
 * (`/etc`, `/proc`, `/sys`, `/dev`, `.ssh`, `.env`, `.git`,
 * `credentials`, `*.pem`/`*.key`) kabhi nahi. Non-strict: denylist ke
 * bahar sab chalega. Strict: allowed roots ke andar, ya recency
 * window me fresh file honi chahiye.
 */
fun validateMediaDeliveryPath(
    path: String,
    allowedRoots: List<String> = emptyList(),
    strict: Boolean = false,
    recentWindowSeconds: Long = 600,
    nowMillis: Long = System.currentTimeMillis()
): String? {
    if (path.isEmpty() || '\u0000' in path) return null
    val expanded = expandUserPath(path)
    val file = try {
        File(expanded).canonicalFile
    } catch (e: Exception) {
        return null
    }
    if (!file.isAbsolute || !file.isFile) return null
    val resolved = file.absolutePath
    if (isDeniedMediaPath(resolved)) return null
    for (root in allowedRoots) {
        val rootFile = try {
            File(expandUserPath(root)).canonicalFile
        } catch (e: Exception) {
            continue
        }
        if (isPathWithin(resolved, rootFile.absolutePath)) return resolved
    }
    if (!strict) return resolved
    if (recentWindowSeconds > 0) {
        val ageMillis = nowMillis - file.lastModified()
        if (ageMillis in 0..(recentWindowSeconds * 1000)) return resolved
    }
    return null
}

/** Credential/system denylist — asal `_path_under_denied_prefix` ka roop. */
fun isDeniedMediaPath(resolvedPath: String): Boolean {
    val lower = resolvedPath.lowercase()
    val deniedPrefixes = listOf("/etc/", "/proc/", "/sys/", "/dev/")
    if (deniedPrefixes.any { lower.startsWith(it) }) return true
    val segments = lower.split("/")
    if (".ssh" in segments || ".git" in segments || "credentials" in segments) return true
    val name = lower.substringAfterLast("/")
    if (name == ".env" || name.startsWith(".env.")) return true
    if (name.endsWith(".pem") || name.endsWith(".key")) return true
    return false
}

/** Path `root` ke andar hai ya nahi (segment boundary par). */
fun isPathWithin(path: String, root: String): Boolean {
    val cleanRoot = root.trimEnd('/')
    return path == cleanRoot || path.startsWith("$cleanRoot/")
}

/** Media file ko kaunse sender se bhejna hai — asal `_send_media_via_adapter`. */
fun shouldSendMediaAsAudio(platform: String, ext: String, isVoice: Boolean): Boolean {
    val normalizedExt = ext.lowercase()
    if (normalizedExt !in AUDIO_EXTS) return false
    if (platform.lowercase() != "telegram") return true
    return isVoice || normalizedExt in TELEGRAM_AUDIO_ATTACHMENT_EXTS
}

/** Adapter media method — asal `send_voice` / `send_video` / `send_image_file` / `send_document`. */
enum class CronMediaMethod { SEND_IMAGE_FILE, SEND_VIDEO, SEND_VOICE, SEND_DOCUMENT }

fun mediaMethodFor(platform: String, path: String, isVoice: Boolean): CronMediaMethod {
    val ext = "." + path.substringAfterLast(".", "").lowercase()
    if (shouldSendMediaAsAudio(platform, ext, isVoice)) return CronMediaMethod.SEND_VOICE
    if (ext in VIDEO_EXTS) return CronMediaMethod.SEND_VIDEO
    if (ext in IMAGE_EXTS) return CronMediaMethod.SEND_IMAGE_FILE
    return CronMediaMethod.SEND_DOCUMENT
}

// --- Delivery confirmation ---

/** Adapter send ka natija — asal `SendResult` ka chhota roop (success/message_id/error). */
data class CronSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    /** Silence-narration filter jaisa: success=true par delivered=false ho toh reject. */
    val delivered: Boolean? = null
)

enum class DeliveryConfirmation { CONFIRMED, UNVERIFIED, FAILED }

/**
 * Send ki pushti — asal `_confirm_adapter_delivery`. `None` ya bina
 * `success` ke kabhi success nahi (gateway ne kuch bheja hi nahi hoga,
 * #47056). `delivered=false` success=true ko bhi reject karta hai.
 * Bina message_id ke success UNVERIFIED hai (bare SendResult — Slack /
 * Matrix / Mattermost) — delivered mana jata hai, par record hota hai.
 */
fun confirmAdapterDelivery(result: CronSendResult?): DeliveryConfirmation {
    if (result == null) return DeliveryConfirmation.FAILED
    if (!result.success) return DeliveryConfirmation.FAILED
    if (result.delivered == false) return DeliveryConfirmation.FAILED
    if (result.messageId == null) return DeliveryConfirmation.UNVERIFIED
    return DeliveryConfirmation.CONFIRMED
}

/** Default redaction — asal fail-closed scrub (EgressRedaction, force=true). */
fun defaultCronRedact(text: String): String =
    EgressRedaction.redactSensitiveText(text, force = true)
