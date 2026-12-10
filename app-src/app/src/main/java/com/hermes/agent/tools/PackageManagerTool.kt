package com.hermes.agent.tools

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * pm (package manager) ka Android roop — PARITY_LIST §15.
 *
 * Asal roop: repo ki pm directory — Hermes ka apna package manager jo
 * uv, Python, node, git, ripgrep jaise tool packages aur Python venv ko
 * ek dependency tree ki tarah sambhalta hai. Uske teen pakke hisse:
 * package definitions (kya HAI), lockfile (kaunsi version + sha256 pin
 * hai) aur facts.json (is machine par asal me kya installed hai).
 * ensure() installed state ko lockfile se milata hai; doctor har
 * package ko facts ke khilaf jaanchta hai (not installed / outdated /
 * verification failed / digest mismatch); har download sha256 se
 * verify hota hai; galti InstallError hai — "package: cause — remedy"
 * wali shakal, default remedy "retry, or run hermes pm doctor".
 *
 * Android par Python/uv/venv hai hi nahi, isliye woh hisse nakli roop
 * me NAHI bane — lock/env/update jaise actions saaf InstallError dete
 * hain. Android par "packages" ka asal matlab hai phone ke installed
 * apps (APK) aur app khud. Isi file me wahi kaam Android ke asal
 * auzaaron se hota hai:
 * - list/info: PackageManager se installed packages, version aur
 *   signing certificate ka SHA-256 digest (pm ke sha256 pinning ka
 *   Android saathi — yahi digest pehchan hai).
 * - record: abhi ki halat facts.json me likhna (pm ki facts wali
 *   anushaasan — atomic likhai, temp file + rename).
 * - doctor: facts ke khilaf jaanch — not installed / outdated /
 *   certificate digest mismatch, bilkul asal doctor ki bhasha me.
 * - install: APK sirf app ke sandbox se; pehle saari jaanch (file
 *   hai, .apk hai, naam milta hai, purane package se certificate
 *   digest milta hai, downgrade nahi hai, install ki anumati hai),
 *   phir PackageInstaller session. Android ka niyam hai ki aakhri
 *   faisla user ka confirmation hai — isiliye natija hamesha
 *   "awaiting_user_confirmation" hota hai, kabhi nakli "installed"
 *   nahi.
 * - uninstall: PackageInstaller se darkhwast; khud ko aur system
 *   packages ko mana.
 * - gc: apna cache saaf + jo packages ab hai hi nahi unke facts
 *   hataana (asal gc bhi wahi karta hai — jo store entries koi
 *   istemal nahi karta, woh jaati hain).
 * - status: apni pehchan + aakhri pm receipt (asal pm status bhi
 *   latest sync receipt hi dikhata hai).
 *
 * Self-update (GitHub Release se app update) is file ka kaam NAHI
 * hai — woh SelfUpdate.kt pehle se sambhalta hai; pm ka update
 * action wahi saaf-saaf batata hai.
 */

/** Ek installed Android package ki tasveer — pm ke fact ki chaabiyan jaisi. */
data class PmPackageInfo(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val installerPackage: String?,
    val isSystem: Boolean,
    val signatureSha256: String?,
    val launchable: Boolean,
)

/** Ek APK file ko bina install kiye padhne ka natija. */
data class PmArchiveInfo(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val signatureSha256: String?,
)

/** facts.json me likha ek package ka record — asal Facts row jaisa. */
data class PmFact(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val signatureSha256: String?,
    val recordedAt: Long,
)

/** Gateway ki galti — tool ise InstallError wali shakal me badalta hai. */
class PmException(message: String) : Exception(message)

/** Asal InstallError ki shakal: "package: cause — remedy". */
object PmErrors {
    const val DEFAULT_REMEDY: String = "retry, or run the pm tool with action=doctor"

    fun installError(packageName: String, cause: String, remedy: String = DEFAULT_REMEDY): String =
        "$packageName: $cause — $remedy"
}

/** SHA-256 hex — pm ki har pehchan isi digest par khadi hai. */
object PmHash {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}

/**
 * facts.json ka rakhwala — asal pm.lock.Facts jaisa bartav: record,
 * get, retain, aur aakhri receipt. Likhai hamesha atomic (temp file,
 * phir rename) taaki aadhi-adhoori file kabhi na bane. Kharab file ko
 * khaali halat samajh kar padhta hai (asal Facts ka non-strict roop).
 */
class PmFactsStore(private val factsFile: File) {

    /** Ek pm operation ka receipt — asal pm status yahi dikhata hai. */
    data class Receipt(
        val action: String,
        val atEpochMs: Long,
        val ok: Boolean,
        val detail: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun fact(packageName: String): PmFact? = readFacts()[packageName]

    @Synchronized
    fun facts(): Map<String, PmFact> = readFacts()

    @Synchronized
    fun record(fact: PmFact) {
        val facts = readFacts().toMutableMap()
        facts[fact.packageName] = fact
        write(facts, readReceipt())
    }

    @Synchronized
    fun recordAll(newFacts: List<PmFact>) {
        val facts = readFacts().toMutableMap()
        for (fact in newFacts) facts[fact.packageName] = fact
        write(facts, readReceipt())
    }

    /** Sirf diye gaye naam rakho; kitne hate, woh ginati lautao (gc ke liye). */
    @Synchronized
    fun retain(names: Set<String>): Int {
        val facts = readFacts()
        val kept = facts.filterKeys { it in names }
        val removed = facts.size - kept.size
        if (removed > 0) write(kept, readReceipt())
        return removed
    }

    @Synchronized
    fun latestReceipt(): Receipt? = readReceipt()

    @Synchronized
    fun recordReceipt(receipt: Receipt) {
        write(readFacts(), receipt)
    }

    private fun readFacts(): Map<String, PmFact> {
        val root = readRoot() ?: return emptyMap()
        val factsObj = root["facts"] as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, PmFact>()
        for ((name, element) in factsObj) {
            val obj = element as? JsonObject ?: continue
            out[name] = PmFact(
                packageName = name,
                versionName = obj["version_name"]?.jsonPrimitive?.contentOrNull,
                versionCode = obj["version_code"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                signatureSha256 = obj["signature_sha256"]?.jsonPrimitive?.contentOrNull,
                recordedAt = obj["recorded_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            )
        }
        return out
    }

    private fun readReceipt(): Receipt? {
        val root = readRoot() ?: return null
        val obj = root["receipt"] as? JsonObject ?: return null
        val action = obj["action"]?.jsonPrimitive?.contentOrNull ?: return null
        return Receipt(
            action = action,
            atEpochMs = obj["at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            ok = obj["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            detail = obj["detail"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }

    private fun readRoot(): JsonObject? {
        if (!factsFile.isFile) return null
        return try {
            json.parseToJsonElement(factsFile.readText()).jsonObject
        } catch (e: Exception) {
            null
        }
    }

    private fun write(facts: Map<String, PmFact>, receipt: Receipt?) {
        val root = buildJsonObject {
            put("schema", 1)
            put("facts", buildJsonObject {
                for ((name, fact) in facts) {
                    put(name, buildJsonObject {
                        put("version_name", fact.versionName?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("version_code", fact.versionCode)
                        put(
                            "signature_sha256",
                            fact.signatureSha256?.let { JsonPrimitive(it) } ?: JsonNull
                        )
                        put("recorded_at", fact.recordedAt)
                    })
                }
            })
            if (receipt != null) {
                put("receipt", buildJsonObject {
                    put("action", receipt.action)
                    put("at", receipt.atEpochMs)
                    put("ok", receipt.ok)
                    put("detail", receipt.detail)
                })
            }
        }
        factsFile.parentFile?.mkdirs()
        val tmp = File(factsFile.parentFile, factsFile.name + ".tmp")
        tmp.writeText(json.encodeToString(JsonObject.serializer(), root))
        if (!tmp.renameTo(factsFile)) {
            // rename na ho paya toh seedha likh do — aadha kaam chhodna galat hai.
            factsFile.writeText(tmp.readText())
            tmp.delete()
        }
    }
}

/**
 * Asal pm doctor ka tark — shudh hisaab, koi Android nahi: recorded
 * facts ko abhi ki installed halat se milao. Bhasha asal jaisi:
 * theek par "✓", kharab par "✗" aur wajah.
 */
object PmDoctor {

    data class Row(
        val packageName: String,
        val bad: Boolean,
        val line: String,
    )

    fun check(
        facts: Map<String, PmFact>,
        installed: Map<String, PmPackageInfo>,
    ): List<Row> {
        val rows = ArrayList<Row>()
        for ((name, fact) in facts) {
            val current = installed[name]
            when {
                current == null ->
                    rows += Row(name, true, "✗ $name: not installed")
                current.versionCode != fact.versionCode ->
                    rows += Row(
                        name, true,
                        "✗ $name: outdated (recorded ${label(fact)}, installed ${label(current)})"
                    )
                fact.signatureSha256 != null && current.signatureSha256 != null &&
                    fact.signatureSha256 != current.signatureSha256 ->
                    rows += Row(
                        name, true,
                        "✗ $name: signing certificate does not match recorded digest"
                    )
                else ->
                    rows += Row(name, false, "✓ $name ${label(current)}")
            }
        }
        return rows
    }

    private fun label(fact: PmFact): String =
        "${fact.versionName ?: "?"} (${fact.versionCode})"

    private fun label(info: PmPackageInfo): String =
        "${info.versionName ?: "?"} (${info.versionCode})"
}

/**
 * Android package system ke upar ki parat (seam) — asal kaam
 * AndroidPmGateway karta hai; jaanch me nakli roop lag sakta hai.
 */
interface PmGateway {
    /** App ka apna package naam. */
    fun selfPackageName(): String

    /** Saare installed packages (system samet) ki tasveer. */
    fun listPackages(): List<PmPackageInfo>

    /** Ek package ki tasveer, na ho toh null. */
    fun packageInfo(packageName: String): PmPackageInfo?

    /** App ko package install ki darkhwast karne ki anumati hai ya nahi. */
    fun canRequestInstalls(): Boolean

    /** APK file ko bina install kiye padho; kharab APK par null. */
    fun readArchive(apk: File): PmArchiveInfo?

    /**
     * PackageInstaller session me APK likh kar commit karo. Natija
     * session id hai — iska matlab sirf itna hai ki Android ab user
     * se confirmation mangega; package abhi installed NAHI hai.
     * Fail ho toh PmException.
     */
    fun startInstallSession(apk: File): Int

    /** PackageInstaller se uninstall ki darkhwast — aakhri faisla user ka. */
    fun requestUninstall(packageName: String)
}

/** Asal PmGateway — seedha PackageManager / PackageInstaller se. */
class AndroidPmGateway(private val context: Context) : PmGateway {

    private val pm: PackageManager get() = context.packageManager

    override fun selfPackageName(): String = context.packageName

    override fun listPackages(): List<PmPackageInfo> =
        pm.getInstalledPackages(signingFlags()).map { it.toPmInfo() }

    override fun packageInfo(packageName: String): PmPackageInfo? = try {
        pm.getPackageInfo(packageName, signingFlags()).toPmInfo()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    override fun canRequestInstalls(): Boolean = pm.canRequestPackageInstalls()

    override fun readArchive(apk: File): PmArchiveInfo? {
        val info = try {
            pm.getPackageArchiveInfo(apk.absolutePath, signingFlags())
        } catch (e: Exception) {
            null
        } ?: return null
        return PmArchiveInfo(
            packageName = info.packageName ?: return null,
            versionName = info.versionName,
            versionCode = info.versionCodeLong(),
            signatureSha256 = signatureDigest(info),
        )
    }

    override fun startInstallSession(apk: File): Int {
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            apk.inputStream().use { input ->
                session.openWrite(SESSION_WRITE_NAME, 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            session.commit(statusPendingIntent(sessionId, ACTION_INSTALL_STATUS).intentSender)
        } catch (e: Exception) {
            try {
                session.abandon()
            } catch (ignored: Exception) {
                // Session pehle se band ho toh abandon ki galti mayne nahi rakhti.
            }
            throw PmException("install session failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            session.close()
        }
        return sessionId
    }

    override fun requestUninstall(packageName: String) {
        val sender = statusPendingIntent(packageName.hashCode(), ACTION_UNINSTALL_STATUS)
        pm.packageInstaller.uninstall(packageName, sender.intentSender)
    }

    private fun statusPendingIntent(requestCode: Int, action: String): android.app.PendingIntent {
        val intent = Intent(action).setPackage(context.packageName)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // PackageInstaller ko status intent me extras bharne hote hain,
            // isliye MUTABLE zaroori hai (targetSdk 34 ka niyam).
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun PackageInfo.versionCodeLong(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            longVersionCode
        } else {
            @Suppress("DEPRECATION")
            versionCode.toLong()
        }

    private fun PackageInfo.toPmInfo(): PmPackageInfo {
        val appInfo = applicationInfo
        return PmPackageInfo(
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCodeLong(),
            firstInstallTime = firstInstallTime,
            lastUpdateTime = lastUpdateTime,
            installerPackage = installerPackageOf(packageName),
            isSystem = appInfo != null &&
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            signatureSha256 = signatureDigest(this),
            launchable = pm.getLaunchIntentForPackage(packageName) != null,
        )
    }

    private fun installerPackageOf(packageName: String): String? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(packageName)
        }
    } catch (e: Exception) {
        null
    }

    private fun signatureDigest(info: PackageInfo): String? {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        val first = signatures?.firstOrNull() ?: return null
        return PmHash.sha256Hex(first.toByteArray())
    }

    companion object {
        const val SESSION_WRITE_NAME: String = "hermes-pm"
        const val ACTION_INSTALL_STATUS: String = "com.hermes.agent.PM_INSTALL_STATUS"
        const val ACTION_UNINSTALL_STATUS: String = "com.hermes.agent.PM_UNINSTALL_STATUS"
    }
}

class PackageManagerTool(
    private val gateway: PmGateway,
    private val factsStore: PmFactsStore,
    private val sandboxRoots: List<File>,
    private val cacheDirs: List<File>,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    constructor(context: Context) : this(
        gateway = AndroidPmGateway(context),
        factsStore = PmFactsStore(File(context.filesDir, "pm/facts.json")),
        sandboxRoots = listOf(context.filesDir, context.cacheDir, context.codeCacheDir),
        cacheDirs = listOf(context.cacheDir, context.codeCacheDir),
    )

    val pmTool: ToolHandler = object : ToolHandler {
        override val name: String = "pm"
        override val description: String =
            "Hermes package manager (pm), Android form. Actions: list/info installed packages " +
                "with versions and signing-certificate SHA-256 digests; record the current state " +
                "into pm facts; doctor verifies installed packages against recorded facts; " +
                "install stages an APK from the app sandbox for the user's confirmation (never " +
                "silent, never fake success); uninstall requests removal (own package and system " +
                "packages are refused); gc prunes the app cache and stale facts; status shows this " +
                "app and the latest pm receipt. Python/uv operations (lock, env, update) do not " +
                "exist on Android and return a clear error."
        override val schemaJson: String = """
            {
              "type": "object",
              "properties": {
                "action": {"type": "string", "enum": ["list", "info", "record", "doctor", "install", "uninstall", "gc", "status", "update", "lock", "env"], "description": "Which pm operation to run."},
                "package": {"type": "string", "description": "Package name (info/uninstall; optional expected name for install)."},
                "path": {"type": "string", "description": "APK path inside the app sandbox (install only). Relative paths resolve against the app files dir."},
                "include_system": {"type": "boolean", "description": "Include system packages in list/record (default false)."}
              },
              "required": ["action"]
            }
        """.trimIndent()
        override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

        /** Tool hamesha uplabdh hai: padhne wale actions ko koi anumati nahi chahiye. */
        override fun isAvailable(): Boolean = true

        override suspend fun execute(argsJson: String): String =
            withContext(Dispatchers.IO) {
                val args = ToolJson.parseArgs(argsJson)
                val action = with(ToolJson) { args.string("action") }
                    ?.trim()?.lowercase()
                try {
                    when (action) {
                        "list" -> listResult(with(ToolJson) { args.bool("include_system") })
                        "info" -> infoResult(with(ToolJson) { args.string("package") })
                        "record" -> recordResult(with(ToolJson) { args.bool("include_system") })
                        "doctor" -> doctorResult()
                        "install" -> installResult(
                            with(ToolJson) { args.string("path") },
                            with(ToolJson) { args.string("package") },
                        )
                        "uninstall" -> uninstallResult(with(ToolJson) { args.string("package") })
                        "gc" -> gcResult()
                        "status" -> statusResult()
                        "update" -> ToolJson.error(
                            PmErrors.installError(
                                "pm",
                                "tool-package updates do not exist on Android: there is no uv, " +
                                    "Python or node in the app. The app itself updates through " +
                                    "its self-update (GitHub Releases), not through pm",
                                "use the app self-update for the app; pm on Android manages " +
                                    "Android packages (list, install, uninstall, doctor)",
                            )
                        )
                        "lock", "env" -> ToolJson.error(
                            PmErrors.installError(
                                "pm",
                                "$action is a Python/uv operation and is not available on " +
                                    "Android: the app has no Python runtime, venv or uv.lock. " +
                                    "Android packages are managed natively by this tool",
                            )
                        )
                        else -> ToolJson.error(
                            "unknown or missing action '${action ?: ""}': use list, info, " +
                                "record, doctor, install, uninstall, gc or status"
                        )
                    }
                } catch (e: PmException) {
                    ToolJson.error(PmErrors.installError("pm", e.message ?: "package operation failed"))
                } catch (e: Exception) {
                    ToolJson.error(
                        PmErrors.installError(
                            "pm",
                            "unexpected failure: ${e.message ?: e.javaClass.simpleName}"
                        )
                    )
                }
            }

        private fun listResult(includeSystem: Boolean): String {
            val facts = factsStore.facts()
            val packages = gateway.listPackages()
                .filter { includeSystem || !it.isSystem }
                .sortedBy { it.packageName }
            return ToolJson.ok {
                put("count", packages.size)
                put("packages", buildJsonArray {
                    for (info in packages) {
                        add(buildJsonObject {
                            put("package", info.packageName)
                            put("version_name", info.versionName?.let { JsonPrimitive(it) } ?: JsonNull)
                            put("version_code", info.versionCode)
                            put("system", info.isSystem)
                            put(
                                "signature_sha256",
                                info.signatureSha256?.let { JsonPrimitive(it) } ?: JsonNull
                            )
                            put("recorded", facts.containsKey(info.packageName))
                        })
                    }
                })
            }
        }

        private fun infoResult(packageName: String?): String {
            if (packageName.isNullOrBlank()) {
                return ToolJson.error("package is required for action=info")
            }
            val info = gateway.packageInfo(packageName)
                ?: return ToolJson.error(
                    PmErrors.installError(packageName, "package is not installed")
                )
            val fact = factsStore.fact(packageName)
            return ToolJson.ok {
                put("package", info.packageName)
                put("version_name", info.versionName?.let { JsonPrimitive(it) } ?: JsonNull)
                put("version_code", info.versionCode)
                put("first_install_time", info.firstInstallTime)
                put("last_update_time", info.lastUpdateTime)
                put("installer", info.installerPackage?.let { JsonPrimitive(it) } ?: JsonNull)
                put("system", info.isSystem)
                put("launchable", info.launchable)
                put("signature_sha256", info.signatureSha256?.let { JsonPrimitive(it) } ?: JsonNull)
                if (fact == null) {
                    put("recorded", false)
                } else {
                    put("recorded", true)
                    put(
                        "matches_recorded_fact",
                        fact.versionCode == info.versionCode &&
                            (fact.signatureSha256 == null || info.signatureSha256 == null ||
                                fact.signatureSha256 == info.signatureSha256)
                    )
                }
            }
        }

        private fun recordResult(includeSystem: Boolean): String {
            val now = clock()
            val selected = gateway.listPackages()
                .filter { includeSystem || !it.isSystem }
            factsStore.recordAll(selected.map { it.toFact(now) })
            factsStore.recordReceipt(
                PmFactsStore.Receipt("record", now, true, "recorded ${selected.size} packages")
            )
            return ToolJson.ok {
                put("recorded", selected.size)
                put("include_system", includeSystem)
            }
        }

        private fun doctorResult(): String {
            val facts = factsStore.facts()
            if (facts.isEmpty()) {
                return ToolJson.ok {
                    put("bad", 0)
                    put("lines", buildJsonArray { })
                    put(
                        "note",
                        "no recorded facts yet: run the pm tool with action=record first " +
                            "(doctor checks installed packages against recorded facts)"
                    )
                }
            }
            val installed = gateway.listPackages().associateBy { it.packageName }
            val rows = PmDoctor.check(facts, installed)
            val bad = rows.count { it.bad }
            val unrecorded = installed.values.count { !it.isSystem && !facts.containsKey(it.packageName) }
            return ToolJson.ok {
                put("bad", bad)
                put("checked", rows.size)
                put("unrecorded_user_packages", unrecorded)
                put("lines", buildJsonArray {
                    for (row in rows) add(JsonPrimitive(row.line))
                })
            }
        }

        private fun installResult(path: String?, expectedPackage: String?): String {
            if (path.isNullOrBlank()) {
                return ToolJson.error("path is required for action=install")
            }
            val apk = resolveSandboxFile(path)
                ?: return ToolJson.error(
                    PmErrors.installError(
                        "pm",
                        "apk path is outside the app sandbox: $path",
                        "put the APK in the app files or cache dir first",
                    )
                )
            if (!apk.isFile) {
                return ToolJson.error(PmErrors.installError("pm", "apk file not found: $path"))
            }
            if (!apk.name.lowercase().endsWith(".apk")) {
                return ToolJson.error(PmErrors.installError("pm", "not an .apk file: ${apk.name}"))
            }
            if (!gateway.canRequestInstalls()) {
                return ToolJson.error(
                    PmErrors.installError(
                        "pm",
                        "the app is not allowed to request package installs",
                        "allow 'install unknown apps' for this app in system settings, then retry",
                    )
                )
            }
            val archive = gateway.readArchive(apk)
                ?: return ToolJson.error(
                    PmErrors.installError("pm", "cannot read a valid APK at: $path")
                )
            if (!expectedPackage.isNullOrBlank() && expectedPackage != archive.packageName) {
                return ToolJson.error(
                    PmErrors.installError(
                        archive.packageName,
                        "package name mismatch: expected $expectedPackage, APK is ${archive.packageName}",
                    )
                )
            }
            val existing = gateway.packageInfo(archive.packageName)
            if (existing != null) {
                if (archive.versionCode < existing.versionCode) {
                    return ToolJson.error(
                        PmErrors.installError(
                            archive.packageName,
                            "downgrade refused: installed version ${existing.versionCode} " +
                                "is newer than the APK's ${archive.versionCode}",
                        )
                    )
                }
                if (existing.signatureSha256 != null && archive.signatureSha256 != null &&
                    existing.signatureSha256 != archive.signatureSha256
                ) {
                    return ToolJson.error(
                        PmErrors.installError(
                            archive.packageName,
                            "signing certificate does not match the installed package; " +
                                "Android would reject this update",
                        )
                    )
                }
            }
            val sessionId = gateway.startInstallSession(apk)
            factsStore.recordReceipt(
                PmFactsStore.Receipt(
                    "install", clock(), true,
                    "${archive.packageName} session $sessionId awaiting user confirmation",
                )
            )
            return ToolJson.ok {
                put("status", "awaiting_user_confirmation")
                put("session_id", sessionId)
                put("package", archive.packageName)
                put("version_name", archive.versionName?.let { JsonPrimitive(it) } ?: JsonNull)
                put("version_code", archive.versionCode)
                put("update", existing != null)
                put(
                    "note",
                    "the APK is staged in a PackageInstaller session; Android will ask the " +
                        "user to confirm. The package is NOT installed until the user accepts."
                )
            }
        }

        private fun uninstallResult(packageName: String?): String {
            if (packageName.isNullOrBlank()) {
                return ToolJson.error("package is required for action=uninstall")
            }
            if (packageName == gateway.selfPackageName()) {
                return ToolJson.error(
                    PmErrors.installError(
                        packageName,
                        "pm cannot uninstall the app itself",
                        "uninstall the app from system settings if you really mean it",
                    )
                )
            }
            val info = gateway.packageInfo(packageName)
                ?: return ToolJson.error(
                    PmErrors.installError(packageName, "package is not installed")
                )
            if (info.isSystem) {
                return ToolJson.error(
                    PmErrors.installError(
                        packageName,
                        "system packages cannot be uninstalled by an app",
                    )
                )
            }
            gateway.requestUninstall(packageName)
            factsStore.recordReceipt(
                PmFactsStore.Receipt(
                    "uninstall", clock(), true, "$packageName awaiting user confirmation"
                )
            )
            return ToolJson.ok {
                put("status", "awaiting_user_confirmation")
                put("package", packageName)
                put(
                    "note",
                    "Android will ask the user to confirm; the package is NOT removed " +
                        "until the user accepts."
                )
            }
        }

        private fun gcResult(): String {
            var freed = 0L
            for (dir in cacheDirs) freed += deleteRecursivelyCounting(dir)
            val installedNames = gateway.listPackages().map { it.packageName }.toSet()
            val removedFacts = factsStore.retain(installedNames)
            factsStore.recordReceipt(
                PmFactsStore.Receipt(
                    "gc", clock(), true, "freed $freed bytes, removed $removedFacts stale facts"
                )
            )
            return ToolJson.ok {
                put("freed_bytes", freed)
                put("removed_facts", removedFacts)
            }
        }

        private fun statusResult(): String {
            val selfName = gateway.selfPackageName()
            val self = gateway.packageInfo(selfName)
            val receipt = factsStore.latestReceipt()
            return ToolJson.ok {
                put("package", selfName)
                put("version_name", self?.versionName?.let { JsonPrimitive(it) } ?: JsonNull)
                put("version_code", self?.versionCode ?: 0L)
                put(
                    "signature_sha256",
                    self?.signatureSha256?.let { JsonPrimitive(it) } ?: JsonNull
                )
                put("recorded_packages", factsStore.facts().size)
                if (receipt == null) {
                    put(
                        "receipt",
                        "no pm receipt yet (no package operation has run)"
                    )
                } else {
                    put("receipt", buildJsonObject {
                        put("action", receipt.action)
                        put("at", receipt.atEpochMs)
                        put("ok", receipt.ok)
                        put("detail", receipt.detail)
                    })
                }
            }
        }

        /** Sandbox ke andar ka file banao; bahar ka path mile toh null. */
        private fun resolveSandboxFile(path: String): File? {
            val raw = File(path)
            val candidate = if (raw.isAbsolute) {
                raw
            } else {
                File(sandboxRoots.first(), path)
            }
            val canon = try {
                candidate.canonicalFile
            } catch (e: Exception) {
                return null
            }
            for (root in sandboxRoots) {
                val rootCanon = try {
                    root.canonicalFile
                } catch (e: Exception) {
                    continue
                }
                if (canon.path == rootCanon.path ||
                    canon.path.startsWith(rootCanon.path + File.separator)
                ) {
                    return canon
                }
            }
            return null
        }

        /** Cache dir ke andar ki files hatao; kitne bytes bache, gin kar lautao. */
        private fun deleteRecursivelyCounting(dir: File): Long {
            if (!dir.exists()) return 0L
            var freed = 0L
            val children = dir.listFiles() ?: return 0L
            for (child in children) {
                freed += if (child.isDirectory) {
                    val inner = deleteRecursivelyCounting(child)
                    // Khaali ho gaya updir bhi jaata hai — asal gc bhi
                    // store ki khaali entries nahi chhodta.
                    child.delete()
                    inner
                } else {
                    val size = child.length()
                    if (child.delete()) size else 0L
                }
            }
            return freed
        }

        private fun PmPackageInfo.toFact(now: Long): PmFact = PmFact(
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            signatureSha256 = signatureSha256,
            recordedAt = now,
        )
    }

    /** Registry me darj karne ke liye saare tools (abhi ek hi hai). */
    fun all(): List<ToolHandler> = listOf(pmTool)
}
