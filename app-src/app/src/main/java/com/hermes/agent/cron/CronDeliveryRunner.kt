package com.hermes.agent.cron

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Cron delivery runner — PARITY_LIST §10.
 *
 * Asal roop: `cron/scheduler_delivery.py` ka `_deliver_result` + lanes
 * (`_deliver_via_live_adapter`, `_deliver_standalone`,
 * `_deliver_to_bot_chat`, `_prepare_target_delivery`,
 * `_seed_live_delivery_sessions`).
 *
 * Lanes (asal order me):
 * 1. Live adapter — native messaging adapter ([CronLiveAdapter] seam).
 *    Slow confirmation (60s) par: send shuru hi nahi hua ho toh
 *    standalone fallback; shuru ho chuka ho toh in-flight mana jata
 *    hai (duplicate se bachne ke liye standalone nahi chalta — asal
 *    dispatch-lock niyam).
 * 2. Standalone — native `sendToPlatform` ([CronStandaloneSender]
 *    seam). Relay targets par kabhi nahi (Android par relay nahi hai,
 *    isliye yeh rasta hamesha khula hai — asal me relay-fronted
 *    platform par fail-closed hota).
 * 3. Bot Chat — target profile me in-process turn ([CronBotChatRunner]
 *    seam); asal `hermes chat` subprocess phone par nahi chalta.
 *
 * Har lane ke baad mirror/seed ([CronDeliveryMirror] seam): origin
 * target hamesha mirror-eligible; home/origin_fallback per-job ya
 * global knob se; explicit sirf per-job opt-in par; broadcast kabhi
 * nahi. Mirror USER role se jata hai (assistant-role mirror
 * alternation todta hai — asal #2221/#2313).
 *
 * [deliver] ka natija [CronDeliveryOutcome] hai — caller (CronRunner)
 * use job/execution par likhta hai (`last_delivery_error`,
 * `deliveryOutcome`, `last_delivery_unverified`).
 *
 * Wiring (HermesApp/CronRunner — is file ke bahar, parent ke paas):
 * - `CronRunner.deliver()` ko is runner se badalna (job.deliver !=
 *   "local" ho toh); notification wala local rasta waisa ka waisa.
 * - `HomeChannelProvider`: env mirror + `SendPlatformConfig.homeChannelId`.
 * - `CronLiveAdapter`: `MessagingAdapter` ko adapt karo.
 * - `CronStandaloneSender`: `sendToPlatform` ko bandho.
 * - `CronDeliveryMirror`: SessionManager par user message (origin
 *   session banao/append karo — asal `mirror_to_session`).
 * - `CronBotChatRunner`: target profile ke HermesAgent par turn.
 * - `CronJobTool.normalizeDeliver`: platform deliver values bhi
 *   rakhne do (abhi sirf local/origin bachte hain).
 */
data class CronDeliveryOutcome(
    /** Null = sab deliver hua; warna error string (run status me jata hai). */
    val error: String?,
    /** Bina delivery evidence ke ack hue targets (`platform:chat_id[:thread]`). */
    val unverifiedTargets: List<String>,
    /** Saare targets suppressed hue (failure notice + warning policy off). */
    val allSuppressed: Boolean,
    /** Deliver hue targets. */
    val deliveredTargets: List<String>
)

/** Live adapter seam — HermesApp `MessagingAdapter` ko isme adapt karta hai. */
interface CronLiveAdapter {
    suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>? = null): CronSendResult
    fun supportsMedia(method: CronMediaMethod): Boolean = false
    suspend fun sendMedia(
        chatId: String,
        method: CronMediaMethod,
        path: String,
        caption: String?,
        metadata: Map<String, Any?>? = null
    ): CronSendResult =
        CronSendResult(false, error = "Live adapter does not implement native media delivery")

    /** Continuable thread kholo (asal `adapter.create_handoff_thread`) — na ho toh null. */
    suspend fun openContinuableThread(chatId: String, threadName: String): String? = null

    /** Adapter is platform par in_channel continuable brief de sakta hai (D6 probe). */
    fun supportsInchannelContinuable(platformName: String): Boolean = false
}

/** Standalone sender seam — HermesApp native `sendToPlatform` ko bandhta hai. */
fun interface CronStandaloneSender {
    suspend fun send(
        platform: String,
        chatId: String,
        content: String,
        threadId: String?,
        mediaFiles: List<MediaFile>
    ): StandaloneSendOutcome
}

data class StandaloneSendOutcome(
    val success: Boolean,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    val messageId: String? = null
)

/** Transcript mirror seam — asal `gateway/mirror.py::mirror_to_session`. */
fun interface CronDeliveryMirror {
    suspend fun mirror(
        platform: String,
        chatId: String,
        text: String,
        threadId: String?,
        userId: String?
    ): Boolean
}

/** Bot Chat turn seam — target profile me in-process agent turn; null = delivered. */
fun interface CronBotChatRunner {
    suspend fun runTurn(profile: String, message: String, forFailure: Boolean): String?
}

/** Warning notifications policy seam — asal `gateway.warning_notifications`. */
fun interface CronWarningNotifications {
    fun enabled(platform: String): Boolean
}

class CronDeliveryRunner(
    private val config: CronDeliveryConfig = CronDeliveryConfig(),
    private val homeChannelProvider: HomeChannelProvider,
    private val liveAdapter: (platform: String) -> CronLiveAdapter?,
    private val standaloneSender: CronStandaloneSender? = null,
    private val mirror: CronDeliveryMirror? = null,
    private val botChatRunner: CronBotChatRunner? = null,
    private val botChatPending: CronBotChatPendingStore? = null,
    private val warningNotifications: CronWarningNotifications = CronWarningNotifications { true },
    private val platformExtra: (platform: String) -> Map<String, Any?> = { emptyMap() },
    private val resolveSendTarget: (platform: String, targetRef: String) -> Triple<String?, String?, String?> =
        { _, _ -> Triple(null, null, "no target resolver wired") },
    private val profileExists: (String) -> Boolean = { false },
    private val normalizeProfileName: (String) -> String = { it.trim().lowercase() },
    private val redact: (String) -> String = ::defaultCronRedact,
    private val deliveryQueue: CronDeliveryQueue? = null,
    private val sourceHomePath: String = ""
) {
    /**
     * Job ka natija deliver karo — asal `_deliver_result`. `success=false`
     * ho toh failure lane (`failure_deliver` override) chalta hai.
     * Returns null-error on success.
     */
    suspend fun deliver(
        job: CronJob,
        content: String,
        success: Boolean,
        failureStreak: Int,
        executionId: String? = null
    ): CronDeliveryOutcome {
        val forFailure = !success
        val origin = parseDeliveryOrigin(job.origin)
        val targets = resolveDeliveryTargets(
            deliver = job.deliver,
            failureDeliver = job.failureDeliver,
            origin = origin,
            forFailure = forFailure,
            homeProvider = homeChannelProvider,
            resolveSendTarget = resolveSendTarget,
            profileExists = profileExists,
            normalizeProfileName = normalizeProfileName
        )
        if (targets.isEmpty()) {
            return CronDeliveryOutcome(
                error = unresolvedDeliveryOutcome(job.deliver, job.failureDeliver, forFailure),
                unverifiedTargets = emptyList(),
                allSuppressed = false,
                deliveredTargets = emptyList()
            )
        }

        val deliveryContent = buildDeliveryContent(
            jobName = job.name, jobId = job.id, content = content, wrapResponse = config.wrapResponse
        )
        val (rawMedia, cleanedContent) = extractMediaTags(deliveryContent)
        val cleanedDeliveryContent = redactCronPayload(cleanedContent, redact)
        val requestedMedia = rawMedia.size
        val mediaFiles = rawMedia.mapNotNull { media ->
            validateMediaDeliveryPath(
                path = media.path,
                allowedRoots = config.mediaAllowDirs,
                strict = config.mediaStrict,
                recentWindowSeconds = config.mediaRecencySeconds
            )?.let { validated -> MediaFile(validated, media.isVoice) }
        }
        val policyDropErrors = if (requestedMedia - mediaFiles.size > 0) {
            listOf(
                "${requestedMedia - mediaFiles.size} media attachment(s) dropped by media path " +
                    "policy (missing file, denied prefix, or strict-mode miss); " +
                    "see gateway.strict / media_delivery_allow_dirs in config.yaml"
            )
        } else {
            emptyList()
        }
        val (_, mirrorRaw) = extractMediaTags(content)
        val mirrorText = redactCronPayload(mirrorRaw.trim(), redact)

        val deliveryErrors = mutableListOf<String>()
        val unverifiedTargets = mutableListOf<String>()
        val deliveredTargets = mutableListOf<String>()
        var suppressedTargets = 0
        for (target in targets) {
            if (forFailure && target.platform != BOT_CHAT_PLATFORM &&
                !warningNotifications.enabled(target.platform)
            ) {
                suppressedTargets++
                continue
            }
            if (target.platform == BOT_CHAT_PLATFORM) {
                val botChatError = deliverToBotChat(
                    job = job, content = content, profile = target.chatId,
                    forFailure = forFailure, executionId = executionId
                )
                if (botChatError != null) deliveryErrors.add(botChatError)
                else deliveredTargets.add("bot-chat:${target.chatId.ifEmpty { "(own)" }}")
                continue
            }
            val outcome = deliverToPlatformTarget(
                job = job, target = target, origin = origin,
                cleanedDeliveryContent = cleanedDeliveryContent,
                mirrorText = mirrorText, mediaFiles = mediaFiles,
                forFailure = forFailure,
                deliveryErrors = deliveryErrors,
                unverifiedTargets = unverifiedTargets
            )
            if (outcome) deliveredTargets.add(target.where)
        }
        if (suppressedTargets == targets.size) {
            deliveryErrors.clear()
        } else {
            deliveryErrors.addAll(policyDropErrors)
        }
        return CronDeliveryOutcome(
            error = deliveryErrors.joinToString("; ").ifEmpty { null },
            unverifiedTargets = unverifiedTargets,
            allSuppressed = suppressedTargets == targets.size,
            deliveredTargets = deliveredTargets
        )
    }

    /**
     * Ek platform target deliver karo — asal `_prepare_target_delivery` +
     * live lane + standalone fallback + mirror/seed.
     */
    private suspend fun deliverToPlatformTarget(
        job: CronJob,
        target: DeliveryTarget,
        origin: DeliveryOrigin?,
        cleanedDeliveryContent: String,
        mirrorText: String,
        mediaFiles: List<MediaFile>,
        forFailure: Boolean,
        deliveryErrors: MutableList<String>,
        unverifiedTargets: MutableList<String>
    ): Boolean {
        val platformName = target.platform
        val chatId = target.chatId
        var threadId = target.threadId
        val originTarget = targetMatchesOrigin(origin, platformName, chatId, threadId)
        val mirrorThisTarget = config.mirrorDelivery &&
            targetMirrorEligible(target, origin, attachToSession = null, globalMirror = config.mirrorDelivery)
        val originUserId = if (originTarget) origin?.userId else null
        val originChatType = origin?.chatType?.lowercase().orEmpty()
        val isDmTarget = originChatType == "dm" ||
            (originChatType.isEmpty() && chatId.startsWith("D"))
        val inchannelContinuable = originTarget ||
            (mirrorThisTarget && inchannelSeedAllowed(isDm = isDmTarget, userId = originUserId))
        val adapter = liveAdapter(platformName)
        if (adapter == null) {
            deliveryErrors.add("platform '$platformName' not configured/enabled")
            return false
        }
        val liveAdapterReady = true
        var inChannelSurface = resolveCronSurfaceMode(platformExtra(platformName), platformName) == "in_channel"
        if (inChannelSurface && !adapter.supportsInchannelContinuable(platformName)) {
            inChannelSurface = false
        }
        if (inChannelSurface && inchannelContinuable && liveAdapterReady) {
            threadId = null
        }
        var openedThreadId: String? = null
        if (mirrorThisTarget && !inChannelSurface && threadId == null) {
            openedThreadId = try {
                adapter.openContinuableThread(chatId, "Hermes — ${cronDisplayName(job.name, job.id, redact)}")
            } catch (e: Exception) {
                null
            }
            if (openedThreadId != null) threadId = openedThreadId
        }
        val targetErrors = mutableListOf<String>()
        var delivered = false
        var deliveredMessageId: String? = null
        if (liveAdapterReady) {
            val live = deliverViaLiveAdapter(
                adapter = adapter, job = job, target = target.copy(threadId = threadId),
                cleanedText = cleanedDeliveryContent, mediaFiles = mediaFiles,
                notifyDelivery = config.notify,
                targetErrors = targetErrors,
                deliveryErrors = deliveryErrors,
                unverifiedTargets = unverifiedTargets
            )
            delivered = live.first
            deliveredMessageId = live.second
        }
        if (!delivered) {
            delivered = deliverStandalone(
                adapter = adapter, job = job, target = target.copy(threadId = threadId),
                content = cleanedDeliveryContent, mediaFiles = mediaFiles,
                mirrorText = mirrorText, mirrorThisTarget = mirrorThisTarget,
                originUserId = originUserId,
                targetErrors = targetErrors, deliveryErrors = deliveryErrors
            )
        }
        if (delivered) {
            seedLiveDeliverySessions(
                job = job, platformName = platformName, chatId = chatId,
                threadId = threadId, origin = origin, originUserId = originUserId,
                isDmTarget = isDmTarget, mirrorText = mirrorText,
                mirrorThisTarget = mirrorThisTarget,
                inChannelSurface = inChannelSurface,
                inchannelContinuable = inchannelContinuable,
                openedThreadId = openedThreadId,
                deliveredMessageId = deliveredMessageId
            )
        }
        return delivered
    }

    /**
     * Live lane — asal `_deliver_via_live_adapter`. Text (60s confirmation
     * wait) phir media, wahi routing. Timeout par: send shuru nahi hua
     * ho toh fallback; shuru ho chuka ho toh in-flight mana jata hai
     * (standalone nahi chalta — duplicate se bachna).
     */
    private suspend fun deliverViaLiveAdapter(
        adapter: CronLiveAdapter,
        job: CronJob,
        target: DeliveryTarget,
        cleanedText: String,
        mediaFiles: List<MediaFile>,
        notifyDelivery: Boolean,
        targetErrors: MutableList<String>,
        deliveryErrors: MutableList<String>,
        unverifiedTargets: MutableList<String>
    ): Pair<Boolean, String?> {
        val metadata = buildMap<String, Any?> {
            put("job_id", job.id)
            put("notify", notifyDelivery)
            if (target.threadId != null) put("thread_id", target.threadId)
        }
        val textToSend = cleanedText.trim()
        var adapterOk = false
        var timedOut = false
        var deliveredMessageId: String? = null
        if (textToSend.isEmpty() && mediaFiles.isEmpty()) {
            targetErrors.add("live adapter send skipped (empty text and no media) for ${target.where}")
        } else if (textToSend.isNotEmpty()) {
            val sendResult = sendWithLiveTimeout(adapter, target, textToSend, metadata)
            when (sendResult) {
                is LiveSendOutcome.Sent -> {
                    when (confirmAdapterDelivery(sendResult.result)) {
                        DeliveryConfirmation.CONFIRMED -> {
                            adapterOk = true
                            deliveredMessageId = sendResult.result.messageId
                        }
                        DeliveryConfirmation.UNVERIFIED -> {
                            adapterOk = true
                            deliveredMessageId = sendResult.result.messageId
                            unverifiedTargets.add(target.where)
                        }
                        DeliveryConfirmation.FAILED -> {
                            val err = sendResult.result.error ?: "unknown"
                            targetErrors.add("live adapter send to ${target.where} returned unconfirmed result (error=$err)")
                        }
                    }
                }
                is LiveSendOutcome.InFlight -> {
                    adapterOk = true
                    timedOut = true
                }
                is LiveSendOutcome.NotStarted -> {
                    targetErrors.add("live adapter send to ${target.where} timed out before dispatch")
                }
                is LiveSendOutcome.Failed -> {
                    targetErrors.add("live adapter send failed: ${sendResult.error}")
                }
            }
        } else {
            adapterOk = true
        }
        if (adapterOk && !timedOut && mediaFiles.isNotEmpty()) {
            sendMediaViaLiveAdapter(adapter, target, mediaFiles, metadata, deliveryErrors)
        } else if (timedOut && mediaFiles.isNotEmpty()) {
            deliveryErrors.add(
                "${mediaFiles.size} media attachment(s) not delivered to ${target.where} " +
                    "(live adapter confirmation timed out)"
            )
        }
        return adapterOk to deliveredMessageId
    }

    private sealed interface LiveSendOutcome {
        data class Sent(val result: CronSendResult) : LiveSendOutcome
        data object InFlight : LiveSendOutcome
        data object NotStarted : LiveSendOutcome
        data class Failed(val error: String) : LiveSendOutcome
    }

    /**
     * Live send 60s wait ke saath. Send ek supervisor scope me chalta hai
     * taaki timeout par bhi in-flight send zinda rahe (cancel nahi hota)
     * — asal dispatch-lock niyam: timeout ke baad bhi chal raha send
     * duplicate nahi hota.
     */
    private suspend fun sendWithLiveTimeout(
        adapter: CronLiveAdapter,
        target: DeliveryTarget,
        text: String,
        metadata: Map<String, Any?>
    ): LiveSendOutcome {
        var started = false
        val supervisor = SupervisorJob()
        val scope = CoroutineScope(kotlin.coroutines.coroutineContext + supervisor)
        val deferred = scope.async {
            started = true
            adapter.send(target.chatId, text, metadata)
        }
        val result = try {
            withTimeoutOrNull(config.liveSendTimeoutSeconds * 1000L) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: Exception) {
            supervisor.cancel()
            return LiveSendOutcome.Failed(e.message ?: e::class.simpleName ?: "send failed")
        }
        if (result != null) {
            supervisor.cancel()
            return LiveSendOutcome.Sent(result)
        }
        if (!started) {
            deferred.cancel()
            supervisor.cancel()
            return LiveSendOutcome.NotStarted
        }
        // Shuru ho chuka send in-flight hai — usko chalne do, assume delivered.
        scope.launch { deferred.join() }
        return LiveSendOutcome.InFlight
    }

    /** Media live adapter se bhejo — asal `_live_send_media` + `_send_media_via_adapter`. */
    private suspend fun sendMediaViaLiveAdapter(
        adapter: CronLiveAdapter,
        target: DeliveryTarget,
        mediaFiles: List<MediaFile>,
        metadata: Map<String, Any?>,
        deliveryErrors: MutableList<String>
    ) {
        for (media in mediaFiles) {
            val method = mediaMethodFor(target.platform, media.path, media.isVoice)
            if (!adapter.supportsMedia(method)) {
                deliveryErrors.add(
                    "attachment dropped: platform '${target.platform}' does not support $method for ${media.path}"
                )
                continue
            }
            val result = try {
                adapter.sendMedia(target.chatId, method, media.path, caption = null, metadata = metadata)
            } catch (e: Exception) {
                CronSendResult(false, error = e.message ?: e::class.simpleName)
            }
            if (!result.success) {
                deliveryErrors.add(
                    "media send failed for ${media.path}: ${result.error ?: "unknown"} (target ${target.where})"
                )
            }
        }
    }

    /**
     * Standalone fallback — asal `_deliver_standalone`. Live lane fail
     * hone par hi chalta hai; relay targets par kabhi nahi (Android par
     * relay nahi hai). Standalone senders ki per-file warnings bhi
     * delivery errors me aati hain.
     */
    private suspend fun deliverStandalone(
        adapter: CronLiveAdapter,
        job: CronJob,
        target: DeliveryTarget,
        content: String,
        mediaFiles: List<MediaFile>,
        mirrorText: String,
        mirrorThisTarget: Boolean,
        originUserId: String?,
        targetErrors: MutableList<String>,
        deliveryErrors: MutableList<String>
    ): Boolean {
        val sender = standaloneSender
        if (sender == null) {
            deliveryErrors.addAll(targetErrors)
            return false
        }
        if (content.trim().isEmpty() && mediaFiles.isEmpty()) {
            deliveryErrors.add("standalone send skipped (empty text and no media) for ${target.where}")
            return false
        }
        val outcome = try {
            withTimeoutOrNull(config.standaloneSendTimeoutSeconds * 1000L) {
                sender.send(target.platform, target.chatId, content, target.threadId, mediaFiles)
            }
        } catch (e: Exception) {
            StandaloneSendOutcome(false, error = "${e::class.simpleName}: ${e.message}")
        } ?: StandaloneSendOutcome(
            false,
            error = "standalone send to ${target.where} timed out after ${config.standaloneSendTimeoutSeconds}s (the send may still be in flight)"
        )
        if (!outcome.success) {
            targetErrors.add(outcome.error ?: "delivery error (target ${target.where})")
            deliveryErrors.addAll(targetErrors)
            return false
        }
        for (warning in outcome.warnings) {
            deliveryErrors.add("delivery warning: $warning (target ${target.where})")
        }
        maybeMirror(
            job = job, platformName = target.platform, chatId = target.chatId,
            mirrorText = mirrorText, threadId = target.threadId, userId = originUserId,
            enabled = mirrorThisTarget
        )
        return true
    }

    /**
     * Live send ke baad continuation sessions seed karo — asal
     * `_seed_live_delivery_sessions`. Thread seed pehle (khula thread);
     * in_channel par flat seed + companion thread seed; warna generic
     * mirror (thread/inchannel seed na hua ho toh).
     */
    private suspend fun seedLiveDeliverySessions(
        job: CronJob,
        platformName: String,
        chatId: String,
        threadId: String?,
        origin: DeliveryOrigin?,
        originUserId: String?,
        isDmTarget: Boolean,
        mirrorText: String,
        mirrorThisTarget: Boolean,
        inChannelSurface: Boolean,
        inchannelContinuable: Boolean,
        openedThreadId: String?,
        deliveredMessageId: String?
    ) {
        var threadSeeded = false
        var inchannelSeeded = false
        if (openedThreadId != null) {
            seedThreadSession(job, platformName, chatId, openedThreadId, mirrorText)
            threadSeeded = true
        }
        if (inChannelSurface && inchannelContinuable && !threadSeeded) {
            inchannelSeeded = seedChannelSession(
                job, platformName, chatId, mirrorText,
                isDm = isDmTarget, userId = originUserId, origin = origin
            )
            if (inchannelSeeded && deliveredMessageId != null) {
                seedThreadSession(job, platformName, chatId, deliveredMessageId, mirrorText)
            }
        }
        if (!threadSeeded && !inchannelSeeded) {
            maybeMirror(
                job = job, platformName = platformName, chatId = chatId,
                mirrorText = mirrorText, threadId = threadId, userId = originUserId,
                enabled = mirrorThisTarget
            )
        }
    }

    /** Fresh thread ki session seed karo — asal `_seed_cron_thread_session`. */
    private suspend fun seedThreadSession(
        job: CronJob,
        platformName: String,
        chatId: String,
        threadId: String,
        mirrorText: String
    ) {
        // DM thread seed me chat_type="dm" hota hai, baaki me platform ka
        // in-thread slot (THREAD_REPLY_CHAT_TYPE) — mirror seam ko threadId
        // milta hai, woh session key khud banata hai.
        val text = mirrorText.trim()
        if (text.isEmpty()) return
        mirror?.mirror(
            platform = platformName, chatId = chatId,
            text = cronMirrorMessage(job.name, job.id, text, redact),
            threadId = threadId, userId = "system:cron"
        )
    }

    /** Flat in_channel session seed karo — asal `_seed_cron_channel_session`. */
    private suspend fun seedChannelSession(
        job: CronJob,
        platformName: String,
        chatId: String,
        mirrorText: String,
        isDm: Boolean,
        userId: String?,
        origin: DeliveryOrigin?
    ): Boolean {
        val text = mirrorText.trim()
        if (text.isEmpty()) return false
        if (!isDm && userId == null) return false
        val ok = mirror?.mirror(
            platform = platformName, chatId = chatId,
            text = cronMirrorMessage(job.name, job.id, text, redact),
            threadId = null, userId = userId
        ) ?: false
        return ok
    }

    /** Best-effort mirror — asal `_maybe_mirror_cron_delivery`. Fail ho toh delivery fail nahi hoti. */
    private suspend fun maybeMirror(
        job: CronJob,
        platformName: String,
        chatId: String,
        mirrorText: String,
        threadId: String?,
        userId: String?,
        enabled: Boolean
    ) {
        if (!enabled) return
        val text = mirrorText.trim()
        if (text.isEmpty()) return
        try {
            mirror?.mirror(
                platform = platformName, chatId = chatId,
                text = cronMirrorMessage(job.name, job.id, text, redact),
                threadId = threadId, userId = userId
            )
        } catch (e: Exception) {
        }
    }

    /**
     * Bot Chat lane — asal `_deliver_to_bot_chat` ka Android roop.
     * Output target profile ki Bot Chat me inbound turn banta hai
     * ([CronBotChatRunner] seam — in-process turn, subprocess nahi).
     * Timeout par sirf ek chhota degraded marker defer hota hai
     * (poora output dobara bhejne se duplicate hota — asal niyam).
     * Returns null on delivered, else error string.
     */
    private suspend fun deliverToBotChat(
        job: CronJob,
        content: String,
        profile: String,
        forFailure: Boolean,
        executionId: String?
    ): String? {
        val runner = botChatRunner
            ?: return "Hermes could not deliver this result to Bot Chat: the Bot Chat turn runner is not wired. " +
                "The result is saved; run `hermes cron runs` to see it."
        val scrubbed = redactCronPayload(content, redact)
        val jobName = redactCronPayload(job.name.ifBlank { job.id }, redact)
        val profileLabel = profile.ifEmpty { "(own)" }
        val message = "[Cronjob \"$jobName\" output — scheduled job, not the user. " +
            "Review it, act on anything that needs action, and summarize for the chat.]\n\n$scrubbed"
        val timeoutSeconds = config.botChatTimeoutSeconds
        return try {
            withTimeout(timeoutSeconds * 1000L) {
                runner.runTurn(profile, message, forFailure)
            }
        } catch (e: TimeoutCancellationException) {
            val markerQueued = queueDegradedBotChatMarker(
                job = job, content = content, profile = profile,
                forFailure = forFailure, executionId = executionId
            )
            val hint = if (markerQueued) {
                "a short degraded-delivery notice was queued to Bot Chat — posted once the " +
                    "session frees; full output stays saved, run `hermes cron runs` for job '${job.id}'"
            } else {
                "the result is saved; run `hermes cron runs` to see it, or `hermes doctor` " +
                    "if this keeps happening"
            }
            "bot-chat delivery to profile '$profileLabel' timed out after ${timeoutSeconds}s ($hint; raise " +
                "cron.bot_chat_delivery_timeout_seconds if this recurs)"
        } catch (e: Exception) {
            "Hermes could not deliver this result to Bot Chat (profile '$profileLabel'). " +
                "The result is saved; run `hermes cron runs` to see it, or `hermes doctor` if this keeps happening"
        }
    }

    /**
     * Bot-chat timeout ka degraded marker defer karo — asal timeout
     * branch: poora output dobara nahi, sirf chhota marker, ek baar
     * per execution (stable key).
     */
    private fun queueDegradedBotChatMarker(
        job: CronJob,
        content: String,
        profile: String,
        forFailure: Boolean,
        executionId: String?
    ): Boolean {
        val pending = botChatPending ?: return false
        val runId = executionId ?: UUID.randomUUID().toString().replace("-", "")
        val key = sha256Hex("$sourceHomePath|${job.id}|$runId|$profile")
        val markerKey = sha256Hex("$key:degraded")
        val marker = "DELIVERY DEGRADED: this alert's bot-chat turn timed out after " +
            "${config.botChatTimeoutSeconds}s, so the full output could NOT be posted here. " +
            "Read the complete saved output with `hermes cron runs` (job '${job.id}'). " +
            "Excerpt: ${content.trim().take(280)}"
        return try {
            pending.defer(
                key = markerKey, jobJson = "{\"id\":\"${job.id}\"}", content = marker,
                profile = profile, home = sourceHomePath, forFailure = forFailure, degraded = true
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Queue me padi deliveries drain karo — asal `delivery_queue.drain`
     * ka gateway wala hissa. Row ka job JSON wapas CronJob me banta hai
     * (enqueue karte waqt `Json.encodeToString(CronJob)` se likha jata
     * hai) aur [deliver] se live lane par bheja jata hai.
     */
    suspend fun drainQueuedDeliveries(limit: Int = 20): Int {
        val queue = deliveryQueue ?: return 0
        return queue.drain(
            send = { row ->
                val job = try {
                    kotlinx.serialization.json.Json.decodeFromString<CronJob>(row.jobJson)
                } catch (e: Exception) {
                    return@drain CronDeliveryQueue.DrainOutcome(
                        error = "queued job JSON parse failed: ${e.message}", suppressed = false
                    )
                }
                val outcome = deliver(
                    job = job, content = row.content,
                    success = !row.forFailure, failureStreak = 0,
                    executionId = row.executionId
                )
                CronDeliveryQueue.DrainOutcome(
                    error = outcome.error, suppressed = outcome.allSuppressed
                )
            },
            limit = limit
        )
    }
}
