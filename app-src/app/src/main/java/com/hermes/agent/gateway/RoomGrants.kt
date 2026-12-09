package com.hermes.agent.gateway

import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * RoomLink room-member grants, capability catalog, execution policy aur
 * member dispatch — PARITY_LIST §8 "Hosted rooms".
 *
 * Asal roop: `gateway/hosted_room_peer.py` (grants + catalog + dispatch),
 * `gateway/hosted_room_execution_policy.py` (policy) aur
 * `gateway/hosted_rooms_common.py` (validators + canonical JSON).
 *
 * ASAL SACH — loop ke stub types (RoomListResponse/RoomInfo) asal me
 * kabhi the hi nahi: asal Hermes me `/v1/rooms` naam ka koi CRUD
 * endpoint nahi hai. Hosted rooms ka asal HTTP roop RoomLink hai —
 * chaar `/v1/room-members/...` endpoints
 * (`gateway/platforms/api_server_room_grants.py`) aur `/v1/runs` par
 * `hosted_room_dispatch` normalisation
 * (`gateway/platforms/api_server_room_dispatch.py`). Yahi file usi
 * ka shuddh (koi Android/network nahi) hissa hai; HTTP handlers
 * `gateway/RoomMemberRoutes.kt` me hain, durable store
 * `gateway/HostedRoomStore.kt` me hai.
 *
 * Cross-gateway wire compatibility: grant token, catalog digest aur
 * policy digest Python gateway ke saath byte-identical hone chahiye —
 * isliye canonical JSON yaha haath se likha hai (sorted keys, `,`
 * aur `:` separators, ensure_ascii escaping, Python jaisa float
 * rendering). kotlinx ka default encoder yeh guarantee nahi deta.
 */

// ---------------------------------------------------------------------------
// Galtiyan (asal ke error classes ke barabar)
// ---------------------------------------------------------------------------

/** Asal `HostedRoomPeerError` (ValueError). */
open class HostedRoomPeerError(message: String) : Exception(message)

/** Asal `HostedRoomGrantError` — grant galat ya expired. */
class HostedRoomGrantError(message: String) : HostedRoomPeerError(message)

/** Asal `RoomExecutionPolicyError` (ValueError). */
class RoomExecutionPolicyError(message: String) : Exception(message)

// ---------------------------------------------------------------------------
// Constants (asal ke naam aur values wahi)
// ---------------------------------------------------------------------------

/** Asal `PROTOCOL_VERSION` — v2; v1 draft se wire-compatible nahi hai. */
const val ROOM_PROTOCOL_VERSION = 2

/** Asal `MAX_TOKEN_BYTES` — grant token 16 KiB se bada nahi. */
const val MAX_ROOM_TOKEN_BYTES = 16 * 1024

/** Asal `MAX_PROMPT_BYTES` — dispatch prompt 256 KiB se bada nahi. */
const val MAX_ROOM_PROMPT_BYTES = 256 * 1024

/** Asal `MAX_DISPATCH_GRANT_TTL_SECONDS` — dispatch grant max 24h. */
const val MAX_DISPATCH_GRANT_TTL_SECONDS = 24 * 60 * 60

/** Asal `MAX_STATUS_GRANT_TTL_SECONDS` — status grant max 30 din. */
const val MAX_STATUS_GRANT_TTL_SECONDS = 30 * 24 * 60 * 60

/** Asal `_GRANT_PERMISSIONS` — grant ki chaar permissions. */
val ROOM_GRANT_PERMISSIONS: Set<String> = setOf("approve", "dispatch", "status", "stop")

/** Asal `_LINK_MODES`. */
val ROOM_LINK_MODES: Set<String> = setOf("direct", "overlay", "relay", "pull", "desktop")

/** Asal `POLICY_VERSION`. */
const val ROOM_POLICY_VERSION = 1

/** Asal `MAX_POLICY_TOOLSETS`. */
const val MAX_POLICY_TOOLSETS = 128

/** Asal `MAX_POLICY_ITERATIONS` — (1 shl 53) - 1. */
const val MAX_POLICY_ITERATIONS = (1L shl 53) - 1L

// ---------------------------------------------------------------------------
// Canonical JSON (asal `hosted_rooms_common.compact_json`)
// ---------------------------------------------------------------------------

private val ROOM_IDENTIFIER_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,255}$")
private val ROOM_DIGEST_RE = Regex("^[0-9a-f]{64}$")
private val ROOM_ACTOR_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]*$")
private val INSTALL_ID_RE = Regex("^[0-9a-f]{32}$")

/**
 * Python `json.dumps(..., ensure_ascii=True, sort_keys=True,
 * separators=(",", ":"))` ka barabar. Keys sorted; string me
 * non-ASCII `\uXXXX` (surrogate pair alag-alag, Python jaisa);
 * float Python repr jaisa (poora float `1796832000.0`, aadha
 * `1796832000.5` — kabhi exponent nahi).
 */
fun canonicalJson(element: JsonElement): String {
    val out = StringBuilder()
    appendCanonical(element, out)
    return out.toString()
}

private fun appendCanonical(element: JsonElement, out: StringBuilder) {
    when (element) {
        is JsonNull -> out.append("null")
        is JsonObject -> {
            out.append('{')
            var first = true
            for (key in element.keys.sorted()) {
                if (!first) out.append(',')
                first = false
                appendCanonicalString(key, out)
                out.append(':')
                appendCanonical(element[key]!!, out)
            }
            out.append('}')
        }
        is JsonArray -> {
            out.append('[')
            var first = true
            for (item in element) {
                if (!first) out.append(',')
                first = false
                appendCanonical(item, out)
            }
            out.append(']')
        }
        is JsonPrimitive -> {
            when {
                element.isString -> appendCanonicalString(element.content, out)
                element.booleanOrNull != null -> out.append(element.booleanOrNull.toString())
                else -> out.append(canonicalNumber(element))
            }
        }
    }
}

private fun canonicalNumber(element: JsonPrimitive): String {
    // Int/long seedha; double Python repr jaisa.
    element.longOrNull?.let { return it.toString() }
    val d = element.doubleOrNull ?: return element.content
    if (!d.isFinite()) throw HostedRoomPeerError("room grant number is invalid")
    if (d == kotlin.math.floor(d) && kotlin.math.abs(d) < 9.007199254740992E15) {
        return "${d.toLong()}.0"
    }
    return BigDecimal.valueOf(d).toPlainString()
}

private fun appendCanonicalString(value: String, out: StringBuilder) {
    out.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> {
                if (ch.code < 0x20 || ch.code > 0x7E) {
                    out.append("\\u%04x".format(ch.code))
                } else {
                    out.append(ch)
                }
            }
        }
    }
    out.append('"')
}

/** SHA-256 hex (asal `_catalog_digest` / `_policy_digest` / scope key). */
fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private fun hmacSha256(secret: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun b64UrlEncode(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun b64UrlDecode(value: String): ByteArray {
    return try {
        // Kotlin `%` truncated remainder deta hai (Python `%` floored) —
        // padding ke liye `mod` chahiye, warna -1 repeat par throw hota hai.
        Base64.getUrlDecoder().decode(value + "=".repeat((-value.length).mod(4)))
    } catch (e: IllegalArgumentException) {
        throw HostedRoomGrantError("room grant encoding is invalid")
    }
}

private fun nowSeconds(now: Double?): Double =
    if (now == null) System.currentTimeMillis() / 1000.0 else now

// ---------------------------------------------------------------------------
// Validators (asal `hosted_rooms_common` + `hosted_room_peer` ke barabar)
// ---------------------------------------------------------------------------

/**
 * Asal `identifier()` — strip karke pattern + max chars jaancho.
 * `pattern = null` sirf shape check chhodta hai (room name jaisa).
 */
fun roomIdentifier(
    value: Any?,
    field: String,
    maxChars: Int = 256,
    pattern: Regex? = ROOM_IDENTIFIER_RE,
    invalid: String? = null
): String {
    if (value !is String) throw HostedRoomPeerError("$field is invalid")
    val stripped = value.trim()
    if (stripped.isEmpty() || stripped.length > maxChars ||
        (pattern != null && !pattern.matches(stripped))
    ) {
        throw HostedRoomPeerError(invalid ?: "$field is invalid")
    }
    return stripped
}

/** Asal `_digest` — 64 lowercase hex. */
fun roomDigest(value: Any?, field: String): String {
    if (value !is String || !ROOM_DIGEST_RE.matches(value)) {
        throw HostedRoomPeerError("$field must be a sha256 digest")
    }
    return value
}

/** Asal `bounded_int` — bool nahi, int hi, range me. */
fun roomPositiveInt(value: JsonElement?, field: String): Int {
    val n = value?.jsonPrimitive?.longOrNull
        ?: throw HostedRoomPeerError("$field must be a positive integer")
    if (n < 1 || n > Int.MAX_VALUE) {
        throw HostedRoomPeerError("$field must be a positive integer")
    }
    return n.toInt()
}

/**
 * Asal `exact_fields` — required (+ optional) keys hi hone chahiye;
 * galti ka sandesh shabd-shah (missing/unknown, sorted, comma-join).
 */
fun requireExactRoomFields(
    obj: JsonObject,
    label: String,
    required: Set<String>,
    optional: Set<String> = emptySet()
) {
    val keys = obj.keys
    val missing = (required - keys).sorted()
    if (missing.isNotEmpty()) {
        throw HostedRoomPeerError("$label missing fields: ${missing.joinToString(", ")}")
    }
    val unknown = (keys - required - optional).sorted()
    if (unknown.isNotEmpty()) {
        throw HostedRoomPeerError("$label unknown fields: ${unknown.joinToString(", ")}")
    }
}

private fun JsonObject.reqString(key: String, field: String = key): String {
    val raw = this[key]?.jsonPrimitive?.contentOrNull
        ?: throw HostedRoomPeerError("$field is invalid")
    return raw
}

private fun JsonObject.reqBool(key: String, field: String = key): Boolean {
    return this[key]?.jsonPrimitive?.booleanOrNull
        ?: throw HostedRoomPeerError("$field must be a boolean")
}

private fun JsonObject.reqNonEmptyList(key: String, field: String = key): JsonArray {
    val arr = try { this[key]?.jsonArray } catch (e: Exception) { null }
        ?: throw HostedRoomPeerError("$field must be a non-empty list")
    if (arr.isEmpty()) throw HostedRoomPeerError("$field must be a non-empty list")
    return arr
}

// ---------------------------------------------------------------------------
// HostedMemberDispatch (asal `hosted_room_peer.HostedMemberDispatch`)
// ---------------------------------------------------------------------------

/** Ek remote room member attempt ki recipient-validated pehchan. */
data class HostedMemberDispatch(
    val protocolVersion: Int,
    val roomId: String,
    val homeInstallId: String,
    val authorityGatewayId: String,
    val authorityEpoch: Int,
    val memberId: String,
    val targetInstallId: String,
    val targetProfile: String,
    val taskId: String,
    val executionGeneration: Int,
    val sourceEventSeq: Int,
    val cancellationScopeId: String,
    val prompt: String,
    val promptDigest: String,
    val capabilityDigest: String,
    val executionPolicyDigest: String,
    val traceId: String
) {
    /** Canonical wire mapping (asal `asdict` — field order wahi). */
    fun asJsonObject(): JsonObject = buildJsonObject {
        put("protocol_version", protocolVersion)
        put("room_id", roomId)
        put("home_install_id", homeInstallId)
        put("authority_gateway_id", authorityGatewayId)
        put("authority_epoch", authorityEpoch)
        put("member_id", memberId)
        put("target_install_id", targetInstallId)
        put("target_profile", targetProfile)
        put("task_id", taskId)
        put("execution_generation", executionGeneration)
        put("source_event_seq", sourceEventSeq)
        put("cancellation_scope_id", cancellationScopeId)
        put("prompt", prompt)
        put("prompt_digest", promptDigest)
        put("capability_digest", capabilityDigest)
        put("execution_policy_digest", executionPolicyDigest)
        put("trace_id", traceId)
    }

    companion object {
        private val DISPATCH_FIELDS = listOf(
            "protocol_version", "room_id", "home_install_id",
            "authority_gateway_id", "authority_epoch", "member_id",
            "target_install_id", "target_profile", "task_id",
            "execution_generation", "source_event_seq",
            "cancellation_scope_id", "capability_digest",
            "execution_policy_digest", "trace_id"
        )

        fun fromJsonObject(value: JsonElement?): HostedMemberDispatch {
            val obj = try { value?.jsonObject } catch (e: Exception) { null }
                ?: throw HostedRoomPeerError("dispatch must be an object")
            requireExactRoomFields(
                obj, "dispatch",
                DISPATCH_FIELDS.toSet() + setOf("prompt", "prompt_digest")
            )
            val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull
                ?: throw HostedRoomPeerError("prompt must be a non-empty string")
            if (prompt.isBlank()) throw HostedRoomPeerError("prompt must be a non-empty string")
            if (prompt.toByteArray(Charsets.UTF_8).size > MAX_ROOM_PROMPT_BYTES) {
                throw HostedRoomPeerError("prompt is too large")
            }
            val promptDigest = roomDigest(
                obj["prompt_digest"]?.jsonPrimitive?.contentOrNull, "prompt_digest"
            )
            val promptHash = sha256Hex(prompt.toByteArray(Charsets.UTF_8))
            if (promptHash != promptDigest) {
                throw HostedRoomPeerError("prompt_digest does not match prompt")
            }
            return HostedMemberDispatch(
                protocolVersion = roomPositiveInt(obj["protocol_version"], "protocol_version"),
                roomId = roomIdentifier(obj.reqString("room_id"), "room_id"),
                homeInstallId = roomIdentifier(obj.reqString("home_install_id"), "home_install_id"),
                authorityGatewayId = roomIdentifier(
                    obj.reqString("authority_gateway_id"), "authority_gateway_id"
                ),
                authorityEpoch = roomPositiveInt(obj["authority_epoch"], "authority_epoch"),
                memberId = roomIdentifier(obj.reqString("member_id"), "member_id"),
                targetInstallId = roomIdentifier(obj.reqString("target_install_id"), "target_install_id"),
                targetProfile = roomIdentifier(obj.reqString("target_profile"), "target_profile"),
                taskId = roomIdentifier(obj.reqString("task_id"), "task_id"),
                executionGeneration = roomPositiveInt(
                    obj["execution_generation"], "execution_generation"
                ),
                sourceEventSeq = roomPositiveInt(obj["source_event_seq"], "source_event_seq"),
                cancellationScopeId = roomIdentifier(
                    obj.reqString("cancellation_scope_id"), "cancellation_scope_id"
                ),
                prompt = prompt,
                promptDigest = promptDigest,
                capabilityDigest = roomDigest(
                    obj["capability_digest"]?.jsonPrimitive?.contentOrNull, "capability_digest"
                ),
                executionPolicyDigest = roomDigest(
                    obj["execution_policy_digest"]?.jsonPrimitive?.contentOrNull,
                    "execution_policy_digest"
                ),
                traceId = roomIdentifier(obj.reqString("trace_id"), "trace_id")
            )
        }
    }
}

// ---------------------------------------------------------------------------
// RoomExecutionPolicy (asal `hosted_room_execution_policy`)
// ---------------------------------------------------------------------------

/** Target-issued execution authority — agent aur approval boundary par lagti hai. */
data class RoomExecutionPolicy(
    val version: Int,
    val targetProfile: String,
    val enabledToolsets: List<String>,
    val approvalMode: String,
    val maxIterations: Long,
    val policyDigest: String
) {
    fun asJsonObject(): JsonObject = buildJsonObject {
        put("version", version)
        put("target_profile", targetProfile)
        put("enabled_toolsets", JsonArray(enabledToolsets.map { JsonPrimitive(it) }))
        put("approval_mode", approvalMode)
        put("max_iterations", maxIterations)
        put("policy_digest", policyDigest)
    }

    companion object {
        private val POLICY_FIELDS = setOf(
            "version", "target_profile", "enabled_toolsets",
            "approval_mode", "max_iterations", "policy_digest"
        )

        fun fromJsonObject(value: JsonElement?): RoomExecutionPolicy {
            val obj = try { value?.jsonObject } catch (e: Exception) { null }
                ?: throw RoomExecutionPolicyError("execution policy fields are invalid")
            if (obj.keys != POLICY_FIELDS) {
                throw RoomExecutionPolicyError("execution policy fields are invalid")
            }
            if (obj["version"]?.jsonPrimitive?.intOrNull != ROOM_POLICY_VERSION) {
                throw RoomExecutionPolicyError("execution policy version is unsupported")
            }
            // Policy wala identifier galti ko apni error class me badalta hai.
            val targetProfile = try {
                roomIdentifier(obj.reqString("target_profile"), "target_profile")
            } catch (e: HostedRoomPeerError) {
                throw RoomExecutionPolicyError(e.message ?: "target_profile is invalid")
            }
            val rawToolsets = try { obj["enabled_toolsets"]?.jsonArray } catch (e: Exception) { null }
                ?: throw RoomExecutionPolicyError("enabled_toolsets are invalid")
            if (rawToolsets.isEmpty() || rawToolsets.size > MAX_POLICY_TOOLSETS) {
                throw RoomExecutionPolicyError("enabled_toolsets are invalid")
            }
            val toolsets = try {
                rawToolsets.map {
                    roomIdentifier(it.jsonPrimitive.contentOrNull, "enabled_toolset")
                }.sorted()
            } catch (e: HostedRoomPeerError) {
                throw RoomExecutionPolicyError(e.message ?: "enabled_toolsets are invalid")
            }
            if (toolsets.toSet().size != toolsets.size || "bot_room" !in toolsets) {
                throw RoomExecutionPolicyError("enabled_toolsets are invalid")
            }
            val approvalMode = normalizeRoomApprovalMode(
                obj["approval_mode"]?.jsonPrimitive?.contentOrNull
            )
            val maxIterations = obj["max_iterations"]?.jsonPrimitive?.longOrNull
                ?: throw RoomExecutionPolicyError("max_iterations is invalid")
            if (maxIterations < 1 || maxIterations > MAX_POLICY_ITERATIONS) {
                throw RoomExecutionPolicyError("max_iterations is invalid")
            }
            val unsigned = buildJsonObject {
                put("version", ROOM_POLICY_VERSION)
                put("target_profile", targetProfile)
                put("enabled_toolsets", JsonArray(toolsets.map { JsonPrimitive(it) }))
                put("approval_mode", approvalMode)
                put("max_iterations", maxIterations)
            }
            val supplied = obj["policy_digest"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.lowercase() ?: ""
            if (supplied != sha256Hex(canonicalJson(unsigned).toByteArray(Charsets.US_ASCII))) {
                throw RoomExecutionPolicyError("policy_digest does not match the execution policy")
            }
            return RoomExecutionPolicy(
                ROOM_POLICY_VERSION, targetProfile, toolsets,
                approvalMode, maxIterations, supplied
            )
        }
    }
}

/**
 * Asal `_normalize_approval_mode` ka hissa — sirf manual/smart/off
 * chalte hain; baaki fail closed (asal YOLO/off policy ko catalog
 * se bhi rokta hai — neeche `catalogMapping` dekho).
 */
fun normalizeRoomApprovalMode(value: String?): String {
    val mode = (value ?: "").trim().lowercase()
    if (mode !in setOf("manual", "smart", "off")) {
        throw RoomExecutionPolicyError("approval_mode is invalid")
    }
    return mode
}

/**
 * Asal `execution_policy_mapping(target_profile, config)` — native
 * me config seedha nahi padhta: HermesApp `Toolsets.API_SERVER` +
 * config ki approvals.mode + max turns de (pending wiring).
 * Digest ke liye toolsets sorted + "bot_room" hamesha andar.
 */
fun executionPolicyMapping(
    targetProfile: String,
    toolsets: Collection<String>,
    approvalMode: String,
    maxIterations: Long
): JsonObject {
    val profile = try {
        roomIdentifier(targetProfile, "target_profile")
    } catch (e: HostedRoomPeerError) {
        throw RoomExecutionPolicyError(e.message ?: "target_profile is invalid")
    }
    val sets = try {
        (toolsets + "bot_room").map {
            roomIdentifier(it, "enabled_toolset")
        }.sorted().distinct()
    } catch (e: HostedRoomPeerError) {
        throw RoomExecutionPolicyError(e.message ?: "enabled_toolsets are invalid")
    }
    if (sets.isEmpty() || sets.size > MAX_POLICY_TOOLSETS) {
        throw RoomExecutionPolicyError("enabled_toolsets are invalid")
    }
    val mode = normalizeRoomApprovalMode(approvalMode)
    val iterations = maxIterations.coerceAtMost(MAX_POLICY_ITERATIONS)
    if (iterations < 1) throw RoomExecutionPolicyError("max_iterations is invalid")
    val unsigned = buildJsonObject {
        put("version", ROOM_POLICY_VERSION)
        put("target_profile", profile)
        put("enabled_toolsets", JsonArray(sets.map { JsonPrimitive(it) }))
        put("approval_mode", mode)
        put("max_iterations", iterations)
    }
    val digest = sha256Hex(canonicalJson(unsigned).toByteArray(Charsets.US_ASCII))
    return buildJsonObject {
        put("version", ROOM_POLICY_VERSION)
        put("target_profile", profile)
        put("enabled_toolsets", JsonArray(sets.map { JsonPrimitive(it) }))
        put("approval_mode", mode)
        put("max_iterations", iterations)
        put("policy_digest", digest)
    }
}

// ---------------------------------------------------------------------------
// GatewayRoomCatalog (asal `hosted_room_peer.GatewayRoomCatalog`)
// ---------------------------------------------------------------------------

/** Ek gateway ki authenticated capabilities — uske Bots ko milti hain. */
data class GatewayRoomCatalog(
    val installationId: String,
    val protocolVersions: List<Int>,
    val linkModes: List<String>,
    val persistentProcess: Boolean,
    val text: Boolean,
    val attachments: Boolean,
    val executionPolicy: RoomExecutionPolicy,
    val catalogDigest: String,
    val endpointUrl: String? = null,
    val endpointReason: String? = null,
    val transportSecurity: String? = null
) {
    fun asJsonObject(): JsonObject = buildJsonObject {
        put("installation_id", installationId)
        put("protocol_versions", JsonArray(protocolVersions.map { JsonPrimitive(it) }))
        put("link_modes", JsonArray(linkModes.map { JsonPrimitive(it) }))
        put("persistent_process", persistentProcess)
        put("text", text)
        put("attachments", attachments)
        put("execution_policy", executionPolicy.asJsonObject())
        put("catalog_digest", catalogDigest)
        if (endpointUrl != null || endpointReason != null) {
            put("endpoint", endpointMapping())
        }
    }

    fun endpointMapping(): JsonObject = buildJsonObject {
        if (endpointUrl == null) {
            put("available", false)
            put("reason", endpointReason ?: "not_configured")
        } else {
            put("available", true)
            put("url", endpointUrl)
            put("transport_security", transportSecurity ?: "tls")
        }
    }

    companion object {
        private val CATALOG_FIELDS = setOf(
            "installation_id", "protocol_versions", "link_modes",
            "persistent_process", "text", "attachments",
            "execution_policy", "catalog_digest"
        )

        fun catalogDigestOf(value: JsonObject): String {
            val without = buildJsonObject {
                for ((k, v) in value) if (k != "catalog_digest") put(k, v)
            }
            return sha256Hex(canonicalJson(without).toByteArray(Charsets.US_ASCII))
        }

        fun fromJsonObject(value: JsonElement?): GatewayRoomCatalog {
            val obj = try { value?.jsonObject } catch (e: Exception) { null }
                ?: throw HostedRoomPeerError("capability catalog is invalid")
            requireExactRoomFields(
                obj, "capability catalog", CATALOG_FIELDS, setOf("endpoint")
            )
            val installationId = roomIdentifier(
                obj.reqString("installation_id"), "installation_id"
            )
            val versionsRaw = obj.reqNonEmptyList("protocol_versions")
            val versions = versionsRaw.map {
                roomPositiveInt(it, "protocol_version")
            }.sorted().distinct()
            val linksRaw = obj.reqNonEmptyList("link_modes")
            val links = linksRaw.map {
                it.jsonPrimitive.contentOrNull
                    ?: throw HostedRoomPeerError("link_modes contains an unsupported mode")
            }
            if (links.any { it !in ROOM_LINK_MODES }) {
                throw HostedRoomPeerError("link_modes contains an unsupported mode")
            }
            val dedupedLinks = links.distinct()
            val persistent = obj.reqBool("persistent_process")
            val text = obj.reqBool("text")
            val attachments = obj.reqBool("attachments")
            val policy = RoomExecutionPolicy.fromJsonObject(obj["execution_policy"])
            var endpointUrl: String? = null
            var endpointReason: String? = null
            var transportSecurity: String? = null
            val endpointRaw = obj["endpoint"]
            if (endpointRaw != null) {
                val parsed = parseRoomEndpoint(endpointRaw)
                endpointUrl = parsed.first
                endpointReason = parsed.second
                transportSecurity = parsed.third
            }
            val digest = roomDigest(
                obj["catalog_digest"]?.jsonPrimitive?.contentOrNull, "catalog_digest"
            )
            val catalog = GatewayRoomCatalog(
                installationId, versions, dedupedLinks, persistent, text,
                attachments, policy, digest, endpointUrl, endpointReason,
                transportSecurity
            )
            if (catalogDigestOf(catalog.asJsonObject()) != digest) {
                throw HostedRoomPeerError("catalog_digest does not match the catalog")
            }
            return catalog
        }
    }
}

private fun parseRoomEndpoint(value: JsonElement): Triple<String?, String?, String?> {
    val obj = try { value.jsonObject } catch (e: Exception) { null }
        ?: throw HostedRoomPeerError("endpoint capability is invalid")
    val available = obj["available"]?.jsonPrimitive?.booleanOrNull
        ?: throw HostedRoomPeerError("endpoint capability is invalid")
    if (!available) {
        requireExactRoomFields(obj, "endpoint capability", setOf("available", "reason"))
        val reason = roomIdentifier(obj.reqString("reason"), "endpoint.reason")
        return Triple(null, reason, null)
    }
    requireExactRoomFields(
        obj, "endpoint capability",
        setOf("available", "url", "transport_security")
    )
    val (url, security) = validateRoomLinkUrl(obj.reqString("url"))
    if (obj.reqString("transport_security") != security) {
        throw HostedRoomPeerError("endpoint transport_security does not match its URL")
    }
    return Triple(url, null, security)
}

/**
 * Asal `catalog_mapping(...)` — served profile ke liye canonical
 * catalog + digest. `link_modes` sirf "direct" rakhta hai (asal:
 * direct HTTPS/loopback hi implemented transport hai; pull/relay
 * kabhi advertise nahi hota). Approval "off" ho toh mana karta hai
 * (remote execution ke liye manual/smart anumati zaroori hai).
 * `endpoint` na do toh `localRoomLinkEndpoint(null)` lagta hai.
 */
fun catalogMapping(
    installationId: String,
    targetProfile: String,
    executionPolicy: JsonObject,
    endpoint: JsonObject? = null,
    persistentProcess: Boolean = true,
    text: Boolean = true,
    attachments: Boolean = false,
    protocolVersions: List<Int> = listOf(ROOM_PROTOCOL_VERSION),
    linkModes: List<String> = listOf("direct")
): JsonObject {
    val profile = roomIdentifier(targetProfile, "target_profile")
    val policy = RoomExecutionPolicy.fromJsonObject(executionPolicy)
    if (policy.targetProfile != profile) {
        throw HostedRoomPeerError(
            "execution_policy target_profile does not match the catalog target_profile"
        )
    }
    if (policy.approvalMode == "off") {
        throw HostedRoomPeerError("remote room execution requires manual or smart approvals")
    }
    val versions = protocolVersions.map {
        if (it < 1) throw HostedRoomPeerError("protocol_version must be a positive integer")
        it
    }.sorted().distinct()
    if (versions.isEmpty()) throw HostedRoomPeerError("protocol_versions must be a non-empty list")
    val directModes = linkModes.distinct().filter { it == "direct" }
    if (directModes.isEmpty()) throw HostedRoomPeerError("link_modes contains an unsupported mode")
    val value = buildJsonObject {
        put("installation_id", roomIdentifier(installationId, "installation_id"))
        put("protocol_versions", JsonArray(versions.map { JsonPrimitive(it) }))
        put("link_modes", JsonArray(directModes.map { JsonPrimitive(it) }))
        put("persistent_process", persistentProcess)
        put("text", text)
        put("attachments", attachments)
        put("execution_policy", policy.asJsonObject())
        put("endpoint", endpoint ?: localRoomLinkEndpoint(null))
    }
    val withDigest = buildJsonObject {
        for ((k, v) in value) put(k, v)
        put("catalog_digest", GatewayRoomCatalog.catalogDigestOf(value))
    }
    // Self-check — asal bhi `from_mapping` se verify karta hai.
    GatewayRoomCatalog.fromJsonObject(withDigest)
    return withDigest
}

/**
 * Asal `local_room_link_endpoint` — gateway ka advertised endpoint.
 * Config me `room_link_url` na ho toh available:false.
 */
fun localRoomLinkEndpoint(configuredUrl: String?): JsonObject {
    val raw = (configuredUrl ?: "").trim()
    if (raw.isEmpty()) {
        return buildJsonObject {
            put("available", false)
            put("reason", "not_configured")
        }
    }
    return try {
        val (url, security) = validateRoomLinkUrl(raw)
        buildJsonObject {
            put("available", true)
            put("url", url)
            put("transport_security", security)
        }
    } catch (e: HostedRoomPeerError) {
        buildJsonObject {
            put("available", false)
            put("reason", "invalid_configuration")
        }
    }
}

/**
 * Asal `validate_room_link_url` — https hamesha "tls"; http sirf
 * loopback (localhost / 127.x / ::1) par "loopback"; baaki sab par
 * galti. Query/fragment ya userinfo mana hai.
 */
fun validateRoomLinkUrl(value: String): Pair<String, String> {
    val raw = value.trim().removeSuffix("/")
    val parsed = try {
        java.net.URI(raw)
    } catch (e: Exception) {
        throw HostedRoomPeerError("target_url is invalid")
    }
    val host = (parsed.host ?: "").trimEnd('.').lowercase()
    if (host.isEmpty() || parsed.userInfo != null) {
        throw HostedRoomPeerError("target_url is invalid")
    }
    if (parsed.rawQuery != null || parsed.rawFragment != null) {
        throw HostedRoomPeerError("target_url must not include query or fragment")
    }
    val scheme = (parsed.scheme ?: "").lowercase()
    if (scheme == "https") return raw to "tls"
    if (scheme != "http") throw HostedRoomPeerError("target_url must use https")
    val loopback = host == "localhost" || host.endsWith(".localhost") ||
        try {
            java.net.InetAddress.getByName(host).isLoopbackAddress
        } catch (e: Exception) {
            false
        }
    if (loopback) return raw to "loopback"
    throw HostedRoomPeerError("target_url must use https outside the local machine")
}

// ---------------------------------------------------------------------------
// Room grants — issue / decode / verify (asal `hosted_room_peer`)
// ---------------------------------------------------------------------------

private val ROOM_GRANT_SCOPE = listOf(
    "grant_id", "room_id", "home_install_id", "authority_gateway_id",
    "authority_epoch", "member_id", "target_install_id", "target_profile"
)
private val ROOM_GRANT_FIELDS = setOf(
    "version", "grant_id", "room_id", "home_install_id",
    "authority_gateway_id", "authority_epoch", "member_id",
    "target_install_id", "target_profile", "execution_policy_digest",
    "permissions", "issued_at", "expires_at"
)
private val ROOM_GRANT_REFRESH_FIELDS = ROOM_GRANT_FIELDS + "status_expires_at"

/**
 * Asal `issue_room_grant` — ek room member ke liye scoped bearer
 * grant. Token roop: `base64url(canonical payload).base64url(HMAC)`.
 * Deviation (jaankaar): Python default `execution_policy_digest`
 * live config se nikalta hai — native caller hamesha local catalog
 * ka digest de (handler wahi karta hai).
 */
fun issueRoomGrant(
    secret: ByteArray,
    grantId: String,
    roomId: String,
    homeInstallId: String,
    authorityGatewayId: String,
    authorityEpoch: Int,
    memberId: String,
    targetInstallId: String,
    targetProfile: String,
    executionPolicyDigest: String,
    permissions: Collection<String> = listOf("approve", "dispatch", "status", "stop"),
    issuedAt: Double? = null,
    ttlSeconds: Double = 3600.0,
    statusTtlSeconds: Double? = null,
    statusExpiresAt: Double? = null
): String {
    if (secret.size < 32) throw HostedRoomGrantError("room grant secret must be at least 32 bytes")
    val now = nowSeconds(issuedAt)
    val boundedStatusExpiry = if (statusExpiresAt == null) {
        now + (statusTtlSeconds ?: ttlSeconds)
    } else {
        statusExpiresAt
    }
    if (!now.isFinite() || ttlSeconds <= 0 || ttlSeconds > MAX_DISPATCH_GRANT_TTL_SECONDS ||
        !boundedStatusExpiry.isFinite() ||
        boundedStatusExpiry < now + ttlSeconds ||
        boundedStatusExpiry > now + MAX_STATUS_GRANT_TTL_SECONDS
    ) {
        throw HostedRoomGrantError("room grant lifetime is invalid")
    }
    val allowed = permissions.toSortedSet()
    if (allowed.isEmpty() || !ROOM_GRANT_PERMISSIONS.containsAll(allowed)) {
        throw HostedRoomGrantError("room grant permissions are invalid")
    }
    val scope = mapOf(
        "grant_id" to roomIdentifier(grantId, "grant_id"),
        "room_id" to roomIdentifier(roomId, "room_id"),
        "home_install_id" to roomIdentifier(homeInstallId, "home_install_id"),
        "authority_gateway_id" to roomIdentifier(authorityGatewayId, "authority_gateway_id"),
        "authority_epoch" to authorityEpoch,
        "member_id" to roomIdentifier(memberId, "member_id"),
        "target_install_id" to roomIdentifier(targetInstallId, "target_install_id"),
        "target_profile" to roomIdentifier(targetProfile, "target_profile")
    )
    if (authorityEpoch < 1) throw HostedRoomPeerError("authority_epoch must be a positive integer")
    val digest = roomDigest(executionPolicyDigest, "execution_policy_digest")
    val payload = buildJsonObject {
        put("version", ROOM_PROTOCOL_VERSION)
        for ((k, v) in scope) {
            when (v) {
                is Int -> put(k, v)
                is String -> put(k, v)
            }
        }
        put("execution_policy_digest", digest)
        put("permissions", JsonArray(allowed.map { JsonPrimitive(it) }))
        put("issued_at", now)
        put("expires_at", now + ttlSeconds)
        put("status_expires_at", boundedStatusExpiry)
    }
    val encoded = canonicalJson(payload).toByteArray(Charsets.US_ASCII)
    val token = "${b64UrlEncode(encoded)}.${b64UrlEncode(hmacSha256(secret, encoded))}"
    if (token.toByteArray(Charsets.US_ASCII).size > MAX_ROOM_TOKEN_BYTES) {
        throw HostedRoomGrantError("room grant is too large")
    }
    return token
}

/**
 * Asal `decode_room_grant` — signature, lifetime aur operation
 * jaancho (revocation lookup nahi — woh store karta hai).
 * `permission` approve/status/stop ho toh status horizon lagta hai,
 * dispatch ho toh dispatch horizon.
 */
fun decodeRoomGrant(
    secret: ByteArray,
    token: String,
    permission: String,
    now: Double? = null
): JsonObject {
    if (token.toByteArray(Charsets.UTF_8).size > MAX_ROOM_TOKEN_BYTES) {
        throw HostedRoomGrantError("room grant is invalid")
    }
    val encodedToken = token.substringBefore(".", "")
    val signatureToken = token.substringAfter(".", "")
    if (signatureToken.isEmpty() || token.indexOf('.') < 0) {
        throw HostedRoomGrantError("room grant is invalid")
    }
    val encoded = b64UrlDecode(encodedToken)
    val supplied = b64UrlDecode(signatureToken)
    val expected = hmacSha256(secret, encoded)
    if (!MessageDigest.isEqual(expected, supplied)) {
        throw HostedRoomGrantError("room grant signature is invalid")
    }
    val payload = try {
        Json.parseToJsonElement(String(encoded, Charsets.US_ASCII)).jsonObject
    } catch (e: Exception) {
        throw HostedRoomGrantError("room grant payload is invalid")
    }
    if (payload.keys !in setOf(ROOM_GRANT_FIELDS, ROOM_GRANT_REFRESH_FIELDS)) {
        throw HostedRoomGrantError("room grant fields are invalid")
    }
    val checkedNow = nowSeconds(now)
    if (!checkedNow.isFinite()) throw HostedRoomGrantError("room grant clock is invalid")
    val issuedAt = payload["issued_at"]?.jsonPrimitive?.doubleOrNull
        ?: throw HostedRoomGrantError("room grant lifetime is invalid")
    val expiresAt = payload["expires_at"]?.jsonPrimitive?.doubleOrNull
        ?: throw HostedRoomGrantError("room grant lifetime is invalid")
    val statusExpiresAt = payload["status_expires_at"]?.jsonPrimitive?.doubleOrNull ?: expiresAt
    val lifetimes = listOf(issuedAt, expiresAt, statusExpiresAt)
    if (!lifetimes.all { it.isFinite() } || !(issuedAt < expiresAt && expiresAt <= statusExpiresAt)) {
        throw HostedRoomGrantError("room grant lifetime is invalid")
    }
    val operationExpiresAt =
        if (permission in setOf("approve", "status", "stop")) statusExpiresAt else expiresAt
    if (checkedNow < issuedAt - 30 || checkedNow >= operationExpiresAt) {
        throw HostedRoomGrantError("room grant is expired or not active")
    }
    val permissions = try { payload["permissions"]?.jsonArray } catch (e: Exception) { null }
        ?: throw HostedRoomGrantError("room grant does not allow this operation")
    if (permission !in permissions.mapNotNull { it.jsonPrimitive.contentOrNull }) {
        throw HostedRoomGrantError("room grant does not allow this operation")
    }
    return payload
}

/**
 * Asal `verify_room_grant` — grant ko exact recipient dispatch
 * coordinates se milao (version + scope + policy digest).
 */
fun verifyRoomGrant(
    secret: ByteArray,
    token: String,
    dispatch: HostedMemberDispatch,
    permission: String = "dispatch",
    now: Double? = null
): JsonObject {
    val payload = decodeRoomGrant(secret, token, permission, now)
    if (payload["version"]?.jsonPrimitive?.intOrNull != dispatch.protocolVersion) {
        throw HostedRoomGrantError("room grant protocol does not match dispatch")
    }
    val scopeMismatch =
        payload["room_id"]?.jsonPrimitive?.contentOrNull != dispatch.roomId ||
            payload["home_install_id"]?.jsonPrimitive?.contentOrNull != dispatch.homeInstallId ||
            payload["authority_gateway_id"]?.jsonPrimitive?.contentOrNull != dispatch.authorityGatewayId ||
            payload["authority_epoch"]?.jsonPrimitive?.intOrNull != dispatch.authorityEpoch ||
            payload["member_id"]?.jsonPrimitive?.contentOrNull != dispatch.memberId ||
            payload["target_install_id"]?.jsonPrimitive?.contentOrNull != dispatch.targetInstallId ||
            payload["target_profile"]?.jsonPrimitive?.contentOrNull != dispatch.targetProfile ||
            payload["execution_policy_digest"]?.jsonPrimitive?.contentOrNull != dispatch.executionPolicyDigest
    if (scopeMismatch) {
        throw HostedRoomGrantError("room grant scope does not match dispatch")
    }
    return payload
}

/**
 * Asal `room_grant_needs_dispatch_refresh` — sirf timing padh kar
 * batao refresh chahiye ya nahi (bharosa target karta hai, yaha nahi).
 */
fun roomGrantNeedsDispatchRefresh(
    token: String,
    now: Double? = null,
    leewaySeconds: Double = 5 * 60.0
): Boolean {
    return try {
        val encoded = token.substringBefore(".", "")
        val payload = Json.parseToJsonElement(
            String(b64UrlDecode(encoded), Charsets.US_ASCII)
        ).jsonObject
        val expiresAt = payload["expires_at"]?.jsonPrimitive?.doubleOrNull
            ?: return true
        nowSeconds(now) + maxOf(0.0, leewaySeconds) >= expiresAt
    } catch (e: Exception) {
        true
    }
}

// ---------------------------------------------------------------------------
// Grant secret + install identity (asal `hosted_room_peer` + `install_identity`)
// ---------------------------------------------------------------------------

private const val ROOM_GRANT_SECRET_FILE = ".room-link-grant-secret"
private const val INSTALL_ID_FILE = "install_id"

/**
 * Asal `gateway_room_grant_secret` — install root me 32 random bytes
 * wali file; na ho toh mint karo (mode 600 ke barabar — Android
 * files dir waise bhi app-private hai). Secret par HMAC domain
 * `hermes-hosted-room-installation-grant-v1` lagta hai. API key
 * kabhi signing authority nahi banti.
 */
fun loadOrMintRoomGrantSecret(dir: File): ByteArray {
    dir.mkdirs()
    val path = File(dir, ROOM_GRANT_SECRET_FILE)
    val existing = runCatching { path.readBytes() }.getOrNull()
    if (existing != null) {
        if (existing.size != 32) throw HostedRoomGrantError("gateway RoomLink secret is invalid")
        return hmacSha256(
            existing,
            "hermes-hosted-room-installation-grant-v1".toByteArray(Charsets.UTF_8)
        )
    }
    val material = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val temp = File(dir, ".$ROOM_GRANT_SECRET_FILE.${ProcessHandle.current().pid()}.${UUID.randomUUID().toString().replace("-", "").take(16)}")
    try {
        temp.writeBytes(material)
        if (!temp.renameTo(path)) {
            // Race — doosre process ne pehle bana li.
            temp.delete()
            return loadOrMintRoomGrantSecret(dir)
        }
    } catch (e: Exception) {
        temp.delete()
        throw e
    }
    return hmacSha256(
        material,
        "hermes-hosted-room-installation-grant-v1".toByteArray(Charsets.UTF_8)
    )
}

/**
 * Asal `derive_room_grant_secret` — API key se domain-separated
 * grant secret (sirf contract test / fallback ke liye; production
 * me file wala secret chalta hai). Key 8 chars se chhoti ho toh mana.
 */
fun deriveRoomGrantSecret(apiKey: String): ByteArray {
    if (apiKey.length < 8) throw HostedRoomGrantError("room grants require a strong gateway API key")
    return hmacSha256(
        apiKey.toByteArray(Charsets.UTF_8),
        "hermes-hosted-room-grant-v1".toByteArray(Charsets.UTF_8)
    )
}

/**
 * Asal `install_identity.get_install_id` — install root me 32-hex
 * wali `install_id` file; na ho ya kharab ho toh mint karo.
 */
fun loadOrMintInstallId(dir: File): String {
    dir.mkdirs()
    val path = File(dir, INSTALL_ID_FILE)
    val existing = runCatching { path.readText(Charsets.UTF_8).trim().lowercase() }.getOrNull()
    if (existing != null) {
        if (INSTALL_ID_RE.matches(existing)) return existing
        // Kharab file — dobara mint karo (asal `_read_existing`).
    }
    val fresh = UUID.randomUUID().toString().replace("-", "")
    val temp = File(dir, ".$INSTALL_ID_FILE.${ProcessHandle.current().pid()}.${UUID.randomUUID().toString().replace("-", "").take(8)}")
    try {
        temp.writeText(fresh, Charsets.UTF_8)
        if (!temp.renameTo(path)) {
            temp.delete()
            return loadOrMintInstallId(dir)
        }
    } catch (e: Exception) {
        temp.delete()
        throw e
    }
    return fresh
}

/** Asal `local_authority_gateway_id` — `install:<install_id>` (actor id). */
fun localAuthorityGatewayId(installId: String): String {
    val actor = "install:$installId"
    roomIdentifier(actor, "authority_gateway_id", maxChars = 128, pattern = ROOM_ACTOR_RE)
    return actor
}

/**
 * Asal `_ensure_hosted_member_session` ka session id — hidden group
 * session ka canonical naam: `room_<sha256(seed)[:32]>`, seed =
 * `home_install_id\0room_id\0member_id\0target_profile`.
 */
fun hostedMemberSessionId(dispatch: HostedMemberDispatch): String {
    val seed = "${dispatch.homeInstallId}\u0000${dispatch.roomId}\u0000" +
        "${dispatch.memberId}\u0000${dispatch.targetProfile}"
    return "room_" + sha256Hex(seed.toByteArray(Charsets.UTF_8)).take(32)
}
