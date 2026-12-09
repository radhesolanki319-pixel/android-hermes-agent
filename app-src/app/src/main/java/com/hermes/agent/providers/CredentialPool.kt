package com.hermes.agent.providers

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Credential pool — §1 parity (`agent/credential_pool.py` +
 * `credential_pool_model_cooldowns.py` ka Android roop).
 *
 * Ek provider ke paas kai keys ho sakti hain (asal Hermes ki tarah):
 *
 * - **Chunav (selection)** — uplabdh keys me se strategy ke hisaab se
 *   ek: `fill_first` (default — pehli uplabdh), `round_robin` (har
 *   chunav ke baad agli), `least_used` (sabse kam istemal wali),
 *   `random`. Har chunav par request ginati badhti hai (asal pool bhi
 *   har chunav ginta hai — `least_used` usi par chalta hai).
 * - **Rotation** — koi key auth/rate-limit/billing par fail ho toh use
 *   exhausted nishan karke agli uplabdh key di jati hai
 *   (`markExhaustedAndRotate`). Jo key abhi fail hui wahi wapas mil
 *   jaye toh rotation nahi maana jata (asal no-recovery rakshak) —
 *   null lautta hai taaki asal galti saamne aaye.
 * - **Cooldown** — exhausted key kuch samay ke liye rotation se bahar:
 *   provider ka `reset_at` ho toh wahi; warna 401 → 5 minute,
 *   429 → 1 ghanta, baaki → 1 ghanta (asal TTL niyam hu-ba-hu).
 *   Samay poora hone par key khud OK ho jati hai.
 * - **DEAD** — terminal auth wajah (token_revoked, invalid_grant
 *   aadi — sirf 401 ke saath) wali key hamesha ke liye bahar; sirf
 *   user ke dobara key dalne se wapas aayegi.
 * - **Model cooldown** — kisi khaas model ke liye key ko bench karna
 *   (baaki models ke liye key chalti rehti hai) — mixin wala hissa.
 *
 * ⭐ **Ek-key suraksha guarantee (app ki pakki baat)**: provider ke
 * paas ghumane layak sirf EK hi key ho (baaki sab DEAD) toh woh key
 * cooldown me bhi hamesha uplabdh rehti hai — akele key wale setup ka
 * vyavhaar bilkul pehle jaisa rehta hai (asal pool waha 60s ka chhota
 * cooldown lagata hai; yaha woh chhoot sirf haal likhne tak hai,
 * chunav kabhi nahi rukta). DEAD is guarantee se bahar hai — asal
 * pool me bhi DEAD kabhi wapas nahi aata. (Dhyaan: app ki wiring
 * terminal wajah kabhi bhejti hi nahi — neeche dekho — isliye asal
 * istemal me DEAD lagta hi nahi.)
 *
 * Haal (status/cooldown/ginati) saaf SharedPreferences me rehta hai —
 * usme key ki VALUE kabhi nahi hoti, sirf key ka SHA-256 fingerprint
 * (pehle 16 hex akshar; asal pool bhi `secret_fingerprint` rakhta
 * hai). Isse app band karke kholne par bhi cooldown bana rehta hai,
 * aur kisi slot ki key badal jaye toh purana cooldown nayi key par
 * nahi chipakta (fingerprint badal gaya).
 *
 * Keys khud `ProviderKeyStore` me rehti hain (Keystore-encrypted) —
 * primary slot + pool slots. Yaha koi key value save nahi hoti,
 * koi key banayi/reset nahi hoti.
 */
class CredentialPool(
    private val keyStore: ProviderKeyStore,
    context: Context,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /** Haal wali prefs file — profile-wise naam (§4); default par purani hi file. */
    private val prefsName: String = PREFS_NAME
) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    }

    /** Chunav ki strategy — asal default `fill_first` hi hai. */
    @Volatile
    var strategy: PoolStrategy = PoolStrategy.FILL_FIRST

    /** Provider ke paas kul kitni alag keys hain (primary + pool). */
    fun poolSize(providerId: String): Int {
        val id = normalizeId(providerId)
        if (id.isEmpty()) return 0
        return keyStore.getAllApiKeys(id).size
    }

    /**
     * Agli uplabdh key chuno (strategy ke hisaab se). Koi key hi na ho
     * ya sab cooldown/DEAD me hon toh null. Beet chuka cooldown chunav
     * ke samay khud saaf ho jata hai (asal `clear_expired` vyavhaar).
     * Chunav ginati me likha jata hai.
     */
    @Synchronized
    fun selectKey(providerId: String, model: String? = null): String? {
        val id = normalizeId(providerId)
        if (id.isEmpty()) return null
        val keys = keyStore.getAllApiKeys(id)
        if (keys.isEmpty()) return null
        val now = clockMs()
        val entries = keys.map { Entry(it, loadState(id, it)) }
        val sole = isSoleCredential(entries)
        // Beetey cooldown/model-cooldown saaf karke save karo.
        for (entry in entries) {
            var changed = clearExpired(entry, now, sole)
            if (pruneModelCooldowns(entry, now)) changed = true
            if (changed) saveState(id, entry.key, entry.state)
        }
        val available = entries.filter { isAvailable(it, now, model, sole) }
        if (available.isEmpty()) return null
        val chosen = when (strategy) {
            PoolStrategy.FILL_FIRST -> available.first()
            PoolStrategy.ROUND_ROBIN -> roundRobinPick(id, entries, available)
            PoolStrategy.LEAST_USED ->
                if (available.size > 1) {
                    available.minByOrNull { it.state.requestCount } ?: available.first()
                } else {
                    available.first()
                }
            PoolStrategy.RANDOM -> available[Random.nextInt(available.size)]
        }
        saveState(
            id, chosen.key,
            chosen.state.copy(requestCount = chosen.state.requestCount + 1)
        )
        if (strategy == PoolStrategy.ROUND_ROBIN) {
            prefs.edit().putString(rrKey(id), fingerprint(chosen.key)).apply()
        }
        return chosen.key
    }

    /**
     * Fail hui key ko exhausted (ya terminal wajah par DEAD) nishan
     * karo aur agli uplabdh key do. Rotation na ho paye (koi dusri key
     * uplabdh nahi, ya chunav ne wahi fail wali key di) toh null —
     * caller asal galti hi aage badhaye.
     *
     * `failedKey` na mile toh maujooda chunav (pehli uplabdh entry)
     * fail maani jati hai — asal pool ka wahi fallback hai.
     * `resetAtMs` provider ke diye reset samay (epoch ms) ke liye hai;
     * na ho toh TTL niyam lagta hai.
     */
    @Synchronized
    fun markExhaustedAndRotate(
        providerId: String,
        failedKey: String?,
        statusCode: Int?,
        resetAtMs: Long? = null,
        errorReason: String? = null,
        failureReason: String? = null,
        model: String? = null
    ): String? {
        val id = normalizeId(providerId)
        if (id.isEmpty()) return null
        val keys = keyStore.getAllApiKeys(id)
        if (keys.isEmpty()) return null
        val now = clockMs()
        val entries = keys.map { Entry(it, loadState(id, it)) }
        var failed = entries.firstOrNull { it.key == failedKey }
        if (failed == null) {
            val sole = isSoleCredential(entries)
            failed = entries.firstOrNull { isAvailable(it, now, model, sole) }
                ?: entries.first()
        }
        val terminal = isTerminalAuthFailure(statusCode, errorReason)
        val billing = statusCode == 402 || failureReason == FAILURE_BILLING
        saveState(
            id, failed.key,
            failed.state.copy(
                status = if (terminal) PoolKeyStatus.DEAD else PoolKeyStatus.EXHAUSTED,
                exhaustedAtMs = now,
                lastErrorCode = statusCode,
                resetAtMs = resetAtMs,
                billing = billing,
                failureReason = failureReason
            )
        )
        val next = selectKey(id, model)
        // No-recovery rakshak (asal #97315): chunav ne wahi fail wali
        // key di toh rotation jhootha hai — null, galti saamne aaye.
        if (next == null || next == failed.key) return null
        return next
    }

    /**
     * Ek model ke liye key ko bench karo (baaki models ke liye key
     * uplabdh rehti hai) — mixin wala model-cooldown. Samay provider ke
     * `resetAtMs` se, warna 429 wali TTL neeti se.
     */
    @Synchronized
    fun coolDownModel(
        providerId: String,
        apiKey: String?,
        model: String,
        resetAtMs: Long? = null
    ) {
        val id = normalizeId(providerId)
        if (id.isEmpty() || apiKey.isNullOrBlank() || model.isBlank()) return
        val state = loadState(id, apiKey)
        val until = resetAtMs ?: (clockMs() + TTL_429_MS)
        val updated = state.modelCooldowns.toMutableMap()
        updated[model] = until
        saveState(id, apiKey, state.copy(modelCooldowns = updated))
    }

    /**
     * Jo key chal gayi uska error-haal saaf karo (asal pool ke
     * refresh/reclaim raaston wala `_MARK_OK` vyavhaar). `model` diya
     * ho toh sirf usi model ka cooldown uthta hai; status hamesha
     * saaf hota hai.
     */
    @Synchronized
    fun markSuccess(providerId: String, apiKey: String?, model: String? = null) {
        val id = normalizeId(providerId)
        if (id.isEmpty() || apiKey.isNullOrBlank()) return
        val state = loadState(id, apiKey)
        if (state.status == PoolKeyStatus.OK && state.modelCooldowns.isEmpty()) return
        val cooldowns = if (model != null) {
            state.modelCooldowns - model
        } else {
            state.modelCooldowns
        }
        saveState(
            id, apiKey,
            PoolEntryState(
                requestCount = state.requestCount,
                modelCooldowns = cooldowns
            )
        )
    }

    /** Koi key abhi uplabdh hai? (Ginati nahi badhti, haal nahi badalta.) */
    @Synchronized
    fun hasAvailable(providerId: String, model: String? = null): Boolean {
        val id = normalizeId(providerId)
        if (id.isEmpty()) return false
        val keys = keyStore.getAllApiKeys(id)
        if (keys.isEmpty()) return false
        val now = clockMs()
        val entries = keys.map { Entry(it, loadState(id, it)) }
        val sole = isSoleCredential(entries)
        return entries.any { isAvailable(it, now, model, sole) }
    }

    /**
     * Sab keys cooldown me hon toh sabse pehle kab koi key uplabdh
     * hogi (epoch ms). Abhi koi uplabdh ho ya sab DEAD hon toh null.
     */
    @Synchronized
    fun nextAvailableAtMs(providerId: String, model: String? = null): Long? {
        val id = normalizeId(providerId)
        if (id.isEmpty()) return null
        val keys = keyStore.getAllApiKeys(id)
        if (keys.isEmpty()) return null
        val now = clockMs()
        val entries = keys.map { Entry(it, loadState(id, it)) }
        val sole = isSoleCredential(entries)
        var best: Long? = null
        for (entry in entries) {
            if (isAvailable(entry, now, model, sole)) return null
            if (entry.state.status == PoolKeyStatus.DEAD) continue
            val untils = ArrayList<Long>(2)
            exhaustedUntilMs(entry.state, sole)?.let { untils.add(it) }
            if (model != null) {
                entry.state.modelCooldowns[model]?.let { untils.add(it) }
            }
            // Key tab uplabdh hogi jab uske saare bandh khul jayein —
            // isliye is key ka samay sabse bada wala hai.
            val keyUntil = untils.maxOrNull() ?: continue
            if (best == null || keyUntil < best) best = keyUntil
        }
        return best
    }

    // ---------------------------------------------------------------
    // Andar ka hisaab
    // ---------------------------------------------------------------

    private class Entry(val key: String, var state: PoolEntryState)

    /** Ghumane layak (non-DEAD) entries ek ya usse kam — asal niyam. */
    private fun isSoleCredential(entries: List<Entry>): Boolean =
        entries.count { it.state.status != PoolKeyStatus.DEAD } <= 1

    private fun isAvailable(
        entry: Entry,
        now: Long,
        model: String?,
        sole: Boolean
    ): Boolean {
        if (entry.state.status == PoolKeyStatus.DEAD) return false
        // Ek hi jeevit key ho toh woh hamesha uplabdh — ghumane ko
        // kuch hai hi nahi (upar wali suraksha guarantee).
        if (sole) return true
        if (entry.state.status == PoolKeyStatus.EXHAUSTED) {
            val until = exhaustedUntilMs(entry.state, sole)
            if (until != null && now < until) return false
        }
        if (model != null) {
            val mcUntil = entry.state.modelCooldowns[model]
            if (mcUntil != null && now < mcUntil) return false
        }
        return true
    }

    /** Cooldown beet gaya ho toh haal OK karke batao (asal `clear_expired`). */
    private fun clearExpired(entry: Entry, now: Long, sole: Boolean): Boolean {
        if (entry.state.status != PoolKeyStatus.EXHAUSTED) return false
        val until = exhaustedUntilMs(entry.state, sole) ?: return false
        if (now < until) return false
        entry.state = entry.state.copy(
            status = PoolKeyStatus.OK,
            exhaustedAtMs = 0L,
            lastErrorCode = null,
            resetAtMs = null,
            billing = false,
            failureReason = null
        )
        return true
    }

    /** Beetey model-cooldown hatao; kuch hata ho toh true. */
    private fun pruneModelCooldowns(entry: Entry, now: Long): Boolean {
        if (entry.state.modelCooldowns.isEmpty()) return false
        val kept = entry.state.modelCooldowns.filterValues { it > now }
        if (kept.size == entry.state.modelCooldowns.size) return false
        entry.state = entry.state.copy(modelCooldowns = kept)
        return true
    }

    private fun roundRobinPick(
        providerId: String,
        entries: List<Entry>,
        available: List<Entry>
    ): Entry {
        val lastFp = prefs.getString(rrKey(providerId), null)
        if (lastFp != null) {
            val lastIdx = entries.indexOfFirst { fingerprint(it.key) == lastFp }
            if (lastIdx >= 0) {
                // Pichli key ke baad wali pehli uplabdh (ghoom kar).
                val ordered = entries.indices.map { entries[(lastIdx + 1 + it) % entries.size] }
                for (candidate in ordered) {
                    if (available.contains(candidate)) return candidate
                }
            }
        }
        return available.first()
    }

    /** Exhausted key kab wapas uplabdh hogi — asal `_exhausted_until`. */
    private fun exhaustedUntilMs(state: PoolEntryState, soleCredential: Boolean): Long? {
        if (state.status != PoolKeyStatus.EXHAUSTED) return null
        state.resetAtMs?.let { return it }
        if (state.exhaustedAtMs > 0L) {
            return state.exhaustedAtMs + exhaustedTtlMs(
                state.lastErrorCode,
                soleCredential = soleCredential,
                billing = state.billing,
                failureReason = state.failureReason
            )
        }
        return null
    }

    companion object {
        /** Default profile ki prefs file — profile-wise naam [com.hermes.agent.profiles.ProfileRegistry] deta hai (§4). */
        const val PREFS_NAME = "hermes_credential_pool_state"

        // Asal TTL niyam (ms me): 401 → 5 min; 429 → 1 ghanta; baaki
        // → 1 ghanta; akeli key par transient bandh 60s par rukta hai.
        const val TTL_401_MS = 5L * 60L * 1000L
        const val TTL_429_MS = 60L * 60L * 1000L
        const val TTL_DEFAULT_MS = 60L * 60L * 1000L
        const val TTL_SOLE_CREDENTIAL_MS = 60L * 1000L

        /** Classifier ka billing faisla (asal `FAILURE_REASON_BILLING`). */
        const val FAILURE_BILLING = "billing"

        /** Ambiguous billing — chhota cooldown (asal #82154). */
        const val FAILURE_BILLING_UNVERIFIED = "billing_unverified"

        /** Bina HTTP status wala terminal wajah (asal pool ka khaas). */
        const val REASON_CREDENTIAL_PERSIST_FAILED = "credential_persist_failed"

        /** Terminal OAuth wajah — in par key DEAD hoti hai (sirf 401 ke saath). */
        val TERMINAL_AUTH_REASONS = setOf(
            "token_invalidated",
            "token_revoked",
            "invalid_token",
            "invalid_grant",
            "unauthorized_client",
            "refresh_token_reused"
        )

        /** Asal `_exhausted_ttl` — status/faisle ke hisaab se cooldown. */
        fun exhaustedTtlMs(
            errorCode: Int?,
            soleCredential: Boolean = false,
            billing: Boolean = false,
            failureReason: String? = null
        ): Long {
            if (errorCode == 401) return TTL_401_MS
            val base = if (errorCode == 429) TTL_429_MS else TTL_DEFAULT_MS
            if (failureReason == FAILURE_BILLING_UNVERIFIED && errorCode != 402) {
                return minOf(base, TTL_SOLE_CREDENTIAL_MS)
            }
            val isBilling = billing || errorCode == 402
            if (soleCredential && !isBilling) {
                return minOf(base, TTL_SOLE_CREDENTIAL_MS)
            }
            return base
        }

        /** Asal `_is_terminal_auth_failure` — DEAD kab banta hai. */
        fun isTerminalAuthFailure(statusCode: Int?, errorReason: String?): Boolean {
            val reason = errorReason?.trim()?.lowercase() ?: ""
            if (reason == REASON_CREDENTIAL_PERSIST_FAILED) return true
            return statusCode == 401 && reason in TERMINAL_AUTH_REASONS
        }
    }

    // ---------------------------------------------------------------
    // Haal ka rakh-rakhav (koi key value kabhi nahi)
    // ---------------------------------------------------------------

    private fun normalizeId(providerId: String): String = providerId.trim().lowercase()

    private fun stateKey(providerId: String, apiKey: String) =
        "st_${providerId}_${fingerprint(apiKey)}"

    private fun rrKey(providerId: String) = "rr_$providerId"

    /** Key ka fingerprint — asal pool ke `secret_fingerprint` jaisa. */
    private fun fingerprint(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v shr 4]).append(HEX[v and 0x0F])
        }
        return sb.substring(0, 16)
    }

    private fun loadState(providerId: String, apiKey: String): PoolEntryState {
        val raw = prefs.getString(stateKey(providerId, apiKey), null) ?: return PoolEntryState()
        return try {
            parseState(raw)
        } catch (e: Exception) {
            PoolEntryState() // Kharab haal — saaf shuruaat, key par asar nahi.
        }
    }

    private fun saveState(providerId: String, apiKey: String, state: PoolEntryState) {
        prefs.edit()
            .putString(stateKey(providerId, apiKey), formatState(state))
            .apply()
    }

    /**
     * Haal ka taar-roop: `v1;status;exhaustedAtMs;errorCode;resetAtMs;
     * billing;failureReason;requestCount;model=untilMs,...`
     * Khaali hisse khaali rehte hain; model naam me `;` `,` `=` ho toh
     * `_` ho jata hai (model id me yeh akshar aate hi nahi).
     */
    private fun formatState(state: PoolEntryState): String {
        val mc = state.modelCooldowns.entries
            .sortedBy { it.key }
            .joinToString(",") { (model, until) -> "${sanitizeModel(model)}=$until" }
        return listOf(
            "v1",
            state.status.name,
            state.exhaustedAtMs.toString(),
            state.lastErrorCode?.toString() ?: "",
            state.resetAtMs?.toString() ?: "",
            if (state.billing) "1" else "0",
            state.failureReason ?: "",
            state.requestCount.toString(),
            mc
        ).joinToString(";")
    }

    private fun parseState(raw: String): PoolEntryState {
        val parts = raw.split(";")
        if (parts.size < 8 || parts[0] != "v1") return PoolEntryState()
        val status = try {
            PoolKeyStatus.valueOf(parts[1])
        } catch (e: Exception) {
            PoolKeyStatus.OK
        }
        val cooldowns = LinkedHashMap<String, Long>()
        if (parts.size > 8 && parts[8].isNotBlank()) {
            for (pair in parts[8].split(",")) {
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2) {
                    kv[1].toLongOrNull()?.let { cooldowns[kv[0]] = it }
                }
            }
        }
        return PoolEntryState(
            status = status,
            exhaustedAtMs = parts[2].toLongOrNull() ?: 0L,
            lastErrorCode = parts[3].toIntOrNull(),
            resetAtMs = parts[4].toLongOrNull(),
            billing = parts[5] == "1",
            failureReason = parts[6].takeIf { it.isNotBlank() },
            requestCount = parts[7].toLongOrNull() ?: 0L,
            modelCooldowns = cooldowns
        )
    }

    private fun sanitizeModel(model: String): String =
        model.replace(';', '_').replace(',', '_').replace('=', '_')

    private val HEX = "0123456789abcdef".toCharArray()
}

/** Pool ki chunav strategy — asal `STRATEGY_*` naam hu-ba-hu. */
enum class PoolStrategy {
    FILL_FIRST,
    ROUND_ROBIN,
    LEAST_USED,
    RANDOM
}

/** Ek pool key ka haal — asal `STATUS_*` naam hu-ba-hu. */
enum class PoolKeyStatus {
    OK,
    EXHAUSTED,
    DEAD
}

/**
 * Ek key ka rakha hua haal. Key ki value isme KABHI nahi hoti —
 * pehchan fingerprint se hoti hai (upar dekho).
 */
data class PoolEntryState(
    val status: PoolKeyStatus = PoolKeyStatus.OK,
    /** Exhausted hone ka samay (epoch ms); OK par 0. */
    val exhaustedAtMs: Long = 0L,
    /** Aakhri galti ka HTTP status (401/429/402...); na ho toh null. */
    val lastErrorCode: Int? = null,
    /** Provider ka diya reset samay (epoch ms) — ho toh TTL se upar. */
    val resetAtMs: Long? = null,
    /** Aakhri fail billing tha (402 / classifier) — cooldown lamba rehta hai. */
    val billing: Boolean = false,
    /** Classifier ka faisla ("billing" / "billing_unverified") — rakha rehta hai. */
    val failureReason: String? = null,
    /** Chunav ginati — `least_used` strategy isi par chalti hai. */
    val requestCount: Long = 0L,
    /** Model-ke-hisaab cooldown: model id → uplabdh hone ka samay (epoch ms). */
    val modelCooldowns: Map<String, Long> = emptyMap()
)
