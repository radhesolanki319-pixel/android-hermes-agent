package com.hermes.agent.gateway.platforms.qqbot

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// Inline keyboards — asal `gateway/platforms/qqbot/keyboards.py` ka
// Android roop. Button click `INTERACTION_CREATE` event bankar aata
// hai jisme button ka `data` hota hai; bot ko turant ACK karna hota
// hai (PUT /interactions/{id}), warna user ko error icon dikhta hai.
//
// button_data formats (asal jaisi hi):
//   approve:<session_key>:<decision>  (allow-once | allow-always | deny)
//   update_prompt:<answer>            (y | n)

/** Approval button prefix — asal `APPROVAL_BUTTON_PREFIX`. */
const val QQBOT_APPROVAL_BUTTON_PREFIX = "approve:"

/** Update-prompt button prefix — asal `UPDATE_PROMPT_PREFIX`. */
const val QQBOT_UPDATE_PROMPT_PREFIX = "update_prompt:"

/** Approval decision — asal `allow-once | allow-always | deny`. */
enum class QQBotApprovalDecision { ALLOW_ONCE, ALLOW_ALWAYS, DENY }

/** Button decision se gateway choice — asal `_APPROVAL_BUTTON_TO_CHOICE`. */
fun qqBotApprovalDecisionToChoice(decision: QQBotApprovalDecision): String = when (decision) {
    QQBotApprovalDecision.ALLOW_ONCE -> "once"
    QQBotApprovalDecision.ALLOW_ALWAYS -> "always"
    QQBotApprovalDecision.DENY -> "deny"
}

/**
 * Approval `button_data` parse karo — asal `parse_approval_button_data`.
 * session_key me khud colon hote hain (`agent:main:qqbot:c2c:OPENID`),
 * isliye decision aakhir se pakda jata hai. Galat format par null.
 */
fun qqBotParseApprovalButtonData(buttonData: String?): Pair<String, QQBotApprovalDecision>? {
    if (buttonData.isNullOrEmpty()) return null
    if (!buttonData.startsWith(QQBOT_APPROVAL_BUTTON_PREFIX)) return null
    val rest = buttonData.removePrefix(QQBOT_APPROVAL_BUTTON_PREFIX)
    val lastColon = rest.lastIndexOf(':')
    if (lastColon <= 0) return null
    val decision = when (rest.substring(lastColon + 1)) {
        "allow-once" -> QQBotApprovalDecision.ALLOW_ONCE
        "allow-always" -> QQBotApprovalDecision.ALLOW_ALWAYS
        "deny" -> QQBotApprovalDecision.DENY
        else -> return null
    }
    return rest.substring(0, lastColon) to decision
}

/** Update-prompt `button_data` parse karo — asal `parse_update_prompt_button_data`. `y` / `n` ya null. */
fun qqBotParseUpdatePromptButtonData(buttonData: String?): String? {
    if (buttonData.isNullOrEmpty()) return null
    if (!buttonData.startsWith(QQBOT_UPDATE_PROMPT_PREFIX)) return null
    val answer = buttonData.removePrefix(QQBOT_UPDATE_PROMPT_PREFIX)
    return if (answer == "y" || answer == "n") answer else null
}

// ---- Keyboard wire shape (asal dataclasses, field order waisi hi) ----

/** Ek button — asal `KeyboardButton` (+ render/action/permission). */
data class QQBotKeyboardButton(
    val id: String,
    val label: String,
    val visitedLabel: String,
    val data: String,
    /** Style 0 grey, 1 blue — asal `KeyboardButtonRenderData.style`. */
    val style: Int = 1,
    /** Type 1 callback, 2 link — asal `KeyboardButtonAction.type`. */
    val actionType: Int = 1,
    /** Single-use — asal `click_limit = 1`. */
    val clickLimit: Int = 1,
    /** Permission type 2 = sab click kar sakte hain. */
    val permissionType: Int = 2,
    /** Ek group ke button ek-doosre ko grey karte hain. */
    val groupId: String = "default"
)

/** Inline keyboard — asal `InlineKeyboard` (rows of buttons). */
data class QQBotInlineKeyboard(val rows: List<List<QQBotKeyboardButton>> = emptyList()) {
    /** Wire JSON — asal `_to_dict` (field-declaration order). */
    fun toJson(): JsonObject = buildJsonObject {
        put("content", buildJsonObject {
            put("rows", kotlinx.serialization.json.buildJsonArray {
                for (row in rows) {
                    add(buildJsonObject {
                        put("buttons", kotlinx.serialization.json.buildJsonArray {
                            for (b in row) {
                                add(buildJsonObject {
                                    put("id", b.id)
                                    put("render_data", buildJsonObject {
                                        put("label", b.label)
                                        put("visited_label", b.visitedLabel)
                                        put("style", b.style)
                                    })
                                    put("action", buildJsonObject {
                                        put("type", b.actionType)
                                        put("data", b.data)
                                        put("permission", buildJsonObject { put("type", b.permissionType) })
                                        put("click_limit", b.clickLimit)
                                    })
                                    put("group_id", b.groupId)
                                })
                            }
                        })
                    })
                }
            })
        })
    }
}

private fun qqBotSingleRowKeyboard(
    groupId: String,
    buttons: List<Tuple5<String, String, String, String, Int>>
): QQBotInlineKeyboard {
    return QQBotInlineKeyboard(
        rows = listOf(
            buttons.map { (id, label, visited, data, style) ->
                QQBotKeyboardButton(
                    id = id, label = label, visitedLabel = visited,
                    data = data, style = style, groupId = groupId
                )
            }
        )
    )
}

/** Chhota 5-field tuple — Kotlin me data class ke bina row helper ke liye. */
data class Tuple5<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

/**
 * Approval keyboard — asal `build_approval_keyboard`:
 * [allow ek baar] [hamesha allow] [mana karo] — ek group, taaki ek
 * click baaki ko grey kar de. `allowPermanent` false ho toh beech
 * wala button chhup jata hai.
 */
fun qqBotBuildApprovalKeyboard(sessionKey: String, allowPermanent: Boolean = true): QQBotInlineKeyboard {
    val prefix = "$QQBOT_APPROVAL_BUTTON_PREFIX$sessionKey"
    val buttons = mutableListOf(
        Tuple5("allow", "✅ 允许一次", "已允许", "$prefix:allow-once", 1)
    )
    if (allowPermanent) {
        buttons.add(Tuple5("always", "⭐ 始终允许", "已始终允许", "$prefix:allow-always", 1))
    }
    buttons.add(Tuple5("deny", "❌ 拒绝", "已拒绝", "$prefix:deny", 0))
    return qqBotSingleRowKeyboard("approval", buttons)
}

/** Update-confirm keyboard — asal `build_update_prompt_keyboard` (Yes/No). */
fun qqBotBuildUpdatePromptKeyboard(): QQBotInlineKeyboard =
    qqBotSingleRowKeyboard(
        "update_prompt",
        listOf(
            Tuple5("yes", "✓ 确认", "已确认", "${QQBOT_UPDATE_PROMPT_PREFIX}y", 1),
            Tuple5("no", "✗ 取消", "已取消", "${QQBOT_UPDATE_PROMPT_PREFIX}n", 0)
        )
    )

// ---- Approval request text ----

/** Approval-request display data — asal `ApprovalRequest`. */
data class QQBotApprovalRequest(
    val sessionKey: String,
    val title: String,
    val description: String = "",
    val commandPreview: String = "",
    val cwd: String = "",
    val toolName: String = "",
    /** `critical` | `info` | "" — asal `severity`. */
    val severity: String = "",
    val timeoutSec: Int = 120,
    val allowPermanent: Boolean = true
)

/** Approval text — asal `build_approval_text` (markdown). */
fun qqBotBuildApprovalText(req: QQBotApprovalRequest): String {
    val lines = mutableListOf<String>()
    if (req.commandPreview.isNotEmpty() || req.cwd.isNotEmpty()) {
        lines.add("🔐 **命令执行审批**")
        lines.add("")
        if (req.commandPreview.isNotEmpty()) {
            lines.add("```\n${req.commandPreview.take(300)}\n```")
        }
        if (req.cwd.isNotEmpty()) lines.add("📁 目录: ${req.cwd}")
        if (req.title.isNotEmpty() && req.title != req.commandPreview) lines.add("📋 ${req.title}")
        if (req.description.isNotEmpty()) lines.add("📝 ${req.description}")
    } else {
        val icon = when (req.severity) {
            "critical" -> "🔴"
            "info" -> "🔵"
            else -> "🟡"
        }
        lines.add("$icon **审批请求**")
        lines.add("")
        lines.add("📋 ${req.title}")
        if (req.description.isNotEmpty()) lines.add("📝 ${req.description}")
        if (req.toolName.isNotEmpty()) lines.add("🔧 工具: ${req.toolName}")
    }
    lines.add("")
    lines.add("⏱️ 超时: ${req.timeoutSec} 秒")
    return lines.joinToString("\n")
}

// ---- Interaction event ----

/**
 * Parsed `INTERACTION_CREATE` payload — asal `InteractionEvent`.
 * `scene`: `guild` | `group` | `c2c` (chat_type 0/1/2 se).
 */
data class QQBotInteractionEvent(
    /** ACK ke liye zaroori id (`PUT /interactions/{id}`). */
    val id: String = "",
    /** Event type code (11 = message button). */
    val type: Int = 0,
    /** Scene code: 0 guild, 1 group, 2 c2c. */
    val chatType: Int = 0,
    val scene: String = "",
    val groupOpenid: String = "",
    val groupMemberOpenid: String = "",
    val userOpenid: String = "",
    val channelId: String = "",
    val guildId: String = "",
    val buttonData: String = "",
    val buttonId: String = "",
    val resolverUserId: String = ""
) {
    /** Best operator openid — asal `operator_openid` (group member, phir user, phir resolver). */
    val operatorOpenid: String
        get() = groupMemberOpenid.ifEmpty { userOpenid.ifEmpty { resolverUserId } }
}

/** Raw `INTERACTION_CREATE` dispatch payload (`d`) parse karo — asal `parse_interaction_event`. */
fun qqBotParseInteractionEvent(raw: JsonObject): QQBotInteractionEvent {
    val dataRaw = raw["data"]?.jsonObject ?: buildJsonObject {}
    val resolved = dataRaw["resolved"]?.jsonObject ?: buildJsonObject {}
    val sceneCode = raw.qqInt("chat_type")
    val scene = when (sceneCode) {
        0 -> "guild"
        1 -> "group"
        2 -> "c2c"
        else -> ""
    }
    return QQBotInteractionEvent(
        id = raw.qqStr("id"),
        type = dataRaw.qqInt("type"),
        chatType = sceneCode,
        scene = scene,
        groupOpenid = raw.qqStr("group_openid"),
        groupMemberOpenid = raw.qqStr("group_member_openid"),
        userOpenid = raw.qqStr("user_openid"),
        channelId = raw.qqStr("channel_id"),
        guildId = raw.qqStr("guild_id"),
        buttonData = resolved.qqStr("button_data"),
        buttonId = resolved.qqStr("button_id"),
        resolverUserId = resolved.qqStr("user_id")
    )
}
