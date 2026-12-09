package com.hermes.agent.acp

/**
 * ACP auth — asal `auth.py` ka port.
 *
 * Registry ko handshake me kam se kam ek usable auth method chahiye hoti
 * hai. Taaza install par credentials nahi bhi hon, terminal setup method
 * hamesha advertise hota hai; credentials mil jayein toh provider bhi
 * default agent-managed method ke roop me jud jata hai.
 *
 * Android par "terminal" ka matlab app ki Settings screen hai (koi
 * terminal nahi) — method id wahi `hermes-setup` rehta hai.
 */
object AcpAuth {

    /** Terminal setup method ka sthir id. */
    const val TERMINAL_SETUP_AUTH_METHOD_ID = "hermes-setup"

    /** Runtime provider kaise pata chalta hai — HermesApp isse bharta hai. */
    fun interface ProviderDetector {
        /**
         * Active provider id (jaise "freellmapi") ya null (koi credential
         * nahi). Sirf tab jab provider + key dono hon.
         */
        fun detectProvider(): String?
    }

    /** Provider detector na ho toh koi provider nahi milta. */
    val NO_PROVIDER: ProviderDetector = ProviderDetector { null }

    /**
     * Auth methods banao: provider mila toh pehle woh, phir hamesha
     * terminal setup. Khaali list kabhi nahi banti.
     */
    fun buildAuthMethods(detectProvider: ProviderDetector = NO_PROVIDER): List<AcpAuthMethod> {
        val methods = ArrayList<AcpAuthMethod>()
        val provider = try {
            detectProvider.detectProvider()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
        if (provider != null) {
            methods += AcpAuthMethod(
                id = provider,
                name = "$provider runtime credentials",
                description = "Authenticate Hermes using the currently configured $provider runtime credentials.",
            )
        }
        methods += AcpAuthMethod(
            id = TERMINAL_SETUP_AUTH_METHOD_ID,
            name = "Configure Hermes provider",
            description = "Open Hermes' interactive model/provider setup in a terminal. " +
                "Use this when Hermes has not been configured on this machine yet.",
            type = "terminal",
        )
        return methods
    }

    /**
     * Authenticate ka faisla — asal `authenticate`: sirf wahi method id
     * jo initialize me advertise hui thi.
     * - Terminal setup: credentials hon tabhi safal.
     * - Provider method: id provider se mile tabhi safal.
     * Warna null (client ko mana).
     */
    fun authenticate(
        methodId: String?,
        detectProvider: ProviderDetector = NO_PROVIDER,
    ): Boolean {
        if (methodId !is String) return false
        val normalized = methodId.trim().lowercase()
        val provider = try {
            detectProvider.detectProvider()?.trim()?.lowercase()
        } catch (e: Exception) {
            null
        }
        if (normalized == TERMINAL_SETUP_AUTH_METHOD_ID) {
            return provider != null
        }
        if (provider == null || normalized != provider) return false
        return true
    }
}
