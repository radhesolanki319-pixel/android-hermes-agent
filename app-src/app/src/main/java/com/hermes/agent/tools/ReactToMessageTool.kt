package com.hermes.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `react_to_message` tool — PARITY_LIST §6a.
 *
 * Asal roop: `tools/react_to_message_tool.py` (119 lines) — agent
 * emoji reaction, user ke tapback ka counterpart (wahi store, ek
 * author = ek reaction, `author="agent"`). Reactions message ke
 * `display_metadata` JSON ke andar `"reactions"` key me rehti hain
 * (`hermes_state.py:1617` — `REACTIONS_METADATA_KEY = "reactions"`);
 * Android me `display_metadata` khud `MessageEntity.metadataJson`
 * ke andar nested hai (SessionTimeline wahi padhta hai).
 *
 * Tapback semantics (asal `set_message_reaction` hu-ba-hu):
 * - ek author ki ek hi reaction hoti hai; alag emoji purani ko
 *   replace karta hai, wahi emoji dobara = clear, khaali emoji = clear.
 * - reaction `{emoji, author, at}` (at = unix seconds).
 * - reactions khaali hon toh `"reactions"` key hat jati hai; poora
 *   metadata khaali ho toh `{}` likha jata hai (Python NULL likhta
 *   hai — Android column non-null hai, `{}` barabar hai).
 * - row session ki na ho (ya inactive ho) toh galti — asal lineage
 *   jaanch ka Android roop: session match + active=1 (Android me
 *   compression lineage/branch nahi hai).
 *
 * Toolset `desktop_ui` (asal jaisa) — Android me app ki chat screen
 * hi GUI surface hai, isliye [Toolsets.API_SERVER] me hai
 * (tools/AGENTS.md: surface capability session ki property hai).
 * Opt-in: `appearance.message_reactions` (default false — asal
 * `check_react_requirements` ka default bhi False hai).
 *
 * Session: asal me session key ambient env (`HERMES_SESSION_KEY`)
 * se milti thi; Android me dispatch sessionId deta hai — yeh tool
 * [ToolHandler.needsSessionId] true karta hai aur dispatch args me
 * `"session_id"` jod deta hai (HermesAgent.runToolCall se aata hai).
 *
 * ⚠️ FOLLOW-UP (blocking nahi): ChatActivity me reaction dikhana
 * abhi nahi bana — reaction persist hoti hai aur JSON natije me
 * laut-ti hai (asal ka `message.reaction` emit bhi explicitly
 * optional hai — "a missing bridge is not an error"). Chat screen
 * par paint hote hi wohi store padha jayega.
 */

/** Reaction store — Room DAO ka patla roop (test me fake lag sake). */
interface ReactionStore {
    suspend fun latestMessageRowId(sessionId: String, role: String, offset: Int): Long?
    suspend fun getMessageRole(sessionId: String, rowId: Long): String?
    suspend fun getMessageById(rowId: Long): ReactionMessage?
    suspend fun updateMessageMetadata(rowId: Long, metadataJson: String)
}

/** [ReactionStore] ke liye ek message row ka zaroori hissa. */
data class ReactionMessage(
    val sessionId: String,
    val active: Int,
    val metadataJson: String
)

/**
 * Reactions ki pure logic — koi DB nahi, sirf JSON (oracle test
 * isi ko asal Python `set_message_reaction` se milata hai).
 */
object MessageReactions {
    const val DISPLAY_METADATA_KEY = "display_metadata"
    const val REACTIONS_KEY = "reactions"
    const val AUTHOR = "agent"

    data class Reaction(val emoji: String, val author: String, val at: Double)

    /** metadataJson se reactions nikalo — sirf dict wali entries (asal `_reaction_list`). */
    fun reactionsFrom(metadataJson: String?): List<Reaction> {
        val meta = parseMeta(metadataJson) ?: return emptyList()
        val display = meta[DISPLAY_METADATA_KEY] as? JsonObject ?: return emptyList()
        val raw = display[REACTIONS_KEY] as? JsonArray ?: return emptyList()
        return raw.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val emoji = obj["emoji"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val author = obj["author"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val at = obj["at"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            Reaction(emoji, author, at)
        }
    }

    /**
     * Tapback lagao: `emoji` null/khaali = author ki reaction hatao;
     * wahi emoji dobara = hatao; alag emoji = replace (aakhir me
     * jodo, baaki ka order waisa hi).
     */
    fun applyReaction(
        existing: List<Reaction>,
        emoji: String?,
        author: String,
        nowSeconds: Double
    ): List<Reaction> {
        val kept = existing.filter { it.author != author }
        val previous = existing.firstOrNull { it.author == author }
        if (emoji.isNullOrBlank()) return kept
        if (previous?.emoji == emoji) return kept
        return kept + Reaction(emoji, author, nowSeconds)
    }

    /**
     * Reactions ko metadataJson me likho — baaki keys (display_metadata
     * ki bhi) waisi ki waisi rehti hain. Khaali list = key hatao;
     * display_metadata khaali ho toh woh key bhi hatao; poora meta
     * khaali ho toh `"{}"`.
     */
    fun reactionsToMetadataJson(metadataJson: String?, reactions: List<Reaction>): String {
        val meta = parseMeta(metadataJson) ?: buildJsonObject { }
        val display = (meta[DISPLAY_METADATA_KEY] as? JsonObject) ?: buildJsonObject { }
        val newDisplay = buildJsonObject {
            for ((key, value) in display) {
                if (key != REACTIONS_KEY) put(key, value)
            }
            if (reactions.isNotEmpty()) {
                put(
                    REACTIONS_KEY,
                    buildJsonArray {
                        for (reaction in reactions) {
                            add(
                                buildJsonObject {
                                    put("emoji", reaction.emoji)
                                    put("author", reaction.author)
                                    put("at", reaction.at)
                                }
                            )
                        }
                    }
                )
            }
        }
        val newMeta = buildJsonObject {
            for ((key, value) in meta) {
                if (key != DISPLAY_METADATA_KEY) put(key, value)
            }
            if (newDisplay.isNotEmpty()) put(DISPLAY_METADATA_KEY, newDisplay)
        }
        return Json.Default.encodeToString(JsonElement.serializer(), newMeta)
    }

    private fun parseMeta(metadataJson: String?): JsonObject? {
        if (metadataJson.isNullOrBlank()) return null
        return try {
            Json.Default.parseToJsonElement(metadataJson).jsonObject
        } catch (e: Exception) {
            null
        }
    }
}

class ReactToMessageTool(
    private val store: ReactionStore,
    private val isEnabled: () -> Boolean = { false },
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 }
) : ToolHandler {

    override val name: String = "react_to_message"

    override val toolsets: Set<String> = setOf(Toolsets.DESKTOP_UI)

    override val needsSessionId: Boolean = true

    override val description: String =
        "React to a message with a single emoji, the way you'd tapback in iMessage. " +
            "Reach for it when a reaction is what a person would do: something funny gets " +
            "a \uD83D\uDE02, warmth gets a \u2764\uFE0F, a plan you're on board with gets a " +
            "\uD83D\uDC4D — then just carry on with whatever the message actually needs. " +
            "If a reaction says it all, it can BE the reply (skip the redundant 'sounds good!' turn). " +
            "Use it like a person would: occasionally, when felt — not on every message, and " +
            "never as a status signal. NEVER narrate or explain a reaction ('I reacted " +
            "with...', 'Reacting now') — the emoji appearing on the bubble is the whole " +
            "point, and commentary kills it. Defaults to the user's most recent message. " +
            "One reaction per message: a different emoji replaces yours, an empty string " +
            "retracts it."

    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "emoji": {
              "type": "string",
              "description": "The emoji to react with (e.g. '\u2764\uFE0F', '\uD83D\uDE02', '\uD83D\uDC4D'). Pass an empty string to remove your reaction."
            },
            "message_row_id": {
              "type": "integer",
              "description": "Optional. The specific message to react to. Omit to react to the user's latest message, which is almost always what you want."
            },
            "messages_back": {
              "type": "integer",
              "description": "Optional. React to an EARLIER user message: 1 = the one before the latest, 2 = two before, and so on. For when something lands late — the joke you only got after answering."
            }
          },
          "required": ["emoji"]
        }
        """.trimIndent()

    /** Opt-in flag (Settings → Appearance); default off (asal default False). */
    override fun isAvailable(): Boolean = isEnabled()

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val emoji = with(ToolJson) { args.string("emoji") }?.trim() ?: ""
        val sessionId = with(ToolJson) { args.string("session_id") }
            ?.takeIf { it.isNotBlank() }
            ?: return ToolJson.error(
                "No active session — reactions need a persisted conversation."
            )
        val back = maxOf(0, with(ToolJson) { args.int("messages_back") } ?: 0)
        val givenRowId = with(ToolJson) { args.long("message_row_id") }
        val rowId: Long
        if (givenRowId == null) {
            // Default: sabse taaza user message; messages_back peeche le jata hai
            // (row ids model ko dikhte nahi — "two messages ago" hi soch hai).
            rowId = store.latestMessageRowId(sessionId, "user", back)
                ?: return ToolJson.error(
                    if (back > 0) "No user message found $back back."
                    else "No user message to react to yet."
                )
        } else {
            rowId = givenRowId
        }
        val reactions = setReaction(sessionId, rowId, emoji.ifEmpty { null })
            ?: return ToolJson.error("Message $rowId is not part of this conversation.")
        return ToolJson.ok {
            put("row_id", rowId)
            put(
                "reactions",
                buildJsonArray {
                    for (reaction in reactions) {
                        add(
                            buildJsonObject {
                                put("emoji", reaction.emoji)
                                put("author", reaction.author)
                                put("at", reaction.at)
                            }
                        )
                    }
                }
            )
        }
    }

    /**
     * Ek message par agent ki reaction lagao/hatao — asal
     * `set_message_reaction` ka Android roop. Row is session ki na
     * ho (ya inactive ho) toh null.
     */
    private suspend fun setReaction(
        sessionId: String,
        rowId: Long,
        emoji: String?
    ): List<MessageReactions.Reaction>? {
        val row = store.getMessageById(rowId) ?: return null
        if (row.sessionId != sessionId || row.active != 1) return null
        val existing = MessageReactions.reactionsFrom(row.metadataJson)
        val updated = MessageReactions.applyReaction(
            existing, emoji, MessageReactions.AUTHOR, nowSeconds()
        )
        store.updateMessageMetadata(
            rowId,
            MessageReactions.reactionsToMetadataJson(row.metadataJson, updated)
        )
        return updated
    }
}
