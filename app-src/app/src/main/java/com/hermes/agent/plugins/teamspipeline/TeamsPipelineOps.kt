package com.hermes.agent.plugins.teamspipeline

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// Teams pipeline operator operations — asal `plugins/teams_pipeline/cli.py`
// ka Android roop. Asal me yeh terminal CLI hai (`hermes teams-pipeline ...`);
// phone par terminal nahi, isliye har subcommand ek function hai jo
// structured natija (JsonObject) deta hai — app ki UI / agent inhe bulayegi.
// Bartav aur jaanch asal CLI jaisi hi hai.

// Graph sirf artifact/callRecord collections par "created" bhejta hai; meetings par "updated".
private val TEAMS_CREATED_RESOURCE_PREFIXES = listOf(
    "communications/onlinemeetings/getalltranscripts",
    "communications/onlinemeetings/getallrecordings",
    "communications/callrecords",
)

/** Asal `_default_change_type_for_resource`. */
fun teamsDefaultChangeTypeForResource(resource: String): String {
    val normalized = resource.trim().lowercase()
    return if (TEAMS_CREATED_RESOURCE_PREFIXES.any { normalized.startsWith(it) }) "created" else "updated"
}

/** Job ka compact roop: transcript pura nahi, sirf 240 akshar ki jhalak (asal `_compact_job`). */
fun teamsCompactJob(job: JsonObject): JsonObject {
    val out = LinkedHashMap<String, JsonElement>()
    out.putAll(job)
    val summary = job["summary_payload"] as? JsonObject
    if (summary == null) {
        out["summary_payload"] = JsonNull
        return JsonObject(out)
    }
    val compactSummary = LinkedHashMap<String, JsonElement>()
    compactSummary.putAll(summary)
    val transcript = (summary["transcript_text"] as? JsonPrimitive)?.contentOrNull
    compactSummary.remove("transcript_text")
    if (transcript != null) {
        compactSummary["transcript_preview"] = JsonPrimitive(transcript.take(240))
    }
    out["summary_payload"] = if (compactSummary.isEmpty()) JsonNull else JsonObject(compactSummary)
    return JsonObject(out)
}

object TeamsPipelineOps {

    /** `list [--status S] [--limit N]` — taaza jobs pehle; limit 1..100 me bandha. */
    suspend fun listJobs(
        store: TeamsPipelineStore,
        status: String? = null,
        limit: Int = 20,
    ): JsonObject {
        var jobs = store.listJobs().values.toList()
        val statusFilter = status?.trim()?.lowercase().orEmpty()
        if (statusFilter.isNotEmpty()) {
            jobs = jobs.filter { job ->
                ((job["status"] as? JsonPrimitive)?.contentOrNull ?: "").lowercase() == statusFilter
            }
        }
        jobs = jobs.sortedByDescending { job ->
            (job["updated_at"] as? JsonPrimitive)?.contentOrNull ?: ""
        }
        val clamped = limit.coerceIn(1, 100)
        val records = jobs.take(clamped).map { job ->
            buildJsonObject {
                val jobId = (job["job_id"] as? JsonPrimitive)?.contentOrNull
                if (jobId != null) put("job_id", jobId) else put("job_id", JsonNull)
                val status = (job["status"] as? JsonPrimitive)?.contentOrNull
                if (status != null) put("status", status) else put("status", JsonNull)
                val meetingRef = job["meeting_ref"] as? JsonObject
                put(
                    "meeting",
                    (meetingRef?.get("meeting_id") as? JsonPrimitive)?.contentOrNull ?: "unknown",
                )
                val strategy = (job["selected_artifact_strategy"] as? JsonPrimitive)?.contentOrNull
                if (strategy != null) put("strategy", strategy) else put("strategy", JsonNull)
                val updated = (job["updated_at"] as? JsonPrimitive)?.contentOrNull
                if (updated != null) put("updated", updated) else put("updated", JsonNull)
                put("error", job["error_info"] ?: JsonNull)
            }
        }
        return buildJsonObject {
            put("count", records.size)
            put("jobs", JsonArray(records))
        }
    }

    /** `show JOB_ID` — job na mile toh null (asal "Unknown job" chhapta hai). */
    suspend fun showJob(store: TeamsPipelineStore, jobId: String): JsonObject? {
        val job = store.getJob(jobId.trim()) ?: return null
        return teamsCompactJob(job)
    }

    /** `run JOB_ID` (alias replay) — stored job dobara chalata hai. */
    suspend fun replayJob(pipeline: TeamsMeetingPipeline, jobId: String): JsonObject {
        val job = pipeline.runJob(jobId.trim())
        return teamsCompactJob(job.toJson())
    }

    /** `fetch` — meeting artifacts ka dry-run resolution. */
    suspend fun fetchMeeting(
        client: MicrosoftGraphClient,
        meetingId: String? = null,
        joinWebUrl: String? = null,
        tenantId: String? = null,
        organizerUserId: String? = null,
        callRecordId: String? = null,
    ): JsonObject {
        val meetingRef = resolveMeetingReference(
            client,
            meetingId = meetingId?.trim()?.ifEmpty { null },
            joinWebUrl = joinWebUrl?.trim()?.ifEmpty { null },
            tenantId = tenantId?.trim()?.ifEmpty { null },
            organizerUserId = organizerUserId?.trim()?.ifEmpty { null },
        )
        val (transcriptArtifact, transcriptText) = fetchPreferredTranscriptText(client, meetingRef)
        val recordings = listRecordingArtifacts(client, meetingRef)
        val callRecord = enrichMeetingWithCallRecord(
            client, meetingRef, callRecordId = callRecordId?.trim()?.ifEmpty { null },
        )
        return buildJsonObject {
            put("meeting_ref", meetingRef.toJson())
            put("transcript_available", transcriptArtifact != null && transcriptText != null)
            if (transcriptArtifact != null) {
                put("transcript_artifact", transcriptArtifact.toJson())
            } else {
                put("transcript_artifact", JsonNull)
            }
            val preview = transcriptText?.take(240)
            if (!preview.isNullOrEmpty()) put("transcript_preview", preview) else put("transcript_preview", JsonNull)
            put("recording_count", recordings.size)
            put("recordings", JsonArray(recordings.take(5).map { it.toJson() }))
            if (callRecord != null) put("call_record", callRecord.toJson()) else put("call_record", JsonNull)
        }
    }

    /** `subscriptions` — remote list ko store me sync karke lautaata hai. */
    suspend fun listRemoteSubscriptions(
        client: MicrosoftGraphClient,
        store: TeamsPipelineStore,
    ): JsonObject {
        val subscriptions = client.collectPaginated("/subscriptions")
        val records = mutableListOf<JsonObject>()
        for (element in subscriptions) {
            val sub = element as? JsonObject ?: continue
            try {
                syncGraphSubscriptionRecord(store, sub, status = "active")
            } catch (exc: Exception) {
                // Asal CLI bhi sync fail hone par subscription dikhata rehta hai.
            }
            records += buildJsonObject {
                put("id", (sub["id"] as? JsonPrimitive)?.contentOrNull ?: "unknown")
                put("resource", (sub["resource"] as? JsonPrimitive)?.contentOrNull ?: "unknown")
                put("changeType", (sub["changeType"] as? JsonPrimitive)?.contentOrNull ?: "unknown")
                val expires = (sub["expirationDateTime"] as? JsonPrimitive)?.contentOrNull
                if (expires != null) put("expires", expires) else put("expires", JsonNull)
                val notify = (sub["notificationUrl"] as? JsonPrimitive)?.contentOrNull
                if (notify != null) put("notify", notify) else put("notify", JsonNull)
            }
        }
        return buildJsonObject {
            put("count", records.size)
            put("subscriptions", JsonArray(records))
        }
    }

    /** `subscribe` — nayi Graph subscription banata hai aur store me sync karta hai. */
    suspend fun subscribe(
        client: MicrosoftGraphClient,
        store: TeamsPipelineStore,
        resource: String,
        notificationUrl: String,
        changeType: String? = null,
        expiration: String? = null,
        clientState: String? = null,
        lifecycleNotificationUrl: String? = null,
        latestSupportedTlsVersion: String? = null,
    ): JsonObject {
        val payload = buildJsonObject {
            put(
                "changeType",
                changeType?.trim()?.ifEmpty { null } ?: teamsDefaultChangeTypeForResource(resource),
            )
            put("notificationUrl", notificationUrl.trim())
            put("resource", resource.trim())
            put("expirationDateTime", expiration?.trim()?.ifEmpty { null } ?: teamsUtcTimestamp(1))
            put("latestSupportedTlsVersion", latestSupportedTlsVersion?.trim()?.ifEmpty { null } ?: "v1_2")
            clientState?.trim()?.ifEmpty { null }?.let { put("clientState", it) }
            lifecycleNotificationUrl?.trim()?.ifEmpty { null }?.let { put("lifecycleNotificationUrl", it) }
        }
        val result = client.postJson("/subscriptions", jsonBody = payload)
        val resultObject = result as? JsonObject ?: JsonObject(mapOf("value" to result))
        syncGraphSubscriptionRecord(store, resultObject, status = "active")
        return resultObject
    }

    /** `renew-subscription ID --expiration TS`. */
    suspend fun renewSubscription(
        client: MicrosoftGraphClient,
        store: TeamsPipelineStore,
        subscriptionId: String,
        expiration: String,
    ): JsonObject {
        val id = subscriptionId.trim()
        val result = client.patchJson(
            "/subscriptions/$id",
            jsonBody = buildJsonObject { put("expirationDateTime", expiration.trim()) },
        )
        val merged = LinkedHashMap<String, JsonElement>()
        merged["id"] = JsonPrimitive(id)
        if (result is JsonObject) merged.putAll(result)
        merged["expirationDateTime"] = JsonPrimitive(expiration.trim())
        val mergedObject = JsonObject(merged)
        syncGraphSubscriptionRecord(store, mergedObject, status = "active", renewed = true)
        return mergedObject
    }

    /** `delete-subscription ID` — Graph se hatao, store se bhi. */
    suspend fun deleteSubscription(
        client: MicrosoftGraphClient,
        store: TeamsPipelineStore,
        subscriptionId: String,
    ): JsonObject {
        val id = subscriptionId.trim()
        val result = client.delete("/subscriptions/$id")
        store.deleteSubscription(id)
        return buildJsonObject {
            put("subscription_id", id)
            put("result", result)
        }
    }

    /** `maintain-subscriptions` — subscriptions module wale function ka seedha roop. */
    suspend fun maintainSubscriptions(
        client: MicrosoftGraphClient,
        store: TeamsPipelineStore,
        renewWithinHours: Int = 24,
        extendHours: Int = 24,
        dryRun: Boolean = false,
        clientState: String? = null,
        configuredClientState: String? = null,
    ): JsonObject = maintainGraphSubscriptions(
        client = client,
        store = store,
        renewWithinHours = renewWithinHours,
        extendHours = extendHours,
        dryRun = dryRun,
        clientState = clientState,
        configuredClientState = configuredClientState,
    )

    /** `token-health [--force-refresh]` — token value kabhi nahi, sirf halat. */
    suspend fun tokenHealth(
        provider: MicrosoftGraphTokenProvider,
        forceRefresh: Boolean = false,
    ): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        out.putAll(provider.inspectTokenHealth())
        if (forceRefresh) {
            try {
                val token = provider.getAccessToken(forceRefresh = true)
                out["last_refresh_succeeded"] = JsonPrimitive(true)
                out["access_token_length"] = JsonPrimitive(token.length)
            } catch (exc: Exception) {
                out["last_refresh_succeeded"] = JsonPrimitive(false)
                out["refresh_error"] = JsonPrimitive(exc.message ?: "")
            }
        }
        return JsonObject(out)
    }

    /** `validate` ke inputs — asal CLI yeh gateway config + env se padhta hai. */
    data class ValidateInput(
        val graphConfigured: Map<String, Boolean>,
        val webhookEnabled: Boolean,
        val teamsEnabled: Boolean,
        val teamsExtra: JsonObject = JsonObject(emptyMap()),
        val teamsTokenPresent: Boolean = false,
        val teamsHomeChannelPresent: Boolean = false,
        val storePath: String = "",
        val storeStats: Map<String, Int> = emptyMap(),
    )

    /** `validate` — config snapshot ki jaanch; issues aur warnings alag. */
    fun validate(input: ValidateInput): JsonObject {
        val issues = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val teamsExtra = input.teamsExtra
        val teamsMode = (teamsExtra["delivery_mode"] as? JsonPrimitive)?.contentOrNull
            ?.trim()?.ifEmpty { null }
        val graphComplete = input.graphConfigured.values.all { it }
        if (!graphComplete) {
            issues += "Microsoft Graph app-only credentials are incomplete."
        }
        if (!input.webhookEnabled) {
            issues += "MSGRAPH_WEBHOOK_ENABLED is not enabled."
        }
        if (!input.teamsEnabled) {
            warnings += "Teams outbound delivery is disabled."
        } else if (teamsMode == "incoming_webhook") {
            val url = (teamsExtra["incoming_webhook_url"] as? JsonPrimitive)?.contentOrNull
            if (url.isNullOrEmpty()) {
                issues += "TEAMS_INCOMING_WEBHOOK_URL is required for incoming_webhook mode."
            }
        } else if (teamsMode == "graph") {
            val accessToken = (teamsExtra["access_token"] as? JsonPrimitive)?.contentOrNull
            if (!input.teamsTokenPresent && accessToken.isNullOrEmpty() && !graphComplete) {
                issues += "TEAMS_GRAPH_ACCESS_TOKEN or complete MSGRAPH_* app credentials is required for graph delivery mode."
            }
            val teamId = (teamsExtra["team_id"] as? JsonPrimitive)?.contentOrNull
            if (teamId.isNullOrEmpty()) {
                issues += "TEAMS_TEAM_ID is required for graph delivery mode."
            }
            val channelId = (teamsExtra["channel_id"] as? JsonPrimitive)?.contentOrNull
            val chatId = (teamsExtra["chat_id"] as? JsonPrimitive)?.contentOrNull
            if (channelId.isNullOrEmpty() && chatId.isNullOrEmpty() && !input.teamsHomeChannelPresent) {
                issues += "TEAMS_CHANNEL_ID is required for graph delivery mode."
            }
        } else {
            warnings += "TEAMS_DELIVERY_MODE is not set."
        }
        return buildJsonObject {
            put("ok", issues.isEmpty())
            put("issues", JsonArray(issues.map { JsonPrimitive(it) }))
            put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
            put("graph_config", buildJsonObject {
                for ((key, value) in input.graphConfigured) put(key, value)
            })
            put("webhook_enabled", input.webhookEnabled)
            put("teams_enabled", input.teamsEnabled)
            if (teamsMode != null) put("teams_delivery_mode", teamsMode) else put("teams_delivery_mode", JsonNull)
            put("store_path", input.storePath)
            put("store_stats", buildJsonObject {
                for ((key, value) in input.storeStats) put(key, value)
            })
        }
    }
}
