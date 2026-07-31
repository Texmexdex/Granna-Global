package com.sovereignvoice.granna.match

/**
 * Double Metaphone (Lawrence Philips, 2000).
 *
 * Encodes a word into one or two phonetic keys — a primary and, where a word
 * has a plausible alternate pronunciation, a secondary. Two spellings that
 * sound alike collapse to the same key.
 *
 * This is the piece the original app was missing entirely. Speech recognizers
 * hand back names spelled the way they sounded, not the way the contact is
 * stored: "Marjorie" comes back as "margery", "Siobhan" as "shivon",
 * "Kathleen" as "cathleen". Comparing those as raw text fails. Comparing their
 * phonetic keys succeeds.
 *
 * Pure Kotlin, no Android dependencies — unit tested on the JVM.
 */
object DoubleMetaphone {

    private const val MAX_LENGTH = 6

    data class Key(val primary: String, val alternate: String) {
        /** True when either encoding of this word matches either of [other]'s. */
        fun matches(other: Key): Boolean =
            (primary.isNotEmpty() && (primary == other.primary || primary == other.alternate)) ||
                (alternate.isNotEmpty() && (alternate == other.primary || alternate == other.alternate))
    }

    private val VOWELS = charArrayOf('A', 'E', 'I', 'O', 'U', 'Y')

    fun encode(input: String): Key {
        val word = input.uppercase().filter { it in 'A'..'Z' }
        if (word.isEmpty()) return Key("", "")

        val primary = StringBuilder()
        val alternate = StringBuilder()
        var current = 0
        val last = word.length - 1

        // Skip silent letters at the start of a word.
        if (at(word, 0, 2) in setOf("GN", "KN", "PN", "WR", "PS")) current = 1

        // Initial X is pronounced like S, as in "Xavier".
        if (word[0] == 'X') {
            add(primary, alternate, "S")
            current = 1
        }

        while (current <= last && (primary.length < MAX_LENGTH || alternate.length < MAX_LENGTH)) {
            when (word[current]) {
                'A', 'E', 'I', 'O', 'U', 'Y' -> {
                    // Only an initial vowel is voiced.
                    if (current == 0) add(primary, alternate, "A")
                    current++
                }

                'B' -> {
                    add(primary, alternate, "P")
                    current += if (charAt(word, current + 1) == 'B') 2 else 1
                }

                'Ç' -> { add(primary, alternate, "S"); current++ }

                'C' -> current = encodeC(word, current, primary, alternate)

                'D' -> {
                    if (at(word, current, 2) == "DG") {
                        if (charAt(word, current + 2) in charArrayOf('I', 'E', 'Y')) {
                            add(primary, alternate, "J") // "edge"
                            current += 3
                        } else {
                            add(primary, alternate, "TK")
                            current += 2
                        }
                    } else {
                        add(primary, alternate, "T")
                        current += if (at(word, current, 2) == "DT" || at(word, current, 2) == "DD") 2 else 1
                    }
                }

                'F' -> {
                    add(primary, alternate, "F")
                    current += if (charAt(word, current + 1) == 'F') 2 else 1
                }

                'G' -> current = encodeG(word, current, primary, alternate)

                'H' -> {
                    // Only voiced between a vowel and a vowel, or word-initial.
                    if ((current == 0 || isVowel(charAt(word, current - 1))) && isVowel(charAt(word, current + 1))) {
                        add(primary, alternate, "H")
                        current += 2
                    } else {
                        current++
                    }
                }

                'J' -> current = encodeJ(word, current, last, primary, alternate)

                'K' -> {
                    add(primary, alternate, "K")
                    current += if (charAt(word, current + 1) == 'K') 2 else 1
                }

                'L' -> {
                    // Spanish-style silent LL, as in "Cabrillo".
                    if (charAt(word, current + 1) == 'L') {
                        if (isSpanishLL(word, current, last)) {
                            primary.append("L")
                            current += 2
                        } else {
                            add(primary, alternate, "L")
                            current += 2
                        }
                    } else {
                        add(primary, alternate, "L")
                        current++
                    }
                }

                'M' -> {
                    add(primary, alternate, "M")
                    current += if (charAt(word, current + 1) == 'M') 2 else 1
                }

                'N' -> {
                    add(primary, alternate, "N")
                    current += if (charAt(word, current + 1) == 'N') 2 else 1
                }

                'Ñ' -> { add(primary, alternate, "N"); current++ }

                'P' -> {
                    if (charAt(word, current + 1) == 'H') {
                        add(primary, alternate, "F")
                        current += 2
                    } else {
                        add(primary, alternate, "P")
                        current += if (charAt(word, current + 1) in charArrayOf('P', 'B')) 2 else 1
                    }
                }

                'Q' -> {
                    add(primary, alternate, "K")
                    current += if (charAt(word, current + 1) == 'Q') 2 else 1
                }

                'R' -> current = encodeR(word, current, last, primary, alternate)

                'S' -> current = encodeS(word, current, last, primary, alternate)

                'T' -> current = encodeT(word, current, primary, alternate)

                'V' -> {
                    add(primary, alternate, "F")
                    current += if (charAt(word, current + 1) == 'V') 2 else 1
                }

                'W' -> current = encodeW(word, current, last, primary, alternate)

                'X' -> {
                    // Final X is silent in French-derived names ("Beaux").
                    if (!(current == last && isFrenchAuxEux(word, current))) {
                        add(primary, alternate, "KS")
                    }
                    current += if (charAt(word, current + 1) in charArrayOf('C', 'X')) 2 else 1
                }

                'Z' -> {
                    if (charAt(word, current + 1) == 'H') {
                        add(primary, alternate, "J") // Chinese pinyin
                        current += 2
                    } else {
                        primary.append("S")
                        alternate.append(if (isSlavoGermanic(word)) "TS" else "S")
                        current += if (charAt(word, current + 1) == 'Z') 2 else 1
                    }
                }

                else -> current++
            }
        }

        return Key(
            primary.toString().take(MAX_LENGTH),
            alternate.toString().take(MAX_LENGTH)
        )
    }

    // ── Per-letter rules ─────────────────────────────────────────────────────

    private fun encodeC(
        word: String, pos: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        var current = pos

        // Germanic "-CH-" after a consonant cluster, e.g. "Bacher".
        if (current > 1 && !isVowel(charAt(word, current - 2)) &&
            at(word, current - 1, 3) == "ACH" &&
            charAt(word, current + 2) != 'I' &&
            (charAt(word, current + 2) != 'E' || at(word, current - 2, 6) in setOf("BACHER", "MACHER"))
        ) {
            add(primary, alternate, "K")
            return current + 2
        }

        // "Caesar"
        if (current == 0 && at(word, 0, 6) == "CAESAR") {
            add(primary, alternate, "S")
            return current + 2
        }

        // Italian "chianti"
        if (at(word, current, 4) == "CHIA") {
            add(primary, alternate, "K")
            return current + 2
        }

        if (at(word, current, 2) == "CH") {
            // "michael"
            if (current > 0 && at(word, current, 4) == "CHAE") {
                primary.append("K")
                alternate.append("X")
                return current + 2
            }
            // Greek roots: "chemistry", "chorus"
            if (current == 0 &&
                (at(word, 1, 5) in setOf("HARAC", "HARIS") ||
                    at(word, 1, 3) in setOf("HOR", "HYM", "HIA", "HEM")) &&
                at(word, 0, 5) != "CHORE"
            ) {
                add(primary, alternate, "K")
                return current + 2
            }
            // Germanic/Greek/other where CH is a hard K.
            val germanic = at(word, 0, 4) in setOf("VAN ", "VON ") || at(word, 0, 3) == "SCH"
            val hardEnding = at(word, current - 2, 6) in setOf("ORCHES", "ARCHIT", "ORCHID")
            val followedByHard = charAt(word, current + 2) in charArrayOf('T', 'S')
            val precededByHard = (current == 0 || charAt(word, current - 1) in charArrayOf('A', 'O', 'U', 'E')) &&
                charAt(word, current + 2) in charArrayOf('L', 'R', 'N', 'M', 'B', 'H', 'F', 'V', 'W', ' ')

            if (germanic || hardEnding || followedByHard || precededByHard) {
                add(primary, alternate, "K")
            } else if (current > 0) {
                if (at(word, 0, 2) == "MC") {
                    add(primary, alternate, "K") // "McHugh"
                } else {
                    primary.append("X")
                    alternate.append("K")
                }
            } else {
                add(primary, alternate, "X")
            }
            return current + 2
        }

        // "czar"
        if (at(word, current, 2) == "CZ" && at(word, current - 2, 4) != "WICZ") {
            primary.append("S")
            alternate.append("X")
            return current + 2
        }

        // "ocean"
        if (at(word, current + 1, 3) == "CIA") {
            add(primary, alternate, "X")
            return current + 3
        }

        // Double C
        if (at(word, current, 2) == "CC" && !(current == 1 && word[0] == 'M')) {
            if (charAt(word, current + 2) in charArrayOf('I', 'E', 'H') &&
                at(word, current + 2, 2) != "HU"
            ) {
                // "accident", "succeed"
                if ((current == 1 && charAt(word, current - 1) == 'A') ||
                    at(word, current - 1, 5) in setOf("UCCEE", "UCCES")
                ) {
                    add(primary, alternate, "KS")
                } else {
                    add(primary, alternate, "X")
                }
                return current + 3
            }
            add(primary, alternate, "K")
            return current + 2
        }

        if (at(word, current, 2) in setOf("CK", "CG", "CQ")) {
            add(primary, alternate, "K")
            return current + 2
        }

        if (at(word, current, 2) in setOf("CI", "CE", "CY")) {
            add(primary, alternate, "S")
            return current + 2
        }

        add(primary, alternate, "K")
        current += when {
            at(word, current + 1, 2) in setOf(" C", " Q", " G") -> 3
            charAt(word, current + 1) in charArrayOf('C', 'K', 'Q') &&
                at(word, current + 1, 2) !in setOf("CE", "CI") -> 2
            else -> 1
        }
        return current
    }

    private fun encodeG(
        word: String, pos: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos

        if (charAt(word, current + 1) == 'H') {
            if (current > 0 && !isVowel(charAt(word, current - 1))) {
                add(primary, alternate, "K")
                return current + 2
            }
            if (current < 3) {
                // "Ghislane"
                if (current == 0) {
                    if (charAt(word, current + 2) == 'I') {
                        add(primary, alternate, "J")
                    } else {
                        add(primary, alternate, "K")
                    }
                    return current + 2
                }
            }
            // "-ough-", "-aught-": silent.
            if ((current > 1 && charAt(word, current - 2) in charArrayOf('B', 'H', 'D')) ||
                (current > 2 && charAt(word, current - 3) in charArrayOf('B', 'H', 'D')) ||
                (current > 3 && charAt(word, current - 4) in charArrayOf('B', 'H'))
            ) {
                return current + 2
            }
            if (current > 2 && charAt(word, current - 1) == 'U' &&
                charAt(word, current - 3) in charArrayOf('C', 'G', 'L', 'R', 'T')
            ) {
                add(primary, alternate, "F") // "laugh", "rough"
                return current + 2
            }
            if (current > 0 && charAt(word, current - 1) != 'I') {
                add(primary, alternate, "K")
            }
            return current + 2
        }

        if (charAt(word, current + 1) == 'N') {
            if (current == 1 && isVowel(word[0]) && !isSlavoGermanic(word)) {
                primary.append("KN")
                alternate.append("N")
            } else if (at(word, current + 2, 2) != "EY" &&
                charAt(word, current + 1) != 'Y' && !isSlavoGermanic(word)
            ) {
                primary.append("N")
                alternate.append("KN")
            } else {
                add(primary, alternate, "KN")
            }
            return current + 2
        }

        // "Tagliaro"
        if (at(word, current + 1, 2) == "LI" && !isSlavoGermanic(word)) {
            primary.append("KL")
            alternate.append("L")
            return current + 2
        }

        // "-ges-", "-gep-", "-gel-" at the start
        if (current == 0 &&
            (charAt(word, current + 1) == 'Y' ||
                at(word, current + 1, 2) in setOf("ES", "EP", "EB", "EL", "EY", "IB", "IL", "IN", "IE", "EI", "ER"))
        ) {
            primary.append("K")
            alternate.append("J")
            return current + 2
        }

        // "-ger-", "-gy-"
        if ((at(word, current + 1, 2) == "ER" || charAt(word, current + 1) == 'Y') &&
            at(word, 0, 6) !in setOf("DANGER", "RANGER", "MANGER") &&
            charAt(word, current - 1) !in charArrayOf('E', 'I') &&
            at(word, current - 1, 3) !in setOf("RGY", "OGY")
        ) {
            primary.append("K")
            alternate.append("J")
            return current + 2
        }

        // Italian "biaggi" and soft G before I/E/Y
        if (charAt(word, current + 1) in charArrayOf('E', 'I', 'Y') || at(word, current - 1, 4) in setOf("AGGI", "OGGI")) {
            if (at(word, 0, 4) in setOf("VAN ", "VON ") || at(word, 0, 3) == "SCH" ||
                at(word, current + 1, 2) == "ET"
            ) {
                add(primary, alternate, "K")
            } else if (at(word, current + 1, 4) == "IER") {
                add(primary, alternate, "J")
            } else {
                primary.append("J")
                alternate.append("K")
            }
            return current + 2
        }

        add(primary, alternate, "K")
        return current + if (charAt(word, current + 1) == 'G') 2 else 1
    }

    private fun encodeJ(
        word: String, pos: Int, last: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos

        // Spanish "Jose", "San Jacinto"
        if (at(word, current, 4) == "JOSE" || at(word, 0, 4) == "SAN ") {
            if ((current == 0 && charAt(word, current + 4) == ' ') || at(word, 0, 4) == "SAN ") {
                add(primary, alternate, "H")
            } else {
                primary.append("J")
                alternate.append("H")
            }
            return current + 1
        }

        if (current == 0 && at(word, current, 4) != "JOSE") {
            primary.append("J")
            alternate.append("A") // "Jankelowicz" may be heard as "Yankelowicz"
        } else if (isVowel(charAt(word, current - 1)) && !isSlavoGermanic(word) &&
            charAt(word, current + 1) in charArrayOf('A', 'O')
        ) {
            primary.append("J")
            alternate.append("H")
        } else if (current == last) {
            primary.append("J")
            alternate.append("")
        } else if (charAt(word, current + 1) !in charArrayOf('L', 'T', 'K', 'S', 'N', 'M', 'B', 'Z') &&
            charAt(word, current - 1) !in charArrayOf('S', 'K', 'L')
        ) {
            add(primary, alternate, "J")
        }

        return current + if (charAt(word, current + 1) == 'J') 2 else 1
    }

    private fun encodeR(
        word: String, pos: Int, last: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos
        // French final "-ier" is silent: "Rogier".
        if (current == last && !isSlavoGermanic(word) &&
            at(word, current - 2, 2) == "IE" &&
            at(word, current - 4, 2) !in setOf("ME", "MA")
        ) {
            alternate.append("R")
        } else {
            add(primary, alternate, "R")
        }
        return current + if (charAt(word, current + 1) == 'R') 2 else 1
    }

    private fun encodeS(
        word: String, pos: Int, last: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos

        // "Island", "Isle" — silent S.
        if (at(word, current - 1, 3) in setOf("ISL", "YSL")) return current + 1

        // "Sugar"
        if (current == 0 && at(word, current, 5) == "SUGAR") {
            primary.append("X")
            alternate.append("S")
            return current + 1
        }

        if (at(word, current, 2) == "SH") {
            // Germanic "Sholz"
            if (at(word, current + 1, 4) in setOf("HEIM", "HOEK", "HOLM", "HOLZ")) {
                add(primary, alternate, "S")
            } else {
                add(primary, alternate, "X")
            }
            return current + 2
        }

        // Italian/Spanish "Sio", "Sia"
        if (at(word, current, 3) == "SIO" || at(word, current, 3) == "SIA" || at(word, current, 4) == "SIAN") {
            if (!isSlavoGermanic(word)) {
                primary.append("S")
                alternate.append("X")
            } else {
                add(primary, alternate, "S")
            }
            return current + 3
        }

        // Germanic initial "SM", "SN", "SL", "SW"; also "-schm-"
        if ((current == 0 && charAt(word, current + 1) in charArrayOf('M', 'N', 'L', 'W')) ||
            charAt(word, current + 1) == 'Z'
        ) {
            primary.append("S")
            alternate.append("X")
            return current + if (charAt(word, current + 1) == 'Z') 2 else 1
        }

        if (at(word, current, 2) == "SC") {
            if (charAt(word, current + 2) == 'H') {
                // Dutch "Schenker" keeps a hard K.
                if (at(word, current + 3, 2) in setOf("OO", "ER", "EN", "UY", "ED", "EM")) {
                    if (at(word, current + 3, 2) in setOf("ER", "EN")) {
                        primary.append("X")
                        alternate.append("SK")
                    } else {
                        add(primary, alternate, "SK")
                    }
                } else if (current == 0 && !isVowel(charAt(word, 3)) && charAt(word, 3) != 'W') {
                    primary.append("X")
                    alternate.append("S")
                } else {
                    add(primary, alternate, "X")
                }
                return current + 3
            }
            if (charAt(word, current + 2) in charArrayOf('I', 'E', 'Y')) {
                add(primary, alternate, "S")
                return current + 3
            }
            add(primary, alternate, "SK")
            return current + 3
        }

        // Final "-AIS", "-OIS" is French and silent.
        if (current == last && at(word, current - 2, 2) in setOf("AI", "OI")) {
            alternate.append("S")
        } else {
            add(primary, alternate, "S")
        }

        return current + if (charAt(word, current + 1) in charArrayOf('S', 'Z')) 2 else 1
    }

    private fun encodeT(
        word: String, pos: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos

        if (at(word, current, 4) == "TION" || at(word, current, 3) in setOf("TIA", "TCH")) {
            add(primary, alternate, "X")
            return current + 3
        }

        if (at(word, current, 2) == "TH" || at(word, current, 3) == "TTH") {
            // Germanic "Thomas", "Thames" keep a hard T.
            if (at(word, current + 2, 2) in setOf("OM", "AM") ||
                at(word, 0, 4) in setOf("VAN ", "VON ") || at(word, 0, 3) == "SCH"
            ) {
                add(primary, alternate, "T")
            } else {
                primary.append("0") // theta
                alternate.append("T")
            }
            return current + 2
        }

        add(primary, alternate, "T")
        return current + if (charAt(word, current + 1) in charArrayOf('T', 'D')) 2 else 1
    }

    private fun encodeW(
        word: String, pos: Int, last: Int,
        primary: StringBuilder, alternate: StringBuilder
    ): Int {
        val current = pos

        // "Wr-" sounds like R.
        if (at(word, current, 2) == "WR") {
            add(primary, alternate, "R")
            return current + 2
        }

        if (current == 0 && (isVowel(charAt(word, current + 1)) || at(word, current, 2) == "WH")) {
            if (isVowel(charAt(word, current + 1))) {
                primary.append("A")
                alternate.append("F") // "Wasserman" vs. German "Vasserman"
            } else {
                add(primary, alternate, "A") // "Where"
            }
            return current + 1
        }

        // Polish "Filipowicz"
        if (at(word, current, 4) in setOf("WICZ", "WITZ")) {
            primary.append("TS")
            alternate.append("FX")
            return current + 4
        }

        // "Arnow" and other Slavic endings.
        if ((current == last && isVowel(charAt(word, current - 1))) ||
            at(word, current - 1, 5) in setOf("EWSKI", "EWSKY", "OWSKI", "OWSKY") ||
            at(word, 0, 3) == "SCH"
        ) {
            alternate.append("F")
            return current + 1
        }

        return current + 1
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun add(primary: StringBuilder, alternate: StringBuilder, value: String) {
        primary.append(value)
        alternate.append(value)
    }

    private fun charAt(word: String, index: Int): Char =
        if (index < 0 || index >= word.length) ' ' else word[index]

    /** Substring guarded against both ends; returns "" when out of range. */
    private fun at(word: String, start: Int, length: Int): String {
        if (start < 0) return ""
        if (start >= word.length) return ""
        val end = minOf(start + length, word.length)
        if (end - start < length) return ""
        return word.substring(start, end)
    }

    private fun isVowel(c: Char): Boolean = c in VOWELS

    private fun isSlavoGermanic(word: String): Boolean =
        word.contains("W") || word.contains("K") ||
            word.contains("CZ") || word.contains("WITZ")

    private fun isSpanishLL(word: String, pos: Int, last: Int): Boolean {
        if (pos == word.length - 3 &&
            at(word, pos - 1, 4) in setOf("ILLO", "ILLA", "ALLE")
        ) return true
        return (at(word, last - 1, 2) in setOf("AS", "OS") || charAt(word, last) in charArrayOf('A', 'O')) &&
            at(word, pos - 1, 4) == "ALLE"
    }

    private fun isFrenchAuxEux(word: String, pos: Int): Boolean =
        at(word, pos - 3, 2) == "IAU" || at(word, pos - 2, 2) == "EAU" ||
            at(word, pos - 2, 2) == "AU" || at(word, pos - 2, 2) == "OU"

    // ── Similarity ───────────────────────────────────────────────────────────

    /**
     * Phonetic similarity in 0.0..1.0.
     *
     * An exact key match scores 1.0. Near-miss keys fall back to edit distance
     * over the codes, so "sounds almost the same" still scores well — which is
     * the common case when the speaker's articulation is imprecise.
     */
    fun similarity(a: String, b: String): Double {
        val ka = encode(a)
        val kb = encode(b)
        if (ka.primary.isEmpty() || kb.primary.isEmpty()) return 0.0
        if (ka.matches(kb)) return 1.0

        val candidates = mutableListOf<Double>()
        for (x in listOf(ka.primary, ka.alternate).filter { it.isNotEmpty() }) {
            for (y in listOf(kb.primary, kb.alternate).filter { it.isNotEmpty() }) {
                candidates += StringDistance.levenshteinSimilarity(x, y)
            }
        }
        return candidates.maxOrNull() ?: 0.0
    }
}
