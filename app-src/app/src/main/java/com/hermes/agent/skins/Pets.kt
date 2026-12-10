package com.hermes.agent.skins

/**
 * Pets (petdex mascot) — PARITY_LIST §11 "Pets / skins / themes" (pet hissa).
 *
 * Asal roop: `hermes_cli/pets.py` (CLI subcommand) + `agent/pet/`
 * (store, manifest, render, constants, state).
 *
 * Pet kya hai: ek spritesheet (atlas) + meta — terminal me animate
 * hota hai (kitty/iTerm2/sixel graphics ho to image, warna
 * truecolor half-block fallback; "unicode" mode text art). Har pet
 * ke states hote hain (idle/wave/run/failed/review/jump/waiting);
 * har state ke 6 frames hote hain, poora loop 1100 ms.
 *
 * Config keys (asal `display.pet.*`):
 * - `enabled` (default false), `slug` (active pet), `scale`
 *   (default 0.33, clamp 0.1–3.0 — ek knob har surface resize
 *   karta hai), `render_mode` ("auto"), `unicode_cols` (0 = auto).
 * - Gallery: public petdex manifest (remote) se list/install;
 *   install zip download karke pets dir me nikalta hai.
 * - `/pet` toggle karta hai; `/pet list` gallery; `/pet <slug>`
 *   adopt karta hai; `/pet scale <n>` resize; `/pet off` band.
 *
 * Android roop — imaandaar seema:
 * - Terminal graphics protocols (kitty/iTerm2/sixel) phone par
 *   nahi hain. Pet chat screen me dikhta hai: spritesheet ke
 *   frames Bitmap me decode hokar animate hote hain; "unicode"
 *   mode text art ke roop me. Renderer yahan seam hai —
 *   [PetFrameProvider] host lagata hai (Bitmap decode).
 * - Gallery manifest HTTP se aata hai (host OkHttp lagata hai);
 *   install zip download + extract host karta hai.
 * - Generated pets (`hatch` — description se naya pet banana)
 *   server-side generation mangta hai; yahan sirf request model
 *   hai, generation host/server ka kaam hai.
 */

/** Pet animation state — asal `PetState` (agent/pet/constants.py). */
enum class PetState(val value: String) {
    IDLE("idle"),
    WAVE("wave"),
    RUN("run"),
    FAILED("failed"),
    REVIEW("review"),
    JUMP("jump"),
    WAITING("waiting");

    companion object {
        fun fromValue(value: String?): PetState? {
            val v = value?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.value == v }
        }
    }
}

/** Spritesheet constants — asal `agent/pet/constants.py`. */
object PetConstants {
    const val FRAME_W: Int = 192
    const val FRAME_H: Int = 208
    const val FRAMES_PER_STATE: Int = 6
    /** Ek state ka poora loop — asal `LOOP_MS = 1100`. */
    const val LOOP_MS: Long = 1100
    const val DEFAULT_SCALE: Double = 0.33
    const val MIN_SCALE: Double = 0.1
    const val MAX_SCALE: Double = 3.0
    /** Unicode mode cols — asal `BASE_UNICODE_COLS = FRAME_W // 8`. */
    const val BASE_UNICODE_COLS: Int = FRAME_W / 8
    const val UNICODE_MIN_COLS: Int = 16
}

/** Legacy 8-row atlas order (asal `LEGACY_STATE_ROWS`). */
val PET_LEGACY_STATE_ROWS: List<String> =
    listOf("idle", "wave", "run", "failed", "review", "jump", "extra1", "extra2")

/** Current 9-row atlas order (asal `CODEX_STATE_ROWS` / `STATE_ROWS`). */
val PET_STATE_ROWS: List<String> = listOf(
    "idle", "running-right", "running-left", "waving", "jumping",
    "failed", "waiting", "running", "review"
)

/** Hermes naam -> Codex row naam (asal `_CODEX_NAMES`). */
val PET_CODEX_NAMES: Map<String, String> = mapOf(
    "wave" to "waving", "jump" to "jumping", "run" to "running"
)

/** State ke accepted row-name aliases — asal `state_aliases_for`. */
fun petStateAliases(state: PetState): List<String> {
    val codex = PET_CODEX_NAMES[state.value]
    return if (codex != null) listOf(state.value, codex) else listOf(state.value)
}

/** Spritesheet ke row_count ke hisaab se taxonomy — asal `state_rows_for_grid`. */
fun petStateRowsForGrid(rowCount: Int?): List<String> {
    val rows = rowCount ?: 0
    return if (rows >= PET_STATE_ROWS.size) PET_STATE_ROWS else PET_LEGACY_STATE_ROWS
}

/** State ka spritesheet row index (clamp, kabhi fail nahi) — asal `state_row_index`. */
fun petStateRowIndex(state: PetState, rowCount: Int? = null): Int {
    val rows = petStateRowsForGrid(rowCount)
    for (name in petStateAliases(state)) {
        val idx = rows.indexOf(name)
        if (idx >= 0) return idx
    }
    return 0 // 0 = idle row
}

/** Scale clamp — asal `clamp_scale` (0.1–3.0). */
fun clampPetScale(scale: Double): Double = scale.coerceIn(PetConstants.MIN_SCALE, PetConstants.MAX_SCALE)

/** Scale se unicode cols — asal `cols_for_scale` / `resolve_cols`. */
fun petColsForScale(scale: Double, unicodeCols: Int = 0): Int {
    if (unicodeCols > 0) return unicodeCols
    val cols = (PetConstants.BASE_UNICODE_COLS * scale).toInt()
    return maxOf(PetConstants.UNICODE_MIN_COLS, cols)
}

/** Render mode — asal `pets.py` show + `render.resolve_mode`. */
enum class PetRenderMode(val value: String) {
    AUTO("auto"),
    KITTY("kitty"),
    ITERM("iterm"),
    SIXEL("sixel"),
    UNICODE("unicode");

    companion object {
        fun fromValue(value: String?): PetRenderMode {
            val v = value?.trim()?.lowercase() ?: return AUTO
            return entries.firstOrNull { it.value == v } ?: AUTO
        }
    }
}

/** Gallery ki ek row — asal `ManifestEntry` (agent/pet/manifest.py). */
data class PetManifestEntry(
    val slug: String,
    val displayName: String,
    val kind: String = "pet",
    val submittedBy: String = "",
    val spritesheetUrl: String = "",
    val petJsonUrl: String = "",
    val zipUrl: String = ""
) {
    companion object {
        /** Manifest JSON dict se banao — asal `from_dict`. */
        fun fromMap(data: Map<String, Any?>): PetManifestEntry = PetManifestEntry(
            slug = (data["slug"] as? String)?.trim().orEmpty(),
            displayName = (data["displayName"] as? String)?.takeIf { it.isNotBlank() }
                ?: (data["slug"] as? String).orEmpty(),
            kind = (data["kind"] as? String)?.takeIf { it.isNotBlank() } ?: "pet",
            submittedBy = (data["submittedBy"] as? String).orEmpty(),
            spritesheetUrl = (data["spritesheetUrl"] as? String).orEmpty(),
            petJsonUrl = (data["petJsonUrl"] as? String).orEmpty(),
            zipUrl = (data["zipUrl"] as? String).orEmpty()
        )
    }
}

/** Disk par installed pet — asal `InstalledPet` (agent/pet/store.py). */
data class InstalledPet(
    val slug: String,
    val displayName: String,
    val description: String = "",
    val directory: String = "",
    val spritesheetPath: String = "",
    /** "generator" = locally hatched; "" = petdex install. */
    val createdBy: String = ""
) {
    /** Spritesheet file maujood hai ya nahi — asal `exists`. */
    val exists: Boolean get() = spritesheetPath.isNotBlank()
    /** Locally hatched hai ya nahi — asal `generated`. */
    val generated: Boolean get() = createdBy == "generator"
}

/** Pet display config — asal `display.pet.*` section. */
data class PetConfig(
    val enabled: Boolean = false,
    val slug: String = "",
    val scale: Double = PetConstants.DEFAULT_SCALE,
    val renderMode: PetRenderMode = PetRenderMode.AUTO,
    val unicodeCols: Int = 0
) {
    companion object {
        /** Config map se banao. */
        fun fromMap(map: Map<String, Any?>): PetConfig {
            fun bool(key: String, default: Boolean): Boolean =
                when (val v = map[key]) {
                    is Boolean -> v
                    is String -> v.lowercase() in setOf("1", "true", "yes", "on", "enabled")
                    is Number -> v.toInt() != 0
                    else -> default
                }
            val scaleRaw = (map["scale"] as? Number)?.toDouble() ?: PetConstants.DEFAULT_SCALE
            return PetConfig(
                enabled = bool("enabled", false),
                slug = (map["slug"] as? String).orEmpty(),
                scale = clampPetScale(scaleRaw),
                renderMode = PetRenderMode.fromValue(map["render_mode"] as? String),
                unicodeCols = (map["unicode_cols"] as? Number)?.toInt() ?: 0
            )
        }
    }

    /** Config map me likhne ke liye (host save karta hai). */
    fun toMap(): Map<String, Any> = mapOf(
        "enabled" to enabled,
        "slug" to slug,
        "scale" to scale,
        "render_mode" to renderMode.value,
        "unicode_cols" to unicodeCols
    )
}

/**
 * Pet frames ka seam — host spritesheet se frame nikalta hai.
 * Frame index 0..FRAMES_PER_STATE-1; state ke hisaab se row.
 * Android par Bitmap milta hai; yahan `Any` isliye hai taaki
 * pure-Kotlin fixture bina Android ke chal sake — host apna
 * type cast karke istemal kare.
 */
interface PetFrameProvider {
    /** Is pet ke is state me kitne frames hain (default 6)? */
    fun frameCount(state: PetState): Int
    /** Frame (row = state, col = index). Null = frame nahi hai. */
    fun frame(state: PetState, index: Int): Any?
    /** Renderer available hai ya nahi (spritesheet maujood)? */
    val available: Boolean
}

/**
 * Pet display manager — asal `hermes_cli/pets.py` ke
 * `toggle_pet_display` / `set_pet_scale` + `/pet` command ka
 * pure hissa. Storage (config save, pets dir) host karta hai —
 * yahan sirf faisle hain.
 */
object PetDisplay {

    /**
     * Scale set karo — asal `set_pet_scale`: number na ho to
     * error (kuch likha nahi jata); warna clamp karke lagao.
     * Returns (appliedScale, errorMessage?).
     */
    fun setScale(value: Any?): Pair<Double, String?> {
        val number = when (value) {
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        } ?: return Pair(0.0, "not a number: $value — try a value like 0.5")
        return Pair(clampPetScale(number), null)
    }

    /**
     * Toggle — asal `toggle_pet_display`: enabled ho to band karo;
     * band ho aur pet ho to chalu karo; koi pet installed na ho to
     * pehla installed pet active banao; kuch bhi na ho to error.
     * Returns (newEnabled, petDisplayName?, error?).
     */
    fun toggle(
        config: PetConfig,
        activePet: InstalledPet?,
        installed: List<InstalledPet>
    ): Triple<Boolean, String?, String?> {
        if (config.enabled) {
            return Triple(false, activePet?.displayName, null)
        }
        val pet = activePet ?: installed.firstOrNull()
        if (pet == null) {
            return Triple(
                false, null,
                "no pets installed — /pet list to browse, or /pet <slug> to adopt"
            )
        }
        return Triple(true, pet.displayName, null)
    }

    /** Gallery filter — asal `_cmd_list` ka query (slug/name substring). */
    fun filterGallery(entries: List<PetManifestEntry>, query: String): List<PetManifestEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.filter { q in it.slug.lowercase() || q in it.displayName.lowercase() }
    }

    /** Slug saaf karo — asal `store._safe_slug` jaisa (khali/galat mana). */
    fun safeSlug(slug: String?): String? {
        val s = slug?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return null
        if (!s.matches(Regex("[a-z0-9][a-z0-9_-]*"))) return null
        return s
    }

    /** Frame delay — asal: LOOP_MS / frame_count (min 0.05s). */
    fun frameDelayMs(frameCount: Int): Long {
        val count = maxOf(1, frameCount)
        return maxOf(50L, PetConstants.LOOP_MS / count)
    }
}
