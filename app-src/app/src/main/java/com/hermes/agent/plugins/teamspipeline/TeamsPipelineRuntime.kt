package com.hermes.agent.plugins.teamspipeline

import android.util.Log
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// Teams pipeline runtime wiring — asal `plugins/teams_pipeline/runtime.py`
// ka Android roop.
//
// Asal code runtime ko MSGraph webhook adapter se bandhta hai. Android app
// me MSGraph webhook adapter abhi alag surface hai (gateway webhook adapter
// ki comment bhi yahi kehti hai), isliye yahan runtime ek
// notificationScheduler seam deta hai: jab woh adapter bane, woh har Graph
// notification is scheduler ko dega. Runtime na ban sake toh asal wala hi
// bartav: notifications ack karke drop — Graph retry-storm na kare.

private const val TEAMS_RUNTIME_TAG = "TeamsPipelineRuntime"

private val TEAMS_DELIVERY_KEYS = listOf(
    "incoming_webhook_url", "access_token", "team_id", "channel_id", "chat_id",
)

/** Teams platform ke settings ka woh hissa jo runtime ko chahiye. */
data class TeamsPlatformSettings(
    val enabled: Boolean,
    val extra: JsonObject = JsonObject(emptyMap()),
)

private fun teamsDeliveryIsConfigured(
    teamsExtra: JsonObject,
    teamsDelivery: JsonObject,
): Boolean {
    fun pick(key: String): JsonElement? {
        val fromDelivery = teamsDelivery[key]
        return if (fromDelivery.teamsTruthy()) fromDelivery else teamsExtra[key]
    }
    val modeRaw = teamsDelivery["mode"] ?: pick("delivery_mode")
    val mode = ((modeRaw as? JsonPrimitive)?.contentOrNull ?: "").trim().lowercase()
    return when (mode) {
        "incoming_webhook" -> pick("incoming_webhook_url").teamsTruthy()
        "graph" -> pick("chat_id").teamsTruthy() ||
            (pick("team_id").teamsTruthy() && pick("channel_id").teamsTruthy())
        else -> false
    }
}

/**
 * Asal `build_pipeline_runtime_config`: pipeline knobs
 * `teams.extra.meeting_pipeline` ke neeche rehte hain; Teams delivery
 * targets platform config se mirror hote hain taaki do jagah na bharne paden.
 */
fun buildTeamsPipelineRuntimeConfig(teams: TeamsPlatformSettings?): JsonObject {
    val teamsExtra = teams?.extra ?: JsonObject(emptyMap())
    val pipelineConfig = LinkedHashMap<String, JsonElement>()
    val meetingPipeline = teamsExtra["meeting_pipeline"] as? JsonObject
    if (meetingPipeline != null) pipelineConfig.putAll(meetingPipeline)
    if (teams != null && teams.enabled) {
        val teamsDelivery = LinkedHashMap<String, JsonElement>()
        val existingDelivery = pipelineConfig["teams_delivery"] as? JsonObject
        if (existingDelivery != null) teamsDelivery.putAll(existingDelivery)
        val deliveryMode = (teamsExtra["delivery_mode"] as? JsonPrimitive)?.contentOrNull
            ?.trim().orEmpty()
        if (deliveryMode.isNotEmpty()) {
            teamsDelivery["mode"] = JsonPrimitive(deliveryMode)
        }
        for (key in TEAMS_DELIVERY_KEYS) {
            val value = teamsExtra[key]
            if (value != null && value !is JsonNull &&
                !(value is JsonPrimitive && value.isString && value.content.isEmpty())
            ) {
                teamsDelivery[key] = value
            }
        }
        if (teamsDelivery.isNotEmpty()) {
            teamsDelivery["enabled"] = JsonPrimitive(
                teamsDeliveryIsConfigured(teamsExtra, JsonObject(teamsDelivery)),
            )
            pipelineConfig["teams_delivery"] = JsonObject(teamsDelivery)
        }
    }
    return JsonObject(pipelineConfig)
}

/**
 * Notification scheduler seam: (notification) -> Unit.
 * Asli runtime ho toh pipeline chalta hai; na ho toh drop + log.
 */
class TeamsPipelineRuntime private constructor(
    val pipeline: TeamsMeetingPipeline?,
    val error: String?,
) {
    suspend fun schedule(notification: JsonObject) {
        val active = pipeline
        if (active == null) {
            Log.d(
                TEAMS_RUNTIME_TAG,
                "Dropping Graph notification because runtime is unavailable: " +
                    "id=${(notification["id"] as? JsonPrimitive)?.contentOrNull} " +
                    "resource=${(notification["resource"] as? JsonPrimitive)?.contentOrNull}",
            )
            return
        }
        active.runNotification(notification)
    }

    val notificationScheduler: suspend (JsonObject) -> Unit = { notification -> schedule(notification) }

    companion object {
        /**
         * Asal `build_pipeline_runtime` + `bind_gateway_runtime` ka Android
         * roop: runtime banane ki koshish; fail ho toh drop-scheduler ke
         * saath runtime laut-ta hai aur error record rehta hai.
         */
        fun bind(
            teams: TeamsPlatformSettings?,
            graphClientFactory: () -> MicrosoftGraphClient,
            store: TeamsPipelineStore,
            teamsSender: TeamsSummarySink? = null,
            notionWriter: TeamsSummarySink? = null,
            linearWriter: TeamsSummarySink? = null,
            transcribeFn: TeamsTranscriber = UnavailableTeamsTranscriber,
            summaryLlm: TeamsSummaryLlm? = null,
        ): TeamsPipelineRuntime {
            val pipelineConfigJson = buildTeamsPipelineRuntimeConfig(teams)
            val delivery = pipelineConfigJson["teams_delivery"] as? JsonObject
            val sender = if (
                teams != null && teams.enabled &&
                (delivery?.get("enabled").teamsTruthy())
            ) {
                teamsSender
            } else {
                null
            }
            return try {
                TeamsPipelineRuntime(
                    pipeline = TeamsMeetingPipeline(
                        graphClient = graphClientFactory(),
                        store = store,
                        config = TeamsPipelineConfig.fromJson(pipelineConfigJson),
                        transcribeFn = transcribeFn,
                        notionWriter = notionWriter,
                        linearWriter = linearWriter,
                        teamsSender = sender,
                        summaryLlm = summaryLlm,
                    ),
                    error = null,
                )
            } catch (exc: Exception) {
                Log.w(
                    TEAMS_RUNTIME_TAG,
                    "Teams pipeline runtime unavailable: ${exc.message}. " +
                        "Notifications will ack cleanly without piling up unbound.",
                )
                TeamsPipelineRuntime(pipeline = null, error = exc.message)
            }
        }
    }
}

/** Store file ka default sthan: app home dir (asal get_hermes_home ka Android roop). */
fun teamsPipelineStoreIn(homeDir: File, configuredPath: String? = null): TeamsPipelineStore =
    TeamsPipelineStore(resolveTeamsPipelineStoreFile(configuredPath = configuredPath, homeDir = homeDir))

/** Runtime config ka woh hissa jo validate/ops ko chahiye — chhota sahayak. */
fun teamsRuntimeConfigSummary(pipelineConfig: JsonObject): JsonObject = buildJsonObject {
    put("has_notion", pipelineConfig["notion"] is JsonObject)
    put("has_linear", pipelineConfig["linear"] is JsonObject)
    put("has_teams_delivery", pipelineConfig["teams_delivery"] is JsonObject)
}
