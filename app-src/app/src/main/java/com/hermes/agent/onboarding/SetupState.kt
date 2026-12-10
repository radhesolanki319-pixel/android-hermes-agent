package com.hermes.agent.onboarding

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Setup ki sthiti (state) aur setup ke cardon ki yaad —
 * PARITY_LIST §6 (setup/tour/tip line).
 *
 * Asal roop: `hermes_cli/setup_profile.py` —
 * - Setup profile ke marker (`.setup-profile.json`) me rehne
 *   wali sthiti: `{intro, failed_starts}` aur pura hone par
 *   `completed_at`. App jo padhta hai woh "public" roop hai
 *   (setup ki andruni bookkeeping — owner profile, band kiye
 *   toolsets — marker me hi rehti hai, bahar nahi aati).
 * - Har setup conversation ke card tathya (facts) alag file me:
 *   `setup-cards/<session_id>.json` (read_cards / record_cards) —
 *   setup_choose ke picks aur flow ki jagah yahi rehti hai.
 *
 * Android roop: sthiti ek JSON file me (wiring setup profile ke
 * home me marker wali jagah deta hai), card tathya
 * `setup-cards` directory me — aakaar aur badlaav (transitions)
 * hu-ba-hu asal jaise. File kharab ho toh Android roop crash
 * nahi karta: sthiti taazi (fresh) mani jati hai aur card khaali
 * (asal `read_json_or_empty` wali naramai cardon ke liye asal
 * me bhi hai; marker ke liye yeh Android ki apni suraksha hai).
 */

/** Setup profile ka naam (asal SETUP_PROFILE_NAME). */
const val SETUP_PROFILE_NAME: String = "hermes-setup"

/** Setup chat ka sidebar title (asal SETUP_CHAT_TITLE). */
const val SETUP_CHAT_TITLE: String = "Welcome to Hermes"

/** Itni nakaam shuruaaton par intro seen latch ho jata hai (asal MAX_FAILED_STARTS). */
const val MAX_FAILED_STARTS: Int = 3

/** Marker file ka naam setup profile ke home me (asal SETUP_PROFILE_MARKER). */
const val SETUP_STATE_FILE_NAME: String = ".setup-profile.json"

/** Card tathyon ki directory ka naam profile home ke andar (asal _CARDS_DIR). */
const val SETUP_CARDS_DIR_NAME: String = "setup-cards"

/**
 * Setup ki public sthiti (asal `_public_state` ka roop):
 * - intro: "unseen" | "seen"
 * - failedStarts: 0..MAX_FAILED_STARTS
 * - completedAt: ISO samay, ya null jab setup pura na hua ho
 */
data class SetupState(
    val intro: String = INTRO_UNSEEN,
    val failedStarts: Int = 0,
    val completedAt: String? = null
) {
    /** Asal JSON aakaar (marker file me yahi likha jata hai). */
    fun toJson(): JsonObject = buildJsonObject {
        put("intro", intro)
        put("failed_starts", failedStarts)
        if (completedAt != null) put("completed_at", completedAt)
    }

    companion object {
        const val INTRO_UNSEEN: String = "unseen"
        const val INTRO_SEEN: String = "seen"

        /** Taazi sthiti (asal _FRESH_STATE). */
        val FRESH: SetupState = SetupState()

        /** JSON se sthiti; pehchan wale patte hi padhe jate hain. */
        fun fromJson(obj: JsonObject): SetupState = SetupState(
            intro = (obj["intro"] as? JsonPrimitive)?.contentOrNull ?: INTRO_UNSEEN,
            failedStarts = (obj["failed_starts"] as? JsonPrimitive)?.intOrNull ?: 0,
            completedAt = (obj["completed_at"] as? JsonPrimitive)?.contentOrNull
        )
    }
}

/**
 * Setup sthiti ka seam. Production me FileSetupStateStore;
 * jaanch me nakli store ya asal file store (temp dir par).
 */
interface SetupStateStore {
    /** Sthiti maujood hai (setup kabhi shuru hua tha)? */
    fun hasState(): Boolean

    /**
     * Sthiti na ho toh taazi bana kar likho (asal
     * `ensure_setup_profile` ka sthiti-wala hissa); ho toh wahi
     * lautao.
     */
    fun ensureState(): SetupState

    /** Ab ki sthiti; na ho toh taazi (fresh). */
    fun readState(): SetupState

    /** Ek nakaam shuruaat ginon (asal `record_failed_start`). */
    fun recordFailedStart(): SetupState

    /** Intro dekha hua mark karo (asal `mark_intro_seen`). */
    fun markIntroSeen(): SetupState

    /** Setup pura hua mark karo (asal `mark_completed`). */
    fun markCompleted(): SetupState
}

/**
 * JSON file par based [SetupStateStore] — likhna atomic hai
 * (temp file + rename), bilkul asal `atomic_json_write` jaise.
 *
 * @param stateFile marker file (wiring setup profile ke home
 *   me `.setup-profile.json` deta hai)
 * @param nowIso pura hone ka samay dene wala (jaanch me nakli
 *   ghadi); asal UTC ISO samay deta hai
 */
class FileSetupStateStore(
    private val stateFile: File,
    private val nowIso: () -> String = { java.time.Instant.now().toString() }
) : SetupStateStore {

    override fun hasState(): Boolean = stateFile.isFile

    override fun ensureState(): SetupState {
        if (hasState()) return readState()
        AtomicJsonIo.writeObject(stateFile, SetupState.FRESH.toJson())
        return SetupState.FRESH
    }

    override fun readState(): SetupState {
        if (!stateFile.isFile) return SetupState.FRESH
        val obj = AtomicJsonIo.readObject(stateFile)
        return if (obj.isEmpty()) SetupState.FRESH else SetupState.fromJson(obj)
    }

    override fun recordFailedStart(): SetupState = change { state ->
        val failed = minOf(state.failedStarts + 1, MAX_FAILED_STARTS)
        state.copy(
            failedStarts = failed,
            intro = if (failed == MAX_FAILED_STARTS) SetupState.INTRO_SEEN else state.intro
        )
    }

    override fun markIntroSeen(): SetupState =
        change { state -> state.copy(intro = SetupState.INTRO_SEEN) }

    override fun markCompleted(): SetupState = change { state ->
        state.copy(intro = SetupState.INTRO_SEEN, completedAt = nowIso())
    }

    private fun change(transform: (SetupState) -> SetupState): SetupState {
        if (!hasState()) return SetupState.FRESH
        val updated = transform(readState())
        AtomicJsonIo.writeObject(stateFile, updated.toJson())
        return updated
    }
}

/**
 * Ek setup conversation ke card tathya (asal read_cards /
 * record_cards ka seam): session id ke naam wali JSON file.
 */
interface SetupCardsStore {
    /** Is session ke card tathya; na hon toh khaali object. */
    fun readCards(sessionId: String): JsonObject

    /** Card tathya likho (atomic). */
    fun recordCards(sessionId: String, cards: JsonObject)
}

/**
 * `setup-cards/<session_id>.json` par based [SetupCardsStore]
 * (asal `_cards_path`) — kharab file khaali mani jati hai
 * (asal `read_json_or_empty`).
 */
class FileSetupCardsStore(
    private val cardsDir: File
) : SetupCardsStore {

    override fun readCards(sessionId: String): JsonObject =
        AtomicJsonIo.readObject(cardsFile(sessionId))

    override fun recordCards(sessionId: String, cards: JsonObject) {
        AtomicJsonIo.writeObject(cardsFile(sessionId), cards)
    }

    private fun cardsFile(sessionId: String): File {
        // Session id app ka apna banaya hua hota hai; raaste
        // (path) wale akshar aaye toh file bahar nikal sakti
        // hai — isliye saaf inkaar.
        require(
            sessionId.isNotBlank() && !sessionId.contains('/') &&
                !sessionId.contains('\\') && !sessionId.contains("..")
        ) { "Invalid session id for setup cards: $sessionId" }
        return File(cardsDir, "$sessionId.json")
    }
}

/**
 * Asal `read_state` ka pradarshan (display) roop: setup sthiti
 * ho toh wahi; na ho toh returning-user latch dekho — latch
 * seen ho toh intro seen wali taazi sthiti, warna taazi.
 */
fun displaySetupState(stateStore: SetupStateStore, seenStore: OnboardingSeenStore): SetupState {
    if (stateStore.hasState()) return stateStore.readState()
    return if (seenStore.isSeen(SETUP_INTRO_FLAG)) {
        SetupState(intro = SetupState.INTRO_SEEN)
    } else {
        SetupState.FRESH
    }
}

/**
 * Asal `settle_returning_user`: pehle launch par, jab setup
 * sthiti abhi bani hi nahi aur install par pehle ka istemal
 * (history) hai, toh intro ko seen latch kar do — purane user
 * ko first-run guide dobara nahi dikhta. Latch alag rakha hai
 * taaki bina setup sthiti wali install bhi har boot par seen
 * hi padhi jaye.
 */
fun settleReturningUser(
    stateStore: SetupStateStore,
    seenStore: OnboardingSeenStore,
    installHasHistory: () -> Boolean
) {
    if (stateStore.hasState() || seenStore.isSeen(SETUP_INTRO_FLAG)) return
    if (installHasHistory()) {
        seenStore.markSeen(SETUP_INTRO_FLAG)
    }
}

/** JSON file ka atomic padhna/likhna (asal atomic_json_write + read_json_or_empty). */
internal object AtomicJsonIo {
    private val json = Json { ignoreUnknownKeys = true }

    /** File se JsonObject; file na ho ya kharab ho toh khaali object. */
    fun readObject(file: File): JsonObject {
        return try {
            if (!file.isFile) return JsonObject(emptyMap())
            val parsed = json.parseToJsonElement(file.readText(Charsets.UTF_8))
            parsed as? JsonObject ?: JsonObject(emptyMap())
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    /** Pehle temp file, phir rename — aadha likha kabhi nahi dikhta. */
    fun writeObject(file: File, obj: JsonObject) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(Json.encodeToString(JsonElement.serializer(), obj), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // Rename na ho toh seedha likh kar temp saaf karo.
            file.writeText(Json.encodeToString(JsonElement.serializer(), obj), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
