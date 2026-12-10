package com.hermes.agent.plugins.meet

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Ek meeting ki halat — asal `plugins/google_meet/meet_bot.py` ki
 * `_BotState` ka akshar-ba-akshar port.
 *
 * Asal vyavastha: bot subprocess apni halat `status.json` me har
 * badlav par flush karta hai aur captions `transcript.txt` me jodta
 * hai; process manager sirf yeh files padhta hai. Android roop me bhi
 * wahi anushaasan — halat ka ek hi sach file hai, taaki manager /
 * tools / bhavishya ka driver ek hi jagah se sach padhein.
 *
 * status.json ke fields asal `_STATUS_FIELDS` ke kram me hi likhe
 * jate hain (meetingId se micState tak), null wale JsonNull bankar —
 * Python ke `json.dumps(None)` jaisa.
 *
 * Ghadi (clock) aur samay-kshetra (zone) constructor se aate hain
 * taaki fixture me samay roka ja sake; asal chal me system ghadi.
 */
class MeetBotState(
    val outDir: File,
    val meetingId: String,
    val url: String,
    /** Is session ko chalane wale process ki pehchan (asal status.json ka pid). */
    val pid: Int,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val zone: ZoneId = ZoneId.systemDefault()
) {
    var inCall: Boolean = false
    var captioning: Boolean = false
    var captionsEnabledAttempted: Boolean = false
    var lobbyWaiting: Boolean = false
    var joinAttemptedAt: Double? = null
    var joinedAt: Double? = null
    var lastCaptionAt: Double? = null
    var transcriptLines: Int = 0
    var error: String? = null
    var exited: Boolean = false

    // Realtime telemetry (asal v2 ke fields — Android par bolna seam ke peeche hai).
    var realtime: Boolean = false
    var realtimeReady: Boolean = false
    var realtimeDevice: String? = null
    var audioBytesOut: Long = 0
    var lastAudioOutAt: Double? = null
    var lastBargeInAt: Double? = null
    var leaveReason: String? = null
    var micState: String? = null

    val transcriptFile: File = File(outDir, "transcript.txt")
    val statusFile: File = File(outDir, "status.json")

    /** Dekhe hue "speaker|text" jode — asal `_seen` (dedupe). */
    private val seen = HashSet<String>()
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    init {
        outDir.mkdirs()
        flush()
    }

    /** Ab ka samay epoch seconds me (asal `time.time()`). */
    fun nowSeconds(): Double = clockMillis() / 1000.0

    /**
     * Asal `record_caption` — caption line jodo, par wahi (speaker,
     * text) joda doosri baar nahi. Speaker khaali ho toh `Unknown`;
     * text khaali ho toh kuch nahi hota. Line ka roop asal jaisa:
     * samay (HH:mm:ss) + speaker + text, transcript.txt ke aakhir me.
     */
    @Synchronized
    fun recordCaption(speaker: String?, text: String?) {
        val spk = (speaker ?: "").trim().ifEmpty { "Unknown" }
        val txt = (text ?: "").trim()
        val key = "$spk|$txt"
        if (txt.isEmpty() || key in seen) return
        seen.add(key)
        transcriptLines += 1
        val now = nowSeconds()
        lastCaptionAt = now
        val ts = Instant.ofEpochMilli((now * 1000).toLong()).atZone(zone).format(timeFormatter)
        transcriptFile.appendText("[$ts] $spk: $txt\n", Charsets.UTF_8)
        flush()
    }

    /** Asal `set(**kwargs)` ka roop — badlav lagao, phir flush. */
    fun update(block: MeetBotState.() -> Unit) {
        block()
        flush()
    }

    /** Bot ke saaf vida hone par asal teardown wale teen badlav. */
    fun markExited() = update {
        inCall = false
        captioning = false
        exited = true
    }

    /** status.json ka poora roop — fields asal kram me. */
    fun statusSnapshot(): JsonObject = buildJsonObject {
        put("meetingId", JsonPrimitive(meetingId))
        put("url", JsonPrimitive(url))
        put("inCall", JsonPrimitive(inCall))
        put("captioning", JsonPrimitive(captioning))
        put("captionsEnabledAttempted", JsonPrimitive(captionsEnabledAttempted))
        put("lobbyWaiting", JsonPrimitive(lobbyWaiting))
        put("joinAttemptedAt", joinAttemptedAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("joinedAt", joinedAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("lastCaptionAt", lastCaptionAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("transcriptLines", JsonPrimitive(transcriptLines))
        put("transcriptPath", JsonPrimitive(transcriptFile.absolutePath))
        put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
        put("exited", JsonPrimitive(exited))
        put("pid", JsonPrimitive(pid))
        put("realtime", JsonPrimitive(realtime))
        put("realtimeReady", JsonPrimitive(realtimeReady))
        put("realtimeDevice", realtimeDevice?.let { JsonPrimitive(it) } ?: JsonNull)
        put("audioBytesOut", JsonPrimitive(audioBytesOut))
        put("lastAudioOutAt", lastAudioOutAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("lastBargeInAt", lastBargeInAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("leaveReason", leaveReason?.let { JsonPrimitive(it) } ?: JsonNull)
        put("micState", micState?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    /** Halat ko status.json me atomic roop se likho (asal `_flush`). */
    fun flush() {
        atomicWriteJsonFile(statusFile, statusSnapshot())
    }
}
