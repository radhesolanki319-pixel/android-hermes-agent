package com.hermes.agent.plugins.teamspipeline

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

// Teams pipeline models — asal `plugins/teams_pipeline/models.py` ka Android roop.
//
// Python dataclasses JSON dicts me rehte hain; yahan har model ke paas
// fromJson/toJson hai jo wahi snake_case keys padhta/likhta hai (kuch keys ke
// camelCase aliases ke saath, bilkul asal `_pick` jaisa). toJson None, khaali
// list aur khaali dict values chhod deta hai — asal `to_dict` jaisa hi.

private val TEAMS_Z_FORMAT: DateTimeFormatter = DateTimeFormatterBuilder()
    .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 6, true)
    .appendLiteral('Z')
    .toFormatter()

/** ISO-8601 parse: `Z` aur offset dono chalte hain; offset na ho toh UTC mana jata hai. */
fun teamsParseDateTimeText(text: String?): Instant? {
    val raw = text?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val normalized = if (raw.endsWith("Z")) raw.dropLast(1) + "+00:00" else raw
    return try {
        OffsetDateTime.parse(normalized).toInstant()
    } catch (e: Exception) {
        try {
            LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC)
        } catch (e2: Exception) {
            LocalDate.parse(normalized).atStartOfDay().toInstant(ZoneOffset.UTC)
        }
    }
}

fun teamsParseDateTime(value: JsonElement?): Instant? {
    if (value == null || value is JsonNull) return null
    val text = (value as? JsonPrimitive)?.contentOrNull ?: return null
    return teamsParseDateTimeText(text)
}

/** UTC ISO string `Z` suffix ke saath (asal `_serialize_datetime`). */
fun teamsSerializeDateTime(value: Instant?): String? {
    if (value == null) return null
    val micros = Instant.ofEpochSecond(value.epochSecond, (value.nano / 1000) * 1000L)
    return TEAMS_Z_FORMAT.format(micros.atOffset(ZoneOffset.UTC))
}

/** snake_case naam ka camelCase roop (asal `_camel`). */
internal fun teamsCamel(name: String): String {
    val parts = name.split("_")
    if (parts.size == 1) return name
    return parts.first() + parts.drop(1).joinToString("") { part ->
        part.replaceFirstChar { ch -> ch.uppercaseChar() }
    }
}

/** Python ki truthiness: null, "", 0, false, khaali list/dict — sab falsy. */
internal fun JsonElement?.teamsTruthy(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonPrimitive -> when {
        isString -> content.isNotEmpty()
        booleanOrNull != null -> booleanOrNull == true
        else -> (doubleOrNull ?: 0.0) != 0.0
    }
    is JsonArray -> isNotEmpty()
    is JsonObject -> isNotEmpty()
}

/** Asal `_pick`: pehli truthy value, warna aakhri key ki value (chahe falsy hi kyun na ho). */
internal fun JsonObject.teamsPick(vararg keys: String): JsonElement? {
    for (key in keys) {
        val value = this[key]
        if (value.teamsTruthy()) return value
    }
    return this[keys.last()]
}

internal fun JsonElement?.teamsString(): String =
    ((this as? JsonPrimitive)?.contentOrNull ?: "").trim()

internal fun JsonElement?.teamsStringOrNull(): String? =
    if (this is JsonPrimitive && isString) content else null

internal fun JsonElement?.teamsStringList(): List<String> {
    if (this !is JsonArray) return emptyList()
    return map { element -> (element as? JsonPrimitive)?.contentOrNull ?: element.toString() }
}

internal fun JsonElement?.teamsObject(): JsonObject =
    if (this is JsonObject) this else JsonObject(emptyMap())

internal fun JsonElement?.teamsLong(): Long? {
    if (this !is JsonPrimitive) return null
    longOrNull?.let { return it }
    return contentOrNull?.toLongOrNull()
}

/** toJson ke liye: null / khaali list / khaali dict values rakhe hi nahi jate. */
internal fun MutableMap<String, JsonElement>.teamsPut(key: String, value: JsonElement?) {
    if (value == null || value is JsonNull) return
    if (value is JsonArray && value.isEmpty()) return
    if (value is JsonObject && value.isEmpty()) return
    this[key] = value
}

internal fun MutableMap<String, JsonElement>.teamsPutString(key: String, value: String?) {
    teamsPut(key, value?.let { JsonPrimitive(it) })
}

internal fun MutableMap<String, JsonElement>.teamsPutDateTime(key: String, value: Instant?) {
    teamsPutString(key, teamsSerializeDateTime(value))
}

internal fun MutableMap<String, JsonElement>.teamsPutStringList(key: String, values: List<String>) {
    teamsPut(key, JsonArray(values.map { JsonPrimitive(it) }))
}

private fun requireTeamsField(model: String, field: String, value: String) {
    if (value.isBlank()) throw IllegalArgumentException("$model.$field is required.")
}

/** Asal `GraphSubscription` — Graph change-notification subscription ka record. */
data class GraphSubscription(
    val subscriptionId: String,
    val resource: String,
    val changeType: String,
    val notificationUrl: String,
    val expirationDatetime: Instant,
    val clientState: String? = null,
    val latestRenewalAt: Instant? = null,
    val status: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        val out = mutableMapOf<String, JsonElement>()
        out.teamsPutString("subscription_id", subscriptionId)
        out.teamsPutString("resource", resource)
        out.teamsPutString("change_type", changeType)
        out.teamsPutString("notification_url", notificationUrl)
        out.teamsPutDateTime("expiration_datetime", expirationDatetime)
        out.teamsPutString("client_state", clientState)
        out.teamsPutDateTime("latest_renewal_at", latestRenewalAt)
        out.teamsPutString("status", status)
        out.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        fun fromJson(payload: JsonObject): GraphSubscription {
            val subscriptionId = payload.teamsPick("subscription_id", "id").teamsString()
            val resource = payload.teamsPick("resource", teamsCamel("resource")).teamsString()
            val changeType = payload.teamsPick("change_type", "changeType").teamsString()
            val notificationUrl = payload.teamsPick("notification_url", "notificationUrl").teamsString()
            requireTeamsField("GraphSubscription", "subscription_id", subscriptionId)
            requireTeamsField("GraphSubscription", "resource", resource)
            requireTeamsField("GraphSubscription", "change_type", changeType)
            requireTeamsField("GraphSubscription", "notification_url", notificationUrl)
            val expiration = teamsParseDateTime(payload.teamsPick("expiration_datetime", "expirationDateTime"))
                ?: throw IllegalArgumentException("GraphSubscription.expiration_datetime is required.")
            return GraphSubscription(
                subscriptionId = subscriptionId,
                resource = resource,
                changeType = changeType,
                notificationUrl = notificationUrl,
                expirationDatetime = expiration,
                clientState = payload.teamsPick("client_state", "clientState").teamsStringOrNull(),
                latestRenewalAt = teamsParseDateTime(payload.teamsPick("latest_renewal_at", "latestRenewalAt")),
                status = payload.teamsPick("status", "status").teamsStringOrNull(),
            )
        }
    }
}

/** Asal `TeamsMeetingRef` — ek Teams online meeting ka sandarbh. */
data class TeamsMeetingRef(
    val meetingId: String,
    val organizerUserId: String? = null,
    val joinWebUrl: String? = null,
    val calendarEventId: String? = null,
    val threadId: String? = null,
    val tenantId: String? = null,
    val metadata: Map<String, JsonElement> = emptyMap(),
) {
    fun toJson(): JsonObject = buildJsonObject {
        val out = mutableMapOf<String, JsonElement>()
        out.teamsPutString("meeting_id", meetingId)
        out.teamsPutString("organizer_user_id", organizerUserId)
        out.teamsPutString("join_web_url", joinWebUrl)
        out.teamsPutString("calendar_event_id", calendarEventId)
        out.teamsPutString("thread_id", threadId)
        out.teamsPutString("tenant_id", tenantId)
        out.teamsPut("metadata", JsonObject(metadata))
        out.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        fun fromJson(payload: JsonObject): TeamsMeetingRef {
            val meetingId = payload.teamsPick("meeting_id", "id").teamsString()
            requireTeamsField("TeamsMeetingRef", "meeting_id", meetingId)
            return TeamsMeetingRef(
                meetingId = meetingId,
                organizerUserId = payload.teamsPick("organizer_user_id", "organizerUserId").teamsStringOrNull(),
                joinWebUrl = payload.teamsPick("join_web_url", "joinWebUrl").teamsStringOrNull(),
                calendarEventId = payload.teamsPick("calendar_event_id", "calendarEventId").teamsStringOrNull(),
                threadId = payload.teamsPick("thread_id", "threadId").teamsStringOrNull(),
                tenantId = payload.teamsPick("tenant_id", "tenantId").teamsStringOrNull(),
                metadata = payload.teamsPick("metadata", "metadata").teamsObject(),
            )
        }
    }
}

/** Asal `MeetingArtifact` — transcript / recording / call_record me se ek. */
data class MeetingArtifact(
    val artifactType: String,
    val artifactId: String,
    val displayName: String? = null,
    val contentType: String? = null,
    val sourceUrl: String? = null,
    val downloadUrl: String? = null,
    val createdAt: Instant? = null,
    val availableAt: Instant? = null,
    val sizeBytes: Long? = null,
    val metadata: Map<String, JsonElement> = emptyMap(),
) {
    init {
        if (artifactType !in ARTIFACT_TYPES) {
            throw IllegalArgumentException("MeetingArtifact.artifact_type must be transcript, recording, or call_record.")
        }
        requireTeamsField("MeetingArtifact", "artifact_id", artifactId)
    }

    fun toJson(): JsonObject = buildJsonObject {
        val out = mutableMapOf<String, JsonElement>()
        out.teamsPutString("artifact_type", artifactType)
        out.teamsPutString("artifact_id", artifactId)
        out.teamsPutString("display_name", displayName)
        out.teamsPutString("content_type", contentType)
        out.teamsPutString("source_url", sourceUrl)
        out.teamsPutString("download_url", downloadUrl)
        out.teamsPutDateTime("created_at", createdAt)
        out.teamsPutDateTime("available_at", availableAt)
        sizeBytes?.let { out.teamsPut("size_bytes", JsonPrimitive(it)) }
        out.teamsPut("metadata", JsonObject(metadata))
        out.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        val ARTIFACT_TYPES = setOf("transcript", "recording", "call_record")

        fun fromJson(payload: JsonObject): MeetingArtifact {
            val artifactId = payload.teamsPick("artifact_id", "id").teamsString()
            return MeetingArtifact(
                artifactType = payload.teamsPick("artifact_type", "artifactType").teamsStringOrNull() ?: "",
                artifactId = artifactId,
                displayName = payload.teamsPick("display_name", "displayName", "name").teamsStringOrNull(),
                contentType = payload.teamsPick("content_type", "contentType").teamsStringOrNull(),
                sourceUrl = payload.teamsPick("source_url", "sourceUrl", "webUrl").teamsStringOrNull(),
                downloadUrl = payload.teamsPick(
                    "download_url", "downloadUrl", "@microsoft.graph.downloadUrl",
                ).teamsStringOrNull(),
                createdAt = teamsParseDateTime(payload.teamsPick("created_at", "createdDateTime")),
                availableAt = teamsParseDateTime(
                    payload.teamsPick("available_at", "availableDateTime", "lastModifiedDateTime"),
                ),
                sizeBytes = payload.teamsPick("size_bytes", "size").teamsLong(),
                metadata = payload.teamsPick("metadata", "metadata").teamsObject(),
            )
        }
    }
}

/** Asal `TeamsMeetingSummaryPayload` — pipeline ka antim summary payload. */
data class TeamsMeetingSummaryPayload(
    val meetingRef: TeamsMeetingRef,
    val title: String? = null,
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val participants: List<String> = emptyList(),
    val transcriptText: String? = null,
    val summary: String? = null,
    val keyDecisions: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val risks: List<String> = emptyList(),
    val callMetrics: Map<String, JsonElement> = emptyMap(),
    val sourceArtifacts: List<MeetingArtifact> = emptyList(),
    val confidence: String? = null,
    val confidenceNotes: String? = null,
    val notionTarget: String? = null,
    val linearTarget: String? = null,
    val teamsTarget: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        val out = mutableMapOf<String, JsonElement>()
        out.teamsPut("meeting_ref", meetingRef.toJson())
        out.teamsPutString("title", title)
        out.teamsPutDateTime("start_time", startTime)
        out.teamsPutDateTime("end_time", endTime)
        out.teamsPutStringList("participants", participants)
        out.teamsPutString("transcript_text", transcriptText)
        out.teamsPutString("summary", summary)
        out.teamsPutStringList("key_decisions", keyDecisions)
        out.teamsPutStringList("action_items", actionItems)
        out.teamsPutStringList("risks", risks)
        out.teamsPut("call_metrics", JsonObject(callMetrics))
        out.teamsPut(
            "source_artifacts",
            JsonArray(sourceArtifacts.map { it.toJson() }),
        )
        out.teamsPutString("confidence", confidence)
        out.teamsPutString("confidence_notes", confidenceNotes)
        out.teamsPutString("notion_target", notionTarget)
        out.teamsPutString("linear_target", linearTarget)
        out.teamsPutString("teams_target", teamsTarget)
        out.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        fun fromJson(payload: JsonObject): TeamsMeetingSummaryPayload {
            // meeting_ref lazmi hai: key na ho toh aadha payload nahi banta (asal KeyError).
            if (!payload.containsKey("meeting_ref")) throw NoSuchElementException("meeting_ref")
            val meetingRefRaw = payload["meeting_ref"]
            val meetingRef = TeamsMeetingRef.fromJson(meetingRefRaw.teamsObject())
            val artifactsRaw = payload.teamsPick("source_artifacts")
            val artifacts = if (artifactsRaw is JsonArray) {
                artifactsRaw.map { MeetingArtifact.fromJson(it.teamsObject()) }
            } else {
                emptyList()
            }
            return TeamsMeetingSummaryPayload(
                meetingRef = meetingRef,
                title = payload.teamsPick("title", "title").teamsStringOrNull(),
                startTime = teamsParseDateTime(payload.teamsPick("start_time", "startTime")),
                endTime = teamsParseDateTime(payload.teamsPick("end_time", "endTime")),
                participants = payload.teamsPick("participants", "participants").teamsStringList(),
                transcriptText = payload.teamsPick("transcript_text", "transcriptText").teamsStringOrNull(),
                summary = payload.teamsPick("summary", "summary").teamsStringOrNull(),
                keyDecisions = payload.teamsPick("key_decisions", "keyDecisions").teamsStringList(),
                actionItems = payload.teamsPick("action_items", "actionItems").teamsStringList(),
                risks = payload.teamsPick("risks", "risks").teamsStringList(),
                callMetrics = payload.teamsPick("call_metrics", "callMetrics").teamsObject(),
                sourceArtifacts = artifacts,
                confidence = payload.teamsPick("confidence", "confidence").teamsStringOrNull(),
                confidenceNotes = payload.teamsPick("confidence_notes", "confidenceNotes").teamsStringOrNull(),
                notionTarget = payload.teamsPick("notion_target", "notionTarget").teamsStringOrNull(),
                linearTarget = payload.teamsPick("linear_target", "linearTarget").teamsStringOrNull(),
                teamsTarget = payload.teamsPick("teams_target", "teamsTarget").teamsStringOrNull(),
            )
        }
    }
}

/** Asal `TeamsMeetingPipelineJob` — durable pipeline job ki halat. */
data class TeamsMeetingPipelineJob(
    val jobId: String,
    val eventId: String,
    val sourceEventType: String,
    val dedupeKey: String,
    val status: String,
    val retryCount: Int = 0,
    val createdAt: Instant? = null,
    val updatedAt: Instant? = null,
    val meetingRef: TeamsMeetingRef? = null,
    val selectedArtifactStrategy: String? = null,
    val summaryPayload: TeamsMeetingSummaryPayload? = null,
    val errorInfo: Map<String, JsonElement> = emptyMap(),
) {
    init {
        requireTeamsField("TeamsMeetingPipelineJob", "job_id", jobId)
        requireTeamsField("TeamsMeetingPipelineJob", "event_id", eventId)
        requireTeamsField("TeamsMeetingPipelineJob", "source_event_type", sourceEventType)
        requireTeamsField("TeamsMeetingPipelineJob", "dedupe_key", dedupeKey)
        requireTeamsField("TeamsMeetingPipelineJob", "status", status)
    }

    fun toJson(): JsonObject = buildJsonObject {
        val out = mutableMapOf<String, JsonElement>()
        out.teamsPutString("job_id", jobId)
        out.teamsPutString("event_id", eventId)
        out.teamsPutString("source_event_type", sourceEventType)
        out.teamsPutString("dedupe_key", dedupeKey)
        out.teamsPutString("status", status)
        out.teamsPut("retry_count", JsonPrimitive(retryCount))
        out.teamsPutDateTime("created_at", createdAt)
        out.teamsPutDateTime("updated_at", updatedAt)
        meetingRef?.let { out.teamsPut("meeting_ref", it.toJson()) }
        out.teamsPutString("selected_artifact_strategy", selectedArtifactStrategy)
        summaryPayload?.let { out.teamsPut("summary_payload", it.toJson()) }
        out.teamsPut("error_info", JsonObject(errorInfo))
        out.forEach { (k, v) -> put(k, v) }
    }

    companion object {
        fun fromJson(payload: JsonObject): TeamsMeetingPipelineJob {
            val retryRaw = payload.teamsPick("retry_count", "retryCount")
            val retryCount = if (retryRaw.teamsTruthy()) retryRaw.teamsLong()?.toInt() ?: 0 else 0
            val meetingRefRaw = payload.teamsPick("meeting_ref", "meetingRef")
            val summaryRaw = payload.teamsPick("summary_payload", "summaryPayload")
            return TeamsMeetingPipelineJob(
                jobId = payload.teamsPick("job_id", "jobId").teamsString(),
                eventId = payload.teamsPick("event_id", "eventId").teamsString(),
                sourceEventType = payload.teamsPick("source_event_type", "sourceEventType").teamsString(),
                dedupeKey = payload.teamsPick("dedupe_key", "dedupeKey").teamsString(),
                status = payload.teamsPick("status", "status").teamsString(),
                retryCount = retryCount,
                createdAt = teamsParseDateTime(payload.teamsPick("created_at", "createdAt")),
                updatedAt = teamsParseDateTime(payload.teamsPick("updated_at", "updatedAt")),
                meetingRef = if (meetingRefRaw.teamsTruthy()) {
                    TeamsMeetingRef.fromJson(meetingRefRaw.teamsObject())
                } else {
                    null
                },
                selectedArtifactStrategy = payload.teamsPick(
                    "selected_artifact_strategy", "selectedArtifactStrategy",
                ).teamsStringOrNull(),
                summaryPayload = if (summaryRaw.teamsTruthy()) {
                    TeamsMeetingSummaryPayload.fromJson(summaryRaw.teamsObject())
                } else {
                    null
                },
                errorInfo = payload.teamsPick("error_info", "errorInfo").teamsObject(),
            )
        }
    }
}
