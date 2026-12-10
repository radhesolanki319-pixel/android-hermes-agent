package com.hermes.agent.commands

/**
 * Slash command registry — PARITY_LIST §11 "Slash commands".
 *
 * Asal roop: `hermes_cli/commands.py` — `COMMAND_REGISTRY` hi ek
 * jagah hai jahan command likha jata hai; CLI help, gateway dispatch,
 * Telegram BotCommands, Slack mapping aur autocomplete sab isi se
 * bante hain. Yahi niyam yahan bhi: ek command jodne ke liye sirf
 * ek `CommandDef` jodo — baaki sab (help, lookup, gateway list)
 * isi table se banta hai.
 *
 * Android roop: terminal REPL ki jagah app ki chat screen hai —
 * `ChatActivity` ka input `/name args` pehchanta hai aur
 * [SlashDispatch] ko deta hai. `cli_only` wale commands (screen
 * saaf karna, `$EDITOR` kholna, clipboard, TUI repaint) phone par
 * nahi chalte — registry me nishan laga hai, dispatcher unhe
 * saaf mana karta hai. `gateway_only` wale (approve/deny, pause,
 * topic, sethome) chat/gateway se chalte hain.
 *
 * Busy policy (agent kaam kar raha ho tab):
 * - "reject" — mana karo (default; asal Guard-2 catch-all).
 * - "dispatch" — beech me bhi chalao.
 * - "interrupt_then_dispatch" — pehle turn roko, phir chalao
 *   (/new, /stop; asal Guard 1).
 *
 * Naam/alias/description/category asal jaisi hi hain (angrezi
 * source text) — i18n baad me `t()` se hogi, jaise asal me
 * `slash.<name>.description` keys se hoti hai.
 */

/** Ek slash command ki paribhasha — asal `CommandDef`. */
data class CommandDef(
    val name: String,
    val description: String,
    val category: String,
    val aliases: List<String> = emptyList(),
    val argsHint: String = "",
    val subcommands: List<String> = emptyList(),
    val cliOnly: Boolean = false,
    val gatewayOnly: Boolean = false,
    val gatewayConfigGate: String? = null,
    val busyPolicy: String = "reject",
    val busyHandler: String? = null,
    val execute: String? = null,
    val argumentMode: String? = null,
    val desktop: String? = null,
    val desktopSubcommands: List<String>? = null
) {
    /** "/name" jaisa dikhane wala naam. */
    val slashName: String get() = "/$name"
}

/** Registry categories — asal ke 5 hisse. */
object SlashCategories {
    const val SESSION: String = "Session"
    const val CONFIGURATION: String = "Configuration"
    const val TOOLS_SKILLS: String = "Tools & Skills"
    const val INFO: String = "Info"
    const val EXIT: String = "Exit"
    val ALL: List<String> = listOf(SESSION, CONFIGURATION, TOOLS_SKILLS, INFO, EXIT)
}

/** Busy-indicator styles — asal `INDICATOR_STYLES` (hermes_constants.py). */
object IndicatorStyles {
    val ALL: List<String> = listOf("ascii", "emoji", "kaomoji", "unicode")
    const val DEFAULT: String = "ascii"
}

/** Busy policies — asal `VALID_BUSY_POLICIES`. */
object SlashBusyPolicy {
    const val DISPATCH: String = "dispatch"
    const val REJECT: String = "reject"
    const val INTERRUPT_THEN_DISPATCH: String = "interrupt_then_dispatch"
    val ALL: Set<String> = setOf(DISPATCH, REJECT, INTERRUPT_THEN_DISPATCH)
}

/**
 * Poora registry — asal `COMMAND_REGISTRY` (103 commands).
 * Order asal jaisa hi hai (category-wise).
 */
object SlashCommands {

    val REGISTRY: List<CommandDef> = listOf(
        // ---- Session ----
        CommandDef("start", "Acknowledge platform start pings without a reply", SlashCategories.SESSION,
            gatewayOnly = true, busyPolicy = SlashBusyPolicy.DISPATCH, busyHandler = "start"),
        CommandDef("new", "Start a new session (fresh session ID + history)", SlashCategories.SESSION,
            aliases = listOf("reset"), argsHint = "[name]",
            busyPolicy = SlashBusyPolicy.INTERRUPT_THEN_DISPATCH, busyHandler = "new"),
        CommandDef("topic", "Enable or inspect Telegram DM topic sessions", SlashCategories.SESSION,
            gatewayOnly = true, argsHint = "[off|help|session-id]"),
        CommandDef("clear", "Clear screen and start a new session", SlashCategories.SESSION,
            cliOnly = true, desktop = "terminal"),
        CommandDef("redraw", "Force a full UI repaint (recovers from terminal drift)", SlashCategories.SESSION,
            cliOnly = true, desktop = "terminal"),
        CommandDef("history", "Show conversation history", SlashCategories.SESSION,
            cliOnly = true, desktop = "terminal"),
        CommandDef("save", "Export the current conversation (bare /save shows usage)", SlashCategories.SESSION,
            argsHint = "<json|md|html> [filename] [redact]"),
        CommandDef("retry", "Retry the last message (resend to agent)", SlashCategories.SESSION),
        CommandDef("prompt", "Compose your next prompt in \$EDITOR (markdown), then send it", SlashCategories.SESSION,
            cliOnly = true, argsHint = "[initial text]", aliases = listOf("compose")),
        CommandDef("undo", "Back up N user turns and re-prompt (default 1)", SlashCategories.SESSION,
            argsHint = "[N]"),
        CommandDef("title", "Set a title for the current session", SlashCategories.SESSION, argsHint = "[name]"),
        CommandDef("handoff", "Hand off this session to a messaging platform (Telegram, Discord, etc.)", SlashCategories.SESSION,
            argsHint = "<platform>", cliOnly = true, argumentMode = "options"),
        CommandDef("branch", "Branch the current session (new thread on Discord/Telegram/Slack/Matrix; --here stays here)",
            SlashCategories.SESSION, aliases = listOf("fork"), argsHint = "[--here] [name]"),
        CommandDef("worktree", "Show, list, create, or prune isolated git worktrees", SlashCategories.SESSION,
            cliOnly = true, argsHint = "[new [name]|list|prune [--dry-run]]",
            subcommands = listOf("new", "list", "prune")),
        CommandDef("compress", "Compress conversation context (add 'here [N]' to keep recent N turns; --preview shows what would happen)", SlashCategories.SESSION,
            aliases = listOf("compact"), argsHint = "[here [N] | focus topic | --preview|--dry-run]"),
        CommandDef("rollback", "List or restore filesystem checkpoints (restores keep your hand-edits; --all overrides)", SlashCategories.SESSION,
            argsHint = "[number] [--all]"),
        CommandDef("snapshot", "Create or restore state snapshots of Hermes config/state", SlashCategories.SESSION,
            cliOnly = true, aliases = listOf("snap"), argsHint = "[create|restore <id>|prune]",
            desktop = "terminal"),
        CommandDef("export", "Export a profile (config, skills, theme) to a shareable archive", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "[profile] [-o output.tar.gz]"),
        CommandDef("import", "Import a shared profile archive as a new profile", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "<archive.tar.gz> [--name <name>]"),
        CommandDef("stop", "Kill all running background processes", SlashCategories.SESSION,
            busyPolicy = SlashBusyPolicy.INTERRUPT_THEN_DISPATCH, busyHandler = "stop"),
        CommandDef("pause", "Pause new work globally (emergency stop); '/pause off' resumes", SlashCategories.SESSION,
            gatewayOnly = true, argsHint = "[reason | off]", busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("approve", "Approve a pending dangerous command", SlashCategories.SESSION,
            gatewayOnly = true, argsHint = "[session|always]", busyPolicy = SlashBusyPolicy.DISPATCH,
            desktop = "messaging"),
        CommandDef("deny", "Deny a pending dangerous command (optionally with a reason)", SlashCategories.SESSION,
            gatewayOnly = true, argsHint = "[all] [reason]", busyPolicy = SlashBusyPolicy.DISPATCH,
            desktop = "messaging"),
        CommandDef("bg", "Run a prompt in a separate background session", SlashCategories.SESSION,
            argsHint = "<prompt>", busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("btw", "Ask a side question about the current conversation without interrupting it", SlashCategories.SESSION,
            argsHint = "<question>", busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("agents", "Show active agents and running tasks", SlashCategories.SESSION,
            aliases = listOf("tasks"), busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("journey", "Open the learning journey timeline",
            SlashCategories.SESSION, aliases = listOf("learning", "memory-graph"), cliOnly = true,
            argsHint = "[list|delete <id>|edit <id>]", subcommands = listOf("list", "delete", "edit")),
        CommandDef("queue", "Queue a prompt for the next turn, or list/edit/rm/move/clear queued prompts", SlashCategories.SESSION,
            aliases = listOf("q"), argsHint = "[<prompt>|list|edit N <prompt>|rm N|move A B|clear]",
            subcommands = listOf("list", "edit", "rm", "move", "clear", "add"),
            busyPolicy = SlashBusyPolicy.DISPATCH, busyHandler = "queue"),
        CommandDef("steer", "Inject a message after the next tool call without interrupting", SlashCategories.SESSION,
            aliases = listOf("s"), argsHint = "<prompt>", busyPolicy = SlashBusyPolicy.DISPATCH, busyHandler = "steer"),
        CommandDef("goal", "Set a standing goal Hermes works on across turns until achieved", SlashCategories.SESSION,
            argsHint = "[text | -- <text> | draft <text> | show | gate add <cmd> | pause | resume | clear | status | wait <pid> | unwait]",
            argumentMode = "mixed", busyPolicy = SlashBusyPolicy.DISPATCH, busyHandler = "goal"),
        CommandDef("heartbeat", "Set a recurring prompt that re-enters this session when idle", SlashCategories.SESSION,
            aliases = listOf("hb"), argsHint = "[every <interval> <prompt> | status | pause | resume | clear]",
            subcommands = listOf("status", "pause", "resume", "clear"),
            busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("refine", "Review this conversation now and save lessons to memory/skills", SlashCategories.SESSION,
            argsHint = "[focus instructions]"),
        CommandDef("review", "Spawn an independent subagent to review the work just discussed (PR, code, docs)", SlashCategories.SESSION,
            argsHint = "[review instructions]"),
        CommandDef("loop", "Re-run a prompt on a recurring interval in this session", SlashCategories.SESSION,
            aliases = listOf("proactive"),
            argsHint = "[interval] <prompt> [--times N] [--until <condition>] | status | pause | resume | stop",
            argumentMode = "mixed", busyPolicy = SlashBusyPolicy.DISPATCH, busyHandler = "loop"),
        CommandDef("plan", "Write a markdown implementation plan to .hermes/plans/ without executing anything", SlashCategories.SESSION,
            argsHint = "[task]"),
        CommandDef("initiate-setup", "Run the first-run setup: learn about you and set Hermes up around you", SlashCategories.SESSION,
            aliases = listOf("initiate_setup")),
        CommandDef("moa", "Run one prompt through the default Mixture of Agents preset, then restore your model", SlashCategories.SESSION,
            argsHint = "<prompt>", busyPolicy = SlashBusyPolicy.REJECT, busyHandler = "moa"),
        CommandDef("subgoal", "Add or manage extra criteria on the active goal", SlashCategories.SESSION,
            argsHint = "[text | remove N | clear]", busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("status", "Show session, model, token, and context info", SlashCategories.SESSION,
            busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("egress", "Show Docker egress proxy status", SlashCategories.SESSION,
            argsHint = "[status]", subcommands = listOf("status"), busyPolicy = SlashBusyPolicy.DISPATCH,
            busyHandler = "egress", execute = "egress"),
        CommandDef("context", "Show detailed context window view with usage gauge, category breakdown, compression stats, and throughput", SlashCategories.SESSION,
            aliases = listOf("ctx"), argsHint = "[all]", subcommands = listOf("all"), busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("whoami", "Show your slash command access (admin / user)", SlashCategories.INFO),
        CommandDef("profile", "Show active profile name and home directory", SlashCategories.INFO,
            busyPolicy = SlashBusyPolicy.DISPATCH, execute = "profile"),
        CommandDef("sethome", "Set this chat as the home channel", SlashCategories.SESSION,
            gatewayOnly = true, aliases = listOf("set-home"), desktop = "terminal"),
        CommandDef("resume", "Resume a previously-named session", SlashCategories.SESSION,
            argsHint = "[name]", argumentMode = "mixed"),
        CommandDef("sessions", "Browse and resume previous sessions", SlashCategories.SESSION),

        // ---- Configuration ----
        CommandDef("config", "Show current configuration", SlashCategories.CONFIGURATION,
            cliOnly = true, desktop = "terminal"),
        CommandDef("model", "Switch model (session-scoped; --global to persist)", SlashCategories.CONFIGURATION,
            argsHint = "[model] [--provider name] [--reasoning level] [--global|--session] [--refresh]",
            busyPolicy = SlashBusyPolicy.REJECT, busyHandler = "model", desktop = "hidden"),
        CommandDef("codex-runtime", "Toggle codex app-server runtime for OpenAI/Codex models",
            SlashCategories.CONFIGURATION, aliases = listOf("codex_runtime"), argsHint = "[auto|codex_app_server]",
            busyPolicy = SlashBusyPolicy.REJECT, busyHandler = "codex-runtime"),
        CommandDef("personality", "Set a predefined personality", SlashCategories.CONFIGURATION,
            argsHint = "[name]", argumentMode = "options"),
        CommandDef("statusbar", "Toggle the context/model status bar", SlashCategories.CONFIGURATION,
            cliOnly = true, aliases = listOf("sb"), desktop = "terminal"),
        CommandDef("battery", "Toggle a color-coded battery indicator in the status bar",
            SlashCategories.CONFIGURATION, cliOnly = true, argsHint = "[on|off|status]",
            subcommands = listOf("on", "off", "status")),
        CommandDef("timestamps", "Toggle [HH:MM] timestamps on messages and /history", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "[on|off|status]",
            subcommands = listOf("on", "off", "status"), aliases = listOf("ts")),
        CommandDef("diff", "Show git changes in the working directory", SlashCategories.INFO,
            argsHint = "[staged|all|session] [--stat] [path...]",
            subcommands = listOf("staged", "all", "session")),
        CommandDef("verbose", "Cycle tool progress display: off -> new -> all -> verbose",
            SlashCategories.CONFIGURATION, cliOnly = true, gatewayConfigGate = "display.tool_progress_command",
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "terminal"),
        CommandDef("focus", "Toggle focus view — show only your prompt and the final response",
            SlashCategories.CONFIGURATION, cliOnly = true, argsHint = "[on|off|status]",
            subcommands = listOf("on", "off", "status")),
        CommandDef("footer", "Toggle gateway runtime-metadata footer on final replies",
            SlashCategories.CONFIGURATION, argsHint = "[on|off|status]", subcommands = listOf("on", "off", "status"),
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "terminal"),
        CommandDef("yolo", "Toggle YOLO mode (skip all dangerous command approvals)",
            SlashCategories.CONFIGURATION, busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("approvals", "Show or set the persistent dangerous-command approval mode",
            SlashCategories.CONFIGURATION, argsHint = "[manual|smart|off]",
            subcommands = listOf("manual", "smart", "off")),
        CommandDef("reasoning", "Manage reasoning effort and display", SlashCategories.CONFIGURATION,
            argsHint = "[level|show|hide|full|clamp] [--global]",
            subcommands = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "show", "hide", "on", "off", "full", "clamp", "--global")),
        CommandDef("fast", "Fast mode — OpenAI Priority Processing / Anthropic Fast Mode (normal/fast/auto/cold)", SlashCategories.CONFIGURATION,
            argsHint = "[normal|fast|auto|cold|status] [--global]",
            subcommands = listOf("normal", "fast", "auto", "cold", "status", "on", "off", "--global"),
            desktop = "advanced"),
        CommandDef("skin", "Show or change the display skin/theme", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "[name]", argumentMode = "options"),
        CommandDef("indicator", "Pick the TUI busy-indicator style", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "[ascii|emoji|kaomoji|unicode]",
            subcommands = listOf("ascii", "emoji", "kaomoji", "unicode"), desktop = "terminal"),
        CommandDef("voice", "Toggle voice mode", SlashCategories.CONFIGURATION,
            argsHint = "[on|off|tts|status]", subcommands = listOf("on", "off", "tts", "status"),
            desktop = "composer-voice"),
        CommandDef("wake", "Toggle the 'Hey Hermes' wake word listener", SlashCategories.CONFIGURATION,
            cliOnly = true, argsHint = "[on|off|status]", subcommands = listOf("on", "off", "status")),
        CommandDef("busy", "Control how messages behave while Hermes is working", SlashCategories.CONFIGURATION,
            argsHint = "[queue|steer|interrupt|status]",
            subcommands = listOf("queue", "steer", "interrupt", "status"),
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "terminal"),

        // ---- Tools & Skills ----
        CommandDef("tools", "Manage tools: /tools [list|disable|enable] [name...]", SlashCategories.TOOLS_SKILLS,
            argsHint = "[list|disable|enable] [name...]", cliOnly = true, argumentMode = "options"),
        CommandDef("toolsets", "List available toolsets", SlashCategories.TOOLS_SKILLS,
            cliOnly = true, desktop = "terminal"),
        CommandDef("skills", "Search, install, inspect, or manage skills",
            SlashCategories.TOOLS_SKILLS, cliOnly = true,
            gatewayConfigGate = "skills.write_approval",
            subcommands = listOf("search", "browse", "inspect", "install", "audit",
                "pending", "approve", "reject", "diff", "approval"),
            desktopSubcommands = listOf("pending", "approve", "reject", "diff", "approval")),
        CommandDef("memory", "Review pending memory writes / toggle the approval gate",
            SlashCategories.TOOLS_SKILLS, argsHint = "[pending|approve|reject|approval] [id|on|off]",
            subcommands = listOf("pending", "approve", "reject", "approval")),
        CommandDef("bundles", "List skill bundles (aliases /<name> for multiple skills)",
            SlashCategories.TOOLS_SKILLS, execute = "bundles"),
        CommandDef("pet", "Toggle or adopt a petdex mascot (/pet, /pet list, /pet <slug>)", SlashCategories.TOOLS_SKILLS,
            cliOnly = true, argsHint = "[toggle|list|scale <n>|<slug>]", subcommands = listOf("toggle", "list", "scale", "off")),
        CommandDef("hatch", "Generate a new petdex pet from a description",
            SlashCategories.TOOLS_SKILLS, cliOnly = true, aliases = listOf("generate-pet"), argsHint = "[description]"),
        CommandDef("learn", "Learn a reusable skill from anything you describe (dirs, URLs, this chat, notes)",
            SlashCategories.TOOLS_SKILLS, argsHint = "<what to learn from>"),
        CommandDef("init", "Generate or update AGENTS.md project instructions from a repo scan",
            SlashCategories.TOOLS_SKILLS, argsHint = "[notes]"),
        CommandDef("cron", "Manage scheduled tasks", SlashCategories.TOOLS_SKILLS,
            cliOnly = true, argsHint = "[subcommand]",
            subcommands = listOf("list", "add", "create", "edit", "pause", "resume", "run", "remove"),
            desktop = "terminal"),
        CommandDef("suggestions", "Review suggested automations (accept/dismiss)",
            SlashCategories.TOOLS_SKILLS, aliases = listOf("suggest"), argsHint = "[accept|dismiss N | catalog]",
            subcommands = listOf("accept", "dismiss", "catalog", "clear")),
        CommandDef("blueprint", "Set up an automation from a blueprint template",
            SlashCategories.TOOLS_SKILLS, aliases = listOf("bp"), argsHint = "[name] [slot=value ...]"),
        CommandDef("curator", "Background skill maintenance (status, run, pin, archive, list-archived)",
            SlashCategories.TOOLS_SKILLS, argsHint = "[subcommand]",
            subcommands = listOf("status", "run", "pause", "resume", "pin", "unpin", "restore", "list-archived"),
            desktop = "advanced"),
        CommandDef("kanban", "Multi-profile collaboration board (tasks, links, comments)",
            SlashCategories.TOOLS_SKILLS, argsHint = "[subcommand]",
            subcommands = listOf("init", "boards", "create", "list", "ls", "show", "assign",
                "reclaim", "reassign", "diagnostics", "diag", "link", "unlink",
                "claim", "comment", "complete", "edit", "block", "unblock",
                "archive", "tail", "dispatch", "stats", "notify-subscribe",
                "notify-list", "notify-unsubscribe", "log", "runs",
                "heartbeat", "assignees", "context", "specify", "gc"),
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "advanced"),
        CommandDef("reload", "Reload .env variables into the running session", SlashCategories.TOOLS_SKILLS,
            cliOnly = true, desktop = "terminal"),
        CommandDef("reload-mcp", "Reload MCP servers from config", SlashCategories.TOOLS_SKILLS,
            aliases = listOf("reload_mcp"), desktop = "advanced"),
        CommandDef("reload-skills", "Re-scan ~/.hermes/skills/ for newly installed or removed skills",
            SlashCategories.TOOLS_SKILLS, aliases = listOf("reload_skills"), desktop = "advanced"),
        CommandDef("browser", "Connect browser tools to your live Chromium-family browser via CDP, or switch to Browser Use mode", SlashCategories.TOOLS_SKILLS,
            cliOnly = true, argsHint = "[connect|disconnect|status|use]",
            subcommands = listOf("connect", "disconnect", "status", "use")),
        CommandDef("plugins", "List installed plugins and their status",
            SlashCategories.TOOLS_SKILLS, cliOnly = true, desktop = "terminal"),

        // ---- Info ----
        CommandDef("commands", "Browse all commands and skills (paginated)", SlashCategories.INFO,
            gatewayOnly = true, argsHint = "[page]", busyPolicy = SlashBusyPolicy.DISPATCH,
            execute = "gateway_commands"),
        CommandDef("help", "Show available commands (/help skills lists skill commands, /help <text> filters)", SlashCategories.INFO, busyPolicy = SlashBusyPolicy.DISPATCH,
            execute = "gateway_help", argsHint = "[skills|<filter>]"),
        CommandDef("palette", "Open the fuzzy command palette (also Ctrl+P)", SlashCategories.INFO,
            cliOnly = true, busyPolicy = SlashBusyPolicy.DISPATCH),
        CommandDef("restart", "Gracefully restart the gateway after draining active runs", SlashCategories.SESSION,
            gatewayOnly = true, busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "terminal"),
        CommandDef("usage", "Show token usage and rate limits; `reset` redeems a banked Codex limit reset", SlashCategories.INFO,
            argsHint = "[reset [--force]]"),
        CommandDef("subscription", "View your Nous plan and change it in the browser", SlashCategories.INFO,
            cliOnly = true, aliases = listOf("upgrade")),
        CommandDef("login", "Sign in with a Nous account (keeps your connectors)", SlashCategories.INFO,
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "settings"),
        CommandDef("topup", "Show your Nous balance and manage billing on the portal", SlashCategories.INFO),
        CommandDef("insights", "Show usage insights and analytics", SlashCategories.INFO,
            argsHint = "[days]", desktop = "advanced"),
        CommandDef("platforms", "Show gateway/messaging platform status", SlashCategories.INFO,
            cliOnly = true, aliases = listOf("gateway"), desktop = "terminal"),
        CommandDef("platform", "Pause, resume, or list a failing gateway platform", SlashCategories.INFO,
            gatewayOnly = true, argsHint = "<pause|resume|list> [name]"),
        CommandDef("copy", "Copy the last assistant response to clipboard", SlashCategories.INFO,
            cliOnly = true, argsHint = "[number]", desktop = "terminal"),
        CommandDef("paste", "Attach clipboard image from your clipboard", SlashCategories.INFO,
            cliOnly = true, desktop = "terminal"),
        CommandDef("image", "Attach a local image file for your next prompt", SlashCategories.INFO,
            cliOnly = true, argsHint = "<path>", desktop = "terminal"),
        CommandDef("update", "Update Hermes Agent to the latest version", SlashCategories.INFO,
            busyPolicy = SlashBusyPolicy.DISPATCH, desktop = "terminal"),
        CommandDef("version", "Show Hermes Agent version", SlashCategories.INFO, aliases = listOf("v"),
            busyPolicy = SlashBusyPolicy.DISPATCH, execute = "version"),
        CommandDef("debug", "Upload debug report (system info + logs) and get shareable links", SlashCategories.INFO,
            argsHint = "[nous|local]"),

        // ---- Exit ----
        CommandDef("quit", "Exit the CLI (use --delete to also remove session history)", SlashCategories.EXIT,
            cliOnly = true, aliases = listOf("exit"), argsHint = "[--delete]", desktop = "terminal")
    )

    /** Har naam + alias -> uska CommandDef (asal `_COMMAND_LOOKUP`). */
    private val lookup: Map<String, CommandDef> =
        REGISTRY.flatMap { cmd -> (listOf(cmd.name) + cmd.aliases).map { it to cmd } }.toMap()

    /**
     * Naam ya alias (slash ke saath ya bina) se command dhoondho.
     * Asal `resolve_command()` — case-insensitive.
     */
    fun resolveCommand(name: String?): CommandDef? {
        if (name.isNullOrBlank()) return null
        return lookup[name.trim().lowercase().removePrefix("/")]
    }

    /** "/cmd" -> uske subcommands (asal `SUBCOMMANDS`; args_hint me `a|b` bhi). */
    val subcommands: Map<String, List<String>> by lazy {
        val map = mutableMapOf<String, List<String>>()
        for (cmd in REGISTRY) {
            if (cmd.subcommands.isNotEmpty()) {
                map["/${cmd.name}"] = cmd.subcommands
            } else if (cmd.argsHint.isNotBlank()) {
                val pipe = Regex("[a-z]+(?:\\|[a-z]+)+").find(cmd.argsHint)
                if (pipe != null) map["/${cmd.name}"] = pipe.value.split("|")
            }
        }
        map
    }

    /** Gateway se chalne wale commands (asal `GATEWAY_KNOWN_COMMANDS`). */
    val gatewayKnownCommands: Set<String> by lazy {
        REGISTRY.filter { !it.cliOnly || it.gatewayConfigGate != null }
            .flatMap { listOf(it.name) + it.aliases }.toSet()
    }

    fun isGatewayKnownCommand(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.trim().lowercase().removePrefix("/") in gatewayKnownCommands
    }

    /** Beech me chalane wale commands (asal `ACTIVE_SESSION_BYPASS_COMMANDS`). */
    val activeSessionBypassCommands: Set<String> by lazy {
        REGISTRY.filter { it.busyPolicy != SlashBusyPolicy.REJECT }.map { it.name }.toSet()
    }

    /** Kya yeh command agent busy ho tab bhi chalega (asal `should_bypass_active_session`). */
    fun shouldBypassActiveSession(name: String?): Boolean = resolveCommand(name) != null

    /** Kya yeh command pehle turn rok kar chalega (asal `is_interrupt_then_dispatch`). */
    fun isInterruptThenDispatch(name: String?): Boolean {
        val cmd = resolveCommand(name) ?: return false
        return cmd.busyPolicy == SlashBusyPolicy.INTERRUPT_THEN_DISPATCH
    }

    /**
     * Composer mode — asal `infer_argument_mode`: subcommands + prose
     * hint ho to "mixed", sirf subcommands ho to "options", sirf hint
     * ho to "text", kuch na ho to null.
     */
    fun inferArgumentMode(cmd: CommandDef): String? {
        if (cmd.argumentMode in setOf("options", "text", "mixed")) return cmd.argumentMode
        val hint = cmd.argsHint.trim()
        if (cmd.subcommands.isNotEmpty()) {
            val prose = hint.isNotEmpty() && PROSE_HINTS.any { hint.lowercase().contains(it) }
            return if (prose) "mixed" else "options"
        }
        return if (hint.isNotEmpty()) "text" else null
    }

    private val PROSE_HINTS: List<String> =
        listOf("<prompt>", "[text", "instructions", "[interval]", "<what")

    /**
     * Category-wise `{category: {"/command": description}}` — asal
     * `build_commands_by_category()` (gateway_only chhupte hain).
     */
    fun commandsByCategory(): Map<String, Map<String, String>> {
        val grouped = linkedMapOf<String, MutableMap<String, String>>()
        for (cmd in REGISTRY) {
            if (cmd.gatewayOnly) continue
            val entries = grouped.getOrPut(cmd.category) { linkedMapOf() }
            entries["/${cmd.name}"] = describeWithUsage(cmd)
            for (alias in cmd.aliases) {
                entries["/$alias"] = "${cmd.description} (alias of /${cmd.name})"
            }
        }
        return grouped
    }

    /** Flat `{"/command": description}` — asal `build_commands()`. */
    fun commandsFlat(): Map<String, String> {
        val flat = linkedMapOf<String, String>()
        for (entries in commandsByCategory().values) flat.putAll(entries)
        return flat
    }

    /** Usage hint ke saath description — asal `_build_description`. */
    fun describeWithUsage(cmd: CommandDef): String =
        if (cmd.argsHint.isBlank()) cmd.description
        else "${cmd.description} (/${cmd.name} ${cmd.argsHint})"

    /**
     * Gateway help lines — asal `gateway_help_lines()`. `allowed`
     * (canonical names) de do to sirf wahi dikhenge.
     */
    fun gatewayHelpLines(allowed: Set<String>? = null, configGatedOpen: Set<String> = emptySet()): List<String> {
        val lines = mutableListOf<String>()
        for (cmd in REGISTRY) {
            val available = !cmd.cliOnly || cmd.gatewayConfigGate == null ||
                cmd.name in configGatedOpen
            if (!available) continue
            if (allowed != null && cmd.name !in allowed) continue
            val args = if (cmd.argsHint.isNotBlank()) " ${cmd.argsHint}" else ""
            val aliasNote = cmd.aliases
                .filterNot { it.replace("-", "_") == cmd.name.replace("-", "_") && it != cmd.name }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ", " (aliases: ", ")") { "/$it" } ?: ""
            lines.add("`/${cmd.name}$args` -- ${cmd.description}$aliasNote")
        }
        return lines
    }

    /**
     * `/help` ke Session sub-groups — asal `HELP_SESSION_SUBGROUPS`
     * (bada "Session" category help me 2 hisson me dikhta hai).
     */
    val helpSessionSubgroups: Map<String, List<String>> = mapOf(
        "Context" to listOf("compress", "compact", "context", "ctx", "status"),
        "Background & Automation" to listOf(
            "bg", "btw", "agents", "tasks", "queue", "q", "steer", "s", "goal", "subgoal",
            "heartbeat", "hb", "refine", "loop", "proactive", "moa", "journey", "learning", "memory-graph"
        )
    )
}
