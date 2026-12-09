package com.hermes.agent.providers

/** Test stub — sirf oracle harness ke liye (map-backed ProviderKeyStore). */
class ProviderKeyStore(private val keys: Map<String, String> = emptyMap()) {
    fun getApiKey(providerId: String): String? = keys[providerId.trim().lowercase()]
    fun setApiKey(providerId: String, apiKey: String) {}
}
