package com.hermes.agent.agent

import java.text.NumberFormat
import java.util.Locale

/**
 * HARNESS-ONLY stub — `MicroCompaction` ka khada roop.
 *
 * Production code (`ContextEngine.kt`) asal `MicroCompaction.kt` ko
 * import karta hai, jo `SessionDao`/`OpenAiClient` khinchta hai aur
 * standalone kotlinc harness me compile nahi hota. `elideMiddle` /
 * `elisionMarker` yaha asal file se VERBATIM copy hain (isiliye oracle
 * inhe asal Python `elide_middle` se mila kar jaanchta hai); baaki
 * MicroCompaction yaha nahi hai.
 */
class MicroCompaction {
    companion object {
        /** Beech elide karo (asal `elide_middle` + `_elision_marker`). */
        fun elideMiddle(text: String, head: Int, tail: Int): String {
            if (text.length <= head + tail) return text
            val marker = elisionMarker(omitted = text.length - head - tail, total = text.length)
            return text.take(head) + marker + text.takeLast(tail)
        }

        fun elisionMarker(omitted: Int, total: Int): String {
            val fmt = NumberFormat.getInstance(Locale.US)
            return "⟪HERMES-CONTEXT-COMPRESSION: ${fmt.format(omitted)} of ${fmt.format(total)} " +
                "chars omitted here by Hermes's context compressor.⟫"
        }
    }
}
