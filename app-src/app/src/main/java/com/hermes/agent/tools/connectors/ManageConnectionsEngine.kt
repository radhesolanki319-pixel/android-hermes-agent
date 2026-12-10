package com.hermes.agent.tools.connectors

import com.hermes.agent.tools.ToolJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.TimeoutException

/**
 * `manage_connections` engine — PARITY_LIST §6a.
 *
 * Asal roop: `tools/connectors/tool.py` (`manage_connections` +
 * `MANAGE_CONNECTIONS_SCHEMA`) + `tools/connectors/managed.py`
 * (`run_managed_action`, `_prepare`, `_no_card_result`, `mint`,
 * `_mark_misrouted`) + `tools/connectors/mcp.py` ka
 * `validate_mcp_names` (MCP naam ki jaanch) + `operation.py` ki
 * machine.
 *
 * Android roop ke niyam (pakka):
 * - **Card nahi, no-card rasta** — asal me card ho toh operation
 *   watcher ke saath chalta hai (user card par click karta hai);
 *   Android par koi desktop card surface nahi hai, isliye hamesha
 *   `_no_card_result` wala detached result milta hai: har target ki
 *   haalat + `connect_url` (user khud browser me kholta hai) +
 *   NOTE. Card + live-watch path desktop-only hai.
 * - **Gateway abhi nahi** — hosted accounts ka gateway (§9 adapter)
 *   abhi nahi bana; `gateway == null` par `status` local
 *   [ConnectorAccountStore] se jawab deta hai aur connect/reconnect
 *   saaf galti deta hai (koi jhootha link nahi banta).
 * - **MCP actions §13 backend se** — naam ki jaanch asal jaisi
 *   chalti hai (§13 catalog + configured servers par); install /
 *   enable / authorize asal ke no-card wale raste se chalte hain
 *   ([ConnectorMcpBackend] ke zariye — catalog install, config me
 *   enabled flip, OAuth loopback flow). Card wala live-watch path
 *   desktop-only hai; chal raha OAuth attempt engine ke paas rehta
 *   hai aur agli call par uska natija jud jata hai (asal
 *   `adopt_late_connections` ka Android roop).
 * - **Disconnect kabhi nahi** — asal ki tarah yeh tool account
 *   disconnect/delete/revoke nahi karta; woh user-only hai.
 * - Galti ka sandesh asal jaisa; envelope app ka aam
 *   `ToolJson.error` (FeishuTools wali misaal). Kamyabi par raw JSON
 *   (asal `tool_result` jaisa — koi `success` wrapper nahi).
 */
class ManageConnectionsEngine(
    private val accountStore: ConnectorAccountStore,
    /** Hosted gateway — null = configure nahi (Android par abhi). */
    private val gateway: ConnectorGateway? = null,
    /** MCP catalog ke naam (§13) — backend ho toh wahi se aate hain. */
    private val mcpCatalogNames: () -> Set<String> = { emptySet() },
    /** Gateway ki hosted slugs — null = gateway nahi / list nahi mili. */
    private val hostedNames: () -> Set<String>? = { null },
    /** Pehle se configured MCP servers (§13) — backend ho toh wahi se. */
    private val configuredMcpNames: () -> Set<String> = { emptySet() },
    /** MCP backend (§13) — null ho toh MCP actions saaf mana karte hain. */
    private val mcpBackend: ConnectorMcpBackend? = null,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Chal rahe OAuth attempts (server naam -> attempt) — asal
     * mcp.py ke `_RUNNERS` / `_LATE_ATTEMPTS` ka Android roop: card
     * nahi hai, isliye attempt tool call ke baad bhi zinda rehta
     * hai aur agli call uska natija jod leti hai.
     */
    private val mcpAttempts = LinkedHashMap<String, McpOAuthAttempt>()

    private fun effectiveCatalogNames(): Set<String> =
        mcpBackend?.catalogNames() ?: mcpCatalogNames()

    private fun effectiveConfiguredNames(): Set<String> =
        mcpBackend?.configuredNames() ?: configuredMcpNames()

    suspend fun execute(argsJson: String, sessionId: String = ""): String {
        val args = try {
            json.parseToJsonElement(argsJson).jsonObject
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
        val action = (args["action"]?.jsonPrimitive?.contentOrNull ?: "status")
            .trim().lowercase()
        val normalized = normalizeTargets(args["connectors"])
        if (normalized.error != null) return ToolJson.error(normalized.error)
        val actionError = validateAction(action, normalized.managed, normalized.mcp)
        if (actionError != null) return ToolJson.error(actionError)
        return if (action in MCP_ACTIONS) {
            runMcpOperation(normalized.mcp, action, sessionId)
        } else {
            runManagedAction(action, normalized.managed, args, sessionId)
        }
    }

    // ---------------------------------------------------------------
    // MCP actions (§13 backend — asal mcp.py ka no-card rasta)
    // ---------------------------------------------------------------

    /**
     * Asal `validate_mcp_names` (mcp.py): install sirf catalog naam,
     * enable/authorize sirf configured naam; galat taraf ka naam ho toh
     * misrouted sandesh. Set order Python me unstable hota hai, isliye
     * yaha naam sort karke jode jate hain (oracle bhi wahi karta hai).
     * Catalog padhna fail ho toh asal jaisa sandesh.
     */
    fun validateMcpNames(action: String, names: List<String>): String? {
        val catalog: Set<String>
        val configured: Set<String>
        try {
            catalog = effectiveCatalogNames()
            configured = effectiveConfiguredNames()
        } catch (e: Exception) {
            return "could not read the MCP catalog: ${e.message ?: e::class.simpleName ?: "error"}"
        }
        val allowed = if (action == "install") catalog else configured
        val unknown = names.filter { it !in allowed }
        if (unknown.isEmpty()) return null
        val foreign = unknown.filter { it !in catalog && it !in configured }
        if (foreign.isNotEmpty()) {
            val hosted = hostedNames() ?: emptySet()
            val misrouted = foreign.filter { it in hosted }
            if (misrouted.isNotEmpty()) {
                return misrouted.joinToString(" ") { misroutedToMcpError(action, it) }
            }
        }
        return if (action == "install") {
            "unknown MCP server(s) for install: ${unknown.joinToString(", ")}. Install works for " +
                "catalog entries only: ${catalog.sorted().joinToString(", ").ifEmpty { "(empty catalog)" }}." +
                if (configured.isNotEmpty()) {
                    " Already configured (use enable/authorize): ${configured.sorted().joinToString(", ")}."
                } else ""
        } else {
            "unknown MCP server(s) for $action: ${unknown.joinToString(", ")}. $action works for servers " +
                "already in mcp_servers: ${configured.sorted().joinToString(", ").ifEmpty { "(none configured)" }}." +
                if (catalog.isNotEmpty()) {
                    " Catalog entries you can install: ${catalog.sorted().joinToString(", ")}."
                } else ""
        }
    }

    /**
     * Asal `run_mcp_operation` ka no-card rasta (`_no_card_result`):
     * har target apna kaam turant chalata hai; natija detached
     * operation ka result + status + note. Card wala blocking rasta
     * desktop-only hai (yaha koi card surface nahi).
     */
    private suspend fun runMcpOperation(
        names: List<String>,
        action: String,
        sessionId: String
    ): String {
        val nameError = validateMcpNames(action, names)
        if (nameError != null) return ToolJson.error(nameError)
        val backend = mcpBackend ?: return ToolJson.error(
            "MCP $action is not available in this build: the MCP backend (§13) is not wired, " +
                "so no MCP server can be installed, enabled or authorized from this phone."
        )
        val op = ConnectionOperation(
            targets = names.map { ConnectorTarget(it, "mcp", action) },
            sessionKey = sessionId,
            createdAt = nowSeconds(),
            nowSeconds = nowSeconds
        )
        for (target in op.targets) {
            when (action) {
                "authorize" -> startMcpOAuth(backend, op, target, install = false)
                "install" -> installMcpNow(backend, op, target)
                "enable" -> enableMcpNow(backend, op, target)
            }
        }
        val payload = op.result(withUrls = true)
        val status = if (op.targets.any { it.state == TargetState.INITIATED }) {
            "initiated"
        } else {
            "settled"
        }
        return Json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                for ((k, v) in payload) put(k, v)
                put("status", status)
                put("note", MCP_NO_CARD_NOTE)
            }
        )
    }

    /**
     * Asal `_start_oauth` + install wala `_start_install_oauth`
     * (no-card roop me dono yahi se jate hain). Chal raha attempt
     * ho toh pehle uska natija jodo (asal adoption): approved ->
     * connected, error -> failed, pending -> wahi link dobara.
     */
    private suspend fun startMcpOAuth(
        backend: ConnectorMcpBackend,
        op: ConnectionOperation,
        target: ConnectorTarget,
        install: Boolean
    ) {
        val existing = mcpAttempts[target.name]
        if (existing != null) {
            val poll = existing.poll()
            when (poll.status) {
                "approved" -> {
                    mcpAttempts.remove(target.name)
                    connectMcpTarget(op, target, poll.tools, poll.discoveryError)
                    return
                }
                "error" -> {
                    mcpAttempts.remove(target.name)
                    failMcpTarget(
                        op, target,
                        poll.error.ifEmpty { "the authorization flow failed" }
                    )
                    return
                }
                else -> {
                    if (!install) target.instructions = backend.postInstall(target.name)
                    op.transition(
                        target.name, TargetState.INITIATED, Actor.BACKEND_WATCHER,
                        connectUrl = existing.authUrl, detail = existing.detail
                    )
                    return
                }
            }
        }
        // Asal _start_oauth sirf authorize par instructions lagata
        // hai (install ki row par catalog text nahi aata).
        if (!install) target.instructions = backend.postInstall(target.name)
        val attempt = try {
            if (install) {
                backend.startInstallOAuth(target.name, emptyMap())
            } else {
                backend.startOAuth(target.name)
            }
        } catch (e: Exception) {
            failMcpTarget(op, target, mcpDetail(e))
            return
        }
        // Saved authorization wala rasta turant approved hota hai
        // (asal start() ka approved snapshot) — ek poll yahi kar lo.
        val poll = attempt.poll()
        when (poll.status) {
            "approved" -> connectMcpTarget(op, target, poll.tools, poll.discoveryError)
            "error" -> failMcpTarget(
                op, target,
                poll.error.ifEmpty { "the authorization flow failed" }
            )
            else -> {
                mcpAttempts[target.name] = attempt
                op.transition(
                    target.name, TargetState.INITIATED, Actor.BACKEND_WATCHER,
                    connectUrl = attempt.authUrl, detail = attempt.detail
                )
            }
        }
    }

    /** Asal `_install_now`: card nahi, isliye ghata hua credential hi jawab hai. */
    private suspend fun installMcpNow(
        backend: ConnectorMcpBackend,
        op: ConnectionOperation,
        target: ConnectorTarget
    ) {
        // Pichhli call ka OAuth install abhi chal raha ho sakta hai.
        if (mcpAttempts.containsKey(target.name)) {
            startMcpOAuth(backend, op, target, install = true)
            return
        }
        val missing = try {
            backend.requiredEnv(target.name)
                .filter {
                    it["required"]?.jsonPrimitive?.contentOrNull
                        ?.toBooleanStrictOrNull() ?: true
                }
                .mapNotNull { it["name"]?.jsonPrimitive?.contentOrNull }
        } catch (e: Exception) {
            failMcpTarget(op, target, mcpDetail(e))
            return
        }
        if (missing.isNotEmpty()) {
            // Asal: "set X in the environment or <home>/.env, then
            // install again" — Android par values app ke secret
            // store (Settings) me jati hain, isliye sandesh wahi ka.
            failMcpTarget(
                op, target,
                "set ${missing.joinToString(", ")} in the app's secret store (Settings), " +
                    "then install again"
            )
            return
        }
        if (backend.installsWithOAuth(target.name)) {
            startMcpOAuth(backend, op, target, install = true)
            return
        }
        op.transition(target.name, TargetState.INITIATED, Actor.BACKEND_WATCHER, detail = "")
        try {
            backend.install(target.name, emptyMap())
        } catch (e: Exception) {
            failMcpTarget(op, target, mcpDetail(e))
            return
        }
        val outcome = try {
            backend.registerConnected(target.name)
        } catch (e: Exception) {
            failMcpTarget(op, target, mcpDetail(e))
            return
        }
        connectMcpTarget(op, target, outcome.tools, outcome.discoveryError)
    }

    /** Asal `_do_enable` (no-card par bhi yahi chalta hai). */
    private suspend fun enableMcpNow(
        backend: ConnectorMcpBackend,
        op: ConnectionOperation,
        target: ConnectorTarget
    ) {
        op.transition(target.name, TargetState.INITIATED, Actor.BACKEND_WATCHER, detail = "")
        try {
            backend.enable(target.name)
        } catch (e: Exception) {
            failMcpTarget(op, target, mcpDetail(e))
            return
        }
        val outcome = try {
            backend.registerConnected(target.name)
        } catch (e: Exception) {
            // Asal _register_connected apni galti discovery_error
            // bana kar deta hai — phenkta nahi.
            connectMcpTarget(op, target, emptyList(), mcpDetail(e))
            return
        }
        connectMcpTarget(op, target, outcome.tools, outcome.discoveryError)
    }

    /** Asal `_connect`: tools (aur ho toh discovery_error) ke saath connected. */
    private fun connectMcpTarget(
        op: ConnectionOperation,
        target: ConnectorTarget,
        tools: List<String>,
        discoveryError: String
    ) {
        // Adoption wale raste par row abhi pending hoti hai — asal
        // _apply_read jaisa: pehle initiated, phir connected.
        if (target.state == TargetState.PENDING) {
            op.transition(target.name, TargetState.INITIATED, Actor.BACKEND_WATCHER)
        }
        val extra = LinkedHashMap<String, JsonElement>()
        extra["tools"] = JsonArray(tools.map { JsonPrimitive(it) })
        if (discoveryError.isNotEmpty()) {
            extra["discovery_error"] = JsonPrimitive(discoveryError)
        }
        try {
            op.transition(
                target.name, TargetState.CONNECTED, Actor.BACKEND_WATCHER, extra = extra
            )
        } catch (e: IllegalTransition) {
            // Settled operation ka frozen result — asal _move waisa
            // hi gira deta hai; baaki sab asal galti hai.
            if (!op.settled) throw e
        }
    }

    /** Asal `_fail`: dohra fail sirf text badalta hai, state nahi. */
    private fun failMcpTarget(op: ConnectionOperation, target: ConnectorTarget, detail: String) {
        if (op.settled) return
        if (target.state == TargetState.FAILED) {
            op.refresh(
                target.name, connectUrl = null, detail = detail,
                actor = Actor.BACKEND_WATCHER
            )
            return
        }
        target.connectUrl = null
        try {
            op.transition(
                target.name, TargetState.FAILED, Actor.BACKEND_WATCHER, detail = detail
            )
        } catch (e: IllegalTransition) {
            if (!op.settled) throw e
        }
    }

    /**
     * Asal `_detail`: khaali sandesh wali galti class naam se nahi,
     * matlab se aati hai. (Asal ka pattern-redactor yaha nahi hai —
     * no-card raste par koi approved env value hoti hi nahi jise
     * chhupana pade; backend ki galtiyan §13 ke humanized sandesh
     * hain.)
     */
    private fun mcpDetail(e: Exception): String {
        val text = e.message?.takeIf { it.isNotBlank() } ?: when (e) {
            is CancellationException ->
                "tool discovery was interrupted; run the same action again to list the tools"
            is TimeoutException -> "the server did not answer in time"
            else -> e::class.simpleName ?: "error"
        }
        return text.ifEmpty { "error" }
    }

    // ---------------------------------------------------------------
    // Managed (hosted) actions
    // ---------------------------------------------------------------

    private suspend fun runManagedAction(
        action: String,
        connectors: List<String>,
        args: JsonObject,
        sessionId: String
    ): String {
        if (action == "status") {
            val items = try {
                gatewayItems()
            } catch (e: Exception) {
                return ToolJson.error(
                    "The connector gateway request failed: ${e.message ?: e::class.simpleName}. " +
                        "If this persists, check the gateway connection in Settings."
                )
            }
            val wanted = connectors.toSet()
            val filtered = if (connectors.isEmpty()) items else items.filter { item ->
                (item["connector"]?.jsonPrimitive?.contentOrNull ?: "").lowercase() in wanted
            }
            return Json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("connectors", JsonArray(filtered))
                    put("hint", STATUS_HINT)
                }
            )
        }
        if (connectors.isEmpty()) {
            return ToolJson.error(
                "'$action' requires 'connectors': the connector slugs to authorize (e.g. [\"gmail\"]). " +
                    "Use action 'status' to list them."
            )
        }
        val gw = gateway
            ?: return ToolJson.error(
                "No connector gateway is configured, so no connect link can be minted for " +
                    "${connectors.joinToString(", ")}. Use action 'status' to see the accounts " +
                    "connected on this phone."
            )
        val force = args["force"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        return try {
            noCardResult(gw, action, connectors, force, sessionId)
        } catch (e: Exception) {
            ToolJson.error(
                "The connector gateway request failed: ${e.message ?: e::class.simpleName}. " +
                    "If this persists, check the gateway connection in Settings."
            )
        }
    }

    /**
     * Gateway ho toh uski list, na ho toh local store ki rows. Gateway
     * ki list fail ho toh galti upar jati hai (asal wahi karta hai —
     * store par chup-chaap girna stale data ko taaza dikhata).
     */
    private suspend fun gatewayItems(): List<JsonObject> {
        val gw = gateway ?: return accountStore.list().map { it.toJson() }
        return gw.listConnectors()
    }

    private suspend fun statusBySlug(gw: ConnectorGateway): Map<String, JsonObject> {
        val map = LinkedHashMap<String, JsonObject>()
        for (item in gw.listConnectors()) {
            val slug = (item["connector"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
            map[slug] = item
        }
        return map
    }

    /** Asal `_prepare`: connect = mint; reconnect = pehle haalat dekho, toota hua hi mint karo. */
    private suspend fun prepare(op: ConnectionOperation, gw: ConnectorGateway, action: String, force: Boolean) {
        val names = op.targets.map { it.name }
        if (action == "connect") {
            mint(op, gw, names, reinitiate = false, actor = Actor.BACKEND_WATCHER)
            markMisrouted(op)
            return
        }
        if (force) {
            mint(op, gw, names, reinitiate = true, actor = Actor.BACKEND_WATCHER)
            markMisrouted(op)
            return
        }
        val status = statusBySlug(gw)
        val repair = mutableListOf<String>()
        for (name in names) {
            val connected = status[name]?.get("connected")
                ?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            if (connected) {
                op.transition(name, TargetState.INITIATED, Actor.BACKEND_WATCHER)
                op.transition(name, TargetState.CONNECTED, Actor.BACKEND_WATCHER)
            } else {
                repair.add(name)
            }
        }
        mint(op, gw, repair, reinitiate = true, actor = Actor.BACKEND_WATCHER)
        markMisrouted(op)
    }

    /** Asal `mint`: gateway ke jawab ko operation ki states me badlo. */
    private suspend fun mint(
        op: ConnectionOperation,
        gw: ConnectorGateway,
        names: List<String>,
        reinitiate: Boolean,
        actor: Actor
    ) {
        if (names.isEmpty()) return
        val response = gw.mintConnections(names, reinitiate, op.opId)
        for (entry in response) {
            val name = entry.connector.lowercase()
            val target = op.target(name) ?: continue
            val detail = entry.statusReason
            when (entry.status) {
                "active" -> {
                    op.transition(name, TargetState.INITIATED, actor)
                    op.transition(
                        name, TargetState.CONNECTED, Actor.BACKEND_WATCHER,
                        connectionId = entry.connectionId
                    )
                }
                "initiated" -> {
                    op.transition(
                        name, TargetState.INITIATED, actor,
                        connectUrl = entry.connectUrl,
                        connectionId = entry.connectionId,
                        detail = detail
                    )
                }
                else -> {
                    if (target.state == TargetState.FAILED) {
                        op.refresh(name, connectUrl = null, detail = detail)
                    } else if (target.state == TargetState.EXPIRED) {
                        // Dobara mint user ki koshish hai, isliye
                        // initiated kadam `actor` se (asal comment).
                        op.transition(name, TargetState.INITIATED, actor)
                        op.transition(name, TargetState.FAILED, Actor.BACKEND_WATCHER, detail = detail)
                        op.refresh(name, connectUrl = null, detail = detail)
                    } else {
                        op.transition(name, TargetState.FAILED, Actor.BACKEND_WATCHER, detail = detail)
                    }
                }
            }
        }
    }

    /** Asal `_mark_misrouted`: catalog wala naam jo hosted nahi, use sahi call batao. */
    private fun markMisrouted(op: ConnectionOperation) {
        val unminted = op.targets.filter { it.state == TargetState.FAILED && it.connectionId == null }
        if (unminted.isEmpty()) return
        val catalog = mcpCatalogNames()
        val candidates = unminted.filter { it.name in catalog }
        if (candidates.isEmpty()) return
        val hosted = hostedNames() ?: return
        val misrouted = candidates.filter { it.name !in hosted }
        for (target in misrouted) {
            op.refresh(
                target.name, connectUrl = null,
                detail = misroutedToHostedError(target.name),
                actor = Actor.BACKEND_WATCHER
            )
        }
        if (misrouted.isNotEmpty() && misrouted.size == op.targets.size) {
            op.settle(SettleReason.ALL_RESOLVED)
        }
    }

    /** Asal `_no_card_result`: detached operation + status + note. */
    private suspend fun noCardResult(
        gw: ConnectorGateway,
        action: String,
        names: List<String>,
        force: Boolean,
        sessionId: String
    ): String {
        val op = ConnectionOperation(
            targets = names.map { ConnectorTarget(it, "connector", action) },
            sessionKey = sessionId,
            createdAt = nowSeconds(),
            nowSeconds = nowSeconds
        )
        prepare(op, gw, action, force)
        val payload = op.result(withUrls = true)
        val status = if (op.targets.any { it.state == TargetState.INITIATED }) "initiated" else "settled"
        return Json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                for ((k, v) in payload) put(k, v)
                put("status", status)
                put("note", NO_CARD_NOTE)
            }
        )
    }

    companion object {
        const val STATUS_HINT: String =
            "connected=false means calls to that connector will return CONNECTION_REQUIRED. " +
                "Use action 'connect' to start an authorization."

        const val NO_CARD_NOTE: String =
            "Show each connect_url to the user; they open it in a browser to authorize. Ask them to tell you " +
                "when they are done, then check with action 'status'. Do not call connect again for the same app."

        /** MCP wala note — asal `mcp.py` ka `NO_CARD_NOTE` akshar-ba-akshar. */
        const val MCP_NO_CARD_NOTE: String =
            "No connection card is drawn for this turn. Show any connect_url to the user so they " +
                "open it in a browser, then ask them to say when they are done. Connected targets' tools are " +
                "available now through tool_describe/tool_call and are named under tools_listing. A target with " +
                "discovery_error is authorized but its tools are unavailable; retry discovery with " +
                "manage_connections using that target's authorize or install action without asking for consent " +
                "again. Do not re-ask on your own for skipped or timed-out targets, but a later request from " +
                "the USER for that same app is not a re-ask — run it."

        /** Schema description — asal `MANAGE_CONNECTIONS_SCHEMA` akshar-ba-akshar. */
        const val DESCRIPTION: String =
            "Connect the user to apps. Two kinds: a hosted connector account (Gmail, Notion, ...) " +
                "served through the tool gateway, and a local MCP server from the bundled catalog. " +
                "Targets go in 'connectors': a bare slug or {\"name\": \"gmail\"} is a hosted connector " +
                "account; {\"name\": \"linear\", \"mcp\": true} is a local MCP server. Many names exist on " +
                "both sides, so the user's own words decide. Pass \"mcp\": true only when the user asks " +
                "for an MCP server, a local server or an install, or when the name exists only as a " +
                "catalog entry; otherwise the target is hosted. 'connect' and 'reconnect' are hosted " +
                "actions; 'install', 'enable' and 'authorize' are MCP actions. A target the other side " +
                "owns is refused with the call that does work. " +
                "Hosted actions: 'status' lists connectors and whether each is connected; 'connect' " +
                "starts an authorization for the given connectors; 'reconnect' checks each one and " +
                "repairs only what is not connected ('force': true restarts even a working one, for an " +
                "account switch). Pass SEVERAL slugs in one call. In the desktop app, the terminal UI and " +
                "the interactive CLI the call shows the user a card and blocks until every app is " +
                "connected, skipped, or the deadline passes; the result lists each target as connected / " +
                "skipped / not_connected and never carries a link. Where no card exists (a one-shot run, " +
                "a scheduled job, a messaging platform) the result carries a connect_url per app for the " +
                "USER to open in a browser (never open it yourself); ask them to say when they are done, " +
                "then use 'status'. " +
                "When a hosted connector tool call returns CONNECTION_REQUIRED, use 'connect'. " +
                "MCP actions (every target must carry \"mcp\": true): 'install' adds a catalog entry, " +
                "'enable' re-enables a disabled configured server, 'authorize' runs its OAuth. " +
                "They show the user an approval card and block until it settles. Never hand-edit " +
                "mcp_servers config — always use this tool. After a skip or a timeout, do not re-ask on " +
                "your own: continue without the app or ask in chat. A later request from the USER for that " +
                "same app is not a re-ask — run it. A connected server's tools are named in the result and are " +
                "callable at once through tool_describe/tool_call. Where no card exists an MCP target runs at once and the result says what " +
                "happened, with a link for the user to open when one is needed. This tool can NOT " +
                "disconnect, delete, or revoke an account — that is deliberately user-only. When asked, say so and direct the user to the " +
                "Nous Portal (their org's Connectors page) or the desktop app."

        /** Parameters — asal schema akshar-ba-akshar (enum/action kram samet). */
        val PARAMETERS_JSON: String = """
            {
              "type": "object",
              "properties": {
                "action": {
                  "type": "string",
                  "enum": ["status", "connect", "reconnect", "install", "enable", "authorize"],
                  "description": "Defaults to status. connect and reconnect take hosted connector slugs only. install, enable and authorize take mcp:true targets only."
                },
                "connectors": {
                  "type": "array",
                  "items": {
                    "anyOf": [
                      {"type": "string"},
                      {
                        "type": "object",
                        "properties": {
                          "name": {"type": "string"},
                          "mcp": {
                            "type": "boolean",
                            "description": "true = a local MCP server from the catalog; absent or false = a hosted connector account."
                          }
                        },
                        "required": ["name"],
                        "additionalProperties": false
                      }
                    ]
                  },
                  "description": "Targets. REQUIRED for every action but status (e.g. [\"gmail\", {\"name\": \"linear\", \"mcp\": true}]); optional filter for status. A bare slug is a hosted connector, so an MCP server needs the object form with \"mcp\": true."
                },
                "force": {
                  "type": "boolean",
                  "description": "reconnect only: restart the authorization even if the app is connected (account switch)."
                }
              },
              "required": []
            }
        """.trimIndent()
    }
}
