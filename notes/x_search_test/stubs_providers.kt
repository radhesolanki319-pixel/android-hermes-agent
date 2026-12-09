package com.hermes.agent.providers

/** Test stubs — sirf oracle harness ke liye (asal classes ki jagah). */
class ProviderProfile(val id: String = "")

class ProviderKeyStore {
    fun getApiKey(providerId: String): String? = null
}

class ProviderConfigStore {
    fun getSelectedProviderId(): String? = null
    fun resolveBaseUrl(profile: ProviderProfile): String = ""
}

object ProviderRegistry {
    fun find(id: String?): ProviderProfile? = null
}
