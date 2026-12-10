package browserProvidersTest

import com.hermes.agent.plugins.BrowserUseProvider
import com.hermes.agent.plugins.BrowserbaseProvider
import com.hermes.agent.plugins.BrowserProviderEnv
import com.hermes.agent.plugins.BrowserProviderSecrets
import com.hermes.agent.plugins.BrowserUseManagedGateway
import com.hermes.agent.plugins.BrowserUseSelection
import com.hermes.agent.plugins.CloudBrowserHttp
import com.hermes.agent.plugins.CloudBrowserHttpException
import com.hermes.agent.plugins.CloudBrowserHttpResponse
import com.hermes.agent.plugins.CloudBrowserSession
import com.hermes.agent.plugins.FirecrawlProvider
import com.hermes.agent.plugins.ManagedBrowserGateway
import com.hermes.agent.plugins.cloudBrowserCanonicalJson

/** JSON writer — sorted keys, Python json.dumps(sort_keys=True) jaisa. */
fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is Boolean -> v.toString()
    is Number -> {
        if (v is Double && v % 1.0 == 0.0) v.toLong().toString() else v.toString()
    }
    is String -> "\"" + jsonEscape(v) + "\""
    is Map<*, *> -> "{" + v.entries.sortedBy { it.key.toString() }
        .joinToString(",") { (k, vv) -> "\"${jsonEscape(k.toString())}\":${toJson(vv)}" } + "}"
    is List<*> -> "[" + v.joinToString(",") { toJson(it) } + "]"
    else -> "\"" + jsonEscape(v.toString()) + "\""
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    return sb.toString()
}

fun norm(s: String): String = s
    .replace(Regex("hermes_(\\S+?)_[0-9a-f]{8}"), "hermes_\$1_XXXXXXXX")
    .replace(Regex("browser-use-session-create:[0-9a-f]{32}"), "browser-use-session-create:UUID")

fun case(tag: String, value: Any?) {
    println("CASE|$tag|${norm(toJson(value))}")
}

fun ktCheck(name: String, ok: Boolean) {
    println("kt_$name|${if (ok) "PASS" else "FAIL"}")
}

// ---------------------------------------------------------------------------
// Fakes
// ---------------------------------------------------------------------------

sealed class Scripted {
    data class Resp(val status: Int, val body: String = "", val json: Map<String, Any?>? = null, val headers: Map<String, String> = emptyMap()) : Scripted()
    data class Throw(val message: String) : Scripted()
}

class FakeHttp : CloudBrowserHttp {
    val requests = mutableListOf<Map<String, Any?>>()
    val queue = ArrayDeque<Scripted>()

    private fun call(method: String, url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>?, timeoutMs: Long): CloudBrowserHttpResponse {
        // timeout Python jaisa seconds me darj karo (asal requests timeout=30).
        requests.add(mapOf("method" to method, "url" to url, "headers" to headers,
            "json" to jsonBody, "timeout" to timeoutMs / 1000))
        val item = queue.removeFirstOrNull() ?: throw AssertionError("no scripted response for $method $url")
        if (item is Scripted.Throw) throw CloudBrowserHttpException(item.message)
        val resp = item as Scripted.Resp
        val body = resp.json?.let { cloudBrowserCanonicalJson(it) } ?: resp.body
        return CloudBrowserHttpResponse(resp.status, body, resp.headers)
    }

    override fun post(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>, timeoutMs: Long) =
        call("post", url, headers, jsonBody, timeoutMs)

    override fun patch(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>?, timeoutMs: Long) =
        call("patch", url, headers, jsonBody, timeoutMs)

    override fun delete(url: String, headers: Map<String, String>, jsonBody: Map<String, Any?>?, timeoutMs: Long) =
        call("delete", url, headers, jsonBody, timeoutMs)
}

class FakeSecrets(var map: Map<String, String> = emptyMap()) : BrowserProviderSecrets {
    override fun getSecret(name: String): String? = map[name]
    override fun getSecret(name: String, default: String): String = map[name] ?: default
}

class FakeEnv(var map: Map<String, String> = emptyMap()) : BrowserProviderEnv {
    override fun getEnv(name: String): String? = map[name]
    override fun getEnv(name: String, default: String): String = map[name] ?: default
}

class FakeManagedGateway(var resolve: Pair<String, String>? = null, var peek: String? = null) : BrowserUseManagedGateway {
    override fun resolve(tokenReader: (() -> String?)?): ManagedBrowserGateway? {
        val r = resolve ?: return null
        return ManagedBrowserGateway(r.first, r.second)
    }
    override fun peekToken(): String? = peek
}

class FakeSelection(var value: String? = null, var managedEnabled: Boolean = false) : BrowserUseSelection {
    override fun readSelection(): String? = value
    override fun managedNousToolsEnabled(): Boolean = managedEnabled
}

fun sessionMap(s: CloudBrowserSession): Map<String, Any?> = mapOf(
    "session_name" to s.sessionName, "bb_session_id" to s.bbSessionId,
    "cdp_url" to s.cdpUrl, "expires_at" to s.expiresAt,
    "features" to s.features, "external_call_id" to s.externalCallId,
)

fun err(e: Exception): Map<String, Any?> =
    mapOf("error" to "${e::class.simpleName}: ${e.message ?: ""}")

// ---------------------------------------------------------------------------
// Cases (oracle.py jaisi hi — wahi tag, wahi input)
// ---------------------------------------------------------------------------

fun main() {
    val http = FakeHttp()
    val secrets = FakeSecrets()
    val env = FakeEnv()
    val managed = FakeManagedGateway()
    val selection = FakeSelection()

    fun buProvider() = BrowserUseProvider(http, secrets, env, managed, selection)
    fun bbProvider() = BrowserbaseProvider(http, secrets, env)
    fun fcProvider() = FirecrawlProvider(http, secrets, env)

    fun reset(
        sec: Map<String, String> = emptyMap(), sel: String? = null, manEnabled: Boolean = false,
        man: Pair<String, String>? = null, envMap: Map<String, String> = emptyMap(),
        responses: List<Scripted> = emptyList(),
    ) {
        secrets.map = sec
        selection.value = sel
        selection.managedEnabled = manEnabled
        managed.resolve = man
        managed.peek = null
        env.map = envMap
        http.requests.clear()
        http.queue.clear()
        http.queue.addAll(responses)
    }

    fun resp(status: Int, text: String = "", json: Map<String, Any?>? = null, headers: Map<String, String> = emptyMap()) =
        Scripted.Resp(status, text, json, headers)

    // --- Browser Use: direct ---
    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"),
        responses = listOf(resp(200, json = mapOf("id" to "bu-1", "cdpUrl" to "wss://cdp/use/1", "timeoutAt" to "2026-12-10T05:00:00Z"))))
    try {
        val p = buProvider()
        case("bu_direct_create", mapOf("session" to sessionMap(p.createSession("task-1")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bu_direct_create", err(e)) }

    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"),
        responses = listOf(resp(200, json = mapOf("id" to "bu-2", "connectUrl" to "wss://cdp/use/2"))))
    try {
        val p = buProvider()
        case("bu_direct_create_connecturl", mapOf("session" to sessionMap(p.createSession("task-2")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bu_direct_create_connecturl", err(e)) }

    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"), responses = listOf(resp(401, text = "unauthorized")))
    try {
        buProvider().createSession("task-3")
        case("bu_direct_create_fail", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_direct_create_fail", mapOf("error" to (e.message ?: ""), "requests" to http.requests.toList())) }

    reset(sec = emptyMap())
    try {
        buProvider().createSession("task-4")
        case("bu_direct_no_key_no_managed", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_direct_no_key_no_managed", mapOf("error" to (e.message ?: ""))) }

    reset(sec = emptyMap(), sel = "nous")
    try {
        buProvider().createSession("task-5")
        case("bu_nous_selected_no_gateway", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_nous_selected_no_gateway", mapOf("error" to (e.message ?: ""))) }

    reset(sec = emptyMap(), sel = "browserbase")
    try {
        buProvider().createSession("task-6")
        case("bu_other_selected_no_key", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_other_selected_no_key", mapOf("error" to (e.message ?: ""))) }

    // --- Browser Use: managed ---
    reset(sec = emptyMap(), man = "nous-tok" to "https://gw.example.com/",
        responses = listOf(resp(200, json = mapOf("id" to "bu-7", "connectUrl" to "wss://cdp/m/7"),
            headers = mapOf("x-external-call-id" to "ext-123"))))
    try {
        val p = buProvider()
        val s = p.createSession("task-7")
        case("bu_managed_create", mapOf("session" to sessionMap(s), "requests" to http.requests.toList(),
            "key_present_after" to p.hasPendingCreateKey("task-7")))
    } catch (e: Exception) { case("bu_managed_create", err(e)) }

    val managedCases = listOf(
        Triple("bu_managed_409_inprogress", 409, mapOf("error" to mapOf("message" to "already in progress, try later"))),
        Triple("bu_managed_409_other", 409, mapOf("error" to mapOf("message" to "conflict"))),
        Triple("bu_managed_500", 500, null),
        Triple("bu_managed_400", 400, null),
    )
    for ((tag, status, payload) in managedCases) {
        reset(sec = emptyMap(), man = "nous-tok" to "https://gw.example.com/",
            responses = listOf(resp(status, text = "err", json = payload)))
        val p = buProvider()
        try {
            p.createSession("task-8")
            case(tag, mapOf("error" to "no raise"))
        } catch (e: Exception) {
            case(tag, mapOf("error" to (e.message ?: ""), "key_preserved" to p.hasPendingCreateKey("task-8"),
                "requests" to http.requests.toList()))
        }
    }

    // --- Browser Use: close / setup / network ---
    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"), responses = listOf(resp(204)))
    run {
        val p = buProvider()
        case("bu_close_ok", mapOf("result" to p.closeSession("sess-1"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"), responses = listOf(resp(500, text = "boom")))
    run {
        val p = buProvider()
        case("bu_close_fail", mapOf("result" to p.closeSession("sess-1"), "requests" to http.requests.toList()))
    }

    reset(sec = emptyMap(), sel = "browserbase")
    run {
        val p = buProvider()
        case("bu_close_no_creds", mapOf("result" to p.closeSession("sess-1"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"))
    run {
        val p = buProvider()
        case("bu_setup_schema", mapOf("schema" to p.getSetupSchema(), "available" to p.isAvailable()))
    }

    reset(sec = mapOf("BROWSER_USE_API_KEY" to "key1"), responses = listOf(Scripted.Throw("boom")))
    try {
        buProvider().createSession("task-9")
        case("bu_network_error_direct", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_network_error_direct", mapOf("error" to (e.message ?: ""))) }

    reset(sec = emptyMap(), man = "nous-tok" to "https://gw.example.com/", responses = listOf(Scripted.Throw("boom")))
    try {
        buProvider().createSession("task-10")
        case("bu_network_error_managed", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bu_network_error_managed", mapOf("error" to (e.message ?: ""))) }

    // --- Browserbase ---
    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        responses = listOf(resp(200, json = mapOf("id" to "bb-1", "connectUrl" to "wss://cdp/bb/1"))))
    try {
        val p = bbProvider()
        case("bb_create_full", mapOf("session" to sessionMap(p.createSession("task-11")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bb_create_full", err(e)) }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        envMap = mapOf("BROWSERBASE_PROXIES" to "false", "BROWSERBASE_ADVANCED_STEALTH" to "true",
            "BROWSERBASE_KEEP_ALIVE" to "false", "BROWSERBASE_SESSION_TIMEOUT" to "3600"),
        responses = listOf(resp(200, json = mapOf("id" to "bb-2", "connectUrl" to "wss://cdp/bb/2"))))
    try {
        val p = bbProvider()
        case("bb_create_opts", mapOf("session" to sessionMap(p.createSession("task-12")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bb_create_opts", err(e)) }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        envMap = mapOf("BROWSERBASE_SESSION_TIMEOUT" to "abc"),
        responses = listOf(resp(200, json = mapOf("id" to "bb-3", "connectUrl" to "wss://cdp/bb/3"))))
    try {
        val p = bbProvider()
        case("bb_create_bad_timeout", mapOf("session" to sessionMap(p.createSession("task-13")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bb_create_bad_timeout", err(e)) }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        responses = listOf(resp(402, text = "pay"), resp(200, json = mapOf("id" to "bb-4", "connectUrl" to "wss://cdp/bb/4"))))
    try {
        val p = bbProvider()
        case("bb_402_keepalive_drop", mapOf("session" to sessionMap(p.createSession("task-14")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bb_402_keepalive_drop", err(e)) }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        responses = listOf(resp(402, text = "pay"), resp(402, text = "pay"),
            resp(200, json = mapOf("id" to "bb-5", "connectUrl" to "wss://cdp/bb/5"))))
    try {
        val p = bbProvider()
        case("bb_402_both_drop", mapOf("session" to sessionMap(p.createSession("task-15")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("bb_402_both_drop", err(e)) }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        envMap = mapOf("BROWSERBASE_PROXIES" to "false", "BROWSERBASE_KEEP_ALIVE" to "false"),
        responses = listOf(resp(402, text = "pay")))
    try {
        bbProvider().createSession("task-16")
        case("bb_402_no_paid_keys", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("bb_402_no_paid_keys", mapOf("error" to (e.message ?: ""), "requests" to http.requests.toList())) }

    reset(sec = emptyMap())
    run {
        val p = bbProvider()
        try {
            p.createSession("task-17")
            case("bb_missing_creds", mapOf("error" to "no raise"))
        } catch (e: Exception) { case("bb_missing_creds", mapOf("error" to (e.message ?: ""), "available" to p.isAvailable())) }
    }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        responses = listOf(resp(200)))
    run {
        val p = bbProvider()
        case("bb_close_ok", mapOf("result" to p.closeSession("sess-9"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"),
        responses = listOf(resp(500, text = "boom")))
    run {
        val p = bbProvider()
        case("bb_close_fail", mapOf("result" to p.closeSession("sess-9"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("BROWSERBASE_API_KEY" to "bb-key", "BROWSERBASE_PROJECT_ID" to "proj-1"))
    run {
        val p = bbProvider()
        case("bb_setup_schema", mapOf("schema" to p.getSetupSchema(), "available" to p.isAvailable()))
    }

    // --- Firecrawl ---
    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"),
        responses = listOf(resp(200, json = mapOf("id" to "fc-1", "cdpUrl" to "wss://cdp/fc/1"))))
    try {
        val p = fcProvider()
        case("fc_create", mapOf("session" to sessionMap(p.createSession("task-18")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("fc_create", err(e)) }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), envMap = mapOf("FIRECRAWL_BROWSER_TTL" to "600"),
        responses = listOf(resp(200, json = mapOf("id" to "fc-2", "cdpUrl" to "wss://cdp/fc/2"))))
    try {
        val p = fcProvider()
        case("fc_create_ttl_env", mapOf("session" to sessionMap(p.createSession("task-19")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("fc_create_ttl_env", err(e)) }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), envMap = mapOf("FIRECRAWL_BROWSER_TTL" to "xyz"),
        responses = listOf(resp(200, json = mapOf("id" to "fc-3", "cdpUrl" to "wss://cdp/fc/3"))))
    try {
        val p = fcProvider()
        case("fc_create_ttl_bad", mapOf("session" to sessionMap(p.createSession("task-20")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("fc_create_ttl_bad", err(e)) }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), responses = listOf(resp(403, text = "forbidden")))
    try {
        fcProvider().createSession("task-21")
        case("fc_create_fail", mapOf("error" to "no raise"))
    } catch (e: Exception) { case("fc_create_fail", mapOf("error" to (e.message ?: ""), "requests" to http.requests.toList())) }

    reset(sec = emptyMap())
    run {
        val p = fcProvider()
        try {
            p.createSession("task-22")
            case("fc_no_key_create", mapOf("error" to "no raise"))
        } catch (e: Exception) { case("fc_no_key_create", mapOf("error" to (e.message ?: ""), "available" to p.isAvailable())) }
    }

    reset(sec = emptyMap())
    run {
        val p = fcProvider()
        case("fc_close_no_key", mapOf("result" to p.closeSession("sess-3"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), responses = listOf(resp(204)))
    run {
        val p = fcProvider()
        case("fc_close_ok", mapOf("result" to p.closeSession("sess-3"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"))
    run {
        val p = fcProvider()
        case("fc_setup_schema", mapOf("schema" to p.getSetupSchema(), "available" to p.isAvailable()))
    }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key", "FIRECRAWL_API_URL" to "https://custom.example.com"),
        responses = listOf(resp(200, json = mapOf("id" to "fc-4", "cdpUrl" to "wss://cdp/fc/4"))))
    try {
        val p = fcProvider()
        case("fc_custom_url", mapOf("session" to sessionMap(p.createSession("task-23")), "requests" to http.requests.toList()))
    } catch (e: Exception) { case("fc_custom_url", err(e)) }

    // --- Common ---
    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), responses = listOf(resp(201)))
    run {
        val p = fcProvider()
        case("common_close_201", mapOf("result" to p.closeSession("sess-4"), "requests" to http.requests.toList()))
    }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), responses = listOf(resp(404, text = "nope")))
    run {
        val p = fcProvider()
        case("common_close_404", mapOf("result" to p.closeSession("sess-4"), "requests" to http.requests.toList()))
    }

    reset(sec = emptyMap())
    run {
        val p = bbProvider()
        p.emergencyCleanup("sess-9")
        case("emergency_cleanup_no_creds", mapOf("requests" to http.requests.toList()))
    }

    reset(sec = mapOf("FIRECRAWL_API_KEY" to "fc-key"), responses = listOf(resp(204)))
    run {
        val p = fcProvider()
        p.emergencyCleanup("sess-3")
        case("emergency_cleanup_ok", mapOf("requests" to http.requests.toList()))
    }

    // selection_error format — asal format string ka Kotlin roop.
    case("selection_error_format", mapOf(
        "nous" to com.hermes.agent.plugins.browserSelectionError("browser", "nous",
            "the Nous Tool Gateway is not available (not entitled or unreachable)"),
        "other" to com.hermes.agent.plugins.browserSelectionError("browser", "browserbase",
            "BROWSER_USE_API_KEY is not set"),
    ))

    // Kotlin-only checks: registry + find + canonical JSON.
    val all = com.hermes.agent.plugins.cloudBrowserProviders(http, secrets, env, managed, selection)
    ktCheck("registry_ids", all.map { it.providerId } == listOf("browser-use", "browserbase", "firecrawl"))
    ktCheck("find_by_id", com.hermes.agent.plugins.findCloudBrowserProvider(all, "Firecrawl")?.providerId == "firecrawl")
    ktCheck("find_unknown", com.hermes.agent.plugins.findCloudBrowserProvider(all, "nope") == null)
    ktCheck("find_blank", com.hermes.agent.plugins.findCloudBrowserProvider(all, null) == null)
    ktCheck("canonical_json_sorted", cloudBrowserCanonicalJson(mapOf("b" to 1, "a" to mapOf("z" to true))) == "{\"a\":{\"z\":true},\"b\":1}")
    ktCheck("session_name_shape", Regex("hermes_task-x_[0-9a-f]{8}").matches(
        com.hermes.agent.plugins.CloudBrowserProvider.sessionName("task-x")))
}
