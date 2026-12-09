package com.hermes.agent.gateway

import android.util.Log
import com.hermes.agent.profiles.ProfileRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Profile routes (§8 multiplex ka sandesh-routing hissa) —
 * `gateway.profile_routes` (config.yaml).
 *
 * Asal roop: `gateway/profile_routing.py`. Platform se aaye sandesh
 * (Telegram/Discord/...) ko kis profile me chalana hai, yeh isse tay
 * hota hai — HTTP `/p/<profile>/` multiplex ka saathi, uska hissa
 * nahi (`gateway/MultiplexProfiles.kt` dekho).
 *
 * Niyam (asal ke shabd-shah):
 * - Matching conjunctive hai — route ke saare discriminator milne
 *   chahiye (platform + bot_profile + user/thread/chat/guild).
 * - Specificity: user_id 16, thread_id 8, chat_id 4, guild_id 2 —
 *   sabse specific route pehle (list most-specific-first sort hoti hai).
 * - `chat_id` channel se seedha milta hai, ya thread/forum post ke
 *   `parent_chat_id` se.
 * - `bot_profile` None matlab default profile ka shared bot; route
 *   sirf us bot ke paas aaye sandesh par laagu hota hai.
 * - Telegram DM me `chat_id == user_id` hota hai har bot ke liye —
 *   isiliye `bot_profile` ki jaanch bina route galat bot ki DM ko
 *   doosre profile me bhej deta (asal #104933).
 *
 * Android roop / kami:
 * - WhatsApp alias matching (number/JID/LID ek pehchan) nahi hai —
 *   native me WhatsApp identity module abhi nahi bana; exact +
 *   parent match chalte hain, alias wali shakha `false` deti hai
 *   (group/broadcast JID asal me bhi exact-only hain).
 * - Route ke liye profile naam `ProfileRegistry` se normalize +
 *   validate hota hai (asal `normalize/validate_profile_name`);
 *   galat naam wala route load-time par chhoot jata hai, kabhi
 *   path traversal nahi karta.
 */

private const val TAG = "ProfileRoutes"

/**
 * Ek routing niyam — platform ke scope ko profile se jodta hai.
 * Asal `ProfileRoute` (frozen dataclass) ka roop.
 */
data class ProfileRoute(
    val name: String,
    val platform: String,
    val profile: String,
    val guildId: String? = null,
    val chatId: String? = null,
    val threadId: String? = null,
    val enabled: Boolean = true,
    /** None = default profile ka bot (asal `_bot_profile_key`). */
    val botProfile: String? = null,
    val userId: String? = null
) {
    /** Zyada value = zyada specific match (asal `specificity`). */
    val specificity: Int
        get() = 2 * (if (guildId != null) 1 else 0) +
            4 * (if (chatId != null) 1 else 0) +
            8 * (if (threadId != null) 1 else 0) +
            16 * (if (userId != null) 1 else 0)

    /**
     * Kya yeh route is sandesh par laagu hota hai — har discriminator
     * jo route ne likha hai, woh milna chahiye (AND).
     */
    fun matches(
        platform: String,
        guildId: String? = null,
        chatId: String? = null,
        threadId: String? = null,
        parentChatId: String? = null,
        adapterProfile: String? = null,
        userId: String? = null
    ): Boolean {
        if (!enabled || this.platform != platform) return false
        if (botProfileKey(botProfile) != botProfileKey(adapterProfile)) return false
        // Dhyaan: parameter (aaya hua id) property (route ka id) ko
        // chhupa deta hai — route wale ke liye `this.` zaroori hai.
        if (this.userId != null && (this.userId.isBlank() || this.userId != userId)) return false
        if (this.threadId != null && this.threadId != threadId) return false
        if (this.chatId != null &&
            this.chatId != chatId && this.chatId != parentChatId &&
            !whatsappUserChatIdsMatch(platform, this.chatId, chatId) &&
            !whatsappUserChatIdsMatch(platform, this.chatId, parentChatId)
        ) return false
        if (this.guildId != null && this.guildId != guildId) return false
        return true
    }
}

/**
 * `None` default profile ke liye, warna profile naam — asal
 * `_bot_profile_key` (default case-insensitive `default` bhi None).
 */
fun botProfileKey(name: String?): String? {
    val stripped = (name ?: "").trim()
    if (stripped.isEmpty() || stripped.equals(ProfileRegistry.DEFAULT_PROFILE, ignoreCase = true)) {
        return null
    }
    return stripped
}

private val WHATSAPP_IDENTITY_PLATFORMS = setOf("whatsapp", "whatsapp_cloud")
private val WHATSAPP_NON_USER_SUFFIXES = listOf("@g.us", "@broadcast", "@newsletter")

/** Group/broadcast/newsletter JID — sender ki pehchan nahi (asal). */
fun isWhatsappNonUserChat(chatId: String?): Boolean {
    if (chatId.isNullOrBlank()) return false
    val lower = chatId.trim().lowercase()
    return WHATSAPP_NON_USER_SUFFIXES.any { lower.endsWith(it) }
}

/**
 * Do WhatsApp *user* chat_id ek hi vyakti hain ya nahi — asal
 * `_whatsapp_user_chat_ids_match`. Native me alias expansion
 * (`expand_whatsapp_aliases`: bare number/JID/LID ek karna) abhi
 * nahi hai, isliye yeh shakha `false` deti hai — exact match upar
 * wale `matches` me pehle hi ho chuka hota hai. Jab WhatsApp
 * identity module banega, yahi function bharega.
 */
fun whatsappUserChatIdsMatch(platform: String, left: String?, right: String?): Boolean {
    if ((platform).trim().lowercase() !in WHATSAPP_IDENTITY_PLATFORMS) return false
    if (left.isNullOrBlank() || right.isNullOrBlank()) return false
    if (isWhatsappNonUserChat(left) || isWhatsappNonUserChat(right)) return false
    // Alias expansion pending — exact match hi kaafi nahi yaha (matches
    // use pehle hi kar chuka hai), isliye false.
    return false
}

/**
 * Route discriminator ko string banao — asal `_coerce_route_id`.
 * YAML me bina quote wala numeric id `int` aata hai, jabki session
 * fields `str` hote hain. Sirf `int` (bool nahi) coerce hota hai;
 * float/bool load-time warning ke saath stringify hote hain (kabhi
 * match nahi karenge — asal #86470).
 */
fun coerceRouteId(value: JsonElement?): String? {
    // Null = discriminator maujood hi nahi (asal: None wapas).
    if (value == null || value is JsonNull) return null
    // Object/array kabhi id nahi — warning ke saath stringify karo
    // (asal: str(value)); yeh kabhi inbound id se milega nahi, par
    // constraint rehta hai (null karna use hata deta — galat hota).
    if (value is JsonObject || value is JsonArray) {
        Log.w(TAG, "Profile route discriminator '$value' can never match an inbound id — quote it in config.yaml.")
        return value.toString()
    }
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString) return primitive.content
    if (primitive.intOrNull != null) return primitive.intOrNull.toString()
    Log.w(
        TAG,
        "Profile route discriminator '${primitive.content}' (type " +
            "${if (primitive.booleanOrNull != null) "bool" else "number"}) can never match an " +
            "inbound id — quote it in config.yaml."
    )
    return primitive.content
}

/**
 * `gateway.profile_routes` parse karo — most-specific-first sort ke
 * saath (asal `parse_profile_routes`). Galat entry load-time par
 * warning ke saath chhoot jati hai, kabhi crash nahi.
 */
fun parseProfileRoutes(raw: JsonArray, registry: ProfileRegistry): List<ProfileRoute> {
    val routes = ArrayList<ProfileRoute>()
    for (entry in raw) {
        val obj = runCatching { entry.jsonObject }.getOrNull() ?: continue
        val name = obj["name"]?.jsonPrimitive?.content ?: ""
        val platform = obj["platform"]?.jsonPrimitive?.content ?: ""
        val rawProfile = obj["profile"]?.jsonPrimitive?.content ?: ""
        if (platform.isBlank() || rawProfile.isBlank()) {
            Log.w(TAG, "Skipping profile route $name: missing platform or profile")
            continue
        }
        val profile = try {
            registry.canonicalValidName(rawProfile)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Skipping profile route $name: invalid profile name '$rawProfile'")
            continue
        }
        val hasUserId = "user_id" in obj
        val userId = coerceRouteId(obj["user_id"])
        if (hasUserId && userId.isNullOrBlank()) {
            Log.w(TAG, "Skipping profile route $name: user_id cannot be null or empty")
            continue
        }
        val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val botProfile = botProfileKey(obj["bot_profile"]?.jsonPrimitive?.content)
        routes.add(
            ProfileRoute(
                name = name,
                platform = platform,
                profile = profile,
                guildId = coerceRouteId(obj["guild_id"]),
                chatId = coerceRouteId(obj["chat_id"]),
                threadId = coerceRouteId(obj["thread_id"]),
                userId = userId,
                enabled = enabled,
                botProfile = botProfile
            )
        )
    }
    routes.sortByDescending { it.specificity }
    return routes
}

/**
 * Pehla (sabse specific) matching route, ya null — asal
 * `match_profile_route`.
 */
fun matchProfileRoute(
    routes: List<ProfileRoute>,
    platform: String,
    guildId: String? = null,
    chatId: String? = null,
    threadId: String? = null,
    parentChatId: String? = null,
    adapterProfile: String? = null,
    userId: String? = null
): ProfileRoute? {
    for (route in routes) {
        if (route.matches(
                platform,
                guildId = guildId,
                chatId = chatId,
                threadId = threadId,
                parentChatId = parentChatId,
                adapterProfile = adapterProfile,
                userId = userId
            )
        ) {
            return route
        }
    }
    return null
}
