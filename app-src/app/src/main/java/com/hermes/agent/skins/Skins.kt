package com.hermes.agent.skins

/**
 * Skins / themes — PARITY_LIST §11 "Pets / skins / themes" (skin hissa).
 *
 * Asal roop: `hermes_cli/skin_engine.py` (559 lines).
 *
 * Skins **pure data** hain (`SkinConfig`) — naya skin jodne ke liye
 * code nahi badalta. Load order: user skins dir, phir built-in, phir default. * -> built-in -> default; missing values default se inherit
 * hote hain. Paired palettes (`light_colors` / `dark_colors`)
 * merge NAHI hote — khaali block ka matlab "is polarity ke liye
 * hand-tuned variant nahi", consumer `colors` par wapas jata hai.
 *
 * Built-ins (9): default, ares, mono, slate, daylight,
 * warm-lightmode, poseidon, sisyphus, charizard.
 *
 * Android roop: terminal colors ki jagah chat UI colors hain —
 * `resolvePalette()` wahi palette deta hai (asal `_STYLE_PALETTE`
 * ka "@fallback" niyam); host use bubble/status-bar/prompt ke
 * rangon me lagata hai. Banner logo/hero ASCII art desktop/CLI
 * ka hai — app me welcome screen par dikhaya ja sakta hai.
 * `custom_css` (32 KiB cap) sirf desktop GUI ka hai.
 */

/** Poori skin configuration — asal `SkinConfig`. */
data class SkinConfig(
    val name: String,
    val description: String = "",
    val colors: Map<String, String> = emptyMap(),
    val lightColors: Map<String, String> = emptyMap(),
    val darkColors: Map<String, String> = emptyMap(),
    val spinner: Map<String, Any> = emptyMap(),
    val branding: Map<String, String> = emptyMap(),
    val toolPrefix: String = "┊",
    val toolEmojis: Map<String, String> = emptyMap(),
    val bannerLogo: String = "",
    val bannerHero: String = "",
    val customCss: String = ""
) {
    fun getColor(key: String, fallback: String = ""): String = colors[key] ?: fallback
    fun getBranding(key: String, fallback: String = ""): String = branding[key] ?: fallback

    /** Spinner wing pairs — asal `get_spinner_wings`. */
    fun getSpinnerWings(): List<Pair<String, String>> {
        val wings = spinner["wings"] as? List<*> ?: return emptyList()
        return wings.mapNotNull { pair ->
            if (pair is List<*> && pair.size == 2) {
                Pair(pair[0].toString(), pair[1].toString())
            } else null
        }
    }

    fun waitingFaces(): List<String> =
        (spinner["waiting_faces"] as? List<*>)?.map { it.toString() } ?: emptyList()

    fun thinkingFaces(): List<String> =
        (spinner["thinking_faces"] as? List<*>)?.map { it.toString() } ?: emptyList()

    fun thinkingVerbs(): List<String> =
        (spinner["thinking_verbs"] as? List<*>)?.map { it.toString() } ?: emptyList()
}

/** Branding block — asal `_branding(who, symbol, goodbye, ...)`. */
fun skinBranding(
    who: String,
    symbol: String,
    goodbye: String,
    prompt: String = "",
    helpHeader: String = ""
): Map<String, String> = mapOf(
    "agent_name" to "$who Agent",
    "welcome" to "Welcome to $who Agent! Type your message or /help for commands.",
    "goodbye" to goodbye,
    "response_label" to " $symbol $who ",
    "prompt_symbol" to (prompt.ifBlank { symbol }),
    "help_header" to (helpHeader.ifBlank { "($symbol) Available Commands" })
)

/** Har Hermes-naam wali built-in skin ki shared branding. */
val HERMES_BRANDING: Map<String, String> = skinBranding(
    "Hermes", "☤", "Goodbye! ☤", prompt = "❯", helpHeader = "(^_^)? Available Commands"
)

/** Spinner wings — asal `_wings`: `⟪g` / `g⟫` (tuple ho to asymmetric). */
fun skinWings(vararg glyphs: Any): List<List<String>> = glyphs.map { g ->
    if (g is Pair<*, *>) listOf("⟪${g.first}", "${g.second}⟫")
    else listOf("⟪$g", "$g⟫")
}

object Skins {
    /** Built-in skins — asal `_BUILTIN_SKINS`. */
    val BUILTIN: Map<String, SkinConfig> = mapOf(
        "default" to SkinConfig(
            name = "default", description = "Classic Hermes — gold and kawaii",
            colors = mapOf(
                "banner_border" to "#CD7F32", "banner_title" to "#FFD700", "banner_accent" to "#FFBF00",
                "banner_dim" to "#B8860B", "banner_text" to "#FFF8DC", "ui_accent" to "#FFBF00",
                "ui_label" to "#DAA520", "ui_ok" to "#4caf50", "ui_error" to "#ef5350", "ui_warn" to "#ffa726",
                "prompt" to "#FFF8DC", "input_rule" to "#CD7F32", "response_border" to "#FFD700",
                "status_bar_bg" to "#1a1a2e", "status_bar_text" to "#C0C0C0",
                "status_bar_strong" to "#FFD700", "status_bar_dim" to "#8A7A4A",
                "status_bar_good" to "#8FBC8F", "status_bar_warn" to "#FFD700", "status_bar_bad" to "#FF8C00",
                "status_bar_critical" to "#FF6B6B", "session_label" to "#DAA520",
                "session_border" to "#8B8682", "completion_menu_bg" to "#1a1a2e",
                "completion_menu_current_bg" to "#333355", "selection_bg" to "#3a3a55",
                "shell_dollar" to "#4dabf7", "voice_status_bg" to "#1a1a2e"
            ),
            lightColors = mapOf(
                "banner_title" to "#C8961E", "banner_accent" to "#D89B04", "banner_dim" to "#B8860B",
                "banner_text" to "#5C4718", "ui_accent" to "#D89B04", "ui_label" to "#A97E10",
                "ui_ok" to "#2E7D32", "ui_error" to "#C62828", "ui_warn" to "#D97706", "prompt" to "#5C4718",
                "response_border" to "#C8961E", "session_label" to "#A97E10", "status_bar_text" to "#6F6F6F",
                "status_bar_strong" to "#C8961E", "status_bar_dim" to "#9A8A5A",
                "status_bar_good" to "#2E7D32", "status_bar_warn" to "#C8961E", "status_bar_bad" to "#C2410C",
                "status_bar_critical" to "#B91C1C", "shell_dollar" to "#1E6FC0",
                "completion_menu_bg" to "#F5F5F5", "completion_menu_current_bg" to "#E0D1BF",
                "selection_bg" to "#D4E4F7", "status_bar_bg" to "#F5F5F5", "voice_status_bg" to "#F5F5F5"
            ),
            branding = HERMES_BRANDING, toolPrefix = "┊"
        ),
        "ares" to SkinConfig(
            name = "ares", description = "War-god theme — crimson and bronze",
            colors = mapOf(
                "banner_border" to "#A93333", "banner_title" to "#C7A96B", "banner_accent" to "#DD4A3A",
                "banner_dim" to "#905151", "banner_text" to "#F1E6CF", "ui_accent" to "#DD4A3A",
                "ui_label" to "#C7A96B", "ui_ok" to "#4caf50", "ui_error" to "#ef5350", "ui_warn" to "#ffa726",
                "prompt" to "#F1E6CF", "input_rule" to "#A93333", "response_border" to "#C7A96B",
                "status_bar_bg" to "#2A1212", "status_bar_text" to "#F1E6CF",
                "status_bar_strong" to "#C7A96B", "status_bar_dim" to "#756054",
                "status_bar_good" to "#7BC96F", "status_bar_warn" to "#C7A96B", "status_bar_bad" to "#DD4A3A",
                "status_bar_critical" to "#EF5350", "session_label" to "#C7A96B",
                "session_border" to "#6E584B", "completion_menu_bg" to "#2A1212",
                "completion_menu_current_bg" to "#5C221D", "selection_bg" to "#692620",
                "shell_dollar" to "#DD4A3A", "voice_status_bg" to "#2A1212"
            ),
            spinner = mapOf(
                "waiting_faces" to listOf("(⚔)", "(⛨)", "(▲)", "(<>)", "(/)"),
                "thinking_faces" to listOf("(⚔)", "(⛨)", "(▲)", "(⌁)", "(<>)"),
                "thinking_verbs" to listOf(
                    "forging", "marching", "sizing the field", "holding the line",
                    "hammering plans", "tempering steel", "plotting impact", "raising the shield"
                ),
                "wings" to skinWings("⚔", "▲", Pair("╸", "╺"), "⛨")
            ),
            branding = skinBranding("Ares", "⚔", "Farewell, warrior! ⚔"),
            toolPrefix = "╎"
        ),
        "mono" to SkinConfig(
            name = "mono", description = "Monochrome — clean grayscale",
            colors = mapOf(
                "banner_border" to "#5E5E5E", "banner_title" to "#e6edf3", "banner_accent" to "#aaaaaa",
                "banner_dim" to "#606060", "banner_text" to "#c9d1d9", "ui_accent" to "#aaaaaa",
                "ui_label" to "#888888", "ui_ok" to "#888888", "ui_error" to "#cccccc", "ui_warn" to "#999999",
                "prompt" to "#c9d1d9", "input_rule" to "#606060", "response_border" to "#aaaaaa",
                "status_bar_bg" to "#1F1F1F", "status_bar_text" to "#C9D1D9",
                "status_bar_strong" to "#E6EDF3", "status_bar_dim" to "#777777",
                "status_bar_good" to "#B5B5B5", "status_bar_warn" to "#AAAAAA", "status_bar_bad" to "#D0D0D0",
                "status_bar_critical" to "#F0F0F0", "session_label" to "#888888",
                "session_border" to "#5E5E5E", "completion_menu_bg" to "#1F1F1F",
                "completion_menu_current_bg" to "#464646", "selection_bg" to "#505050",
                "shell_dollar" to "#aaaaaa", "voice_status_bg" to "#1F1F1F"
            ),
            branding = HERMES_BRANDING + ("help_header" to "[?] Available Commands"),
            toolPrefix = "┊"
        ),
        "slate" to SkinConfig(
            name = "slate", description = "Cool blue — developer-focused",
            colors = mapOf(
                "banner_border" to "#4169e1", "banner_title" to "#7eb8f6", "banner_accent" to "#8EA8FF",
                "banner_dim" to "#545E6B", "banner_text" to "#c9d1d9", "ui_accent" to "#7eb8f6",
                "ui_label" to "#8EA8FF", "ui_ok" to "#63D0A6", "ui_error" to "#F7A072", "ui_warn" to "#e6a855",
                "prompt" to "#c9d1d9", "input_rule" to "#4169e1", "response_border" to "#7eb8f6",
                "status_bar_bg" to "#151C2F", "status_bar_text" to "#C9D1D9",
                "status_bar_strong" to "#7EB8F6", "status_bar_dim" to "#5D6672",
                "status_bar_good" to "#63D0A6", "status_bar_warn" to "#E6A855", "status_bar_bad" to "#F7A072",
                "status_bar_critical" to "#FF7A7A", "session_label" to "#7eb8f6",
                "session_border" to "#545E6B", "completion_menu_bg" to "#151C2F",
                "completion_menu_current_bg" to "#324867", "selection_bg" to "#3A5375",
                "shell_dollar" to "#7eb8f6", "voice_status_bg" to "#151C2F"
            ),
            branding = HERMES_BRANDING, toolPrefix = "┊"
        ),
        "daylight" to SkinConfig(
            name = "daylight", description = "Light theme for bright terminals with dark text and cool blue accents",
            colors = mapOf(
                "banner_border" to "#2563EB", "banner_title" to "#0F172A", "banner_accent" to "#1D4ED8",
                "banner_dim" to "#475569", "banner_text" to "#111827", "ui_accent" to "#2563EB",
                "ui_label" to "#0F766E", "ui_ok" to "#15803D", "ui_error" to "#B91C1C", "ui_warn" to "#B45309",
                "prompt" to "#111827", "input_rule" to "#6E94BE", "response_border" to "#2563EB",
                "status_bar_bg" to "#E5EDF8", "status_bar_text" to "#111827",
                "status_bar_strong" to "#2563EB", "status_bar_dim" to "#838890",
                "status_bar_good" to "#15803D", "status_bar_warn" to "#B45309", "status_bar_bad" to "#B45309",
                "status_bar_critical" to "#B91C1C", "session_label" to "#1D4ED8",
                "session_border" to "#64748B", "completion_menu_bg" to "#F8FAFC",
                "completion_menu_current_bg" to "#DBEAFE", "completion_menu_meta_bg" to "#EEF2FF",
                "completion_menu_meta_current_bg" to "#BFDBFE", "selection_bg" to "#D3E0FB",
                "shell_dollar" to "#2563EB", "voice_status_bg" to "#E5EDF8"
            ),
            branding = HERMES_BRANDING + ("help_header" to "[?] Available Commands"),
            toolPrefix = "│"
        ),
        "warm-lightmode" to SkinConfig(
            name = "warm-lightmode", description = "Warm light mode — dark brown/gold text for light terminal backgrounds",
            colors = mapOf(
                "banner_border" to "#8B6914", "banner_title" to "#5C3D11", "banner_accent" to "#8B4513",
                "banner_dim" to "#8B7355", "banner_text" to "#2C1810", "ui_accent" to "#8B4513",
                "ui_label" to "#5C3D11", "ui_ok" to "#2E7D32", "ui_error" to "#C62828", "ui_warn" to "#E65100",
                "prompt" to "#2C1810", "input_rule" to "#8B6914", "response_border" to "#8B6914",
                "status_bar_bg" to "#F5F0E8", "status_bar_text" to "#2C1810",
                "status_bar_strong" to "#8B4513", "status_bar_dim" to "#8A8F98",
                "status_bar_good" to "#2E7D32", "status_bar_warn" to "#E65100", "status_bar_bad" to "#DA4D00",
                "status_bar_critical" to "#C62828", "session_label" to "#5C3D11",
                "session_border" to "#A0845C", "completion_menu_bg" to "#F5EFE0",
                "completion_menu_current_bg" to "#E8DCC8", "completion_menu_meta_bg" to "#F0E8D8",
                "completion_menu_meta_current_bg" to "#DFCFB0", "selection_bg" to "#E8DAD0",
                "shell_dollar" to "#8B4513", "voice_status_bg" to "#F5F0E8"
            ),
            branding = HERMES_BRANDING, toolPrefix = "┊"
        ),
        "poseidon" to SkinConfig(
            name = "poseidon", description = "Ocean-god theme — deep blue and seafoam",
            colors = mapOf(
                "banner_border" to "#2A6FB9", "banner_title" to "#A9DFFF", "banner_accent" to "#5DB8F5",
                "banner_dim" to "#44638F", "banner_text" to "#EAF7FF", "ui_accent" to "#5DB8F5",
                "ui_label" to "#A9DFFF", "ui_ok" to "#4caf50", "ui_error" to "#ef5350", "ui_warn" to "#ffa726",
                "prompt" to "#EAF7FF", "input_rule" to "#2A6FB9", "response_border" to "#5DB8F5",
                "status_bar_bg" to "#0F2440", "status_bar_text" to "#EAF7FF",
                "status_bar_strong" to "#A9DFFF", "status_bar_dim" to "#52708A",
                "status_bar_good" to "#6ED7B0", "status_bar_warn" to "#5DB8F5", "status_bar_bad" to "#3576BC",
                "status_bar_critical" to "#D94F4F", "session_label" to "#A9DFFF",
                "session_border" to "#496884", "completion_menu_bg" to "#0F2440",
                "completion_menu_current_bg" to "#254D73", "selection_bg" to "#2A587F",
                "shell_dollar" to "#5DB8F5", "voice_status_bg" to "#0F2440"
            ),
            spinner = mapOf(
                "waiting_faces" to listOf("(≈)", "(Ψ)", "(∿)", "(◌)", "(◠)"),
                "thinking_faces" to listOf("(Ψ)", "(∿)", "(≈)", "(⌁)", "(◌)"),
                "thinking_verbs" to listOf(
                    "charting currents", "sounding the depth", "reading foam lines",
                    "steering the trident", "tracking undertow", "plotting sea lanes",
                    "calling the swell", "measuring pressure"
                ),
                "wings" to skinWings("≈", "Ψ", "∿", "◌")
            ),
            branding = skinBranding("Poseidon", "Ψ", "Fair winds! Ψ"),
            toolPrefix = "│"
        ),
        "sisyphus" to SkinConfig(
            name = "sisyphus", description = "Sisyphean theme — austere grayscale with persistence",
            colors = mapOf(
                "banner_border" to "#B7B7B7", "banner_title" to "#F5F5F5", "banner_accent" to "#E7E7E7",
                "banner_dim" to "#5C5C5C", "banner_text" to "#D3D3D3", "ui_accent" to "#E7E7E7",
                "ui_label" to "#D3D3D3", "ui_ok" to "#919191", "ui_error" to "#E7E7E7", "ui_warn" to "#B7B7B7",
                "prompt" to "#F5F5F5", "input_rule" to "#656565", "response_border" to "#B7B7B7",
                "status_bar_bg" to "#202020", "status_bar_text" to "#D3D3D3",
                "status_bar_strong" to "#F5F5F5", "status_bar_dim" to "#6D6D6D",
                "status_bar_good" to "#B7B7B7", "status_bar_warn" to "#D3D3D3", "status_bar_bad" to "#E7E7E7",
                "status_bar_critical" to "#F5F5F5", "session_label" to "#919191",
                "session_border" to "#656565", "completion_menu_bg" to "#202020",
                "completion_menu_current_bg" to "#585858", "selection_bg" to "#666666",
                "shell_dollar" to "#E7E7E7", "voice_status_bg" to "#202020"
            ),
            spinner = mapOf(
                "waiting_faces" to listOf("(◉)", "(◌)", "(◬)", "(⬤)", "(::)"),
                "thinking_faces" to listOf("(◉)", "(◬)", "(◌)", "(○)", "(●)"),
                "thinking_verbs" to listOf(
                    "finding traction", "measuring the grade", "resetting the boulder",
                    "counting the ascent", "testing leverage", "setting the shoulder",
                    "pushing uphill", "enduring the loop"
                ),
                "wings" to skinWings("◉", "◬", "◌", "⬤")
            ),
            branding = skinBranding("Sisyphus", "◉", "The boulder waits. ◉"),
            toolPrefix = "│"
        ),
        "charizard" to SkinConfig(
            name = "charizard", description = "Volcanic theme — burnt orange and ember",
            colors = mapOf(
                "banner_border" to "#C75B1D", "banner_title" to "#FFD39A", "banner_accent" to "#F29C38",
                "banner_dim" to "#C58A45", "banner_text" to "#FFF0D4", "ui_accent" to "#F29C38",
                "ui_label" to "#FFD39A", "ui_ok" to "#4caf50", "ui_error" to "#ef5350", "ui_warn" to "#ffa726",
                "prompt" to "#FFF0D4", "input_rule" to "#C75B1D", "response_border" to "#F29C38",
                "status_bar_bg" to "#2B160E", "status_bar_text" to "#FFF0D4",
                "status_bar_strong" to "#FFD39A", "status_bar_dim" to "#826144",
                "status_bar_good" to "#6BCB77", "status_bar_warn" to "#F29C38", "status_bar_bad" to "#E2832B",
                "status_bar_critical" to "#EF5350", "session_label" to "#FFD39A",
                "session_border" to "#7B593A", "completion_menu_bg" to "#0B0503",
                "completion_menu_current_bg" to "#4A1B07", "completion_menu_meta_bg" to "#120806",
                "completion_menu_meta_current_bg" to "#5A260D", "selection_bg" to "#5A260D",
                "shell_dollar" to "#F29C38", "voice_status_bg" to "#2B160E"
            ),
            spinner = mapOf(
                "waiting_faces" to listOf("(✦)", "(▲)", "(◇)", "(<>)", "(🔥)"),
                "thinking_faces" to listOf("(✦)", "(▲)", "(◇)", "(⌁)", "(🔥)"),
                "thinking_verbs" to listOf(
                    "banking into the draft", "measuring burn", "reading the updraft",
                    "tracking ember fall", "setting wing angle", "holding the flame core",
                    "plotting a hot landing", "coiling for lift"
                ),
                "wings" to skinWings("✦", "▲", "◌", "◇")
            ),
            branding = skinBranding("Charizard", "✦", "Flame out! ✦"),
            toolPrefix = "│"
        )
    )

    /** Skin load karo — asal `load_skin`: user yaml pehle, phir built-in, phir default. */
    fun loadSkin(name: String, userSkin: SkinConfig? = null): SkinConfig {
        val builtin = BUILTIN[name]
        val base = userSkin ?: builtin ?: BUILTIN.getValue("default")
        return buildSkinConfig(base, BUILTIN.getValue("default"))
    }

    /**
     * Raw dict se SkinConfig banao — asal `_build_skin_config`:
     * colors/spinner/branding default ke upar merge hote hain;
     * light/dark palettes merge NAHI hote.
     */
    fun buildSkinConfig(data: SkinConfig, default: SkinConfig): SkinConfig {
        return data.copy(
            colors = default.colors + data.colors,
            spinner = default.spinner + data.spinner,
            branding = default.branding + data.branding,
            toolPrefix = data.toolPrefix.ifBlank { default.toolPrefix }
        )
    }

    /** Saari skins list karo — asal `list_skins` (built-in + user). */
    fun listSkins(userSkins: List<SkinConfig> = emptyList()): List<Triple<String, String, String>> {
        val result = BUILTIN.map { (name, data) ->
            Triple(name, data.description, "builtin")
        }.toMutableList()
        for (user in userSkins) {
            if (result.none { it.first == user.name }) {
                result.add(Triple(user.name, user.description, "user"))
            }
        }
        return result
    }

    /**
     * Palette resolve karo — asal `_STYLE_PALETTE` ka niyam:
     * (name, skin color key, fallback); "@x" matlab pehle wale
     * entry ki remapped value inherit karo.
     */
    fun resolvePalette(skin: SkinConfig): Map<String, String> {
        val palette = linkedMapOf<String, String>()
        for ((name, key, fallback) in STYLE_PALETTE) {
            palette[name] = skin.getColor(
                key,
                if (fallback.startsWith("@")) palette[fallback.substring(1)] ?: "" else fallback
            )
        }
        palette["badge_bg"] = skin.colors["status_bar_strong"]
            ?: skin.colors["banner_title"] ?: "#FFD700"
        palette["badge_fg"] = skin.colors["status_bar_bg"] ?: "#1a1a2e"
        return palette
    }

    /** (name, skin color key, fallback) — asal `_STYLE_PALETTE`. */
    val STYLE_PALETTE: List<Triple<String, String, String>> = listOf(
        Triple("prompt", "prompt", ""),
        Triple("input_rule", "input_rule", "#CD7F32"),
        Triple("title", "banner_title", "#FFD700"),
        Triple("text", "banner_text", "#FFF8DC"),
        Triple("dim", "banner_dim", "#555555"),
        Triple("label", "ui_label", "@title"),
        Triple("warn", "ui_warn", "#FF8C00"),
        Triple("error", "ui_error", "#FF6B6B"),
        Triple("status_bg", "status_bar_bg", "#1a1a2e"),
        Triple("status_text", "status_bar_text", "@text"),
        Triple("status_strong", "status_bar_strong", "@title"),
        Triple("status_dim", "status_bar_dim", "@dim"),
        Triple("ok", "ui_ok", "#8FBC8F"),
        Triple("status_good", "status_bar_good", "@ok"),
        Triple("status_warn", "status_bar_warn", "@warn"),
        Triple("accent", "banner_accent", "@warn"),
        Triple("status_bad", "status_bar_bad", "@accent"),
        Triple("status_critical", "status_bar_critical", "@error"),
        Triple("voice_bg", "voice_status_bg", "@status_bg"),
        Triple("menu_bg", "completion_menu_bg", "#1a1a2e"),
        Triple("menu_current_bg", "completion_menu_current_bg", "#333355"),
        Triple("menu_meta_bg", "completion_menu_meta_bg", "@menu_bg"),
        Triple("menu_meta_current_bg", "completion_menu_meta_current_bg", "@menu_current_bg")
    )

    /** Default skin ka naam — asal `display.skin` default. */
    const val DEFAULT_SKIN_NAME: String = "default"

    /** `custom_css` cap — asal 32 KiB. */
    const val CUSTOM_CSS_MAX_CHARS: Int = 32768
}

/** Active skin ka prompt symbol (ek trailing space ke saath) — asal `get_active_prompt_symbol`. */
fun skinPromptSymbol(skin: SkinConfig, fallback: String = "❯"): String {
    val cleaned = skin.getBranding("prompt_symbol", fallback).trim().ifBlank { fallback.trim() }
    return "$cleaned "
}

/** Active skin ka help header — asal `get_active_help_header`. */
fun skinHelpHeader(skin: SkinConfig, fallback: String = "(^_^)? Available Commands"): String =
    skin.getBranding("help_header", fallback)

/** Active skin ka goodbye — asal `get_active_goodbye`. */
fun skinGoodbye(skin: SkinConfig, fallback: String = "Goodbye! ☤"): String =
    skin.getBranding("goodbye", fallback)
