package com.hermes.agent.surfaces

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * REPL prompt history — PARITY_LIST §11 (CLI REPL) ka hissa.
 *
 * Asal roop: `cli.py` ki REPL prompt_toolkit ki `FileHistory` par
 * chalti hai — file `~/.hermes/.hermes_history`
 * (`hermes_cli/cli_init_mixin.py`: `self._history_file =
 * _hermes_home / ".hermes_history"`, `cli_tui_mixin.py` me
 * `history=FileHistory(...)`).
 *
 * FileHistory ka wire format (prompt_toolkit):
 * - Har entry se pehle ek comment line: `# <datetime>`.
 * - Entry ki har line `+` prefix ke saath likhi jati hai (multiline
 *   entry ki saari lines ek hi entry hoti hain).
 * - Entries ke beech ek khaali line.
 *
 * Yaha wahi format rakha hai taaki Android REPL ki history asal
 * format se badli ja sake. Store seam ke peeche hai — file wala
 * asal roop, memory wala jaanch ke liye.
 */
interface ReplHistoryStore {
    /** Saari entries, purani se nayi (jis kram me likhi gayin). */
    fun load(): List<String>

    /** Ek entry jodo (submit par). */
    fun append(entry: String)
}

/** Sirf memory me rehne wala store — jaanch aur asthaayi istemal. */
class InMemoryReplHistoryStore : ReplHistoryStore {
    private val entries = mutableListOf<String>()

    override fun load(): List<String> = entries.toList()

    override fun append(entry: String) {
        entries.add(entry)
    }
}

/**
 * File par FileHistory format me likhne wala store.
 *
 * [nowStamp] seam hai taaki jaanch me samay pakka rakha ja sake;
 * asal istemal me vartaman samay ka stamp banta hai.
 */
class FileReplHistoryStore(
    private val file: File,
    private val nowStamp: () -> String = {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.US).format(Date())
    }
) : ReplHistoryStore {

    override fun load(): List<String> {
        if (!file.isFile) return emptyList()
        return parseFileHistory(file.readText(Charsets.UTF_8))
    }

    override fun append(entry: String) {
        file.parentFile?.mkdirs()
        val sb = StringBuilder()
        if (file.isFile && file.length() > 0) sb.append('\n')
        sb.append("# ").append(nowStamp()).append('\n')
        for (line in entry.split('\n')) {
            sb.append('+').append(line).append('\n')
        }
        file.appendText(sb.toString(), Charsets.UTF_8)
    }

    companion object {
        /**
         * FileHistory format ko entries me todo. Comment lines
         * (`#` se shuru) aur khaali lines entry ko band karti hain;
         * `+` wali lines current entry me judti hain. Jo line kisi
         * hisse me na aaye use chhod diya jata hai (bhrasht file par
         * bhi jitna bacha mile, utna mile).
         */
        fun parseFileHistory(text: String): List<String> {
            val out = mutableListOf<String>()
            val current = mutableListOf<String>()
            fun flush() {
                if (current.isNotEmpty()) {
                    out.add(current.joinToString("\n"))
                    current.clear()
                }
            }
            for (raw in text.split('\n')) {
                val line = raw.removeSuffix("\r")
                when {
                    line.startsWith("+") -> current.add(line.substring(1))
                    line.startsWith("#") -> flush()
                    line.isEmpty() -> flush()
                    else -> flush()
                }
            }
            flush()
            return out
        }

        /** Ek entry ko FileHistory format ke tukde me badlo. */
        fun formatEntry(entry: String, stamp: String): String {
            val sb = StringBuilder()
            sb.append("# ").append(stamp).append('\n')
            for (line in entry.split('\n')) {
                sb.append('+').append(line).append('\n')
            }
            return sb.toString()
        }
    }
}

/**
 * History me upar/neeche ghoomna — prompt_toolkit ke vyavhaar jaisa:
 * pehli baar upar jane par jo aadha likha draft hai woh bacha liya
 * jata hai; sabse nayi entry se aage jane par wahi draft wapas
 * milta hai. Submit ke baad [reset] bulana hota hai.
 */
class ReplHistoryNavigator(private val store: ReplHistoryStore) {
    private var entries: List<String> = store.load()

    /** Navigation ki jagah: -1 matlab sabse nayi (koi recall nahi). */
    private var index = -1

    /** Recall shuru karte waqt bachaya gaya aadha draft. */
    private var draft: String = ""

    fun refresh() {
        entries = store.load()
        reset()
    }

    fun reset() {
        index = -1
        draft = ""
    }

    /** Up (purani entry). Na mile toh null (jo hai wahi rahe). */
    fun previous(currentText: String): String? {
        if (entries.isEmpty()) return null
        if (index == -1) {
            draft = currentText
            index = entries.size - 1
        } else if (index > 0) {
            index -= 1
        } else {
            return null
        }
        return entries[index]
    }

    /** Down (nayi entry); sabse nayi se aage draft wapas. */
    fun next(): String? {
        if (index == -1) return null
        if (index < entries.size - 1) {
            index += 1
            return entries[index]
        }
        index = -1
        return draft
    }

    /** Abhi recall ki hui entry ka index (-1 = koi nahi). */
    fun currentIndex(): Int = index

    fun size(): Int = entries.size
}
