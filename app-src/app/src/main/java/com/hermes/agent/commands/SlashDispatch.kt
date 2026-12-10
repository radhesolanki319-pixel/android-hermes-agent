package com.hermes.agent.commands

/**
 * Slash command dispatch — PARITY_LIST §11 "Slash commands" (2/2).
 *
 * Asal roop: `cli.py` ka `process_command()` + `_SLASH_DISPATCH`
 * (canonical naam -> (method, pass_arg)) aur `hermes_cli/
 * cli_commands_mixin.py` ke `_handle_<name>_command` handlers.
 * Asal me koi `elif` ladder nahi hai — dispatch naam se hota hai;
 * yahan bhi wahi: pehle [SlashCommands.resolveCommand], phir
 * [SlashAgentOps] ka naam-wala handler.
 *
 * Android roop: chat input (`ChatActivity.sendCurrentMessage`)
 * "/" se shuru hone wala text yahan bhejta hai. Jo command
 * registry me hai hi nahi, woh wapas `null` deta hai — text
 * agent ko turn ki tarah jata hai. Jo command `cli_only` hai
 * (terminal screen, `$EDITOR`, clipboard, TUI repaint), use
 * saaf mana kiya jata hai — phone par uska koi roop nahi.
 *
 * Busy (agent kaam kar raha ho) niyam asal Guard-2 jaisa:
 * - har pehchana hua command beech me dispatch hota hai
 *   (asal `should_bypass_active_session` — koi bhi pehchana
 *   command queue me nahi jata, warna jawab 0-char aata hai).
 * - "interrupt_then_dispatch" wale (/new, /stop) pehle turn
 *   rokte hain — host `interruptCurrentTurn()` deta hai.
 */

/** Chat input se nikla hua slash command. */
data class ParsedSlashCommand(
    val name: String,
    val args: String,
    val def: CommandDef
) {
    /** Pehla arg token (subcommand jaisa), ya khaali. */
    val firstArg: String get() = args.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
}

/** Dispatch ka natija — chat me dikhane layak text. */
data class SlashResult(
    val text: String,
    /** true = turn ke roop me agent ko bhejne ki zaroorat nahi. */
    val handled: Boolean = true
)

/**
 * Host ko dene wale operations — asal CLI mixin handlers ka seam.
 * HermesApp/ChatActivity ise `HermesAgent` + stores se bharta hai.
 * Har method ka default `null` matlab "yeh host nahi janta" —
 * dispatcher tab imaandaar "abhi nahi" jawab deta hai, galat
 * daava nahi karta.
 */
interface SlashAgentOps {
    suspend fun newSession(name: String?): String? = null
    suspend fun interruptCurrentTurn(): Boolean = false
    suspend fun compressContext(args: String): String? = null
    suspend fun switchModel(args: String): String? = null
    suspend fun setGoal(args: String): String? = null
    suspend fun queuePrompt(args: String): String? = null
    suspend fun steer(args: String): String? = null
    suspend fun sessionStatus(): String? = null
    suspend fun contextView(args: String): String? = null
    suspend fun undoTurns(count: Int): String? = null
    suspend fun retryLast(): String? = null
    suspend fun setTitle(name: String): String? = null
    suspend fun branchSession(args: String): String? = null
    suspend fun listSessions(): String? = null
    suspend fun resumeSession(name: String): String? = null
    suspend fun showHistory(): String? = null
    suspend fun saveConversation(args: String): String? = null
    suspend fun rollback(args: String): String? = null
    suspend fun setPersonality(name: String): String? = null
    suspend fun setSkin(name: String): String? = null
    suspend fun toggleYolo(): String? = null
    suspend fun setApprovals(args: String): String? = null
    suspend fun setReasoning(args: String): String? = null
    suspend fun setFastMode(args: String): String? = null
    suspend fun toggleVoice(args: String): String? = null
    suspend fun toggleWakeWord(args: String): String? = null
    suspend fun togglePet(args: String): String? = null
    suspend fun showInsights(args: String): String? = null
    suspend fun showJourney(args: String): String? = null
    suspend fun listTools(args: String): String? = null
    suspend fun listSkills(args: String): String? = null
    suspend fun memoryReview(args: String): String? = null
    suspend fun manageCron(args: String): String? = null
    suspend fun manageKanban(args: String): String? = null
    suspend fun showUsage(args: String): String? = null
    suspend fun version(): String? = null
    suspend fun updateApp(): String? = null
    suspend fun refineConversation(args: String): String? = null
    suspend fun reviewWork(args: String): String? = null
    suspend fun startPlan(args: String): String? = null
    suspend fun runMoa(args: String): String? = null
    suspend fun manageLoop(args: String): String? = null
    suspend fun manageHeartbeat(args: String): String? = null
    suspend fun manageSubgoal(args: String): String? = null
    suspend fun manageBlueprint(args: String): String? = null
    suspend fun manageSuggestions(args: String): String? = null
    suspend fun manageCurator(args: String): String? = null
    suspend fun manageBundles(): String? = null
    suspend fun learnSkill(args: String): String? = null
    suspend fun initAgentsMd(args: String): String? = null
    suspend fun approvePending(args: String): String? = null
    suspend fun denyPending(args: String): String? = null
    suspend fun pauseWork(args: String): String? = null
    suspend fun listAgents(): String? = null
    suspend fun backgroundPrompt(args: String): String? = null
    suspend fun sideQuestion(args: String): String? = null
    suspend fun showDiff(args: String): String? = null
    suspend fun showProfile(): String? = null
    suspend fun showWhoAmI(): String? = null
    suspend fun exportProfile(args: String): String? = null
    suspend fun importProfile(args: String): String? = null
    suspend fun setBusyMode(args: String): String? = null
    suspend fun toggleFocus(args: String): String? = null
    suspend fun toggleFooter(args: String): String? = null
    suspend fun toggleVerbose(): String? = null
    suspend fun toggleTimestamps(args: String): String? = null
    suspend fun toggleBattery(args: String): String? = null
    suspend fun toggleStatusBar(): String? = null
    suspend fun setCodexRuntime(args: String): String? = null
    suspend fun reloadEnv(): String? = null
    suspend fun reloadMcp(): String? = null
    suspend fun reloadSkills(): String? = null
    suspend fun manageBrowser(args: String): String? = null
    suspend fun listPlugins(): String? = null
    suspend fun listToolsets(): String? = null
    suspend fun initiateSetup(): String? = null
    suspend fun hatchPet(args: String): String? = null
    suspend fun listPlatforms(): String? = null
    suspend fun managePlatform(args: String): String? = null
    suspend fun showDebug(args: String): String? = null
    suspend fun login(): String? = null
    suspend fun showTopup(): String? = null
    suspend fun showSubscription(): String? = null
}

object SlashDispatch {

    /**
     * Chat input ko parse karo. `/name args` mile to [ParsedSlashCommand],
     * warna null (aam sandesh — agent ko jayega).
     * Asal: naam lowercase, leading slash optional, args trim.
     */
    fun parse(input: String): ParsedSlashCommand? {
        val text = input.trim()
        if (!text.startsWith("/")) return null
        val body = text.removePrefix("/").trim()
        if (body.isEmpty()) return null
        val space = body.indexOfAny(charArrayOf(' ', '\t'))
        val name = if (space < 0) body else body.substring(0, space)
        val args = if (space < 0) "" else body.substring(space + 1).trim()
        val def = SlashCommands.resolveCommand(name) ?: return null
        return ParsedSlashCommand(def.name, args, def)
    }

    /** Sirf pehchanna hua command hai ya nahi (bina dispatch kiye). */
    fun isSlashCommand(input: String): Boolean = parse(input) != null

    /**
     * Ek parsed command chalao. `agentBusy` = agent abhi turn me hai.
     * Local jawab (help/version) yahin banta hai; baaki [SlashAgentOps]
     * ko jata hai; host na jane to imaandaar "abhi nahi" milta hai.
     */
    suspend fun dispatch(
        parsed: ParsedSlashCommand,
        ops: SlashAgentOps,
        agentBusy: Boolean = false
    ): SlashResult {
        val def = parsed.def
        val args = parsed.args

        // Terminal-only commands phone par nahi chalte.
        if (def.cliOnly && def.gatewayConfigGate == null) {
            return SlashResult(
                "/${def.name} terminal wala command hai — phone app me nahi chalta. " +
                    "Iske badle chat me seedha likho, ya ${phoneAlternative(def.name)}"
            )
        }
        // Beech me chalane wale: interrupt-then-dispatch pehle turn rokte hain.
        if (agentBusy && SlashCommands.isInterruptThenDispatch(def.name)) {
            ops.interruptCurrentTurn()
        }

        val answer: String? = when (def.name) {
            "help" -> helpText(args)
            "commands" -> commandsText(args)
            "version" -> ops.version()
            "new" -> ops.newSession(args.ifBlank { null })
            "stop" -> {
                ops.interruptCurrentTurn()
                "Ruk gaya — chal raha kaam rok diya."
            }
            "compress" -> ops.compressContext(args)
            "model" -> ops.switchModel(args)
            "goal" -> ops.setGoal(args)
            "subgoal" -> ops.manageSubgoal(args)
            "queue" -> ops.queuePrompt(args)
            "steer" -> ops.steer(args)
            "status" -> ops.sessionStatus()
            "context", "ctx" -> ops.contextView(args)
            "undo" -> ops.undoTurns(args.trim().toIntOrNull() ?: 1)
            "retry" -> ops.retryLast()
            "title" -> ops.setTitle(args)
            "branch", "fork" -> ops.branchSession(args)
            "sessions" -> ops.listSessions()
            "resume" -> ops.resumeSession(args)
            "history" -> ops.showHistory()
            "save" -> ops.saveConversation(args)
            "rollback" -> ops.rollback(args)
            "personality" -> ops.setPersonality(args)
            "skin" -> ops.setSkin(args)
            "yolo" -> ops.toggleYolo()
            "approvals" -> ops.setApprovals(args)
            "reasoning" -> ops.setReasoning(args)
            "fast" -> ops.setFastMode(args)
            "voice" -> ops.toggleVoice(args)
            "wake" -> ops.toggleWakeWord(args)
            "pet" -> ops.togglePet(args)
            "insights" -> ops.showInsights(args)
            "journey", "learning", "memory-graph" -> ops.showJourney(args)
            "tools" -> ops.listTools(args)
            "toolsets" -> ops.listToolsets()
            "skills" -> ops.listSkills(args)
            "memory" -> ops.memoryReview(args)
            "bundles" -> ops.manageBundles()
            "cron" -> ops.manageCron(args)
            "kanban" -> ops.manageKanban(args)
            "usage" -> ops.showUsage(args)
            "update" -> ops.updateApp()
            "refine" -> ops.refineConversation(args)
            "review" -> ops.reviewWork(args)
            "plan" -> ops.startPlan(args)
            "moa" -> ops.runMoa(args)
            "loop", "proactive" -> ops.manageLoop(args)
            "heartbeat", "hb" -> ops.manageHeartbeat(args)
            "blueprint", "bp" -> ops.manageBlueprint(args)
            "suggestions", "suggest" -> ops.manageSuggestions(args)
            "curator" -> ops.manageCurator(args)
            "learn" -> ops.learnSkill(args)
            "init" -> ops.initAgentsMd(args)
            "approve" -> ops.approvePending(args)
            "deny" -> ops.denyPending(args)
            "pause" -> ops.pauseWork(args)
            "agents", "tasks" -> ops.listAgents()
            "bg" -> ops.backgroundPrompt(args)
            "btw" -> ops.sideQuestion(args)
            "diff" -> ops.showDiff(args)
            "profile" -> ops.showProfile()
            "whoami" -> ops.showWhoAmI()
            "export" -> ops.exportProfile(args)
            "import" -> ops.importProfile(args)
            "busy" -> ops.setBusyMode(args)
            "focus" -> ops.toggleFocus(args)
            "footer" -> ops.toggleFooter(args)
            "verbose" -> ops.toggleVerbose()
            "timestamps", "ts" -> ops.toggleTimestamps(args)
            "battery" -> ops.toggleBattery(args)
            "statusbar", "sb" -> ops.toggleStatusBar()
            "codex-runtime", "codex_runtime" -> ops.setCodexRuntime(args)
            "reload" -> ops.reloadEnv()
            "reload-mcp", "reload_mcp" -> ops.reloadMcp()
            "reload-skills", "reload_skills" -> ops.reloadSkills()
            "browser" -> ops.manageBrowser(args)
            "plugins" -> ops.listPlugins()
            "initiate-setup", "initiate_setup" -> ops.initiateSetup()
            "hatch", "generate-pet" -> ops.hatchPet(args)
            "platforms", "gateway" -> ops.listPlatforms()
            "platform" -> ops.managePlatform(args)
            "debug" -> ops.showDebug(args)
            "login" -> ops.login()
            "topup" -> ops.showTopup()
            "subscription", "upgrade" -> ops.showSubscription()
            else -> null
        }
        if (answer != null) return SlashResult(answer)
        // Registry me hai, par is host par abhi wired nahi — jhootha daava nahi.
        return SlashResult(
            "/${def.name} pehchana gaya (${def.description}), par app me abhi wired nahi hai — " +
                "yeh hissa baaki hai."
        )
    }

    /** Terminal-only command ka phone wala badal (jab ho). */
    fun phoneAlternative(name: String): String = when (name) {
        "clear" -> "naya session /new se shuru karo"
        "history" -> "session list /sessions se dekho"
        "prompt", "compose" -> "chat me seedha likho"
        "copy" -> "jawab ko lamba dabakar copy karo"
        "paste", "image" -> "chat me photo attach karo"
        "skin" -> "Settings me theme badlo"
        "pet" -> "pet abhi chat me nahi dikhta — baad me aayega"
        else -> "chat me seedha likho"
    }

    /**
     * `/help` text — asal `show_help()`: category-wise, gateway_only
     * chhupte hain. Filter diya ho to sirf milte-julte dikhao.
     */
    fun helpText(filter: String = ""): String {
        val query = filter.trim().lowercase()
        val lines = mutableListOf<String>()
        if (query == "skills") {
            return "Skill commands: skill ka naam / se likho (jaise /<skill-name>). " +
                "Poori list /skills se dekho."
        }
        for ((category, entries) in SlashCommands.commandsByCategory()) {
            val shown = entries.filter { (name, desc) ->
                query.isBlank() || name.contains(query) || desc.lowercase().contains(query)
            }
            if (shown.isEmpty()) continue
            lines.add("— $category —")
            for ((name, desc) in shown) lines.add("$name — $desc")
        }
        if (lines.isEmpty()) return "Koi command '$filter' se nahi mila. /help se poori list dekho."
        return lines.joinToString("\n")
    }

    /** `/commands` — paginated jaisi list (asal gateway_commands). */
    fun commandsText(pageArg: String): String {
        val all = SlashCommands.commandsFlat().keys.sorted()
        val page = pageArg.trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
        val perPage = 30
        val start = (page - 1) * perPage
        if (start >= all.size) return "Page $page khaali hai — kul ${all.size} commands hain."
        val slice = all.subList(start, minOf(start + perPage, all.size))
        return "Commands (page $page):\n" + slice.joinToString("\n") +
            "\n— kul ${all.size} commands, agla page: /commands ${page + 1}"
    }
}
