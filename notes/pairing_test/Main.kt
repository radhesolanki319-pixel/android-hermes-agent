package pairingTest

import com.hermes.agent.messaging.PAIRING_ALPHABET
import com.hermes.agent.messaging.PAIRING_CODE_LENGTH
import com.hermes.agent.messaging.PAIRING_CODE_TTL_SECONDS
import com.hermes.agent.messaging.PAIRING_DECLINE_DEDUPE_SECONDS
import com.hermes.agent.messaging.PAIRING_LOCKOUT_SECONDS
import com.hermes.agent.messaging.PAIRING_MAX_FAILED_ATTEMPTS
import com.hermes.agent.messaging.PAIRING_MAX_PENDING_PER_PLATFORM
import com.hermes.agent.messaging.PAIRING_PLATFORM_ALLOWLIST_ENV
import com.hermes.agent.messaging.PAIRING_RATE_LIMIT_SECONDS
import com.hermes.agent.messaging.PairingAllowlistMirror
import com.hermes.agent.messaging.PairingStore
import com.hermes.agent.messaging.pairingAllowlistEnvForPlatform
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** JSON string escape (compare.py CASE lines ke liye). */
fun jq(v: Any?): String = when (v) {
    null -> "null"
    is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        .replace("\r", "\\r").replace("\t", "\\t") + "\""
    is Number, is Boolean -> v.toString()
    is List<*> -> "[" + v.joinToString(",") { jq(it) } + "]"
    is Map<*, *> -> "{" + v.entries.joinToString(",") { (k, vv) -> jq(k.toString()) + ":" + jq(vv) } + "}"
    is Pair<*, *> -> "[" + jq(v.first) + "," + jq(v.second) + "]"
    else -> jq(v.toString())
}

fun case(tag: String, v: Any?) = println("CASE|$tag|${jq(v)}")
fun kt(tag: String, ok: Boolean, detail: Any? = null) =
    println("kt_$tag|${if (ok) "PASS" else "FAIL"}${if (detail != null) "|${jq(detail)}" else ""}")

var now = 1_700_000_000.0
val env = LinkedHashMap<String, String>().apply { put("TELEGRAM_ALLOWED_USERS", "111") }

/** Mirror fake — asal `_sync_allowlist_*` ke niyam (env dict par). */
class MirrorFake(val env: MutableMap<String, String>) : PairingAllowlistMirror {
    lateinit var store: PairingStore
    override fun add(platform: String, userId: String) {
        val envVar = pairingAllowlistEnvForPlatform(platform) ?: return
        val current = env[envVar] ?: return
        val ids = current.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if ("*" in ids || userId in ids) return
        env[envVar] = (ids + userId).joinToString(",")
    }
    override fun remove(platform: String, userId: String) {
        val envVar = pairingAllowlistEnvForPlatform(platform) ?: return
        val current = env[envVar] ?: return
        val ids = current.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val remaining = ids.filter { it == "*" || !aliasesMatch(platform, it, userId) }
        if (remaining.size == ids.size) return
        if (remaining.isEmpty()) env.remove(envVar) else env[envVar] = remaining.joinToString(",")
    }
    private fun aliasesMatch(platform: String, a: String, b: String): Boolean {
        val al = store.userIdAliases(platform, a)
        return al.isNotEmpty() && al.intersect(store.userIdAliases(platform, b)).isNotEmpty()
    }
}

private val dumpJson = Json { ignoreUnknownKeys = true }

fun normPrimitive(p: JsonPrimitive): Any? {
    if (p is JsonNull) return null
    if (p.isString) return p.content
    val c = p.content
    return when {
        c == "true" -> true
        c == "false" -> false
        c.matches(Regex("-?\\d+")) -> c.toLong()
        else -> c.toDouble()
    }
}

fun normValue(el: JsonElement): Any? = when (el) {
    is JsonObject -> el.entries.associate { (k, v) ->
        k to if (k == "hash") "<hash>" else if (k == "salt") "<salt>" else normValue(v)
    }
    is JsonArray -> el.map { normValue(it) }
    is JsonPrimitive -> normPrimitive(el)
    else -> el.toString()
}

fun normPending(data: JsonElement): Any? {
    if (data !is JsonObject) return normValue(data)
    return data.values.map { normValue(it) }
}

fun dumpStore(home: File): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    for (sub in listOf("platforms/pairing", "pairing")) {
        val d = File(home, sub)
        if (!d.exists()) continue
        val files = d.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name } ?: continue
        for (f in files) {
            val rel = "$sub/${f.name}"
            val data = try {
                dumpJson.parseToJsonElement(f.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
            } catch (e: Exception) {
                null
            }
            out[rel] = if (data == null) "<bad json>" else if (f.name.endsWith("-pending.json")) normPending(data) else normValue(data)
        }
    }
    return out
}

fun codeShape(code: String?): List<Boolean>? {
    if (code == null) return null
    return listOf(code.length == 8, code.all { it in PAIRING_ALPHABET })
}

fun pendingShape(entries: List<com.hermes.agent.messaging.PendingPairingRequest>): List<List<Any?>> =
    entries.map { e ->
        val rid = e.requestId
        val shown = if (rid.length == 16 && rid.all { it in "0123456789abcdefABCDEF" }) "<reqid>" else rid
        listOf(e.platform, shown, e.userId, e.userName, e.ageMinutes)
    }

fun approvedShape(entries: List<com.hermes.agent.messaging.ApprovedPairingUser>): List<List<Any?>> =
    entries.map { listOf(it.platform, it.userId, it.userName) }

fun main() {
    val home = Files.createTempDirectory("pairing-kt-home-").toFile()
    val home2 = Files.createTempDirectory("pairing-kt-home2-").toFile()
    val home3 = Files.createTempDirectory("pairing-kt-home3-").toFile()
    val sessionDir = File(home, "platforms/whatsapp/session")
    val mirror = MirrorFake(env)
    val store = PairingStore(home, allowlistMirror = mirror, whatsappSessionDir = sessionDir, clock = { now })
    mirror.store = store

    // s01 — constants.
    case("s01_consts", listOf(
        PAIRING_ALPHABET, PAIRING_CODE_LENGTH, PAIRING_CODE_TTL_SECONDS,
        PAIRING_RATE_LIMIT_SECONDS, PAIRING_LOCKOUT_SECONDS,
        PAIRING_MAX_PENDING_PER_PLATFORM, PAIRING_MAX_FAILED_ATTEMPTS,
        PAIRING_DECLINE_DEDUPE_SECONDS,
        PAIRING_PLATFORM_ALLOWLIST_ENV.toSortedMap().map { (k, v) -> listOf(k, v) },
    ))
    // s02 — looks_like_request_id.
    val reqVals = listOf("abcdef0123456789", "ABCDEF0123456789", "abc", "abcdef012345678",
        "abcdef01234567890", "abcdef012345678g", "", "ABCDEFGH")
    case("s02_reqid", reqVals.map { store.looksLikeRequestId(it) })

    // s03 — generate + pending.
    val code = store.generateCode("telegram", "u1", "Alice")
    case("s03_gen", codeShape(code))
    case("s03_pending", pendingShape(store.listPending("telegram")))
    case("s03_dump", dumpStore(home))
    // s04 — approve code.
    val res = code?.let { store.approveCode("telegram", it) }
    case("s04_approve", if (res != null) listOf(res.userId, res.userName) else null)
    case("s04_is_approved", store.isApproved("telegram", "u1"))
    case("s04_list_approved", approvedShape(store.listApproved("telegram")))
    case("s04_pending", pendingShape(store.listPending("telegram")))
    case("s04_env", env.toMap())
    case("s04_dump", dumpStore(home))
    // s05 — dobara wahi code.
    case("s05_reapprove", code?.let { store.approveCode("telegram", it) }?.let { listOf(it.userId, it.userName) })
    case("s05_dump", dumpStore(home))
    // s06 — rate limit.
    case("s06_gen_limited", codeShape(store.generateCode("telegram", "u1", "Alice")))
    now += 601
    val code2 = store.generateCode("telegram", "u1", "Alice")
    case("s06_gen_after", codeShape(code2))
    // s07 — max pending 3.
    val d = listOf(store.generateCode("discord", "d1", ""), store.generateCode("discord", "d2", ""), store.generateCode("discord", "d3", ""))
    case("s07_three", d.map { codeShape(it) })
    case("s07_fourth", codeShape(store.generateCode("discord", "d4", "")))
    case("s07_pending", pendingShape(store.listPending("discord")))
    // s08 — lockout (5 galat).
    val scode = store.generateCode("slack", "s1", "")
    val wrong = (1..5).map { store.approveCode("slack", "AAAAAAAA")?.let { listOf(it.userId, it.userName) } }
    case("s08_wrong5", wrong)
    case("s08_locked", store.isLockedOut("slack"))
    case("s08_remaining", store.lockoutRemainingMinutes("slack"))
    case("s08_correct_locked", scode?.let { store.approveCode("slack", it) }?.let { listOf(it.userId, it.userName) })
    now += 3600 // bilkul lockout khatm: code bhi <= TTL par bacha hai
    val res8 = scode?.let { store.approveCode("slack", it) }
    case("s08_correct_after", if (res8 != null) listOf(res8.userId, res8.userName) else null)
    case("s08_locked_after", store.isLockedOut("slack"))
    // s09 — approve_request.
    val gcode = store.generateCode("signal", "g1", "")
    val pend = store.listPending("signal")
    val rid = pend[0].requestId
    val res9 = store.approveRequest("signal", rid)
    case("s09_by_reqid", if (res9 != null) listOf(res9.userId, res9.userName) else null)
    case("s09_again", store.approveRequest("signal", rid)?.let { listOf(it.userId, it.userName) })
    case("s09_garbage", (1..3).map { store.approveRequest("signal", "0".repeat(16))?.let { listOf(it.userId, it.userName) } })
    case("s09_locked", store.isLockedOut("signal"))
    // s10 — expiry.
    val ecode = store.generateCode("email", "e1", "")
    now += 3601
    case("s10_expired_approve", ecode?.let { store.approveCode("email", it) }?.let { listOf(it.userId, it.userName) })
    case("s10_pending", pendingShape(store.listPending("email")))
    // s11 — legacy plaintext entry.
    val mpath = File(home, "platforms/pairing/matrix-pending.json")
    mpath.parentFile.mkdirs()
    mpath.writeText("{\"legacy1\": {\"user_id\": \"old\", \"user_name\": \"\", \"created_at\": $now}}", Charsets.UTF_8)
    case("s11_legacy_list", pendingShape(store.listPending("matrix")))
    case("s11_legacy_approve", store.approveCode("matrix", "XXXXXXXX")?.let { listOf(it.userId, it.userName) })
    now += 3601
    case("s11_pruned", pendingShape(store.listPending("matrix")))
    // s12 — revoke.
    case("s12_revoke", store.revoke("telegram", "u1"))
    case("s12_is_approved", store.isApproved("telegram", "u1"))
    case("s12_revoke_again", store.revoke("telegram", "u1"))
    case("s12_env", env.toMap())
    // s13 — decline.
    case("s13_before", store.hasRecentDecline("matrix", "m1"))
    store.recordDecline("matrix", "m1")
    case("s13_after", store.hasRecentDecline("matrix", "m1"))
    now += 86399
    case("s13_23h59", store.hasRecentDecline("matrix", "m1"))
    now += 2
    case("s13_24h", store.hasRecentDecline("matrix", "m1"))
    // s14 — WhatsApp aliases (lid-mapping files).
    sessionDir.mkdirs()
    File(sessionDir, "lid-mapping-6012.json").writeText("\"15551234567\"", Charsets.UTF_8)
    File(sessionDir, "lid-mapping-15551234567_reverse.json").writeText("\"6012\"", Charsets.UTF_8)
    val wcode = store.generateCode("whatsapp", "6012:47@s.whatsapp.net", "W")
    case("s14_gen", codeShape(wcode))
    case("s14_pending", pendingShape(store.listPending("whatsapp")))
    val res14 = wcode?.let { store.approveCode("whatsapp", it) }
    case("s14_approve", if (res14 != null) listOf(res14.userId, res14.userName) else null)
    case("s14_alias_jid", store.isApproved("whatsapp", "15551234567"))
    case("s14_alias_plus", store.isApproved("whatsapp", "+6012"))
    case("s14_alias_no", store.isApproved("whatsapp", "9999"))
    case("s14_list", approvedShape(store.listApproved("whatsapp")))
    // s15 — junk entries: raw count (clear_pending + max-pending).
    val spath = File(home, "platforms/pairing/slack-pending.json")
    spath.writeText("{\"junk\": \"notanobject\", \"alsojunk\": 42}", Charsets.UTF_8)
    case("s15_clear_junk", store.clearPending("slack"))
    val smpath = File(home, "platforms/pairing/sms-pending.json")
    smpath.writeText(
        "{\"l1\": {\"user_id\": \"a\", \"created_at\": $now}, " +
            "\"l2\": {\"user_id\": \"b\", \"created_at\": $now}, " +
            "\"l3\": {\"user_id\": \"c\", \"created_at\": $now}}",
        Charsets.UTF_8,
    )
    case("s15_gen_legacy_full", codeShape(store.generateCode("sms", "s9", "")))
    case("s15_dump", dumpStore(home))
    // s16 — migration (alag homes).
    val ldir = File(home2, "pairing").apply { mkdirs() }
    File(ldir, "telegram-approved.json").writeText("{\"u9\": {\"user_name\": \"Nia\", \"approved_at\": 1000.0}}", Charsets.UTF_8)
    val ndir = File(home2, "platforms/pairing").apply { mkdirs() }
    File(ndir, "telegram-approved.json").writeText("{\"u8\": {\"user_name\": \"Otto\", \"approved_at\": 1000.0}}", Charsets.UTF_8)
    val store2 = PairingStore(home2, clock = { now })
    case("s16_merged", approvedShape(store2.listApproved("telegram")))
    case("s16_dump", dumpStore(home2))
    val ldir3 = File(home3, "pairing").apply { mkdirs() }
    File(ldir3, "telegram-approved.json").writeText("{\"u8\": {\"user_name\": \"OLD\", \"approved_at\": 1000.0}}", Charsets.UTF_8)
    val ndir3 = File(home3, "platforms/pairing").apply { mkdirs() }
    File(ndir3, "telegram-approved.json").writeText("{\"u8\": {\"user_name\": \"NEW\", \"approved_at\": 1000.0}}", Charsets.UTF_8)
    val store3 = PairingStore(home3, clock = { now })
    case("s16_conflict", approvedShape(store3.listApproved("telegram")))
    case("s16_conflict_dump", dumpStore(home3))
    // s17 — malformed files.
    val apath = File(home, "platforms/pairing/telegram-approved.json")
    apath.writeText("[1,2]", Charsets.UTF_8)
    case("s17_approved_array", approvedShape(store.listApproved("telegram")))
    val ppath = File(home, "platforms/pairing/telegram-pending.json")
    ppath.writeText("{bad json", Charsets.UTF_8)
    case("s17_pending_bad", pendingShape(store.listPending("telegram")))
    case("s17_dump", dumpStore(home))
    // s18 — NBSP whitespace in code (Python split() todta hai).
    val ncode = store.generateCode("telegram", "u2", "Bee")
    val spaced = ncode?.toList()?.joinToString("\u00A0")
    val res18 = spaced?.let { store.approveCode("telegram", it) }
    case("s18_nbsp", if (res18 != null) listOf(res18.userId, res18.userName) else null)

    // ── Kotlin-only checks ──
    // s12 revoke ke baad "111", s18 approve (u2) ke baad "111,u2".
    kt("mirror_add_remove", env["TELEGRAM_ALLOWED_USERS"] == "111,u2", env.toMap())
    kt("profile_default", PairingStore(home, profile = "default", clock = { now }).storeProfile == "default")
}
