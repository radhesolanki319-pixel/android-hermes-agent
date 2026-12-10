package com.hermes.agent.surfaces

import java.io.File

/**
 * REPL ke input likhne ke niyam — PARITY_LIST §11 (CLI REPL).
 *
 * Asal roop `hermes_cli/cli_terminal_input.py` aur
 * `hermes_cli/cli_tui_mixin.py` se liya gaya hai:
 * - Enter hamesha submit karta hai; Ctrl+J tab newline deta hai
 *   jab multiline shortcuts chalu hon
 *   (`display.cli_multiline_shortcuts`, default chalu).
 * - Line ke aakhir me backslash ho toh Enter submit ki jagah
 *   newline bana deta hai (backslash + spaces/tabs + line-end).
 * - Aakhri badlav ke 50 ms ke andar aaya Enter chipkaye gaye
 *   (paste/dictation) text ki newline samjha jata hai, submit
 *   nahi (asal sthirank 0.05 second).
 * - Bada paste chipkane par woh file me bachakar ek chhota
 *   placeholder ban jata hai: rekha ginati >= 5 ya akshar
 *   >= 2000; buffer slash se shuru ho toh collapse nahi hota.
 * - Ctrl+S ka stash (`hermes_cli/prompt_stash.py`) — aadhe draft
 *   ko park karne ki stack.
 */
enum class ReplKey { ENTER, CTRL_J }

enum class ReplKeyOutcome { SUBMIT, INSERT_NEWLINE, CONTINUE_COMPOSING }

object ReplInputRules {
    /** Itne ms ke andar ka Enter paste ki newline hai. */
    const val RAPID_ENTER_WINDOW_MS: Long = 50L

    private val BACKSLASH_CONTINUATION = Regex("""\\[ \t]*$""")

    /** Line ke aakhir me backslash-jari hai kya. */
    fun isBackslashContinuation(text: String): Boolean =
        BACKSLASH_CONTINUATION.containsMatchIn(text)

    /** Trailing backslash hata kar newline jodo. */
    fun applyBackslashContinuation(text: String): String =
        text.replace(BACKSLASH_CONTINUATION, "") + "\n"

    /**
     * Ek key dabane ka natija.
     *
     * @param msSinceLastChange aakhri buffer badlav se beeta samay
     *   (paste pehchan ke liye); pata na ho toh [Long.MAX_VALUE] do.
     * @param ctrlJAlwaysNewline kuch mahol (Windows Terminal, WSL,
     *   Ghostty) Ctrl+Enter ko Ctrl+J bana kar bhejte hain — waha
     *   Ctrl+J hamesha newline hai.
     */
    fun onKey(
        key: ReplKey,
        bufferText: String,
        multilineShortcutsEnabled: Boolean = true,
        ctrlJAlwaysNewline: Boolean = false,
        msSinceLastChange: Long = Long.MAX_VALUE
    ): ReplKeyOutcome {
        return when (key) {
            ReplKey.ENTER -> {
                if (msSinceLastChange < RAPID_ENTER_WINDOW_MS) {
                    ReplKeyOutcome.INSERT_NEWLINE
                } else if (isBackslashContinuation(bufferText)) {
                    ReplKeyOutcome.CONTINUE_COMPOSING
                } else {
                    ReplKeyOutcome.SUBMIT
                }
            }
            ReplKey.CTRL_J -> {
                if (multilineShortcutsEnabled || ctrlJAlwaysNewline) {
                    ReplKeyOutcome.INSERT_NEWLINE
                } else {
                    ReplKeyOutcome.SUBMIT
                }
            }
        }
    }

    /** Paste ke baad line-endings ko ek jaisa karo (CRLF/CR -> LF). */
    fun normalizePastedText(text: String): String =
        text.replace("\r\n", "\n").replace("\r", "\n")

    /**
     * Bina bracketed-paste wale mahol ke liye paste ki pehchan
     * (fallback): ek badlav me 1 se zyada akshar jude, ya newline
     * ginati 4+ badhi.
     */
    fun looksLikePaste(charsAdded: Int, newlinesAdded: Int): Boolean =
        charsAdded > 1 || newlinesAdded >= 4
}

/** Chipkaya bada text jaha bache — seam (file asal roop hai). */
interface PasteStore {
    /** Text bachao; wapas woh path/ref do jo placeholder me dikhe. */
    fun save(text: String, counter: Int, timeStamp: String): String
}

/** Asal pastes folder wala store (paste_<n>_<HHMMSS>.txt). */
class FilePasteStore(private val dir: File) : PasteStore {
    override fun save(text: String, counter: Int, timeStamp: String): String {
        dir.mkdirs()
        val file = File(dir, "paste_${counter}_$timeStamp.txt")
        file.writeText(text, Charsets.UTF_8)
        return file.absolutePath
    }
}

/** Memory wala store — jaanch ke liye; path ki jagah nakli ref. */
class InMemoryPasteStore : PasteStore {
    val saved = mutableListOf<String>()
    override fun save(text: String, counter: Int, timeStamp: String): String {
        saved.add(text)
        return "memory://pastes/paste_${counter}_$timeStamp.txt"
    }
}

sealed interface PasteOutcome {
    /** Chhota paste — jaisa hai waisa buffer me jodo. */
    data class Insert(val text: String) : PasteOutcome

    /** Bada paste — file me bacha; buffer me sirf placeholder. */
    data class Collapsed(val placeholder: String, val lineCount: Int, val charCount: Int) : PasteOutcome
}

/**
 * Paste collapse ki mashin (asal collapse + threshold ka port).
 *
 * Ginati asal jaisi: placeholder me line ginati = newline
 * ginati + 1. Counter har collapse par badhta hai, 1 se shuru.
 */
class PasteCollapser(
    private val store: PasteStore,
    private val timeStamp: () -> String = {
        java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).format(java.util.Date())
    }
) {
    private var counter = 0

    fun collapseCount(): Int = counter

    fun maybeCollapse(
        pastedText: String,
        currentBufferText: String,
        lineThreshold: Int = 5,
        charThreshold: Int = 2000
    ): PasteOutcome {
        val text = ReplInputRules.normalizePastedText(pastedText)
        val lines = text.count { it == '\n' } + 1
        val linesHit = lineThreshold > 0 && lines >= lineThreshold
        val charsHit = charThreshold > 0 && text.length >= charThreshold
        val over = linesHit || charsHit
        if (!over || currentBufferText.trim().startsWith("/")) {
            return PasteOutcome.Insert(text)
        }
        counter += 1
        val ref = store.save(text, counter, timeStamp())
        val placeholder = "[Pasted text #$counter: $lines lines → $ref]"
        return PasteOutcome.Collapsed(placeholder, lines, text.length)
    }
}

/** Stash ki ek entry (asal StashEntry — images yaha naam se). */
data class StashEntry(
    val text: String,
    val imageRefs: List<String> = emptyList(),
    val stashedAtMillis: Long = 0L,
    val preview: String = ""
)

enum class StashAction { NOOP, STASHED, RESTORED, OPEN_PANEL, CLOSE_PANEL }

data class StashResult(val action: StashAction, val restored: StashEntry? = null)

/**
 * Ctrl+S prompt stash — `hermes_cli/prompt_stash.py` ka seedha
 * port. Stack sabse-nayi-pehle kram me rehti hai; zyada se zyada
 * [MAX_ITEMS] entries (purani khud hat jati hai).
 */
class PromptStash(
    private val maxItems: Int = MAX_ITEMS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val items = mutableListOf<StashEntry>()

    var panelOpen: Boolean = false
        private set
    var panelCursor: Int = 0
        private set

    fun size(): Int = items.size

    fun entries(): List<StashEntry> = items.toList()

    fun peek(index: Int = 0): StashEntry? = items.getOrNull(index)

    /** Status bar ka nishan: khaali ho toh "", warna ginati. */
    fun indicator(): String {
        val n = items.size
        if (n == 0) return ""
        return if (panelOpen) "STASH $n ^" else "STASH $n"
    }

    /** Composer ke placeholder me dikhne wala sanket. */
    fun placeholderHint(): String {
        val n = items.size
        return when {
            n == 0 -> ""
            n == 1 -> "Ctrl+S to restore: ${items[0].preview}"
            else -> "Ctrl+S to browse $n stashed drafts"
        }
    }

    /** Draft park karo. Khaali draft (bina images) park nahi hota. */
    fun stash(text: String, imageRefs: List<String> = emptyList()): Boolean {
        if (text.isBlank() && imageRefs.isEmpty()) return false
        val entry = StashEntry(
            text = text,
            imageRefs = imageRefs,
            stashedAtMillis = clock(),
            preview = buildPreview(text).ifEmpty { "(images only)" }
        )
        items.add(0, entry)
        while (items.size > maxItems) items.removeAt(items.size - 1)
        closePanel()
        return true
    }

    /** Index wali entry nikalo (default sabse nayi). */
    fun pop(index: Int = 0): StashEntry? {
        if (index !in items.indices) return null
        val entry = items.removeAt(index)
        if (items.isEmpty()) panelOpen = false
        panelCursor = clampCursor(panelCursor)
        return entry
    }

    fun clear() {
        items.clear()
        closePanel()
    }

    fun openPanel(): Boolean {
        if (items.isEmpty()) return false
        panelOpen = true
        panelCursor = 0
        return true
    }

    fun closePanel() {
        panelOpen = false
        panelCursor = 0
    }

    fun moveCursor(delta: Int): Int {
        panelCursor = clampCursor(panelCursor + delta)
        return panelCursor
    }

    fun deleteAtCursor(): Boolean {
        if (items.isEmpty()) return false
        items.removeAt(clampCursor(panelCursor))
        if (items.isEmpty()) closePanel() else panelCursor = clampCursor(panelCursor)
        return true
    }

    fun restoreAtCursor(): StashEntry? {
        if (items.isEmpty()) return null
        val result = pop(clampCursor(panelCursor))
        closePanel()
        return result
    }

    /** Ek Ctrl+S dabane ka poora faisla (asal resolve_ctrl_s). */
    fun onCtrlS(bufferText: String, imageRefs: List<String> = emptyList()): StashResult {
        if (panelOpen) {
            closePanel()
            return StashResult(StashAction.CLOSE_PANEL)
        }
        if (bufferText.isNotBlank() || imageRefs.isNotEmpty()) {
            return StashResult(if (stash(bufferText, imageRefs)) StashAction.STASHED else StashAction.NOOP)
        }
        return when (items.size) {
            0 -> StashResult(StashAction.NOOP)
            1 -> StashResult(StashAction.RESTORED, pop(0))
            else -> {
                openPanel()
                StashResult(StashAction.OPEN_PANEL)
            }
        }
    }

    private fun clampCursor(value: Int): Int =
        if (items.isEmpty()) 0 else value.coerceIn(0, items.size - 1)

    companion object {
        const val MAX_ITEMS = 20
        const val PREVIEW_WIDTH = 60

        /** Multiline draft ki ek-line preview (asal build_preview). */
        fun buildPreview(text: String, width: Int = PREVIEW_WIDTH): String {
            if (text.isEmpty()) return ""
            var flat = text.replace("\r\n", "\n").replace("\r", "\n")
            flat = flat.replace("\n", " ⏎ ").replace("\t", " ")
            flat = flat.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (width > 1 && flat.length > width) {
                return flat.substring(0, width - 1) + "…"
            }
            return flat
        }
    }
}
