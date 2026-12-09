package com.hermes.agent.acp

/**
 * ACP model picker — asal `model_catalog.py` ka port.
 *
 * Model rows Hermes inventory + named endpoints se aate hain, `provider:model`
 * id ke roop me. Dedup do pehchano par hota hai: encoded choice id aur
 * semantic id (`ollama` == `custom:ollama`). Ek provider par 200 rows ka
 * cap hai (client ek dropdown me sab dikhata hai); current model hamesha
 * rakha jata hai, fallback insert se.
 *
 * Inventory ka source HermesApp deta hai (AcpModelSource) — yeh file sirf
 * catalog banane ka niyam rakhti hai, data nahi.
 */
object AcpModelCatalog {

    /** Ek provider par zyada se zyada rows (asal cap). */
    const val MAX_MODELS_PER_PROVIDER = 200

    /** Inventory ki ek row — provider slug + uske models. */
    data class InventoryRow(
        val slug: String,
        val name: String,
        val models: List<String>,
        val baseUrl: String = "",
        val isUserDefined: Boolean = false,
        val nativeCatalogEmpty: Boolean = false,
    )

    /** Named endpoint (providers:/custom_providers:) ka catalog. */
    data class NamedCatalog(
        val slug: String,
        val label: String,
        val models: List<Pair<String, String>>,
    )

    /** Model rows ka source — HermesApp asal inventory se bharta hai. */
    fun interface ModelSource {
        /** (inventory rows, named catalogs, normalizeProvider fn). */
        fun load(): Triple<List<InventoryRow>, List<NamedCatalog>, (String) -> String>
    }

    /** `provider:model` — ACP clients isi se provider context rakhte hain. */
    fun encodeModelChoice(provider: String?, model: String?): String {
        val rawModel = model?.trim().orEmpty()
        if (rawModel.isEmpty()) return ""
        val rawProvider = provider?.trim()?.lowercase().orEmpty()
        return if (rawProvider.isNotEmpty()) "$rawProvider:$rawModel" else rawModel
    }

    /** Choice id ka provider hissa; sabse lamba `custom:` slug jeetta hai. */
    fun choiceProvider(modelId: String, customSlugs: List<String> = emptyList()): String {
        val parts = modelId.split(":")
        if (parts.firstOrNull() == "custom" && parts.size > 1) {
            val lowered = modelId.lowercase()
            for (candidate in customSlugs.filter { it.startsWith("custom:") }.sortedByDescending { it.length }) {
                if (lowered.startsWith("$candidate:")) return candidate
            }
            return "custom"
        }
        return parts[0]
    }

    private fun semanticProvider(providerId: String, normalizeProvider: (String) -> String): String {
        val raw = providerId.trim().lowercase()
        if (raw in setOf("ollama", "custom:ollama")) return "ollama"
        if (raw.startsWith("custom:")) return raw
        return normalizeProvider(raw)
    }

    private fun emptyCatalogApplies(
        providerId: String,
        emptyAuthoritative: Set<String>,
        normalizeProvider: (String) -> String,
    ): Boolean {
        val raw = providerId.trim().lowercase()
        val normalized = normalizeProvider(raw)
        if (normalized == "custom") {
            return emptyAuthoritative.any { candidate ->
                candidate == raw || "custom:$candidate" == raw || (raw == "custom" && candidate == "custom")
            }
        }
        return emptyAuthoritative.any { candidate ->
            candidate == raw ||
                candidate == "custom:$normalized" ||
                candidate == "custom:$raw" ||
                normalizeProvider(candidate) == normalized
        }
    }

    /**
     * Dedup wala catalog — asal `_ModelCatalog`.
     * `ollama`/`custom:ollama` ek hi provider hain; base_url milne par
     * current provider `custom:ollama` me badal jata hai.
     */
    class ModelCatalog(
        private val normalizeProvider: (String) -> String,
        private val currentModel: String,
        currentChoiceProvider: String,
        private val currentBaseUrl: String,
    ) {
        private var currentChoiceProvider: String = currentChoiceProvider.trim().lowercase()
        private val models = ArrayList<AcpModelInfo>()
        private val seenIds = HashSet<String>()
        private val seenSemanticIds = HashSet<String>()
        private val emptyAuthoritative = HashSet<String>()
        private var identityResolved: Boolean

        init {
            if (this.currentChoiceProvider == "ollama") this.currentChoiceProvider = "custom:ollama"
            identityResolved = this.currentChoiceProvider !in setOf("", "custom")
        }

        fun semantic(providerId: String): String = semanticProvider(providerId, normalizeProvider)

        fun add(providerId: String, modelId: String, name: String, description: String) {
            val choiceId = encodeModelChoice(providerId, modelId)
            val semanticId = "${semantic(providerId)}:$modelId"
            if (choiceId.isEmpty() || choiceId in seenIds || semanticId in seenSemanticIds) return
            models += AcpModelInfo(modelId = choiceId, name = name, description = description)
            seenIds += choiceId
            seenSemanticIds += semanticId
        }

        fun addInventoryRows(rows: List<InventoryRow>, providerLabel: (String) -> String) {
            for (row in rows) {
                val rawRowProvider = row.slug.trim().lowercase()
                val rowProvider = normalizeProvider(rawRowProvider)
                val rowBaseUrl = row.baseUrl.trim().trimEnd('/').lowercase()
                if (row.nativeCatalogEmpty) emptyAuthoritative += rawRowProvider
                if (!identityResolved && rawRowProvider in setOf("ollama", "custom:ollama") &&
                    currentBaseUrl.isNotEmpty() && rowBaseUrl == currentBaseUrl
                ) {
                    currentChoiceProvider = "custom:ollama"
                    identityResolved = true
                }
                if (rowProvider.isEmpty()) continue
                val providerName = row.name.trim().ifEmpty { providerLabel(rowProvider) }
                val encodedProvider = when {
                    rawRowProvider == "ollama" -> "custom:ollama"
                    rawRowProvider.startsWith("custom:") -> rawRowProvider
                    else -> rowProvider
                }
                for (renderedModel in row.models) {
                    val model = renderedModel.trim()
                    if (model.isEmpty()) continue
                    val isCurrent = model == currentModel &&
                        semantic(encodedProvider) == semantic(currentChoiceProvider)
                    add(
                        encodedProvider, model, "$providerName · $model",
                        "Provider: $providerName" + if (isCurrent) " • current" else "",
                    )
                }
            }
        }

        fun addNamedCatalogs(catalogs: List<NamedCatalog>) {
            for ((namedSlug, namedLabel, namedCatalog) in catalogs) {
                if (namedCatalog.isEmpty()) {
                    emptyAuthoritative += namedSlug.trim().lowercase()
                    continue
                }
                for ((namedModel, namedDesc) in namedCatalog) {
                    val isCurrent = namedSlug.lowercase() == currentChoiceProvider && namedModel == currentModel
                    val parts = listOf("Provider: $namedLabel", namedDesc.trim(), if (isCurrent) "current" else "")
                        .filter { it.isNotEmpty() }
                    add(namedSlug, namedModel, namedModel, parts.joinToString(" • "))
                }
            }
        }

        /**
         * Aakhri picker state — khali authoritative catalog wale provider
         * ki rows nikalti hain; current model hamesha insert hota hai.
         * Kuch listable na ho toh null (caller single-row fallback deta hai).
         */
        fun build(): Pair<List<AcpModelInfo>, String>? {
            var available = models.toList()
            if (emptyAuthoritative.isNotEmpty()) {
                available = available.filter { model ->
                    !emptyCatalogApplies(choiceProvider(model.modelId), emptyAuthoritative, normalizeProvider)
                }
            }
            val currentIsEmpty = emptyCatalogApplies(currentChoiceProvider, emptyAuthoritative, normalizeProvider)
            if (currentIsEmpty) {
                available = available.filter { " • current" !in it.description }
            }
            val currentModelId = if (currentIsEmpty) "" else encodeModelChoice(currentChoiceProvider, currentModel)
            if (currentModelId.isNotEmpty() && available.none { it.modelId == currentModelId }) {
                val providerName = currentChoiceProvider
                available = listOf(
                    AcpModelInfo(
                        modelId = currentModelId,
                        name = "$providerName · $currentModel",
                        description = "Provider: $providerName • current",
                    )
                ) + available
            }
            if (available.isEmpty() && currentIsEmpty) {
                return emptyList<AcpModelInfo>() to ""
            }
            if (available.isNotEmpty()) {
                val current = if (currentModelId.isNotEmpty() || currentIsEmpty) currentModelId else available[0].modelId
                return available to current
            }
            return null
        }
    }

    /**
     * Picker state banao — asal `build_model_state`. Inventory fail ho toh
     * exception upar jati hai (caller fallback deta hai).
     */
    fun buildModelState(model: String, provider: String, baseUrl: String, source: ModelSource): Pair<List<AcpModelInfo>, String>? {
        val (rows, namedCatalogs, normalizeProvider) = source.load()
        val normalizedProvider = normalizeProvider(provider)
        val namedSlugs = namedCatalogs.map { it.slug.trim().lowercase() }.toSet()
        var currentChoiceProvider = provider.trim().lowercase()
        val currentBase = baseUrl.trim().trimEnd('/').lowercase()
        val canonicalCurrent = rows.any { row ->
            row.slug.trim().lowercase() == currentChoiceProvider && !row.isUserDefined
        }
        val inventoryRows = ArrayList<InventoryRow>()
        for (row in rows) {
            val slug = row.slug.trim().lowercase()
            if (!row.isUserDefined || slug !in namedSlugs && "custom:$slug" !in namedSlugs) {
                inventoryRows += row
                continue
            }
            val rowBase = row.baseUrl.trim().trimEnd('/').lowercase()
            if (slug.removePrefix("custom:") == currentChoiceProvider &&
                (currentBase == rowBase || !canonicalCurrent)
            ) {
                currentChoiceProvider = "custom:$currentChoiceProvider"
            }
        }
        val catalog = ModelCatalog(
            normalizeProvider = normalizeProvider,
            currentModel = model,
            currentChoiceProvider = currentChoiceProvider,
            currentBaseUrl = currentBase,
        )
        catalog.addInventoryRows(inventoryRows) { slug -> slug }
        catalog.addNamedCatalogs(namedCatalogs)
        return catalog.build()
    }
}
