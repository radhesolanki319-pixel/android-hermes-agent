package com.hermes.agent.tools

import java.security.MessageDigest

/**
 * Self-update system ka Android roop — PARITY_LIST §15: "Self-update system".
 *
 * Asal roop: `hermes update` (`hermes_cli/subcommands/update.py` — sirf CLI
 * parser + flags; asal flow git/docker/nix se update karta hai) aur
 * `hermes_cli/release_channels.py` (channel naam validation).
 *
 * Asal niyam (yaha bhi):
 * - Channel naam: `[a-z0-9]+(?:-[a-z0-9]+)*`, max 32 chars, reserved
 *   (con/prn/aux/nul/com1-9/lpt1-9) nahi — `validate_name` akshar-ba-akshar.
 * - Channels: `stable`/`canary` published releases dekhte hain, `main`
 *   branch tip dekhta hai; source installs published build ka exact commit
 *   checkout karte hain.
 * - Flags: `--check` (sirf jaanch), `--plan` (sirf plan dikhao), `--backup`
 *   (full pre-update backup force), `--no-backup` (saare pre-update backup
 *   skip), `--yes` (bina prompt ke), `--branch` (doosri branch).
 *
 * Android badlav (git/uv/nix phone par hai hi nahi):
 * - Update GitHub Releases se aata hai: repo
 *   `radhesolanki319-pixel/android-hermes-agent` ka latest release, APK
 *   asset download + SHA-256 verify + PackageInstaller se install.
 * - Is repo ke release tags `build-<run_number>` hote hain (CI workflow),
 *   isliye version compare do roop jaanta hai: semver (`1.2.3`, optional
 *   `v` prefix, pre-release, build metadata) aur build tags (`build-N`).
 *   Installed build number app ko pata hona chahiye (pehli run par
 *   "Unknown" — manual check; uske baad last-seen build track hota hai).
 * - `--plan` install kind `apk` batata hai; restart sirf app ka hota hai
 *   (gateway/app ek hi process me hain).
 * - Pre-update backup default QUICK snapshot hai (`updates.pre_update_backup`
 *   jaisa); `--backup` FULL zip force karta hai, `--no-backup` sab skip.
 * - Koi API key nahi — public repo ke releases bina auth ke padhe jate hain.
 */
object SelfUpdate {

    const val REPO_OWNER: String = "radhesolanki319-pixel"
    const val REPO_NAME: String = "android-hermes-agent"
    const val GITHUB_API_BASE: String = "https://api.github.com"

    // ── release_channels.validate_name (akshar-ba-akshar) ──────────────────

    private val reservedChannelNames: Set<String> = setOf(
        "con", "prn", "aux", "nul",
    ) + (1..9).map { "com$it" } + (1..9).map { "lpt$it" }

    private val channelNameRegex = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

    /** Channel naam valid hai ya nahi — galat naam par `false` (asal `ChannelError`). */
    fun isValidChannelName(value: String?): Boolean {
        if (value == null) return false
        if (!channelNameRegex.matches(value)) return false
        if (value.length > 32 || value in reservedChannelNames) return false
        return true
    }

    enum class UpdateChannel { STABLE, CANARY, MAIN, CUSTOM }

    /** `--channel` value se channel — `stable`/`canary`/`main` jaane-pehchane, baaki validated custom. */
    fun parseChannel(value: String?): Pair<UpdateChannel, String?> {
        return when (value?.lowercase()) {
            null, "stable" -> UpdateChannel.STABLE to "stable"
            "canary" -> UpdateChannel.CANARY to "canary"
            "main" -> UpdateChannel.MAIN to "main"
            else -> if (isValidChannelName(value)) UpdateChannel.CUSTOM to value else UpdateChannel.STABLE to null
        }
    }

    /** Releases API URL — stable: latest; canary/custom: list (pehla prerelease/stable); main: N/A. */
    fun releasesApiUrl(channel: UpdateChannel, owner: String = REPO_OWNER, repo: String = REPO_NAME): String? {
        return when (channel) {
            UpdateChannel.STABLE -> "$GITHUB_API_BASE/repos/$owner/$repo/releases/latest"
            UpdateChannel.CANARY, UpdateChannel.CUSTOM -> "$GITHUB_API_BASE/repos/$owner/$repo/releases"
            UpdateChannel.MAIN -> null // branch tip — Android build par lagu nahi
        }
    }

    // ── Semver ─────────────────────────────────────────────────────────────

    data class SemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: List<String> = emptyList(),
        val build: String? = null,
    ) : Comparable<SemVer> {
        override fun compareTo(other: SemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            // Pre-release: na hona > hona; khaali < bhara.
            if (preRelease.isEmpty() && other.preRelease.isEmpty()) return 0
            if (preRelease.isEmpty()) return 1
            if (other.preRelease.isEmpty()) return -1
            val len = minOf(preRelease.size, other.preRelease.size)
            for (i in 0 until len) {
                val a = preRelease[i]
                val b = other.preRelease[i]
                if (a == b) continue
                val aNum = a.toIntOrNull()
                val bNum = b.toIntOrNull()
                if (aNum != null && bNum != null) return aNum.compareTo(bNum)
                if (aNum != null) return -1 // numeric < alphanumeric
                if (bNum != null) return 1
                return if (a < b) -1 else 1
            }
            return preRelease.size.compareTo(other.preRelease.size)
        }

        override fun toString(): String {
            val base = "$major.$minor.$patch"
            val pre = if (preRelease.isNotEmpty()) "-${preRelease.joinToString(".")}" else ""
            val b = if (build != null) "+$build" else ""
            return base + pre + b
        }
    }

    private val semVerRegex = Regex(
        """^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?$""",
    )

    /** `1.2.3`, `v1.2.3-rc.1+build.5` jaisa; galat format par null. Build metadata compare me nahi aati. */
    fun parseSemVer(text: String?): SemVer? {
        if (text == null) return null
        val m = semVerRegex.matchEntire(text.trim()) ?: return null
        val pre = m.groupValues[4]
        if (pre.isNotEmpty()) {
            // Numeric pre-release identifiers me leading zero mana hai (semver §11).
            for (id in pre.split(".")) {
                if (id.isEmpty()) return null
                if (id.all { it.isDigit() } && id.length > 1 && id.startsWith("0")) return null
            }
        }
        return SemVer(
            major = m.groupValues[1].toInt(),
            minor = m.groupValues[2].toInt(),
            patch = m.groupValues[3].toInt(),
            preRelease = if (pre.isEmpty()) emptyList() else pre.split("."),
            build = m.groupValues[5].ifEmpty { null },
        )
    }

    /** Semver compare — -1/0/1; koi side parse na ho toh null. */
    fun compareSemVer(a: String?, b: String?): Int? {
        val va = parseSemVer(a) ?: return null
        val vb = parseSemVer(b) ?: return null
        return va.compareTo(vb)
    }

    // ── build-N tags (is repo ki CI releases) ──────────────────────────────

    private val buildTagRegex = Regex("""^build-(\d+)$""")

    /** `build-48371` -> 48371; baaki par null. */
    fun parseBuildNumber(tag: String?): Int? {
        if (tag == null) return null
        return buildTagRegex.matchEntire(tag.trim())?.groupValues?.get(1)?.toIntOrNull()
    }

    // ── Update decision ────────────────────────────────────────────────────

    data class InstalledVersion(val versionName: String?, val buildNumber: Int?)

    enum class UpdateDecision { UP_TO_DATE, AVAILABLE, UNKNOWN, MAIN_CHANNEL_UNSUPPORTED }

    data class UpdateCheck(
        val decision: UpdateDecision,
        val latestTag: String,
        val reason: String,
    )

    /**
     * Latest release tag se faisla:
     * - tag `build-N` aur installed build pata ho toh numeric compare;
     * - tag semver aur installed versionName semver ho toh semver compare;
     * - warna UNKNOWN (manual check — pehli run par yahi hota hai).
     */
    fun decideUpdate(installed: InstalledVersion, latestTag: String, channel: UpdateChannel): UpdateCheck {
        if (channel == UpdateChannel.MAIN) {
            return UpdateCheck(
                UpdateDecision.MAIN_CHANNEL_UNSUPPORTED,
                latestTag,
                "main channel tracks the branch tip — not installable as an APK",
            )
        }
        val latestBuild = parseBuildNumber(latestTag)
        if (latestBuild != null) {
            val installedBuild = installed.buildNumber
            if (installedBuild == null) {
                return UpdateCheck(
                    UpdateDecision.UNKNOWN,
                    latestTag,
                    "installed build number unknown — record it after the first check",
                )
            }
            return if (latestBuild > installedBuild) {
                UpdateCheck(UpdateDecision.AVAILABLE, latestTag, "build $latestBuild > installed build $installedBuild")
            } else {
                UpdateCheck(UpdateDecision.UP_TO_DATE, latestTag, "installed build $installedBuild is current")
            }
        }
        val cmp = compareSemVer(installed.versionName, latestTag)
        if (cmp == null) {
            return UpdateCheck(
                UpdateDecision.UNKNOWN,
                latestTag,
                "cannot compare installed '${installed.versionName}' with tag '$latestTag'",
            )
        }
        return if (cmp < 0) {
            UpdateCheck(UpdateDecision.AVAILABLE, latestTag, "version $latestTag > installed ${installed.versionName}")
        } else {
            UpdateCheck(UpdateDecision.UP_TO_DATE, latestTag, "installed ${installed.versionName} is current")
        }
    }

    // ── Release asset selection ────────────────────────────────────────────

    data class ReleaseAsset(val name: String, val size: Long, val downloadUrl: String)

    /**
     * APK asset chuno: pehle device ABI (priority order) naam me ho; phir
     * `universal`; phir pehla `.apk`. Koi `.apk` nahi toh null.
     */
    fun selectApkAsset(assets: List<ReleaseAsset>, deviceAbis: List<String>): ReleaseAsset? {
        val apks = assets.filter { it.name.lowercase().endsWith(".apk") }
        if (apks.isEmpty()) return null
        for (abi in deviceAbis) {
            val hit = apks.firstOrNull { abi.lowercase() in it.name.lowercase() }
            if (hit != null) return hit
        }
        val universal = apks.firstOrNull { "universal" in it.name.lowercase() }
        if (universal != null) return universal
        return apks.first()
    }

    // ── Checksum ───────────────────────────────────────────────────────────

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }

    /** Expected hex (case-insensitive, aas-paas whitespace saaf) se milao. */
    fun verifyChecksum(bytes: ByteArray, expectedHex: String?): Boolean {
        if (expectedHex == null) return false
        return sha256Hex(bytes).equals(expectedHex.trim().lowercase(), ignoreCase = true)
    }

    // ── Pre-update backup mode (--backup / --no-backup) ────────────────────

    enum class PreUpdateBackup { NONE, QUICK, FULL }

    /** `--no-backup` sab skip; `--backup` FULL force; warna config default (QUICK). */
    fun preUpdateBackupMode(noBackup: Boolean, forceBackup: Boolean, configDefault: PreUpdateBackup = PreUpdateBackup.QUICK): PreUpdateBackup {
        if (noBackup) return PreUpdateBackup.NONE
        if (forceBackup) return PreUpdateBackup.FULL
        return configDefault
    }

    // ── Update state machine ───────────────────────────────────────────────

    enum class UpdateState { IDLE, CHECKING, AVAILABLE, DOWNLOADING, READY, INSTALLING, DONE, FAILED }

    enum class UpdateEvent { START_CHECK, FOUND_UPDATE, NO_UPDATE, CHECK_FAILED, START_DOWNLOAD, DOWNLOAD_DONE, DOWNLOAD_FAILED, START_INSTALL, INSTALL_DONE, INSTALL_FAILED, RESET }

    /** Guarded transitions — galat transition par state nahi badalta, reason milta hai. */
    fun transition(state: UpdateState, event: UpdateEvent): Pair<UpdateState, String?> {
        val next: UpdateState? = when (state to event) {
            UpdateState.IDLE to UpdateEvent.START_CHECK -> UpdateState.CHECKING
            UpdateState.CHECKING to UpdateEvent.FOUND_UPDATE -> UpdateState.AVAILABLE
            UpdateState.CHECKING to UpdateEvent.NO_UPDATE -> UpdateState.IDLE
            UpdateState.CHECKING to UpdateEvent.CHECK_FAILED -> UpdateState.FAILED
            UpdateState.AVAILABLE to UpdateEvent.START_DOWNLOAD -> UpdateState.DOWNLOADING
            UpdateState.AVAILABLE to UpdateEvent.RESET -> UpdateState.IDLE
            UpdateState.DOWNLOADING to UpdateEvent.DOWNLOAD_DONE -> UpdateState.READY
            UpdateState.DOWNLOADING to UpdateEvent.DOWNLOAD_FAILED -> UpdateState.FAILED
            UpdateState.READY to UpdateEvent.START_INSTALL -> UpdateState.INSTALLING
            UpdateState.READY to UpdateEvent.RESET -> UpdateState.IDLE
            UpdateState.INSTALLING to UpdateEvent.INSTALL_DONE -> UpdateState.DONE
            UpdateState.INSTALLING to UpdateEvent.INSTALL_FAILED -> UpdateState.FAILED
            UpdateState.FAILED to UpdateEvent.RESET -> UpdateState.IDLE
            UpdateState.FAILED to UpdateEvent.START_CHECK -> UpdateState.CHECKING
            UpdateState.DONE to UpdateEvent.RESET -> UpdateState.IDLE
            else -> null
        }
        return if (next != null) next to null
        else state to "illegal transition: $state + $event"
    }

    // ── --plan output ──────────────────────────────────────────────────────

    data class UpdatePlan(
        val channel: String,
        val installKind: String = "apk",
        val current: String,
        val latest: String,
        val backupMode: PreUpdateBackup,
        val restartNote: String = "app restarts itself after install (gateway runs in-process)",
    ) {
        fun describe(): String {
            val lines = mutableListOf<String>()
            lines.add("Update plan (channel=$channel, install kind=$installKind):")
            lines.add("  current: $current")
            lines.add("  latest:  $latest")
            lines.add("  pre-update backup: ${backupMode.name.lowercase()}")
            lines.add("  restart: $restartNote")
            return lines.joinToString("\n")
        }
    }
}
