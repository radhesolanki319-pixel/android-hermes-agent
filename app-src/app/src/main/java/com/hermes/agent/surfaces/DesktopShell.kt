package com.hermes.agent.surfaces

/**
 * Desktop app (Electron) ke shell wale kaam ka Android dil —
 * PARITY_LIST §11 (Desktop app `apps/desktop`).
 *
 * Asal Electron shell (`apps/desktop/electron/`) yeh sambhalta
 * hai: ek hi instance chale (singleton lock — `singleton-lock.ts`),
 * backend process ko jinda rakhna aur uski sehat dekhna
 * (`backend-health.ts`, `local-backend-lifecycle.ts`), update
 * ki jaanch aur lagana (`app-updater.ts`, `update-gate.ts` —
 * lagane se pehle chal raha kaam rukne ka intezaar), tray,
 * notifications, window ki halat.
 *
 * Android roop me "shell" app khud hai: Activity hi window hai,
 * HermesService (foreground service) hi tray/background ki
 * maujudgi hai, aur update SelfUpdate (§15, GitHub Releases +
 * PackageInstaller, user ke haath se pakka hota hai) se aata
 * hai. Yaha un hisso ki woh mashin hai jo platform se alag
 * parikhi ja sakti hai: single-instance ka daava (heartbeat ke
 * saath, bhoora padne par kabza) aur update ki halat-mashin.
 * Tray/window jaise hisse registry me saaf darj hain
 * ([SurfaceRegistry]).
 */

/** Shell ki halat rakhne wala chhota store — seam. */
interface ShellStateStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

class InMemoryShellStateStore : ShellStateStore {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

sealed interface InstanceClaim {
    /** Daava mil gaya (naya, ya apna hi purana). */
    object Claimed : InstanceClaim

    /** Doosra instance jinda hai — use aage lao, khud band ho. */
    data class FocusExisting(val ownerId: String, val heartbeatAgeMillis: Long) : InstanceClaim

    /** Purana instance mar chuka tha (heartbeat bhoora) — kabza liya. */
    data class TookOverStale(val previousOwnerId: String) : InstanceClaim
}

/**
 * Single-instance guard — Electron ke singleton lock ka
 * Android roop. Ek malik ek samay par; malik heartbeat deta
 * rehta hai; heartbeat [ttlMillis] se purana ho toh instance
 * mara mana jata hai aur naya daava chal jata hai (asal
 * desktop ki backend-claim/stale-reap wali soch).
 */
class ShellInstanceGuard(
    private val store: ShellStateStore,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS
) {
    fun acquire(ownerId: String, nowMillis: Long): InstanceClaim {
        val owner = store.get(KEY_OWNER)
        val heartbeat = store.get(KEY_HEARTBEAT)?.toLongOrNull()
        if (owner == null || heartbeat == null) {
            claim(ownerId, nowMillis)
            return InstanceClaim.Claimed
        }
        if (owner == ownerId) {
            store.put(KEY_HEARTBEAT, nowMillis.toString())
            return InstanceClaim.Claimed
        }
        val age = nowMillis - heartbeat
        if (age > ttlMillis) {
            claim(ownerId, nowMillis)
            return InstanceClaim.TookOverStale(owner)
        }
        return InstanceClaim.FocusExisting(owner, age)
    }

    /** Malik apni jinda hone ki khabar taza kare. */
    fun heartbeat(ownerId: String, nowMillis: Long): Boolean {
        if (store.get(KEY_OWNER) != ownerId) return false
        store.put(KEY_HEARTBEAT, nowMillis.toString())
        return true
    }

    /** Malik saaf band ho toh daava chhodo. */
    fun release(ownerId: String): Boolean {
        if (store.get(KEY_OWNER) != ownerId) return false
        store.remove(KEY_OWNER)
        store.remove(KEY_HEARTBEAT)
        return true
    }

    fun currentOwner(): String? = store.get(KEY_OWNER)

    private fun claim(ownerId: String, nowMillis: Long) {
        store.put(KEY_OWNER, ownerId)
        store.put(KEY_HEARTBEAT, nowMillis.toString())
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 30_000L
        private const val KEY_OWNER = "shell.instance.owner"
        private const val KEY_HEARTBEAT = "shell.instance.heartbeat_ms"
    }
}

/** Update ki taaza jaankari dene wala seam (wiring: SelfUpdate). */
interface ShellUpdateChecker {
    /** Sabse naya version; na mile toh null (jaanch nakam). */
    suspend fun latestVersion(): String?
}

sealed interface ShellUpdateState {
    object Idle : ShellUpdateState
    object Checking : ShellUpdateState
    object UpToDate : ShellUpdateState
    data class Available(val version: String) : ShellUpdateState
    data class Downloading(val version: String, val progressPercent: Int) : ShellUpdateState
    data class ReadyToApply(val version: String) : ShellUpdateState
    object Applying : ShellUpdateState
    data class Failed(val reason: String) : ShellUpdateState
}

/**
 * Update ki halat-mashin — Electron ke app-updater/update-gate
 * ka Android roop. Asal niyam: jaanch alag, download alag,
 * lagana alag kadam hai; lagana sirf taiyaar halat se hota hai
 * aur asal install PackageInstaller par user ke pakke haath
 * se hota hai (wiring) — yaha sirf halat aur rok-tok hai.
 *
 * [compareVersions] seam hai: wiring SelfUpdate.compareSemVer
 * dega (semver + build-N tags); natija >0 matlab doosra naya.
 */
class ShellUpdateFlow(
    private val currentVersion: String,
    private val checker: ShellUpdateChecker,
    private val compareVersions: (String, String) -> Int?
) {
    var state: ShellUpdateState = ShellUpdateState.Idle
        private set

    suspend fun check(): ShellUpdateState {
        state = ShellUpdateState.Checking
        val latest = checker.latestVersion()
        state = when {
            latest == null -> ShellUpdateState.Failed("check_failed")
            else -> {
                val cmp = compareVersions(latest, currentVersion)
                when {
                    cmp == null -> ShellUpdateState.Failed("unparseable_version")
                    cmp > 0 -> ShellUpdateState.Available(latest)
                    else -> ShellUpdateState.UpToDate
                }
            }
        }
        return state
    }

    fun onDownloadProgress(percent: Int): ShellUpdateState {
        val current = state
        if (current is ShellUpdateState.Available) {
            state = ShellUpdateState.Downloading(current.version, percent.coerceIn(0, 100))
        } else if (current is ShellUpdateState.Downloading) {
            state = ShellUpdateState.Downloading(current.version, percent.coerceIn(0, 100))
        }
        return state
    }

    fun markDownloaded(): ShellUpdateState {
        val current = state
        if (current is ShellUpdateState.Downloading) {
            state = ShellUpdateState.ReadyToApply(current.version)
        } else if (current is ShellUpdateState.Available) {
            state = ShellUpdateState.ReadyToApply(current.version)
        }
        return state
    }

    /** Lagana shuru — sirf ReadyToApply se. */
    fun beginApply(): Boolean {
        if (state !is ShellUpdateState.ReadyToApply) return false
        state = ShellUpdateState.Applying
        return true
    }

    fun reset() {
        state = ShellUpdateState.Idle
    }
}
