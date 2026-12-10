package com.hermes.agent.tools.environments

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Docker execution environment — asal `tools/environments/docker.py`
 * (`DockerEnvironment`) ka Android roop. PARITY_LIST §11, Docker wali line.
 *
 * Asal niyam (yaha bhi, jahan tak Android par ho sakta hai):
 * - Container hi security boundary hai: cap-drop ALL + sirf DAC_OVERRIDE /
 *   CHOWN / FOWNER wapas (bina --user ke SETUID/SETGID bhi), no-new-privileges,
 *   size-limited tmpfs (/tmp, /var/tmp, /run), default 1g shm, pids-limit 2048.
 * - Ek lamba container `sleep infinity` ke saath chalta hai; har command
 *   `docker exec`-jaisa spawn-per-call hai (yaha Engine API exec).
 * - Labels: hermes-agent=1, hermes-task-id, hermes-profile, hermes-egress,
 *   aur (bina shared key ke) hermes-environment reuse fingerprint — taaki
 *   doosra process wahi container dhoondh kar reuse kar sake aur purane
 *   orphan containers reap ho sakein.
 * - Persist mode (default) me cleanup container ko RUNNING chhodta hai;
 *   reclamation agle startup par reapOrphanContainers karta hai.
 * - Container beech me gayab ho jaye toh execute() ek baar recreate + retry
 *   karta hai.
 *
 * Android roop / transport seam:
 * - Phone par Docker daemon chal hi nahi sakta — isliye yeh backend asal
 *   Docker Engine API (HTTP) ka CLIENT hai: daemon user ke PC/host par
 *   chalta hai, endpoint Settings se aata hai (DockerDaemonSettings,
 *   `terminal.docker_host`). Endpoint configured na ho ya daemon reachable
 *   na ho toh EnvironmentConnectionError — koi command nakli roop se
 *   "chalaya" nahi jata.
 * - Saari HTTP calls DockerTransport seam ke peeche hain; default
 *   implementation HttpURLConnectionDockerTransport hai. Protocol logic
 *   (create body, labels, reuse, exec demux, recovery, reaper) seam se
 *   independent hai.
 * - Bind mounts DAEMON HOST ke paths hote hain (phone ke nahi): `volumes`
 *   aur persistent home/workspace binds host-side hi samajh aate hain.
 *   Persistent mode me daemon-side hermes home (DockerEnvironment
 *   ka `daemonHermesHome`) na diya ho toh persistence container ke apne
 *   writable layer se aati hai (reuse ke through).
 * - Host-side CLI probes (cgroup/storage-opt) API se nahi ho sakte: resource
 *   limits sirf tab bheje jate hain jab cpu/memory configure ho; daemon
 *   reject kare toh create error saaf surface hota hai.
 * - Egress proxy host-side machinery hai; Android roop me egress label
 *   hamesha "off" hai (asal ka no-egress fingerprint).
 */

// ---------------------------------------------------------------------------
// Settings / transport seam
// ---------------------------------------------------------------------------

/**
 * Docker daemon ka endpoint. `baseUrl == null` ka matlab hai configured
 * nahi — backend turant EnvironmentConnectionError deta hai.
 */
data class DockerDaemonSettings(
    val baseUrl: String? = null,
) {
    val configured: Boolean get() = !baseUrl.isNullOrBlank()

    companion object {
        /** Settings map se banao — key `docker_host` (config `terminal.docker_host`). */
        fun fromSettings(settings: Map<String, String>): DockerDaemonSettings =
            DockerDaemonSettings(baseUrl = normalizeDockerHost(settings["docker_host"]))

        /**
         * Docker ki host notation ko HTTP base URL me badlo:
         * `tcp://h:p` -> `http://h:p`, bare `h:p` -> `http://h:p`,
         * http/https waisa hi. unix/npipe/ssh sockets Android roop me
         * supported nahi (null -> unconfigured error).
         */
        fun normalizeDockerHost(raw: String?): String? {
            var value = raw?.trim()?.trimEnd('/') ?: return null
            if (value.isEmpty()) return null
            if (value.startsWith("tcp://")) value = "http://" + value.removePrefix("tcp://")
            if (value.startsWith("http://") || value.startsWith("https://")) return value
            if (value.contains("://")) return null
            return "http://$value"
        }
    }
}

/** Daemon ne error status diya; [daemonMessage] daemon ke JSON `message` se hai. */
class DockerApiException(
    val statusCode: Int,
    val daemonMessage: String,
) : RuntimeException("Docker daemon error (HTTP $statusCode): $daemonMessage")

/** Ek HTTP response (body bytes ke saath — archive/exec binary ho sakte hain). */
data class DockerHttpResponse(
    val statusCode: Int,
    val body: ByteArray,
) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

/** Exec start ka streaming jawab — [readFully] EOF tak padhta hai, [close] cancel karta hai. */
interface DockerExecStream {
    fun readFully(): ByteArray
    fun close()
}

/**
 * Docker Engine API ka transport seam. `path` base URL ke aage ka hissa hai
 * (query string samet). Network fail par implementations IOException
 * phenkti hain — nakli success kabhi nahi.
 */
interface DockerTransport {
    fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        timeoutSeconds: Double = 30.0,
    ): DockerHttpResponse

    fun startExec(execId: String, stdinData: ByteArray?, timeoutSeconds: Double): DockerExecStream
}

/** Default transport: seedha HttpURLConnection (Android par koi extra dep nahi). */
class HttpURLConnectionDockerTransport(
    private val settings: DockerDaemonSettings,
    private val authHeaders: () -> Map<String, String> = { emptyMap() },
) : DockerTransport {

    private fun baseUrl(): String =
        settings.baseUrl?.trimEnd('/')
            ?: throw IOException("Docker daemon endpoint is not configured")

    private fun open(path: String, method: String, timeoutSeconds: Double): HttpURLConnection {
        val conn = URL(baseUrl() + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = (timeoutSeconds * 1000).toInt()
        conn.readTimeout = (timeoutSeconds * 1000).toInt()
        conn.instanceFollowRedirects = false
        for ((k, v) in authHeaders()) conn.setRequestProperty(k, v)
        return conn
    }

    override fun request(
        method: String,
        path: String,
        body: ByteArray?,
        contentType: String?,
        timeoutSeconds: Double,
    ): DockerHttpResponse {
        val conn = open(path, method, timeoutSeconds)
        try {
            if (body != null) {
                conn.doOutput = true
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return DockerHttpResponse(status, bytes)
        } finally {
            conn.disconnect()
        }
    }

    override fun startExec(execId: String, stdinData: ByteArray?, timeoutSeconds: Double): DockerExecStream {
        val conn = open("/exec/${urlEncodePath(execId)}/start", "POST", timeoutSeconds)
        conn.doOutput = true
        conn.setChunkedStreamingMode(0)
        conn.setRequestProperty("Content-Type", "application/json")
        val out = conn.outputStream
        // Pehle start-config JSON, phir (best-effort) stdin bytes — daemon ka
        // hijack protocol yahi order mangta hai. Interactive stdin ki
        // guarantee HttpURLConnection se nahi milti; bina stdin wale exec
        // poori tarah reliable hain.
        out.write("{\"Detach\":false,\"Tty\":false}".toByteArray(Charsets.UTF_8))
        out.flush()
        if (stdinData != null) {
            out.write(stdinData)
            out.flush()
        }
        return object : DockerExecStream {
            override fun readFully(): ByteArray {
                val status = conn.responseCode
                val stream = if (status >= 400) conn.errorStream else conn.inputStream
                return stream?.use { it.readBytes() } ?: ByteArray(0)
            }

            override fun close() {
                try {
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }
}

private fun urlEncodePath(segment: String): String =
    URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

private fun urlEncodeQuery(value: String): String = URLEncoder.encode(value, "UTF-8")

// ---------------------------------------------------------------------------
// Engine API client (protocol layer — transport se independent)
// ---------------------------------------------------------------------------

/** Docker Engine API ke typed calls. Har error DockerApiException hai. */
class DockerApiClient(
    val transport: DockerTransport,
    val settings: DockerDaemonSettings,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun parseMessage(text: String): String {
        return try {
            val parsed = json.parseToJsonElement(text)
            (parsed as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: text.trim()
        } catch (_: Exception) {
            text.trim()
        }
    }

    private fun expect(resp: DockerHttpResponse, vararg okCodes: Int): DockerHttpResponse {
        if (resp.statusCode !in okCodes) {
            throw DockerApiException(resp.statusCode, parseMessage(resp.text()))
        }
        return resp
    }

    private fun jsonBody(element: JsonElement): ByteArray =
        Json.encodeToString(JsonElement.serializer(), element).toByteArray(Charsets.UTF_8)

    /** `GET /_ping` — daemon zinda hai toh true. */
    fun ping(timeoutSeconds: Double = 5.0): Boolean {
        val resp = transport.request("GET", "/_ping", timeoutSeconds = timeoutSeconds)
        return resp.statusCode == 200 && resp.text().trim() == "OK"
    }

    /** `GET /version` — daemon/API version jaankari. */
    fun version(timeoutSeconds: Double = 5.0): JsonObject {
        val resp = expect(transport.request("GET", "/version", timeoutSeconds = timeoutSeconds), 200)
        return json.parseToJsonElement(resp.text()).jsonObject
    }

    /** Label filters ke saath container list (`GET /containers/json`). */
    fun listContainers(labels: Map<String, String>, all: Boolean = true): List<JsonObject> {
        val filters = buildJsonObject {
            put("label", buildJsonArray {
                for ((k, v) in labels) add(JsonPrimitive("$k=$v"))
            })
        }
        val filtersJson = Json.encodeToString(JsonElement.serializer(), filters)
        val path = "/containers/json?all=${if (all) "1" else "0"}&filters=${urlEncodeQuery(filtersJson)}"
        val resp = expect(transport.request("GET", path, timeoutSeconds = 15.0), 200)
        val arr = json.parseToJsonElement(resp.text())
        return (arr as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    /** `GET /containers/{id}/json` — na mile toh null. */
    fun inspectContainer(containerId: String): JsonObject? {
        val resp = transport.request("GET", "/containers/${urlEncodePath(containerId)}/json", timeoutSeconds = 10.0)
        if (resp.statusCode == 404) return null
        expect(resp, 200)
        return json.parseToJsonElement(resp.text()).jsonObject
    }

    /** Image ka entrypoint (`GET /images/{name}/json`); koi bhi fail -> null (asal jaisa). */
    fun imageEntrypoint(image: String): List<String>? {
        return try {
            val resp = transport.request("GET", "/images/$image/json", timeoutSeconds = 15.0)
            if (resp.statusCode != 200) return null
            val config = json.parseToJsonElement(resp.text()).jsonObject["Config"] as? JsonObject ?: return null
            val entry = config["Entrypoint"] ?: return null
            when (entry) {
                is JsonArray -> entry.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> entry.contentOrNull?.let { listOf(it) }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Image daemon ke local store me hai ya nahi. */
    fun imageExists(image: String): Boolean {
        return try {
            transport.request("GET", "/images/$image/json", timeoutSeconds = 30.0).statusCode == 200
        } catch (_: Exception) {
            false
        }
    }

    /** `POST /images/create` — image pull karo; success par true. */
    fun pullImage(image: String, timeoutSeconds: Double = 900.0): Boolean {
        val splitAt = image.lastIndexOf(':')
        val (name, tag) = if (splitAt > image.lastIndexOf('/')) {
            image.substring(0, splitAt) to image.substring(splitAt + 1)
        } else {
            image to "latest"
        }
        val path = "/images/create?fromImage=${urlEncodeQuery(name)}&tag=${urlEncodeQuery(tag)}"
        return try {
            transport.request("POST", path, timeoutSeconds = timeoutSeconds).statusCode == 200
        } catch (_: Exception) {
            false
        }
    }

    /** `POST /containers/create` — naye container ki id lautata hai. */
    fun createContainer(name: String, body: JsonObject, timeoutSeconds: Double = 120.0): String {
        val resp = expect(
            transport.request(
                "POST", "/containers/create?name=${urlEncodeQuery(name)}",
                body = jsonBody(body), contentType = "application/json", timeoutSeconds = timeoutSeconds,
            ),
            201,
        )
        val parsed = json.parseToJsonElement(resp.text()).jsonObject
        return parsed["Id"]?.jsonPrimitive?.contentOrNull
            ?: throw DockerApiException(resp.statusCode, "container create returned no Id")
    }

    fun startContainer(containerId: String) {
        expect(
            transport.request("POST", "/containers/${urlEncodePath(containerId)}/start", timeoutSeconds = 30.0),
            204, 304,
        )
    }

    fun stopContainer(containerId: String, timeoutSeconds: Int = 10) {
        expect(
            transport.request(
                "POST", "/containers/${urlEncodePath(containerId)}/stop?t=$timeoutSeconds",
                timeoutSeconds = timeoutSeconds + 30.0,
            ),
            204, 304,
        )
    }

    fun removeContainer(containerId: String, force: Boolean = true) {
        expect(
            transport.request(
                "DELETE", "/containers/${urlEncodePath(containerId)}?force=${if (force) "1" else "0"}",
                timeoutSeconds = 30.0,
            ),
            204, 404,
        )
    }

    /** `POST /containers/{id}/exec` — exec instance ki id lautata hai. */
    fun createExec(
        containerId: String,
        cmd: List<String>,
        env: List<String>,
        workingDir: String?,
        attachStdin: Boolean,
    ): String {
        val body = buildJsonObject {
            put("AttachStdin", attachStdin)
            put("AttachStdout", true)
            put("AttachStderr", true)
            put("Tty", false)
            if (workingDir != null) put("WorkingDir", workingDir)
            put("Env", buildJsonArray { for (e in env) add(JsonPrimitive(e)) })
            put("Cmd", buildJsonArray { for (c in cmd) add(JsonPrimitive(c)) })
        }
        val resp = expect(
            transport.request(
                "POST", "/containers/${urlEncodePath(containerId)}/exec",
                body = jsonBody(body), contentType = "application/json", timeoutSeconds = 30.0,
            ),
            201,
        )
        val parsed = json.parseToJsonElement(resp.text()).jsonObject
        return parsed["Id"]?.jsonPrimitive?.contentOrNull
            ?: throw DockerApiException(resp.statusCode, "exec create returned no Id")
    }

    /** Exec chalao aur raw multiplexed stream lautao (band karna caller ka kaam). */
    fun startExec(execId: String, stdinData: ByteArray?, timeoutSeconds: Double): DockerExecStream =
        transport.startExec(execId, stdinData, timeoutSeconds)

    /** `GET /exec/{id}/json` — chal raha ho toh null, warna exit code. */
    fun inspectExecExitCode(execId: String): Int? {
        val resp = transport.request("GET", "/exec/${urlEncodePath(execId)}/json", timeoutSeconds = 10.0)
        if (resp.statusCode != 200) return null
        val parsed = json.parseToJsonElement(resp.text()).jsonObject
        val running = parsed["Running"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: return null
        if (running) return null
        val code = parsed["ExitCode"]
        return (code as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    }

    /** `PUT /containers/{id}/archive` — tar container ke [destPath] par daalo. */
    fun uploadArchive(containerId: String, destPath: String, tarBytes: ByteArray) {
        expect(
            transport.request(
                "PUT", "/containers/${urlEncodePath(containerId)}/archive?path=${urlEncodeQuery(destPath)}",
                body = tarBytes, contentType = "application/x-tar", timeoutSeconds = 120.0,
            ),
            200,
        )
    }

    /** `GET /containers/{id}/archive` — [path] ka tar nikalo. */
    fun downloadArchive(containerId: String, path: String): ByteArray {
        val resp = expect(
            transport.request(
                "GET", "/containers/${urlEncodePath(containerId)}/archive?path=${urlEncodeQuery(path)}",
                timeoutSeconds = 120.0,
            ),
            200,
        )
        return resp.body
    }
}

// ---------------------------------------------------------------------------
// Safed helpers — asal docker.py ke module-level functions ke port
// ---------------------------------------------------------------------------

/** Fork-bomb guard (asal `_DEFAULT_PIDS_LIMIT`) — pids cgroup THREADS ginata hai. */
const val DOCKER_DEFAULT_PIDS_LIMIT: Long = 2048

/** Default shm (asal `_DEFAULT_SHM_SIZE = "1g"`) bytes me; Docker ka 64 MB default Chromium todta hai. */
const val DOCKER_DEFAULT_SHM_SIZE_BYTES: Long = 1073741824L

/** Egress label key (asal `docker_egress._EGRESS_LABEL_KEY`). */
const val DOCKER_EGRESS_LABEL_KEY: String = "hermes-egress"

/** Egress band hone par label value (asal `_egress_reuse_fingerprint` ka "off"). */
const val DOCKER_EGRESS_LABEL_OFF: String = "off"

private val DOCKER_LABEL_UNSAFE_RE = Regex("[^A-Za-z0-9_.-]")

/** Docker label-safe roop; khaali/invalid input -> "unknown" (asal `_sanitize_label_value`). */
fun sanitizeDockerLabelValue(value: String?): String {
    if (value.isNullOrEmpty()) return "unknown"
    val cleaned = DOCKER_LABEL_UNSAFE_RE.replace(value, "_").take(63)
    return cleaned.ifEmpty { "unknown" }
}

/** Dedup ki hui valid env-naam list (asal `_normalize_forward_env_names`). */
fun normalizeDockerForwardEnvNames(forwardEnv: List<String?>?): List<String> {
    val normalized = mutableListOf<String>()
    for (item in forwardEnv ?: emptyList()) {
        val key = item?.trim() ?: continue
        if (key.isEmpty()) continue
        if (!SHELL_ENV_NAME_RE.matches(key)) continue
        if (key !in normalized) normalized.add(key)
    }
    return normalized
}

/**
 * docker_env dict ko {String: String} me validate karo (asal `_normalize_env_dict`).
 * Python `str(value)` semantics: Boolean -> "True"/"False", baaki scalars seedha.
 */
fun normalizeDockerEnvDict(env: Map<String, Any?>?): Map<String, String> {
    if (env.isNullOrEmpty()) return emptyMap()
    val normalized = mutableMapOf<String, String>()
    for ((rawKey, value) in env) {
        val key = rawKey.trim()
        if (!SHELL_ENV_NAME_RE.matches(key)) continue
        normalized[key] = when (value) {
            is String -> value
            is Boolean -> if (value) "True" else "False"
            is Int, is Long, is Double, is Float -> value.toString()
            else -> continue
        }
    }
    return normalized
}

/**
 * Container reuse/orphan-reaping ki profile identity (asal `_container_identity`).
 * Bina shared key ke saaf profile naam; shared key ke saath sanitization
 * collisions ko alag karne ke liye sha256 digest suffix.
 */
fun dockerContainerIdentity(sharedKey: String, profileName: String): String {
    if (sharedKey.isEmpty()) return sanitizeDockerLabelValue(profileName)
    val digest = sha256Hex(sharedKey).substring(0, 12)
    return "${sanitizeDockerLabelValue(sharedKey).take(50)}-$digest"
}

private fun dockerJsonEscape(s: String): String {
    val sb = StringBuilder()
    for (ch in s) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
        }
    }
    return sb.toString()
}

/**
 * Reuse fingerprint: image + mount args + hermes home ka sha256 (24 hex),
 * Python `json.dumps(sort_keys=True, separators=(",", ":"))` wale canonical
 * payload par (asal `_reuse_environment_fingerprint`).
 *
 * Android farq: per-process tempdir wale "volatile" mounts yaha nahi hote
 * (woh host-side skills copy se aate the), isliye canonicalization ki
 * zaroorat nahi — saare mount args jaise hain waise hash hote hain.
 */
fun dockerReuseFingerprint(image: String, mountArgs: List<String>, hermesHome: String): String {
    val mounts = mountArgs.joinToString(",") { "\"${dockerJsonEscape(it)}\"" }
    val payload = "{\"hermes_home\":\"${dockerJsonEscape(hermesHome)}\"," +
        "\"image\":\"${dockerJsonEscape(image)}\",\"mount_args\":[$mounts]}"
    return sha256Hex(payload).substring(0, 24)
}

private val DOCKER_VOLUME_SPEC_RE = Regex("^(.+):(/[^:]+)(?::[^:]*)?$")

/** `host:container[:mode]` -> (host, container); drive-letter host apna colon rakhta hai. */
fun splitDockerVolumeSpec(spec: String): Pair<String, String>? {
    val match = DOCKER_VOLUME_SPEC_RE.matchEntire(spec.trim()) ?: return null
    return match.groupValues[1] to match.groupValues[2]
}

/** Koi volume spec [mount] ko claim karti hai ya nahi (trailing slash ignore). */
fun dockerMountTaken(volumeSpecs: List<String>, mount: String): Boolean {
    val target = mount.trimEnd('/').ifEmpty { "/" }
    for (spec in volumeSpecs) {
        val parsed = splitDockerVolumeSpec(spec) ?: continue
        if ((parsed.second.trimEnd('/').ifEmpty { "/" }) == target) return true
    }
    return false
}

private val DOCKER_NANOS_TRIM_RE = Regex("(\\.\\d{6})\\d+")

/**
 * Docker ka RFC3339 `FinishedAt` -> epoch millis; Docker ke never-finished
 * zero value aur unparseable input par null (= reap mat karo, asal jaisa).
 */
fun parseDockerFinishedAtMs(raw: String?): Long? {
    var value = raw?.trim() ?: return null
    if (value.isEmpty() || value.startsWith("0001-01-01")) return null
    value = DOCKER_NANOS_TRIM_RE.replace(value) { it.groupValues[1] }
    if (value.endsWith("Z")) value = value.dropLast(1) + "+00:00"
    return try {
        java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }
}

/**
 * Docker raw stream (Tty=false) ko (stdout, stderr) me alag karo.
 * Frame: 1 byte stream type (1=stdout, 2=stderr), 3 zero bytes, 4 byte
 * big-endian size, phir payload. Frame jaisa na lage toh poora blob
 * stdout maan lo (asal client bhi merged output hi deta tha).
 */
fun demultiplexDockerStream(bytes: ByteArray): Pair<String, String> {
    val stdout = StringBuilder()
    val stderr = StringBuilder()
    var offset = 0
    while (offset + 8 <= bytes.size) {
        val streamType = bytes[offset].toInt()
        if (streamType !in 0..2 || bytes[offset + 1].toInt() != 0 ||
            bytes[offset + 2].toInt() != 0 || bytes[offset + 3].toInt() != 0
        ) {
            break
        }
        val size = ((bytes[offset + 4].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 5].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 6].toInt() and 0xFF) shl 8) or
            (bytes[offset + 7].toInt() and 0xFF)
        if (size < 0 || offset + 8 + size > bytes.size) break
        val chunk = String(bytes, offset + 8, size, Charsets.UTF_8)
        when (streamType) {
            1 -> stdout.append(chunk)
            2 -> stderr.append(chunk)
        }
        offset += 8 + size
    }
    if (offset == 0 && bytes.isNotEmpty()) {
        return bytes.toString(Charsets.UTF_8) to ""
    }
    if (offset < bytes.size && offset > 0) {
        // Aakhri toota frame: bacha hua hissa stdout me (data ghum nahi hona chahiye).
        stdout.append(String(bytes, offset, bytes.size - offset, Charsets.UTF_8))
    }
    return stdout.toString() to stderr.toString()
}

/** Container-gone pehchanne wale output pattern (asal `_NO_CONTAINER_PATTERNS`). */
fun isDockerContainerGoneOutput(output: String): Boolean =
    output.contains("No such container") || output.contains("is not running") ||
        output.contains("no such container")

/**
 * `POST /containers/create` ka body — asal `docker run` ke security/resource
 * args ka Engine API roop. [binds] "host:container[:mode]" specs hain
 * (daemon-host paths), [tmpfs] destination -> options map hai.
 */
fun buildDockerCreateBody(
    image: String,
    cwd: String,
    labels: Map<String, String>,
    env: Map<String, String>,
    binds: List<String>,
    tmpfs: Map<String, String>,
    network: Boolean,
    cpu: Double,
    memoryMb: Int,
    diskMb: Int,
    shmSizeBytes: Long?,
    includePidsLimit: Boolean,
    containerUser: String?,
    useInit: Boolean,
    snapCompat: Boolean,
): JsonObject {
    val capAdd = mutableListOf("DAC_OVERRIDE", "CHOWN", "FOWNER")
    if (containerUser == null) {
        // --user na ho toh image ke init ko privilege drop ke liye chahiye
        // (asal _PRIVDROP_CAP_ARGS).
        capAdd.add("SETUID")
        capAdd.add("SETGID")
    }
    return buildJsonObject {
        put("Image", image)
        put("Cmd", buildJsonArray { add(JsonPrimitive("sleep")); add(JsonPrimitive("infinity")) })
        put("WorkingDir", cwd)
        put("Tty", false)
        put("OpenStdin", false)
        if (containerUser != null) put("User", containerUser)
        put("Labels", buildJsonObject { for ((k, v) in labels) put(k, v) })
        put("Env", buildJsonArray {
            for ((k, v) in env.entries.sortedBy { it.key }) add(JsonPrimitive("$k=$v"))
        })
        put("HostConfig", buildJsonObject {
            put("Binds", buildJsonArray { for (b in binds) add(JsonPrimitive(b)) })
            put("Tmpfs", buildJsonObject { for ((k, v) in tmpfs) put(k, v) })
            put("CapDrop", buildJsonArray { add(JsonPrimitive("ALL")) })
            put("CapAdd", buildJsonArray { for (c in capAdd) add(JsonPrimitive(c)) })
            if (!snapCompat) {
                put("SecurityOpt", buildJsonArray { add(JsonPrimitive("no-new-privileges")) })
            }
            if (useInit) put("Init", true)
            if (shmSizeBytes != null && shmSizeBytes > 0) put("ShmSize", shmSizeBytes)
            if (includePidsLimit) put("PidsLimit", DOCKER_DEFAULT_PIDS_LIMIT)
            if (cpu > 0) put("NanoCpus", (cpu * 1_000_000_000.0).toLong())
            if (memoryMb > 0) put("Memory", memoryMb.toLong() * 1024 * 1024)
            if (diskMb > 0) {
                // Asal --storage-opt size=; sirf overlay2/XFS-pquota par chalta
                // hai — daemon reject kare toh create error saaf dikhta hai.
                put("StorageOpt", buildJsonObject { put("size", "${diskMb}m") })
            }
            if (!network) put("NetworkMode", "none")
            put("AutoRemove", false)
        })
    }
}

// ---------------------------------------------------------------------------
// DockerEnvironment — Engine API client backend
// ---------------------------------------------------------------------------

private const val DOCKER_ENV_LABEL_KEY: String = "hermes-environment"
private val DOCKER_S6_INIT_ENTRYPOINTS: Set<String> =
    setOf("/init", "/package/admin/s6-overlay/command/init")

/**
 * Hardened Docker container execution — Engine API (HTTP) ke through.
 *
 * Constructor turant daemon check, container reuse/create aur session init
 * karta hai (asal `__init__` jaisa). Daemon endpoint configured na ho ya
 * daemon reachable na ho toh EnvironmentConnectionError — command kabhi
 * nakli roop se execute nahi hota.
 */
class DockerEnvironment(
    image: String,
    cwd: String = "/root",
    timeout: Int = 60,
    cpu: Double = 0.0,
    memory: Int = 0,
    disk: Int = 0,
    persistentFilesystem: Boolean = false,
    taskId: String = "default",
    volumes: List<String>? = null,
    forwardEnv: List<String>? = null,
    envDict: Map<String, Any?>? = null,
    network: Boolean = true,
    containerUser: String? = null,
    persistAcrossProcesses: Boolean = true,
    shmSizeBytes: Long? = DOCKER_DEFAULT_SHM_SIZE_BYTES,
    sharedContainerKey: String = "",
    snapCompat: Boolean = false,
    imagePinned: Boolean = false,
    profileName: String = "default",
    daemonHermesHome: String? = null,
    val settings: DockerDaemonSettings = DockerDaemonSettings(),
    transport: DockerTransport? = null,
    authHeaders: () -> Map<String, String> = { emptyMap() },
    hermesHome: File? = null,
    passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
    private val hermesEnvLoader: HermesEnvLoader? = null,
) : BaseEnvironment(
    cwd = if (cwd == "~") "/root" else cwd,
    timeout = timeout,
    env = normalizeDockerEnvDict(envDict),
    hermesHome = hermesHome,
    passthroughPolicy = passthroughPolicy,
    sudoSource = sudoSource,
) {
    override val profileScopedPassthrough: Boolean = true
    override val sudoNopasswdProbeSupported: Boolean = true

    private val imageValue: String = image
    private val diskMb: Int = disk
    private val persistent: Boolean = persistentFilesystem
    private val persistAcross: Boolean = persistAcrossProcesses
    private val imagePinnedValue: Boolean = imagePinned
    private val networkValue: Boolean = network
    private val forwardEnvList: List<String> = normalizeDockerForwardEnvNames(forwardEnv)
    private val envMap: Map<String, String> = normalizeDockerEnvDict(envDict)

    private lateinit var client: DockerApiClient
    private var containerId: String? = null
    private var labels: Map<String, String> = emptyMap()
    private var taskLabel: String = "default"
    private var profileLabel: String = "default"
    private var initEnvValues: Map<String, String> = emptyMap()
    private var initUnsetNames: Set<String> = emptySet()
    private var createBody: JsonObject? = null

    @Volatile private var containerGone: Boolean = false
    private val activeStream = AtomicReference<DockerExecStream?>(null)
    private var cleanupThread: Thread? = null

    init {
        val resolvedTransport = transport ?: run {
            if (!settings.configured) {
                throw EnvironmentConnectionError(
                    "Docker environment selected but no Docker daemon endpoint is configured. " +
                        "There is no Docker daemon on this phone — set terminal.docker_host to a " +
                        "Docker daemon on your host (for example tcp://192.168.1.10:2375).",
                    retryHint = "Configure the Docker daemon endpoint (terminal.docker_host) and retry, " +
                        "or switch the terminal backend to Local.",
                )
            }
            HttpURLConnectionDockerTransport(settings, authHeaders)
        }
        client = DockerApiClient(resolvedTransport, settings)
        ensureDaemonAvailable()

        taskLabel = sanitizeDockerLabelValue(taskId)
        profileLabel = dockerContainerIdentity(sharedContainerKey, profileName)

        // --- Mounts (asal _mount_args ka API roop) ---
        val userVolumeSpecs = (volumes ?: emptyList()).mapNotNull { raw ->
            val spec = raw.trim()
            if (spec.isEmpty() || !spec.contains(":")) null else spec
        }
        val binds = mutableListOf<String>()
        val tmpfs = mutableMapOf<String, String>()
        // Security tmpfs hamesha (asal _BASE_SECURITY_ARGS).
        tmpfs["/tmp"] = "rw,nosuid,size=512m"
        tmpfs["/var/tmp"] = "rw,noexec,nosuid,size=256m"
        val fingerprintMountArgs = mutableListOf<String>()
        fingerprintMountArgs.add("/tmp:rw,nosuid,size=512m")
        fingerprintMountArgs.add("/var/tmp:rw,noexec,nosuid,size=256m")

        val workspaceTaken = dockerMountTaken(userVolumeSpecs, "/workspace")
        val rootTaken = dockerMountTaken(userVolumeSpecs, "/root")
        val homeTaken = dockerMountTaken(userVolumeSpecs, "/home")
        if (persistent) {
            if (daemonHermesHome != null) {
                // Daemon-host par hi bante hain yeh dirs (daemon khud banata hai).
                val sandboxBase = daemonHermesHome.trimEnd('/') +
                    "/sandboxes/docker/" + sanitizeTaskIdForPath(taskId)
                if (!rootTaken) {
                    binds.add("$sandboxBase/home:/root")
                    fingerprintMountArgs.add("$sandboxBase/home:/root")
                }
                if (!workspaceTaken) {
                    binds.add("$sandboxBase/workspace:/workspace")
                    fingerprintMountArgs.add("$sandboxBase/workspace:/workspace")
                }
            }
            // daemonHermesHome na ho toh persistence reuse hue container ke
            // apne writable layer se aati hai — koi bind nahi.
        } else {
            if (!workspaceTaken) {
                tmpfs["/workspace"] = "rw,exec,size=10g"
                fingerprintMountArgs.add("/workspace:rw,exec,size=10g")
            }
            if (!homeTaken) {
                tmpfs["/home"] = "rw,exec,size=1g"
                fingerprintMountArgs.add("/home:rw,exec,size=1g")
            }
            if (!rootTaken) {
                tmpfs["/root"] = "rw,exec,size=1g"
                fingerprintMountArgs.add("/root:rw,exec,size=1g")
            }
        }
        binds.addAll(userVolumeSpecs)
        fingerprintMountArgs.addAll(userVolumeSpecs)

        // --- Labels ---
        val labelMap = mutableMapOf<String, String>()
        labelMap["hermes-agent"] = "1"
        labelMap["hermes-task-id"] = taskLabel
        labelMap["hermes-profile"] = profileLabel
        labelMap[DOCKER_EGRESS_LABEL_KEY] = DOCKER_EGRESS_LABEL_OFF
        if (sharedContainerKey.isEmpty()) {
            val homeForFingerprint = hermesHome?.absolutePath ?: defaultHermesHome().absolutePath
            labelMap[DOCKER_ENV_LABEL_KEY] =
                dockerReuseFingerprint(imageValue, fingerprintMountArgs, homeForFingerprint)
        }
        labels = labelMap

        // s6-overlay images ka apna /init PID 1 hota hai: --init skip aur
        // /run exec (asal _image_uses_init_entrypoint jaisa, API inspect se).
        val s6Init = imageUsesInitEntrypoint(imageValue)
        tmpfs["/run"] = if (s6Init) "rw,exec,nosuid,size=64m" else "rw,noexec,nosuid,size=64m"

        createBody = buildDockerCreateBody(
            image = imageValue,
            cwd = this.cwd,
            labels = labelMap,
            env = envMap,
            binds = binds,
            tmpfs = tmpfs,
            network = networkValue,
            cpu = cpu,
            memoryMb = memory,
            diskMb = diskMb,
            shmSizeBytes = shmSizeBytes,
            includePidsLimit = cpu > 0 || memory > 0,
            containerUser = containerUser,
            useInit = !s6Init && !snapCompat,
            snapCompat = snapCompat,
        )

        val reused = persistAcross && attachExistingContainer()
        if (!reused) {
            containerId = dockerRun(this.cwd)
        }
        buildInitEnv()
        initSession()
    }

    // --- Daemon availability (asal _ensure_docker_available ka API roop) ---

    private fun ensureDaemonAvailable() {
        val pingOk = try {
            client.ping(5.0)
        } catch (e: Exception) {
            throw daemonUnavailable()
        }
        if (pingOk) return
        try {
            client.version(5.0)
        } catch (e: Exception) {
            throw daemonUnavailable()
        }
    }

    private fun daemonUnavailable(): EnvironmentConnectionError = EnvironmentConnectionError(
        "Docker daemon is not responding at ${settings.baseUrl ?: "(no endpoint configured)"}. " +
            "Ensure Docker is running on the host and try again.",
        retryHint = "Start Docker on the host (e.g. `systemctl start docker` or launch Docker Desktop), " +
            "then retry — or switch the terminal backend to Local.",
    )

    private fun imageUsesInitEntrypoint(image: String): Boolean {
        val entrypoint = client.imageEntrypoint(image) ?: return false
        val first = entrypoint.firstOrNull()?.trim() ?: return false
        return first in DOCKER_S6_INIT_ENTRYPOINTS
    }

    // --- Passthrough env (asal _resolve_passthrough_env) ---

    private fun resolveDockerPassthrough(): Pair<Map<String, String>, Set<String>> =
        resolvePassthroughEnv(
            explicitForward = forwardEnvList,
            hermesEnvLoader = hermesEnvLoader,
            passthroughKeys = passthroughPolicy.getAllPassthrough(),
            multiplexActive = passthroughPolicy.isMultiplexActive(),
            isGlobalEnv = { name -> passthroughPolicy.isGlobalEnv(name) },
            resolvePassthroughValue = { name, fallback ->
                passthroughPolicy.resolvePassthroughValue(name, fallback)
            },
            processEnv = passthroughPolicy.processEnv(),
        )

    override fun additionalProfileScopedPassthroughNames(): Iterable<String> = forwardEnvList

    private fun buildInitEnv() {
        val (passthrough, unsets) = resolveDockerPassthrough()
        val merged = LinkedHashMap<String, String>()
        merged.putAll(envMap)
        merged.putAll(passthrough)
        for (name in unsets) merged.remove(name)
        initEnvValues = merged
        initUnsetNames = unsets
    }

    // --- Container lifecycle ---

    private fun imageAvailableLocally(): Boolean =
        client.imageExists(imageValue) || client.pullImage(imageValue)

    /** Label filters se reuse-layak container dhoondo: running pehle, warna pehla. */
    private fun findReusableContainer(): Pair<String, String>? {
        val filters = mutableMapOf<String, String>()
        filters["hermes-agent"] = "1"
        filters["hermes-task-id"] = taskLabel
        filters["hermes-profile"] = profileLabel
        filters[DOCKER_EGRESS_LABEL_KEY] = DOCKER_EGRESS_LABEL_OFF
        labels[DOCKER_ENV_LABEL_KEY]?.let { filters[DOCKER_ENV_LABEL_KEY] = it }
        val entries = try {
            client.listContainers(filters, all = true)
        } catch (_: Exception) {
            return null
        }
        var running: Pair<String, String>? = null
        var first: Pair<String, String>? = null
        for (entry in entries) {
            val cid = (entry["Id"] as? JsonPrimitive)?.contentOrNull ?: continue
            val state = ((entry["State"] as? JsonPrimitive)?.contentOrNull ?: "").lowercase()
            if (first == null) first = cid to state
            if (state == "running" && running == null) running = cid to state
        }
        return running ?: first
    }

    /**
     * Pichhle process ke labeled container se attach (asal
     * `_attach_existing_container`): image badlav par default image ho toh
     * purana sandbox bachta hai, pinned image ho aur naya image mil jaye
     * toh recreate; network lockdown (`network=false`) par bridge container
     * hata kar fresh banta hai.
     */
    private fun attachExistingContainer(): Boolean {
        val existing = findReusableContainer() ?: return false
        val (cid, state) = existing
        val inspect = try {
            client.inspectContainer(cid)
        } catch (_: Exception) {
            null
        }
        val actualImage =
            ((inspect?.get("Config") as? JsonObject)?.get("Image") as? JsonPrimitive)?.contentOrNull
        if (actualImage != null && actualImage != imageValue) {
            if (!imagePinnedValue) {
                // Default image badla hai — user ka sandbox wahi rakho.
            } else if (!imageAvailableLocally()) {
                // Replacement image mil hi nahi sakta — purana sandbox rakho.
            } else {
                try {
                    client.removeContainer(cid, force = true)
                } catch (_: Exception) {
                }
                return false
            }
        }
        if (!networkValue) {
            val mode =
                ((inspect?.get("HostConfig") as? JsonObject)?.get("NetworkMode") as? JsonPrimitive)
                    ?.contentOrNull
            if (mode != "none") {
                // Air-gap config ke khilaf networked container — hata kar fresh.
                try {
                    client.removeContainer(cid, force = true)
                } catch (_: Exception) {
                }
                return false
            }
        }
        if (state != "running") {
            try {
                client.startContainer(cid)
            } catch (_: Exception) {
                return false
            }
        }
        containerId = cid
        return true
    }

    /** Fresh container create + start (asal `_docker_run`); fail par naam se saaf. */
    private fun dockerRun(cwd: String): String {
        val body = createBody ?: throw RuntimeException("container create body not built")
        val name = "hermes-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val id = try {
            val createdId = client.createContainer(name, body, timeoutSeconds = 120.0)
            client.startContainer(createdId)
            createdId
        } catch (e: Exception) {
            try {
                client.removeContainer(name, force = true)
            } catch (_: Exception) {
            }
            throw e
        }
        @Suppress("UNUSED_VARIABLE")
        val unusedCwd = cwd // create body me WorkingDir pehle se hai (asal -w jaisa)
        return id
    }

    /** Container gayab ho gaya ho toh reuse/create se dobara banao (asal `_recreate_container`). */
    private fun recreateContainer(): Boolean {
        containerId = null
        val existing = findReusableContainer()
        if (existing != null) {
            val (cid, state) = existing
            if (state == "running") {
                containerId = cid
            } else {
                try {
                    client.startContainer(cid)
                    containerId = cid
                } catch (_: Exception) {
                }
            }
        }
        if (containerId == null) {
            try {
                containerId = dockerRun(this.cwd)
            } catch (_: Exception) {
                return false
            }
        }
        try {
            snapshotReady = false
            initSession()
        } catch (_: Exception) {
            return false
        }
        markRecreated()
        return true
    }

    // --- Command execution ---

    override fun execute(
        command: String,
        cwd: String,
        timeout: Int?,
        stdinData: String?,
        rewriteCompoundBackground: Boolean,
        boundedCapture: Boolean,
        yieldHandler: ((EnvProcessHandle, String) -> Map<String, Any?>?)?,
    ): MutableMap<String, Any?> {
        containerGone = false
        var result = super.execute(
            command, cwd, timeout, stdinData, rewriteCompoundBackground, boundedCapture, yieldHandler,
        )
        val rc = (result["returncode"] as? Int) ?: 0
        val output = (result["output"] as? String) ?: ""
        if (rc != 0 && persistAcross &&
            (containerGone || isDockerContainerGoneOutput(output)) && recreateContainer()
        ) {
            containerGone = false
            result = super.execute(
                command, cwd, timeout, stdinData, rewriteCompoundBackground, boundedCapture, yieldHandler,
            )
        }
        return result
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        val cid = containerId ?: throw RuntimeException("Container not started")
        var envValues: Map<String, String> = emptyMap()
        var unsetNames: Set<String> = emptySet()
        if (login) {
            envValues = initEnvValues
            unsetNames = initUnsetNames
        } else if (profileScopedPassthrough) {
            val (passthrough, unsets) = resolveDockerPassthrough()
            envValues = passthrough
            unsetNames = unsets
        }
        val argv = bashArgv(prependUnset(cmdString, unsetNames), login)
        val envList = envValues.entries.sortedBy { it.key }.map { "${it.key}=${it.value}" }
        return ThreadedProcessHandle(
            execFn = { execOnce(cid, argv, envList, stdinData, timeout) },
            cancelFn = {
                try {
                    activeStream.get()?.close()
                } catch (_: Exception) {
                }
            },
        )
    }

    /**
     * Ek exec chalao. Daemon-side fail (container gayab, exec refuse) CLI
     * jaisa output + returncode 1 banta hai — asal `docker exec` bhi stderr
     * par message dekar nonzero deta tha, phenkta nahi tha.
     */
    private fun execOnce(
        cid: String,
        argv: List<String>,
        envList: List<String>,
        stdinData: String?,
        timeoutSeconds: Int,
    ): Pair<String, Int> {
        val execId = try {
            client.createExec(cid, argv, envList, workingDir = null, attachStdin = stdinData != null)
        } catch (e: Exception) {
            val msg = dockerErrorText(e)
            if (isDockerContainerGoneOutput(msg)) containerGone = true
            return msg to 1
        }
        var stream: DockerExecStream? = null
        try {
            stream = client.startExec(execId, stdinData?.toByteArray(Charsets.UTF_8), timeoutSeconds + 10.0)
            activeStream.set(stream)
            val raw = stream.readFully()
            val (out, err) = demultiplexDockerStream(raw)
            var code: Int? = null
            var attempts = 0
            while (code == null && attempts < 50) {
                code = try {
                    client.inspectExecExitCode(execId)
                } catch (_: Exception) {
                    null
                }
                if (code == null) {
                    Thread.sleep(100)
                    attempts++
                }
            }
            return (out + err) to (code ?: 1)
        } catch (e: Exception) {
            val msg = dockerErrorText(e)
            if (isDockerContainerGoneOutput(msg)) containerGone = true
            return msg to 1
        } finally {
            if (stream != null) activeStream.compareAndSet(stream, null)
            try {
                stream?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun dockerErrorText(e: Exception): String = when (e) {
        is DockerApiException -> e.daemonMessage
        else -> e.message ?: e.toString()
    }

    // --- File transfer (Engine API archive — bind mounts ke alawa ka raasta) ---

    /** Tar bytes container ke [destPath] par daalo (`PUT archive`). */
    fun uploadArchive(destPath: String, tarBytes: ByteArray) {
        val cid = containerId ?: throw RuntimeException("Container not started")
        client.uploadArchive(cid, destPath, tarBytes)
    }

    /** [path] ka tar nikalo (`GET archive`). */
    fun downloadArchive(path: String): ByteArray {
        val cid = containerId ?: throw RuntimeException("Container not started")
        return client.downloadArchive(cid, path)
    }

    /** Abhi ka container id (diagnostics/tests ke liye); null jab detached ho. */
    fun currentContainerId(): String? = containerId

    // --- Cleanup ---

    /**
     * Persist mode (default): container RUNNING rehta hai, sirf handle
     * chhodta hai. Warna background thread par stop + rm -f (asal jaisa) —
     * [waitForCleanup] se join ho sakta hai.
     */
    override fun cleanup() {
        val cid = containerId ?: return
        containerId = null
        if (persistAcross) return
        val c = client
        val t = Thread {
            try {
                c.stopContainer(cid, timeoutSeconds = 10)
            } catch (_: Exception) {
            }
            try {
                c.removeContainer(cid, force = true)
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.name = "hermes-cleanup-" + cid.take(12)
        synchronized(TEARDOWN_LOCK) { TEARDOWN_THREADS.add(t) }
        cleanupThread = t
        t.start()
    }

    /** Cleanup thread ka intezaar karo (atexit hook jaisa); thread na ho toh true. */
    fun waitForCleanup(timeoutSeconds: Double = 30.0): Boolean {
        val t = cleanupThread ?: return true
        if (!t.isAlive) return true
        t.join((timeoutSeconds * 1000).toLong())
        return !t.isAlive
    }

    companion object {
        private val TEARDOWN_LOCK = Any()
        private val TEARDOWN_THREADS: MutableSet<Thread> = mutableSetOf()

        /** Saare in-flight teardown workers join karo (asal `wait_for_all_teardowns`). */
        fun waitForAllTeardowns(timeoutSeconds: Double = 15.0): Boolean {
            val deadlineMs = System.currentTimeMillis() + (timeoutSeconds * 1000).toLong()
            while (true) {
                val pending = synchronized(TEARDOWN_LOCK) {
                    TEARDOWN_THREADS.removeAll { !it.isAlive }
                    TEARDOWN_THREADS.toList()
                }
                if (pending.isEmpty()) return true
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0) return false
                pending[0].join(remaining)
            }
        }

        /**
         * Purane hermes-tagged EXITED containers saaf karo (asal
         * `reap_orphan_containers`): sirf exited, sirf diye gaye profile ke,
         * sirf jinka FinishedAt [maxAgeSeconds] se purana ho. Running
         * containers ko haath nahi lagta (sibling process ke ho sakte hain).
         * Endpoint unconfigured ho toh 0.
         */
        fun reapOrphanContainers(
            settings: DockerDaemonSettings,
            transport: DockerTransport? = null,
            maxAgeSeconds: Int = 600,
            profileFilter: String? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): Int {
            if (!settings.configured && transport == null) return 0
            val client = DockerApiClient(
                transport ?: HttpURLConnectionDockerTransport(settings),
                settings,
            )
            val labelFilters = mutableMapOf<String, String>("hermes-agent" to "1")
            if (profileFilter != null) {
                labelFilters["hermes-profile"] = sanitizeDockerLabelValue(profileFilter)
            }
            val listing = try {
                client.listContainers(labelFilters, all = true)
            } catch (_: Exception) {
                return 0
            }
            var removed = 0
            for (entry in listing) {
                val state = (entry["State"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (state != "exited") continue
                val cid = (entry["Id"] as? JsonPrimitive)?.contentOrNull ?: continue
                val inspect = try {
                    client.inspectContainer(cid)
                } catch (_: Exception) {
                    null
                } ?: continue
                val finishedRaw =
                    ((inspect["State"] as? JsonObject)?.get("FinishedAt") as? JsonPrimitive)?.contentOrNull
                val finishedMs = parseDockerFinishedAtMs(finishedRaw) ?: continue
                val ageSeconds = (nowMs - finishedMs) / 1000
                if (ageSeconds < maxAgeSeconds) continue
                // Bina force ke: sibling ne beech me start kar diya ho toh
                // daemon khud mana kar dega — yahi asal ka atomic recheck hai.
                try {
                    client.removeContainer(cid, force = false)
                    removed++
                } catch (_: Exception) {
                }
            }
            return removed
        }
    }
}
