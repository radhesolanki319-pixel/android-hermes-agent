package com.hermes.agent.plugins.teamspipeline

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// Teams meeting helpers — asal `plugins/teams_pipeline/meetings.py` ka Android roop.
//
// Graph resource paths do shakal me aate hain: slash keys (users/{id}/...)
// aur quoted keys (users('{id}')/...) — isliye har regex me dono groups hain.

open class TeamsMeetingError(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

class TeamsMeetingNotFoundError(message: String) : TeamsMeetingError(message)

class TeamsMeetingArtifactNotFoundError(message: String) : TeamsMeetingError(message)

class TeamsMeetingPermissionError(message: String, cause: Throwable? = null) :
    TeamsMeetingError(message, cause)

private val USERS_MEETING_RE = Regex(
    """(?:^|/)users(?:\('([^']+)'\)|/([^/'()]+))/onlineMeetings(?:\('([^']+)'\)|/([^/'?]+))""",
    RegexOption.IGNORE_CASE,
)
private val COMM_MEETING_RE = Regex(
    """(?:^|/)communications/onlineMeetings(?:\('([^']+)'\)|/([^/'?]+))""",
    RegexOption.IGNORE_CASE,
)
private val TRANSCRIPT_RE = Regex(
    """/transcripts(?:\('([^']+)'\)|/([^/'?]+))""",
    RegexOption.IGNORE_CASE,
)
private val RECORDING_RE = Regex(
    """/recordings(?:\('([^']+)'\)|/([^/'?]+))""",
    RegexOption.IGNORE_CASE,
)

private val RESOURCE_SENTINELS = setOf("getalltranscripts", "getallrecordings", "transcripts", "recordings")

/** Graph id ke liye percent-encoding (asal `quote(..., safe='')`). */
internal fun teamsPercentEncode(value: String): String {
    val sb = StringBuilder()
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val ch = (byte.toInt() and 0xFF).toChar()
        if (ch.isLetterOrDigit() || ch in "_.-~") {
            sb.append(ch)
        } else {
            sb.append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
    }
    return sb.toString()
}

/** Asal `unquote`: %XX decode, `+` waisa ka waisa rehta hai. */
internal fun teamsPercentDecode(value: String): String {
    if (!value.contains('%')) return value
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch == '%' && i + 2 < value.length) {
            val hex = value.substring(i + 1, i + 3)
            val parsed = hex.toIntOrNull(16)
            if (parsed != null) {
                bytes.add(parsed.toByte())
                i += 3
                continue
            }
        }
        for (b in ch.toString().toByteArray(Charsets.UTF_8)) bytes.add(b)
        i++
    }
    return bytes.toByteArray().toString(Charsets.UTF_8)
}

private fun matchId(match: MatchResult?, vararg groups: Int): String? {
    if (match == null) return null
    for (group in groups) {
        val raw = match.groupValues.getOrNull(group)
        if (!raw.isNullOrEmpty()) {
            return teamsPercentDecode(raw).trim().ifEmpty { null }
        }
    }
    return null
}

/** Graph resource ya @odata.id se organizer, meeting aur artifact ids nikaalta hai. */
fun parseGraphMeetingResource(resource: String?): Map<String, String?> {
    val text = resource?.trim().orEmpty()
    val usersMatch = USERS_MEETING_RE.find(text)
    var meetingId = matchId(usersMatch, 3, 4) ?: matchId(COMM_MEETING_RE.find(text), 1, 2)
    if (meetingId != null && meetingId.lowercase() in RESOURCE_SENTINELS) meetingId = null
    return mapOf(
        "organizer_user_id" to matchId(usersMatch, 1, 2),
        "meeting_id" to meetingId,
        "transcript_id" to matchId(TRANSCRIPT_RE.find(text), 1, 2),
        "recording_id" to matchId(RECORDING_RE.find(text), 1, 2),
    )
}

/** True jab Graph id asal me callTranscript artifact ho, onlineMeeting na ho. */
fun looksLikeTranscriptId(value: String?, odataType: String? = null): Boolean {
    if ("calltranscript" in (odataType ?: "").lowercase()) return true
    val text = value ?: ""
    return "transcript" in text.lowercase() || "transcript" in decodedIdHint(text)
}

private fun decodedIdHint(value: String): String {
    val stripped = value.trim()
    if (stripped.length < 16) return ""
    val padded = stripped + "=".repeat((4 - stripped.length % 4) % 4)
    for (decoder in listOf(Base64.getUrlDecoder(), Base64.getDecoder())) {
        try {
            return String(decoder.decode(padded), Charsets.UTF_8).lowercase()
        } catch (e: IllegalArgumentException) {
            continue
        }
    }
    return ""
}

private fun meetingsCollection(organizerUserId: String?): String =
    if (!organizerUserId.isNullOrEmpty()) {
        "/users/${teamsPercentEncode(organizerUserId)}/onlineMeetings"
    } else {
        "/communications/onlineMeetings"
    }

private fun meetingPath(meetingRef: TeamsMeetingRef): String =
    "${meetingsCollection(meetingRef.organizerUserId)}/${teamsPercentEncode(meetingRef.meetingId)}"

private fun wrapGraphError(exc: MicrosoftGraphAPIError, missingMessage: String): TeamsMeetingError =
    when (exc.statusCode) {
        401, 403 -> TeamsMeetingPermissionError(exc.message ?: "Microsoft Graph permission error", exc)
        404 -> TeamsMeetingNotFoundError(missingMessage)
        else -> TeamsMeetingError(exc.message ?: "Microsoft Graph error", exc)
    }

private suspend fun <T> graphCall(missingMessage: String, block: suspend () -> T): T {
    try {
        return block()
    } catch (exc: MicrosoftGraphAPIError) {
        throw wrapGraphError(exc, missingMessage)
    }
}

private fun parseOrganizerUserId(payload: JsonObject): String? {
    val organizer = payload["organizer"] as? JsonObject ?: return null
    val identity = organizer["identity"] as? JsonObject ?: return null
    val user = identity["user"] as? JsonObject ?: return null
    return (user["id"] as? JsonPrimitive)?.contentOrNull
}

private fun normalizeMeetingRef(
    payload: JsonObject,
    tenantId: String? = null,
    organizerUserId: String? = null,
): TeamsMeetingRef {
    val metadata = LinkedHashMap<String, JsonElement>()
    for (key in listOf("subject", "startDateTime", "endDateTime", "createdDateTime", "participants")) {
        val value = payload[key]
        if (value != null && value !is JsonNull) metadata[key] = value
    }
    val chat = payload["chatInfo"] as? JsonObject
    val threadId = (chat?.get("threadId") as? JsonPrimitive)?.contentOrNull
        ?: (payload["threadId"] as? JsonPrimitive)?.contentOrNull
    return TeamsMeetingRef(
        meetingId = (payload["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
        organizerUserId = organizerUserId ?: parseOrganizerUserId(payload),
        joinWebUrl = (payload["joinWebUrl"] as? JsonPrimitive)?.contentOrNull,
        calendarEventId = (payload["calendarEventId"] as? JsonPrimitive)?.contentOrNull,
        threadId = threadId,
        tenantId = tenantId ?: (payload["tenantId"] as? JsonPrimitive)?.contentOrNull,
        metadata = metadata,
    )
}

private fun normalizeArtifact(artifactType: String, payload: JsonObject): MeetingArtifact {
    val downloadUrl = (payload["@microsoft.graph.downloadUrl"] as? JsonPrimitive)?.contentOrNull
        ?: (payload["downloadUrl"] as? JsonPrimitive)?.contentOrNull
        ?: (payload["recordingContentUrl"] as? JsonPrimitive)?.contentOrNull
        ?: (payload["transcriptContentUrl"] as? JsonPrimitive)?.contentOrNull
    return MeetingArtifact(
        artifactType = artifactType,
        artifactId = (payload["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
        displayName = (payload["displayName"] as? JsonPrimitive)?.contentOrNull
            ?: (payload["name"] as? JsonPrimitive)?.contentOrNull,
        contentType = (payload["contentType"] as? JsonPrimitive)?.contentOrNull
            ?: (payload["fileMimeType"] as? JsonPrimitive)?.contentOrNull,
        sourceUrl = (payload["webUrl"] as? JsonPrimitive)?.contentOrNull
            ?: (payload["contentUrl"] as? JsonPrimitive)?.contentOrNull,
        downloadUrl = downloadUrl,
        createdAt = teamsParseDateTime(payload["createdDateTime"]),
        availableAt = teamsParseDateTime(payload["lastModifiedDateTime"])
            ?: teamsParseDateTime(payload["meetingEndDateTime"]),
        sizeBytes = payload["size"].teamsLong(),
        metadata = payload,
    )
}

/**
 * Meeting ko Graph se resolve karta hai: id se seedha GET, ya join URL se
 * $filter lookup. Transcript id ko meeting id bana kar GET karne se saaf
 * mana karta hai (asal ki khaas hifazat).
 */
suspend fun resolveMeetingReference(
    client: MicrosoftGraphClient,
    meetingId: String? = null,
    joinWebUrl: String? = null,
    tenantId: String? = null,
    organizerUserId: String? = null,
): TeamsMeetingRef {
    var effectiveMeetingId = meetingId
    if (!effectiveMeetingId.isNullOrEmpty() && looksLikeTranscriptId(effectiveMeetingId)) {
        if (joinWebUrl.isNullOrEmpty()) {
            throw TeamsMeetingError(
                "Refusing to GET /communications/onlineMeetings/{id} with a transcript id. " +
                    "Graph v1.0 does not support that id format; use the organizer-scoped meeting " +
                    "id from the notification @odata.id, or a join URL.",
            )
        }
        effectiveMeetingId = null
    }
    val collection = meetingsCollection(organizerUserId)
    val payload: JsonObject
    if (!effectiveMeetingId.isNullOrEmpty()) {
        val missing = "Teams meeting not found: $effectiveMeetingId"
        val raw = graphCall(missing) {
            client.getJson("$collection/${teamsPercentEncode(effectiveMeetingId)}")
        }
        val obj = raw as? JsonObject
        val id = (obj?.get("id") as? JsonPrimitive)?.contentOrNull
        if (obj == null || id.isNullOrEmpty()) throw TeamsMeetingNotFoundError(missing)
        payload = obj
    } else if (!joinWebUrl.isNullOrEmpty()) {
        val missing = "Teams meeting not found for join URL: $joinWebUrl"
        val filter = "JoinWebUrl eq '${joinWebUrl.replace("'", "''")}'"
        val raw = graphCall(missing) {
            client.getJson(collection, params = mapOf("\$filter" to filter))
        }
        val values = (raw as? JsonObject)?.get("value") as? JsonArray
        if (values == null || values.isEmpty()) throw TeamsMeetingNotFoundError(missing)
        payload = values.first() as? JsonObject ?: throw TeamsMeetingNotFoundError(missing)
    } else {
        throw IllegalArgumentException("Either meeting_id or join_web_url is required.")
    }
    return normalizeMeetingRef(payload, tenantId = tenantId, organizerUserId = organizerUserId)
}

private suspend fun listArtifacts(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    artifactType: String,
): List<MeetingArtifact> {
    val collection = "${artifactType}s"
    val payloads = graphCall("No $collection found for Teams meeting ${meetingRef.meetingId}") {
        client.collectPaginated("${meetingPath(meetingRef)}/$collection")
    }
    return payloads.mapNotNull { payload ->
        (payload as? JsonObject)?.let { normalizeArtifact(artifactType, it) }
    }
}

suspend fun listTranscriptArtifacts(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
): List<MeetingArtifact> = listArtifacts(client, meetingRef, "transcript")

suspend fun listRecordingArtifacts(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
): List<MeetingArtifact> = listArtifacts(client, meetingRef, "recording")

private fun transcriptSortKey(artifact: MeetingArtifact): Triple<Int, Int, java.time.Instant> {
    val status = (artifact.metadata["status"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: ""
    val hasDownload = if (!artifact.downloadUrl.isNullOrEmpty() || !artifact.sourceUrl.isNullOrEmpty()) 1 else 0
    val isCompleted = if (status in setOf("available", "completed", "succeeded")) 1 else 0
    val stamp = artifact.availableAt ?: artifact.createdAt ?: java.time.Instant.MIN
    return Triple(isCompleted, hasDownload, stamp)
}

/** Sabse achha transcript chunata hai: completed, downloadable, sabse naya — isi kram me. */
fun selectPreferredTranscript(candidates: List<MeetingArtifact>): MeetingArtifact? {
    val transcripts = candidates.filter { it.artifactType == "transcript" }
    if (transcripts.isEmpty()) return null
    return transcripts.maxWithOrNull(
        compareBy<MeetingArtifact> { transcriptSortKey(it).first }
            .thenBy { transcriptSortKey(it).second }
            .thenBy { transcriptSortKey(it).third },
    )
}

private suspend fun downloadArtifact(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    artifact: MeetingArtifact,
    destination: File,
    kind: String,
    headers: Map<String, String>? = null,
): JsonObject {
    val path = artifact.downloadUrl
        ?: "${meetingPath(meetingRef)}/${kind}s/${teamsPercentEncode(artifact.artifactId)}/content"
    return graphCall("${kind.replaceFirstChar { it.uppercaseChar() }} ${artifact.artifactId} not found for meeting ${meetingRef.meetingId}") {
        client.downloadToFile(path, destination, headers = headers)
    }
}

/** Pasandeeda transcript ka text download karta hai; khaali ho toh artifact-not-found. */
suspend fun downloadTranscriptText(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    transcript: MeetingArtifact,
    tempDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
): String {
    val name = transcript.displayName ?: "transcript.vtt"
    val dot = name.lastIndexOf('.')
    var suffix = if (dot > 0) name.substring(dot) else ""
    if (suffix.isEmpty()) suffix = ".txt"
    val workDir = File(tempDir, "teams-transcript-${System.nanoTime()}")
    workDir.mkdirs()
    try {
        val destination = File(workDir, "transcript$suffix")
        // Graph ka transcript content endpoint JSON negotiation nahi maanta.
        downloadArtifact(
            client, meetingRef, transcript, destination,
            kind = "transcript", headers = mapOf("Accept" to "text/vtt"),
        )
        val text = destination.readText(Charsets.UTF_8).trim()
        if (text.isEmpty()) {
            throw TeamsMeetingArtifactNotFoundError(
                "Transcript ${transcript.artifactId} for meeting ${meetingRef.meetingId} was empty.",
            )
        }
        return text
    } finally {
        workDir.deleteRecursively()
    }
}

/** (artifact, text) — transcript na mile ya khaali ho toh (null, null). */
suspend fun fetchPreferredTranscriptText(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    tempDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
): Pair<MeetingArtifact?, String?> {
    val transcript = selectPreferredTranscript(listTranscriptArtifacts(client, meetingRef))
        ?: return Pair(null, null)
    return try {
        Pair(transcript, downloadTranscriptText(client, meetingRef, transcript, tempDir))
    } catch (exc: TeamsMeetingArtifactNotFoundError) {
        Pair(null, null)
    }
}

/** Recording ko diye gaye path par download karta hai; natija asal dict jaisa. */
suspend fun downloadRecordingArtifact(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    recording: MeetingArtifact,
    destination: File,
): JsonObject {
    val result = downloadArtifact(client, meetingRef, recording, destination, kind = "recording")
    return buildJsonObject {
        put("artifact", recording.toJson())
        put("path", destination.path)
        val size = result["size_bytes"].teamsLong() ?: recording.sizeBytes
        if (size != null) put("size_bytes", JsonPrimitive(size)) else put("size_bytes", JsonNull)
        val contentType = (result["content_type"] as? JsonPrimitive)?.contentOrNull ?: recording.contentType
        if (contentType != null) put("content_type", contentType) else put("content_type", JsonNull)
    }
}

/**
 * Call record se meeting ko samriddh karta hai. CallRecords.Read.All ek
 * alag scope hai, isliye 404 / permission denial naram hai (null) —
 * jab allowPermissionErrors band ho tabhi permission error uthta hai.
 */
suspend fun enrichMeetingWithCallRecord(
    client: MicrosoftGraphClient,
    meetingRef: TeamsMeetingRef,
    callRecordId: String? = null,
    allowPermissionErrors: Boolean = true,
): MeetingArtifact? {
    val effectiveId = (callRecordId ?: (meetingRef.metadata["call_record_id"] as? JsonPrimitive)?.contentOrNull)
        ?.trim().orEmpty()
    if (effectiveId.isEmpty()) return null
    val payload: JsonElement = try {
        client.getJson("/communications/callRecords/${teamsPercentEncode(effectiveId)}")
    } catch (exc: MicrosoftGraphAPIError) {
        if (exc.statusCode == 404 || (exc.statusCode in setOf(401, 403) && allowPermissionErrors)) {
            return null
        }
        throw wrapGraphError(exc, "Call record not found: $effectiveId")
    }
    val obj = payload as? JsonObject ?: return null
    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
    if (id.isNullOrEmpty()) return null
    val participants = obj["participants"] as? JsonArray
    val metrics = mutableMapOf<String, JsonElement>()
    metrics["version"] = obj["version"] ?: JsonNull
    metrics["modalities"] = obj["modalities"] ?: JsonNull
    metrics["participant_count"] = JsonPrimitive(participants?.size ?: 0)
    val organizer = parseOrganizerUserId(obj)
    if (organizer != null) metrics["organizer"] = JsonPrimitive(organizer) else metrics["organizer"] = JsonNull
    val sessions = obj["sessions"] as? JsonArray
    if (sessions != null && sessions.isNotEmpty()) {
        metrics["session_count"] = JsonPrimitive(sessions.size)
    }
    val metadata = mutableMapOf<String, JsonElement>(
        "call_record" to obj,
        "metrics" to JsonObject(metrics),
    )
    return MeetingArtifact(
        artifactType = "call_record",
        artifactId = id,
        displayName = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: "call_record",
        sourceUrl = (obj["webUrl"] as? JsonPrimitive)?.contentOrNull,
        createdAt = teamsParseDateTime(obj["startDateTime"]),
        availableAt = teamsParseDateTime(obj["endDateTime"]),
        metadata = metadata,
    )
}
