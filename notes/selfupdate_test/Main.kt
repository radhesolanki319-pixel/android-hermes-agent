package selfUpdateTest

import com.hermes.agent.tools.SelfUpdate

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

fun main() {
    // ── semver ordering (semver.org §11 chain) ──
    val chain = listOf(
        "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
        "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0",
    )
    case(
        "semver_order",
        chain.zipWithNext().map { (a, b) -> listOf(a, b, SelfUpdate.compareSemVer(a, b)) } +
            listOf(
                listOf("1.0.0+build.5", "1.0.0", SelfUpdate.compareSemVer("1.0.0+build.5", "1.0.0")),
                listOf("v1.2.3", "1.2.3", SelfUpdate.compareSemVer("v1.2.3", "1.2.3")),
                listOf("1.0.0-alpha", "1.0.0-alpha", SelfUpdate.compareSemVer("1.0.0-alpha", "1.0.0-alpha")),
                listOf("2.0.0", "1.9.9", SelfUpdate.compareSemVer("2.0.0", "1.9.9")),
                listOf("1.10.0", "1.9.0", SelfUpdate.compareSemVer("1.10.0", "1.9.0")),
                listOf("1.0.0-1", "1.0.0-alpha", SelfUpdate.compareSemVer("1.0.0-1", "1.0.0-alpha")),
                listOf("1.0.0-alpha.1", "1.0.0-alpha.beta", SelfUpdate.compareSemVer("1.0.0-alpha.1", "1.0.0-alpha.beta")),
            ),
    )
    // ── semver invalid ──
    case(
        "semver_invalid",
        listOf("1.2", "1.2.3.4", "1.0.0-01", "1.0.0-", "1.0.0-alpha..1", "abc", "", "1.0.0-00", "v", "1.2.x")
            .map { listOf(it, SelfUpdate.parseSemVer(it) == null) },
    )
    case(
        "semver_parse",
        listOf(
            listOf("v1.2.3-rc.1+build.5", SelfUpdate.parseSemVer("v1.2.3-rc.1+build.5")?.toString()),
            listOf("1.0.0", SelfUpdate.parseSemVer("1.0.0")?.toString()),
            listOf(" 1.2.3 ", SelfUpdate.parseSemVer(" 1.2.3 ")?.toString()),
        ),
    )
    // ── build tags ──
    case(
        "build_number",
        listOf("build-48371", "build-0", "build-x", "v1.2.3", " build-12 ", "build-007", "build-", "BUILD-5")
            .map { listOf(it, SelfUpdate.parseBuildNumber(it)) },
    )
    // ── decideUpdate ──
    fun dec(installed: SelfUpdate.InstalledVersion, tag: String, ch: SelfUpdate.UpdateChannel): List<Any?> {
        val r = SelfUpdate.decideUpdate(installed, tag, ch)
        return listOf(installed.versionName, installed.buildNumber, tag, ch.name, r.decision.name, r.reason)
    }
    case(
        "decide_update",
        listOf(
            dec(SelfUpdate.InstalledVersion(null, 100), "build-101", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion(null, 101), "build-101", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion(null, null), "build-101", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.1.0", null), "0.2.0", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.2.0", null), "0.1.0", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("1.0.0", null), "1.0.0", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.1.0", null), "nightly", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion(null, 100), "build-99", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.1.0", null), "v0.2.0", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.1.0", null), "build-5", SelfUpdate.UpdateChannel.MAIN),
            dec(SelfUpdate.InstalledVersion(null, null), "0.2.0", SelfUpdate.UpdateChannel.STABLE),
            dec(SelfUpdate.InstalledVersion("0.1.0", 100), "build-101", SelfUpdate.UpdateChannel.CANARY),
        ),
    )
    // ── asset selection ──
    val assets = listOf(
        SelfUpdate.ReleaseAsset("app-arm64-v8a-debug.apk", 10_000_000, "https://example.com/a1"),
        SelfUpdate.ReleaseAsset("app-armeabi-v7a-debug.apk", 9_000_000, "https://example.com/a2"),
        SelfUpdate.ReleaseAsset("app-universal-debug.apk", 20_000_000, "https://example.com/a3"),
        SelfUpdate.ReleaseAsset("app-x86_64-debug.apk", 11_000_000, "https://example.com/a4"),
        SelfUpdate.ReleaseAsset("notes.txt", 100, "https://example.com/n"),
    )
    case(
        "select_asset",
        listOf(
            listOf(listOf("arm64-v8a", "armeabi-v7a"), SelfUpdate.selectApkAsset(assets, listOf("arm64-v8a", "armeabi-v7a"))?.name),
            listOf(listOf("x86_64"), SelfUpdate.selectApkAsset(assets, listOf("x86_64"))?.name),
            listOf(listOf("mips"), SelfUpdate.selectApkAsset(assets, listOf("mips"))?.name),
            listOf(listOf("mips"), SelfUpdate.selectApkAsset(assets.filter { "universal" !in it.name }, listOf("mips"))?.name),
            listOf(listOf("arm64-v8a"), SelfUpdate.selectApkAsset(assets.filter { !it.name.endsWith(".apk") }, listOf("arm64-v8a"))?.name),
            listOf(listOf("ARM64-V8A"), SelfUpdate.selectApkAsset(listOf(SelfUpdate.ReleaseAsset("APP-ARM64-V8A-DEBUG.APK", 1, "u")), listOf("arm64-v8a"))?.name),
        ),
    )
    // ── checksum ──
    case(
        "checksum",
        listOf(
            listOf("abc", SelfUpdate.sha256Hex("abc".toByteArray(Charsets.UTF_8))),
            listOf("", SelfUpdate.sha256Hex(ByteArray(0))),
            listOf("verify_ok", SelfUpdate.verifyChecksum("abc".toByteArray(Charsets.UTF_8), "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD")),
            listOf("verify_bad", SelfUpdate.verifyChecksum("abc".toByteArray(Charsets.UTF_8), "00" + "00".repeat(31))),
            listOf("verify_null", SelfUpdate.verifyChecksum("abc".toByteArray(Charsets.UTF_8), null)),
        ),
    )
    // ── channel validation ──
    case(
        "channel_valid",
        listOf(
            "stable", "canary-release", "a", "a-b-c-1", "Stable", "", "a".repeat(33), "a".repeat(32),
            "con", "prn", "aux", "nul", "com1", "com9", "lpt1", "lpt9", "com10", "lpt10",
            "a--b", "a-", "-a", "a_b", "a b", "a.b",
        ).map { listOf(it, SelfUpdate.isValidChannelName(it)) } +
            listOf(listOf(null, SelfUpdate.isValidChannelName(null))),
    )
    // ── parseChannel + api URL ──
    case(
        "parse_channel",
        listOf(null, "stable", "STABLE", "canary", "CANARY", "main", "my-channel", "BAD NAME", "con")
            .map {
                val (ch, name) = SelfUpdate.parseChannel(it)
                listOf(it, ch.name, name)
            },
    )
    case(
        "releases_url",
        SelfUpdate.UpdateChannel.values().map { listOf(it.name, SelfUpdate.releasesApiUrl(it)) },
    )
    // ── pre-update backup mode ──
    case(
        "backup_mode",
        listOf(
            listOf(false, false, "QUICK", SelfUpdate.preUpdateBackupMode(false, false, SelfUpdate.PreUpdateBackup.QUICK).name),
            listOf(true, false, "QUICK", SelfUpdate.preUpdateBackupMode(true, false, SelfUpdate.PreUpdateBackup.QUICK).name),
            listOf(false, true, "QUICK", SelfUpdate.preUpdateBackupMode(false, true, SelfUpdate.PreUpdateBackup.QUICK).name),
            listOf(false, false, "FULL", SelfUpdate.preUpdateBackupMode(false, false, SelfUpdate.PreUpdateBackup.FULL).name),
            listOf(false, false, "NONE", SelfUpdate.preUpdateBackupMode(false, false, SelfUpdate.PreUpdateBackup.NONE).name),
            listOf(true, true, "QUICK", SelfUpdate.preUpdateBackupMode(true, true, SelfUpdate.PreUpdateBackup.QUICK).name),
        ),
    )
    // ── state machine ──
    fun tr(from: SelfUpdate.UpdateState, ev: SelfUpdate.UpdateEvent): List<Any?> {
        val (next, err) = SelfUpdate.transition(from, ev)
        return listOf(from.name, ev.name, next.name, err)
    }
    case(
        "transitions",
        listOf(
            tr(SelfUpdate.UpdateState.IDLE, SelfUpdate.UpdateEvent.START_CHECK),
            tr(SelfUpdate.UpdateState.CHECKING, SelfUpdate.UpdateEvent.FOUND_UPDATE),
            tr(SelfUpdate.UpdateState.CHECKING, SelfUpdate.UpdateEvent.NO_UPDATE),
            tr(SelfUpdate.UpdateState.CHECKING, SelfUpdate.UpdateEvent.CHECK_FAILED),
            tr(SelfUpdate.UpdateState.AVAILABLE, SelfUpdate.UpdateEvent.START_DOWNLOAD),
            tr(SelfUpdate.UpdateState.AVAILABLE, SelfUpdate.UpdateEvent.RESET),
            tr(SelfUpdate.UpdateState.DOWNLOADING, SelfUpdate.UpdateEvent.DOWNLOAD_DONE),
            tr(SelfUpdate.UpdateState.DOWNLOADING, SelfUpdate.UpdateEvent.DOWNLOAD_FAILED),
            tr(SelfUpdate.UpdateState.READY, SelfUpdate.UpdateEvent.START_INSTALL),
            tr(SelfUpdate.UpdateState.READY, SelfUpdate.UpdateEvent.RESET),
            tr(SelfUpdate.UpdateState.INSTALLING, SelfUpdate.UpdateEvent.INSTALL_DONE),
            tr(SelfUpdate.UpdateState.INSTALLING, SelfUpdate.UpdateEvent.INSTALL_FAILED),
            tr(SelfUpdate.UpdateState.FAILED, SelfUpdate.UpdateEvent.RESET),
            tr(SelfUpdate.UpdateState.FAILED, SelfUpdate.UpdateEvent.START_CHECK),
            tr(SelfUpdate.UpdateState.DONE, SelfUpdate.UpdateEvent.RESET),
            tr(SelfUpdate.UpdateState.IDLE, SelfUpdate.UpdateEvent.FOUND_UPDATE),
            tr(SelfUpdate.UpdateState.READY, SelfUpdate.UpdateEvent.DOWNLOAD_DONE),
            tr(SelfUpdate.UpdateState.DONE, SelfUpdate.UpdateEvent.START_CHECK),
            tr(SelfUpdate.UpdateState.CHECKING, SelfUpdate.UpdateEvent.START_DOWNLOAD),
            tr(SelfUpdate.UpdateState.IDLE, SelfUpdate.UpdateEvent.RESET),
        ),
    )
    // ── plan describe (Kotlin-only) ──
    val plan = SelfUpdate.UpdatePlan(
        channel = "stable",
        current = "0.1.0 (build 100)",
        latest = "build-101",
        backupMode = SelfUpdate.PreUpdateBackup.QUICK,
    )
    kt(
        "plan_describe",
        plan.describe() == "Update plan (channel=stable, install kind=apk):\n" +
            "  current: 0.1.0 (build 100)\n" +
            "  latest:  build-101\n" +
            "  pre-update backup: quick\n" +
            "  restart: app restarts itself after install (gateway runs in-process)",
        plan.describe(),
    )
}
