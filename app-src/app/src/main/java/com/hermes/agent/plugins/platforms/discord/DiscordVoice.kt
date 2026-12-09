package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Discord voice — asal adapter ke voice methods (`join_voice_channel`,
// `leave_voice_channel`, `play_in_voice_channel`, `play_tts`,
// `get_user_voice_channel`, `adapter_voice_info.py`) ka Android roop.
//
// Join/leave Gateway Voice State Update (op 4) se hota hai — wahi
// websocket jo messages lata hai. Voice channel info gateway ke
// `VOICE_STATE_UPDATE` events se banti hai (REST me member list nahi
// milti — asal discord.py cache jaisa).
//
// Kya NAHI hai (jaankari ke saath):
//  - Voice RECEIVE (RTP/Opus/DAVE E2EE decrypt) — `VoiceReceiver`
//    + libsodium DAVE + Opus decoder chahiye; Android par native lib
//    ke bina koi roop nahi. `joinVoice` sunta nahi, sirf join karta hai.
//  - Voice PLAYBACK (Opus encode + UDP RTP + `VoiceMixer` + ffmpeg) —
//    Opus encoder + UDP voice socket chahiye; `play_tts` isliye file
//    attachment fallback karta hai (asal `play_tts` ka doosra rasta).
//  - `voice_mixer.py` (PCM mixer) + `ffmpeg_utils.py` — ffmpeg + numpy
//    chahiye; Android par koi roop nahi.

/** Ek guild me voice join ki haal — asal `_voice_clients` / `_voice_text_channels`. */
data class DiscordVoiceJoin(
    val guildId: String,
    val channelId: String,
    val textChannelId: String? = null,
    val source: Map<String, Any?>? = null,
    val joinedAtMillis: Long = System.currentTimeMillis()
)

/** Voice channel info — asal `get_voice_channel_info`. */
data class DiscordVoiceChannelInfo(
    val channelName: String,
    val memberCount: Int,
    val members: List<DiscordVoiceMember>,
    val speakingCount: Int
)

data class DiscordVoiceMember(
    val userId: String,
    val displayName: String,
    val isBot: Boolean,
    val isSpeaking: Boolean = false
)

/**
 * Voice state manager. Gateway se aane wale `VOICE_STATE_UPDATE`
 * events `noteVoiceState` se aate hain; adapter join/leave yahin se
 * karta hai. Inactivity timeout asal `VOICE_TIMEOUT` (300s) jaisa.
 */
class DiscordVoiceManager(
    private val sendVoiceStateUpdate: (guildId: String, channelId: String?) -> Boolean,
    private val voiceTimeoutSeconds: Int = DISCORD_VOICE_TIMEOUT_SECONDS,
    private val playbackTimeoutSeconds: Int = DISCORD_PLAYBACK_TIMEOUT_SECONDS
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val joins = mutableMapOf<String, DiscordVoiceJoin>()
    private val voiceStates = mutableMapOf<String, MutableMap<String, DiscordVoiceState>>()
    private val timeoutJobs = mutableMapOf<String, Job>()
    private val pendingVoiceInputDiscarded = mutableSetOf<String>()

    /** Scope band karo. */
    fun shutdown() {
        for (job in timeoutJobs.values) job.cancel()
        timeoutJobs.clear()
        scope.cancel()
    }

    /** Gateway `VOICE_STATE_UPDATE` event note karo (member list ke liye). */
    fun noteVoiceState(state: DiscordVoiceState) {
        val guildId = state.guildId ?: return
        val perGuild = voiceStates.getOrPut(guildId) { mutableMapOf() }
        if (state.channelId == null) {
            perGuild.remove(state.userId)
        } else {
            perGuild[state.userId] = state
        }
    }

    /** Asal `join_voice_channel` — op 4 bhejo + text channel bind karo. */
    fun joinVoiceChannel(
        guildId: String,
        channelId: String,
        textChannelId: String? = null,
        source: Map<String, Any?>? = null
    ): Boolean {
        val previous = joins[guildId]
        if (previous != null && previous.channelId == channelId) {
            // Same channel — sirf text binding update karo (asal `_bind_voice_text_channel`).
            bindVoiceTextChannel(guildId, textChannelId, source)
            return true
        }
        val ok = sendVoiceStateUpdate(guildId, channelId)
        if (!ok) return false
        joins[guildId] = DiscordVoiceJoin(guildId, channelId, textChannelId, source)
        bindVoiceTextChannel(guildId, textChannelId, source)
        resetVoiceTimeout(guildId)
        return true
    }

    /** Asal `_bind_voice_text_channel` — text channel badlo toh purana speech chhodo. */
    fun bindVoiceTextChannel(guildId: String, textChannelId: String?, source: Map<String, Any?>?) {
        val join = joins[guildId] ?: return
        if (textChannelId != null && join.textChannelId != null && join.textChannelId != textChannelId) {
            discardPendingVoiceInput(guildId)
        }
        joins[guildId] = join.copy(
            textChannelId = textChannelId ?: join.textChannelId,
            source = source ?: join.source
        )
    }

    /** Asal `leave_voice_channel`. */
    fun leaveVoiceChannel(guildId: String) {
        cancelVoiceTimeout(guildId)
        joins.remove(guildId)
        sendVoiceStateUpdate(guildId, null)
    }

    /** Asal `is_in_voice_channel`. */
    fun isInVoiceChannel(guildId: String): Boolean = joins.containsKey(guildId)

    /** Asal `get_user_voice_channel` — user kis voice channel me hai. */
    fun getUserVoiceChannel(guildId: String, userId: String): String? =
        voiceStates[guildId]?.get(userId)?.channelId

    /** Asal `discard_pending_voice_input`. */
    fun discardPendingVoiceInput(guildId: String) {
        pendingVoiceInputDiscarded.add(guildId)
    }

    /** Voice join ka text channel — asal `_voice_text_channels`. */
    fun voiceTextChannelId(guildId: String): String? = joins[guildId]?.textChannelId

    /** Voice join ka source — asal `_voice_sources`. */
    fun voiceSource(guildId: String): Map<String, Any?>? = joins[guildId]?.source

    /** Saare joined guilds — adapter `play_tts` routing ke liye. */
    fun joinedGuilds(): Map<String, DiscordVoiceJoin> = joins.toMap()

    /** Asal `get_voice_channel_info` — members + speaking (2s window). */
    fun getVoiceChannelInfo(
        guildId: String,
        channelName: String,
        botUserId: String?,
        displayNames: Map<String, String> = emptyMap(),
        isBotUser: (String) -> Boolean = { false }
    ): DiscordVoiceChannelInfo? {
        val join = joins[guildId] ?: return null
        val states = voiceStates[guildId] ?: emptyMap()
        val members = states.values
            .filter { it.channelId == join.channelId && it.userId != botUserId }
            .map { state ->
                DiscordVoiceMember(
                    userId = state.userId,
                    displayName = displayNames[state.userId] ?: state.userId,
                    isBot = isBotUser(state.userId),
                    isSpeaking = false
                )
            }
        return DiscordVoiceChannelInfo(
            channelName = channelName,
            memberCount = members.size,
            members = members,
            speakingCount = 0
        )
    }

    /** Asal `get_voice_channel_context` — prompt me daalne wala text. */
    fun getVoiceChannelContext(
        guildId: String,
        channelName: String,
        botUserId: String?,
        displayNames: Map<String, String> = emptyMap(),
        isBotUser: (String) -> Boolean = { false }
    ): String {
        val info = getVoiceChannelInfo(guildId, channelName, botUserId, displayNames, isBotUser) ?: return ""
        val lines = mutableListOf("[Voice channel: #${info.channelName} — ${info.memberCount} participant(s)]")
        for (member in info.members) {
            lines.add("  - ${member.displayName}${if (member.isSpeaking) " (speaking)" else ""}")
        }
        return lines.joinToString("\n")
    }

    /** Asal `_reset_voice_timeout` — inactivity par auto-leave. */
    fun resetVoiceTimeout(guildId: String, onTimeout: ((String) -> Unit)? = null) {
        cancelVoiceTimeout(guildId)
        if (voiceTimeoutSeconds <= 0) return
        timeoutJobs[guildId] = scope.launch {
            delay(voiceTimeoutSeconds * 1000L)
            Log.i(TAG, "Voice inactivity timeout (guild=$guildId) — leave kar rahe hain")
            leaveVoiceChannel(guildId)
            onTimeout?.invoke(guildId)
        }
    }

    /** Asal `_cancel_voice_timeout`. */
    fun cancelVoiceTimeout(guildId: String) {
        timeoutJobs.remove(guildId)?.cancel()
    }

    /**
     * Asal `play_in_voice_channel` — Android par Opus/UDP voice socket
     * nahi hai, isliye hamesha false. Caller (`play_tts`) file
     * attachment fallback karta hai (asal ka doosra rasta).
     */
    fun playInVoiceChannel(guildId: String, audioPath: String): Boolean {
        Log.w(TAG, "Voice playback Android par nahi hai (Opus/UDP socket) — file fallback use karo (guild=$guildId)")
        return false
    }

    /** Asal `_playback_timeout_for_audio` — clip duration ke hisaab se limit. */
    fun playbackTimeoutForAudio(durationSeconds: Double?): Double {
        val base = playbackTimeoutSeconds.toDouble()
        val padded = DISCORD_PLAYBACK_TIMEOUT_SECONDS + DISCORD_PLAYBACK_TIMEOUT_PADDING_SECONDS
        return maxOf(base, (durationSeconds ?: 0.0) + DISCORD_PLAYBACK_TIMEOUT_PADDING_SECONDS).coerceAtLeast(padded.toDouble())
    }

    companion object {
        private const val TAG = "DiscordVoice"
    }
}
