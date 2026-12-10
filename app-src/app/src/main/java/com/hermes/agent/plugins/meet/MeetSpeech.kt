package com.hermes.agent.plugins.meet

import com.hermes.agent.voice.VoiceSpeaker
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.util.UUID

/**
 * Bolna / sunna ke seams — asal v1 ki caption parat aur v2 ki
 * say-queue parat ka Android roop.
 *
 * Sunna (captions): asal me captions Meet ke page se scrape hote
 * hain (MutationObserver). Android par woh page hamare paas hai hi
 * nahi (bot jud hi nahi sakta — dekho MeetBotDriver.kt), isliye
 * caption ka srot ek seam hai: [MeetCaptionFeed]. Bhavishya ka koi
 * srot (jaise Meet app ki accessibility captions, ya device audio
 * par app ke STT — `VoiceTranscriber`) isse jud sakta hai; aane
 * wali har caption [MeetBotState.recordCaption] se hi jayegi,
 * taaki dedupe + transcript ka anushaasan ek jagah rahe.
 * Abhi koi feed bandhi hui NAHI hai — ye jhooth nahi, seema hai.
 *
 * Bolna (say queue): asal `RealtimeSpeaker` ki file-queue tark
 * poori port hai — [MeetSayQueueSpeaker]. Queue se ek baat nikli,
 * [MeetSpeechSink] se boli gayi, `say_processed.jsonl` me darj
 * hui, queue dobara likhi gayi. Asal sink OpenAI Realtime WS tha
 * jiska audio nakli mic me jata tha; Android par nakli mic ka koi
 * raasta nahi, isliye woh sink port NAHI hua. Android sink app ke
 * apne TTS ([VoiceSpeaker]) par hai — [VoiceSpeakerMeetSink] —
 * jo phone ke speaker se bolta hai, meeting ke andar NAHI.
 * Yeh antar chhupaya nahi gaya hai: meet_say ka asal matlab
 * (meeting me sunai dena) Android par tabhi sach hoga jab bot
 * remote node par chalega; waha queue asal RealtimeSpeaker hi
 * khata hai.
 */

/**
 * Caption srot ka seam — shuru hone par (speaker, text) jode
 * deta hai, rukne par band. Asal roop: meet_bot ka caption
 * observer; Android par abhi koi asal srot bandha nahi hai.
 */
interface MeetCaptionFeed {
    fun start(onCaption: (speaker: String, text: String) -> Unit)
    fun stop()
}

/** Bolne ka ek nateeja — asal Realtime `speak` ke dict jaisa roop. */
data class MeetSayResult(
    val ok: Boolean,
    val bytesWritten: Long = 0,
    val durationMs: Double = 0.0,
    val error: String? = null
) {
    /** Asal dict roop: safal par bytes/duration, asafal par error. */
    fun toJson(): JsonObject = if (ok) {
        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("bytes_written", JsonPrimitive(bytesWritten))
            put("duration_ms", JsonPrimitive(durationMs))
        }
    } else {
        buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive(error ?: ""))
        }
    }

    companion object {
        fun success(bytesWritten: Long, durationMs: Double): MeetSayResult =
            MeetSayResult(ok = true, bytesWritten = bytesWritten, durationMs = durationMs)

        fun failure(error: String): MeetSayResult =
            MeetSayResult(ok = false, error = error)
    }
}

/** Bolne wale sink ka seam — asal `RealtimeSession.speak`. */
interface MeetSpeechSink {
    fun speak(text: String): MeetSayResult
}

/**
 * Say-queue ka khane wala — asal `RealtimeSpeaker` ka
 * akshar-ba-akshar port (queue padhna, ek-ek karke bolna,
 * processed me darj, queue dobara likhna).
 *
 * Asal anushaasan jo yaha bhi hai:
 * - Queue ki bigdi / khaali lines chhod di jati hain; jis entry
 *   ke paas id nahi, use ek id mil jata hai.
 * - Ek baar me SIRF pehli entry boli jati hai (bolte-bolte queue
 *   badh sakti hai), phir queue taza padh kar pehli entry id se
 *   hatayi jati hai.
 * - Queue file hamesha rakhi jati hai — khaali ho toh khaali
 *   file (asal: dekhne wale uski mtime dekhte hain).
 * - Khaali text wali entry bina bole "safal" darj hoti hai.
 */
class MeetSayQueueSpeaker(
    private val sink: MeetSpeechSink,
    private val queuePath: File,
    private val processedPath: File? = null,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    /** Asal `_read_queue` — bigdi lines chhod kar saari entries. */
    fun readQueue(): List<JsonObject> {
        if (!queuePath.isFile) return emptyList()
        val text = try {
            queuePath.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF")
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<JsonObject>()
        for (line in text.split("\n")) {
            if (line.isBlank()) continue
            val element = try {
                meetJson.parseToJsonElement(line)
            } catch (e: Exception) {
                continue
            }
            val obj = element as? JsonObject ?: continue
            out.add(
                if (!obj.containsKey("id")) {
                    buildJsonObject {
                        for ((key, value) in obj) put(key, value)
                        put("id", JsonPrimitive(idGenerator()))
                    }
                } else {
                    obj
                }
            )
        }
        return out
    }

    /** Asal `_rewrite_queue` — bachi entries se file dobara; khaali ho toh khaali file. */
    fun rewriteQueue(remaining: List<JsonObject>) {
        val body = remaining.joinToString(separator = "") {
            Json.encodeToString(JsonElement.serializer(), it) + "\n"
        }
        queuePath.parentFile?.mkdirs()
        queuePath.writeText(body, Charsets.UTF_8)
    }

    /** Asal `_append_processed` — boli gayi entry ka hisaab. */
    fun appendProcessed(entry: JsonObject, result: MeetSayResult) {
        val path = processedPath ?: return
        path.parentFile?.mkdirs()
        val record = buildJsonObject {
            put("id", entry["id"] ?: JsonNull)
            put("text", JsonPrimitive(entry.meetString("text") ?: ""))
            put("result", result.toJson())
        }
        path.appendText(
            Json.encodeToString(JsonElement.serializer(), record) + "\n", Charsets.UTF_8)
    }

    /**
     * Queue ki pehli entry bolkar hatao — kuch bola toh true.
     * Asal `run_until_stopped` ke ek chakkar ka kaam.
     */
    fun processNext(): Boolean {
        val entries = readQueue()
        if (entries.isEmpty()) return false
        val head = entries[0]
        val text = (head.meetString("text") ?: "").trim()
        val result = if (text.isEmpty()) {
            MeetSayResult(ok = true, bytesWritten = 0, durationMs = 0.0)
        } else {
            try {
                sink.speak(text)
            } catch (e: Exception) {
                MeetSayResult.failure(e.message ?: e.toString())
            }
        }
        appendProcessed(head, result)
        // Queue taza padho (bolte-bolte nayi entries aa sakti hain),
        // phir pehli entry ko sthiti ya id se hatao — asal jaisa.
        val latest = readQueue()
        val headId = head["id"]
        val remaining = if (latest.isNotEmpty() && latest[0]["id"] == headId) {
            latest.drop(1)
        } else {
            latest.filter { it["id"] != headId }
        }
        rewriteQueue(remaining)
        return true
    }

    /** Asal `run_until_stopped` — rukne ka sanket mile tab tak queue khaao. */
    fun runUntilStopped(
        stopFn: () -> Boolean,
        pollIntervalMs: Long = 500,
        sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) }
    ) {
        while (!stopFn()) {
            if (!processNext()) {
                sleeper(pollIntervalMs)
            }
        }
    }
}

/**
 * App ke TTS par bolne wala sink — [VoiceSpeaker] (asal `speak_text`
 * wali parat) ko [MeetSpeechSink] se jodta hai.
 *
 * Seema saaf hai: yeh phone ke speaker se bolta hai, meeting ke
 * andar NAHI sunai deta. Bytes ki ginati yaha arth-heen hai
 * (TTS PCM nahi deta), isliye bytesWritten hamesha 0 hai; beech
 * me roka gaya toh ok = false (asal error-roop se milta hua).
 * Bolna ek alag thread par hona chahiye — asal speaker bhi apne
 * thread par chalta tha; yaha runBlocking usi thread ko rokta hai.
 */
class VoiceSpeakerMeetSink(
    private val speaker: VoiceSpeaker
) : MeetSpeechSink {
    override fun speak(text: String): MeetSayResult {
        val startedNs = System.nanoTime()
        val completed = runBlocking { speaker.speak(text) }
        val durationMs = (System.nanoTime() - startedNs) / 1_000_000.0
        return if (completed) {
            MeetSayResult(ok = true, bytesWritten = 0, durationMs = durationMs)
        } else {
            MeetSayResult(ok = false, durationMs = durationMs, error = "speech interrupted")
        }
    }
}
