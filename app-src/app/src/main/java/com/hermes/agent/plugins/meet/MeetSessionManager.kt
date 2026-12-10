package com.hermes.agent.plugins.meet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.util.UUID

/**
 * Meeting session ka prabandhak — asal
 * `plugins/google_meet/process_manager.py` ka akshar-ba-akshar port.
 *
 * Asal vyavastha: ek samay par EK hi meeting; uska pata
 * `meetings/.active.json` me rehta hai (pid, meeting_id, out_dir,
 * url, started_at, session_id, log_path, mode) taaki alag-alag turn
 * ke tool calls ek hi bot ko dhoondh sakein. Bot se baat sirf files
 * se hoti hai — Android roop me bhi wahi: asal spawn ki jagah
 * [MeetBotDriver] seam hai (dekho MeetBotDriver.kt — Android par
 * asal driver uplabdh nahi hai, remote node hi raasta hai), baaki
 * saara tark (active file, status milaan, transcript, say queue,
 * stop ka SIGTERM → 10s → SIGKILL kram) asal jaisa hi hai.
 *
 * Nateeje asal dict roop me hi JsonObject bankar aate hain — upar
 * ki tools parat unhe asal jaisa lapet-ti hai.
 *
 * Ek jaana hua Android antar: driver launch asafal ho toh koi
 * `.active.json` NAHI likha jata (asal me subprocess spawn fail
 * hona lagbhag hota hi nahi tha; yaha driver ka "uplabdh nahi"
 * aam baat hai, aur nakli active record status ko jhootha bana
 * deta).
 */
class MeetSessionManager(
    /** Meetings ki jad — asal `$HERMES_HOME/workspace/meetings`. */
    val meetingsRoot: File,
    private val driver: MeetBotDriver,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    /** Say queue ke id — asal `uuid4().hex` ke pehle 12 akshar. */
    private val sayIdGenerator: () -> String = {
        UUID.randomUUID().toString().replace("-", "").substring(0, 12)
    },
    /** Stop ke intezaar ki neend — fixture me nakli ghadi ke liye. */
    private val waiter: (Long) -> Unit = { ms -> Thread.sleep(ms) }
) {
    /** Is machine par bot asal me chal sakta hai ya nahi. */
    val driverAvailable: Boolean
        get() = driver.isAvailable

    private val activeFile: File
        get() = File(meetingsRoot, ".active.json")

    private data class ActiveMeeting(
        val pid: Int,
        val meetingId: String?,
        val outDir: String?,
        val url: String?,
        val startedAt: Double?,
        val sessionId: String?,
        val logPath: String?,
        val mode: String?
    )

    private fun readActive(): ActiveMeeting? {
        val obj = readJsonObjectFile(activeFile) ?: return null
        return ActiveMeeting(
            pid = obj.meetInt("pid") ?: 0,
            meetingId = obj.meetString("meeting_id"),
            outDir = obj.meetString("out_dir"),
            url = obj.meetString("url"),
            startedAt = obj.meetDouble("started_at"),
            sessionId = obj.meetString("session_id"),
            logPath = obj.meetString("log_path"),
            mode = obj.meetString("mode")
        )
    }

    private fun noActive(): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("reason", JsonPrimitive("no active meeting"))
    }

    private fun okFalseReason(reason: String): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("reason", JsonPrimitive(reason))
    }

    /**
     * Asal `start` — URL gate ke baad purana zinda bot roko
     * ("replaced by new meet_join"), meeting ki directory saaf
     * karo, driver se bot chalao aur `.active.json` likho.
     */
    fun start(
        url: String,
        guestName: String = "Hermes Agent",
        durationRaw: String? = null,
        mode: String = "transcribe",
        sessionId: String? = null,
        headed: Boolean = false,
        authState: String? = null,
        realtimeApiKey: String? = null,
        realtimeModel: String? = null,
        realtimeVoice: String? = null,
        realtimeInstructions: String? = null
    ): JsonObject {
        if (!isSafeMeetUrl(url)) {
            return buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive(
                    "refusing: only https://meet.google.com/ URLs are allowed. got: " + pyRepr(url)))
            }
        }
        val existing = readActive()
        if (existing != null && existing.pid != 0 && driver.isRunning(existing.pid)) {
            stop(reason = "replaced by new meet_join")
        }
        val nowSeconds = clockMillis() / 1000.0
        val meetingId = meetingIdFromUrl(url, nowSeconds.toLong())
        val outDir = File(meetingsRoot, meetingId)
        outDir.mkdirs()
        // Pichli baar ki bachi files saaf — asal bhi yahi karta hai.
        for (name in listOf("transcript.txt", "status.json")) {
            try {
                File(outDir, name).delete()
            } catch (e: Exception) {
                // Saaf na ho toh bhi aage badho (asal contextlib.suppress).
            }
        }
        val config = MeetBotConfig(
            url = url,
            outDir = outDir,
            headed = headed,
            authState = authState,
            guestName = guestName,
            durationRaw = durationRaw,
            durationSeconds = parseDurationSeconds(durationRaw),
            realtime = mode == "realtime",
            realtimeApiKey = realtimeApiKey,
            realtimeModel = realtimeModel ?: "gpt-realtime",
            realtimeVoice = realtimeVoice ?: "alloy",
            realtimeInstructions = realtimeInstructions ?: ""
        )
        return when (val result = driver.launch(config)) {
            is MeetLaunchResult.Failed -> buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive(result.error))
            }
            is MeetLaunchResult.Started -> {
                val record = buildJsonObject {
                    put("pid", JsonPrimitive(result.pid))
                    put("meeting_id", JsonPrimitive(meetingId))
                    put("out_dir", JsonPrimitive(outDir.absolutePath))
                    put("url", JsonPrimitive(url))
                    put("started_at", JsonPrimitive(nowSeconds))
                    put("session_id", sessionId?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("log_path", JsonPrimitive(File(outDir, "bot.log").absolutePath))
                    put("mode", JsonPrimitive(mode))
                }
                meetingsRoot.mkdirs()
                atomicWriteJsonFile(activeFile, record)
                buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    for ((key, value) in record) put(key, value)
                }
            }
        }
    }

    /**
     * Asal `status` — active record + bot ki status.json ka milaan.
     * Bot ke fields baad me aate hain (asal dict spread ka kram).
     */
    fun status(): JsonObject {
        val active = readActive() ?: return noActive()
        val alive = active.pid != 0 && driver.isRunning(active.pid)
        val botStatus = active.outDir?.let { readJsonObjectFile(File(it, "status.json")) }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("alive", JsonPrimitive(alive))
            put("pid", JsonPrimitive(active.pid))
            put("meetingId", active.meetingId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("url", active.url?.let { JsonPrimitive(it) } ?: JsonNull)
            put("startedAt", active.startedAt?.let { JsonPrimitive(it) } ?: JsonNull)
            put("outDir", active.outDir?.let { JsonPrimitive(it) } ?: JsonNull)
            if (botStatus != null) {
                for ((key, value) in botStatus) put(key, value)
            }
        }
    }

    /**
     * Asal `transcript` — poori transcript, ya [last] diya ho toh
     * aakhri N lines. Khaali lines ginati me nahi aati (asal
     * `if ln.strip()`).
     */
    fun transcript(last: Int? = null): JsonObject {
        val active = readActive() ?: return noActive()
        val transcriptPath = File(active.outDir ?: "", "transcript.txt")
        if (!transcriptPath.isFile) {
            return buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("meetingId", active.meetingId?.let { JsonPrimitive(it) } ?: JsonNull)
                put("lines", JsonArray(emptyList()))
                put("total", JsonPrimitive(0))
                put("path", JsonPrimitive(transcriptPath.absolutePath))
            }
        }
        val text = try {
            transcriptPath.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF")
        } catch (e: Exception) {
            ""
        }
        val allLines = text.split("\n").map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        val lines = if (last != null) allLines.takeLast(last) else allLines
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("meetingId", active.meetingId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("lines", JsonArray(lines.map { JsonPrimitive(it) }))
            put("total", JsonPrimitive(allLines.size))
            put("path", JsonPrimitive(transcriptPath.absolutePath))
        }
    }

    /**
     * Asal `enqueue_say` — bolne ki baat `say_queue.jsonl` me jodo.
     * Transcribe mode me saaf mana (asal reason ke saath).
     */
    fun enqueueSay(text: String): JsonObject {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return okFalseReason("text is required")
        val active = readActive() ?: return noActive()
        if (active.mode != "realtime") {
            return okFalseReason(
                "active meeting is in transcribe mode — pass mode='realtime' " +
                    "to meet_join to enable agent speech")
        }
        val outDir = File(active.outDir ?: "")
        if (!outDir.isDirectory) return okFalseReason("out_dir missing: ${active.outDir}")
        val queuePath = File(outDir, "say_queue.jsonl")
        val id = sayIdGenerator()
        val entry = buildJsonObject {
            put("id", JsonPrimitive(id))
            put("text", JsonPrimitive(trimmed))
        }
        queuePath.appendText(
            Json.encodeToString(JsonElement.serializer(), entry) + "\n", Charsets.UTF_8)
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("meetingId", active.meetingId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("enqueued_id", JsonPrimitive(id))
            put("queue_path", JsonPrimitive(queuePath.absolutePath))
        }
    }

    /**
     * Asal `stop` — pehle naram rok (SIGTERM), 10 second tak
     * intezaar, phir sakht rok (SIGKILL); aakhir me active
     * pointer hata do.
     */
    fun stop(reason: String = "requested"): JsonObject {
        val active = readActive() ?: return noActive()
        val pid = active.pid
        if (pid != 0 && driver.isRunning(pid)) {
            driver.requestStop(pid)
            var dead = false
            var checks = 0
            while (checks < 20) {
                if (!driver.isRunning(pid)) {
                    dead = true
                    break
                }
                waiter(500)
                checks++
            }
            if (!dead) driver.forceStop(pid)
        }
        try {
            activeFile.delete()
        } catch (e: Exception) {
            // Pointer na hate toh bhi nateeja wahi (asal unlink missing_ok).
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("reason", JsonPrimitive(reason))
            put("meetingId", active.meetingId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("transcriptPath", active.outDir?.let {
                JsonPrimitive(File(it, "transcript.txt").absolutePath)
            } ?: JsonNull)
        }
    }

    /**
     * Asal `on_session_end` hook — session khatm ho toh chalta
     * hua call chhod do, taaki bot anath na ghume. Kabhi throw
     * nahi karta (asal bhi nahi karta).
     */
    fun onSessionEnd() {
        try {
            val current = status()
            val ok = current.meetBool("ok") == true
            val alive = current.meetBool("alive") == true
            if (ok && alive) {
                stop(reason = "session ended")
            }
        } catch (e: Exception) {
            // Safai ka hook hai — chup chaap nikal jao.
        }
    }
}
