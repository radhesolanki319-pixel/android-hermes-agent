package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

// Discord slash commands + interactions — asal adapter ke
// `_NATIVE_SLASH_COMMAND_SPECS` / `_register_slash_commands` /
// `_safe_sync_slash_commands` / `_build_slash_event` / prompt views
// (`send_clarify`, `send_slash_confirm`, `send_model_picker`,
// `send_choice_picker`, `send_update_prompt`) ka Android roop.
//
// Commands REST se sync hote hain (discord.py `tree.sync` ki jagah);
// interactions Gateway `INTERACTION_CREATE` dispatch se aate hain aur
// `POST /interactions/{id}/{token}/callback` se jawab pate hain.

/** Native slash command spec — asal `_NATIVE_SLASH_COMMAND_SPECS` ka ek row. */
data class DiscordSlashSpec(
    val name: String,
    val description: String,
    val args: List<DiscordSlashArg> = emptyList(),
    /** Command text template — `{arg}` placeholders; null = alag handler (thread). */
    val template: String? = null,
    val followup: String? = null
)

data class DiscordSlashArg(
    val name: String,
    /** 3 = string, 4 = integer. */
    val type: Int = 3,
    val required: Boolean = false,
    val description: String = "",
    val choices: List<DiscordCommandChoice> = emptyList()
)

/**
 * Asal `_NATIVE_SLASH_COMMAND_SPECS` — 28 native commands. Description
 * English me hai (asal `_t_discord` locale catalog Android par abhi
 * nahi hai; i18n keys `description` field ke naam se milte hain).
 */
val DISCORD_NATIVE_SLASH_SPECS: List<DiscordSlashSpec> = listOf(
    DiscordSlashSpec("new", "Start a new conversation", template = "/reset", followup = "New conversation started."),
    DiscordSlashSpec("reset", "Reset the current conversation", template = "/reset", followup = "Conversation reset."),
    DiscordSlashSpec("model", "Switch the model", listOf(DiscordSlashArg("name", 3, false, "Model name")), "/model {name}"),
    DiscordSlashSpec(
        "reasoning", "Set reasoning effort",
        listOf(DiscordSlashArg("effort", 3, false, "Reasoning effort", listOf(
            DiscordCommandChoice("none", "none"), DiscordCommandChoice("minimal", "minimal"),
            DiscordCommandChoice("low", "low"), DiscordCommandChoice("medium", "medium"),
            DiscordCommandChoice("high", "high"), DiscordCommandChoice("xhigh", "xhigh"),
            DiscordCommandChoice("max", "max"), DiscordCommandChoice("ultra", "ultra"),
            DiscordCommandChoice("reset", "reset"), DiscordCommandChoice("show", "show"),
            DiscordCommandChoice("hide", "hide")
        ))), "/reasoning {effort}"
    ),
    DiscordSlashSpec("personality", "Switch personality", listOf(DiscordSlashArg("name", 3, false, "Personality name")), "/personality {name}"),
    DiscordSlashSpec("retry", "Retry the last turn", template = "/retry", followup = "Retrying."),
    DiscordSlashSpec("undo", "Undo the last turn", template = "/undo"),
    DiscordSlashSpec("status", "Show agent status", template = "/status", followup = "Status requested."),
    DiscordSlashSpec("sethome", "Set this channel as home", template = "/sethome"),
    DiscordSlashSpec("stop", "Stop the current turn", template = "/stop", followup = "Stopped."),
    DiscordSlashSpec("steer", "Steer the running turn", listOf(DiscordSlashArg("prompt", 3, true, "Steering prompt")), "/steer {prompt}"),
    DiscordSlashSpec("plan", "Plan a task", listOf(DiscordSlashArg("task", 3, false, "Task to plan")), "/plan {task}"),
    DiscordSlashSpec("compress", "Compress conversation context", template = "/compress"),
    DiscordSlashSpec("title", "Rename this thread", listOf(DiscordSlashArg("name", 3, false, "New title")), "/title {name}"),
    DiscordSlashSpec("resume", "Resume a session", listOf(DiscordSlashArg("name", 3, false, "Session name")), "/resume {name}"),
    DiscordSlashSpec("usage", "Show usage", template = "/usage"),
    DiscordSlashSpec("help", "Show help", template = "/help"),
    DiscordSlashSpec("insights", "Show insights", listOf(DiscordSlashArg("days", 4, false, "Days to look back")), "/insights {days}"),
    DiscordSlashSpec("reload-mcp", "Reload MCP servers", template = "/reload-mcp"),
    DiscordSlashSpec("reload-skills", "Reload skills", template = "/reload-skills"),
    DiscordSlashSpec(
        "voice", "Voice channel controls",
        listOf(DiscordSlashArg("mode", 3, false, "Voice mode", listOf(
            DiscordCommandChoice("join", "join"), DiscordCommandChoice("channel", "channel"),
            DiscordCommandChoice("leave", "leave"), DiscordCommandChoice("on", "on"),
            DiscordCommandChoice("tts", "tts"), DiscordCommandChoice("off", "off"),
            DiscordCommandChoice("status", "status")
        ))), "/voice {mode}"
    ),
    DiscordSlashSpec("update", "Update Hermes", template = "/update", followup = "Update requested."),
    DiscordSlashSpec("restart", "Restart Hermes", template = "/restart", followup = "Restart requested."),
    DiscordSlashSpec("approve", "Approve a pending action", listOf(DiscordSlashArg("scope", 3, false, "Approval scope")), "/approve {scope}"),
    DiscordSlashSpec("deny", "Deny a pending action", listOf(DiscordSlashArg("scope", 3, false, "Approval scope")), "/deny {scope}"),
    DiscordSlashSpec("thread", "Create a thread", template = null),
    DiscordSlashSpec("queue", "Queue a prompt", listOf(DiscordSlashArg("prompt", 3, true, "Prompt to queue")), "/queue {prompt}", "Queued."),
    DiscordSlashSpec("bg", "Run a prompt in the background", listOf(DiscordSlashArg("prompt", 3, true, "Prompt to run")), "/bg {prompt}", "Started in background."),
    DiscordSlashSpec("btw", "Ask a quick question", listOf(DiscordSlashArg("question", 3, true, "Question")), "/btw {question}", "Answering.")
)

/** Spec se Discord application command payload banao. */
fun discordSlashSpecToApiCommand(spec: DiscordSlashSpec): DiscordApplicationCommand {
    val options = spec.args.map { arg ->
        DiscordCommandOption(
            name = arg.name,
            description = arg.description.take(DISCORD_APP_COMMAND_TEXT_LIMIT).ifBlank { arg.name },
            type = arg.type,
            required = arg.required,
            choices = arg.choices.map { DiscordCommandChoice(it.name.take(DISCORD_APP_COMMAND_TEXT_LIMIT), it.value) }
        )
    }
    return DiscordApplicationCommand(
        name = spec.name,
        description = spec.description.take(DISCORD_APP_COMMAND_TEXT_LIMIT),
        options = options,
        type = 1
    )
}

/** Command payload ko canonical JSON me badlo — fingerprint/compare ke liye. */
fun discordCanonicalCommandPayload(command: DiscordApplicationCommand): JsonObject =
    buildJsonObject {
        put("name", command.name)
        put("description", command.description)
        put("type", command.type)
        put("options", JsonArray(command.options.map { opt ->
            buildJsonObject {
                put("name", opt.name)
                put("description", opt.description)
                put("type", opt.type)
                put("required", opt.required)
                if (opt.choices.isNotEmpty()) {
                    put("choices", JsonArray(opt.choices.map { choice ->
                        buildJsonObject {
                            put("name", choice.name)
                            put("value", choice.value)
                        }
                    }))
                }
            }
        }))
    }

/** Asal `_desired_command_sync_fingerprint` — specs + language ka hash. */
fun discordCommandSyncFingerprint(specs: List<DiscordSlashSpec> = DISCORD_NATIVE_SLASH_SPECS): String {
    val canonical = specs.joinToString("\n") { spec ->
        DiscordJson.encodeToString(JsonObject.serializer(), discordCanonicalCommandPayload(discordSlashSpecToApiCommand(spec)))
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Slash sync ka natija — asal `_safe_sync_slash_commands` summary. */
data class DiscordCommandSyncSummary(
    val total: Int,
    val unchanged: Int,
    val updated: Int,
    val recreated: Int,
    val created: Int,
    val deleted: Int
)

/** Sync state file ka ek entry — asal command-sync state JSON. */
data class DiscordCommandSyncStateEntry(
    val fingerprint: String,
    val lastAttemptEpochSeconds: Long = 0,
    val lastSuccessEpochSeconds: Long = 0,
    val lastRateLimitEpochSeconds: Long = 0,
    val retryAfterSeconds: Double = 0.0
)

/**
 * Slash command sync — asal `_safe_sync_slash_commands` + post-connect
 * init. `safe`: existing se compare karke sirf badla hua sync karo
 * (4.5s mutation interval, 30s rate-limit cap); `bulk`: ek PUT;
 * `off`: kuch nahi. 100-command cap se zyada ho toh native pehle.
 */
class DiscordCommandSync(
    private val client: DiscordApiClient,
    private val stateDir: File?,
    private val specs: List<DiscordSlashSpec> = DISCORD_NATIVE_SLASH_SPECS
) {
    private fun stateFile(): File? = stateDir?.let { File(it, "discord_command_sync_state.json") }

    private fun readState(): MutableMap<String, DiscordCommandSyncStateEntry> {
        val file = stateFile() ?: return mutableMapOf()
        if (!file.isFile) return mutableMapOf()
        return try {
            val root = DiscordJson.parseToJsonElement(file.readText()) as? JsonObject ?: return mutableMapOf()
            val out = mutableMapOf<String, DiscordCommandSyncStateEntry>()
            for ((appId, entryEl) in root) {
                val entry = entryEl as? JsonObject ?: continue
                out[appId] = DiscordCommandSyncStateEntry(
                    fingerprint = entry["fingerprint"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    lastAttemptEpochSeconds = entry["last_attempt"]?.jsonPrimitive?.longOrNull ?: 0,
                    lastSuccessEpochSeconds = entry["last_success"]?.jsonPrimitive?.longOrNull ?: 0,
                    lastRateLimitEpochSeconds = entry["last_rate_limit"]?.jsonPrimitive?.longOrNull ?: 0,
                    retryAfterSeconds = entry["retry_after"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                )
            }
            out
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun writeState(state: Map<String, DiscordCommandSyncStateEntry>) {
        val file = stateFile() ?: return
        try {
            file.parentFile?.mkdirs()
            val root = buildJsonObject {
                for ((appId, entry) in state) {
                    put(appId, buildJsonObject {
                        put("fingerprint", entry.fingerprint)
                        put("last_attempt", entry.lastAttemptEpochSeconds)
                        put("last_success", entry.lastSuccessEpochSeconds)
                        put("last_rate_limit", entry.lastRateLimitEpochSeconds)
                        put("retry_after", entry.retryAfterSeconds)
                    })
                }
            }
            file.writeText(DiscordJson.encodeToString(JsonObject.serializer(), root))
        } catch (e: Exception) {
            Log.w(TAG, "Command sync state likhna fail: ${e.message}")
        }
    }

    /** Asal `_command_sync_skip_reason` — fingerprint same ho toh skip. */
    fun skipReason(appId: String, fingerprint: String): String? {
        val entry = readState()[appId] ?: return null
        if (entry.fingerprint == fingerprint && entry.lastSuccessEpochSeconds > 0) {
            return "commands unchanged (fingerprint match)"
        }
        if (entry.lastRateLimitEpochSeconds > 0 && entry.retryAfterSeconds > 0) {
            val waited = System.currentTimeMillis() / 1000 - entry.lastRateLimitEpochSeconds
            if (waited < entry.retryAfterSeconds) {
                return "rate-limited; retry after ${entry.retryAfterSeconds.toInt()}s"
            }
        }
        return null
    }

    private fun recordAttempt(appId: String, fingerprint: String) {
        val state = readState()
        val prev = state[appId]
        state[appId] = (prev ?: DiscordCommandSyncStateEntry(fingerprint)).copy(
            fingerprint = fingerprint,
            lastAttemptEpochSeconds = System.currentTimeMillis() / 1000
        )
        writeState(state)
    }

    private fun recordRateLimit(appId: String, fingerprint: String, retryAfter: Double) {
        val state = readState()
        val prev = state[appId]
        state[appId] = (prev ?: DiscordCommandSyncStateEntry(fingerprint)).copy(
            fingerprint = fingerprint,
            lastRateLimitEpochSeconds = System.currentTimeMillis() / 1000,
            retryAfterSeconds = retryAfter
        )
        writeState(state)
    }

    private fun recordSuccess(appId: String, fingerprint: String) {
        val state = readState()
        val prev = state[appId]
        state[appId] = (prev ?: DiscordCommandSyncStateEntry(fingerprint)).copy(
            fingerprint = fingerprint,
            lastSuccessEpochSeconds = System.currentTimeMillis() / 1000
        )
        writeState(state)
    }

    /**
     * Asal `_run_post_connect_initialization` ka sync hissa — policy ke
     * hisaab se sync karo. Native commands 100-cap se pehle aate hain.
     */
    suspend fun syncCommands(appId: String, policy: String): DiscordCommandSyncSummary? = withContext(Dispatchers.IO) {
        if (policy == "off") {
            Log.i(TAG, "Slash command sync skip (policy=off)")
            return@withContext null
        }
        val fingerprint = discordCommandSyncFingerprint(specs)
        val skip = skipReason(appId, fingerprint)
        if (skip != null) {
            Log.i(TAG, "Slash command sync skip: $skip")
            return@withContext null
        }
        recordAttempt(appId, fingerprint)
        val desired = specs.take(DISCORD_MAX_APP_COMMANDS).map { discordSlashSpecToApiCommand(it) }
        try {
            val summary = if (policy == "bulk") {
                bulkSync(appId, desired)
            } else {
                safeSync(appId, desired)
            }
            recordSuccess(appId, fingerprint)
            Log.i(
                TAG,
                "Slash commands sync: total=${summary.total} unchanged=${summary.unchanged} " +
                    "updated=${summary.updated} recreated=${summary.recreated} " +
                    "created=${summary.created} deleted=${summary.deleted}"
            )
            summary
        } catch (e: DiscordRateLimitSyncException) {
            recordRateLimit(appId, fingerprint, e.retryAfterSeconds)
            Log.w(TAG, "Slash sync rate-limited; ${e.retryAfterSeconds}s baad dobara")
            null
        }
    }

    private suspend fun listExistingCommands(appId: String): List<DiscordApplicationCommand> {
        val result = client.callJson("GET", "/applications/$appId/commands?with_localizations=false")
        val array = (result as? DiscordApiResult.OkArray)?.body ?: return emptyList()
        return array.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            runCatching { DiscordJson.decodeFromJsonElement(DiscordApplicationCommand.serializer(), obj) }.getOrNull()
        }
    }

    private fun commandsEqual(a: DiscordApplicationCommand, b: DiscordApplicationCommand): Boolean {
        val aJson = DiscordJson.encodeToString(JsonObject.serializer(), discordCanonicalCommandPayload(a))
        val bJson = DiscordJson.encodeToString(JsonObject.serializer(), discordCanonicalCommandPayload(b))
        return aJson == bJson
    }

    private suspend fun sleepBetweenMutations() {
        if (DISCORD_COMMAND_SYNC_MUTATION_INTERVAL_SECONDS > 0) {
            delay((DISCORD_COMMAND_SYNC_MUTATION_INTERVAL_SECONDS * 1000).toLong())
        }
    }

    private fun checkRateLimit(result: DiscordApiResult): Double? {
        val error = (result as? DiscordApiResult.Error)?.error ?: return null
        if (!error.isRateLimit) return null
        return error.retryAfterSeconds ?: DISCORD_COMMAND_SYNC_MAX_RATE_LIMIT_SLEEP_SECONDS
    }

    private suspend fun bulkSync(appId: String, desired: List<DiscordApplicationCommand>): DiscordCommandSyncSummary {
        val payload = buildJsonObject {
            put("commands", JsonArray(desired.map { discordCanonicalCommandPayload(it) }))
        }
        val result = client.callJson("PUT", "/applications/$appId/commands", payload)
        checkRateLimit(result)?.let { throw DiscordRateLimitSyncException(it) }
        if (result is DiscordApiResult.Error) throw Exception("bulk sync fail: ${result.error.message}")
        return DiscordCommandSyncSummary(desired.size, 0, 0, 0, desired.size, 0)
    }

    private suspend fun safeSync(appId: String, desired: List<DiscordApplicationCommand>): DiscordCommandSyncSummary {
        val existing = listExistingCommands(appId)
        val existingByName = existing.associateBy { it.name }
        val desiredByName = desired.associateBy { it.name }
        var unchanged = 0
        var updated = 0
        var created = 0
        var deleted = 0
        for (command in desired) {
            val old = existingByName[command.name]
            if (old == null) {
                val result = client.callJson(
                    "POST", "/applications/$appId/commands",
                    discordCanonicalCommandPayload(command)
                )
                checkRateLimit(result)?.let { throw DiscordRateLimitSyncException(it) }
                if (result is DiscordApiResult.Error) throw Exception("create ${command.name} fail: ${result.error.message}")
                created++
                sleepBetweenMutations()
            } else if (!commandsEqual(old, command)) {
                val commandId = old.id ?: continue
                val result = client.callJson(
                    "PATCH", "/applications/$appId/commands/$commandId",
                    discordCanonicalCommandPayload(command)
                )
                checkRateLimit(result)?.let { throw DiscordRateLimitSyncException(it) }
                if (result is DiscordApiResult.Error) throw Exception("update ${command.name} fail: ${result.error.message}")
                updated++
                sleepBetweenMutations()
            } else {
                unchanged++
            }
        }
        for (old in existing) {
            if (old.name !in desiredByName) {
                val commandId = old.id ?: continue
                val result = client.callJson("DELETE", "/applications/$appId/commands/$commandId")
                checkRateLimit(result)?.let { throw DiscordRateLimitSyncException(it) }
                deleted++
                sleepBetweenMutations()
            }
        }
        return DiscordCommandSyncSummary(desired.size, unchanged, updated, 0, created, deleted)
    }

    companion object {
        private const val TAG = "DiscordCommandSync"
    }
}

class DiscordRateLimitSyncException(val retryAfterSeconds: Double) : Exception("Discord rate limit: retry after $retryAfterSeconds s")

// -- Interaction responses --------------------------------------------------

/** Interaction callback types — asal discord.py `InteractionResponse`. */
object DiscordInteractionCallbackType {
    const val PONG = 1
    const val CHANNEL_MESSAGE_WITH_SOURCE = 4
    const val DEFERRED_CHANNEL_MESSAGE_WITH_SOURCE = 5
    const val DEFERRED_UPDATE_MESSAGE = 6
    const val UPDATE_MESSAGE = 7
    const val APPLICATION_COMMAND_AUTOCOMPLETE_RESULT = 8
    const val MODAL = 9
}

/** Interaction ko jawab do — `POST /interactions/{id}/{token}/callback`. */
suspend fun discordRespondToInteraction(
    client: DiscordApiClient,
    interactionId: String,
    interactionToken: String,
    type: Int,
    data: JsonObject? = null
): Boolean {
    val payload = buildJsonObject {
        put("type", type)
        if (data != null) put("data", data)
    }
    val result = client.callJson("POST", "/interactions/$interactionId/$interactionToken/callback", payload)
    if (result is DiscordApiResult.Error) {
        if (result.error.isUnknownInteraction) {
            Log.w(TAG, "Interaction expire ho gaya (10062)")
            return false
        }
        Log.w(TAG, "Interaction response fail: ${client.redact(result.error.message)}")
        return false
    }
    return true
}

/** Deferred response (type 5) — sochne ka waqt lo, baad me followup. */
suspend fun discordDeferInteraction(
    client: DiscordApiClient,
    interactionId: String,
    interactionToken: String,
    ephemeral: Boolean = false
): Boolean {
    val data = if (ephemeral) buildJsonObject { put("flags", 64) } else null
    return discordRespondToInteraction(
        client, interactionId, interactionToken,
        DiscordInteractionCallbackType.DEFERRED_CHANNEL_MESSAGE_WITH_SOURCE, data
    )
}

/** Followup message — deferred interaction ke baad (`POST /webhooks/{app}/{token}`). */
suspend fun discordInteractionFollowup(
    client: DiscordApiClient,
    applicationId: String,
    interactionToken: String,
    content: String,
    ephemeral: Boolean = false
): Boolean {
    val payload = buildJsonObject {
        put("content", content)
        if (ephemeral) put("flags", 64)
    }
    val result = client.callJson("POST", "/webhooks/$applicationId/$interactionToken", payload)
    return result !is DiscordApiResult.Error
}

/** Asal `_build_slash_event` — interaction se MessageEvent. */
fun buildDiscordSlashEvent(
    interaction: DiscordInteraction,
    text: String,
    channel: DiscordChannel?,
    parentChannel: DiscordChannel?,
    guildName: String?,
    renames: SemanticThreadRenames,
    roleAuthorized: Boolean = false
): DiscordInboundEvent {
    val user = interaction.actor ?: DiscordUser(id = "", username = "")
    val isDm = interaction.guildId == null
    val chatId = interaction.channelId ?: channel?.id ?: ""
    val chatName = when {
        isDm -> user.effectiveDisplayName
        channel?.isThread == true -> formatDiscordThreadChatName(channel, parentChannel, guildName, renames)
        else -> {
            val name = channel?.name ?: chatId
            if (guildName != null) "$guildName / #$name" else name
        }
    }
    val source = DiscordSource(
        chatId = chatId,
        chatName = chatName,
        chatType = if (isDm) "dm" else if (channel?.isThread == true) "thread" else "group",
        userId = user.id,
        userName = user.effectiveDisplayName,
        threadId = if (channel?.isThread == true) chatId else null,
        messageId = interaction.id,
        isBot = user.bot,
        guildId = interaction.guildId,
        parentChatId = parentChannel?.id,
        chatTopic = channel?.topic,
        roleAuthorized = roleAuthorized
    )
    return DiscordInboundEvent(
        text = text,
        type = DiscordInboundType.COMMAND,
        source = source,
        messageId = interaction.id,
        rawMessage = DiscordMessage(
            id = interaction.id,
            channelId = chatId,
            guildId = interaction.guildId,
            author = user,
            content = text,
            type = DiscordMessageTypeValue.CHAT_INPUT_COMMAND
        )
    )
}

/** Slash options se command text banao — asal `_run_simple_slash` template. */
fun discordSlashCommandText(spec: DiscordSlashSpec, options: Map<String, String>): String? {
    val template = spec.template ?: return null
    var text = template
    for ((key, value) in options) {
        text = text.replace("{$key}", value)
    }
    // Baaki placeholder hatao (khali arg).
    text = text.replace(Regex("\\{[^}]+\\}"), "").trim()
    return text.replace(Regex("\\s+"), " ").trim()
}

// -- Component builders (prompt views) --------------------------------------

/** Button JSON — asal `discord.ui.Button`. */
fun discordButton(
    customId: String,
    label: String,
    style: Int = 1,
    disabled: Boolean = false
): JsonObject = buildJsonObject {
    put("type", 2)
    put("style", style)
    put("label", label.take(DISCORD_BUTTON_LABEL_LIMIT))
    put("custom_id", customId)
    put("disabled", disabled)
}

/** Select menu JSON — asal `discord.ui.Select`. */
fun discordSelectMenu(
    customId: String,
    placeholder: String,
    options: List<Pair<String, String>>,
    minValues: Int = 1,
    maxValues: Int = 1
): JsonObject = buildJsonObject {
    put("type", 3)
    put("custom_id", customId)
    put("placeholder", placeholder.take(150))
    put("min_values", minValues)
    put("max_values", maxValues)
    put("options", JsonArray(options.take(DISCORD_SELECT_MAX_OPTIONS).map { (label, value) ->
        buildJsonObject {
            put("label", label.take(DISCORD_APP_COMMAND_TEXT_LIMIT))
            put("value", value)
        }
    }))
}

/** Action row JSON — 5 tak buttons/selects. */
fun discordActionRow(vararg components: JsonObject): JsonObject = buildJsonObject {
    put("type", 1)
    put("components", JsonArray(components.toList()))
}

/** Embed JSON — header-only card (asal #114693 niyam: message content me hi). */
fun discordPromptEmbed(title: String, color: Int): JsonObject = buildJsonObject {
    put("title", title.take(DISCORD_EMBED_TITLE_LIMIT))
    put("color", color)
}

/** Asal `send_clarify` — ek button per choice + `✏️ Other` (25 me se 1 slot). */
fun discordClarifyComponents(choices: List<String>, clarifyId: String): List<JsonObject> {
    val clean = choices.map { it.trim() }.filter { it.isNotEmpty() }.take(24)
    val rows = mutableListOf<JsonObject>()
    val allButtons = clean.mapIndexed { index, choice ->
        discordButton("clarify:$clarifyId:$index", choice, style = 1)
    } + discordButton("clarify:$clarifyId:other", "✏️ Other", style = 2)
    for (chunk in allButtons.chunked(5)) {
        rows.add(discordActionRow(*chunk.toTypedArray()))
        if (rows.size >= DISCORD_SELECT_MAX_ROWS) break
    }
    return rows
}

/** Asal `send_slash_confirm` — teen button: Confirm / Always / Cancel. */
fun discordSlashConfirmComponents(sessionKey: String, confirmId: String): List<JsonObject> = listOf(
    discordActionRow(
        discordButton("slash_confirm:$confirmId:confirm", "✅ Confirm", style = 3),
        discordButton("slash_confirm:$confirmId:always", "🔁 Always", style = 1),
        discordButton("slash_confirm:$confirmId:cancel", "❌ Cancel", style = 4)
    )
)

/** Asal `send_update_prompt` — Yes/No. */
fun discordUpdatePromptComponents(sessionKey: String): List<JsonObject> = listOf(
    discordActionRow(
        discordButton("update_prompt:$sessionKey:yes", "✅ Yes", style = 3),
        discordButton("update_prompt:$sessionKey:no", "❌ No", style = 4)
    )
)

/** Asal `send_model_picker` — provider select phir model select (capacity 75). */
fun discordModelPickerComponents(
    sessionKey: String,
    providers: List<String>,
    models: List<String>,
    step: String = "provider"
): List<JsonObject> {
    return if (step == "provider") {
        listOf(
            discordActionRow(
                discordSelectMenu(
                    "model_picker:$sessionKey:provider",
                    "Provider chuno",
                    providers.map { it to it }
                )
            )
        )
    } else {
        val rows = mutableListOf<JsonObject>()
        val capacity = (DISCORD_SELECT_MAX_ROWS - 2) * DISCORD_SELECT_MAX_OPTIONS
        for (chunk in models.take(capacity).chunked(DISCORD_SELECT_MAX_OPTIONS)) {
            rows.add(
                discordActionRow(
                    discordSelectMenu(
                        "model_picker:$sessionKey:model",
                        "Model chuno",
                        chunk.map { it to it }
                    )
                )
            )
        }
        rows.add(
            discordActionRow(
                discordButton("model_picker:$sessionKey:back", "◀ Back", style = 2),
                discordButton("model_picker:$sessionKey:cancel", "❌ Cancel", style = 4)
            )
        )
        rows
    }
}

/** Asal `send_choice_picker` — select menu. */
fun discordChoicePickerComponents(sessionKey: String, choices: List<String>): List<JsonObject> {
    val rows = mutableListOf<JsonObject>()
    for (chunk in choices.take(DISCORD_SELECT_MAX_OPTIONS).chunked(DISCORD_SELECT_MAX_OPTIONS)) {
        rows.add(
            discordActionRow(
                discordSelectMenu(
                    "choice_picker:$sessionKey:choice",
                    "Chuno",
                    chunk.map { it to it }
                )
            )
        )
    }
    return rows
}

/** Asal exec approval prompt — Approve / Deny buttons. */
fun discordExecApprovalComponents(sessionKey: String, approvalId: String): List<JsonObject> = listOf(
    discordActionRow(
        discordButton("exec_approve:$approvalId:approve", "✅ Approve", style = 3),
        discordButton("exec_approve:$approvalId:deny", "❌ Deny", style = 4)
    )
)

private const val TAG = "DiscordSlash"

/** Parsed component custom_id — `view:session:action` (builders ka format). */
data class DiscordParsedComponentId(
    val view: String,
    val sessionKey: String,
    val action: String,
    val parts: List<String>
)

/**
 * Component custom_id todo — asal view builders (`clarify:`, `slash_confirm:`,
 * `update_prompt:`, `model_picker:`, `choice_picker:`, `exec_approve:`) ka
 * `view:session:action` format. Select menu ki values `data.values` me aati hain.
 */
fun parseDiscordComponentId(customId: String): DiscordParsedComponentId {
    val parts = customId.split(":")
    return DiscordParsedComponentId(
        view = parts.getOrNull(0).orEmpty(),
        sessionKey = parts.getOrNull(1).orEmpty(),
        action = parts.getOrNull(2).orEmpty(),
        parts = parts
    )
}

/** Autocomplete choices — query se filter, 25 cap (asal `handle_autocomplete`). */
fun discordModelAutocompleteChoices(query: String, candidates: List<String>): List<String> {
    val q = query.trim().lowercase()
    return candidates.filter { q.isEmpty() || it.lowercase().contains(q) }.take(25)
}
