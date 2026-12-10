package com.hermes.agent.plugins.meet

import com.hermes.agent.plugins.PluginManifest
import com.hermes.agent.tools.ToolHandler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale

/**
 * Google Meet ke paanch agent tools — asal
 * `plugins/google_meet/tools.py` + `__init__.py` ka port
 * (PARITY_LIST §12).
 *
 * Tools: meet_join / meet_status / meet_transcript / meet_leave /
 * meet_say — naam, schema aur jaanch-sandesh asal jaisa hi hai.
 * Har handler pehle sthaniya (local) raasta dekhta hai, `node`
 * diya ho toh registered remote node par bhejta hai (asal
 * `_dispatch`); node na mile toh asal galti sandesh.
 *
 * ⭐ Android sach: sthaniya bot Android par chal hi nahi sakta
 * (dekho MeetBotDriver.kt), isliye bina node ke meet_join asal
 * pramaanik galti ki jagah Android ki saaf galti deta hai —
 * nakli safalta kabhi nahi. Node wala raasta poora sach hai:
 * registry + protocol asal port hain, sirf WebSocket transport
 * wiring ke samay [MeetNodeClient] seam ke peeche lagega.
 *
 * Nateeje ka lapet asal jaisa: `{success, ...}` — galti par
 * `{success: false, error}`; node ke nateeje me `node` naam
 * bhi judta hai.
 *
 * CLI (`hermes meet ...`) is port me NAHI hai — woh desktop
 * terminal ki satah hai; app me inhi tools se kaam hoga.
 * plugin.yaml wala manifest [googleMeetPluginManifest] me hai —
 * `bundledPluginManifests()` me jodna aur in tools ko ToolRegistry
 * me darj karna HermesApp wiring ka kaam hai (pending).
 */
class MeetTools(
    private val manager: MeetSessionManager,
    private val nodeRegistry: MeetNodeRegistry,
    private val nodeClientFactory: (url: String, token: String) -> MeetNodeClient
) {
    val joinTool: ToolHandler = makeTool(
        toolName = "meet_join",
        toolDescription = MEET_JOIN_DESCRIPTION,
        toolSchema = MEET_JOIN_SCHEMA,
        handle = ::handleJoin
    )

    val statusTool: ToolHandler = makeTool(
        toolName = "meet_status",
        toolDescription = MEET_STATUS_DESCRIPTION,
        toolSchema = MEET_STATUS_SCHEMA,
        handle = ::handleStatus
    )

    val transcriptTool: ToolHandler = makeTool(
        toolName = "meet_transcript",
        toolDescription = MEET_TRANSCRIPT_DESCRIPTION,
        toolSchema = MEET_TRANSCRIPT_SCHEMA,
        handle = ::handleTranscript
    )

    val leaveTool: ToolHandler = makeTool(
        toolName = "meet_leave",
        toolDescription = MEET_LEAVE_DESCRIPTION,
        toolSchema = MEET_LEAVE_SCHEMA,
        handle = ::handleLeave
    )

    val sayTool: ToolHandler = makeTool(
        toolName = "meet_say",
        toolDescription = MEET_SAY_DESCRIPTION,
        toolSchema = MEET_SAY_SCHEMA,
        handle = ::handleSay
    )

    /** Paancho tools, asal darj kram me. */
    val all: List<ToolHandler> = listOf(joinTool, statusTool, transcriptTool, leaveTool, sayTool)

    /** Asal `on_session_end` hook — [MeetSessionManager.onSessionEnd] ko bhejo. */
    fun onSessionEnd() {
        manager.onSessionEnd()
    }

    private fun makeTool(
        toolName: String,
        toolDescription: String,
        toolSchema: String,
        handle: (JsonObject) -> String
    ): ToolHandler = object : ToolHandler {
        override val name: String = toolName
        override val description: String = toolDescription
        override val schemaJson: String = toolSchema
        override val toolsets: Set<String> = setOf("google_meet")

        /**
         * Asal check_fn ka Android roop: sthaniya driver uplabdh
         * ho, ya kam se kam ek node registered ho (asal handler
         * node par jaane se gate dheela kar deta hai).
         */
        override fun isAvailable(): Boolean =
            manager.driverAvailable || nodeRegistry.listAll().isNotEmpty()

        override suspend fun execute(argsJson: String): String {
            val args = try {
                meetJson.parseToJsonElement(argsJson) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: JsonObject(emptyMap())
            return handle(args)
        }
    }

    /** Asal `resolve_node` — entry se client + naam, ya null. */
    private fun resolveNode(node: String?): Pair<MeetNodeClient, String>? {
        val entry = nodeRegistry.resolve(if (node == "auto") null else node) ?: return null
        val url = entry.meetString("url") ?: return null
        val token = entry.meetString("token") ?: return null
        val name = entry.meetString("name") ?: return null
        return nodeClientFactory(url, token) to name
    }

    /** Asal `_dispatch` — node ho toh remote, warna local; nateeja asal lapet me. */
    private fun dispatch(
        node: String?,
        op: String,
        remote: (MeetNodeClient) -> JsonObject,
        local: () -> JsonObject
    ): String {
        if (node == null) {
            return wrapResult(local(), nodeName = null)
        }
        val resolved = resolveNode(node)
            ?: return errJson(
                "no registered meet node matches ${pyRepr(node)} — " +
                    "run `hermes meet node approve <name> <url> <token>` first")
        val (client, nodeName) = resolved
        val res = try {
            remote(client)
        } catch (e: Exception) {
            return errJson("remote node $op failed: ${e.message ?: e.toString()}", nodeName)
        }
        return wrapResult(res, nodeName)
    }

    /** Asal lapet: `{success: bool, ...res}` (node par pehle `node` naam). */
    private fun wrapResult(res: JsonObject, nodeName: String?): String {
        val ok = res.meetBool("ok") ?: false
        val out = buildJsonObject {
            put("success", JsonPrimitive(ok))
            if (nodeName != null) put("node", JsonPrimitive(nodeName))
            for ((key, value) in res) put(key, value)
        }
        return Json.encodeToString(JsonElement.serializer(), out)
    }

    /** Asal `_err` — `{success: false, error}` (+ node naam ho toh). */
    private fun errJson(msg: String, nodeName: String? = null): String {
        val out = buildJsonObject {
            put("success", JsonPrimitive(false))
            put("error", JsonPrimitive(msg))
            if (nodeName != null) put("node", JsonPrimitive(nodeName))
        }
        return Json.encodeToString(JsonElement.serializer(), out)
    }

    /** Asal `handle_meet_join`. */
    private fun handleJoin(args: JsonObject): String {
        val url = (args.meetString("url") ?: "").trim()
        if (url.isEmpty()) return errJson("url is required")
        val mode = (args.meetString("mode") ?: "transcribe").trim().lowercase(Locale.ROOT)
        if (mode !in setOf("transcribe", "realtime")) {
            return errJson("mode must be 'transcribe' or 'realtime' (got ${pyRepr(mode)})")
        }
        val guestName = args.meetString("guest_name")?.takeIf { it.isNotEmpty() } ?: "Hermes Agent"
        val duration = args.meetString("duration")?.takeIf { it.isNotEmpty() }
        val headed = args.meetBool("headed") ?: false
        val node = args.meetString("node")
        return dispatch(
            node = node,
            op = "start_bot",
            remote = { client ->
                client.startBot(
                    url = url, guestName = guestName, duration = duration,
                    headed = headed, mode = mode)
            },
            local = {
                if (!manager.driverAvailable) {
                    buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive(UnavailableMeetBotDriver.UNAVAILABLE_REASON))
                    }
                } else {
                    manager.start(
                        url = url, guestName = guestName, durationRaw = duration,
                        mode = mode, headed = headed)
                }
            }
        )
    }

    /** Asal `handle_meet_status`. */
    private fun handleStatus(args: JsonObject): String =
        dispatch(
            node = args.meetString("node"),
            op = "status",
            remote = { client -> client.status() },
            local = { manager.status() }
        )

    /** Asal `handle_meet_transcript` — `last` ki jaanch asal jaisi naram. */
    private fun handleTranscript(args: JsonObject): String {
        val lastPrimitive = args["last"] as? JsonPrimitive
        var last: Int? = if (lastPrimitive != null) {
            if (lastPrimitive.isString) {
                lastPrimitive.content.toIntOrNull()
            } else {
                lastPrimitive.doubleOrNull?.toInt()
            }
        } else {
            null
        }
        if (last != null && last < 1) last = null
        val lastFinal = last
        return dispatch(
            node = args.meetString("node"),
            op = "transcript",
            remote = { client -> client.transcript(last = lastFinal) },
            local = { manager.transcript(last = lastFinal) }
        )
    }

    /** Asal `handle_meet_leave`. */
    private fun handleLeave(args: JsonObject): String =
        dispatch(
            node = args.meetString("node"),
            op = "stop",
            remote = { client -> client.stop() },
            local = { manager.stop(reason = "agent called meet_leave") }
        )

    /** Asal `handle_meet_say`. */
    private fun handleSay(args: JsonObject): String {
        val text = (args.meetString("text") ?: "").trim()
        if (text.isEmpty()) return errJson("text is required")
        return dispatch(
            node = args.meetString("node"),
            op = "say",
            remote = { client -> client.say(text) },
            local = { manager.enqueueSay(text) }
        )
    }

    companion object {
        // Asal tools.py ke schema bayan — akshar-ba-akshar.
        private const val MEET_JOIN_DESCRIPTION: String =
            "Join a Google Meet call and start scraping live captions into a transcript file. Only " +
                "meet.google.com URLs are accepted; no calendar scanning, no auto-dial. Spawns a headless " +
                "Chromium subprocess that runs in parallel with the agent loop — returns immediately. Poll " +
                "with meet_status and read captions with meet_transcript. Reminder to the agent: you " +
                "should announce yourself in the meeting (there is no automatic consent announcement)."

        private const val MEET_STATUS_DESCRIPTION: String =
            "Report the current Meet session state — whether the bot is alive, has joined, is sitting " +
                "in the lobby, number of transcript lines captured, and last-caption timestamp."

        private const val MEET_TRANSCRIPT_DESCRIPTION: String =
            "Read the scraped transcript for the active Meet session. Returns " +
                "full transcript unless 'last' is set, in which case returns the last N lines only."

        private const val MEET_LEAVE_DESCRIPTION: String =
            "Leave the active Meet call cleanly, stop caption scraping, and finalize the transcript " +
                "file. Safe to call when no meeting is active — returns ok=false with a reason."

        private const val MEET_SAY_DESCRIPTION: String =
            "Speak text into the active Meet call. Requires the active meeting to have been joined " +
                "with mode='realtime'. The text is queued to the bot's OpenAI Realtime session; the " +
                "generated audio is streamed into Chrome's fake microphone via a virtual audio device " +
                "(PulseAudio null-sink on Linux, BlackHole on macOS). Returns immediately — the actual " +
                "speech lags by a couple of seconds."

        private val MEET_JOIN_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "url": {"type": "string", "description": "Full https://meet.google.com/... URL. Required."},
                "mode": {"type": "string", "enum": ["transcribe", "realtime"],
                         "description": "transcribe (default): listen-only, scrape captions. realtime: also enable agent speech via meet_say (requires OpenAI Realtime key + platform audio bridge)."},
                "guest_name": {"type": "string", "description": "Display name to use when joining as guest. Defaults to 'Hermes Agent'."},
                "duration": {"type": "string", "description": "Optional max duration before auto-leave (e.g. '30m', '2h', '90s'). Omit to stay until meet_leave is called."},
                "headed": {"type": "boolean", "description": "Run Chromium headed instead of headless (debug only). Default false."},
                "node": {"type": "string", "description": "Name of a registered remote node to run the bot on (useful when the gateway runs on a headless Linux box but the user's Chrome with a signed-in Google profile lives on their Mac). Pass 'auto' to use the single registered node. Default: run locally. Nodes are approved via `hermes meet node approve`."}
              },
              "required": ["url"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val MEET_STATUS_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "node": {"type": "string"}
              },
              "additionalProperties": false
            }
        """.trimIndent()

        private val MEET_TRANSCRIPT_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "last": {"type": "integer", "minimum": 1,
                         "description": "Optional: return only the last N caption lines. Useful for polling during a meeting without re-reading the whole transcript."},
                "node": {"type": "string"}
              },
              "additionalProperties": false
            }
        """.trimIndent()

        private val MEET_LEAVE_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "node": {"type": "string"}
              },
              "additionalProperties": false
            }
        """.trimIndent()

        private val MEET_SAY_SCHEMA: String = """
            {
              "type": "object",
              "properties": {
                "text": {"type": "string", "description": "Text to speak."},
                "node": {"type": "string"}
              },
              "required": ["text"],
              "additionalProperties": false
            }
        """.trimIndent()
    }
}

/**
 * plugin.yaml ka manifest roop — asal fields (naam google_meet,
 * version 0.2.0, kind standalone, paanch tools, on_session_end hook).
 * Registry me jodna wiring ka kaam hai (pending).
 */
fun googleMeetPluginManifest(): PluginManifest = PluginManifest(
    name = "google_meet",
    version = "0.2.0",
    description = "Join a Google Meet call, transcribe live captions, speak in realtime, " +
        "and follow up afterwards.",
    author = "NousResearch",
    providesTools = listOf("meet_join", "meet_leave", "meet_status", "meet_transcript", "meet_say"),
    providesHooks = listOf("on_session_end"),
    kind = "standalone"
)
