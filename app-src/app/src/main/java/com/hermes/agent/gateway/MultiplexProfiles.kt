package com.hermes.agent.gateway

import com.hermes.agent.profiles.ProfileRegistry
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import java.security.MessageDigest

/**
 * Multiplex profiles (§8) — ek hi gateway listener par kai profiles.
 *
 * Asal roop: `gateway/platforms/api_server.py` (prefix middleware +
 * `_http_route_table` mirrors + `_handle_profile_ingress`),
 * `gateway/platforms/shared_ingress.py` (shared-listener forwarding),
 * `gateway/profile_routing.py` (profile_routes — alag file
 * `gateway/ProfileRoutes.kt` me), `hermes_cli/profiles.py`
 * (`profiles_to_serve`, `normalize/validate_profile_name`),
 * `gateway/config.py` (`multiplex_profiles`, `PORT_BINDING_PLATFORM_VALUES`,
 * `SHARED_LISTENER_MIRROR_PLATFORMS`).
 *
 * Asal ka aakar (yahi port kiya gaya hai):
 * - Default profile ke paas EKE HTTP listener hota hai (yaha port 8642).
 * - Har native route do baar lagta hai: nanga (`/v1/...`) aur
 *   mirror (`/p/<profile>/v1/...`).
 * - Prefix middleware sabse pehle chalta hai: `/p/<profile>/` suljhata
 *   hai, request ko us profile ke scope me daalta hai, aur anjaana
 *   prefix kabhi nazarandaaz nahi karta — fail closed, 404.
 * - Multiplex band ho toh prefix sirf tab chalta hai jab woh khud isi
 *   gateway ke profile ka naam ho (self-referential); doosra naam
 *   fail closed 404.
 * - Catch-all sabse aakhir me lagta hai: `/p/<profile>/<tail>` kisi
 *   secondary profile ke shared-listener adapter (Twilio, LINE, Teams
 *   ...) ko forward hota hai; kisi adapter ke paas path nahi toh 404 —
 *   kabhi default ka adapter nahi milta.
 * - Auth profile-scoped hai: har profile ki apni API_SERVER_KEY hoti
 *   hai; naam wale profile ki key na ho toh 401 — owner ki key kabhi
 *   inherit nahi hoti (asal `_check_auth` / `_expected_api_key`).
 * - Profiles dweep hain (asal AGENTS.md: "profiles are islands on
 *   purpose") — ek profile ka data/secret doosre me kabhi nahi behta.
 *
 * Android roop:
 * - Ktor me aiohttp jaisa middleware nahi — prefix suljhana
 *   `hermesModule` ke interceptor me hota hai (auth se pehle, asal
 *   ki middleware order jaisi), aur mirrors `route("/p/{profile}")`
 *   ke neeche wahi handler dobara lagakar bante hain.
 * - Secret scope (`_profile_runtime_scope`) ka Android roop yaha nahi
 *   hai — har profile ke apne stores `ProfileRegistry` se alag hote
 *   hain (apne prefs/file dirs); request ka profile
 *   `call.requestProfile()` se milta hai, aur HermesApp per-profile
 *   DAO/store wahi se chunega (pending wiring).
 * - Shared-listener adapters abhi native me nahi hain (koi inbound-port
 *   platform adapter nahi bana) — registry khaali rehti hai aur
 *   catch-all tab tak 404 deta hai, jo asal ka wahi vyavhaar hai jab
 *   kisi adapter ke paas path nahi hota.
 * - Webhook mirrors (`/p/<profile>/webhooks/<route>`) webhook adapter
 *   ke saath aayenge (asal `gateway/platforms/webhook.py`) — us
 *   item ka hissa hain, iska nahi.
 */

// ---------------------------------------------------------------------------
// Request profile — interceptor suljhata hai, handler padhte hain
// ---------------------------------------------------------------------------

/** Ktor attributes me request ka profile naam (`default` ya naam). */
val RequestProfileKey: AttributeKey<String> = AttributeKey("hermes.requestProfile")

/**
 * Is request ka profile — interceptor ne suljhaya ho toh wahi, warna
 * `default`. Handler ko profile-scoped store chunne ka seam hai.
 */
fun ApplicationCall.requestProfile(): String =
    attributes.getOrNull(RequestProfileKey) ?: ProfileRegistry.DEFAULT_PROFILE

// ---------------------------------------------------------------------------
// Prefix suljhana — asal `_resolve_request_profile` + `_prefix_names_served_profile`
// ---------------------------------------------------------------------------

/** `/p/` prefix ka nishan. */
const val PROFILE_PREFIX = "/p/"

/** Anjaane profile par asal ka 404 sandesh (shabd-shah). */
const val UNKNOWN_PROFILE_MESSAGE = "Unknown or unconfigured profile"

/** Kisi adapter ke paas path na ho toh asal ka 404 sandesh (shabd-shah). */
const val NO_ADAPTER_MESSAGE = "No adapter serves this path for the profile"

/**
 * Prefix suljhane ka natija — asal `_resolve_request_profile` jaisa:
 * [Default] (koi prefix nahi, ya prefix khud isi gateway ka naam hai),
 * [Named] (served naam wala profile), [Rejected] (anjaana prefix -> 404).
 * `null` jaisa teesra roop nahi — fail closed ke liye alag type hai
 * (asal `_PROFILE_REJECTED` sentinel ka roop).
 */
sealed interface ResolvedProfile {
    /** Nanga rasta, ya prefix khud isi gateway ka. */
    data object Default : ResolvedProfile

    /** Served naam wala profile — request uske scope me chalegi. */
    data class Named(val name: String) : ResolvedProfile

    /** Anjaana prefix — fail closed, 404. */
    data object Rejected : ResolvedProfile

    /** Scope ke liye naam — Default par `default`. */
    val profileName: String
        get() = when (this) {
            Default -> ProfileRegistry.DEFAULT_PROFILE
            is Named -> name
            Rejected -> ProfileRegistry.DEFAULT_PROFILE
        }
}

/**
 * `/p/<segment>/...` se profile segment nikaalo — prefix na ho toh null,
 * segment khaali ho (`/p//...`) toh khaali string. Aage ki jaanch
 * [resolveRequestProfile] karta hai.
 */
fun extractProfileSegment(path: String): String? {
    if (!path.startsWith(PROFILE_PREFIX)) return null
    val rest = path.substring(PROFILE_PREFIX.length)
    val slash = rest.indexOf('/')
    return if (slash < 0) rest else rest.substring(0, slash)
}

/**
 * `/p/<profile>/...` se prefix hata kar nanga rasta do — auth aur
 * routing isi par faisla karte hain. Prefix na ho toh null.
 * `/p/<profile>` (bina tail) `/` banta hai.
 */
fun stripProfilePrefix(path: String): String? {
    val segment = extractProfileSegment(path) ?: return null
    val rest = path.substring(PROFILE_PREFIX.length + segment.length)
    return if (rest.isEmpty()) "/" else rest
}

/**
 * Asal `_resolve_request_profile` ka shuddh roop:
 * - Koi `/p/` prefix nahi -> [ResolvedProfile.Default].
 * - Segment khaali ya naam ke niyam se bahar
 *   (`^[a-z0-9][a-z0-9_-]{0,63}$`, asal `PROFILE_ID_RE`) -> [ResolvedProfile.Rejected].
 * - Multiplex band: prefix sirf tab chalta hai jab [isOwnProfile]
 *   sach ho (asal `_prefix_names_served_profile` — naam wahi profile
 *   jo yeh gateway serve karta hai); warna [ResolvedProfile.Rejected].
 * - Multiplex chaalu: naam `default` ho toh [ResolvedProfile.Default],
 *   [servedProfiles] me ho toh [ResolvedProfile.Named], warna
 *   [ResolvedProfile.Rejected].
 *
 * Fail closed: anjaana prefix kabhi nazarandaaz nahi hota — na chupchaap
 * default banata hai, na owner ka data deta hai.
 */
fun resolveRequestProfile(
    path: String,
    multiplexEnabled: Boolean,
    ownProfileName: String,
    servedProfiles: Set<String>,
    isOwnProfile: (String) -> Boolean
): ResolvedProfile {
    val segment = extractProfileSegment(path) ?: return ResolvedProfile.Default
    val name = try {
        normalizeMultiplexProfileName(segment)
    } catch (e: IllegalArgumentException) {
        return ResolvedProfile.Rejected
    }
    if (!ProfileRegistry.PROFILE_ID_REGEX.matches(name) && name != ProfileRegistry.DEFAULT_PROFILE) {
        return ResolvedProfile.Rejected
    }
    if (!multiplexEnabled) {
        return if (isOwnProfile(name)) ResolvedProfile.Default else ResolvedProfile.Rejected
    }
    if (name == ProfileRegistry.DEFAULT_PROFILE) return ResolvedProfile.Default
    return if (name in servedProfiles) ResolvedProfile.Named(name) else ResolvedProfile.Rejected
}

/**
 * Asal `normalize_profile_name` ka chhota roop (yaha registry ke bina):
 * trim + lowercase, `default` case-insensitive roop se wahi. Khaali
 * naam par [IllegalArgumentException] (asal `ValueError`).
 */
fun normalizeMultiplexProfileName(name: String): String {
    val stripped = name.trim()
    require(stripped.isNotEmpty()) { "profile name cannot be empty" }
    if (stripped.equals(ProfileRegistry.DEFAULT_PROFILE, ignoreCase = true)) {
        return ProfileRegistry.DEFAULT_PROFILE
    }
    return stripped.lowercase()
}

// ---------------------------------------------------------------------------
// Auth — asal `_expected_api_key` + `_check_auth`
// ---------------------------------------------------------------------------

/** Profile-scoped key ki kam se kam lambai (asal min_length=16). */
const val MIN_PROFILE_KEY_LENGTH = 16

/**
 * Profile-scoped key ka srot — HermesApp baad me jodega (per-profile
 * Keystore prefs; abhi koi per-profile server-key store nahi hai).
 * `null` = us profile ki koi usable key nahi (fail closed).
 */
fun interface ProfileKeyResolver {
    /** [profile] (`default` ya naam) ki usable key, ya null. */
    fun expectedKey(profile: String): String?
}

/**
 * Constant-time Bearer jaanch — asal `hmac.compare_digest` ka roop.
 * Dono taraf SHA-256 karke `MessageDigest.isEqual` se milao; seedha
 * `==` timing se key ka andaza lagne deta. Missing/khaali key par
 * turant false (asal `has_usable_secret(..., min_length=16)` ka hissa).
 */
fun verifyBearerToken(provided: String?, expected: String?): Boolean {
    if (provided.isNullOrEmpty() || expected.isNullOrEmpty()) return false
    // Asal `has_usable_secret(..., min_length=16)` — isse chhoti key
    // usable nahi (native ki apni generated key 32 ki hoti hai, par
    // profile-scoped key par asal ka 16 hi laagu hota hai).
    if (expected.length < MIN_PROFILE_KEY_LENGTH) return false
    val digest = MessageDigest.getInstance("SHA-256")
    val a = digest.digest(expected.encodeToByteArray())
    val b = digest.digest(provided.trim().encodeToByteArray())
    return MessageDigest.isEqual(a, b)
}

// ---------------------------------------------------------------------------
// Shared-listener ingress — asal `gateway/platforms/shared_ingress.py`
// ---------------------------------------------------------------------------

/**
 * Shared-listener mode wala adapter — apna port khud nahi bandhta;
 * default listener `/p/<profile>/...` usko forward karta hai (asal
 * `bind_listener` + `publish_shared_ingress`). Naya inbound-port
 * platform adapter is interface ko laagu karega.
 */
interface SharedIngressAdapter {
    /** Yeh adapter kis profile ka hai (`default` kabhi nahi). */
    val profile: String

    /** Kya yeh adapter `/<tail>` serve karta hai (asal router.resolve). */
    fun servesPath(tail: String): Boolean

    /** Forward ki hui request sambhalo — adapter ki apni jaanch/auth. */
    suspend fun handle(call: ApplicationCall)
}

/** `dispatch` ka natija — asal `dispatch_profile_ingress` ke 404 jaisa. */
sealed interface SharedIngressResult {
    /** Profile ka koi live adapter nahi — 404 `UNKNOWN_PROFILE_MESSAGE`. */
    data object UnknownProfile : SharedIngressResult

    /** Adapter hain, par kisi ke paas path nahi — 404 `NO_ADAPTER_MESSAGE`. */
    data object NoAdapter : SharedIngressResult

    /** Chuna gaya adapter — `adapter.handle(call)` chalao. */
    data class Served(val adapter: SharedIngressAdapter) : SharedIngressResult
}

/**
 * Shared-listener adapters ki registry — asal `shared_ingress_apps`
 * + `dispatch_profile_ingress` ka shuddh roop.
 * - `default`/anjaana profile -> [SharedIngressResult.UnknownProfile]:
 *   default ke port-binder apne port khud bandhte hain, aur bina live
 *   adapter wala profile kabhi doosre profile par nahi girta.
 * - Adapter aazmaane ka order registration order hai; pehla match
 *   jeetta hai (asal: 404 matlab "mera path nahi" — agla adapter;
 *   405/asli match usi ka).
 */
class SharedIngressRegistry {
    private val adapters = ArrayList<SharedIngressAdapter>()

    /** Adapter jodo (profile ke liye). */
    fun register(adapter: SharedIngressAdapter) {
        adapters.add(adapter)
    }

    /** Adapter hatao. */
    fun unregister(adapter: SharedIngressAdapter) {
        adapters.remove(adapter)
    }

    /** Kisi profile ke live adapters (default/anjaana -> khaali). */
    fun adaptersFor(profile: String): List<SharedIngressAdapter> {
        if (profile.isBlank() || profile == ProfileRegistry.DEFAULT_PROFILE) return emptyList()
        return adapters.filter { it.profile == profile }
    }

    /**
     * `/p/<profile>/<tail>` kis adapter ko jaye — asal
     * `dispatch_profile_ingress` (scope ke bina wala hissa; scope
     * interceptor pehle se laga chuka hai, isliye `scoped=True` roop).
     */
    fun dispatch(profile: String, tail: String): SharedIngressResult {
        val candidates = adaptersFor(profile)
        if (candidates.isEmpty()) return SharedIngressResult.UnknownProfile
        val normalizedTail = "/" + tail.trimStart('/')
        for (adapter in candidates) {
            if (adapter.servesPath(normalizedTail)) return SharedIngressResult.Served(adapter)
        }
        return SharedIngressResult.NoAdapter
    }
}

// ---------------------------------------------------------------------------
// Multiplex config — HermesApp isey `hermesModule` ko deta hai
// ---------------------------------------------------------------------------

/**
 * Multiplex ki poori config — ek jagah, taaki `HermesApiServer` aur
 * `hermesModule` dono wahi padhein. `null` (HermesApp ne nahi diya)
 * matlab multiplex band + aaj ka vyavhaar (koi `/p/` handling nahi).
 */
class MultiplexProfiles(
    /** `gateway.multiplex_profiles` — asal default `true`. */
    val enabled: Boolean,
    /** Is gateway ka apna profile (asal launch profile). */
    val ownProfileName: String,
    /** Serve hone wale profiles — asal `profiles_to_serve(multiplex=True)`. */
    val servedProfiles: () -> Set<String>,
    /** Prefix khud isi gateway ka naam hai ya nahi (asal `profile_matches_home`). */
    val isOwnProfile: (String) -> Boolean,
    /** Per-profile key srot — na ho toh naam wale profile fail closed 401. */
    val keyResolver: ProfileKeyResolver? = null,
    /** Shared-listener adapters ki registry. */
    val sharedIngress: SharedIngressRegistry = SharedIngressRegistry()
) {
    /** [resolveRequestProfile] ka instance roop. */
    fun resolveRequestProfile(path: String): ResolvedProfile =
        resolveRequestProfile(path, enabled, ownProfileName, servedProfiles(), isOwnProfile)

    /** [stripProfilePrefix] ka instance roop. */
    fun stripProfilePrefix(path: String): String? = stripProfilePrefix(path)

    companion object {
        /**
         * `ProfileRegistry` se banao — asal `profiles_to_serve` ka
         * Android roop: default + saare zinda naam wale profiles
         * (`listProfileNames`). Standalone/parked markers abhi native
         * me nahi hain — jab aayenge toh yahi supplier unhe chhantega
         * (asal: standalone opt-out, parked skip).
         */
        fun fromRegistry(
            registry: ProfileRegistry,
            enabled: Boolean,
            ownProfileName: String,
            keyResolver: ProfileKeyResolver? = null,
            sharedIngress: SharedIngressRegistry = SharedIngressRegistry()
        ): MultiplexProfiles {
            val own = try {
                registry.normalizeProfileName(ownProfileName)
            } catch (e: IllegalArgumentException) {
                ProfileRegistry.DEFAULT_PROFILE
            }
            return MultiplexProfiles(
                enabled = enabled,
                ownProfileName = own,
                servedProfiles = { registry.listProfileNames().toSet() },
                isOwnProfile = { name ->
                    try {
                        registry.profileDir(name) == registry.profileDir(own)
                    } catch (e: IllegalArgumentException) {
                        false
                    }
                },
                keyResolver = keyResolver,
                sharedIngress = sharedIngress
            )
        }
    }
}
