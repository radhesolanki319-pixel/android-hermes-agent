package com.hermes.agent.messaging

import com.hermes.agent.plugins.platforms.whatsapp.expandWhatsappAliases
import com.hermes.agent.plugins.platforms.whatsapp.normalizeWhatsappIdentifier
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// DM pairing store — asal `gateway/pairing.py` ka `PairingStore` ka
// Android roop (CLI `hermes_cli/pairing.py` usi store par chalta hai).
//
// Anjaan user ko ek baar ka pairing code DM kiya jata hai; owner
// code ya request-id se approve karta hai, tabhi user bot use kar
// sakta hai. Static user-ID allowlist ki jagah yahi flow hai.
//
// Security (asal OWASP + NIST SP 800-63-4 wale niyam, wahi numbers):
// 8-char code, 32-char uljhan-mukt alphabet (`secrets` jaisa
// SecureRandom), 1 ghante ki expiry, per platform max 3 pending,
// ek user 10 minute me 1 request, 5 galat approval par 1 ghante ka
// lockout, code kabhi log nahi hota aur kabhi plaintext save nahi
// hota — sirf salted SHA-256 hash bachta hai.
//
// Android roop: files app-private `filesDir` ke andar
// `platforms/pairing/` me rehti hain (MODE_PRIVATE = owner-only,
// asal ke chmod 0600 jaisa). Likhai atomic hai (temp file +
// rename, CronStore wali shaili). Ek hi process hai, isliye lock
// `synchronized` hai (asal ka RLock jaisa).
//
// Allowlist mirror: asal me approve/revoke `{PLATFORM}_ALLOWED_USERS`
// env var (`.env`) me bhi likhta hai. Android me `.env` nahi hota —
// isliye mirror ek callback hai (`PairingAllowlistMirror`); HermesApp
// use platform ki live allowlist se jodega. Mirror na ho toh store
// hi ekmatra grant record rehta hai (asal ka union wahi rehta hai).

/** Asal `ALPHABET` — 0/O aur 1/I nahi, taaki code padhne me uljhan na ho. */
const val PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

/** Asal `CODE_LENGTH` — code 8 chars ka hota hai. */
const val PAIRING_CODE_LENGTH = 8

/** Asal `CODE_TTL_SECONDS` — code 1 ghante me expire hota hai. */
const val PAIRING_CODE_TTL_SECONDS = 3600L

/** Asal `RATE_LIMIT_SECONDS` — ek user 10 minute me 1 request. */
const val PAIRING_RATE_LIMIT_SECONDS = 600L

/** Asal `LOCKOUT_SECONDS` — galat approval par 1 ghante ka lockout. */
const val PAIRING_LOCKOUT_SECONDS = 3600L

/** Asal `MAX_PENDING_PER_PLATFORM` — per platform max 3 pending code. */
const val PAIRING_MAX_PENDING_PER_PLATFORM = 3

/** Asal `MAX_FAILED_ATTEMPTS` — 5 galat approval par lockout. */
const val PAIRING_MAX_FAILED_ATTEMPTS = 5

/** Asal `DECLINE_DEDUPE_SECONDS` — ek polite decline 24 ghante me 1 baar. */
const val PAIRING_DECLINE_DEDUPE_SECONDS = 24 * 3600L

/** Asal `DECLINE_DEDUPE` — owner ko ek sender ki khabar 2048 tak yaad rehti hai. */
const val PAIRING_MAX_SEEN_SENDERS = 2048

/**
 * Platform value se allowlist env var ka naam — asal
 * `_PLATFORM_ALLOWLIST_ENV` (sirf naam; secret nahi). Owner-hint
 * text aur mirror wiring ke liye; plugin platform ho toh uski
 * registry entry se naam milta hai (asal `_allowlist_env_for_platform`).
 */
val PAIRING_PLATFORM_ALLOWLIST_ENV: Map<String, String> = mapOf(
    "telegram" to "TELEGRAM_ALLOWED_USERS",
    "discord" to "DISCORD_ALLOWED_USERS",
    "whatsapp" to "WHATSAPP_ALLOWED_USERS",
    "whatsapp_cloud" to "WHATSAPP_CLOUD_ALLOWED_USERS",
    "slack" to "SLACK_ALLOWED_USERS",
    "signal" to "SIGNAL_ALLOWED_USERS",
    "email" to "EMAIL_ALLOWED_USERS",
    "sms" to "SMS_ALLOWED_USERS",
    "mattermost" to "MATTERMOST_ALLOWED_USERS",
    "matrix" to "MATRIX_ALLOWED_USERS",
    "dingtalk" to "DINGTALK_ALLOWED_USERS",
    "feishu" to "FEISHU_ALLOWED_USERS",
    "wecom" to "WECOM_ALLOWED_USERS",
    "wecom_callback" to "WECOM_CALLBACK_ALLOWED_USERS",
    "weixin" to "WEIXIN_ALLOWED_USERS",
    "bluebubbles" to "BLUEBUBBLES_ALLOWED_USERS",
    "qqbot" to "QQ_ALLOWED_USERS",
    "yuanbao" to "YUANBAO_ALLOWED_USERS"
)

/** Platform ke liye allowlist env var ka naam, ya null (asal `_allowlist_env_for_platform`). */
fun pairingAllowlistEnvForPlatform(platform: String): String? =
    PAIRING_PLATFORM_ALLOWLIST_ENV[(platform).lowercase().trim()]

/**
 * Allowlist mirror — asal ka `.env` wala hissa Android me callback
 * hai. Approve par `add`, revoke par `remove` chalta hai; mirror
 * fail ho toh bhi store grant rehta hai (best-effort, asal jaisa).
 * HermesApp ise platform ki live allowlist (adapter ka allow-from
 * set / config extra) se jodega; null = mirror nahi.
 */
interface PairingAllowlistMirror {
    fun add(platform: String, userId: String)
    fun remove(platform: String, userId: String)
}

/** Pending pairing request — code kabhi wapas nahi aata, sirf request-id. */
data class PendingPairingRequest(
    val platform: String,
    /** Server-side request id (16 hex chars); legacy entry par khaali. */
    val requestId: String,
    val userId: String,
    val userName: String,
    /** Request kitne minute purani hai. */
    val ageMinutes: Int
)

/** Approved (paired) user. */
data class ApprovedPairingUser(
    val platform: String,
    val userId: String,
    val userName: String
)

/** Approval ka natija — `{user_id, user_name}` (asal jaisa). */
data class PairingApprovalResult(
    val userId: String,
    val userName: String
)

private val pairingJson = Json { ignoreUnknownKeys = true }

/** Hex string — bytes ko lowercase hex me badlo. */
private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Hex string ko bytes me badlo; galat hex par null. */
private fun String.hexToBytesOrNull(): ByteArray? = runCatching {
    val clean = trim()
    if (clean.length % 2 != 0) return null
    ByteArray(clean.length / 2) { i ->
        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}.getOrNull()

/**
 * Pairing codes aur approved users ka store.
 *
 * Files per platform: `{platform}-pending.json`,
 * `{platform}-approved.json`, shared `_rate_limits.json` aur
 * `_declined.json` — asal ke naam wahi.
 *
 * @param homeDir Hermes home (Android: `context.filesDir`).
 * @param profile profile naam ho toh uske home se resolve hota hai
 *   (asal `PairingStore(profile=...)` — multiplex gateway aur
 *   profile-scoped approval ek hi whitelist share karte hain);
 *   null = global store. `"default"` = global jaisa.
 * @param allowlistMirror approve/revoke ka allowlist mirror; null = nahi.
 * @param whatsappSessionDir WhatsApp LID-mapping files ki jagah;
 *   null = alias expansion sirf normalized input par rukti hai.
 * @param clock epoch seconds dene wala (default wall clock; test
 *   ke liye inject kiya ja sakta hai).
 */
class PairingStore(
    homeDir: File,
    profile: String? = null,
    private val allowlistMirror: PairingAllowlistMirror? = null,
    private val whatsappSessionDir: File? = null,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {
    /** Store kis profile ka hai, ya null (global) — diagnostics ke liye. */
    val storeProfile: String? = profile

    private val dir: File
    private val lock = Any()
    private val random = SecureRandom()

    init {
        val profileHome: File? = when {
            profile == null -> null
            profile == "default" -> homeDir
            else -> File(File(homeDir, "profiles"), profile)
        }
        val baseHome = profileHome ?: homeDir
        dir = resolvePairingDir(baseHome).apply { mkdirs() }
        // Purana `pairing/` vs naya `platforms/pairing` layout merge karo.
        migrateSplitPairingDirs(baseHome, dir)
    }

    /**
     * Asal `get_hermes_dir("platforms/pairing", "pairing")` — bhara hua
     * legacy `pairing/` dir jeetta hai; khaali stub nahi (#27602 — khaali
     * orphan dir populated `platforms/pairing/` ko shadow na kare).
     */
    private fun resolvePairingDir(home: File): File {
        val oldDir = File(home, "pairing")
        return if (legacyPathHasContent(oldDir)) oldDir else File(home, "platforms/pairing")
    }

    /**
     * Asal `_legacy_path_has_content` — non-dir file ya bhari hui dir
     * true; dangling symlink / missing / khaali dir false; I/O error
     * par "occupied" maano (legacy data kabhi orphan na ho).
     */
    private fun legacyPathHasContent(path: File): Boolean {
        return try {
            val isLink = java.nio.file.Files.isSymbolicLink(path.toPath())
            if (isLink && !path.exists()) return false // dangling symlink
            if (!path.exists()) return false
            if (path.isFile) return true
            if (!path.isDirectory) return true
            val entries = path.list() ?: return true
            entries.isNotEmpty()
        } catch (e: SecurityException) {
            true
        }
    }

    private fun pendingPath(platform: String): File = File(dir, "$platform-pending.json")
    private fun approvedPath(platform: String): File = File(dir, "$platform-approved.json")
    private fun rateLimitPath(): File = File(dir, "_rate_limits.json")
    private fun declineStampPath(): File = File(dir, "_declined.json")

    private fun nowSeconds(): Double = clock()

    // ---- JSON file helpers (kabhi throw nahi karte) ----

    /** JSON object padho; missing/kharab/not-a-dict par khaali map. */
    private fun loadJson(file: File): Map<String, JsonObject> {
        if (!file.exists()) return emptyMap()
        return try {
            val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val parsed = pairingJson.parseToJsonElement(text)
            val obj = parsed as? JsonObject ?: return emptyMap()
            obj.entries.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Atomic likhai — temp file + rename (CronStore wali shaili). */
    private fun saveJson(file: File, data: Map<String, JsonObject>) {
        val obj = buildJsonObject {
            for ((k, v) in data) put(k, v)
        }
        saveRawJson(file, obj)
    }

    /** Raw JSON likhai — number values (rate-limit/decline files) ke liye. */
    private fun saveRawJson(file: File, obj: JsonObject) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(pairingJson.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    /** Raw JSON padho — values JsonElement rehte hain (numbers ke liye). */
    private fun loadRawJson(file: File): Map<String, kotlinx.serialization.json.JsonElement> {
        if (!file.exists()) return emptyMap()
        return try {
            val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val parsed = pairingJson.parseToJsonElement(text)
            (parsed as? JsonObject)?.toMap() ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /**
     * JSON object ki keys gino — values kaisi bhi hon (asal `_load_json`
     * ki `len()` jaisi). Max-pending check aur clear_pending asal me
     * kharab (non-object) entries ko bhi ginte hain — sirf object wali
     * `loadJson` se ginna galat hota.
     */
    private fun loadRawCount(file: File): Int = loadRawJson(file).size

    /** Asal `_migrate_split_pairing_dirs` — purana/new layout merge; active jeetta hai. */
    private fun migrateSplitPairingDirs(home: File, active: File) {
        val oldDir = File(home, "pairing")
        val platformsDir = File(home, "platforms/pairing")
        val alternate = if (active.absoluteFile.normalize() == oldDir.absoluteFile.normalize()) platformsDir else oldDir
        if (!alternate.exists() || active.absoluteFile.normalize() == alternate.absoluteFile.normalize()) return
        active.mkdirs()
        for (src in alternate.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }.orEmpty()) {
            val merged = loadJson(src).toMutableMap()
            if (merged.isEmpty()) continue
            val current = loadJson(File(active, src.name))
            merged.putAll(current)
            if (merged != current) saveJson(File(active, src.name), merged)
        }
    }

    /** Asal `_entry_created_at` — numeric `created_at`, warna null (malformed = expired). */
    private fun entryCreatedAt(info: JsonObject?): Double? {
        val created = info?.get("created_at")?.jsonPrimitive?.doubleOrNull
        return created
    }

    /** Asal `_cleanup_expired` — expire hue pending code hatao. */
    private fun cleanupExpiredLocked(platform: String) {
        val path = pendingPath(platform)
        val pending = loadJson(path)
        val now = nowSeconds()
        val live = pending.filterValues { info ->
            val created = entryCreatedAt(info)
            created != null && (now - created) <= PAIRING_CODE_TTL_SECONDS
        }
        if (live.size != pending.size) saveJson(path, live)
    }

    // ---- User-id normalize / aliases (asal `_normalize_user_id` etc.) ----

    private fun isWhatsappPlatform(platform: String): Boolean =
        platform.trim().lowercase() in setOf("whatsapp", "whatsapp_cloud")

    /** Platform-specific normalize — WhatsApp par phone/JID ek roop me aata hai. */
    fun normalizeUserId(platform: String, userId: String): String {
        val raw = userId.trim()
        if (!isWhatsappPlatform(platform)) return raw
        return normalizeWhatsappIdentifier(raw).ifEmpty { raw }
    }

    /** Ek principal ke saare jaane-pehchane roop (asal `_user_id_aliases`). */
    fun userIdAliases(platform: String, userId: String): Set<String> {
        val raw = userId.trim()
        if (raw.isEmpty()) return emptySet()
        val aliases = mutableSetOf(raw, normalizeUserId(platform, raw))
        if (isWhatsappPlatform(platform)) {
            aliases += expandWhatsappAliases(raw, whatsappSessionDir)
        }
        aliases.remove("")
        return aliases
    }

    private fun userIdsMatch(platform: String, left: String, right: String): Boolean {
        val leftAliases = userIdAliases(platform, left)
        return leftAliases.isNotEmpty() && leftAliases.intersect(userIdAliases(platform, right)).isNotEmpty()
    }

    private fun matchingIds(platform: String, approved: Map<String, JsonObject>, userId: String): List<String> =
        approved.keys.filter { userIdsMatch(platform, it, userId) }

    private fun allPlatforms(suffix: String): List<String> {
        val tail = "-$suffix.json"
        return dir.listFiles()
            ?.filter { it.name.endsWith(tail) }
            ?.map { it.name.removeSuffix(tail) }
            ?.filter { !it.startsWith("_") }
            .orEmpty()
    }

    private fun platformsFor(platform: String?, suffix: String): List<String> =
        if (platform != null) listOf(platform) else allPlatforms(suffix)

    // ---- Approved users ----

    /** User approved (paired) hai ya nahi — alias-aware. */
    fun isApproved(platform: String, userId: String): Boolean = synchronized(lock) {
        val approved = loadJson(approvedPath(platform))
        matchingIds(platform, approved, userId).isNotEmpty()
    }

    /** Approved users ki list; platform do toh filter. */
    fun listApproved(platform: String? = null): List<ApprovedPairingUser> = synchronized(lock) {
        platformsFor(platform, "approved").flatMap { p ->
            loadJson(approvedPath(p)).entries.map { (uid, info) ->
                ApprovedPairingUser(
                    platform = p,
                    userId = uid,
                    userName = info["user_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                )
            }
        }
    }

    /** User ko approved list me daalo — lock ke andar hi chalao. */
    private fun approveUserLocked(platform: String, userId: String, userName: String = "") {
        val path = approvedPath(platform)
        val approved = loadJson(path).toMutableMap()
        val normalizedUserId = normalizeUserId(platform, userId)
        for (old in matchingIds(platform, approved, normalizedUserId)) approved.remove(old)
        approved[normalizedUserId] = buildJsonObject {
            put("user_name", userName)
            put("approved_at", nowSeconds())
        }
        saveJson(path, approved)
        // Mirror best-effort — fail ho toh bhi grant rehta hai.
        runCatching { allowlistMirror?.add(platform, normalizedUserId) }
    }

    /** User ki access hatao — mila toh true. */
    fun revoke(platform: String, userId: String): Boolean = synchronized(lock) {
        val path = approvedPath(platform)
        val approved = loadJson(path).toMutableMap()
        val matching = matchingIds(platform, approved, userId)
        if (matching.isEmpty()) return false
        for (old in matching) approved.remove(old)
        saveJson(path, approved)
        runCatching { allowlistMirror?.remove(platform, userId) }
        true
    }

    // ---- Pending codes ----

    private fun hashCode(code: String, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(code.toByteArray(Charsets.UTF_8))
        return digest.digest().toHex()
    }

    private fun isHashedEntry(entry: JsonObject?): Boolean =
        entry != null && entry["salt"] != null && entry["hash"] != null

    /** Pending request approve karo aur user ko approved banao — lock ke andar. */
    private fun finishApprovalLocked(
        platform: String,
        pending: MutableMap<String, JsonObject>,
        matchedKey: String,
        matchedEntry: JsonObject
    ): PairingApprovalResult {
        pending.remove(matchedKey)
        saveJson(pendingPath(platform), pending)
        // Safal approval purani galtiyon ka streak mita deta hai —
        // warna chhoti typos jama hokar galat lockout bana deti.
        resetFailedAttemptsLocked(platform)
        val result = PairingApprovalResult(
            userId = matchedEntry["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            userName = matchedEntry["user_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
        approveUserLocked(platform, result.userId, result.userName)
        return result
    }

    /**
     * Naye user ke liye pairing code banao.
     *
     * Null tabhi jab user rate-limited ho, platform par 3 pending
     * pehle se hon, ya platform lockout me ho. Sirf salted SHA-256
     * hash bachta hai — code kabhi file me nahi likha jata.
     */
    fun generateCode(platform: String, userId: String, userName: String = ""): String? = synchronized(lock) {
        cleanupExpiredLocked(platform)
        val normalizedUserId = normalizeUserId(platform, userId)
        if (isLockedOutLocked(platform) || isRateLimitedLocked(platform, userId)) return null
        val pending = loadJson(pendingPath(platform)).toMutableMap()
        if (loadRawCount(pendingPath(platform)) >= PAIRING_MAX_PENDING_PER_PLATFORM) return null
        val code = buildString(PAIRING_CODE_LENGTH) {
            repeat(PAIRING_CODE_LENGTH) { append(PAIRING_ALPHABET[random.nextInt(PAIRING_ALPHABET.length)]) }
        }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        // Key random entry id hai, code khud nahi.
        val entryId = ByteArray(8).also { random.nextBytes(it) }.toHex()
        pending[entryId] = buildJsonObject {
            put("hash", hashCode(code, salt))
            put("salt", salt.toHex())
            put("user_id", normalizedUserId)
            put("user_name", userName)
            put("created_at", nowSeconds())
        }
        saveJson(pendingPath(platform), pending)
        recordRateLimitLocked(platform, userId)
        code
    }

    /**
     * Pairing code approve karo aur uske user ko approved list me daalo.
     *
     * `{user_id, user_name}` ya null (code galat/expired ho, ya
     * platform lockout me ho — lockout ko `isLockedOut` se pehchano).
     * Constant-time salted-hash compare; legacy plaintext entries
     * ignore ki jati hain aur TTL par saaf hoti hain.
     */
    fun approveCode(platform: String, code: String): PairingApprovalResult? = synchronized(lock) {
        cleanupExpiredLocked(platform)
        // Chat UI code ke beech visual spacing daal deta hai — saari
        // whitespace hatao, phir exact match karo (aaju-baaju ke
        // shabd phir bhi fail honge). Asal #89937. Python `str.split()`
        // NBSP (\u00A0, \u2007, \u202F) ko bhi todta hai, Java ka
        // `isWhitespace()` unhe nahi — isliye woh teen bhi hatao.
        val clean = code.uppercase().filter { !it.isWhitespace() && it != '\u00A0' && it != '\u2007' && it != '\u202F' }
        // Lookup se pehle lockout — warna valid code lockout ko paar kar jata.
        if (isLockedOutLocked(platform)) return null
        val pending = loadJson(pendingPath(platform)).toMutableMap()
        for ((entryId, entry) in pending) {
            if (!isHashedEntry(entry)) continue
            val salt = entry["salt"]?.jsonPrimitive?.contentOrNull?.hexToBytesOrNull() ?: continue
            val expected = entry["hash"]?.jsonPrimitive?.contentOrNull ?: continue
            if (MessageDigest.isEqual(hashCode(clean, salt).toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))) {
                return finishApprovalLocked(platform, pending, entryId, entry)
            }
        }
        recordFailedAttemptLocked(platform)
        null
    }

    /** Value request-id jaisi hai ya nahi (16 hex chars; code 8 uppercase chars hote hain). */
    fun looksLikeRequestId(value: String): Boolean {
        val v = value.trim()
        return v.length == 16 && v.all { it in "0123456789abcdefABCDEF" }
    }

    /**
     * Pending request ko uski server-side request-id se approve karo
     * (admin surface jo DM wala code kabhi dikhata nahi).
     *
     * Lockout se na gini jati hai, na usse rukti hai: request-id sirf
     * authenticated admin ke paas hoti hai, isliye stale id "row
     * expire ho gayi" hai, hamla nahi — ginne se kuch GUI click
     * operator ko lock kar dete.
     */
    fun approveRequest(platform: String, requestId: String): PairingApprovalResult? = synchronized(lock) {
        cleanupExpiredLocked(platform)
        val clean = requestId.trim().lowercase()
        if (clean.isEmpty()) return null
        val pending = loadJson(pendingPath(platform)).toMutableMap()
        for ((entryId, entry) in pending) {
            if (isHashedEntry(entry) &&
                MessageDigest.isEqual(entryId.lowercase().toByteArray(Charsets.UTF_8), clean.toByteArray(Charsets.UTF_8))
            ) {
                return finishApprovalLocked(platform, pending, entryId, entry)
            }
        }
        null
    }

    /**
     * Pending requests ki list — code kabhi wapas nahi aate; har
     * entry `approveRequest` ke liye `request_id` deti hai (legacy
     * entry par khaali id).
     */
    fun listPending(platform: String? = null): List<PendingPairingRequest> = synchronized(lock) {
        val results = mutableListOf<PendingPairingRequest>()
        for (p in platformsFor(platform, "pending")) {
            cleanupExpiredLocked(p)
            for ((entryId, info) in loadJson(pendingPath(p))) {
                val createdAt = entryCreatedAt(info) ?: continue
                val isModern = info["hash"]?.jsonPrimitive?.contentOrNull != null &&
                    info["salt"]?.jsonPrimitive?.contentOrNull != null
                results += PendingPairingRequest(
                    platform = p,
                    requestId = if (isModern) entryId else "",
                    userId = info["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    userName = info["user_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    ageMinutes = ((nowSeconds() - createdAt) / 60).toInt()
                )
            }
        }
        results
    }

    /** Saare pending requests saaf karo — hataye gaye count wapas. */
    fun clearPending(platform: String? = null): Int = synchronized(lock) {
        var count = 0
        for (p in platformsFor(platform, "pending")) {
            count += loadRawCount(pendingPath(p))
            saveJson(pendingPath(p), emptyMap())
        }
        count
    }

    // ---- Rate limiting aur lockout ----
    // Asal format: `_rate_limits.json` me saada numbers hain
    // (`"telegram:123": 1712345678.0`, `"_lockout:telegram": ...`,
    // `"_failures:telegram": 3`) — JsonObject wrapper nahi.

    private fun loadLimits(): Map<String, kotlinx.serialization.json.JsonElement> = loadRawJson(rateLimitPath())

    private fun saveLimits(limits: Map<String, kotlinx.serialization.json.JsonElement>) {
        val obj = buildJsonObject {
            for ((k, v) in limits) put(k, v)
        }
        saveRawJson(rateLimitPath(), obj)
    }

    private fun limitsAsMutable(): MutableMap<String, kotlinx.serialization.json.JsonElement> =
        loadLimits().toMutableMap()

    /** User (kisi bhi alias se) ne bahut jaldi request ki hai ya nahi. */
    fun isRateLimited(platform: String, userId: String): Boolean = synchronized(lock) {
        isRateLimitedLocked(platform, userId)
    }

    private fun isRateLimitedLocked(platform: String, userId: String): Boolean {
        val limits = loadLimits()
        val now = nowSeconds()
        return userIdAliases(platform, userId).any { alias ->
            val stamped = limits["$platform:$alias"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            (now - stamped) < PAIRING_RATE_LIMIT_SECONDS
        }
    }

    /** Rate-limit stamp lagao (saare aliases par). */
    fun recordRateLimit(platform: String, userId: String) = synchronized(lock) {
        recordRateLimitLocked(platform, userId)
    }

    private fun recordRateLimitLocked(platform: String, userId: String) {
        val limits = limitsAsMutable()
        val now = nowSeconds()
        for (alias in userIdAliases(platform, userId)) {
            limits["$platform:$alias"] = JsonPrimitive(now)
        }
        saveLimits(limits)
    }

    /** Platform lockout me hai ya nahi. */
    fun isLockedOut(platform: String): Boolean = synchronized(lock) {
        isLockedOutLocked(platform)
    }

    private fun isLockedOutLocked(platform: String): Boolean {
        val until = loadLimits()["_lockout:$platform"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        return nowSeconds() < until
    }

    /** Lockout kitne minute me khatme hoga (0 = lockout nahi). */
    fun lockoutRemainingMinutes(platform: String): Int = synchronized(lock) {
        val until = loadLimits()["_lockout:$platform"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        maxOf(0, ((until - nowSeconds()) / 60).toInt())
    }

    /** Galat approval attempt gino; 5 par lockout lagao. */
    private fun recordFailedAttemptLocked(platform: String) {
        val limits = limitsAsMutable()
        val failKey = "_failures:$platform"
        val fails = (limits[failKey]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 0) + 1
        limits[failKey] = JsonPrimitive(fails)
        if (fails >= PAIRING_MAX_FAILED_ATTEMPTS) {
            limits["_lockout:$platform"] = JsonPrimitive(nowSeconds() + PAIRING_LOCKOUT_SECONDS)
            limits[failKey] = JsonPrimitive(0)
        }
        saveLimits(limits)
    }

    /** Safal approval ke baad galti counter saaf karo (lagatar galtiyan gini jati hain). */
    private fun resetFailedAttemptsLocked(platform: String) {
        val limits = limitsAsMutable()
        val failKey = "_failures:$platform"
        if ((limits[failKey]?.jsonPrimitive?.doubleOrNull ?: 0.0) > 0) {
            limits[failKey] = JsonPrimitive(0)
            saveLimits(limits)
        }
    }

    // ---- "decline" behavior (asal #88028) ----

    /** Sender ko 24 ghante me polite decline bheja gaya hai ya nahi. */
    fun hasRecentDecline(platform: String, userId: String): Boolean = synchronized(lock) {
        val stamps = loadRawJson(declineStampPath())
        val now = nowSeconds()
        userIdAliases(platform, userId).any { alias ->
            val stamped = stamps["$platform:$alias"]?.jsonPrimitive?.doubleOrNull
            stamped != null && (now - stamped) < PAIRING_DECLINE_DEDUPE_SECONDS
        }
    }

    /**
     * Decline stamp lagao (saare aliases par) aur purane stamp saaf
     * karo. Bhejne se PEHLE stamp karo — delivery fail ho toh bhi
     * agle message par decline storm na bane.
     */
    fun recordDecline(platform: String, userId: String) = synchronized(lock) {
        val now = nowSeconds()
        val stamps = loadRawJson(declineStampPath())
            .filterValues { el ->
                val stamped = el.jsonPrimitive.doubleOrNull
                stamped != null && (now - stamped) < PAIRING_DECLINE_DEDUPE_SECONDS
            }.toMutableMap()
        for (alias in userIdAliases(platform, userId)) {
            stamps["$platform:$alias"] = JsonPrimitive(now)
        }
        val obj = buildJsonObject {
            for ((k, v) in stamps) put(k, v)
        }
        saveRawJson(declineStampPath(), obj)
    }
}
