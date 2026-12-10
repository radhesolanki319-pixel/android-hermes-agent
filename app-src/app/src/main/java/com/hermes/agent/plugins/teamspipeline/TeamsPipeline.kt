package com.hermes.agent.plugins.teamspipeline

import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

// Teams meeting pipeline — asal `plugins/teams_pipeline/pipeline.py` ka Android roop.
//
// Luqma: Graph notification -> job -> meeting resolve -> transcript pehle,
// warna recording + STT -> summary (LLM, warna heuristic) -> sinks
// (Notion, phir Linear, phir Teams — yahi kram asal contract hai).
// Saari halat store me durable rehti hai; har phase status persist karta hai.
//
// Android seemaen (imaandari se):
// - ffmpeg device par nahi hota: recording audio na ho toh asal wala hi
//   retryable error aata hai ("ffmpeg was not found"), jab tak koi ffmpeg
//   path seam se na diya jaye.
// - STT aur LLM asal me injected seams hain (asal code me bhi transcribe_fn /
//   summarize_fn parameters hain); default STT "not wired" kehta hai taaki
//   job retry_scheduled ho, jhooti safalta kabhi nahi.

open class TeamsPipelineError(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

open class TeamsPipelineRetryableError(message: String) : TeamsPipelineError(message)

class TeamsPipelineSinkError(message: String) : TeamsPipelineError(message)

class TeamsPipelineArtifactNotFoundError(message: String) : TeamsPipelineRetryableError(message)

class TeamsHttpStatusException(val statusCode: Int, val responseBody: String) :
    RuntimeException("HTTP $statusCode: $responseBody")

val TEAMS_TERMINAL_PIPELINE_STATES = setOf("completed", "failed", "retry_scheduled")

val TEAMS_ACTIVE_PIPELINE_STATES = setOf(
    "received", "resolving_meeting", "fetching_transcript", "downloading_recording",
    "transcribing_audio", "summarizing", "writing_notion", "writing_linear", "sending_teams",
)

private val TEAMS_AUDIO_SUFFIXES = setOf("wav", "mp3", "m4a", "ogg", "flac", "aac", "webm")

const val TEAMS_SUMMARY_SYSTEM_PROMPT =
    "You summarize meeting transcripts. Return only valid JSON with keys: " +
        "summary, key_decisions, action_items, risks, confidence, confidence_notes."

/** STT natija — asal transcribe_audio ke dict (success/transcript/error) jaisa. */
data class TeamsTranscribeResult(
    val success: Boolean,
    val transcript: String? = null,
    val error: String? = null,
)

fun interface TeamsTranscriber {
    suspend fun transcribe(audioPath: String, model: String?): TeamsTranscribeResult
}

/** Default STT: kuch wired nahi — job jhooti safalta ki jagah retry par jata hai. */
object UnavailableTeamsTranscriber : TeamsTranscriber {
    override suspend fun transcribe(audioPath: String, model: String?): TeamsTranscribeResult =
        TeamsTranscribeResult(
            success = false,
            error = "Speech-to-text is not wired for the Teams pipeline on this device.",
        )
}

/** LLM seam: system + user prompt ke jawab me raw content text deta hai. */
fun interface TeamsSummaryLlm {
    suspend fun complete(systemPrompt: String, userPrompt: String): String
}

/** Summary banane wala puura seam (asal `summarize_fn`). */
fun interface TeamsSummarizer {
    suspend fun summarize(
        resolvedMeeting: TeamsMeetingRef,
        transcriptText: String,
        artifacts: List<MeetingArtifact>,
    ): TeamsMeetingSummaryPayload
}

/** Ek output sink (Notion / Linear / Teams delivery) — asal `SinkFn`. */
fun interface TeamsSummarySink {
    suspend fun writeSummary(
        payload: TeamsMeetingSummaryPayload,
        config: JsonObject,
        existingRecord: JsonObject?,
    ): JsonObject
}

/** Secret sirf saved jagah se: naam -> value (asal `get_secret`). */
fun interface TeamsSecretProvider {
    fun getSecret(name: String): String?
}

/** Asal `TeamsPipelineConfig`. */
data class TeamsPipelineConfig(
    val transcriptPreferred: Boolean = true,
    val transcriptRequired: Boolean = false,
    val transcriptionFallback: Boolean = true,
    val sttModel: String? = null,
    val ffmpegExtractAudio: Boolean = true,
    val transcriptMinChars: Int = 80,
    val tmpDir: File? = null,
    val notion: JsonObject? = null,
    val linear: JsonObject? = null,
    val teamsDelivery: JsonObject? = null,
) {
    companion object {
        fun fromJson(payload: JsonObject?): TeamsPipelineConfig {
            val data = payload ?: JsonObject(emptyMap())
            fun flag(key: String, default: Boolean): Boolean =
                (data[key] as? JsonPrimitive)?.booleanOrNull ?: default
            val tmpDirRaw = data.teamsPick("tmp_dir", "tmpDir").teamsStringOrNull()
            val minChars = (data["transcript_min_chars"] as? JsonPrimitive)?.intOrNull ?: 80
            return TeamsPipelineConfig(
                transcriptPreferred = flag("transcript_preferred", true),
                transcriptRequired = flag("transcript_required", false),
                transcriptionFallback = flag("transcription_fallback", true),
                sttModel = data.teamsPick("stt_model", "sttModel").teamsStringOrNull(),
                ffmpegExtractAudio = flag("ffmpeg_extract_audio", true),
                transcriptMinChars = minChars,
                tmpDir = tmpDirRaw?.let { File(it) },
                notion = data["notion"] as? JsonObject,
                linear = data["linear"] as? JsonObject,
                teamsDelivery = data.teamsPick("teams_delivery", "teamsDelivery") as? JsonObject,
            )
        }
    }
}

private fun teamsRichText(content: String): JsonObject = buildJsonObject {
    put("rich_text", JsonArray(listOf(buildJsonObject {
        put("text", buildJsonObject { put("content", content) })
    })))
}

private fun teamsBullets(items: List<String>): String = items.joinToString("\n") { "- $it" }

/** (heading, body) jodiyan — Notion blocks aur Markdown dono yahi istemal karte hain. */
fun teamsSummarySections(payload: TeamsMeetingSummaryPayload): List<Pair<String, String>> = listOf(
    "Summary" to (payload.summary ?: ""),
    "Key Decisions" to teamsBullets(payload.keyDecisions),
    "Action Items" to teamsBullets(payload.actionItems),
    "Risks" to teamsBullets(payload.risks),
)

/** Asal `_render_summary_markdown` (Linear description ke liye). */
fun renderTeamsSummaryMarkdown(payload: TeamsMeetingSummaryPayload): String {
    val lines = mutableListOf("# ${payload.title ?: "Meeting ${payload.meetingRef.meetingId}"}")
    for ((heading, body) in teamsSummarySections(payload)) {
        lines += ""
        lines += "## $heading"
        lines += body.ifEmpty { if (heading == "Summary") "No summary available." else "- None" }
    }
    lines += ""
    lines += "Confidence: ${payload.confidence ?: "unknown"}"
    lines += payload.confidenceNotes ?: ""
    return lines.joinToString("\n").trim()
}

/** API-key + HTTP plumbing dono sinks ke liye (asal `_HttpSinkWriter`). */
abstract class TeamsHttpSinkWriter(
    private val secretName: String,
    secretProvider: TeamsSecretProvider?,
    private val transport: TeamsHttpTransport,
    apiKeyOverride: String? = null,
) : TeamsSummarySink {
    protected val apiKey: String =
        (apiKeyOverride ?: secretProvider?.getSecret(secretName) ?: "").trim()

    protected fun requireApiKey() {
        if (apiKey.isEmpty()) throw TeamsPipelineSinkError("$secretName is not configured.")
    }

    protected suspend fun requestJson(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: JsonObject,
    ): JsonObject {
        val bodyBytes = teamsGraphJson.encodeToString(JsonElement.serializer(), body)
            .toByteArray(Charsets.UTF_8)
        val response = transport.execute(TeamsHttpRequest(method, url, headers, bodyBytes))
        val text = response.bodyText()
        if (response.statusCode >= 400) {
            throw TeamsHttpStatusException(response.statusCode, text.trim())
        }
        if (text.isBlank()) throw RuntimeException("Empty response from $url")
        val parsed = teamsGraphJson.parseToJsonElement(text)
        return parsed as? JsonObject
            ?: throw RuntimeException("Response from $url was not a JSON object")
    }
}

/** Notion sink — asal `NotionWriter`. Dobara chale toh page properties hi update hote hain. */
class NotionWriter(
    secretProvider: TeamsSecretProvider? = null,
    transport: TeamsHttpTransport = OkHttpTeamsTransport(),
    apiKey: String? = null,
) : TeamsHttpSinkWriter("NOTION_API_KEY", secretProvider, transport, apiKey) {

    override suspend fun writeSummary(
        payload: TeamsMeetingSummaryPayload,
        config: JsonObject,
        existingRecord: JsonObject?,
    ): JsonObject {
        requireApiKey()
        val databaseId = config.teamsPick("database_id", "databaseId").teamsString()
        val pageId = (existingRecord?.get("page_id") as? JsonPrimitive)?.contentOrNull
        if (databaseId.isEmpty() && pageId.isNullOrEmpty()) {
            throw TeamsPipelineSinkError("Notion sink requires database_id or an existing page_id.")
        }
        val headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Notion-Version" to API_VERSION,
            "Content-Type" to "application/json",
        )
        val properties = buildProperties(payload, config)
        val record: JsonObject
        if (!pageId.isNullOrEmpty()) {
            record = requestJson(
                "PATCH", "$API_BASE/pages/$pageId", headers,
                buildJsonObject { put("properties", properties) },
            )
        } else {
            record = requestJson(
                "POST", "$API_BASE/pages", headers,
                buildJsonObject {
                    put("parent", buildJsonObject { put("database_id", databaseId) })
                    put("properties", properties)
                    put("children", JsonArray(buildBlocks(payload)))
                },
            )
        }
        val recordId = (record["id"] as? JsonPrimitive)?.contentOrNull
            ?: throw NoSuchElementException("id")
        return buildJsonObject {
            put("page_id", recordId)
            val url = (record["url"] as? JsonPrimitive)?.contentOrNull
            if (url != null) put("url", url) else put("url", JsonNull)
        }
    }

    private fun buildProperties(
        payload: TeamsMeetingSummaryPayload,
        config: JsonObject,
    ): JsonObject {
        val title = payload.title ?: "Meeting ${payload.meetingRef.meetingId}"
        val titleProperty = config["title_property"].teamsStringOrNull() ?: "Name"
        return buildJsonObject {
            put(titleProperty, buildJsonObject {
                put("title", JsonArray(listOf(buildJsonObject {
                    put("text", buildJsonObject { put("content", title) })
                })))
            })
            config["summary_property"].teamsStringOrNull()?.let { prop ->
                put(prop, teamsRichText((payload.summary ?: "").take(1900)))
            }
            config["meeting_id_property"].teamsStringOrNull()?.let { prop ->
                put(prop, teamsRichText(payload.meetingRef.meetingId))
            }
        }
    }

    private fun buildBlocks(payload: TeamsMeetingSummaryPayload): List<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        for ((heading, body) in teamsSummarySections(payload)) {
            blocks += buildJsonObject {
                put("object", "block")
                put("type", "heading_2")
                put("heading_2", teamsRichText(heading))
            }
            blocks += buildJsonObject {
                put("object", "block")
                put("type", "paragraph")
                put("paragraph", teamsRichText(body.ifEmpty { "None" }))
            }
        }
        return blocks
    }

    companion object {
        const val API_BASE = "https://api.notion.com/v1"
        const val API_VERSION = "2025-09-03"
    }
}

/** Linear sink — asal `LinearWriter` (GraphQL issue create/update). */
class LinearWriter(
    secretProvider: TeamsSecretProvider? = null,
    transport: TeamsHttpTransport = OkHttpTeamsTransport(),
    apiKey: String? = null,
) : TeamsHttpSinkWriter("LINEAR_API_KEY", secretProvider, transport, apiKey) {

    override suspend fun writeSummary(
        payload: TeamsMeetingSummaryPayload,
        config: JsonObject,
        existingRecord: JsonObject?,
    ): JsonObject {
        requireApiKey()
        val headers = mapOf(
            "Authorization" to apiKey,
            "Content-Type" to "application/json",
        )
        val teamId = config.teamsPick("team_id", "teamId").teamsString()
        val issueInput = buildJsonObject {
            put("title", payload.title ?: "Meeting Summary: ${payload.meetingRef.meetingId}")
            put("description", renderTeamsSummaryMarkdown(payload))
        }
        val existingIssueId = (existingRecord?.get("issue_id") as? JsonPrimitive)?.contentOrNull
        val body: JsonObject
        if (!existingIssueId.isNullOrEmpty()) {
            body = buildJsonObject {
                put("query", UPDATE_MUTATION)
                put("variables", buildJsonObject {
                    put("id", existingIssueId)
                    put("input", issueInput)
                })
            }
        } else if (teamId.isEmpty()) {
            throw TeamsPipelineSinkError("Linear sink requires team_id when creating a new issue.")
        } else {
            body = buildJsonObject {
                put("query", CREATE_MUTATION)
                put("variables", buildJsonObject {
                    put("input", buildJsonObject {
                        put("teamId", teamId)
                        issueInput.forEach { (k, v) -> put(k, v) }
                    })
                })
            }
        }
        val response = requestJson("POST", API_URL, headers, body)
        val data = response["data"] as? JsonObject
        val issue = ((data?.get("issueUpdate") as? JsonObject)?.get("issue") as? JsonObject)
            ?: ((data?.get("issueCreate") as? JsonObject)?.get("issue") as? JsonObject)
        val issueId = (issue?.get("id") as? JsonPrimitive)?.contentOrNull
        if (issue == null || issueId.isNullOrEmpty()) {
            throw TeamsPipelineSinkError(
                "Linear write failed: ${teamsGraphJson.encodeToString(JsonElement.serializer(), response)}",
            )
        }
        return buildJsonObject {
            put("issue_id", issueId)
            val identifier = (issue["identifier"] as? JsonPrimitive)?.contentOrNull
            if (identifier != null) put("identifier", identifier) else put("identifier", JsonNull)
            val url = (issue["url"] as? JsonPrimitive)?.contentOrNull
            if (url != null) put("url", url) else put("url", JsonNull)
        }
    }

    companion object {
        const val API_URL = "https://api.linear.app/graphql"
        const val UPDATE_MUTATION =
            "mutation(\$id: String!, \$input: IssueUpdateInput!) { issueUpdate(id: \$id, input: \$input) { success issue { id identifier url } } }"
        const val CREATE_MUTATION =
            "mutation(\$input: IssueCreateInput!) { issueCreate(input: \$input) { success issue { id identifier url } } }"
    }
}

/** Transcript-first Teams meeting pipeline, durable lifecycle state ke saath. */
class TeamsMeetingPipeline(
    val graphClient: MicrosoftGraphClient,
    val store: TeamsPipelineStore,
    config: TeamsPipelineConfig = TeamsPipelineConfig(),
    private val transcribeFn: TeamsTranscriber = UnavailableTeamsTranscriber,
    private val summarizeFn: TeamsSummarizer? = null,
    private val notionWriter: TeamsSummarySink? = null,
    private val linearWriter: TeamsSummarySink? = null,
    private val teamsSender: TeamsSummarySink? = null,
    private val summaryLlm: TeamsSummaryLlm? = null,
    private val ffmpegLocator: () -> String? = { null },
    private val fallbackTmpRoot: File = File(
        File(System.getProperty("java.io.tmpdir") ?: "."),
        "teams_pipeline",
    ),
) {
    val config: TeamsPipelineConfig = config

    suspend fun createJobFromNotification(notification: JsonObject): TeamsMeetingPipelineJob {
        val eventId = TeamsPipelineStore.buildNotificationReceiptKey(notification)
        store.recordNotificationReceipt(eventId, notification)
        findJobByDedupeKey(eventId)?.let { return it }
        val resourceData = notification["resourceData"] as? JsonObject ?: JsonObject(emptyMap())
        val (meetingId, organizerUserId, extraMetadata) = meetingIdsFromNotification(notification)
        val metadata = LinkedHashMap<String, JsonElement>()
        metadata["notification"] = notification
        metadata["join_web_url"] = resourceData["joinWebUrl"] ?: JsonNull
        val callRecordRaw = resourceData["callRecordId"]
        metadata["call_record_id"] = if (callRecordRaw.teamsTruthy()) {
            callRecordRaw as JsonElement
        } else {
            notification["callRecordId"] ?: JsonNull
        }
        metadata.putAll(extraMetadata)
        val tenantRaw = resourceData["tenantId"]
        val tenantId = if (tenantRaw.teamsTruthy()) {
            (tenantRaw as? JsonPrimitive)?.contentOrNull
        } else {
            (notification["tenantId"] as? JsonPrimitive)?.contentOrNull
        }
        val job = TeamsMeetingPipelineJob(
            jobId = "teams-job-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
            eventId = eventId,
            dedupeKey = eventId,
            status = "received",
            sourceEventType = (notification["changeType"] as? JsonPrimitive)?.contentOrNull
                ?: "graph.notification",
            meetingRef = TeamsMeetingRef(
                meetingId = meetingId,
                organizerUserId = organizerUserId,
                tenantId = tenantId,
                metadata = metadata,
            ),
        )
        store.upsertJob(job.jobId, job.toJson())
        return job
    }

    suspend fun runNotification(notification: JsonObject): TeamsMeetingPipelineJob {
        val job = createJobFromNotification(notification)
        // Sirf taaza "received" job chalta hai; baaki waise ke waise laut-te hain.
        if (job.status in TEAMS_TERMINAL_PIPELINE_STATES ||
            job.status in TEAMS_ACTIVE_PIPELINE_STATES - "received"
        ) {
            return job
        }
        return runJob(job.jobId)
    }

    suspend fun runJob(jobOrId: Any): TeamsMeetingPipelineJob {
        var job = coerceJob(jobOrId)
        val meetingRef = job.meetingRef
            ?: throw TeamsPipelineError("Job ${job.jobId} has no meeting_ref.")
        val artifacts = mutableListOf<MeetingArtifact>()
        try {
            val (resolvedJob, resolvedMeeting, notification) = resolveMeeting(job, meetingRef)
            job = resolvedJob
            val (transcriptJob, transcriptText) = obtainTranscript(job, resolvedMeeting, artifacts)
            job = transcriptJob
            val callRecordId = (notification["callRecordId"] as? JsonPrimitive)?.contentOrNull
                ?: (meetingRef.metadata["call_record_id"] as? JsonPrimitive)?.contentOrNull
            val callRecord = enrichMeetingWithCallRecord(
                graphClient, resolvedMeeting, callRecordId = callRecordId,
            )
            if (callRecord != null) artifacts.add(callRecord)
            job = persistJob(job, mapOf("status" to JsonPrimitive("summarizing")))
            var summaryPayload = summarizeFn?.summarize(resolvedMeeting, transcriptText ?: "", artifacts)
                ?: generateSummaryPayload(resolvedMeeting, transcriptText ?: "", artifacts)
            job = job.copy(summaryPayload = summaryPayload)
            job = persistJob(
                job,
                mapOf("summary_payload" to summaryPayload.toJson()),
            )
            writeSinks(job, summaryPayload)
            return persistJob(job, mapOf("status" to JsonPrimitive("completed")))
        } catch (exc: TeamsPipelineRetryableError) {
            return persistJob(
                job,
                mapOf(
                    "status" to JsonPrimitive("retry_scheduled"),
                    "error_info" to buildJsonObject {
                        put("message", exc.message ?: "")
                        put("retryable", true)
                    },
                ),
            )
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            return persistJob(
                job,
                mapOf(
                    "status" to JsonPrimitive("failed"),
                    "error_info" to buildJsonObject {
                        put("message", exc.message ?: "")
                        put("type", exc::class.simpleName ?: "Exception")
                    },
                ),
            )
        }
    }

    private suspend fun resolveMeeting(
        job: TeamsMeetingPipelineJob,
        meetingRef: TeamsMeetingRef,
    ): Triple<TeamsMeetingPipelineJob, TeamsMeetingRef, JsonObject> {
        var current = persistJob(job, mapOf("status" to JsonPrimitive("resolving_meeting")))
        val notification = meetingRef.metadata["notification"] as? JsonObject ?: JsonObject(emptyMap())
        var meetingId = meetingRef.meetingId
        var organizerUserId = meetingRef.organizerUserId
        // Stored notification dobara parse hota hai: purane jobs me meeting_id
        // ki jagah transcript id ghus gaya ho sakta hai.
        if (notification.isNotEmpty()) {
            val (parsedId, parsedOrg, _) = meetingIdsFromNotification(notification)
            if (!parsedOrg.isNullOrEmpty()) {
                organizerUserId = organizerUserId ?: parsedOrg
            }
            if (!parsedId.isNullOrEmpty() && !looksLikeTranscriptId(parsedId)) {
                meetingId = parsedId
            }
        }
        val joinWebUrl = meetingRef.joinWebUrl
            ?: (meetingRef.metadata["join_web_url"] as? JsonPrimitive)?.contentOrNull
        val resolved = resolveMeetingReference(
            graphClient,
            meetingId = meetingId,
            tenantId = meetingRef.tenantId,
            joinWebUrl = joinWebUrl,
            organizerUserId = organizerUserId,
        )
        val mergedMetadata = LinkedHashMap<String, JsonElement>()
        mergedMetadata.putAll(meetingRef.metadata)
        mergedMetadata.putAll(resolved.metadata)
        val resolvedMerged = resolved.copy(
            metadata = mergedMetadata,
            organizerUserId = resolved.organizerUserId ?: meetingRef.organizerUserId,
        )
        current = current.copy(meetingRef = resolvedMerged)
        val persisted = persistJob(current, mapOf("meeting_ref" to resolvedMerged.toJson()))
        return Triple(persisted, resolvedMerged, notification)
    }

    private suspend fun obtainTranscript(
        job: TeamsMeetingPipelineJob,
        resolvedMeeting: TeamsMeetingRef,
        artifacts: MutableList<MeetingArtifact>,
    ): Pair<TeamsMeetingPipelineJob, String?> {
        var current = job
        var transcriptText: String? = null
        if (config.transcriptPreferred) {
            current = persistJob(current, mapOf("status" to JsonPrimitive("fetching_transcript")))
            val (artifact, text) = fetchPreferredTranscriptText(graphClient, resolvedMeeting)
            if (artifact != null && text != null) {
                artifacts.add(artifact)
                transcriptText = text
                if (text.trim().length < config.transcriptMinChars) {
                    transcriptText = null
                }
            }
        }
        if (transcriptText != null) {
            return Pair(
                persistJob(current, mapOf("selected_artifact_strategy" to JsonPrimitive("transcript_first"))),
                transcriptText,
            )
        }
        if (config.transcriptRequired) {
            throw TeamsPipelineRetryableError(
                "Transcript unavailable for meeting ${resolvedMeeting.meetingId}.",
            )
        }
        if (!config.transcriptionFallback) {
            throw TeamsPipelineArtifactNotFoundError(
                "No transcript available and transcription fallback disabled for ${resolvedMeeting.meetingId}.",
            )
        }
        current = persistJob(current, mapOf("status" to JsonPrimitive("downloading_recording")))
        val recordings = listRecordingArtifacts(graphClient, resolvedMeeting)
        if (recordings.isEmpty()) {
            throw TeamsPipelineRetryableError(
                "Recording unavailable for meeting ${resolvedMeeting.meetingId}.",
            )
        }
        artifacts.add(recordings.first())
        val text = transcribeRecording(current, resolvedMeeting, recordings.first())
        return Pair(
            persistJob(current, mapOf("selected_artifact_strategy" to JsonPrimitive("recording_stt_fallback"))),
            text,
        )
    }

    private suspend fun coerceJob(jobOrId: Any): TeamsMeetingPipelineJob {
        if (jobOrId is TeamsMeetingPipelineJob) return jobOrId
        val payload = store.getJob(jobOrId.toString())
            ?: throw TeamsPipelineError("Unknown Teams pipeline job: $jobOrId")
        return TeamsMeetingPipelineJob.fromJson(payload)
    }

    private suspend fun findJobByDedupeKey(dedupeKey: String): TeamsMeetingPipelineJob? {
        for ((_, payload) in store.listJobs()) {
            val storedKey = (payload["dedupe_key"] as? JsonPrimitive)?.contentOrNull ?: ""
            if (storedKey == dedupeKey) return TeamsMeetingPipelineJob.fromJson(payload)
        }
        return null
    }

    private suspend fun persistJob(
        job: TeamsMeetingPipelineJob,
        updates: Map<String, JsonElement>,
    ): TeamsMeetingPipelineJob {
        val merged = LinkedHashMap<String, JsonElement>()
        merged.putAll(job.toJson())
        merged.putAll(updates)
        return TeamsMeetingPipelineJob.fromJson(store.upsertJob(job.jobId, JsonObject(merged)))
    }

    private suspend fun transcribeRecording(
        job: TeamsMeetingPipelineJob,
        meetingRef: TeamsMeetingRef,
        recording: MeetingArtifact,
    ): String {
        val tempRoot = config.tmpDir ?: fallbackTmpRoot
        tempRoot.mkdirs()
        val workDir = withContext(Dispatchers.IO) {
            java.nio.file.Files.createTempDirectory(tempRoot.toPath(), "teams-recording-").toFile()
        }
        try {
            // display_name organizer ke Graph data se aata hai: sirf basename
            // rakho, warna "../../" wala naam tmp se bahar nikal sakta hai.
            val fallbackName = "${recording.artifactId}.mp4"
            var recordingName = File(recording.displayName ?: fallbackName).name
            if (recordingName.isEmpty() || recordingName == "." || recordingName == "..") {
                recordingName = fallbackName
            }
            val recordingPath = File(workDir, recordingName)
            downloadRecordingArtifact(graphClient, meetingRef, recording, recordingPath)
            val audioPath = prepareAudioPath(recordingPath)
            persistJob(job, mapOf("status" to JsonPrimitive("transcribing_audio")))
            val result = transcribeFn.transcribe(audioPath.path, config.sttModel)
            if (!result.success) {
                throw TeamsPipelineRetryableError(result.error ?: "Unknown STT failure")
            }
            val transcript = result.transcript?.trim().orEmpty()
            if (transcript.isEmpty()) {
                throw TeamsPipelineRetryableError("STT returned an empty transcript.")
            }
            return transcript
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun prepareAudioPath(recordingPath: File): File {
        val suffix = recordingPath.extension.lowercase()
        if (suffix in TEAMS_AUDIO_SUFFIXES || !config.ffmpegExtractAudio) return recordingPath
        val ffmpeg = ffmpegLocator()
            ?: throw TeamsPipelineRetryableError(
                "Recording fallback requires ffmpeg for audio extraction, but ffmpeg was not found.",
            )
        val audioPath = File(recordingPath.parentFile, recordingPath.nameWithoutExtension + ".wav")
        val stderrFile = File(recordingPath.parentFile, "ffmpeg-stderr.txt")
        val (exitCode, stderr) = withContext(Dispatchers.IO) {
            val process = ProcessBuilder(
                ffmpeg, "-y", "-i", recordingPath.path, audioPath.path,
            ).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.appendTo(File("/dev/null")))
                .redirectError(stderrFile)
                .start()
            val code = process.waitFor()
            val err = if (stderrFile.exists()) stderrFile.readText(Charsets.UTF_8) else ""
            Pair(code, err)
        }
        if (exitCode != 0) {
            throw TeamsPipelineRetryableError(
                "ffmpeg audio extraction failed: ${stderr.trim()}",
            )
        }
        return audioPath
    }

    private suspend fun generateSummaryPayload(
        resolvedMeeting: TeamsMeetingRef,
        transcriptText: String,
        artifacts: List<MeetingArtifact>,
    ): TeamsMeetingSummaryPayload {
        val prompt = buildTeamsSummaryPrompt(resolvedMeeting, transcriptText, artifacts)
        val parsed: TeamsSummaryParts = try {
            val llm = summaryLlm ?: throw TeamsPipelineError("Teams summary LLM is not wired.")
            parseTeamsSummaryJson(llm.complete(TEAMS_SUMMARY_SYSTEM_PROMPT, prompt))
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            heuristicTeamsSummary(transcriptText)
        }
        val teamsDelivery = config.teamsDelivery
        return TeamsMeetingSummaryPayload(
            meetingRef = resolvedMeeting,
            transcriptText = transcriptText,
            sourceArtifacts = artifacts,
            title = (resolvedMeeting.metadata["subject"] as? JsonPrimitive)?.contentOrNull
                ?: "Meeting ${resolvedMeeting.meetingId}",
            startTime = teamsParseDateTime(resolvedMeeting.metadata["startDateTime"]),
            endTime = teamsParseDateTime(resolvedMeeting.metadata["endDateTime"]),
            participants = collectTeamsParticipants(resolvedMeeting),
            callMetrics = collectTeamsCallMetrics(artifacts),
            summary = parsed.summary,
            confidence = parsed.confidence,
            confidenceNotes = parsed.confidenceNotes,
            keyDecisions = parsed.keyDecisions,
            actionItems = parsed.actionItems,
            risks = parsed.risks,
            notionTarget = (config.notion?.get("database_id") as? JsonPrimitive)?.contentOrNull,
            linearTarget = (config.linear?.get("team_id") as? JsonPrimitive)?.contentOrNull,
            teamsTarget = teamsDelivery?.let { delivery ->
                val channel = delivery["channel_id"]
                if (channel.teamsTruthy()) {
                    (channel as? JsonPrimitive)?.contentOrNull
                } else {
                    (delivery["chat_id"] as? JsonPrimitive)?.contentOrNull
                }
            },
        )
    }

    private suspend fun writeSinks(job: TeamsMeetingPipelineJob, payload: TeamsMeetingSummaryPayload) {
        // Sink kram contract hai: Notion, phir Linear, phir Teams delivery.
        val sinks = listOf(
            Triple("notion", "writing_notion", config.notion to notionWriter),
            Triple("linear", "writing_linear", config.linear to linearWriter),
            Triple("teams", "sending_teams", config.teamsDelivery to teamsSender),
        )
        var current = job
        for ((name, status, configAndSink) in sinks) {
            val (sinkConfig, sink) = configAndSink
            if (sinkConfig == null || sink == null) continue
            if (!(sinkConfig["enabled"].teamsTruthy())) continue
            current = persistJob(current, mapOf("status" to JsonPrimitive(status)))
            val sinkKey = "$name:${payload.meetingRef.meetingId}"
            val existing = store.getSinkRecord(sinkKey)
            val result = sink.writeSummary(payload, sinkConfig, existing)
            store.upsertSinkRecord(sinkKey, result)
        }
    }
}

/** Summary ke hisse — LLM JSON ya heuristic, dono ka ek hi roop. */
data class TeamsSummaryParts(
    val summary: String,
    val keyDecisions: List<String>,
    val actionItems: List<String>,
    val risks: List<String>,
    val confidence: String,
    val confidenceNotes: String,
)

/** Asal `_build_summary_prompt`. */
fun buildTeamsSummaryPrompt(
    meetingRef: TeamsMeetingRef,
    transcriptText: String,
    artifacts: List<MeetingArtifact>,
): String {
    val artifactLines = artifacts.map { artifact ->
        "- ${artifact.artifactType}:${artifact.artifactId}:${artifact.displayName ?: ""}"
    }
    val subject = (meetingRef.metadata["subject"] as? JsonPrimitive)?.contentOrNull ?: "Unknown"
    return "Meeting ID: ${meetingRef.meetingId}\n" +
        "Title: $subject\n" +
        "Artifacts:\n${if (artifactLines.isEmpty()) "- none" else artifactLines.joinToString("\n")}\n\n" +
        "Transcript:\n${transcriptText.take(18000)}"
}

private fun teamsCleanSummaryItems(values: JsonElement?): List<String> {
    if (values !is JsonArray) throw IllegalArgumentException("summary list field is not a list")
    return values.map { element ->
        ((element as? JsonPrimitive)?.contentOrNull ?: element.toString()).trim()
    }.filter { it.isNotEmpty() }
}

/** Asal `_parse_summary_json`: prose ya code fence ke beech ka JSON bhi chalega. */
fun parseTeamsSummaryJson(content: String): TeamsSummaryParts {
    var text = content.trim()
    if (text.isEmpty()) return heuristicTeamsSummary("")
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    if (start >= 0 && end > start) text = text.substring(start, end + 1)
    val payload = teamsGraphJson.parseToJsonElement(text) as? JsonObject
        ?: throw IllegalArgumentException("summary payload is not a JSON object")
    return TeamsSummaryParts(
        summary = ((payload["summary"] as? JsonPrimitive)?.contentOrNull ?: "").trim(),
        keyDecisions = teamsCleanSummaryItems(payload["key_decisions"] ?: JsonArray(emptyList())),
        actionItems = teamsCleanSummaryItems(payload["action_items"] ?: JsonArray(emptyList())),
        risks = teamsCleanSummaryItems(payload["risks"] ?: JsonArray(emptyList())),
        confidence = ((payload["confidence"] as? JsonPrimitive)?.contentOrNull ?: "medium").trim(),
        confidenceNotes = ((payload["confidence_notes"] as? JsonPrimitive)?.contentOrNull ?: "").trim(),
    )
}

/** Asal `_heuristic_summary`: LLM na mile toh transcript se saada summary. */
fun heuristicTeamsSummary(transcriptText: String): TeamsSummaryParts {
    val lines = transcriptText.split('\n')
        .filter { it.trim().isNotEmpty() }
        .map { it.trim(' ', '-', '*', '\t') }
    val lowered = lines.map { it.lowercase() }
    val joined = lines.take(3).joinToString(" ")
    return TeamsSummaryParts(
        summary = joined.take(1200).ifEmpty {
            "Transcript unavailable or too sparse for a confident summary."
        },
        keyDecisions = lines.filterIndexed { index, _ ->
            "decide" in lowered[index] || "decision" in lowered[index]
        }.take(6),
        actionItems = lines.filterIndexed { index, _ ->
            lowered[index].startsWith("action:") || lowered[index].startsWith("todo:") ||
                lowered[index].startsWith("next step:") || lowered[index].startsWith("follow up:")
        }.take(8),
        risks = lines.filterIndexed { index, _ ->
            "risk" in lowered[index] || "blocker" in lowered[index]
        }.take(6),
        confidence = if (transcriptText.trim().length < 300) "low" else "medium",
        confidenceNotes = "Generated with heuristic fallback because no LLM summary response was available.",
    )
}

/** Asal `_collect_participants`. */
fun collectTeamsParticipants(meetingRef: TeamsMeetingRef): List<String> {
    val participants = meetingRef.metadata["participants"] as? JsonArray ?: return emptyList()
    val names = mutableListOf<String>()
    for (item in participants) {
        if (item !is JsonObject) continue
        var name = (item["displayName"] as? JsonPrimitive)?.contentOrNull
        if (name.isNullOrEmpty()) {
            val identity = item["identity"] as? JsonObject
            val user = identity?.get("user") as? JsonObject
            name = (user?.get("displayName") as? JsonPrimitive)?.contentOrNull
        }
        if (!name.isNullOrEmpty()) names.add(name)
    }
    return names
}

/** Asal `_collect_call_metrics`. */
fun collectTeamsCallMetrics(artifacts: List<MeetingArtifact>): Map<String, JsonElement> {
    val metrics = LinkedHashMap<String, JsonElement>()
    for (artifact in artifacts) {
        if (artifact.artifactType == "call_record") {
            val inner = artifact.metadata["metrics"] as? JsonObject
            if (inner != null) metrics.putAll(inner)
        }
    }
    metrics["artifact_count"] = JsonPrimitive(artifacts.size)
    return metrics
}

internal fun teamsOdataField(payload: JsonObject, name: String): JsonElement? {
    val atValue = payload["@$name"]
    return if (atValue.teamsTruthy()) atValue else payload[name]
}

internal fun teamsOrganizerUserIdFromPayload(payload: JsonObject): String? {
    var organizer = payload["meetingOrganizer"]
    if (!organizer.teamsTruthy()) organizer = payload["organizer"]
    if (organizer is JsonObject) {
        var user = organizer["user"]
        if (user == null || user is JsonNull) {
            val identity = organizer["identity"]
            if (identity is JsonObject) user = identity["user"]
        }
        if (user is JsonObject) {
            val id = user["id"]
            if (id.teamsTruthy()) {
                return ((id as? JsonPrimitive)?.contentOrNull ?: "").trim().ifEmpty { null }
            }
        }
    }
    val fallback = payload["organizerUserId"].teamsTruthy().let { hasCamel ->
        if (hasCamel) payload["organizerUserId"] else payload["organizer_user_id"]
    }
    return ((fallback as? JsonPrimitive)?.contentOrNull ?: "").trim().ifEmpty { null }
}

private fun resourceDataIdIsArtifact(notification: JsonObject, resourceData: JsonObject): Boolean {
    val odataType = (teamsOdataField(resourceData, "odata.type") as? JsonPrimitive)?.contentOrNull ?: ""
    if ("calltranscript" in odataType.lowercase() || "callrecording" in odataType.lowercase()) {
        return true
    }
    val resource = ((notification["resource"] as? JsonPrimitive)?.contentOrNull ?: "").lowercase()
    if (listOf("getalltranscripts", "getallrecordings", "/transcripts", "/recordings")
            .any { it in resource }
    ) {
        return true
    }
    val id = (resourceData["id"] as? JsonPrimitive)?.contentOrNull ?: ""
    return looksLikeTranscriptId(id, odataType)
}

/**
 * Graph change notification se (meeting_id, organizer_user_id, extra_metadata)
 * nikaalta hai — asal `_meeting_ids_from_notification`. Parsed resource paths
 * flat fields par jeet-te hain; meeting_id kabhi khaali nahi laut-ta.
 */
fun meetingIdsFromNotification(
    notification: JsonObject,
): Triple<String, String?, Map<String, JsonElement>> {
    val resourceData = notification["resourceData"] as? JsonObject ?: JsonObject(emptyMap())
    val odataType = (teamsOdataField(resourceData, "odata.type") as? JsonPrimitive)?.contentOrNull ?: ""
    val rawPaths = listOf(
        (teamsOdataField(resourceData, "odata.id") as? JsonPrimitive)?.contentOrNull ?: "",
        (notification["resource"] as? JsonPrimitive)?.contentOrNull ?: "",
        (resourceData["transcriptContentUrl"] as? JsonPrimitive)?.contentOrNull ?: "",
    )
    val parsedPaths = rawPaths.map { parseGraphMeetingResource(it) }
    fun first(key: String): String? = parsedPaths.firstNotNullOfOrNull { it[key] }
    val organizerUserId = first("organizer_user_id")
        ?: teamsOrganizerUserIdFromPayload(resourceData)
        ?: teamsOrganizerUserIdFromPayload(notification)
    var meetingId: String? = first("meeting_id")
    if (meetingId == null) {
        val flat = (resourceData["meetingId"] as? JsonPrimitive)?.contentOrNull
            ?: (notification["meetingId"] as? JsonPrimitive)?.contentOrNull
        meetingId = flat?.trim()?.ifEmpty { null }
    }
    var transcriptId: String? = first("transcript_id")
    val recordingId: String? = first("recording_id")
    val resourceDataId = (resourceData["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
    if (resourceDataId != null && !resourceDataIdIsArtifact(notification, resourceData)) {
        if (meetingId == null) meetingId = resourceDataId
    } else if (resourceDataId != null && transcriptId == null &&
        looksLikeTranscriptId(resourceDataId, odataType)
    ) {
        transcriptId = resourceDataId
    }
    val finalMeetingId = meetingId ?: transcriptId ?: recordingId
        ?: TeamsPipelineStore.buildNotificationReceiptKey(notification)
    val extra = LinkedHashMap<String, JsonElement>()
    transcriptId?.let { extra["transcript_id"] = JsonPrimitive(it) }
    recordingId?.let { extra["recording_id"] = JsonPrimitive(it) }
    return Triple(finalMeetingId, organizerUserId, extra)
}
