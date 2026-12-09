package com.hermes.agent.acp

/**
 * Headless slash commands — asal `commands.py` ka port.
 *
 * ACP sessions me `/help`, `/model`, `/tools`, `/context`, `/reset`,
 * `/compress`, `/steer`, `/queue`, `/version` chalte hain. Jo command
 * shared turn state badalti hai (reset/compress/model) woh sirf idle
 * session par chalti hai — live turn ke neeche history saaf karna ya
 * agent badalna turn ko tod dega (gateway parity).
 *
 * Agent wale kaam `AcpAgentOps` seam se hote hain (HermesApp bharta hai);
 * seam na ho toh command "available nahi" kehta hai, crash nahi karta.
 */
object AcpCommands {

    /** Aise commands jo live turn ke saath nahi chal sakte. */
    val MID_TURN_BLOCKED_COMMANDS = setOf("reset", "compress", "model")

    /** Naam → (help text, advertised description, input hint). */
    val COMMANDS: Map<String, Triple<String, String, String?>> = linkedMapOf(
        "help" to Triple("Show available commands", "List available commands", null),
        "model" to Triple("Show or change current model", "Show current model and provider, or switch models", "model name to switch to"),
        "tools" to Triple("List available tools", "List available tools with descriptions", null),
        "context" to Triple("Show conversation context info", "Show conversation message counts by role", null),
        "reset" to Triple("Clear conversation history", "Clear conversation history", null),
        "compress" to Triple("Compress conversation context", "Compress conversation context", null),
        "steer" to Triple("Inject guidance into the currently running agent turn", "Inject guidance into the currently running agent turn", "guidance for the active turn"),
        "queue" to Triple("Queue a prompt to run after the current turn finishes", "Queue a prompt to run after the current turn finishes", "prompt to run next"),
        "version" to Triple("Show Hermes version", "Show Hermes version", null),
    )

    /** Client ko advertise kiye jane wale commands. */
    fun availableCommands(): List<AcpSlashCommand> =
        COMMANDS.entries.map { (name, triple) ->
            AcpSlashCommand(name = name, description = triple.second, inputHint = triple.third)
        }

    /**
     * Agent wale kaam — server/HermesApp se judte hain. Har function
     * best-effort hai: na mile toh command seedha "available nahi" kehta hai.
     */
    interface AgentOps {
        /** Model badlo → (old provider, new provider, new model). */
        suspend fun switchModel(state: AcpSessionManager.SessionState, rawModel: String): Triple<String?, String, String>
        /** Context compress karo → (pehle msgs, baad msgs, pehle tokens, baad tokens) ya null. */
        suspend fun compressContext(state: AcpSessionManager.SessionState, args: String): AcpSessionManager.CompressResult?
        /** Agent ka session state reset karo (history saaf karne ke baad). */
        suspend fun resetSessionState(state: AcpSessionManager.SessionState)
        /** Tools ki list (naam → description). */
        suspend fun listTools(state: AcpSessionManager.SessionState): List<Pair<String, String>>
        /** Context window (tokens) — na pata ho toh 0. */
        fun contextLength(state: AcpSessionManager.SessionState): Int
        /** Compression threshold (tokens) — na pata ho toh 0. */
        fun compressionThreshold(state: AcpSessionManager.SessionState): Int
        /** Auto-compaction on hai ya nahi. */
        fun compressionEnabled(state: AcpSessionManager.SessionState): Boolean
        /** Hermes version string. */
        fun version(): String
        /** Live turn ko steer karo — hua toh true. */
        suspend fun steer(state: AcpSessionManager.SessionState, text: String): Boolean
    }

    /** Rough token andaza — history + system prompt + tool schemas. */
    fun estimateTokensRough(
        history: List<AcpEvents.AcpHistoryMessage>,
        systemPrompt: String = "",
        toolCount: Int = 0,
    ): Int {
        var chars = systemPrompt.length + toolCount * 400
        for (message in history) {
            chars += (message.content?.length ?: 0) + (message.reasoning?.length ?: 0)
            chars += message.toolCalls.sumOf { (it.arguments?.length ?: 0) + it.name.length }
        }
        return chars / 4
    }

    /**
     * Slash command dispatch karo. Anjaan command par null milta hai —
     * woh LLM ko jaata hai. Mutating command busy session par seedha
     * "busy" jawab deta hai, turn claim nahi karta.
     */
    suspend fun handleSlashCommand(
        text: String,
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String? {
        val parts = text.trim().split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].removePrefix("/").lowercase()
        val args = if (parts.size > 1) parts[1].trim() else ""
        if (cmd !in COMMANDS) return null
        val mutating = cmd in MID_TURN_BLOCKED_COMMANDS
        if (mutating) {
            val busy = state.withLock {
                if (state.isRunning || state.commandOp) true else {
                    state.commandOp = true
                    false
                }
            }
            if (busy) {
                return "Session is busy; /$cmd only works while the session is idle. Wait for the current response or cancel first."
            }
        }
        try {
            return when (cmd) {
                "help" -> cmdHelp()
                "model" -> cmdModel(args, state, ops)
                "tools" -> cmdTools(state, ops)
                "context" -> cmdContext(state, ops)
                "reset" -> cmdReset(state, ops)
                "compress" -> cmdCompress(args, state, ops)
                "steer" -> cmdSteer(args, state, ops)
                "queue" -> cmdQueue(args, state)
                "version" -> "Hermes Agent v${ops?.version() ?: "0.1.0"}"
                else -> null
            }
        } catch (e: Exception) {
            return "Error executing /$cmd: $e"
        } finally {
            if (mutating) state.withLock { state.commandOp = false }
        }
    }

    private fun cmdHelp(): String {
        val lines = ArrayList<String>()
        lines += "Available commands:"
        lines += ""
        for ((cmd, triple) in COMMANDS) {
            lines += "  /${cmd.padEnd(10)}  ${triple.first}"
        }
        lines += ""
        lines += "Unrecognized /commands are sent to the model as normal messages."
        return lines.joinToString("\n")
    }

    private suspend fun cmdModel(
        args: String,
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        if (ops == null) return "Model switching is not available in this session."
        if (args.isEmpty()) {
            val model = state.model.ifEmpty { "unknown" }
            return "Current model: $model\nProvider: ${state.provider ?: "auto"}"
        }
        val (_, targetProvider, newModel) = ops.switchModel(state, args)
        return "Model switched to: $newModel\nProvider: ${state.provider ?: targetProvider}"
    }

    private suspend fun cmdTools(
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        if (ops == null) return "Could not list tools: tool registry is not available."
        val tools = try {
            ops.listTools(state)
        } catch (e: Exception) {
            return "Could not list tools: $e"
        }
        if (tools.isEmpty()) return "No tools available."
        val lines = ArrayList<String>()
        lines += "Available tools (${tools.size}):"
        for ((name, desc) in tools) {
            val short = if (desc.length > 80) desc.take(77) + "..." else desc
            lines += "  $name: $short"
        }
        return lines.joinToString("\n")
    }

    private fun cmdContext(
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        val history = state.historySnapshot()
        val nMessages = history.size
        val roles = history.groupingBy { it.role }.eachCount()
        val model = state.model
        val provider = state.provider ?: "auto"
        val contextLength = ops?.contextLength(state) ?: 0
        val thresholdTokens = ops?.compressionThreshold(state) ?: 0
        val approxTokens = estimateTokensRough(history)
        val lines = ArrayList<String>()
        lines += if (nMessages > 0) "Conversation: $nMessages messages"
            else "Conversation is empty (no messages yet)."
        lines += "  user: ${roles["user"] ?: 0}, assistant: ${roles["assistant"] ?: 0}, " +
            "tool: ${roles["tool"] ?: 0}, system: ${roles["system"] ?: 0}"
        if (model.isNotEmpty()) lines += "Model: $model"
        lines += "Provider: $provider"
        if (approxTokens > 0 && contextLength > 0) {
            val usagePct = (approxTokens.toDouble() / contextLength) * 100
            lines += "Context usage: ~${"%,d".format(approxTokens)} / ${"%,d".format(contextLength)} tokens (${"%.1f".format(usagePct)}%)"
        } else if (approxTokens > 0) {
            lines += "Context usage: ~${"%,d".format(approxTokens)} tokens"
        }
        val threshold = when {
            thresholdTokens > 0 -> thresholdTokens
            contextLength > 0 -> (contextLength * 0.80).toInt()
            else -> 0
        }
        if (threshold > 0 && approxTokens > 0) {
            val thresholdPct = if (contextLength > 0) (threshold.toDouble() / contextLength) * 100 else 0.0
            val pctNote = if (thresholdPct > 0) ", ${"%.0f".format(thresholdPct)}%" else ""
            if (approxTokens >= threshold) {
                lines += "Compression: due now (threshold ~${"%,d".format(threshold)}$pctNote). Run /compress."
            } else {
                val remaining = maxOf(threshold - approxTokens, 0)
                lines += "Compression: ~${"%,d".format(remaining)} tokens until threshold (~${"%,d".format(threshold)}$pctNote)."
            }
        } else if (threshold > 0) {
            lines += "Compression threshold: ~${"%,d".format(threshold)} tokens"
        }
        val compressionEnabled = ops?.compressionEnabled(state) ?: true
        lines += if (!compressionEnabled) {
            "Auto-compaction is disabled (compression.enabled: false); /compress still compresses manually."
        } else {
            "Tip: run /compress to compress manually before the threshold."
        }
        return lines.joinToString("\n")
    }

    private suspend fun cmdReset(
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        state.clearHistory()
        try {
            ops?.resetSessionState(state)
        } catch (e: Exception) {
            return "Conversation history cleared. Agent session state reset failed; see logs."
        } finally {
            state.manager?.saveSession(state.sessionId)
        }
        return "Conversation history cleared."
    }

    private suspend fun cmdCompress(
        args: String,
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        if (state.historySnapshot().isEmpty()) return "Nothing to compress — conversation is empty."
        if (ops == null) return "Context compression not available for this agent."
        val result = try {
            ops.compressContext(state, args)
        } catch (e: Exception) {
            return "Compression failed: $e"
        } ?: return "Context compression not available for this agent."
        return "Context compressed: ${result.beforeMessages} -> ${result.afterMessages} messages\n" +
            "~${"%,d".format(result.beforeTokens)} -> ~${"%,d".format(result.afterTokens)} tokens"
    }

    private suspend fun cmdSteer(
        args: String,
        state: AcpSessionManager.SessionState,
        ops: AgentOps?,
    ): String {
        val steerText = args.trim()
        if (steerText.isEmpty()) return "Usage: /steer <guidance>"
        val steered = state.withLock { state.isRunning } &&
            ops != null &&
            try {
                ops.steer(state, steerText)
            } catch (e: Exception) {
                false
            }
        if (steered) {
            val preview = if (steerText.length > 80) steerText.take(80) + "..." else steerText
            return "Steer queued for the active turn: $preview"
        }
        val queued = state.withLock {
            state.queuedPrompts += steerText
            state.queuedPrompts.size
        }
        return "No active turn — queued for the next turn. ($queued queued)"
    }

    private fun cmdQueue(
        args: String,
        state: AcpSessionManager.SessionState,
    ): String {
        val queuedText = args.trim()
        if (queuedText.isEmpty()) return "Usage: /queue <prompt>"
        val queued = state.withLock {
            state.queuedPrompts += queuedText
            state.queuedPrompts.size
        }
        return "Queued for the next turn. ($queued queued)"
    }
}
