package com.hermes.agent.gateway

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import com.hermes.agent.core.SessionDao
import com.hermes.agent.core.SessionEntity

/**
 * RoomLink room-member HTTP handlers — PARITY_LIST §8 "Hosted rooms".
 *
 * Asal roop: `gateway/platforms/api_server_room_grants.py` (chaar
 * endpoints) aur `gateway/platforms/api_server_room_dispatch.py`
 * (dispatch normalisation + hidden member session). Route table me
 * yeh `api_server.py:1762` par `_http_routes(self)` se judte hain.
 *
 * Endpoints — asal me yahi chaar hain (`/v1/rooms` naam ka koi
 * endpoint asal me nahi hai; loop ke RoomListResponse/RoomInfo stub
 * galat the):
 * - POST /v1/room-members/invitations — server-key auth; short-lived
 *   grant mint karo (201; `hermes.room_member.invitation`).
 * - GET /v1/room-members/capabilities — HermesRoom grant se live
 *   catalog lo (`hermes.room_member.capabilities`).
 * - POST /v1/room-members/grants/refresh — dispatch grant renew karo
 *   (`hermes.room_member.grant`).
 * - POST /v1/room-members/grants/revoke — grant revoke karo
 *   (`hermes.room_member.grant.revocation`).
 * Plus `/v1/runs` par room dispatch: body me
 * `hosted_room_dispatch` ho toh grant verify karke input/session
 * badlo (asal `_normalize_room_dispatch`).
 *
 * Auth: invitation par server key (interceptor pehle hi jaanch
 * chuka hai); baaki teenon par `Authorization: HermesRoom <token>`
 * grant (interceptor us scheme ko `/v1/runs` aur in teenon par
 * jaane deta hai — grant ki jaanch yahi handler karta hai).
 *
 * Error envelope: asal ka OpenAI-andaaz `{error: {message, type,
 * param, code}}` — `code` wire contract ka hissa hai (Desktop
 * `invalid_room_grant` vs `room_reauthorization_required` par
 * faisla karta hai), isliye yaha native `ErrorResponse` (jisme
 * `code` nahi hai) nahi chalta; `roomError` helper wahi envelope
 * banata hai. Sandesh shabd-shah asal jaisi hain.
 *
 * Handler patla hai — HTTP parat yaha, shuddh logic
 * `RoomGrants.kt` / `HostedRoomStore.kt` me (fixture se jaancha).
 * `catalogSource` HermesApp se aata hai (pending wiring): local
 * catalog profile ki config se banta hai (toolsets + approval mode
 * + max turns + room_link_url). `sessionDao` null ho toh dispatch
 * 403 deta hai (asal `RuntimeError("session database unavailable")`).
 */

private val roomMemberJson = Json { ignoreUnknownKeys = true }

/** Room catalog ka srot — HermesApp config se bharta hai (pending wiring). */
fun interface RoomCatalogSource {
    /**
     * Served `profile` ke liye `(execution_policy, catalog)` do —
     * asal `_local_room_catalog` (policy `executionPolicyMapping`
     * se, catalog `catalogMapping` se).
     */
    fun localCatalog(profile: String): Pair<JsonObject, JsonObject>
}

/** `/v1/runs` ke liye dispatch normalisation ka contract (RunsHandler use karta hai). */
fun interface RoomDispatchNormalizer {
    suspend fun normalize(call: ApplicationCall, body: JsonObject): RoomDispatchResult
}

/** Normalisation ka natija — naya body + dispatch/policy, ya HTTP galti. */
data class RoomDispatchResult(
    val body: JsonObject,
    val dispatch: JsonObject?,
    val executionPolicy: JsonObject?,
    val error: RoomHttpError?
)

/** Logic se aayi HTTP galti — asal ke `_json_error` jaisi (message + type + code + status). */
data class RoomHttpError(
    val status: HttpStatusCode,
    val message: String,
    val type: String = "invalid_request_error",
    val code: String? = null
)

/** Asal `_json_error` — OpenAI envelope, `code` ke saath. */
internal fun roomErrorBody(error: RoomHttpError): JsonObject = buildJsonObject {
    put("error", buildJsonObject {
        put("message", error.message)
        put("type", error.type)
        if (error.code != null) put("code", error.code)
    })
}

private suspend fun ApplicationCall.respondRoomError(error: RoomHttpError) {
    respond(error.status, roomErrorBody(error))
}

/** Asal `_room_grant_token` — `Authorization: HermesRoom <token>`. */
internal fun roomGrantToken(call: ApplicationCall): String {
    val raw = call.request.header(HttpHeaders.Authorization) ?: return ""
    val idx = raw.indexOf(' ')
    if (idx < 0) return ""
    val scheme = raw.substring(0, idx)
    val token = raw.substring(idx + 1)
    return if (scheme.equals("hermesroom", ignoreCase = true)) token.trim() else ""
}

/** Asal `_hard_expiry` — status horizon, warna dispatch horizon. */
private fun hardExpiry(claims: JsonObject): Double {
    val status = claims["status_expires_at"]?.jsonPrimitive?.doubleOrNull
    return status ?: (claims["expires_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
}

private fun JsonObject.asDoubleField(key: String, default: Double): Double {
    val raw = this[key] ?: return default
    val prim = try { raw.jsonPrimitive } catch (e: Exception) {
        throw HostedRoomPeerError("$key must be a number")
    }
    // Asal `float(...)` kharab value par ValueError deta hai — default nahi.
    return prim.doubleOrNull
        ?: prim.contentOrNull?.toDoubleOrNull()
        ?: throw HostedRoomPeerError("$key must be a number")
}

private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

class RoomMemberRoutes(
    private val secret: ByteArray,
    private val store: HostedRoomStore,
    /** Asal `local_authority_gateway_id()` — `install:<32-hex>`. */
    private val localInstallId: String,
    private val sessionDao: SessionDao?,
    private val catalogSource: RoomCatalogSource
) : RoomDispatchNormalizer {

    // -- invitations -------------------------------------------------------

    /**
     * Asal `_handle_room_member_invitation` — trusted home gateway ke
     * liye short-lived room/profile grant mint karo. Body: 5 required
     * identity fields + optional grant_id/ttl_seconds/
     * status_ttl_seconds. ttl 60..86400, status_ttl ttl..2592000.
     */
    suspend fun handleInvitation(call: ApplicationCall) {
        val body = try {
            roomMemberJson.parseToJsonElement(call.receiveText()).jsonObject
        } catch (e: Exception) {
            call.respondRoomError(
                RoomHttpError(HttpStatusCode.BadRequest, "Invalid JSON")
            )
            return
        }
        val required = setOf(
            "room_id", "home_install_id", "authority_gateway_id",
            "authority_epoch", "member_id"
        )
        val allowed = required + setOf("grant_id", "ttl_seconds", "status_ttl_seconds")
        if (body.keys - allowed != emptySet<String>() || !required.all { it in body.keys }) {
            call.respondRoomError(
                RoomHttpError(
                    HttpStatusCode.BadRequest,
                    "Invitation is missing required room authority fields.",
                    code = "invalid_room_invitation"
                )
            )
            return
        }
        val profile = call.requestProfile()
        try {
            val ttl = body.asDoubleField("ttl_seconds", 3600.0)
            if (ttl < 60 || ttl > 24 * 60 * 60) {
                throw HostedRoomPeerError("ttl_seconds must be between 60 and 86400")
            }
            val statusTtl = body.asDoubleField("status_ttl_seconds", ttl)
            if (statusTtl < ttl || statusTtl > 30 * 24 * 60 * 60) {
                throw HostedRoomPeerError(
                    "status_ttl_seconds must be at least ttl_seconds and no more than 2592000"
                )
            }
            val (executionPolicy, catalog) = catalogSource.localCatalog(profile)
            val policy = RoomExecutionPolicy.fromJsonObject(executionPolicy)
            val identity = roomIdentityOf(body, coerce = true)
            val grantId = body["grant_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: "grant-${UUID.randomUUID().toString().replace("-", "")}"
            val issuedAt = nowSeconds()
            val token = issueRoomGrant(
                secret,
                grantId = grantId,
                roomId = identity["room_id"]!!,
                homeInstallId = identity["home_install_id"]!!,
                authorityGatewayId = identity["authority_gateway_id"]!!,
                authorityEpoch = identity["authority_epoch"]!!.toInt(),
                memberId = identity["member_id"]!!,
                targetInstallId = localInstallId,
                targetProfile = profile,
                executionPolicyDigest = policy.policyDigest,
                issuedAt = issuedAt,
                ttlSeconds = ttl,
                statusTtlSeconds = statusTtl
            )
            val claims = decodeRoomGrant(secret, token, "status", now = issuedAt)
            store.reservePeerRoom(claims, hardExpiry(claims), now = issuedAt)
            call.respond(
                HttpStatusCode.Created,
                buildJsonObject {
                    put("object", "hermes.room_member.invitation")
                    put("grant", token)
                    put("target_profile", profile)
                    put("catalog", catalog)
                    put("expires_at", claims["expires_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
                    put("status_expires_at", claims["status_expires_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
                }
            )
        } catch (e: Exception) {
            // Asal: poora try `except Exception` se 400 deta hai.
            call.respondRoomError(
                RoomHttpError(
                    HttpStatusCode.BadRequest, e.message ?: "invalid room invitation",
                    code = "invalid_room_invitation"
                )
            )
        }
    }

    // -- capabilities ------------------------------------------------------

    /**
     * Asal `_handle_room_member_capabilities` — scoped grant verify
     * karke is target ka live room catalog do.
     */
    suspend fun handleCapabilities(call: ApplicationCall) {
        try {
            val claims = roomGrantClaims(call, permission = "status")
            val profile = call.requestProfile()
            val (targetProfile, installationId) = localTarget(claims, profile)
            val (_, catalog) = catalogSource.localCatalog(targetProfile)
            call.respond(
                buildJsonObject {
                    put("object", "hermes.room_member.capabilities")
                    put("room_id", claims["room_id"]?.jsonPrimitive?.contentOrNull ?: "")
                    put("home_install_id", claims["home_install_id"]?.jsonPrimitive?.contentOrNull ?: "")
                    put("authority_gateway_id", claims["authority_gateway_id"]?.jsonPrimitive?.contentOrNull ?: "")
                    put("authority_epoch", claims["authority_epoch"]?.jsonPrimitive?.longOrNull ?: 0L)
                    put("member_id", claims["member_id"]?.jsonPrimitive?.contentOrNull ?: "")
                    put("target_profile", targetProfile)
                    put("catalog", catalog)
                }
            )
        } catch (e: RoomGrantReauthorizationRequired) {
            call.respondRoomError(roomGrantErrorResponse(e))
        } catch (e: Exception) {
            // Asal: poora try `except Exception` se grant error response deta hai.
            call.respondRoomError(roomGrantErrorResponse(e))
        }
    }

    // -- grant refresh -----------------------------------------------------

    /**
     * Asal `_handle_room_member_grant_refresh` — dispatch access
     * renew karo (status-only bearer kabhi dispatch authority nahi
     * mint kar sakta — renewal ko live "dispatch" chahiye).
     */
    suspend fun handleGrantRefresh(call: ApplicationCall) {
        val body = try {
            val text = call.receiveText()
            if (text.isBlank()) JsonObject(emptyMap())
            else roomMemberJson.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            call.respondRoomError(
                RoomHttpError(HttpStatusCode.BadRequest, "Invalid JSON")
            )
            return
        }
        if (body.keys - setOf("ttl_seconds") != emptySet<String>()) {
            call.respondRoomError(
                RoomHttpError(
                    HttpStatusCode.BadRequest,
                    "Grant refresh accepts only ttl_seconds.",
                    code = "invalid_room_grant_refresh"
                )
            )
            return
        }
        try {
            val claims = roomGrantClaims(call, permission = "dispatch")
            val profile = call.requestProfile()
            val (targetProfile, installationId) = localTarget(claims, profile)
            val now = nowSeconds()
            val expiry = hardExpiry(claims)
            val remaining = expiry - now
            val requested = body.asDoubleField(
                "ttl_seconds", MAX_DISPATCH_GRANT_TTL_SECONDS.toDouble()
            )
            if (remaining <= 0 || requested <= 0) {
                throw HostedRoomPeerError("room grant renewal horizon expired")
            }
            val dispatchTtl = minOf(
                requested, MAX_DISPATCH_GRANT_TTL_SECONDS.toDouble(), remaining
            )
            val (executionPolicy, _) = catalogSource.localCatalog(targetProfile)
            val policy = RoomExecutionPolicy.fromJsonObject(executionPolicy)
            requireUnchangedExecutionPolicy(claims, executionPolicy)
            val identity = roomIdentityOf(claims, coerce = false)
            val token = issueRoomGrant(
                secret,
                grantId = "grant-refresh-${UUID.randomUUID().toString().replace("-", "")}",
                roomId = identity["room_id"]!!,
                homeInstallId = identity["home_install_id"]!!,
                authorityGatewayId = identity["authority_gateway_id"]!!,
                authorityEpoch = identity["authority_epoch"]!!.toInt(),
                memberId = identity["member_id"]!!,
                targetInstallId = installationId,
                targetProfile = targetProfile,
                executionPolicyDigest = policy.policyDigest,
                permissions = try {
                    claims["permissions"]?.jsonArray?.mapNotNull {
                        it.jsonPrimitive.contentOrNull
                    }?.takeIf { it.isNotEmpty() }
                } catch (e: Exception) {
                    null
                } ?: listOf("approve", "dispatch", "status", "stop"),
                issuedAt = now,
                ttlSeconds = dispatchTtl,
                statusExpiresAt = expiry
            )
            call.respond(
                buildJsonObject {
                    put("object", "hermes.room_member.grant")
                    put("grant", token)
                    put("expires_at", now + dispatchTtl)
                    put("status_expires_at", expiry)
                    put("execution_policy", executionPolicy)
                }
            )
        } catch (e: RoomGrantReauthorizationRequired) {
            call.respondRoomError(roomGrantErrorResponse(e))
        } catch (e: Exception) {
            // Asal: poora try `except Exception` se grant error response deta hai.
            call.respondRoomError(roomGrantErrorResponse(e))
        }
    }

    // -- grant revoke ------------------------------------------------------

    /**
     * Asal `_handle_room_member_grant_revoke` — exactly wahi scoped
     * grant revoke karo jo request ko authenticate karta hai.
     * Idempotent: retry (response khoya ho toh) denylisted grant se
     * bhi authenticate hota hai — isliye signature/scope/horizon
     * seedha verify karo, revocation lookup nahi.
     */
    suspend fun handleGrantRevoke(call: ApplicationCall) {
        val body = try {
            val text = call.receiveText()
            if (text.isBlank()) JsonObject(emptyMap())
            else roomMemberJson.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            call.respondRoomError(
                RoomHttpError(HttpStatusCode.BadRequest, "Invalid JSON")
            )
            return
        }
        if (body.isNotEmpty()) {
            call.respondRoomError(
                RoomHttpError(
                    HttpStatusCode.BadRequest,
                    "Grant revoke accepts no fields.",
                    code = "invalid_room_grant_revoke"
                )
            )
            return
        }
        try {
            val claims = decodeRoomGrant(
                secret, roomGrantToken(call), "status", now = nowSeconds()
            )
            localTarget(claims, call.requestProfile())
            store.revokeRoomGrantScope(claims, hardExpiry(claims), now = nowSeconds())
            call.respond(
                buildJsonObject {
                    put("object", "hermes.room_member.grant.revocation")
                    put("revoked", true)
                }
            )
        } catch (e: Exception) {
            call.respondRoomError(roomGrantErrorResponse(e))
        }
    }

    // -- room dispatch (POST /v1/runs) -------------------------------------

    /**
     * Asal `_normalize_room_dispatch` — scoped RoomLink dispatch
     * request validate/normalize karo. Room token na ho toh body
     * waisi ki waisi, koi galti nahi (aam runs bilkul waisa hi
     * chalte hain).
     */
    override suspend fun normalize(call: ApplicationCall, body: JsonObject): RoomDispatchResult {
        val roomToken = roomGrantToken(call)
        if (roomToken.isEmpty()) {
            return RoomDispatchResult(body, null, null, null)
        }
        if (body.keys - setOf("input", "hosted_room_dispatch") != emptySet<String>()) {
            return RoomDispatchResult(
                body, null, null,
                RoomHttpError(
                    HttpStatusCode.BadRequest,
                    "Room dispatch accepts only input and hosted_room_dispatch.",
                    code = "invalid_room_dispatch"
                )
            )
        }
        return try {
            val dispatch = HostedMemberDispatch.fromJsonObject(body["hosted_room_dispatch"])
            verifyRoomGrant(secret, roomToken, dispatch, permission = "dispatch", now = nowSeconds())
            val activeProfile = call.requestProfile()
            if (dispatch.targetProfile != activeProfile ||
                dispatch.targetInstallId != localInstallId
            ) {
                throw HostedRoomPeerError("room dispatch target does not match this profile")
            }
            val (executionPolicy, catalog) = catalogSource.localCatalog(activeProfile)
            val policy = RoomExecutionPolicy.fromJsonObject(executionPolicy)
            if (policy.policyDigest != dispatch.executionPolicyDigest) {
                throw HostedRoomPeerError("room execution policy changed")
            }
            val catalogObj = GatewayRoomCatalog.fromJsonObject(catalog)
            if (catalogObj.catalogDigest != dispatch.capabilityDigest) {
                throw HostedRoomPeerError("room capability catalog changed")
            }
            val input = body["input"]
            val inputText = if (input is JsonPrimitive) input.contentOrNull else null
            if (input != null && input !is JsonPrimitive) {
                throw HostedRoomPeerError("room dispatch input does not match its prompt")
            }
            if (inputText != null && inputText != dispatch.prompt) {
                throw HostedRoomPeerError("room dispatch input does not match its prompt")
            }
            val expectedKey = "room:${dispatch.taskId}:${dispatch.executionGeneration}"
            val idempotencyKey = call.request.header("Idempotency-Key")?.trim() ?: ""
            if (idempotencyKey != expectedKey) {
                throw HostedRoomPeerError("room dispatch idempotency key is invalid")
            }
            val sessionId = ensureHostedMemberSession(dispatch)
            val normalized = buildJsonObject {
                put("input", dispatch.prompt)
                put("session_id", sessionId)
                put("hosted_room_dispatch", dispatch.asJsonObject())
                put("_room_execution_policy", policy.asJsonObject())
            }
            RoomDispatchResult(
                normalized, dispatch.asJsonObject(), policy.asJsonObject(), null
            )
        } catch (e: Exception) {
            RoomDispatchResult(body, null, null, roomDispatchError(e))
        }
    }

    /**
     * Asal `_ensure_hosted_member_session` — target ka canonical
     * hidden group session banao ya verify karo. Namespace `Group:
     * <room_id>` jaan-boojh kar reuse hota hai (Desktop-assisted ->
     * hosted ek hi transcript rakhta hai); title kisi aur session ka
     * ho toh fail closed, merge nahi.
     */
    suspend fun ensureHostedMemberSession(dispatch: HostedMemberDispatch): String {
        val dao = sessionDao
            ?: throw HostedRoomPeerError("session database unavailable")
        val sessionId = hostedMemberSessionId(dispatch)
        val title = "Group: ${dispatch.roomId}"
        val existing = dao.getSession(sessionId)
        if (existing != null) {
            if (existing.title != title || existing.source != "bot_room") {
                throw HostedRoomPeerError("room session identity conflicts with existing data")
            }
            return sessionId
        }
        val conflict = dao.getSessionByTitle(title)
        if (conflict != null) {
            throw HostedRoomPeerError(
                "Another group already uses this room title on the target gateway. " +
                    "Rename or migrate that group before retrying."
            )
        }
        dao.insertSession(
            SessionEntity(
                id = sessionId,
                source = "bot_room",
                title = title,
                startedAt = nowSeconds(),
                metadataJson = "{\"hidden\":true}"
            )
        )
        return sessionId
    }

    // -- shared helpers ----------------------------------------------------

    /**
     * Asal `_room_grant_claims` — signature/scope/horizon + revocation
     * + currency (live reservation) teeno jaancho.
     */
    private fun roomGrantClaims(call: ApplicationCall, permission: String): JsonObject {
        val token = roomGrantToken(call)
        if (token.isEmpty()) throw HostedRoomGrantError("room grant is missing")
        val claims = decodeRoomGrant(secret, token, permission, now = nowSeconds())
        if (store.roomGrantIsRevoked(claims, now = nowSeconds())) {
            throw RoomGrantReauthorizationRequired("room grant is revoked")
        }
        if (!store.peerRoomGrantIsCurrent(claims, now = nowSeconds())) {
            throw RoomGrantReauthorizationRequired("room grant is no longer current")
        }
        return claims
    }

    /**
     * Asal `_local_target` — claims isi gateway/profile ko target
     * karte hain ya nahi.
     */
    private fun localTarget(claims: JsonObject?, profile: String): Pair<String, String> {
        if (claims != null) {
            val targetProfile = claims["target_profile"]?.jsonPrimitive?.contentOrNull
            val targetInstall = claims["target_install_id"]?.jsonPrimitive?.contentOrNull
            if (targetProfile != profile || targetInstall != localInstallId) {
                throw HostedRoomPeerError("room grant target does not match this profile")
            }
        }
        return profile to localInstallId
    }

    /** Asal `_room_grant_error_response` — 401 invalid grant, 403 reauthorization. */
    private fun roomGrantErrorResponse(exc: Exception?): RoomHttpError {
        return if (exc is RoomGrantReauthorizationRequired) {
            RoomHttpError(
                HttpStatusCode.Forbidden,
                "Room authorization needs to be renewed.",
                type = "gateway_auth_error",
                code = "room_reauthorization_required"
            )
        } else {
            RoomHttpError(
                HttpStatusCode.Unauthorized,
                "Room authorization is invalid or expired.",
                type = "gateway_auth_error",
                code = "invalid_room_grant"
            )
        }
    }

    /** Asal `_room_dispatch_error` — policy/catalog badle toh reauthorization sandesh. */
    private fun roomDispatchError(exc: Exception): RoomHttpError {
        val message = exc.message ?: "invalid room dispatch"
        val lowered = message.lowercase()
        return when {
            "execution policy" in lowered || "remote room execution requires" in lowered ->
                RoomHttpError(
                    HttpStatusCode.Forbidden,
                    "Room execution policy changed; reauthorization is required.",
                    code = "room_execution_policy_changed"
                )
            "capability catalog changed" in lowered ->
                RoomHttpError(
                    HttpStatusCode.Forbidden,
                    "Room capability catalog changed; reauthorization is required.",
                    code = "room_capability_catalog_changed"
                )
            else -> RoomHttpError(
                HttpStatusCode.Forbidden, message, code = "invalid_room_dispatch"
            )
        }
    }

    /** Asal `_require_unchanged_execution_policy`. */
    private fun requireUnchangedExecutionPolicy(
        claims: JsonObject,
        executionPolicy: JsonObject
    ) {
        val digest = executionPolicy["policy_digest"]?.jsonPrimitive?.contentOrNull ?: ""
        val claimDigest = claims["execution_policy_digest"]?.jsonPrimitive?.contentOrNull ?: ""
        if (digest != claimDigest) {
            throw RoomGrantReauthorizationRequired("room execution policy changed")
        }
    }

    /**
     * Asal `_room_identity` — paanch identity fields; `coerce` par
     * raw body values par str/int lagao (invitation), warna claims
     * se seedha lo (refresh).
     */
    private fun roomIdentityOf(source: JsonObject, coerce: Boolean): Map<String, String> {
        val fields = listOf(
            "room_id", "home_install_id", "authority_gateway_id",
            "authority_epoch", "member_id"
        )
        val out = mutableMapOf<String, String>()
        for (key in fields) {
            val raw = source[key]
                ?: throw HostedRoomPeerError("room grant scope is incomplete")
            if (key == "authority_epoch") {
                val num = if (coerce) {
                    raw.jsonPrimitive.contentOrNull?.toIntOrNull()
                        ?: raw.jsonPrimitive.longOrNull?.toInt()
                } else {
                    raw.jsonPrimitive.longOrNull?.toInt()
                }
                out[key] = (num ?: throw HostedRoomPeerError("authority_epoch is invalid")).toString()
            } else {
                // coerce: number bhi str() jaisa text ban jata hai (asal `_room_identity`).
                val text = if (coerce) {
                    try { raw.jsonPrimitive.content } catch (e: Exception) { null }
                } else {
                    raw.jsonPrimitive.contentOrNull
                } ?: throw HostedRoomPeerError("$key is invalid")
                out[key] = text
            }
        }
        return out
    }
}

/** Asal `RoomGrantReauthorizationRequired` — valid grant revoke/supersede hua. */
class RoomGrantReauthorizationRequired(message: String) : Exception(message)
