package com.hermes.agent.agent

import com.hermes.agent.core.SessionEntity
import com.hermes.agent.persona.GeminiModelRule
import com.hermes.agent.providers.ApiModeResolver
import com.hermes.agent.providers.ApiModes
import com.hermes.agent.providers.ChatExtras
import com.hermes.agent.providers.CredentialPool
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import com.hermes.agent.providers.ProviderProfile
import com.hermes.agent.providers.ProviderRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Model/provider chunne ki precedence jaali — FINAL_PLAN Kadam 3.
 *
 * Asal roop: gateway ke `_create_agent` ki lambi jaali
 * (notes/gateway §5): **request model > session override > route lock
 * > global config**, fallback chain aur reasoning config ke saath.
 *
 * Is app me:
 * - **request** — API request ke andar aaya model/provider (sabse upar).
 * - **session override** — session ke metadataJson me rakha
 *   model/provider (Kadam 4 isey likhega; yaha sirf padha jata hai).
 * - **route lock** — ek-process wali app me koi route lock nahi hota;
 *   yeh seedhi is jaali me NAHI hai (FINAL_PLAN §3c ki tarah, yeh
 *   multi-process gateway ki pareshani thi).
 * - **global config** — ProviderConfigStore ka chuna hua
 *   provider/model (sabse neeche).
 *
 * ⭐ Yahi woh jaali hai jis se "model apne aap badal gaya" wali purani
 * shikayat rukegi (notes/gateway §5). Isiliye isme koi default nahi:
 * kahin se bhi model/provider na mile toh saaf galti lautegi —
 * chupke se koi model chun kar turn NAHI chalega.
 * User ki saved provider/model/key kabhi reset nahi hogi (FINAL_PLAN §3b).
 */

/** Turn ke liye pakka hua model-call — loop isi par chalega. */
data class ResolvedCall(
    val profile: ProviderProfile,
    val baseUrl: String,
    val apiKey: String?,
    val model: String,
    /** Top-level reasoning_effort (FreeLLMAPI wagairah) — na ho toh null. */
    val reasoningEffort: String?,
    /** extra_body hisse me jane wale fields (Ollama think/num_ctx). */
    val extraBody: JsonObject?,
    /**
     * Gemini-3-only niyam (Kadam 7) ne model badla ho toh asal model ka
     * naam — na badla ho toh null. Sirf jaanch/report ke liye hai.
     */
    val modelUpgradedFrom: String? = null,
    /**
     * Wire ka andaaz (§1 api_mode ladder) — [ApiModes.CHAT_COMPLETIONS],
     * [ApiModes.ANTHROPIC_MESSAGES], [ApiModes.CODEX_RESPONSES],
     * [ApiModes.GEMINI_NATIVE] (base URL native Gemini ho toh;
     * asal Python me gemini ka api_mode chat_completions hi
     * rehta hai aur client base URL se badalta hai — yaha wahi
     * faisla is naam se aata hai), [ApiModes.BEDROCK_CONVERSE]
     * (provider bedrock ya bedrock-runtime host ho toh) ya
     * [ApiModes.VERTEX] (provider vertex ya Vertex ka
     * OpenAI-compatible base URL ho toh; asal Python me
     * vertex ka api_mode bhi chat_completions hi rehta hai —
     * yaha alag naam isliye hai kyunki OAuth token call ke
     * samay mint hota hai). Loop isi se client chun-ta
     * hai; chunav `ApiModeResolver` karta hai (explicit config >
     * codex/xai provider-host > anthropic provider-host-suffix >
     * bedrock provider-host > vertex provider > host-mandated
     * OpenAI/meta hosts > vertex/gemini base > chat_completions).
     * Isse koi provider/model/key default nahi banta.
     */
    val apiMode: String = ApiModes.CHAT_COMPLETIONS
)

/** Chunav me kya kami hai — turn isi liye nahi chal sakta. */
sealed class ModelSelectionError(message: String) : IllegalStateException(message) {
    class NoProvider(message: String) : ModelSelectionError(message)
    class NoModel(message: String) : ModelSelectionError(message)
    class NoBaseUrl(message: String) : ModelSelectionError(message)
    class UnknownProvider(message: String) : ModelSelectionError(message)
}

object ModelSelection {

    private val lenientJson = Json { ignoreUnknownKeys = true }

    /**
     * Precedence jaali chalao. `requestProviderId`/`requestModel` API
     * request se; `session` DB wala session (override padhne ke liye);
     * `configStore` global chunav. `geminiOnlyRuleEnabled` — Kadam 7 ki
     * saaf setting: on ho toh Gemini 1.x/2.x model 3-series me badal
     * jayega (GeminiModelRule); off (default) ho toh model jaisa hai
     * waisa hi chalega.
     */
    fun resolve(
        requestProviderId: String?,
        requestModel: String?,
        session: SessionEntity?,
        configStore: ProviderConfigStore,
        keyStore: ProviderKeyStore,
        geminiOnlyRuleEnabled: Boolean = false,
        credentialPool: CredentialPool? = null
    ): Result<ResolvedCall> {
        // 1) Provider: request > session override > config.
        val providerId = requestProviderId?.takeIf { it.isNotBlank() }
            ?: sessionModelField(session, "provider")
            ?: configStore.getSelectedProviderId()
            ?: return Result.failure(
                ModelSelectionError.NoProvider(
                    "koi provider chuna nahi gaya — pehle settings se provider chuno (request, session ya config — kahin se bhi nahi mila)"
                )
            )
        val profile = ProviderRegistry.find(providerId)
            ?: return Result.failure(
                ModelSelectionError.UnknownProvider(
                    "anjaana provider '$providerId' — registry me sirf custom, freellmapi, openrouter hain"
                )
            )

        // 2) Model: request > session override > config. Koi default nahi.
        val requestedModel = requestModel?.takeIf { it.isNotBlank() }
            ?: sessionModelField(session, "model")
            ?: configStore.getSelectedModel()
            ?: return Result.failure(
                ModelSelectionError.NoModel(
                    "koi model chuna nahi gaya — pehle settings se model chuno (request, session ya config — kahin se bhi nahi mila)"
                )
            )

        // 2b) Gemini-3-only niyam (Kadam 7) — saaf setting, default band.
        // On ho toh Gemini 1.x/2.x model 3-series me badlega; asal naam
        // `modelUpgradedFrom` me rehta hai (jaanch ke liye).
        val upgradedModel = if (geminiOnlyRuleEnabled) {
            GeminiModelRule.upgradeIfNeeded(requestedModel)
        } else {
            null
        }
        val model = upgradedModel ?: requestedModel
        val modelUpgradedFrom = if (upgradedModel != null) requestedModel else null

        // 3) Base URL: override ho toh wahi, warna profile ka default.
        val baseUrl = configStore.resolveBaseUrl(profile)
        if (baseUrl.isBlank()) {
            return Result.failure(
                ModelSelectionError.NoBaseUrl(
                    "provider '${profile.id}' ka base URL khaali hai — settings se base URL do"
                )
            )
        }

        // 3b) Api mode (§1 ladder) — user ka explicit override ho
        // toh wahi, warna provider/host/URL dekh kar. Sirf wire ka
        // andaaz pakka hota hai; provider/model/key ka chunav upar
        // pehle hi ho chuka hai aur isse kabhi badalta nahi.
        val apiMode = ApiModeResolver.resolve(
            providerId = profile.id,
            baseUrl = baseUrl,
            explicitApiMode = configStore.getApiMode(profile.id)
        )

        // 4) Key — pool ho toh pool ka chunav (§1 credential pool:
        // kai keys me se uplabdh wali; ek hi key ho toh wahi, bilkul
        // pehle jaisa), warna seedha Keystore se. Key na ho toh null
        // (call bina key jayegi, server mana karega; baked key kabhi
        // nahi). User ki saved key yaha kabhi badli/reset nahi hoti —
        // pool sirf chunav karta hai, likhta nahi.
        val apiKey = if (credentialPool != null) {
            credentialPool.selectKey(profile.id, model)
        } else {
            keyStore.getApiKey(profile.id)
        }

        // 5) Reasoning config — profile ke hisaab se, model dekh kar.
        // Model-aware rasta: LM Studio jaise profiles ko reasoning
        // clamp ke liye model chahiye hota hai; baaki sab ke liye
        // default roop wahi purana buildChatExtras hai।
        val reasoning = profile.defaultReasoningConfig(model)
        val extras: ChatExtras = profile.buildChatExtrasForModel(reasoning, baseUrl, model)
        val reasoningEffort = extras.topLevel["reasoning_effort"]
            ?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

        return Result.success(
            ResolvedCall(
                profile = profile,
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                reasoningEffort = reasoningEffort,
                extraBody = extras.extraBody.takeIf { it.isNotEmpty() },
                modelUpgradedFrom = modelUpgradedFrom,
                apiMode = apiMode
            )
        )
    }

    /** Session ke metadataJson se "model"/"provider" override padho. */
    private fun sessionModelField(session: SessionEntity?, field: String): String? {
        val raw = session?.metadataJson?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val obj = lenientJson.parseToJsonElement(raw) as? JsonObject ?: return null
            obj[field]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null // Kharab metadata — override nahi, config chalega.
        }
    }

    /**
     * Mock jaanch ke liye: bina Keystore/config ke ek ResolvedCall banao.
     * Sirf test/mock client ke saath istemal hoga — asal turn me nahi.
     */
    fun forTesting(profile: ProviderProfile, baseUrl: String, model: String): ResolvedCall =
        ResolvedCall(
            profile = profile,
            baseUrl = baseUrl,
            apiKey = null,
            model = model,
            reasoningEffort = null,
            extraBody = null
        )
}
