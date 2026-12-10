package com.hermes.agent.tools

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Browser session seam — PARITY_LIST §6 browser tools ka Android aadhaar.
//
// Asal Hermes me browser tools ek asal browser (agent-browser CLI / CDP /
// cloud provider) par chalte hain aur saare tools ek hi "current page"
// session saajha karte hain: pehle browser_navigate, phir snapshot ke
// ref (@e1, @e2...) se click/type. Android roop me wahi bandobast yaha
// hai: BrowserSession ek interface hai jiske peeche WebViewBrowserSession
// (in-app WebView) asal implementation hai. Koi session na juda ho toh
// har tool imaandar error deta hai — nakli kamyabi kabhi nahi.

/** Ek page-load ka natija (asal browser_navigate ke url/title). */
data class BrowserPageInfo(val url: String, val title: String)

/** Snapshot ka natija: accessibility-tree jaisa text + interactive ginati. */
data class BrowserSnapshotData(val text: String, val elementCount: Int)

/** Page ki ek image (asal browser_get_images: src, alt, natural size). */
data class BrowserImageInfo(val src: String, val alt: String, val width: Int, val height: Int)

/** Ek console entry (asal browser_console ke messages). */
data class BrowserConsoleEntry(val type: String, val text: String)

/** Khula hua native JS dialog (snapshot ke pending_dialogs jaisa). */
data class BrowserDialogInfo(
    val id: String,
    val type: String,
    val message: String,
    val defaultText: String = ""
)

/** Session ki imaandar galti — tool ise success:false me badal deta hai. */
class BrowserSessionException(message: String) : Exception(message)

/**
 * Ek browser session (ek current page). Saare tareeke asal browser
 * command ke barabar hain; jo kaam na ho sake waha
 * BrowserSessionException — kabhi chup-chaap nakli safalta nahi.
 */
interface BrowserSession {
    /** Koi page khula hai ya nahi (navigate se pehle false). */
    val hasPage: Boolean

    /** Current page ka URL; page na ho toh null. */
    fun currentUrl(): String?

    /** URL load karo; load pura hone par page info. */
    suspend fun navigate(url: String): BrowserPageInfo

    /** Accessibility-tree snapshot; full=true par pura page text bhi. */
    suspend fun snapshot(full: Boolean): BrowserSnapshotData

    /** Snapshot wale ref (bina @ ke, jaise "e5") par click. */
    suspend fun click(ref: String)

    /** Ref wale field ko saaf karke text bharna (asal fill semantics). */
    suspend fun type(ref: String, text: String)

    /** Direction "up"/"down" — lagbhag aadha viewport (500px). */
    suspend fun scroll(direction: String)

    /** History me peeche; naye page ka URL lautata hai. */
    suspend fun back(): String

    /** Keyboard key dabana (Enter, Tab, Escape, ArrowDown...). */
    suspend fun press(key: String)

    /** Page context me JS evaluate karke JSON natija (console expression). */
    suspend fun evalJson(expression: String): JsonElement?

    /** Console messages; clear=true par padhne ke baad buffer saaf. */
    suspend fun consoleEntries(clear: Boolean): List<BrowserConsoleEntry>

    /** Uncaught JS errors; clear=true par padhne ke baad saaf. */
    suspend fun jsErrors(clear: Boolean): List<String>

    /** Page ki images (data: URI wali chhod kar). */
    suspend fun images(): List<BrowserImageInfo>

    /** Viewport ka PNG screenshot; annotate=true par ref number overlay. */
    suspend fun screenshotPng(annotate: Boolean): ByteArray?

    /** Abhi khule hue native dialogs. */
    fun pendingDialogs(): List<BrowserDialogInfo>

    /** Dialog ka jawab do; jawab diya gaya dialog lautata hai. */
    suspend fun respondDialog(dialogId: String?, accept: Boolean, promptText: String?): BrowserDialogInfo
}

/** Browser tools ke saajha chhote kaam (URL suraksha, snapshot katai). */
object BrowserToolSupport {

    /** Asal snapshot_threshold: itne chars se bada snapshot kata jata hai. */
    const val SNAPSHOT_MAX_CHARS: Int = 15000

    // URL me ghusaye gaye rahasya (API key/token) — asal _secret_url_error
    // ki tarah: aisi URL par navigation mana hai, warna prompt-injection
    // se rahasya bahar ja sakta hai.
    private val SECRET_PATTERNS: List<Regex> = listOf(
        Regex("sk-[A-Za-z0-9_-]{16,}"),
        Regex("ghp_[A-Za-z0-9]{20,}"),
        Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Regex("AKIA[0-9A-Z]{16}"),
        Regex("xox[baprs]-[A-Za-z0-9-]{10,}"),
        Regex("AIza[0-9A-Za-z_-]{20,}"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----")
    )

    /** URL me rahasya dikhe toh error sandesh, warna null. */
    fun secretUrlError(url: String): String? {
        val decoded = try {
            java.net.URLDecoder.decode(url, "UTF-8")
        } catch (e: Exception) {
            url
        }
        for (pattern in SECRET_PATTERNS) {
            if (pattern.containsMatchIn(url) || pattern.containsMatchIn(decoded)) {
                return "Blocked: URL contains what appears to be an API key or token. " +
                    "Secrets must not be sent in URLs."
            }
        }
        return null
    }

    /** Dikhne wala text rahasya jaisa lage toh mask (asal display redaction). */
    fun redactForDisplay(text: String): String {
        var out = text
        for (pattern in SECRET_PATTERNS) {
            out = pattern.replace(out, "********")
        }
        return out
    }

    /**
     * Bade snapshot ko line-seema par kaato (asal _truncate_snapshot);
     * katai ka note aakhir me judta hai.
     */
    fun truncateSnapshot(text: String, maxChars: Int = SNAPSHOT_MAX_CHARS): String {
        if (text.length <= maxChars) return text
        val lines = text.split('\n')
        val kept = ArrayList<String>()
        var chars = 0
        val reserve = minOf(120, maxChars / 2)
        for (line in lines) {
            if (chars + line.length + 1 > maxChars - reserve) break
            kept.add(line)
            chars += line.length + 1
        }
        val remaining = lines.size - kept.size
        if (remaining > 0) {
            kept.add("")
            kept.add("[... $remaining more lines truncated, use browser_snapshot with full=true for complete content]")
        }
        return kept.joinToString("\n")
    }

    /** Ref ko aam roop do: "@e5" ya "e5" dono se "e5". */
    fun bareRef(ref: String): String = ref.trim().removePrefix("@")

    /** URL ka origin (scheme + host + port); samajh na aaye toh null. */
    fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val u = java.net.URI(url)
            val scheme = u.scheme ?: return null
            val host = u.host ?: return null
            if (u.port >= 0) "$scheme://$host:${u.port}" else "$scheme://$host"
        } catch (e: Exception) {
            null
        }
    }

    /** Pending dialogs ko snapshot-jaisi JSON soochi me badlo. */
    fun dialogsJson(dialogs: List<BrowserDialogInfo>): kotlinx.serialization.json.JsonArray =
        kotlinx.serialization.json.JsonArray(dialogs.map { d ->
            buildJsonObject {
                put("id", d.id)
                put("type", d.type)
                put("message", d.message)
                if (d.defaultText.isNotEmpty()) put("default_text", d.defaultText)
            }
        })
}

// ---------------------------------------------------------------------------
// CDP transport seam (browser_cdp)
// ---------------------------------------------------------------------------

/**
 * Ek CDP endpoint se baat karne ka rasta. Asal browser_cdp bhi tabhi
 * uplabdh hota hai jab koi CDP endpoint juda ho (browser connect ya
 * browser.cdp_url); Android par WebView CDP nahi deta, isliye default
 * me koi transport nahi hota aur tool imaandar error deta hai.
 */
interface BrowserCdpTransport {
    /** Ek stateless CDP call; natija JSON (ya null). */
    suspend fun call(method: String, params: JsonObject?, targetId: String?, timeoutSeconds: Double): JsonElement?
}

/**
 * OkHttp WebSocket par asal CDP client (stateless: har call apna
 * connection kholta hai, asal ke bina-frame wale raste ki tarah).
 * Sirf browser-level connection; target_id routing abhi samarthit
 * nahi — us par imaandar error milta hai.
 */
class OkHttpBrowserCdpTransport(
    private val endpoint: String,
    private val client: OkHttpClient = OkHttpClient()
) : BrowserCdpTransport {

    override suspend fun call(method: String, params: JsonObject?, targetId: String?, timeoutSeconds: Double): JsonElement? {
        if (!endpoint.startsWith("ws://") && !endpoint.startsWith("wss://")) {
            throw BrowserSessionException(
                "CDP endpoint is not a WebSocket URL: $endpoint. Expected ws://... or wss://..."
            )
        }
        if (targetId != null) {
            throw BrowserSessionException(
                "target_id routing is not supported by this CDP transport; " +
                    "call browser-level methods without target_id."
            )
        }
        val requestJson = buildJsonObject {
            put("id", 1)
            put("method", method)
            if (params != null) put("params", params)
        }
        val payload = kotlinx.serialization.json.Json.encodeToString(
            JsonElement.serializer(), requestJson
        )
        val result = withTimeoutOrNull((timeoutSeconds * 1000).toLong().coerceAtLeast(1000L)) {
            suspendCancellableCoroutine<JsonElement?> { cont ->
                val wsRef = AtomicReference<WebSocket?>(null)
                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(payload)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val parsed = try {
                            kotlinx.serialization.json.Json.parseToJsonElement(text)
                        } catch (e: Exception) {
                            null
                        }
                        val obj = parsed as? JsonObject ?: return
                        val id = (obj["id"] as? JsonPrimitive)?.contentOrNullSafe()
                        if (id != "1") return
                        webSocket.close(1000, null)
                        if (!cont.isActive) return
                        val error = obj["error"] as? JsonObject
                        if (error != null) {
                            val msg = (error["message"] as? JsonPrimitive)?.contentOrNullSafe() ?: "CDP error"
                            cont.resumeWithException(BrowserSessionException("CDP $method failed: $msg"))
                        } else {
                            cont.resume(obj["result"])
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (cont.isActive) {
                            cont.resumeWithException(
                                BrowserSessionException("CDP connection failed: ${t.message ?: t::class.simpleName}")
                            )
                        }
                    }
                }
                val ws = client.newWebSocket(Request.Builder().url(endpoint).build(), listener)
                wsRef.set(ws)
                cont.invokeOnCancellation { ws.cancel() }
            }
        }
        return result ?: throw BrowserSessionException("CDP call timed out after ${timeoutSeconds}s: $method")
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? =
        if (isString) content else content
}

// ---------------------------------------------------------------------------
// Vault seam (browser_vault_*)
// ---------------------------------------------------------------------------

/** Vault backend ki pehchan jaankari (rahasya kabhi nahi). */
data class VaultBackendInfo(
    val name: String,
    val displayName: String,
    val needsUnlock: Boolean,
    val unlocked: Boolean
)

/** Vault item ki metadata (asal list: handle, label, kind, origin...). */
data class VaultItemMeta(
    val handle: String,
    val backend: String,
    val label: String,
    val kind: String,
    val origin: String,
    val identifier: String? = null,
    val identifierType: String? = null,
    val hasOtp: Boolean = false,
    val available: Boolean = true
)

/**
 * Browser vault ka seam. Asal vault 1Password/Bitwarden/local vault
 * backends + UI ke masked prompt par chalta hai. Android app me abhi
 * koi vault backend juda nahi hai; NoBrowserVault wahi natije deta hai
 * jo asal Hermes bina kisi password manager ke deta hai (khaali list +
 * hint, unlock par backend-nahi error, save par prompt_unavailable).
 * Asli backend judne par yehi interface uski jagah lega.
 */
interface BrowserVault {
    fun backends(): List<VaultBackendInfo>
    fun unlockedItems(): List<VaultItemMeta>
    fun lockedBackends(): List<VaultBackendInfo>
    suspend fun unlock(backendName: String): JsonObject
    suspend fun fill(session: BrowserSession, handle: String): JsonObject
    suspend fun saveLogin(session: BrowserSession, label: String): JsonObject
    suspend fun enterCode(session: BrowserSession, handle: String): JsonObject
}

/** Koi vault backend nahi — asal ke "manager nahi laga" wale natije. */
object NoBrowserVault : BrowserVault {

    override fun backends(): List<VaultBackendInfo> = emptyList()

    override fun unlockedItems(): List<VaultItemMeta> = emptyList()

    override fun lockedBackends(): List<VaultBackendInfo> = emptyList()

    override suspend fun unlock(backendName: String): JsonObject = buildJsonObject {
        put("success", false)
        put("error", "No unlockable vault backend named '$backendName'.")
    }

    override suspend fun fill(session: BrowserSession, handle: String): JsonObject = buildJsonObject {
        put("success", false)
        put("error", "No saved login matches handle '$handle'. Call browser_vault_list to see available logins.")
    }

    override suspend fun saveLogin(session: BrowserSession, label: String): JsonObject {
        val origin = BrowserToolSupport.originOf(session.currentUrl())
            ?: return buildJsonObject {
                put("success", false)
                put("error", "Open the site's login page first; the login is saved for that page's origin.")
            }
        return buildJsonObject {
            put("success", false)
            put("error_type", "prompt_unavailable")
            put(
                "error",
                "This session cannot ask the user for a login (no vault prompt surface is wired in the app yet). " +
                    "The login for $origin was not saved."
            )
        }
    }

    override suspend fun enterCode(session: BrowserSession, handle: String): JsonObject {
        if (!session.hasPage) {
            return buildJsonObject {
                put("success", false)
                put("error", "No page is open. Call browser_navigate first.")
            }
        }
        val hasField = try {
            val probe = session.evalJson(CODE_FIELD_PROBE)
            (probe as? JsonPrimitive)?.content == "true"
        } catch (e: Exception) {
            false
        }
        if (!hasField) {
            return buildJsonObject {
                put("success", false)
                put("error_type", "no_code_field")
                put(
                    "error",
                    "No one-time-code field was found on the current page. " +
                        "The site may want a passkey, hardware key or app approval instead — " +
                        "tell the user to complete it on their device."
                )
            }
        }
        return buildJsonObject {
            put("success", false)
            put("error_type", "prompt_unavailable")
            put(
                "error",
                "A code field is present, but this session cannot ask the user for the code " +
                    "(no vault prompt surface is wired in the app yet) and no saved authenticator key exists."
            )
        }
    }

    // Asal vault ki OTP probe (browser_vault_tool._TAB_PROBES["otp"]).
    private const val CODE_FIELD_PROBE: String =
        "!!document.querySelector('input[autocomplete=one-time-code], input[name*=otp i], " +
            "input[name*=code i], input[id*=otp i], input[id*=code i], input[name*=totp i], " +
            "input[aria-label*=code i]')"
}

// ---------------------------------------------------------------------------
// browser_exec seam (Browser Use CLI backend)
// ---------------------------------------------------------------------------

/**
 * Browser Use CLI backend ka seam. Asal browser_exec sirf tab uplabdh
 * hota hai jab browser.backend "browser-use" ho aur CLI daemon laga
 * ho; Android par woh daemon nahi hai, isliye default me backend null
 * rehta hai aur tool imaandar error deta hai.
 */
interface BrowserExecBackend {
    /** Code chalao; print hua output lautao. */
    suspend fun run(code: String, session: String, timeoutSeconds: Int): String
}
