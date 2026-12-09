package com.hermes.agent.skills

import java.io.File
import java.net.InetAddress
import java.net.URI
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Skills Hub ki haalat — raaste, HTTP, index cache, lock file,
 * taps aur audit log. Asal `tools/skills_hub.py` (facade/state
 * wala hissa) ka Kotlin roop.
 *
 * Raaste har call par [skillsRoot] se bante hain (asal bhi
 * per-call resolve karta tha taaki profile badlaav turant dikhe)।
 * Saare tareeqe blocking hain — bulane wala IO dispatcher par ho
 * (adapters apne suspend tareeqon me `withContext(IO)` karte hain)।
 *
 * Asal se jaan-bujh kar farq:
 * - Website-policy (`check_website_access`) ka native saathi abhi
 *   nahi hai; [HubHttp.websiteBlocked] ek hook hai jo default roop
 *   se kuch nahi rokta. SSRF jaanch poori hai (har redirect hop par
 *   dobara), kyunki wahi asal suraksha seema hai।
 * - HTTP client OkHttp hai (httpx ki jagah) — app ka apna stack।
 */

class HubPaths(val skillsRoot: File) {
    val hubDir: File get() = File(skillsRoot, ".hub")
    val lockFile: File get() = File(hubDir, "lock.json")
    val quarantineDir: File get() = File(hubDir, "quarantine")
    val auditLog: File get() = File(hubDir, "audit.log")
    val tapsFile: File get() = File(hubDir, "taps.json")
    val indexCacheDir: File get() = File(hubDir, "index-cache")
    val scanCacheDir: File get() = File(hubDir, "scan-cache")
}

internal val hubJson = Json { ignoreUnknownKeys = true }

internal fun hubNowIso(): String =
    OffsetDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

class HubHttpResponse(
    val statusCode: Int,
    val body: ByteArray,
    val headers: Map<String, String>
) {
    fun text(): String = String(body, Charsets.UTF_8)
    fun jsonOrNull(): JsonElement? = try {
        hubJson.parseToJsonElement(text())
    } catch (e: Exception) {
        null
    }

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

object HubHttp {
    const val MAX_REDIRECTS = 5
    const val DEFAULT_TIMEOUT_SEC = 20

    private val plainClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .build()
    private val noRedirectClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .build()

    /** Website-policy hook: host ke liye block wajah, ya null = ijazat. Default: koi block nahi. */
    @Volatile
    var websiteBlocked: (String) -> String? = { null }

    private fun clientWithTimeout(base: OkHttpClient, timeoutSec: Int): OkHttpClient =
        base.newBuilder()
            .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .build()

    private fun buildUrl(url: String, params: Map<String, String>?): String {
        if (params.isNullOrEmpty()) return url
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val b = httpUrl.newBuilder()
        for ((k, v) in params) b.addQueryParameter(k, v)
        return b.build().toString()
    }

    private fun execute(
        client: OkHttpClient, url: String, headers: Map<String, String>?, timeoutSec: Int
    ): HubHttpResponse? {
        return try {
            val req = Request.Builder().url(url)
            headers?.forEach { (k, v) -> req.header(k, v) }
            clientWithTimeout(client, timeoutSec).newCall(req.build()).execute().use { resp ->
                val hdrs = HashMap<String, String>()
                for (name in resp.headers.names()) hdrs[name] = resp.headers[name] ?: ""
                HubHttpResponse(resp.code, resp.body?.bytes() ?: ByteArray(0), hdrs)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Saada (unguarded) GET — asal `_skills_hub_http_get`/`httpx.get` ka roop. Galti par null nahi, response ya null (transport fail). */
    fun get(
        url: String,
        timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
        headers: Map<String, String>? = null,
        params: Map<String, String>? = null,
        followRedirects: Boolean = true
    ): HubHttpResponse? {
        val client = if (followRedirects) plainClient else noRedirectClient
        return execute(client, buildUrl(url, params), headers, timeoutSec)
    }

    /** SSRF jaanch: sirf http/https, aur host ke saare pate public hone chahiye. */
    fun isSafeUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return false
        }
        if (uri.scheme != "http" && uri.scheme != "https") return false
        val host = uri.host ?: return false
        return try {
            val addrs = InetAddress.getAllByName(host)
            addrs.isNotEmpty() && addrs.none {
                it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress ||
                    it.isMulticastAddress || it.isAnyLocalAddress
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * SSRF + redirect-target jaanch ke saath GET (asal
     * `_guarded_http_get`): har hop dobara jaancha jata hai,
     * seema [MAX_REDIRECTS]। Block/fail par null।
     */
    fun guardedGet(
        url: String,
        timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
        headers: Map<String, String>? = null,
        params: Map<String, String>? = null
    ): HubHttpResponse? {
        var currentUrl = buildUrl(url, params)
        var currentParams: Map<String, String>? = null // params sirf pehle hop par (asal stream jaisa vyavhaar GET ke liye)
        val redirectCodes = setOf(301, 302, 303, 307, 308)
        for (hop in 0..MAX_REDIRECTS) {
            if (!isSafeUrl(currentUrl)) return null
            val host = try {
                URI(currentUrl).host ?: ""
            } catch (e: Exception) {
                ""
            }
            if (websiteBlocked(host) != null) return null
            val resp = execute(noRedirectClient, buildUrl(currentUrl, currentParams), headers, timeoutSec)
                ?: return null
            if (resp.statusCode in redirectCodes) {
                val location = resp.header("location") ?: return null
                currentUrl = try {
                    URI(currentUrl).resolve(location).toString()
                } catch (e: Exception) {
                    return null
                }
                currentParams = null
                continue
            }
            return resp
        }
        return null
    }

    /** Guarded GET ka text roop (200 par body, warna null) — adapters ka `_fetch_text`. */
    fun guardedText(url: String, timeoutSec: Int = DEFAULT_TIMEOUT_SEC): String? {
        val resp = guardedGet(url, timeoutSec = timeoutSec)
        return if (resp != null && resp.statusCode == 200) resp.text() else null
    }

    /** Guarded GET ka bytes roop — adapters ka `_fetch_bytes`. */
    fun guardedBytes(url: String, timeoutSec: Int = DEFAULT_TIMEOUT_SEC): ByteArray? {
        val resp = guardedGet(url, timeoutSec = timeoutSec)
        return if (resp != null && resp.statusCode == 200) resp.body else null
    }

    /** Saada GET + JSON (200 par parse, warna null) — asal `_get_json`. */
    fun getJson(
        url: String,
        timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
        headers: Map<String, String>? = null,
        params: Map<String, String>? = null,
        followRedirects: Boolean = false
    ): JsonElement? {
        val resp = get(url, timeoutSec, headers, params, followRedirects) ?: return null
        return if (resp.statusCode == 200) resp.jsonOrNull() else null
    }

    /** Saada GET ka text (200 par body, warna null) — asal `_get_text`. */
    fun getText(
        url: String,
        timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
        headers: Map<String, String>? = null,
        params: Map<String, String>? = null,
        followRedirects: Boolean = false
    ): String? {
        val resp = get(url, timeoutSec, headers, params, followRedirects) ?: return null
        return if (resp.statusCode == 200) resp.text() else null
    }
}

/** Hub state ka ek set — paths + cache + lock + taps, ek skills root ke liye. */
class SkillsHubState(val paths: HubPaths) {

    companion object {
        const val INDEX_CACHE_TTL_SEC = 3600L // 1 ghanta (asal INDEX_CACHE_TTL)
    }

    // ---------------------------------------------------------------
    // Index cache (har adapter ka sajha)
    // ---------------------------------------------------------------

    /** `path` se parsed JSON jab file maujood ho aur `ttlSec` se nayi ho. */
    fun readJsonIfFresh(path: File, ttlSec: Long): JsonElement? {
        return try {
            if (!path.isFile) return null
            if ((System.currentTimeMillis() - path.lastModified()) / 1000 > ttlSec) return null
            val raw = path.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            hubJson.parseToJsonElement(raw)
        } catch (e: Exception) {
            null
        }
    }

    fun readIndexCache(key: String): JsonElement? =
        readJsonIfFresh(File(paths.indexCacheDir, "$key.json"), INDEX_CACHE_TTL_SEC)

    fun writeIndexCache(key: String, data: JsonElement) {
        try {
            paths.indexCacheDir.mkdirs()
            // Cache files me bina-jaanchi community text hoti hai
            // (prompt injection ki sambhavna); .ignore search tools
            // ko hub dir se bahar rakhta hai (asal bhi yahi karta hai)।
            val ignoreFile = File(paths.hubDir, ".ignore")
            if (!ignoreFile.exists()) {
                try {
                    ignoreFile.writeText("# Exclude hub internals from search tools\n*\n", Charsets.UTF_8)
                } catch (e: Exception) {
                    // best-effort
                }
            }
            File(paths.indexCacheDir, "$key.json")
                .writeText(hubJson.encodeToString(JsonElement.serializer(), data), Charsets.UTF_8)
        } catch (e: Exception) {
            // Cache likhna kabhi kaam nahi rokta.
        }
    }

    /** SkillMeta list shared index cache se, ya miss/expiry par null. */
    fun cachedMetas(key: String): List<SkillMeta>? {
        val cached = readIndexCache(key) ?: return null
        val arr = cached as? JsonArray ?: return null
        return try {
            arr.map { SkillMeta.fromJson(it.jsonObject) }
        } catch (e: Exception) {
            null
        }
    }

    fun cacheMetas(key: String, metas: List<SkillMeta>) {
        writeIndexCache(key, JsonArray(metas.map { it.toJson() }))
    }

    /**
     * Shared-cache memo (asal `_memo_json`): cache value `valid`
     * pass kare toh wahi, warna `compute()` chalega aur non-null
     * natija wapas likha jayega।
     */
    fun memoJson(
        key: String,
        compute: () -> JsonElement?,
        valid: (JsonElement?) -> Boolean = { it != null }
    ): JsonElement? {
        val cached = readIndexCache(key)
        if (valid(cached)) return cached
        val data = compute()
        if (data != null) writeIndexCache(key, data)
        return data
    }

    // ---------------------------------------------------------------
    // Lock file + taps + audit
    // ---------------------------------------------------------------

    fun ensureHubDirs() {
        paths.hubDir.mkdirs()
        paths.quarantineDir.mkdirs()
        paths.indexCacheDir.mkdirs()
        if (!paths.lockFile.exists()) {
            paths.lockFile.writeText("{\"version\": 1, \"installed\": {}}\n", Charsets.UTF_8)
        }
        if (!paths.auditLog.exists()) {
            paths.auditLog.writeText("", Charsets.UTF_8)
        }
        if (!paths.tapsFile.exists()) {
            paths.tapsFile.writeText("{\"taps\": []}\n", Charsets.UTF_8)
        }
    }

    /** Ek audit line jodo (best-effort) — asal `append_audit_log`. */
    fun appendAuditLog(
        action: String, skillName: String, source: String,
        trustLevel: String, verdict: String, extra: String = ""
    ) {
        try {
            paths.hubDir.mkdirs()
            val timestamp = OffsetDateTime.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))
            val parts = ArrayList<String>()
            parts.add(timestamp)
            parts.add(action)
            parts.add(skillName)
            parts.add("$source:$trustLevel")
            parts.add(verdict)
            if (extra.isNotEmpty()) parts.add(extra)
            paths.auditLog.appendText(parts.joinToString(" ") + "\n", Charsets.UTF_8)
        } catch (e: Exception) {
            // Audit kabhi kaam nahi rokta.
        }
    }
}

/** `skills/.hub/lock.json` — install hue hub skills ka provenance record (asal HubLockFile)। */
class HubLockFile(private val paths: HubPaths) {

    private fun read(): JsonObject {
        return try {
            val raw = paths.lockFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            hubJson.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            buildJsonObject {
                put("version", JsonPrimitive(1))
                put("installed", buildJsonObject { })
            }
        }
    }

    private fun write(data: JsonObject) {
        paths.lockFile.parentFile?.mkdirs()
        val pretty = Json { ignoreUnknownKeys = true; prettyPrint = true }
        paths.lockFile.writeText(pretty.encodeToString(JsonObject.serializer(), data) + "\n", Charsets.UTF_8)
    }

    fun load(): JsonObject = read()

    private fun installedMap(data: JsonObject): JsonObject =
        (data["installed"] as? JsonObject) ?: buildJsonObject { }

    fun recordInstall(
        name: String,
        source: String,
        identifier: String,
        trustLevel: String,
        scanVerdict: String,
        skillHash: String,
        installPath: String,
        files: List<String>,
        metadata: JsonObject = buildJsonObject { },
        scanProvenance: JsonObject = buildJsonObject { }
    ) {
        // Naam aur install-path ka AAKAAR likhne ke samay jaancho:
        // zehreeli lock entry hi uninstall ke rmtree-escape ki shart hai।
        val safeName = hubValidateSkillName(name)
        val safeInstallPath = hubNormalizeLockInstallPath(installPath, safeName)
        val data = read()
        val now = hubNowIso()
        val entry = buildJsonObject {
            put("source", JsonPrimitive(source))
            put("identifier", JsonPrimitive(identifier))
            put("trust_level", JsonPrimitive(trustLevel))
            put("scan_verdict", JsonPrimitive(scanVerdict))
            put("content_hash", JsonPrimitive(skillHash))
            put("install_path", JsonPrimitive(safeInstallPath))
            put("files", JsonArray(files.map { JsonPrimitive(it) }))
            put("metadata", metadata)
            put("scan_provenance", scanProvenance)
            put("installed_at", JsonPrimitive(now))
            put("updated_at", JsonPrimitive(now))
        }
        val newInstalled = JsonObject(installedMap(data) + (safeName to entry))
        write(JsonObject(data + ("installed" to newInstalled)))
    }

    fun recordUninstall(name: String) {
        val data = read()
        val newInstalled = JsonObject(installedMap(data) - name)
        write(JsonObject(data + ("installed" to newInstalled)))
    }

    fun getInstalled(name: String): JsonObject? = installedMap(read())[name]?.jsonObject

    fun listInstalled(): List<JsonObject> =
        installedMap(read()).map { (name, entry) ->
            val o = entry.jsonObject
            buildJsonObject {
                put("name", JsonPrimitive(name))
                for ((k, v) in o) put(k, v)
            }
        }
}

/** `skills/.hub/taps.json` — custom GitHub repo sources (asal TapsManager)। */
class TapsManager(private val paths: HubPaths) {

    fun load(): List<JsonObject> {
        return try {
            val raw = paths.tapsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val obj = hubJson.parseToJsonElement(raw).jsonObject
            (obj["taps"] as? JsonArray)?.map { it.jsonObject } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(taps: List<JsonObject>) {
        paths.tapsFile.parentFile?.mkdirs()
        val pretty = Json { ignoreUnknownKeys = true; prettyPrint = true }
        val data = buildJsonObject { put("taps", JsonArray(taps)) }
        paths.tapsFile.writeText(pretty.encodeToString(JsonObject.serializer(), data) + "\n", Charsets.UTF_8)
    }

    /** Tap jodo. Pehle se ho toh false. */
    fun add(repo: String, path: String = "skills/"): Boolean {
        val taps = load()
        if (taps.any { it.str("repo") == repo }) return false
        save(taps + buildJsonObject {
            put("repo", JsonPrimitive(repo))
            put("path", JsonPrimitive(path))
        })
        return true
    }

    /** Repo se tap hatao. Na mile toh false. */
    fun remove(repo: String): Boolean {
        val taps = load()
        val newTaps = taps.filter { it.str("repo") != repo }
        if (newTaps.size == taps.size) return false
        save(newTaps)
        return true
    }

    fun listTaps(): List<JsonObject> = load()
}
