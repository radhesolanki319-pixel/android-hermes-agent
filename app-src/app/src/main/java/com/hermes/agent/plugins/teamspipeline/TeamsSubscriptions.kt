package com.hermes.agent.plugins.teamspipeline

import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// Graph subscription helpers — asal `plugins/teams_pipeline/subscriptions.py`
// ka Android roop. Renewal ki ghadi: jo subscription renew window ke andar
// hai, use Graph par PATCH karke aage badhaya jata hai; jo Graph par nahi
// milta use "missing_remote" nishan lagta hai — delete kabhi nahi hota.

/** Second-precision UTC ISO timestamp `Z` ke saath (Graph ka expirationDateTime format). */
fun teamsUtcTimestamp(hoursFromNow: Int = 0, base: Instant? = null): String {
    val shifted = (base ?: Instant.now()).plus(hoursFromNow.toLong(), ChronoUnit.HOURS)
    return teamsSerializeDateTime(shifted.truncatedTo(ChronoUnit.SECONDS)) ?: ""
}

/** Ek Graph subscription payload ko normalize karke store me sync karta hai. */
suspend fun syncGraphSubscriptionRecord(
    store: TeamsPipelineStore,
    subscriptionPayload: JsonObject,
    status: String? = null,
    renewed: Boolean = false,
): JsonObject {
    val normalized = GraphSubscription.fromJson(subscriptionPayload).toJson()
    val out = LinkedHashMap<String, JsonElement>()
    out.putAll(normalized)
    val effectiveStatus = status ?: run {
        val expiration = teamsParseDateTime(normalized["expiration_datetime"])
        if (expiration != null && !expiration.isAfter(Instant.now())) "expired" else "active"
    }
    out["status"] = JsonPrimitive(effectiveStatus)
    if (renewed) out["latest_renewal_at"] = JsonPrimitive(teamsUtcTimestamp())
    val subscriptionId = (normalized["subscription_id"] as? JsonPrimitive)?.contentOrNull ?: ""
    return store.upsertSubscription(subscriptionId, JsonObject(out))
}

/**
 * Asal `expected_client_state`: diya gaya raw pehle, warna configured value
 * (asal me MSGRAPH_WEBHOOK_CLIENT_STATE env; Android par settings se aata hai).
 */
fun expectedTeamsClientState(raw: String? = null, configured: String? = null): String? {
    val effective = if (raw != null) raw else configured ?: ""
    return effective.trim().ifEmpty { null }
}

/** Subscription hamari hai agar store use jaanta ho ya clientState match kare. */
suspend fun isManagedTeamsSubscription(
    store: TeamsPipelineStore,
    subscriptionPayload: JsonObject,
    expectedClientStateValue: String?,
): Boolean {
    val subscriptionId = (
        (subscriptionPayload["subscription_id"] as? JsonPrimitive)?.contentOrNull
            ?: (subscriptionPayload["id"] as? JsonPrimitive)?.contentOrNull
            ?: ""
        ).trim()
    if (subscriptionId.isNotEmpty() && store.getSubscription(subscriptionId) != null) {
        return true
    }
    val candidateState = (
        (subscriptionPayload["client_state"] as? JsonPrimitive)?.contentOrNull
            ?: (subscriptionPayload["clientState"] as? JsonPrimitive)?.contentOrNull
            ?: ""
        ).trim()
    return !expectedClientStateValue.isNullOrEmpty() && candidateState == expectedClientStateValue
}

/**
 * Asal `maintain_graph_subscriptions`: remote subscriptions sync karo,
 * jin ki miyad renew window ke andar hai unhe badhao (dry_run par sirf
 * report), aur jo local hain par remote nahi — unpar missing_remote nishan.
 */
suspend fun maintainGraphSubscriptions(
    client: MicrosoftGraphClient,
    store: TeamsPipelineStore,
    renewWithinHours: Int = 24,
    extendHours: Int = 24,
    dryRun: Boolean = false,
    clientState: String? = null,
    configuredClientState: String? = null,
): JsonObject {
    val thresholdHours = maxOf(1, renewWithinHours)
    val extend = maxOf(1, extendHours)
    val managedClientState = expectedTeamsClientState(clientState, configuredClientState)
    val now = Instant.now()
    val remoteSubscriptions = client.collectPaginated("/subscriptions")
    val remoteIds = mutableSetOf<String>()
    var synced = 0
    val renewed = mutableListOf<JsonObject>()
    val candidates = mutableListOf<JsonObject>()
    val skipped = mutableListOf<JsonObject>()

    fun skip(subscriptionId: String, reason: String, extra: Map<String, JsonElement> = emptyMap()) {
        val entry = LinkedHashMap<String, JsonElement>()
        entry["subscription_id"] = JsonPrimitive(subscriptionId)
        entry["reason"] = JsonPrimitive(reason)
        entry.putAll(extra)
        skipped.add(JsonObject(entry))
    }

    for (rawElement in remoteSubscriptions) {
        val raw = rawElement as? JsonObject ?: continue
        val subscriptionId = ((raw["id"] as? JsonPrimitive)?.contentOrNull ?: "").trim()
        if (subscriptionId.isEmpty()) continue
        if (!isManagedTeamsSubscription(store, raw, managedClientState)) {
            skip(subscriptionId, "not_managed_by_teams_pipeline")
            continue
        }
        remoteIds.add(subscriptionId)
        try {
            syncGraphSubscriptionRecord(store, raw)
            synced += 1
        } catch (exc: Exception) {
            skip(subscriptionId, "failed_to_sync_local_store: ${exc.message}")
            continue
        }
        val expiration = teamsParseDateTime(raw["expirationDateTime"])
        if (expiration == null) {
            skip(subscriptionId, "missing_expiration")
            continue
        }
        val secondsUntilExpiry = expiration.epochSecond - now.epochSecond
        if (secondsUntilExpiry < 0) {
            store.upsertSubscription(
                subscriptionId,
                buildJsonObject {
                    put("status", "expired")
                    put("expiration_datetime", teamsSerializeDateTime(expiration) ?: "")
                },
            )
            skip(
                subscriptionId, "already_expired",
                mapOf("expiration_datetime" to JsonPrimitive(teamsSerializeDateTime(expiration) ?: "")),
            )
            continue
        }
        if (secondsUntilExpiry > thresholdHours * 3600L) {
            skip(
                subscriptionId, "not_due",
                mapOf("expires_in_seconds" to JsonPrimitive(secondsUntilExpiry)),
            )
            continue
        }
        val newExpiration = teamsUtcTimestamp(
            extend,
            base = if (now.isAfter(expiration)) now else expiration,
        )
        val candidate = LinkedHashMap<String, JsonElement>()
        candidate["subscription_id"] = JsonPrimitive(subscriptionId)
        candidate["resource"] = raw["resource"] ?: JsonNull
        candidate["current_expiration"] = JsonPrimitive(teamsSerializeDateTime(expiration) ?: "")
        candidate["new_expiration"] = JsonPrimitive(newExpiration)
        candidates.add(JsonObject(candidate))
        if (dryRun) continue
        val patched = client.patchJson(
            "/subscriptions/$subscriptionId",
            jsonBody = buildJsonObject { put("expirationDateTime", newExpiration) },
        )
        val merged = LinkedHashMap<String, JsonElement>()
        merged.putAll(raw)
        if (patched is JsonObject) merged.putAll(patched)
        merged["id"] = JsonPrimitive(subscriptionId)
        merged["expirationDateTime"] = JsonPrimitive(newExpiration)
        syncGraphSubscriptionRecord(store, JsonObject(merged), status = "active", renewed = true)
        val renewedEntry = LinkedHashMap<String, JsonElement>()
        renewedEntry.putAll(candidate)
        renewedEntry["result"] = patched
        renewed.add(JsonObject(renewedEntry))
    }

    // Locally-known subscriptions jo Graph ab nahi batata: nishan lagao, delete nahi.
    for ((subscriptionId, _) in store.listSubscriptions()) {
        if (subscriptionId !in remoteIds) {
            store.upsertSubscription(
                subscriptionId,
                buildJsonObject {
                    put("status", "missing_remote")
                    put("last_seen_missing_remote_at", teamsUtcTimestamp())
                },
            )
        }
    }

    return buildJsonObject {
        put("success", true)
        put("dry_run", dryRun)
        put("store_path", store.file.path)
        put("remote_subscription_count", remoteSubscriptions.size)
        put("synced_subscription_count", synced)
        put("candidate_count", candidates.size)
        put("renewed_count", renewed.size)
        put("threshold_hours", thresholdHours)
        put("extend_hours", extend)
        put("candidates", JsonArray(candidates))
        put("renewed", JsonArray(renewed))
        put("skipped", JsonArray(skipped))
    }
}
