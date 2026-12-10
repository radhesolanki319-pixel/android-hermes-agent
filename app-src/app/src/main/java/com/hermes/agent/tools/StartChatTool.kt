package com.hermes.agent.tools

import com.hermes.agent.onboarding.SETUP_PROFILE_NAME
import com.hermes.agent.onboarding.SetupCardsStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `start_chat` — PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal roop: `tools/start_chat_tool.py` +
 * `tui_gateway/start_chat.py` — setup ya kisi chat se EK nayi
 * chat kholna: pehla sandesh (first message) kisi profile me
 * naye session me jata hai, aur setup chat se aane par jo
 * kuch setup ne seekha (naam, chune hue apps/plugins/layout)
 * pehle sandesh ke saath "What setup learned about me:" wala
 * block jata hai, uske baad first-task ke pehle kadam (connect
 * / install) marker ke saath. Safalta par setup intro latch
 * (mark_seen) aur — alag profile par — setup completed
 * (mark_completed) bhi hota hai.
 *
 * Android roop: tark yahi file me hu-ba-hu; asal kaam (session
 * banana, sandesh bhejna, profile home) [StartChatGateway]
 * seam ke peeche hai — wiring use asal SessionDB / agent loop
 * se jodta hai. Bina gateway ke tool saaf "rejected" deta hai
 * — nakli session kabhi nahi banta.
 *
 * Pakke niyam:
 * - Title ki seema 40 akshar (asal TITLE_LIMIT) — lambi title
 *   rejected, kata (truncated) kabhi nahi.
 * - Aghyaat profile → rejected, retryable=false (asal).
 * - Session banane / sandesh bhejne me galti → rejected,
 *   retryable=true; sandesh fail ho toh session band hota hai.
 * - Koi default profile/model yaha nahi: profile na mile toh
 *   caller ki apni profile (asal caller ka home) — model
 *   hamesha usi profile ki Settings se aata hai.
 */

/** Caller chat ki pehchan (asal `resolve_caller`). */
data class StartChatCaller(
    val sessionId: String,
    val homeName: String,
    val isDesktop: Boolean
)

/** Aghyaat profile ki galti — asal ProfileError ke barabar (retryable nahi). */
class StartChatProfileException(message: String) : Exception(message)

/** Dobara koshish ho sakne wali gateway galti (asal retryable=True). */
class StartChatRetryableException(message: String) : Exception(message)

/**
 * start_chat ke asal kaam ka seam (asal tui_gateway.start_chat
 * ke functions ke barabar): caller pehchan, profile home,
 * session banana/band karna, pehla sandesh, handoff nishan
 * aur onboarding latch.
 */
interface StartChatGateway {
    /** Caller session ki pehchan; na mile toh null. */
    fun caller(sessionId: String): StartChatCaller?

    /**
     * Profile ka naam → uski pehchan (home naam). Aghyaat
     * profile par [StartChatProfileException].
     */
    fun resolveProfileHome(profile: String): String

    /** Naya session banao; lautta hai uski stored id. */
    fun createSession(homeName: String, title: String?): String

    /** Session ko setup handoff ke roop me nishan lagao. */
    fun markSetupHandoff(sessionId: String)

    /** Pehla sandesh naye session me chalao (asal session.submit). */
    fun submitFirstMessage(sessionId: String, text: String)

    /** Fail hue session ko band karo (asal session.close). */
    fun closeSession(sessionId: String)

    /** Target profile me setup intro latch (asal mark_seen). */
    fun markProfileBuildSeen(homeName: String)

    /** Setup profile ko completed nishan (asal mark_completed). */
    fun markSetupCompleted()
}

/**
 * `start_chat` ka ToolHandler roop — asal schema/bayan
 * hu-ba-hu. needsSessionId: caller ki pehchan session se
 * aati hai (asal me bhi kwarg se aati thi).
 */
class StartChatTool(
    private val gatewayProvider: () -> StartChatGateway?,
    private val cardsStore: SetupCardsStore,
    private val firstTaskSkillText: () -> String?
) : ToolHandler {

    override val name: String = "start_chat"

    override val toolsets: Set<String> = setOf(Toolsets.START_CHAT)

    override val needsSessionId: Boolean = true

    override val description: String =
        "Open ONE new chat and hand it a first task: `message` becomes the new " +
            "chat's first message and is already being worked on when this returns. " +
            "Use it once, from the setup chat, for the first task the user picks: " +
            "their apps and plugins are connected and installed there first, from " +
            "what setup learned. `profile` is the profile to open it in; omit it to " +
            "stay in this chat's profile. `title` names the chat (40 characters " +
            "max). After this returns, tell the user the task has started and stop: " +
            "do not do the task in this chat, and do not call start_chat again for it."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "message": {
              "type": "string",
              "description": "The new chat's first message: the task, in the user's words."
            },
            "profile": {
              "type": "string",
              "description": "Profile to open the chat in. Omit to stay in this chat's profile."
            },
            "title": {
              "type": "string",
              "description": "Chat title, 40 characters max."
            }
          },
          "required": ["message"]
        }
        """.trimIndent()

    override fun isAvailable(): Boolean = true

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val message = with(ToolJson) { args.string("message") } ?: ""
        val profile = with(ToolJson) { args.string("profile") }
        val title = with(ToolJson) { args.string("title") }
        val sessionId = with(ToolJson) { args.string("session_id") }
        return startChat(message, profile, title, sessionId)
    }

    /** Asal `start_chat_tool` ka poora tark. */
    fun startChat(message: String, profile: String?, title: String?, sessionId: String?): String {
        val gateway = gatewayProvider()
            ?: return rejected("start_chat works only from a chat in the Hermes app.", retryable = false)
        val caller = sessionId?.let { gateway.caller(it) }
        if (caller == null || !caller.isDesktop) {
            return rejected("start_chat works only from a chat in the Hermes app.", retryable = false)
        }
        if (message.isBlank()) {
            return rejected("message is empty: pass the new chat's first message.", retryable = false)
        }
        val cleanTitle = title?.takeIf { it.isNotBlank() }
        if (cleanTitle != null && cleanTitle.length > TITLE_LIMIT) {
            return rejected(
                "title has ${cleanTitle.length} characters; the limit is $TITLE_LIMIT.",
                retryable = false
            )
        }
        val fromSetup = caller.homeName == SETUP_PROFILE_NAME
        val targetHome = if (profile.isNullOrBlank()) {
            caller.homeName
        } else {
            try {
                gateway.resolveProfileHome(profile)
            } catch (e: StartChatProfileException) {
                return rejected(e.message ?: "unknown profile", retryable = false)
            }
        }
        val profileName = profile?.takeIf { it.isNotBlank() } ?: caller.homeName

        var firstMessage = message
        if (fromSetup && sessionId != null) {
            val cards = cardsStore.readCards(sessionId)
            val learned = setupLearnedBlock(cards)
            if (learned.isNotEmpty()) {
                firstMessage = message + "\n\n" + learned
            }
            val (connect, install) = firstSteps(cards)
            val skillText = firstTaskSkillText()
            if (skillText != null) {
                firstMessage += firstTaskTail(skillText, connect, install)
            }
        }

        val storedId = try {
            gateway.createSession(targetHome, cleanTitle)
        } catch (e: StartChatRetryableException) {
            return rejected(e.message ?: "could not create the session", retryable = true)
        }
        gateway.markSetupHandoff(storedId)
        gateway.markProfileBuildSeen(targetHome)
        try {
            gateway.submitFirstMessage(storedId, firstMessage)
        } catch (e: StartChatRetryableException) {
            gateway.closeSession(storedId)
            return rejected(e.message ?: "could not send the first message", retryable = true)
        }
        if (fromSetup && targetHome != caller.homeName) {
            gateway.markSetupCompleted()
        }
        return encodeJsonElement(
            buildJsonObject {
                put("status", "started")
                put("session_id", storedId)
                put("profile", profileName)
                if (cleanTitle != null) put("title", cleanTitle) else put("title", kotlinx.serialization.json.JsonNull)
                put(
                    "message",
                    "Started '${cleanTitle ?: message.take(TITLE_LIMIT)}' in $profileName. " +
                        "Do not call start_chat again for this task."
                )
            }
        )
    }

    private fun rejected(reason: String, retryable: Boolean): String =
        encodeJsonElement(
            buildJsonObject {
                put("status", "rejected")
                put("reason", reason)
                put("retryable", retryable)
            }
        )

    companion object {
        /** Chat title ki seema (asal TITLE_LIMIT, hu-ba-hu). */
        const val TITLE_LIMIT: Int = 40

        /** First-task hisse ki pehchan (asal first_task_prompt ka MARKER, hu-ba-hu). */
        const val FIRST_TASK_MARKER: String = "\n\n[/first-task]\n\n"

        /** Seekhe hue picks ke label (asal _SETUP_LEARNED ka kram). */
        private val LEARNED_LABELS: List<Pair<String, String>> = listOf(
            "name" to "Name",
            "connectors" to "Apps I picked",
            "plugins" to "Plugins I picked",
            "layout" to "Layout"
        )

        /**
         * Asal `_setup_learned_block`: setup ke seekhe hue
         * picks ka block — "What setup learned about me:" ke
         * neeche har pick ek line, phir cards ki `learned`
         * lines. Kuch seekha hi na ho toh khaali string.
         */
        fun setupLearnedBlock(cards: JsonObject): String {
            val picks = cards["picks"] as? JsonObject ?: JsonObject(emptyMap())
            val lines = ArrayList<String>()
            for ((key, label) in LEARNED_LABELS) {
                val value = picks[key] ?: continue
                val text = when (value) {
                    is JsonArray -> value.joinToString(", ") { el ->
                        (el as? JsonPrimitive)?.contentOrNull ?: el.toString()
                    }
                    is JsonPrimitive -> value.contentOrNull ?: ""
                    else -> value.toString()
                }
                if (text.isNotBlank()) lines += "$label: $text"
            }
            val learned = cards["learned"] as? JsonArray
            if (learned != null) {
                for (el in learned) {
                    val line = (el as? JsonPrimitive)?.contentOrNull
                    if (!line.isNullOrBlank()) lines += line
                }
            }
            if (lines.isEmpty()) return ""
            return "What setup learned about me:\n" + lines.joinToString("\n") { "- $it" }
        }

        /**
         * Asal `_first_steps`: (connect, install) — connect =
         * connectors ke pick ids; install = plugins ke pick
         * ids + fork par chune gaye plugin-task ke plugins
         * (dohraaye hue hataye hue).
         */
        fun firstSteps(cards: JsonObject): Pair<List<String>, List<String>> {
            val pickIds = cards["pick_ids"] as? JsonObject ?: JsonObject(emptyMap())
            fun ids(key: String): List<String> {
                val arr = pickIds[key] as? JsonArray ?: return emptyList()
                return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            }
            val connect = ids("connectors")
            val install = ids("plugins").toMutableList()
            val forkPick = (cards["fork_pick"] as? JsonPrimitive)?.contentOrNull
            val pluginTasks = cards["plugin_tasks"] as? JsonObject
            val task = forkPick?.let { pluginTasks?.get(it) as? JsonObject }
            if (task != null) {
                val taskPlugins = task["plugins"] as? JsonArray
                if (taskPlugins != null) {
                    for (el in taskPlugins) {
                        val plugin = (el as? JsonPrimitive)?.contentOrNull ?: continue
                        if (plugin !in install) install += plugin
                    }
                }
            }
            return connect to install
        }

        /**
         * Asal `first_task_prompt`: marker + first-task skill
         * ka path + connect/install wala JSON block (Python ke
         * json.dumps jaisi shakl — ", " aur ": " ke saath).
         */
        fun firstTaskTail(skillText: String, connect: List<String>, install: List<String>): String {
            fun quoted(list: List<String>): String =
                list.joinToString(", ", prefix = "[", postfix = "]") { "\"$it\"" }
            val facts = "{\"connect\": ${quoted(connect)}, \"install\": ${quoted(install)}}"
            return FIRST_TASK_MARKER + skillText + "\n\n```json\n" + facts + "\n```"
        }
    }
}
