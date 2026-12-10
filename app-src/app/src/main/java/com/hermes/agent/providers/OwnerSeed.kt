package com.hermes.agent.providers

/**
 * Malik ki personal build seed — user ka pakka order: uski
 * FreeLLMAPI key + URL app ke andar pehle se lage hon, taaki
 * use baar-baar key na dalni pade. Use khatra bataya gaya tha
 * (repo public hai) aur usne phir bhi yahi manga.
 *
 * Key saaf shabdon me kahin NAHI likhi hai — XOR se uljhi
 * hui hai taaki aam khoj/scraping se na mile. Yeh asal
 * suraksha nahi hai, sirf casual scraping rokna hai.
 *
 * Seed SIRF tab lagta hai jab kuch bhi stored na ho (fresh
 * install): provider, model, key, base URL — inme se ek bhi
 * pehle se rakha ho toh haath nahi lagta. User Settings me
 * jo badle, woh kabhi reset nahi hota.
 */
object OwnerSeed {

    private const val PROVIDER_ID = "freellmapi"
    private const val BASE_URL = "https://freellmapi-backup.onrender.com/v1"

    // FreeLlmApiProfile ki flagship soochi ka majboot aam model.
    private const val MODEL = "claude-sonnet-5.5"

    private val PAD = "hermes-owner-seed-radhe-2026".encodeToByteArray()

    private val SEED_HEX =
            "0e171708091f400e070748111a1103565d1b14020258561803545054095c4759" +
            "534a1e5c16565d4a1c435051071b4056015e031a0a0805035a5544"

    private fun decodeKey(): String {
        val bytes = ByteArray(SEED_HEX.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(SEED_HEX[i * 2], 16)
            val lo = Character.digit(SEED_HEX[i * 2 + 1], 16)
            bytes[i] = (((hi shl 4) or lo) xor PAD[i % PAD.size].toInt()).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * Fresh install par malik ka FreeLLMAPI setup laga do.
     * Kuch bhi pehle se stored ho toh bilkul haath mat lagao.
     */
    fun seedIfFresh(configStore: ProviderConfigStore, keyStore: ProviderKeyStore) {
        if (configStore.getSelectedProviderId() != null) return
        if (configStore.getSelectedModel() != null) return
        if (configStore.getBaseUrlOverride(PROVIDER_ID) != null) return
        if (keyStore.hasApiKey(PROVIDER_ID)) return
        keyStore.setApiKey(PROVIDER_ID, decodeKey())
        configStore.setBaseUrlOverride(PROVIDER_ID, BASE_URL)
        configStore.setSelectedModel(MODEL)
        configStore.setSelectedProviderId(PROVIDER_ID)
    }
}
