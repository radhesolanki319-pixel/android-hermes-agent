package com.hermes.agent.onboarding

import com.hermes.agent.config.HermesConfig
import kotlinx.serialization.json.JsonPrimitive

/**
 * [OnboardingSeenStore] ka asal (production) roop — app ke
 * kendriya HermesConfig ke `onboarding.seen.<flag>` patto par.
 *
 * Asal Hermes me yahi kaam `agent/onboarding.py` ke
 * `is_seen` / `mark_seen` karte hain (config.yaml ke
 * onboarding.seen hisse par). Android par config.yaml ki jagah
 * HermesConfig ka prefs-backed tree hai — flag wahi, anaaj
 * (storage) wahi badla hai.
 *
 * - Padhna merged config se (asal `is_seen` bhi caller ki di
 *   hui merged config padhta hai).
 * - Likhna RAW user tree me (HermesConfig.setValue) — defaults
 *   kabhi save nahi hote, sirf seen wala patta banta hai.
 * - markSeen best-effort: koi bhi galti false deti hai, crash
 *   kabhi nahi (asal `mark_seen` ka vyavhaar).
 */
class ConfigOnboardingSeenStore(
    private val config: HermesConfig
) : OnboardingSeenStore {

    override fun isSeen(flag: String): Boolean =
        config.getBoolean(seenKey(flag), fallback = false)

    override fun markSeen(flag: String): Boolean = try {
        if (!isSeen(flag)) {
            config.setValue(seenKey(flag), JsonPrimitive(true))
        }
        true
    } catch (e: Exception) {
        false
    }

    private fun seenKey(flag: String): String = "onboarding.seen.$flag"
}
