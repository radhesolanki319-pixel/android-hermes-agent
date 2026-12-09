package com.hermes.agent.tools

/**
 * Snowball English stemmer (Porter2) — asal `tool_search_catalog.py`
 * ke `_stem` / `_tokenize` ka Kotlin port. Python side
 * `snowballstemmer` (English) istemal karta hai; yaha wahi algorithm
 * haath se likha hai (JVM par koi Snowball library nahi hai).
 *
 * Niyam (tartarus.org/porter2 — asal spec):
 * - R1: pehle vowel ke baad wale pehle non-vowel ke baad ka hissa
 *   (kam se kam 3 akshar pehle hon); shabd `gener`/`commun`/`arsen`
 *   se shuru ho toh R1 us prefix ke baad. R2: R1 ke andar wahi niyam.
 * - Vowel: a e i o u + y (y shabd ke shuru me ya vowel ke baad
 *   consonant hai, warna vowel).
 * - Short syllable: (a) non-vowel + vowel + non-vowel (w/x/Y nahi),
 *   (b) shabd ke shuru me vowel + non-vowel. Short word = aakhri
 *   short syllable par khatm ho + R1 khaali ho.
 * - Steps 0–5 neeche — har step ka suffix R1/R2 ke andar hi badalta
 *   hai (R1/R2 asal shabd par ek baar nikalte hain, absolute rehte hain).
 *
 * Exception lists: step 1a wali poori hai; step 1b wali (inning /
 * outing / canning / herring / earring / evening / proceed / exceed /
 * succeed) bhi. Invariant forms (kabhi na stem hone wale shabd:
 * andes / atlas / bias / cosmos / howe / news / sky) bhi — asal
 * Snowball `a_11` se (oracle test se nap kar jode gaye).
 * R1/R2: asal `mark_regions` jaisi — `gener`/`commun`/`arsen` ke
 * saath `emerg`/`inter`/`later`/`organ`/`past`/`univers` bhi
 * prefix hain; R1 par "kam se kam 3" wali clamp NAHI hai (asal me
 * nahi hai — clamp se `image`/`electrical`/`adoption` galat stem
 * hote the).
 */
object EnglishStemmer {

    /** Ek token stem karo (pehle se lowercase hona chahiye). */
    fun stem(word: String): String {
        if (word.length <= 2) return word
        // Invariant forms (asal a_11, -1 wale): kabhi stem nahi hote.
        if (word in setOf("andes", "atlas", "bias", "cosmos", "howe", "news", "sky")) {
            return word
        }
        val w = StringBuilder(word)
        // Step 1a exceptions (poora shabd match — step 1a se pehle).
        when (word) {
            "skis" -> return "ski"
            "skies" -> return "sky"
            "dying" -> return "die"
            "lying" -> return "lie"
            "tying" -> return "tie"
            "idly" -> return "idl"
            "gently" -> return "gentl"
            "ugly" -> return "ugli"
            "early" -> return "earli"
            "only" -> return "onli"
            "singly" -> return "singl"
        }
        val r1 = r1Index(word)
        val r2 = r2Index(word, r1)
        step0(w)
        step1a(w)
        step1b(w, r1)
        step1c(w)
        step2(w, r1)
        step3(w, r1, r2)
        step4(w, r2)
        step5(w, r1, r2)
        return w.toString()
    }

    // ---- Regions ----

    private fun isVowelAt(word: CharSequence, i: Int): Boolean {
        if (i < 0 || i >= word.length) return false
        val c = word[i]
        if (c in "aeiou") return true
        // y: shabd ke shuru me ya vowel ke baad consonant, warna vowel.
        if (c == 'y') return i > 0 && !isVowelAt(word, i - 1)
        return false
    }

    private fun r1Index(word: String): Int {
        when {
            word.startsWith("arsen") -> return 5
            word.startsWith("commun") -> return 6
            word.startsWith("emerg") -> return 5
            word.startsWith("gener") -> return 5
            word.startsWith("inter") -> return 5
            word.startsWith("later") -> return 5
            word.startsWith("organ") -> return 5
            word.startsWith("past") -> return 4
            word.startsWith("univers") -> return 7
        }
        var i = 0
        while (i < word.length && !isVowelAt(word, i)) i++
        while (i < word.length && isVowelAt(word, i)) i++
        if (i < word.length) i++ // non-vowel ke baad
        return i.coerceAtMost(word.length)
    }

    private fun r2Index(word: String, r1: Int): Int {
        var i = r1
        while (i < word.length && !isVowelAt(word, i)) i++
        while (i < word.length && isVowelAt(word, i)) i++
        if (i < word.length) i++
        return i.coerceAtMost(word.length)
    }

    /** Short syllable — vowel position `i` par (spec § short syllable). */
    private fun isShortSyllable(word: CharSequence, i: Int): Boolean {
        if (i < 0 || i + 1 >= word.length) return false
        if (!isVowelAt(word, i)) return false
        if (isVowelAt(word, i + 1)) return false
        if (i == 0) return true // (b) shabd ke shuru me vowel + non-vowel
        // (a) pehle non-vowel, baad wala non-vowel w/x/Y na ho.
        if (isVowelAt(word, i - 1)) return false
        val next = word[i + 1]
        if (next == 'w' || next == 'x' || next == 'y') return false
        return true
    }

    /** Short word — aakhri short syllable par khatm + R1 khaali. */
    private fun isShortWord(word: String, r1: Int): Boolean {
        if (r1 < word.length) return false
        if (word.length < 2) return false
        return isShortSyllable(word, word.length - 2)
    }

    private fun containsVowel(word: CharSequence): Boolean {
        for (i in word.indices) if (isVowelAt(word, i)) return true
        return false
    }

    private fun endsWithDouble(word: String): Boolean {
        if (word.length < 2) return false
        val last = word[word.length - 1]
        if (word[word.length - 2] != last) return false
        return last in setOf('b', 'd', 'f', 'g', 'm', 'n', 'p', 'r', 't')
    }

    // ---- Steps ----

    /** Step 0: trailing apostrophe forms hatana. */
    private fun step0(w: StringBuilder) {
        val s = w.toString()
        when {
            s.endsWith("'s'") -> w.setLength(s.length - 3)
            s.endsWith("'s") -> w.setLength(s.length - 2)
            s.endsWith("'") -> w.setLength(s.length - 1)
        }
    }

    /** Step 1a: plural / -ies niyam. */
    private fun step1a(w: StringBuilder) {
        val s = w.toString()
        when {
            s.endsWith("sses") -> w.setLength(s.length - 2) // sses -> ss
            s.endsWith("ied") || s.endsWith("ies") -> {
                // stem > 1 akshar ho toh "i", warna "ie".
                if (s.length - 3 > 1) w.setLength(s.length - 2) else w.setLength(s.length - 1)
            }
            s.endsWith("us") || s.endsWith("ss") -> { /* kuch nahi */ }
            s.endsWith("s") -> {
                // Stem me aisa vowel ho jo s se turant pehle na ho.
                val stem = s.substring(0, s.length - 1)
                var drop = false
                for (i in 0 until stem.length - 1) {
                    if (isVowelAt(stem, i)) {
                        drop = true
                        break
                    }
                }
                if (drop) w.setLength(s.length - 1)
            }
        }
    }

    /** Step 1b: -ed / -ing niyam (exceptions: inning/outing/...). */
    private fun step1b(w: StringBuilder, r1: Int) {
        val s = w.toString()
        if (s in setOf(
                "inning", "outing", "canning", "herring", "earring",
                "evening", "proceed", "exceed", "succeed"
            )
        ) return
        // Sabse lamba suffix pehle: eedly, ingly, edly, eed, ing, ed.
        val suffix = when {
            s.endsWith("eedly") -> "eedly"
            s.endsWith("ingly") -> "ingly"
            s.endsWith("edly") -> "edly"
            s.endsWith("eed") -> "eed"
            s.endsWith("ing") -> "ing"
            s.endsWith("ed") -> "ed"
            else -> return
        }
        val stemEnd = s.length - suffix.length
        if (suffix == "eed" || suffix == "eedly") {
            // R1 ke andar ho toh "ee".
            if (r1 <= stemEnd) {
                w.setLength(stemEnd)
                w.append("ee")
            }
            return
        }
        val stem = s.substring(0, stemEnd)
        if (!containsVowel(stem)) return
        w.setLength(stemEnd)
        val t = w.toString()
        when {
            t.endsWith("at") || t.endsWith("bl") || t.endsWith("iz") -> w.append("e")
            // Double consonant: ek hatana — SIWAY us double ke jiske
            // pehle a/e/o ho aur woh shabd ke shuru me ho (jaise
            // "ebb"/"add" — asal a_6 ka guard; "popp"→"pop" me hat-ta hai).
            endsWithDouble(t) -> {
                val beforeDoubleAtStart = t.length == 3 && t[0] in setOf('a', 'e', 'o')
                if (!beforeDoubleAtStart) w.setLength(t.length - 1)
            }
            isShortWord(t, r1) -> w.append("e")
        }
    }

    /** Step 1c: aakhri y -> i (pehle non-vowel ho, pehla akshar na ho). */
    private fun step1c(w: StringBuilder) {
        val s = w.toString()
        if (s.length > 2 && s.endsWith("y") && !isVowelAt(s, s.length - 2)) {
            w.setCharAt(s.length - 1, 'i')
        }
    }

    /** Step 2: R1 ke andar wale bade suffix badlav (asal a_7 — sabse lamba pehle). */
    private fun step2(w: StringBuilder, r1: Int) {
        val s = w.toString()
        // (suffix, replacement) — sabse lamba pehle (among longest-match).
        val rules = listOf(
            "ational" to "ate", "tional" to "tion", "ization" to "ize",
            "fulness" to "ful", "ousness" to "ous", "iveness" to "ive",
            "biliti" to "ble", "lessli" to "less", "fulli" to "ful",
            "ousli" to "ous", "entli" to "ent", "aliti" to "al",
            "iviti" to "ive", "alism" to "al", "ation" to "ate",
            "ator" to "ate", "ogist" to "og", "alli" to "al",
            "abli" to "able", "enci" to "ence", "anci" to "ance",
            "izer" to "ize", "bli" to "ble"
        )
        for ((suffix, replacement) in rules) {
            if (s.endsWith(suffix)) {
                val start = s.length - suffix.length
                if (r1 <= start) {
                    w.setLength(start)
                    w.append(replacement)
                }
                return
            }
        }
        // ogi -> og (pehle 'l' ho); li -> "" (pehle c/d/e/g/h/k/m/n/r/t ho).
        if (s.endsWith("ogi") && s.length > 3 && s[s.length - 4] == 'l') {
            val start = s.length - 3
            if (r1 <= start) w.setLength(s.length - 1)
            return
        }
        if (s.endsWith("li") && s.length > 2 &&
            s[s.length - 3] in setOf('c', 'd', 'e', 'g', 'h', 'k', 'm', 'n', 'r', 't')
        ) {
            val start = s.length - 2
            if (r1 <= start) w.setLength(start)
        }
    }

    /** Step 3: R1 (ative ke liye R2) ke andar wale suffix (asal a_8). */
    private fun step3(w: StringBuilder, r1: Int, r2: Int) {
        val s = w.toString()
        val rules = listOf(
            "ational" to "ate", "tional" to "tion", "icate" to "ic",
            "alize" to "al", "iciti" to "ic", "ical" to "ic",
            "ness" to "", "ful" to ""
        )
        for ((suffix, replacement) in rules) {
            if (s.endsWith(suffix)) {
                val start = s.length - suffix.length
                if (r1 <= start) {
                    w.setLength(start)
                    w.append(replacement)
                }
                return
            }
        }
        if (s.endsWith("ative")) {
            val start = s.length - 5
            if (r2 <= start) w.setLength(start)
        }
    }

    /** Step 4: R2 ke andar wale suffix mitana. */
    private fun step4(w: StringBuilder, r2: Int) {
        val s = w.toString()
        val suffixes = listOf(
            "ement", "ance", "ence", "able", "ible", "ment",
            "ant", "ent", "ism", "ate", "iti", "ous", "ive", "ize",
            "al", "er", "ic"
        )
        for (suffix in suffixes) {
            if (s.endsWith(suffix)) {
                val start = s.length - suffix.length
                if (r2 <= start) w.setLength(start)
                return
            }
        }
        if (s.endsWith("ion") && s.length > 3 &&
            s[s.length - 4] in setOf('s', 't')
        ) {
            val start = s.length - 3
            if (r2 <= start) w.setLength(start)
        }
    }

    /** Step 5: aakhri e / l hatana. */
    private fun step5(w: StringBuilder, r1: Int, r2: Int) {
        var s = w.toString()
        if (s.endsWith("e")) {
            val ePos = s.length - 1
            if (r2 <= ePos) {
                w.setLength(ePos)
            } else if (r1 <= ePos && !isShortSyllable(s, ePos - 2)) {
                w.setLength(ePos)
            }
            s = w.toString()
        }
        if (s.endsWith("l") && s.length > 1 && s[s.length - 2] == 'l') {
            val lPos = s.length - 1
            if (r2 <= lPos) w.setLength(lPos)
        }
    }
}
