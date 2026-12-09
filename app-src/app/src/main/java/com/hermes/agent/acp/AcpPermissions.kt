package com.hermes.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * ACP permission bridging — asal `permissions.py` ka port.
 *
 * Hermes ka khatarnaak command approval ACP client ke permission card se
 * judta hai. Option ids har raaste par sthir hain (allow_permanent on/off
 * par list badalti hai, id nahi).
 *
 * Natije: "once" / "session" / "always" / "deny" / "timeout".
 * Timeout ek alag natija hai — tools.approval use "user ne mana kiya"
 * se alag dikhata hai (card abhi bhi khula tha).
 */
object AcpPermissions {

    /** ACP option id → Hermes approval natija. */
    private val optionIdToHermes = mapOf(
        "allow_once" to "once",
        "allow_session" to "session",
        "allow_always" to "always",
        "deny" to "deny",
        "deny_always" to "deny",
    )

    /** Ek permission option — asal PermissionOption ka wire roop. */
    data class PermissionOption(
        val optionId: String,
        val kind: String,
        val name: String,
    )

    /** Ek permission request ka jawab — client ne kya chuna. */
    data class PermissionOutcome(
        val outcome: String,
        val optionId: String?,
    )

    /**
     * Options banao — Hermes approval semantics ke hisaab se.
     * allow_session band ho (ya smart DENY override ho) toh sirf
     * once + deny rehte hain: aisa scope dena jise Hermes phir bhi
     * har baar poochhe, client ko dhokha dena hoga.
     */
    fun buildPermissionOptions(
        allowPermanent: Boolean,
        allowSession: Boolean = true,
        smartDenied: Boolean = false,
    ): List<PermissionOption> {
        val onceOnly = smartDenied || !allowSession
        val options = ArrayList<PermissionOption>()
        options += PermissionOption("allow_once", "allow_once", "Allow once")
        if (!onceOnly) {
            // ACP me session-scoped kind nahi hai: sabse kareebi
            // persistent hint, Hermes semantics id me hai.
            options += PermissionOption("allow_session", "allow_always", "Allow for session")
            if (allowPermanent) {
                options += PermissionOption("allow_always", "allow_always", "Allow always")
            }
        }
        options += PermissionOption("deny", "reject_once", "Deny")
        if (!onceOnly) {
            options += PermissionOption("deny_always", "reject_always", "Deny always")
        }
        return options
    }

    /** Permission request se juda tool-call bubble (perm-check-N ids). */
    fun buildPermissionToolCall(command: String, description: String, requestNumber: Long): JsonObject {
        val contentText = if (description.isNotEmpty()) "$description\n\$ $command" else "\$ $command"
        val title = if (description.isNotEmpty()) "$description: $command" else command
        return AcpUpdates.toolCallStart(
            toolCallId = "perm-check-$requestNumber",
            title = title,
            kind = "execute",
            content = buildJsonArray {
                add(buildJsonObject {
                    put("type", JsonPrimitive("text"))
                    put("text", JsonPrimitive(contentText))
                })
            },
            rawInput = buildJsonObject {
                put("command", JsonPrimitive(command))
                put("description", JsonPrimitive(description))
            },
        )
    }

    /** Client ka jawab → Hermes natija (anjaan option id = deny). */
    fun mapOutcomeToHermes(outcome: PermissionOutcome?, allowedOptionIds: Set<String>): String {
        if (outcome == null) return "deny"
        if (outcome.outcome != "selected") return "deny"
        val optionId = outcome.optionId ?: return "deny"
        if (optionId !in allowedOptionIds) return "deny"
        return optionIdToHermes[optionId] ?: "deny"
    }

    /** Permission request ka params payload (session/request_permission). */
    fun requestPermissionParams(
        sessionId: String,
        toolCall: JsonObject,
        options: List<PermissionOption>,
    ): JsonObject = buildJsonObject {
        put("sessionId", JsonPrimitive(sessionId))
        put("toolCall", toolCall)
        put("options", buildJsonArray {
            for (option in options) {
                add(buildJsonObject {
                    put("optionId", JsonPrimitive(option.optionId))
                    put("kind", JsonPrimitive(option.kind))
                    put("name", JsonPrimitive(option.name))
                })
            }
        })
    }

    /** Client ke permission jawab ko parse karo (result object). */
    fun parsePermissionResult(result: JsonObject?): PermissionOutcome? {
        if (result == null) return null
        val outcome = result["outcome"] as? JsonObject ?: return null
        return PermissionOutcome(
            outcome = outcome["outcome"]?.jsonPrimitive?.contentOrNull ?: "",
            optionId = outcome["optionId"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /**
     * Timeout resolve karo — `null` ho toh user ka `approvals.timeout`
     * (asal default 300s). Pehle bridge 60s hardcode karta tha, jisse
     * khula card dekhte hue hi Hermes khud deny kar deta tha.
     */
    fun resolvePermissionTimeout(timeoutSeconds: Float?, configuredTimeoutSeconds: Float?): Float {
        if (timeoutSeconds != null) return timeoutSeconds
        return configuredTimeoutSeconds ?: 300f
    }

    /**
     * Hermes approval callback — asal `make_approval_callback`.
     * `requestPermission` ek suspend function hai jo client se jawab
     * laati hai (timeout par null). Jawab aane par permission bubble
     * band hoti hai: allow par completed, warna failed.
     */
    class ApprovalCallback(
        private val sessionId: String,
        private val requestPermission: suspend (params: JsonObject) -> JsonObject?,
        private val sendUpdate: ((JsonObject) -> Unit)? = null,
        private val timeoutSeconds: Float? = null,
        private val configuredTimeoutSeconds: Float? = null,
    ) {
        private var requestCounter = 0L

        /** (command, description, ...) → "once"/"session"/"always"/"deny"/"timeout". */
        suspend fun ask(
            command: String,
            description: String,
            allowPermanent: Boolean = true,
            allowSession: Boolean = true,
            smartDenied: Boolean = false,
        ): String {
            val options = buildPermissionOptions(
                allowPermanent = allowPermanent,
                allowSession = allowSession,
                smartDenied = smartDenied,
            )
            requestCounter++
            val toolCall = buildPermissionToolCall(command, description, requestCounter)
            val timeoutMs = (resolvePermissionTimeout(timeoutSeconds, configuredTimeoutSeconds) * 1000).toLong()
            var timedOut = false
            val result = try {
                kotlinx.coroutines.withTimeout(timeoutMs) {
                    requestPermission(requestPermissionParams(sessionId, toolCall, options))
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                timedOut = true
                null
            } catch (e: Exception) {
                null
            }
            val outcome = parsePermissionResult(result)
            val allowed = outcome?.outcome == "selected" &&
                outcome.optionId != null &&
                options.any { it.optionId == outcome.optionId && it.kind.startsWith("allow") }
            sendUpdate?.invoke(
                AcpUpdates.toolCallUpdate(
                    toolCallId = "perm-check-$requestCounter",
                    kind = "execute",
                    status = if (allowed) "completed" else "failed",
                )
            )
            if (timedOut) {
                // Client ne waqt par jawab nahi diya — yeh deny se alag
                // hai, tools.approval ise "timed out" likhta hai.
                return "timeout"
            }
            if (result == null) return "deny"
            return mapOutcomeToHermes(outcome, options.map { it.optionId }.toSet())
        }
    }
}
