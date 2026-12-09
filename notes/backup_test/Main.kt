package backupTest

import com.hermes.agent.tools.BackupRestore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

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

val MAGIC: ByteArray = "SQLite format 3\u0000".toByteArray(Charsets.UTF_8)

fun main(args: Array<String>) {
    val readZip = args.firstOrNull { it.startsWith("readzip=") }?.substringAfter("=")
    if (readZip != null) {
        // Sirf zip-read cases (run_test.sh ka doosra Kotlin run).
        val zf = java.util.zip.ZipFile(File(readZip))
        val entries = zf.entries().toList()
            .filter { !it.isDirectory }
            .sortedBy { it.name }
            .map { e -> listOf(e.name, BackupRestore.sha256Hex(zf.getInputStream(e).readAllBytes())) }
        zf.close()
        case("zip_roundtrip_oracle", entries)
        return
    }

    // ── shouldExclude battery ──
    val excludeCases = listOf(
        "hermes-agent/x.py", "skills/foo/hermes-agent/y.py", "__pycache__/a.pyc",
        "backups/a.zip", "state-snapshots/s.json", "checkpoints/x", "browser-profiles/x",
        "browser-profile/x", ".venv/lib/x.py", "cache/foo.bin", "cache/images/a.png",
        "cache/generated/x", "profiles/coder/cache/models/x", "profiles/coder/cache/images/x",
        "models/x", "installs/x", "tools/x", "node/x", "runtimes/x",
        "skills/m/models/x", "a.db-wal", "a.db-shm", "a.db-journal", "a.pyc", "a.pyo",
        "x.pyc", ".backup.lock", "gateway.pid", "cron.pid",
        "state.db.pre-update-emergency-123.bak", "state.db.retired-wal-123-456",
        "config.yaml", "state.db", "sessions/a.json", "cron/jobs.json",
        "memories/MEMORY.md", "skills/.archive/x", "a.bak", "gateway_state.json",
        "cache/citations/c1.json", "cache/audio/a.mp3", "profiles/coder/tools/x",
        "profiles/coder/installs/x", "profiles/coder/models/x",
    )
    case("should_exclude", excludeCases.map { listOf(it, BackupRestore.shouldExclude(it)) })

    // ── normalize_archive_parts ──
    val normCases = listOf(
        "a/b/c", "./a", "a/./b", "a//b", "/abs", "C:/x", "C:\\x", "../x", "a/../b",
        "", ".", "a/", "a\\b", "\\\\server\\share", "a/b/", ".hermes/config.yaml",
    )
    case(
        "normalize_parts",
        normCases.map {
            try {
                listOf(it, BackupRestore.normalizeArchiveParts(it))
            } catch (e: IllegalArgumentException) {
                listOf(it, "ERR")
            }
        },
    )

    // ── profile_root_entry ──
    case(
        "profile_root_entry",
        listOf(
            listOf(emptyList<String>(), BackupRestore.profileRootEntry(emptyList())),
            listOf(listOf("x"), BackupRestore.profileRootEntry(listOf("x"))),
            listOf(listOf("profiles", "coder", "cache", "a"), BackupRestore.profileRootEntry(listOf("profiles", "coder", "cache", "a"))),
            listOf(listOf("profiles", "coder"), BackupRestore.profileRootEntry(listOf("profiles", "coder"))),
            listOf(listOf("models", "x"), BackupRestore.profileRootEntry(listOf("models", "x"))),
        ),
    )

    // ── importSkipped / importMemberRel ──
    val skipCases = listOf(
        "gateway_state.json", "gateway.pid", "sub/gateway.pid", "installs/x", "cache/x",
        "tools/x", "models/x", "a.db-wal", "state.db", "profiles/coder/installs/x",
        "config.yaml", "processes.json", "gateway.lock",
    )
    case("import_skipped", skipCases.map { listOf(it, BackupRestore.importSkipped(it)) })
    case(
        "import_member_rel",
        listOf(
            listOf("_external/home/a.txt", "", BackupRestore.importMemberRel("_external/home/a.txt", "")),
            listOf(".hermes/config.yaml", ".hermes/", BackupRestore.importMemberRel(".hermes/config.yaml", ".hermes/")),
            listOf("hermes/state.db", "hermes/", BackupRestore.importMemberRel("hermes/state.db", "hermes/")),
            listOf("config.yaml", "", BackupRestore.importMemberRel("config.yaml", "")),
            listOf("x/gateway.pid", "", BackupRestore.importMemberRel("x/gateway.pid", "")),
            listOf("_external/a.db-wal", "", BackupRestore.importMemberRel("_external/a.db-wal", "")),
        ),
    )

    // ── validate / detectPrefix ──
    case(
        "validate_zip",
        listOf(
            listOf(emptyList<String>(), BackupRestore.validateBackupZip(emptyList())),
            listOf(listOf("a.txt"), BackupRestore.validateBackupZip(listOf("a.txt"))),
            listOf(listOf("config.yaml"), BackupRestore.validateBackupZip(listOf("config.yaml"))),
            listOf(listOf("sub/.env"), BackupRestore.validateBackupZip(listOf("sub/.env"))),
            listOf(listOf("x/state.db"), BackupRestore.validateBackupZip(listOf("x/state.db"))),
            listOf(listOf("a.txt", "b/c.txt"), BackupRestore.validateBackupZip(listOf("a.txt", "b/c.txt"))),
        ),
    )
    case(
        "detect_prefix",
        listOf(
            listOf(emptyList<String>(), BackupRestore.detectPrefix(emptyList())),
            listOf(listOf("config.yaml"), BackupRestore.detectPrefix(listOf("config.yaml"))),
            listOf(listOf(".hermes/config.yaml", ".hermes/state.db"), BackupRestore.detectPrefix(listOf(".hermes/config.yaml", ".hermes/state.db"))),
            listOf(listOf("hermes/config.yaml", "hermes/x/y"), BackupRestore.detectPrefix(listOf("hermes/config.yaml", "hermes/x/y"))),
            listOf(listOf("a/config.yaml", "b/state.db"), BackupRestore.detectPrefix(listOf("a/config.yaml", "b/state.db"))),
            listOf(listOf("foo/bar", "foo/baz"), BackupRestore.detectPrefix(listOf("foo/bar", "foo/baz"))),
            listOf(listOf("x/", ".hermes/a"), BackupRestore.detectPrefix(listOf("x/", ".hermes/a"))),
        ),
    )

    // ── retention ──
    case("newest_first", BackupRestore.newestFirst(listOf("b.zip", "a.zip", "c.zip")))
    case("prune_oldest", BackupRestore.pruneOldest(listOf("c.zip", "b.zip", "a.zip"), 2))
    case("prune_oldest_keep0", BackupRestore.pruneOldest(listOf("c.zip", "b.zip"), 0))
    case(
        "prune_prefixed",
        BackupRestore.prunePrefixedZips(
            listOf("pre-update-2026-12-09-010000.zip", "pre-update-2026-12-09-020000.zip", "pre-update-2026-12-09-030000.zip", "pre-update-2026-12-09-030000.incomplete.zip", "other.zip", "pre-update-2026-12-09-040000.ZIP"),
            "pre-update-", 2,
        ),
    )
    case(
        "prune_incomplete",
        BackupRestore.pruneIncompleteZips(
            listOf("pre-update-2026-12-09-010000.incomplete.zip", "pre-update-2026-12-09-020000.incomplete.zip", "pre-update-2026-12-09-030000.incomplete.zip", "pre-update-2026-12-09-030000.zip"),
            "pre-update-",
        ),
    )
    case("preupdate_names", listOf(BackupRestore.preUpdateBackupName("2026-12-09-120000"), BackupRestore.preMigrationBackupName("2026-12-09-120000"), BackupRestore.toIncompleteName("pre-update-2026-12-09-120000.zip")))

    // ── isZeroedHeader ──
    case(
        "is_zeroed",
        listOf(
            listOf("null", BackupRestore.isZeroedHeader(null)),
            listOf("empty", BackupRestore.isZeroedHeader(ByteArray(0))),
            listOf("zeros100", BackupRestore.isZeroedHeader(ByteArray(100))),
            listOf("magic", BackupRestore.isZeroedHeader(MAGIC + ByteArray(84))),
            listOf("garbage", BackupRestore.isZeroedHeader("hello world, not sqlite".toByteArray(Charsets.UTF_8))),
            listOf("zeros_then_data", BackupRestore.isZeroedHeader(ByteArray(99) + byteArrayOf(1))),
        ),
    )

    // ── verifySqliteIntegrity (fixed inputs) ──
    fun vres(r: BackupRestore.SqliteIntegrity) = listOf(r.valid, r.message, r.size)
    case(
        "verify_sqlite",
        listOf(
            listOf("not_found", vres(BackupRestore.verifySqliteIntegrity("<DB>", null, null))),
            listOf("too_small", vres(BackupRestore.verifySqliteIntegrity("<DB>", 50, ByteArray(16)))),
            listOf("header_mismatch", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, ByteArray(16) { 0xFF.toByte() }))),
            listOf("header_unreadable", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, null))),
            listOf("header_ok_no_pragma", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), runPragma = false))),
            listOf("pragma_ok", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), pragmaRows = listOf("ok")))),
            listOf("pragma_rows_bad", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), pragmaRows = listOf("*** in database main ***", "foo")))),
            listOf("pragma_db_error", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), pragmaError = "file is not a database", pragmaErrorIsDbError = true))),
            listOf("pragma_other_error", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), pragmaError = "disk I/O error", pragmaErrorIsDbError = false))),
            listOf("huge_schema_ok", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), maxBytes = 1000))),
            listOf("huge_schema_fail", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), maxBytes = 1000, schemaProbeError = "synthetic probe failure", schemaProbeIsDbError = false))),
            listOf("huge_schema_db_fail", vres(BackupRestore.verifySqliteIntegrity("<DB>", 5000, MAGIC + ByteArray(84), maxBytes = 1000, schemaProbeError = "database disk image is malformed", schemaProbeIsDbError = true))),
        ),
    )

    // ── manifest ──
    val manifest = BackupRestore.buildManifest(mapOf("a.txt" to 10L, "b.txt" to 20L))
    case("manifest_build", mapOf("file_count" to manifest.fileCount, "total_size" to manifest.totalSize, "files" to manifest.files))
    val parsed = BackupRestore.BackupManifest.fromJson("{\"files\": {\"b.txt\": 20, \"a.txt\": 10}, \"total_size\": 30, \"file_count\": 2}")
    case("manifest_parse", parsed?.let { mapOf("file_count" to it.fileCount, "total_size" to it.totalSize, "files" to it.files) })
    case("manifest_parse_bad", BackupRestore.BackupManifest.fromJson("{not json") == null)
    case(
        "manifest_entry_safe",
        listOf("a/b.txt", "../x", "/abs", "C:\\x", "a/./b", "a//b").map { listOf(it, BackupRestore.isSafeManifestEntry(it)) },
    )

    // ── zip round-trip (Kotlin writes; oracle.py Python se padhega) ──
    val zipEntries = listOf(
        BackupRestore.ZipEntryData("config.yaml", "model:\n  provider: x\n".toByteArray(Charsets.UTF_8)),
        BackupRestore.ZipEntryData("state.db", ByteArray(256) { it.toByte() }),
        BackupRestore.ZipEntryData("sessions/a.json", "{}".toByteArray(Charsets.UTF_8)),
        BackupRestore.ZipEntryData("sub/dir/file.txt", "hello".toByteArray(Charsets.UTF_8)),
    )
    val zipFile = File("kotlin.zip")
    zipFile.outputStream().use { BackupRestore.writeFullBackupZip(zipEntries, it) }
    val zf = java.util.zip.ZipFile(zipFile)
    val selfRead = zf.entries().toList().filter { !it.isDirectory }.sortedBy { it.name }
        .map { e -> listOf(e.name, BackupRestore.sha256Hex(zf.getInputStream(e).readAllBytes())) }
    zf.close()
    case("zip_roundtrip_kotlin", selfRead)

    // ── collectBackupFiles (temp tree) ──
    val root = Files.createTempDirectory("backup-collect-").toFile()
    fun put(rel: String, content: String) {
        val f = File(root, rel)
        f.parentFile.mkdirs()
        f.writeText(content)
    }
    put("config.yaml", "model:\n  provider: x\n")
    put(".env", "OPENAI_API_KEY=x\n")
    val dbFile = File(root, "state.db")
    dbFile.writeBytes(MAGIC + ByteArray(84))
    put("state.db-wal", "wal")
    put("sessions/a.json", "{}")
    put("cron/jobs.json", "[]")
    put("skills/x/SKILL.md", "# x\n")
    put("skills/hermes-agent/nested.py", "x=1\n")
    put("backups/old.zip", "zip")
    put(".venv/lib/a.py", "x")
    put("cache/images/i.png", "png")
    put("cache/blobs/b.bin", "bin")
    put("models/m.bin", "m")
    put("profiles/coder/cache/images/p.png", "p")
    put("profiles/coder/cache/other/o.bin", "o")
    put("hermes-agent/code.py", "c")
    put("__pycache__/a.pyc", "pyc")
    put(".git/config", "git")
    put("node_modules/x.js", "js")
    put("checkpoints/c1", "c")
    put("state-snapshots/s.json", "s")
    put("browser-profiles/p/x", "x")
    put("gateway.pid", "1")
    put(".backup.lock", "")
    put("state.db.pre-update-emergency-1.bak", "bak")
    put("state.db.retired-wal-1-2", "retired-file")
    put("state.db.retired-wal-9-9/image.db", "img")
    val outZip = File(root, "out.zip")
    outZip.writeText("")
    try {
        Files.createSymbolicLink(File(root, "link_out").toPath(), File("/etc/hostname").toPath())
    } catch (e: Exception) {
        // symlink na bane toh bhi list wahi rehti hai (links skip hote hain)
    }
    try {
        Files.createSymbolicLink(File(root, "link_in").toPath(), File(root, "config.yaml").toPath())
    } catch (e: Exception) {
    }
    val collected = BackupRestore.collectBackupFiles(root, outZip).map { it.second }.sorted()
    case("collect_files", collected)

    // ── restore (Kotlin-only checks) ──
    val zipBytes = ByteArrayOutputStream().also { out ->
        BackupRestore.writeFullBackupZip(
            listOf(
                BackupRestore.ZipEntryData("config.yaml", "cfg".toByteArray()),
                BackupRestore.ZipEntryData("state.db", MAGIC + ByteArray(84)),
                BackupRestore.ZipEntryData("gateway.pid", "1".toByteArray()),
                BackupRestore.ZipEntryData("x.db-wal", "w".toByteArray()),
                BackupRestore.ZipEntryData("../evil.txt", "e".toByteArray()),
                BackupRestore.ZipEntryData("sub/ok.txt", "ok".toByteArray()),
                BackupRestore.ZipEntryData(".env", "K=V".toByteArray()),
            ),
            out,
        )
    }.toByteArray()
    val zipOnDisk = File(root, "restore-test.zip")
    zipOnDisk.writeBytes(zipBytes)
    val dest = File(root, "dest")
    dest.mkdirs()
    File(dest, "state.db").writeText("OLD-CONTENT")
    val rep1 = BackupRestore.restoreBackupZip(zipOnDisk, dest, dbLiveHolders = true, timestamp = "2026-12-09-235959")
    kt("restore_live_holder_skips_db", "state.db" in rep1.skipped.map { it.first } && File(dest, "state.db").readText() == "OLD-CONTENT", rep1)
    kt("restore_skips_runtime", rep1.skipped.map { it.first }.containsAll(listOf("gateway.pid", "x.db-wal")), rep1.skipped)
    kt("restore_blocks_traversal", rep1.errors.any { it.contains("../evil.txt") } && !File(dest, "evil.txt").exists(), rep1.errors)
    kt("restore_restores_files", File(dest, "sub/ok.txt").readText() == "ok" && File(dest, "config.yaml").readText() == "cfg", rep1.restored)
    val rep2 = BackupRestore.restoreBackupZip(zipOnDisk, dest, dbLiveHolders = false, timestamp = "2026-12-09-235959")
    val bak = File(dest, "state.db.pre-restore-2026-12-09-235959.bak")
    kt("restore_db_replaces_with_backup", bak.exists() && bak.readText() == "OLD-CONTENT" && File(dest, "state.db").readBytes().copyOf(16).contentEquals(MAGIC), rep2.restored)
    val envPerms = Files.getPosixFilePermissions(File(dest, ".env").toPath())
    kt(
        "restore_secret_owner_only",
        envPerms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ) &&
            envPerms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE) &&
            !envPerms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ) &&
            !envPerms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ),
        envPerms.toString(),
    )
    val emptyZip = File(root, "empty.zip")
    ByteArrayOutputStream().also { out ->
        BackupRestore.writeFullBackupZip(emptyList(), out)
    }.toByteArray().let { emptyZip.writeBytes(it) }
    val rep3 = BackupRestore.restoreBackupZip(emptyZip, dest)
    kt("restore_empty_zip_rejected", rep3.errors.isNotEmpty() && rep3.restored.isEmpty(), rep3.errors)
}
