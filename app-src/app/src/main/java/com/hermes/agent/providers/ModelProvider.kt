package com.hermes.agent.providers

/**
 * Provider layer — FINAL_PLAN Kadam 2 me banega.
 *
 * Asal roop: `providers/` + `plugins/model-providers/` ke ProviderProfile
 * (notes/providers §5). Sirf profile ki soch nahi, uska contract bhi utrega —
 * base_url, reasoning ka andaaz, model list ki fallback-soch — warna model
 * ka vyavhaar badal jayega.
 *
 * Pakke niyam:
 * - Registry BAND hogi (compile-time list). Folder-scan/import wali
 *   discovery NAHI hogi (suraksha).
 * - Pehle sirf `custom` + `freellmapi` profiles (+ chaaho toh `openrouter`).
 * - Koi provider/model/API key yaha DEFAULT nahi hai, aur koi key code me
 *   baked NAHI hogi — key sirf Android Keystore se aayegi (FINAL_PLAN §3b).
 * - User ki saved provider/model/key kabhi reset nahi hogi.
 */
interface ProviderProfile {
    /** Registry wala pakka naam, jaise "custom" ya "freellmapi". */
    val id: String

    /** Is profile ka base URL (user ki settings se badal sakta hai). */
    val baseUrl: String

    // TODO Kadam 2: reasoning andaaz, auth ka tareeka aur model-list
    // fallback ke baaki contract hisse yaha aayenge (notes/providers §2, §5).
}

/**
 * TODO Kadam 2: band registry — pehle sirf custom + freellmapi.
 * Abhi khaali hai; koi profile chupke se default nahi banti.
 */
object ProviderRegistry {
    fun all(): List<ProviderProfile> = emptyList()

    fun find(id: String): ProviderProfile? = all().firstOrNull { it.id == id }
}
