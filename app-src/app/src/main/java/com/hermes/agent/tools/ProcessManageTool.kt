package com.hermes.agent.tools

import kotlinx.serialization.json.put

/**
 * `process_manage` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/process_registry.py` ke aakhir me `PROCESS_SCHEMA` +
 * `_handle_process` (list/poll/log/wait/kill/write/submit/close/handoff).
 * Yaha wahi actions, `ProcessRegistry` ke upar:
 * - list: saare background processes (halat + output ki jhalak)
 * - poll: halat + pichle poll ke baad ki nayi output
 * - log: poori output, line offset/limit ke saath (default aakhri 200)
 * - wait: khatm hone tak ruko ya timeout (partial output on timeout)
 * - kill: pehle SIGTERM, na ruke toh SIGKILL
 * - write: stdin par seedha likho (bina newline); submit: Enter ke saath
 * - close: stdin par EOF
 * - handoff: NAHI chalta — subagent system abhi nahi bana (PARITY_LIST §1 🔨)
 *
 * session_id poora ya uska anokha aage wala hissa — asal jaisa
 * ("any unique prefix works").
 */
class ProcessManageTool(
    private val registry: ProcessRegistry
) : ToolHandler {

    override val name: String = "process_manage"

    override val toolsets: Set<String> = setOf(Toolsets.TERMINAL)

    override val description: String =
        "Poll, wait on, or kill background terminal processes (from " +
            "terminal(background=true)). " +
            "Completed results remain retrievable by session_id (newest 64 results kept; " +
            "log files stay on disk). " +
            "poll: status + new output. log: full output, paged. wait: block " +
            "until exit or timeout (partial output on timeout). write vs " +
            "submit: submit appends Enter — use it to answer prompts; write " +
            "sends raw bytes, no newline. close: EOF stdin. kill: terminate. " +
            "handoff is NOT available yet (no subagent system on Android)."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {
              "type": "string",
              "enum": ["list", "poll", "log", "wait", "kill", "write", "submit", "close", "handoff"]
            },
            "session_id": {
              "type": "string",
              "description": "From terminal background output; any unique prefix works ('4dae' for proc_4dae56ca81f6). Required except for 'list'."
            },
            "data": {
              "type": "string",
              "description": "Stdin text for write/submit; purpose sentence for handoff."
            },
            "timeout": {
              "type": "integer",
              "description": "Max seconds for 'wait'.",
              "minimum": 1
            },
            "offset": {
              "type": "integer",
              "description": "Log line offset (default: last 200)."
            },
            "limit": {
              "type": "integer",
              "description": "Max log lines.",
              "minimum": 1
            }
          },
          "required": ["action"]
        }
    """

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase().orEmpty()
        val sessionId = with(ToolJson) { args.string("session_id") }?.trim().orEmpty()
        if (action.isEmpty()) {
            return ToolJson.error(
                "process_manage: 'action' chahiye — list, poll, log, wait, kill, write, submit, close, handoff"
            )
        }
        if (action == "list") {
            return registry.listJson()
        }
        if (action == "handoff") {
            return ToolJson.error(
                "handoff sirf subagent ke liye hai — subagent system abhi nahi bana " +
                    "(PARITY_LIST §1), isliye handoff abhi nahi chalta. " +
                    "Apna process khud sambhalo (poll/log/wait/kill)."
            )
        }
        if (action !in setOf("poll", "log", "wait", "kill", "write", "submit", "close")) {
            return ToolJson.error(
                "Unknown process action: $action. Use: list, poll, log, wait, kill, write, submit, close, handoff"
            )
        }
        if (sessionId.isEmpty()) {
            return ToolJson.error("session_id is required for $action")
        }
        val session = registry.resolve(sessionId)
            ?: return ToolJson.error(
                "session '$sessionId' nahi mila — process_manage(action='list') se session_id lo"
            )
        return when (action) {
            "poll" -> registry.pollJson(session)
            "log" -> registry.logJson(
                session,
                with(ToolJson) { args.int("offset") },
                with(ToolJson) { args.int("limit") }
            )
            "wait" -> registry.waitJson(
                session,
                with(ToolJson) { args.int("timeout") }
            )
            "kill" -> registry.killJson(session)
            "write" -> registry.writeStdinJson(
                session,
                with(ToolJson) { args.string("data") }.orEmpty(),
                submit = false
            )
            "submit" -> registry.writeStdinJson(
                session,
                with(ToolJson) { args.string("data") }.orEmpty(),
                submit = true
            )
            "close" -> registry.closeStdinJson(session)
            else -> ToolJson.error("Unknown process action: $action")
        }
    }
}
