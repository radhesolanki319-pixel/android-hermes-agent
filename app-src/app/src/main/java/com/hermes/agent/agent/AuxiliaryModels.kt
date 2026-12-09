package com.hermes.agent.agent

import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.ProviderConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * Auxiliary model ke kaam — PARITY_LIST §1.
 *
 * Asal roop: `agent/auxiliary_client.py` + `agent/auxiliary_task_config.py`
 * — side-jobs (title banana, saar/compression, vision jaanch,
 * session_search, curator) main turn ke model se alag, ek chhoti
 * "auxiliary" route se chalte hain. Har task ki apni config hoti hai
 * (`auxiliary.<task>`); kuch pin na ho toh route **auto** rehti hai —
 * matlab session ke apne chune provider/model se hi kaam hota hai.
 *
 * Android roop me wahi do hisse:
 * 1. **Route chunav** ([resolveCall]) — task ke liye user ne
 *    auxiliary model configure kiya ho (task-khaas pehle, phir aam
 *    auxiliary model — [ProviderConfigStore.getAuxiliaryModel]) toh
 *    session wale [ResolvedCall] ki sirf `model` badal kar wahi
 *    route lautti hai. Configure na ho toh session call jaisi hai
 *    waisi hi — **koi default model kabhi set nahi hota** (pakka
 *    niyam; Python ke provider-baked aux defaults yaha jaan-boojh
 *    kar NAHI laye gaye).
 * 2. **Fail-open call** ([callText] / [checkVision]) — aux kaam
 *    turn ke aham raaste se bahar hai; iski gadbad kabhi exception
 *    bankar upar nahi jati, [AuxResult.Failed] bankar lautti hai
 *    (asal fail-open hooks wali soch). Coroutine cancel sirf
 *    ek exception hai jo aage badhta hai.
 *
 * Seema (saaf likhi): Python me task apna alag provider/base_url
 * bhi pin kar sakta hai; yaha route hamesha user ke chune provider
 * par hi rehti hai, sirf model badalta hai. Wajah: key Keystore me
 * per-provider hai — ek provider ki key dusre ke endpoint par
 * bhejna kabhi sahi nahi (asal `_AUX_ROUTE_KEYS` wali suraksha
 * soch bhi yahi kehti hai: route ke hisse ek saath chalte hain).
 */
object AuxTask {
    /** Session title banana (`agent/title_generator.py`). */
    const val TITLE = "title"

    /** Saar banana — Tier 2 + micro compaction (`agent/conversation_compression*.py`). */
    const val COMPRESSION = "compression"

    /** Tasveer jaanch/varnan (`tools/vision_tools.py` ka aux raasta). */
    const val VISION = "vision"

    /** Purani baato ki khoj ka saar (`session_search`). */
    const val SESSION_SEARCH = "session_search"

    /** Skills curator ki samiksha (`agent/curator.py`). */
    const val CURATOR = "curator"

    /** Goal judge — har turn ke baad goal poora hua ya nahi (`hermes_cli/goals.py` ka `goal_judge`). */
    const val GOAL_JUDGE = "goal_judge"

    /** Smart approval guardian (`tools/approval_smart.py` — task "approval"). */
    const val APPROVAL = "approval"

    /**
     * Memory query rewrite — recall se pehle user ke aakhri
     * message ko saaf retrieval sawal me badalna
     * (`plugins/memory/query_rewrite.py` — task
     * "memory_query_rewrite"; asal config `_aux(8)`: timeout 8s,
     * reasoning_effort key jaan-bujh kar NAHI — [QueryRewrite]
     * dekho).
     */
    const val MEMORY_QUERY_REWRITE = "memory_query_rewrite"
}

/** Ek auxiliary call ka natija — fail-open, kabhi exception nahi. */
sealed class AuxResult {
    /** Kaam ho gaya; [modelUsed] woh model hai jo asal me chala. */
    data class Success(
        val text: String,
        val modelUsed: String,
        /** True = user ke configure kiye auxiliary model se hua; false = session ke apne model se. */
        val usedConfiguredModel: Boolean
    ) : AuxResult()

    /** Kaam nahi hua — bulane wala apne fallback par jaye (turn kabhi nahi rukta). */
    data class Failed(
        val reason: String,
        /** Jis model par koshish hui thi; route hi na bana ho toh null. */
        val modelUsed: String?
    ) : AuxResult()
}

class AuxiliaryModels(
    private val openAiClient: OpenAiClient,
    private val configStore: ProviderConfigStore
) {

    /**
     * Task ke liye user ka configure kiya auxiliary model — pehle
     * task-khaas, phir aam. Configure na ho toh null (koi default nahi).
     */
    fun configuredModel(task: String): String? = configStore.getAuxiliaryModel(task)

    /**
     * Session ke [ResolvedCall] ko task ki auxiliary route me badlo:
     * configure kiya model ho aur session model se alag ho toh sirf
     * `model` badalti hai — provider, base URL, key, reasoning aur
     * extra_body sab session wale hi rehte hain. Warna call jaisi
     * hai waisi hi lautti hai (auto route = session ka apna model).
     */
    fun resolveCall(task: String, sessionCall: ResolvedCall): ResolvedCall {
        val configured = configuredModel(task)?.trim()?.takeIf { it.isNotBlank() }
            ?: return sessionCall
        if (configured == sessionCall.model) return sessionCall
        return sessionCall.copy(model = configured)
    }

    /** Route asal me auxiliary model par gayi ya session model par rahi. */
    fun usesConfiguredModel(task: String, sessionCall: ResolvedCall): Boolean {
        val configured = configuredModel(task)?.trim()?.takeIf { it.isNotBlank() }
            ?: return false
        return configured != sessionCall.model
    }

    /**
     * Saada text wala auxiliary kaam (title, saar, khoj-saar jaisi
     * cheezein) — route [resolveCall] se, call [OpenAiClient] se.
     * [extraBody] na do toh route ke apne extra_body chalte hain.
     * Kabhi exception nahi phekta ([CancellationException] ke siwa).
     */
    suspend fun callText(
        task: String,
        sessionCall: ResolvedCall,
        messages: List<ChatMessageDto>,
        maxTokens: Int? = null,
        extraBody: JsonObject? = null,
        temperature: Double? = null
    ): AuxResult {
        val call = resolveCall(task, sessionCall)
        val usedConfigured = call.model != sessionCall.model
        return try {
            val response = openAiClient.chatCompletion(
                baseUrl = call.baseUrl,
                apiKey = call.apiKey,
                request = ChatCompletionRequest(
                    model = call.model,
                    messages = messages,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    reasoningEffort = call.reasoningEffort,
                    extraBody = extraBody ?: call.extraBody
                )
            )
            val content = response.firstContent()
            if (content.isNullOrBlank()) {
                AuxResult.Failed("auxiliary ($task): model ne khaali jawab diya", call.model)
            } else {
                AuxResult.Success(content, call.model, usedConfigured)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AuxResult.Failed(
                "auxiliary ($task): ${e.message ?: e::class.simpleName ?: "anjaani galti"}",
                call.model
            )
        }
    }

    /**
     * Vision jaanch — tasveer ko auxiliary route ke model se
     * dikhakar text natija. Asal vision aux task ka roop: jab side
     * se tasveer ki jaanch/varnan chahiye (main turn ke native
     * fast-path se alag). Kabhi exception nahi phekta
     * ([CancellationException] ke siwa).
     */
    suspend fun checkVision(
        sessionCall: ResolvedCall,
        imageDataUrl: String,
        prompt: String,
        maxTokens: Int? = null
    ): AuxResult {
        val call = resolveCall(AuxTask.VISION, sessionCall)
        val usedConfigured = call.model != sessionCall.model
        return try {
            val response = openAiClient.chatCompletionWithImage(
                baseUrl = call.baseUrl,
                apiKey = call.apiKey,
                model = call.model,
                text = prompt,
                imageDataUrl = imageDataUrl,
                maxTokens = maxTokens
            )
            val content = response.firstContent()
            if (content.isNullOrBlank()) {
                AuxResult.Failed("auxiliary (vision): model ne khaali jawab diya", call.model)
            } else {
                AuxResult.Success(content, call.model, usedConfigured)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AuxResult.Failed(
                "auxiliary (vision): ${e.message ?: e::class.simpleName ?: "anjaani galti"}",
                call.model
            )
        }
    }
}
