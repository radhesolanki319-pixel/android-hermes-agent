package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `send_message` tool — PARITY_LIST §6a (`send_message` tool (agent
 * messaging platforms par sandesh bheje)).
 *
 * Asal roop: `tools/send_message_tool.py` (766 lines) — cross-platform
 * send / list / react ka tool star. Sender aur routing ka bhaari hissa
 * pehle se `SendMessageSenders.kt` me hai (`sendToPlatform` + saare
 * standalone senders), target parsing `SendMessageTargets.kt` me hai;
 * is file me woh upar wala orchestration hai jo ab tak nahi bana tha:
 * action dispatch, `_handle_send` ka poora kram, `_handle_list`,
 * `_handle_react`, platform-config resolution, home-channel fallback,
 * cron duplicate-skip, Slack user→DM resolution ka sahi sthan, relay
 * egress authorization (`gateway/relay/egress.py` ka port) aur session
 * mirror.
 *
 * ⭐ Asal design (hu-ba-hu): `send_message` jaan-boojh kar
 * agent-callable model tool ke roop me register NAHI hota (asal
 * `toolsets.py`: "there is deliberately no agent-callable send_message
 * tool") — iske asal caller cron delivery, `hermes send` CLI, kanban
 * notifier aur opt-in MCP server hain. Android me bhi waisa hi: yeh
 * handler `messaging` toolset me hai jo `Toolsets.API_SERVER` me NAHI
 * hai (model ko khud nahi dikhta); andar ke caller (cron, MCP,
 * kanban) `executeSendMessage` ko seedha bula sakte hain.
 *
 * Android roop ke seam (HermesApp wiring karega):
 * - `SendMessageConfigSource` — gateway config ka Android roop:
 *   platform configs Settings/Keystore se, home channels wahi se.
 *   Koi token/key code me kabhi nahi.
 * - `SendMessageMirror` — `gateway/mirror.py` ka seam; na ho toh
 *   mirror chup-chaap skip (asal bhi best-effort hai).
 * - Relay guard ke do seam (`relayFronted`, `relayAttested`) — asal
 *   hosted-relay connector (§9) judne par HermesApp dega; tab tak
 *   `relayFronted = null` ka matlab hai "relay module hi nahi" (asal
 *   ImportError-absence wala rasta — guard lagu nahi hota). Dhyaan:
 *   seam maujood hokar fail kare toh guard FAIL-CLOSED hai (asal
 *   `RelayRouteUnknown` wala vyavhaar) — kabhi fail-open nahi.
 *
 * Asal se chhote antar (saaf likhe hue):
 * - Plugin platform jo registry me hai par built-in enum me nahi,
 *   asal Python me `Platform(name)` par atak jata tha; Android me
 *   registry entry hi pehchan hai (enum isi registry ka aaina hai).
 * - Custom plugin `send_message_handler` ko asal poora typed request
 *   (`args`) deta hai; Android ke `SendPlatformEntry.sendMessageHandler`
 *   ki signature tay hai — `args` aage nahi jata (WhatsApp `mentions`
 *   jata hai, asal jaisa).
 */

// --- seams ---

/**
 * Gateway config ka seam — asal `load_gateway_config()` +
 * `get_secret()` + session context env ka Android roop.
 * Saare credentials Settings/Keystore se aayenge (HermesApp dega).
 */
interface SendMessageConfigSource {
    /** Platform ka config — na bana ho ya band ho toh bhi wapas aa sakta hai (enabled jaanch caller ki hai); bilkul na ho toh null. */
    fun platformConfig(platformName: String): SendPlatformConfig?

    /** Operator ka home channel id — na ho toh null. */
    fun homeChannelId(platformName: String): String?

    /** Session context env (asal `get_session_env`) — na ho toh khaali. */
    fun sessionEnv(key: String): String = ""

    /** Secret store se maan (asal `get_secret`) — na ho toh khaali. */
    fun secret(name: String): String = ""

    /** Asal `_weixin_env_pconfig` — Weixin sirf secrets se bana config; na bane toh null. */
    fun weixinEnvConfig(): SendPlatformConfig? = null

    /** `_not_configured_error` ke "Looked in:" hisse ka Android roop — kya-kya jaancha gaya (sirf naam/haalat, maan kabhi nahi). */
    fun configDiagnostics(platformName: String): String = ""
}

/** Session mirror seam — asal `gateway/mirror.py::mirror_to_session` (best-effort; false = mirror nahi hua). */
fun interface SendMessageMirror {
    fun mirror(
        platformName: String,
        chatId: String,
        text: String,
        threadId: String?,
        sourceLabel: String,
        userId: String?
    ): Boolean
}

/**
 * Relay attestation seam — asal `attested_relay_targets` ka srot:
 * ek platform ke woh chat ids jinki provenance gateway dikha sakta hai
 * (home channel + channel directory + apne session origins — teenon ka
 * sangam implementation ke andar hota hai).
 */
fun interface RelayAttestedTargets {
    fun targets(platformName: String): Set<String>
}

/** Relay routing tay na ho paye — asal `RelayRouteUnknown`; hamesha FAIL-CLOSED (mana) me badalta hai. */
class RelayRouteUnknown(message: String) : RuntimeException(message)

/** Tool ke saare seam ek jagah — HermesApp banayega, jaanch me fake. */
class SendMessageDeps(
    val registry: SendMessagePlatformRegistry,
    val directory: ChannelDirectoryStore? = null,
    val configSource: SendMessageConfigSource,
    val liveLookup: LiveAdapterLookup? = null,
    val http: SendMessageHttp,
    val multipartHttp: SendMessageMultipartHttp,
    val putHttp: SendMessagePutHttp,
    /** MEDIA path validation — asal `filter_media_delivery_paths` ka validate (default: app ki media policy). */
    val mediaValidate: (String) -> String? = { validateMediaDeliveryPath(it) },
    val mirror: SendMessageMirror? = null,
    /** Relay ke fronted platforms — null = relay module hi maujood nahi (guard lagu nahi); fail ho toh RelayRouteUnknown. */
    val relayFronted: (() -> Set<String>)? = null,
    val relayAttested: RelayAttestedTargets? = null,
    /** Turn interrupt jaanch — asal `tools.interrupt.is_interrupted` (session id ke saath). */
    val interruptCheck: (String?) -> Boolean = { false }
)

// --- target resolution (asal `_resolve_tool_target`) ---

/** `resolveToolTarget` ka natija — asal tuple `(platform_name, chat_id, thread_id, error)`. */
data class ResolvedToolTarget(
    val platformName: String,
    val chatId: String?,
    val threadId: String?,
    val error: String?
)

/**
 * Asal `_resolve_tool_target` — `target` ko pehle `:` par todo:
 * platform naam (lowercase) + baaki ref. Ref na ho toh chat_id null
 * (caller home channel par girta hai).
 */
fun resolveToolTarget(
    target: String,
    registry: SendMessagePlatformRegistry?,
    directory: ChannelDirectoryStore?,
    passUnresolvedReferences: Boolean = false
): ResolvedToolTarget {
    val platformName = target.substringBefore(":").trim().lowercase()
    val targetRef = if (":" in target) target.substringAfter(":").trim().ifEmpty { null } else null
    if (targetRef == null) return ResolvedToolTarget(platformName, null, null, null)
    val (chatId, threadId, error) = resolveSendTarget(
        platformName, targetRef, registry, directory, passUnresolvedReferences
    )
    return ResolvedToolTarget(platformName, chatId, threadId, error)
}

// --- relay egress authorization (asal `gateway/relay/egress.py`) ---

/** Asal `EGRESS_DECLINE_CODE` — connector structured decline par yeh code lagata hai. */
const val EGRESS_DECLINE_CODE: String = "egress_declined"

/** Asal `EGRESS_DECLINE_MARKER` — connector ke uniform decline vaakya ka tukda (sirf yahi match hota hai). */
const val EGRESS_DECLINE_MARKER: String = "egress declined:"

/**
 * Asal `is_egress_decline` — natija connector ka MANA hai ya nahi:
 * fail hua ho + definite ho (ambiguous = ack lost = transport, mana
 * nahi) + decline code ya uniform decline text ho.
 */
fun isEgressDecline(result: Map<String, Any?>): Boolean {
    if (result["success"] == true) return false
    if (result["ambiguous"] == true) return false
    if ((result["code"]?.toString() ?: "") == EGRESS_DECLINE_CODE) return true
    return EGRESS_DECLINE_MARKER in (result["error"]?.toString() ?: "").lowercase()
}

/** Asal `decline_error` — connector ka decline text hu-ba-hu (gateway use badal kar nahi sunata). */
fun egressDeclineError(result: Map<String, Any?>): String {
    val error = result["error"]
    if (error != null && error.toString().isNotEmpty()) return error.toString()
    return "relay egress declined"
}

/**
 * Asal `_relay_fronted` — connector jin platforms ko front karta hai.
 * Seam na ho (module absent) toh khaali set (guard lagu nahi); seam
 * fail ho toh [RelayRouteUnknown] — khaali set lautana relay platform
 * ko "native" bata kar guard chhupa deta, isiliye fault aur absence
 * ek nahi hain. Naam case-normalized (asal ki seekh: "Discord" wala
 * mishran membership test se fisal jata tha).
 */
fun relayFrontedPlatforms(fronted: (() -> Set<String>)?): Set<String> {
    if (fronted == null) return emptySet()
    return try {
        fronted().map { it.trim().lowercase() }.toSet()
    } catch (e: RelayRouteUnknown) {
        throw e
    } catch (e: Exception) {
        throw RelayRouteUnknown("relay route discovery failed: ${e.message}")
    }
}

/**
 * Asal `relay_routed_platform` — is platform ka send relay connector
 * se bahar jayega ya nahi: `relay` plane khud, ya fronted platform
 * jiska is process me live native adapter NAHI hai (native adapter
 * hamesha jeetta hai — asal `resolve_delivery_transport` ki precedence).
 * `hasLiveNativeAdapter` fail ho toh [RelayRouteUnknown].
 */
fun relayRoutedPlatform(
    platformName: String,
    fronted: (() -> Set<String>)?,
    hasLiveNativeAdapter: (String) -> Boolean
): Boolean {
    val name = platformName.trim().lowercase()
    if (name.isEmpty()) return false
    if (name == "relay") return true
    if (name !in relayFrontedPlatforms(fronted)) return false
    return !hasLiveNativeAdapter(name)
}

/**
 * Asal `attested_relay_targets` — jin chat ids ki provenance gateway
 * dikha sakta hai. Generic `relay` plane ke liye sangam saare fronted
 * platforms par banta hai (relay session apne logical platform ke
 * naam se file hoti hai).
 */
fun attestedRelayTargets(
    platformName: String,
    fronted: (() -> Set<String>)?,
    attested: RelayAttestedTargets?
): Set<String> {
    if (attested == null) return emptySet()
    val name = platformName.trim().lowercase()
    val names = mutableSetOf(name)
    if (name == "relay") names += relayFrontedPlatforms(fronted)
    val out = mutableSetOf<String>()
    for (candidate in names) out += attested.targets(candidate)
    return out
}

/**
 * Asal `_is_unresolved_handle` — Telegram `@username` naam hai, id
 * nahi: provenance hamesha resolved ids rakhti hai, isiliye naam ko
 * id-set se milana hamesha mana hi karega. Chhoot sirf tab jab send
 * asal me connector tak jaye — native token maujood ho toh send
 * native jata hai aur chhoot ki buniyaad khatm. `nativeTokenProvided`
 * false ho toh credential probe chalti hai; probe fail ho toh
 * credential MAUJOOD mana jata hai (safe disha — chhoot wapas hoti hai).
 */
fun isUnresolvedRelayHandle(
    platformName: String,
    target: String,
    nativeToken: String?,
    nativeTokenProvided: Boolean,
    hasNativeCredential: (String) -> Boolean
): Boolean {
    if (platformName != "telegram" || !target.startsWith("@")) return false
    if (nativeTokenProvided) return nativeToken.isNullOrEmpty()
    return try {
        !hasNativeCredential(platformName)
    } catch (e: Exception) {
        false
    }
}

/**
 * Asal `authorize_relay_target` — relay destination naam lene layak
 * hai ya nahi; null = send aage badh sakta hai. Non-relay platforms
 * kabhi yaha nahi rukte (unka authorization unke adapter ka hai).
 *
 * Thread id DESTINATION ka hissa hai, sajawat nahi: Discord par
 * thread hi asal REST target hai, isiliye attested parent kisi
 * manmaane thread ki zamanat nahi de sakta — thread ko apni alag
 * attestation chahiye, parent se bandhi hui (`parent:thread` roop me).
 */
fun authorizeRelayTarget(
    platformName: String,
    chatId: String?,
    threadId: String?,
    nativeToken: String? = null,
    nativeTokenProvided: Boolean = false,
    fronted: (() -> Set<String>)? = null,
    attested: RelayAttestedTargets? = null,
    hasLiveNativeAdapter: (String) -> Boolean = { false },
    hasNativeCredential: (String) -> Boolean = { true }
): String? {
    val routed = try {
        relayRoutedPlatform(platformName, fronted, hasLiveNativeAdapter)
    } catch (e: RelayRouteUnknown) {
        // Routing tay nahi — "relay nahi" kehna guard ko chhupa deta;
        // isiliye ajnabi route = mana.
        return "Refusing to send to '$platformName': relay routing could not " +
            "be determined, so this destination could not be verified."
    }
    if (!routed) return null
    val target = chatId?.trim().orEmpty()
    if (target.isEmpty()) return null
    val name = platformName.trim().lowercase()
    val attestedSet = attestedRelayTargets(name, fronted, attested)
    if (target in attestedSet) {
        val thread = threadId?.trim().orEmpty()
        if (thread.isNotEmpty() && thread != target) {
            if ("$target:$thread" in attestedSet) return null
            return "Refusing to send to relay target '$name:$target:$thread': " +
                "the parent chat is attested but this gateway has no record of " +
                "the thread, and on this platform the thread IS the delivery " +
                "destination."
        }
        return null
    }
    // Telegram @username: authorization connector ki hai (uske paas
    // token hai, is process ke paas nahi) — asal comment wahi kehta hai.
    if (isUnresolvedRelayHandle(name, target, nativeToken, nativeTokenProvided, hasNativeCredential)) {
        return null
    }
    return "Refusing to send to unattested relay target '$name:$target': " +
        "this gateway has no record of that destination. Use " +
        "send_message(action='list') to see the targets it can reach."
}

// --- chhote sahayak (asal ke private helpers) ---

/**
 * Asal `_not_configured_error` ka Android roop — pehla vaakya asal
 * jaisa; "Looked in:" ki tafseel config source deta hai (sirf
 * naam/haalat — credentials ke maan kabhi nahi).
 */
fun notConfiguredError(
    platformName: String,
    configSource: SendMessageConfigSource
): String {
    val detail = try {
        configSource.configDiagnostics(platformName)
    } catch (e: Exception) {
        ""
    }
    val base = "Platform '$platformName' is not configured."
    return if (detail.isNotBlank()) "$base Looked in: $detail." else base
}

/**
 * Asal `_home_chat_id` — `(chat_id, error)`: home channel config se;
 * Weixin `WEIXIN_HOME_CHANNEL` secret bhi manta hai (per-profile
 * target hai — asal wahi chetaavni deta hai); na mile toh actionable
 * galti jisme env naam bhi hai (`_HOME_CHANNEL_ENV_OVERRIDES` ke saath).
 */
fun homeChatId(
    configSource: SendMessageConfigSource,
    pconfig: SendPlatformConfig?,
    platformName: String
): Pair<String?, String?> {
    val home = pconfig?.homeChannelId ?: configSource.homeChannelId(platformName)
    if (!home.isNullOrEmpty()) return home to null
    if (platformName == "weixin") {
        val wxHome = configSource.secret("WEIXIN_HOME_CHANNEL").trim()
        if (wxHome.isNotEmpty()) return wxHome to null
    }
    val homeEnv = HOME_CHANNEL_ENV_OVERRIDES[platformName] ?: "${platformName.uppercase()}_HOME_CHANNEL"
    return null to ("No home channel set for $platformName to determine where to send the message. " +
        "Either specify a channel directly with '$platformName:CHANNEL_NAME', " +
        "or set a home channel via: hermes config set $homeEnv <channel_id>")
}

/** Asal `_describe_media_for_mirror` — sirf-media wale sandesh ka mirror saransh. */
fun describeMediaForMirror(mediaFiles: List<Pair<String, Boolean>>): String {
    if (mediaFiles.isEmpty()) return ""
    if (mediaFiles.size != 1) return "[Sent ${mediaFiles.size} media attachments]"
    val (mediaPath, isVoice) = mediaFiles[0]
    val ext = pythonSplitext(mediaPath).second.lowercase()
    if (isVoice && ext in SEND_VOICE_EXTS) return "[Sent voice message]"
    val kind = when (ext) {
        in SEND_IMAGE_EXTS -> "image"
        in SEND_VIDEO_EXTS -> "video"
        in SEND_AUDIO_EXTS -> "audio"
        else -> "document"
    }
    return "[Sent $kind attachment]"
}

/**
 * Asal `_maybe_skip_cron_duplicate_send` — cron ka auto-delivery usi
 * target par ja raha ho toh send_message wali copy rok do (dohra
 * sandesh na jaye); natija map ya null.
 */
fun maybeSkipCronDuplicateSend(
    configSource: SendMessageConfigSource,
    platformName: String,
    chatId: String,
    threadId: String?
): Map<String, Any?>? {
    val autoPlatform = configSource.sessionEnv("HERMES_CRON_AUTO_DELIVER_PLATFORM").trim().lowercase()
    val autoChatId = configSource.sessionEnv("HERMES_CRON_AUTO_DELIVER_CHAT_ID").trim()
    val autoThread = configSource.sessionEnv("HERMES_CRON_AUTO_DELIVER_THREAD_ID").trim().ifEmpty { null }
    if (autoPlatform.isEmpty() || autoChatId.isEmpty() ||
        autoPlatform != platformName || autoChatId != chatId || autoThread != threadId
    ) {
        return null
    }
    val targetLabel = "$platformName:$chatId" + (threadId?.let { ":$it" } ?: "")
    return mapOf(
        "success" to true,
        "skipped" to true,
        "reason" to "cron_auto_delivery_duplicate_target",
        "target" to targetLabel,
        "note" to ("Skipped send_message to $targetLabel. This cron job will already auto-deliver " +
            "its final response to that same target. Put the intended user-facing content in " +
            "your final response instead, or use a different target if you want an additional message.")
    )
}

/** Bare Slack user id (`U...`) ki pehchan — asal `_SLACK_USER_ID_RE` (poora match). */
private val SLACK_BARE_USER_ID_RE = Regex("\\s*(U[A-Z0-9]{8,})\\s*")

// --- action handlers ---

/** Asal `_handle_list` — channel directory ka display roop. */
fun handleSendMessageList(deps: SendMessageDeps): Map<String, Any?> {
    return try {
        mapOf("targets" to formatDirectoryForDisplay(deps.directory?.platforms() ?: emptyMap()))
    } catch (e: Exception) {
        sendError("Failed to load channel directory: ${e.message}")
    }
}

/**
 * Asal `_handle_react` — live gateway adapter se reaction lagao /
 * hatao; standalone fallback NAHI hai (reaction ko adapter ki live
 * message-id haalat chahiye). Relay egress floor send wali hi hai —
 * reaction bhi ek outbound kaam hai.
 */
suspend fun handleSendMessageReact(
    args: Map<String, Any?>,
    deps: SendMessageDeps,
    remove: Boolean
): Map<String, Any?> {
    val target = (args["target"] as? String) ?: ""
    val emoji = ((args["emoji"] as? String) ?: "").trim()
    val messageId = ((args["message_id"] as? String) ?: "").trim().ifEmpty { null }
    if (target.isEmpty() || (!remove && emoji.isEmpty())) {
        return sendError(
            if (remove) "'target' is required when action='unreact'"
            else "Both 'target' and 'emoji' are required when action='react'"
        )
    }
    // Platform-native ids (jaise photon GUIDs) kisi parser/directory se
    // nahi milte; adapter khud validate karta hai — isiliye
    // passUnresolvedReferences = true.
    val resolved = resolveToolTarget(target, deps.registry, deps.directory, passUnresolvedReferences = true)
    if (resolved.error != null) return sendError(resolved.error)
    val platformName = resolved.platformName
    if (platformName !in BUILTIN_SEND_PLATFORMS && deps.registry.entry(platformName) == null) {
        return sendError("Unknown platform: $platformName")
    }
    var chatId = resolved.chatId
    if (chatId == null) {
        chatId = deps.configSource.homeChannelId(platformName)
            ?: deps.configSource.platformConfig(platformName)?.homeChannelId
        if (chatId == null) {
            return sendError(
                "No chat specified and no home channel set for $platformName. " +
                    "Use '$platformName:chat_id'."
            )
        }
    }
    // React path ke paas apna pconfig snapshot nahi hai — yeh live
    // adapter se jata hai, native token se kabhi nahi; guard apni
    // credential probe khud karta hai (nativeTokenProvided = false).
    val relayDenial = authorizeRelayTarget(
        platformName, chatId, resolved.threadId,
        nativeTokenProvided = false,
        fronted = deps.relayFronted,
        attested = deps.relayAttested,
        hasLiveNativeAdapter = relayLiveNativeAdapter(deps),
        hasNativeCredential = relayNativeCredential(deps)
    )
    if (relayDenial != null) return sendError(relayDenial)

    val adapter = deps.liveLookup?.adapter(platformName)
        ?: return sendError(
            "Reactions require a live $platformName adapter in the running " +
                "gateway (not available from cron/standalone contexts)."
        )
    return try {
        val result = if (remove) adapter.removeReaction(chatId, messageId)
        else adapter.addReaction(chatId, messageId, emoji)
        if (result.success) mapOf("success" to true)
        else sendError(result.error ?: "Reaction failed")
    } catch (e: Exception) {
        sendError("Reaction failed: ${e.message}")
    }
}

/**
 * Asal `_handle_send` — poora kram (kram hi asal ki seekh hai):
 * sanitize → target resolve → interrupt → config resolve → media
 * extract/filter → home channel → cron duplicate-skip → Slack
 * user→DM resolution → relay authorization (Slack resolution ke
 * BAAD — pseudo-ids `user:`/`user_name:` kisi provenance me nahi
 * hote, upar lagana har Slack DM ko mana kar deta) → dispatch →
 * note/mirror/partial-success sajawat.
 */
suspend fun handleSendMessageSend(
    args: Map<String, Any?>,
    deps: SendMessageDeps
): Map<String, Any?> {
    val target = (args["target"] as? String) ?: ""
    val rawMessage = (args["message"] as? String) ?: ""
    if (target.isEmpty() || rawMessage.isEmpty()) {
        return sendError("Both 'target' and 'message' are required when action='send'")
    }
    // Lone surrogates platform SDK ke UTF-8 marshal ko crash karte
    // hain — har caller yahi se aata hai, isiliye scrub sabse pehle.
    val message = sanitizeSurrogates(rawMessage)
    val resolved = resolveToolTarget(target, deps.registry, deps.directory)
    if (resolved.error != null) return sendError(resolved.error)
    val platformName = resolved.platformName
    var chatId = resolved.chatId
    val threadId = resolved.threadId

    if (deps.interruptCheck(args["session_id"] as? String)) {
        return sendError("Interrupted")
    }

    // Asal `_resolve_platform_config` — plugin platform register hona
    // chahiye; bandh/gayab platform galti, siwaye Weixin ke jo sirf
    // secrets se bhi ban sakta hai.
    val entry = deps.registry.entry(platformName)
    if (entry == null && platformName !in BUILTIN_SEND_PLATFORMS) {
        return sendError(unknownPlatformError(platformName))
    }
    var pconfig = deps.configSource.platformConfig(platformName)
    if (pconfig == null || !pconfig.enabled) {
        pconfig = if (platformName == "weixin") deps.configSource.weixinEnvConfig() else null
    }
    if (pconfig == null) {
        return sendError(notConfiguredError(platformName, deps.configSource))
    }

    // [[as_document]] ko extract_media ke strip karne se pehle pakdo
    // (tasveerein asal bytes ke saath document bankar jati hain).
    val forceDocumentAttachments = "[[as_document]]" in message
    val (extractedMedia, cleanedMessage) = extractMediaTags(message, deps.mediaValidate)
    val mediaFiles = filterMediaDeliveryPaths(extractedMedia, deps.mediaValidate)
    val mediaDropped = extractedMedia
        .filter { deps.mediaValidate(it.first) == null }
        .map { it.first }
    val mirrorText = cleanedMessage.trim().ifEmpty { describeMediaForMirror(mediaFiles) }

    val usedHomeChannel = chatId == null
    if (usedHomeChannel) {
        val (homeId, homeError) = homeChatId(deps.configSource, pconfig, platformName)
        if (homeError != null) return sendError(homeError)
        chatId = homeId
    }
    val finalChatId = chatId ?: return sendError("No chat specified for $platformName")

    val duplicateSkip = maybeSkipCronDuplicateSend(deps.configSource, platformName, finalChatId, threadId)
    if (duplicateSkip != null) return duplicateSkip

    // Slack: user targets ko DM channel ids me kholo (conversations.open).
    var sendChatId = finalChatId
    if (platformName == "slack") {
        val bareUser = SLACK_BARE_USER_ID_RE.matchEntire(finalChatId)?.groupValues?.get(1)
        val dmTarget = if (bareUser != null) "user:$bareUser" else finalChatId
        if (dmTarget.startsWith("user:") || dmTarget.startsWith("user_name:")) {
            val (resolvedId, resolveError) = resolveSlackUserTarget(deps.http, pconfig.token ?: "", dmTarget)
            if (resolveError != null) return resolveError
            if (resolvedId != null) sendChatId = resolvedId
        }
    }

    // STHAN LOAD-BEARING hai — Slack user→DM resolution ke NEECHE hi
    // rahe (asal comment: upar lagane se har Slack DM mana ho gaya tha).
    // Thread id destination ka hissa hai: attested parent manmaane
    // thread ki zamanat nahi de sakta. native_token wahi hai jisse
    // dispatch bhejega (ek hi snapshot — asal ki seekh).
    val relayDenial = authorizeRelayTarget(
        platformName, sendChatId, threadId,
        nativeToken = pconfig.token,
        nativeTokenProvided = true,
        fronted = deps.relayFronted,
        attested = deps.relayAttested,
        hasLiveNativeAdapter = relayLiveNativeAdapter(deps),
        hasNativeCredential = relayNativeCredential(deps)
    )
    if (relayDenial != null) return sendError(relayDenial)

    // mentions sirf WhatsApp ka contract hai (baaki platforms ke
    // standalone senders woh kwarg nahi lete).
    val mentions: List<String> = when (val m = args["mentions"]) {
        is String -> listOf(m)
        is List<*> -> m.map { it.toString() }
        else -> emptyList()
    }

    var result: Map<String, Any?> = try {
        sendToPlatform(
            deps.registry, deps.liveLookup, deps.http, deps.multipartHttp, deps.putHttp,
            pconfig, platformName, sendChatId, cleanedMessage,
            threadId = threadId,
            mediaFiles = mediaFiles,
            forceDocument = forceDocumentAttachments,
            mentions = mentions
        )
    } catch (e: Exception) {
        return sendError("Send failed: ${e.message}")
    }

    if (result["success"] == true) {
        val out = result.toMutableMap()
        if (usedHomeChannel) {
            out["note"] = "Sent to $platformName home channel (chat_id: $sendChatId)"
        }
        if (mirrorText.isNotEmpty()) {
            val mirrored = try {
                deps.mirror?.mirror(
                    platformName, sendChatId, mirrorText, threadId,
                    sourceLabel = deps.configSource.sessionEnv("HERMES_SESSION_PLATFORM").ifEmpty { "cli" },
                    userId = deps.configSource.sessionEnv("HERMES_SESSION_USER_ID").ifEmpty { null }
                ) ?: false
            } catch (e: Exception) {
                false
            }
            if (mirrored) out["mirrored"] = true
        }
        if (mediaDropped.isNotEmpty()) {
            // Text gaya par manga hua attachment nahi — `success` padhne
            // wala script us delivery ko book na kare jo hui hi nahi.
            out["success"] = false
            out["partial_success"] = true
            out["error"] = "Delivery incomplete: ${mediaDropped.size} requested MEDIA attachment(s) " +
                "dropped before delivery (see media_dropped)"
        }
        result = out
    }
    if (mediaDropped.isNotEmpty()) {
        result = result.toMutableMap().also { it["media_dropped"] = mediaDropped }
    }
    val errorValue = result["error"]
    if (errorValue is String) {
        result = result.toMutableMap().also { it["error"] = sanitizeErrorText(errorValue) }
    }
    return result
}

/** Relay guard ke liye live-native-adapter probe (asal `_has_live_native_adapter`) — config fail ho toh RelayRouteUnknown. */
private fun relayLiveNativeAdapter(deps: SendMessageDeps): (String) -> Boolean = { name ->
    val present = deps.liveLookup?.adapter(name) != null
    if (!present) {
        false
    } else {
        val cfg = try {
            deps.configSource.platformConfig(name)
        } catch (e: Exception) {
            throw RelayRouteUnknown("native-adapter config lookup failed for $name: ${e.message}")
        }
        cfg == null || cfg.enabled
    }
}

/** Relay guard ke liye native-credential probe (asal `_has_native_credential`) — fail ho toh true (safe disha). */
private fun relayNativeCredential(deps: SendMessageDeps): (String) -> Boolean = { name ->
    try {
        val cfg = deps.configSource.platformConfig(name)
        cfg != null && cfg.enabled && !cfg.token.isNullOrEmpty()
    } catch (e: Exception) {
        true
    }
}

/**
 * Asal `send_message_tool(args)` — action dispatch:
 * `list` / `react` / `unreact` / (baaki sab) `send`.
 * Natija hamesha map hai; JSON banana caller ka kaam hai
 * (handler neeche [sendResultJson] se banata hai).
 */
suspend fun executeSendMessage(
    args: Map<String, Any?>,
    deps: SendMessageDeps
): Map<String, Any?> {
    val action = (args["action"] as? String) ?: "send"
    return when (action) {
        "list" -> handleSendMessageList(deps)
        "react" -> handleSendMessageReact(args, deps, remove = false)
        "unreact" -> handleSendMessageReact(args, deps, remove = true)
        else -> handleSendMessageSend(args, deps)
    }
}

/** Natija map ko JSON string me badlo — hamesha explicit serializer roop se. */
fun sendResultJson(result: Map<String, Any?>): String {
    val obj = buildJsonObject {
        for ((key, value) in result) put(key, jsonValue(value))
    }
    return Json.encodeToString(JsonElement.serializer(), obj)
}

/**
 * Tool registry wala roop — asal design ke mutabiq `messaging`
 * toolset me hai jo kisi default bundle me NAHI aata (model khud
 * cross-platform sandesh nahi bhej sakta); cron / MCP / kanban jaise
 * andar ke caller registry dispatch ya seedha [executeSendMessage]
 * se kaam karte hain.
 */
class SendMessageTool(
    private val deps: SendMessageDeps
) : ToolHandler {

    override val name: String = "send_message"

    override val toolsets: Set<String> = setOf("messaging")

    override val needsSessionId: Boolean = true

    override val description: String =
        "Send a message to a connected messaging platform, list the available " +
            "targets, or react to a message. action='send' (default) needs 'target' " +
            "and 'message'; action='list' returns the channel directory; " +
            "action='react'/'unreact' need 'target' and 'emoji' and a live gateway " +
            "adapter. Targets look like 'platform', 'platform:chat_id', " +
            "'platform:#channel-name' or 'platform:chat_id:thread_id'; a bare " +
            "platform name sends to its home channel. Attach files with " +
            "MEDIA:/absolute/path tags inside the message text."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "description": "One of: send (default), list, react, unreact."
            },
            "target": {
              "type": "string",
              "description": "Destination: 'platform', 'platform:chat_id', 'platform:#channel-name' or 'platform:chat_id:thread_id'. Bare platform = home channel. Required for send/react/unreact."
            },
            "message": {
              "type": "string",
              "description": "Message text for action='send'. MEDIA:/absolute/path tags attach files."
            },
            "emoji": {
              "type": "string",
              "description": "Reaction emoji for action='react'."
            },
            "message_id": {
              "type": "string",
              "description": "Optional platform message id to react to."
            },
            "mentions": {
              "type": "array",
              "items": {"type": "string"},
              "description": "WhatsApp only: phone numbers or participant JIDs to mention."
            }
          }
        }
    """.trimIndent()

    /** Asal me is tool ka koi check_fn nahi — uplabdhata config resolution par tay hoti hai (galti natije me aati hai). */
    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = jsonObjectToMap(ToolJson.parseArgs(argsJson))
        return sendResultJson(executeSendMessage(args, deps))
    }
}
