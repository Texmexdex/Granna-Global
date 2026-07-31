package com.sovereignvoice.granna.match

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure string-similarity primitives. No Android dependencies — this file is
 * covered by JVM unit tests in app/src/test.
 *
 * Every function returns a similarity in 0.0..1.0 where 1.0 is identical.
 */
object StringDistance {

    /** Classic Levenshtein edit distance, O(n*m) time, O(min(n,m)) space. */
    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        // Keep the shorter string on the "row" axis to bound memory.
        val (s, t) = if (a.length <= b.length) a to b else b to a

        var prev = IntArray(s.length + 1) { it }
        var curr = IntArray(s.length + 1)

        for (j in 1..t.length) {
            curr[0] = j
            val tc = t[j - 1]
            for (i in 1..s.length) {
                val cost = if (s[i - 1] == tc) 0 else 1
                curr[i] = min(
                    min(curr[i - 1] + 1, prev[i] + 1),
                    prev[i - 1] + cost
                )
            }
            val swap = prev
            prev = curr
            curr = swap
        }
        return prev[s.length]
    }

    /** Levenshtein expressed as similarity, normalized by the longer string. */
    fun levenshteinSimilarity(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val longest = max(a.length, b.length)
        if (longest == 0) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / longest
    }

    /**
     * Jaro similarity. Tolerant of transpositions, which is exactly the kind of
     * error a recognizer makes on a name it is unsure about.
     */
    fun jaro(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0

        val matchWindow = max(a.length, b.length) / 2 - 1
        if (matchWindow < 0) {
            // Both strings are length 1 and unequal.
            return 0.0
        }

        val aMatched = BooleanArray(a.length)
        val bMatched = BooleanArray(b.length)
        var matches = 0

        for (i in a.indices) {
            val start = max(0, i - matchWindow)
            val end = min(i + matchWindow + 1, b.length)
            for (j in start until end) {
                if (bMatched[j] || a[i] != b[j]) continue
                aMatched[i] = true
                bMatched[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0

        // Count transpositions among the matched characters.
        var transpositions = 0
        var k = 0
        for (i in a.indices) {
            if (!aMatched[i]) continue
            while (!bMatched[k]) k++
            if (a[i] != b[k]) transpositions++
            k++
        }
        val t = transpositions / 2.0
        val m = matches.toDouble()
        return (m / a.length + m / b.length + (m - t) / m) / 3.0
    }

    /**
     * Jaro-Winkler: Jaro with a bonus for a shared prefix.
     *
     * This is the single best general-purpose name comparator, because human
     * names — and recognizer guesses at them — tend to agree at the front and
     * drift at the end ("Marjorie" -> "marjory").
     */
    fun jaroWinkler(a: String, b: String, scalingFactor: Double = 0.1): Double {
        val j = jaro(a, b)
        if (j < 0.7) return j // Winkler's own threshold; don't boost weak matches.
        var prefix = 0
        val limit = min(4, min(a.length, b.length))
        while (prefix < limit && a[prefix] == b[prefix]) prefix++
        return j + prefix * scalingFactor * (1.0 - j)
    }

    /**
     * Sorensen-Dice coefficient over character bigrams. Good at catching
     * insertions and deletions in the middle of a word, where Jaro-Winkler's
     * prefix bias is less helpful.
     */
    fun diceBigram(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) {
            return if (a == b) 1.0 else 0.0
        }
        val aGrams = bigrams(a)
        val bGrams = bigrams(b).toMutableList()

        var intersection = 0
        for (g in aGrams) {
            val idx = bGrams.indexOf(g)
            if (idx >= 0) {
                bGrams.removeAt(idx)
                intersection++
            }
        }
        return 2.0 * intersection / (aGrams.size + bigrams(b).size)
    }

    private fun bigrams(s: String): List<String> =
        (0 until s.length - 1).map { s.substring(it, it + 2) }

    /**
     * Similarity of [needle] against the best-matching prefix of [haystack].
     *
     * Lets a half-finished name still find its owner. If she gets "marj" out
     * before the recognizer cuts her off, that should still be a strong signal
     * for "Marjorie" — but "m" alone should not be, so short needles are
     * damped.
     */
    fun prefixSimilarity(needle: String, haystack: String): Double {
        if (needle.isEmpty() || haystack.isEmpty()) return 0.0
        if (needle.length > haystack.length) return 0.0
        val window = haystack.substring(0, needle.length)
        val raw = jaroWinkler(needle, window)
        // Require real substance before trusting a prefix hit.
        val lengthConfidence = when {
            needle.length >= 5 -> 1.0
            needle.length == 4 -> 0.92
            needle.length == 3 -> 0.80
            else -> 0.55
        }
        return raw * lengthConfidence
    }

    /** True when two strings are close enough in length to be worth comparing. */
    fun lengthCompatible(a: String, b: String, tolerance: Int = 4): Boolean =
        abs(a.length - b.length) <= tolerance
}
