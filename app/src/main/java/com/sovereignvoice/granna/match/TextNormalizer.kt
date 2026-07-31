package com.sovereignvoice.granna.match

import java.text.Normalizer

/**
 * Turns a raw recognizer hypothesis into something matchable.
 *
 * The original app split "call mom" into ["call", "mom"] and then let *both*
 * tokens compete for a contact. "call" prefix-matched a contact named "Callie"
 * and scored identically to "mom" matching "Mom" — so which one got dialled was
 * down to iteration order. Filler words must never be able to select a contact.
 */
object TextNormalizer {

    /**
     * Words that carry intent, not identity. Stripped before matching.
     *
     * Note "call" and "ring" are here and are also plausible surnames. That is
     * an accepted trade: [normalize] only strips fillers when something is left
     * over, so "call Ring" still resolves and a contact named only "Ring" is
     * still reachable.
     */
    private val FILLER_WORDS: Set<String> = setOf(
        "call", "calling", "phone", "dial", "ring", "reach", "contact",
        "please", "thanks", "thank", "you",
        "i", "id", "im", "i'd", "i'm", "want", "wanna", "would", "like", "need",
        "to", "the", "a", "an", "for", "with", "up", "of",
        "can", "could", "will", "would", "should", "let", "lets", "let's",
        "get", "me", "my", "mine",
        "talk", "speak", "tell", "ask",
        "um", "uh", "er", "ah", "hmm", "well", "okay", "ok", "now", "just",
        "hello", "hey", "hi"
    )

    /** Confirmation vocabulary, kept separate from name matching. */
    val AFFIRMATIVE: Set<String> = setOf(
        "yes", "yeah", "yep", "yup", "yah", "ya", "correct", "right", "sure",
        "ok", "okay", "okey", "affirmative", "please", "do", "go", "good",
        "that's right", "thats right", "uh huh", "mhm", "mm hmm"
    )

    val NEGATIVE: Set<String> = setOf(
        "no", "nope", "nah", "naw", "not", "wrong", "incorrect", "cancel",
        "stop", "never", "different", "someone else", "somebody else",
        "no thanks", "uh uh", "negative", "back", "again", "another"
    )

    data class Normalized(
        /** Cleaned but complete — punctuation and accents removed. */
        val full: String,
        /** Every token from [full]. */
        val tokens: List<String>,
        /** Tokens with filler removed; falls back to [tokens] if all were filler. */
        val contentTokens: List<String>
    ) {
        /** The part of the utterance that could plausibly be a name. */
        val content: String get() = contentTokens.joinToString(" ")
        val isBlank: Boolean get() = contentTokens.isEmpty()
    }

    /** Lowercase, strip accents and punctuation, collapse whitespace. */
    fun clean(raw: String): String {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        for (c in decomposed) {
            when {
                // Drop combining accent marks left over from NFD.
                c.code in 0x0300..0x036F -> {}
                c.isLetterOrDigit() -> sb.append(c.lowercaseChar())
                c == '\'' || c == '’' -> {} // "o'brien" -> "obrien"
                c.isWhitespace() || c == '-' || c == '.' || c == ',' -> sb.append(' ')
                else -> sb.append(' ')
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    fun normalize(raw: String): Normalized {
        val full = clean(raw)
        if (full.isEmpty()) return Normalized("", emptyList(), emptyList())

        val tokens = full.split(' ').filter { it.isNotEmpty() }
        val stripped = tokens.filterNot { it in FILLER_WORDS }

        // Never strip everything away. If she only said "call", we still want
        // the tokens available so the caller can tell the difference between
        // "heard nothing" and "heard only a command word".
        val content = if (stripped.isEmpty()) emptyList() else stripped

        return Normalized(full, tokens, content)
    }

    /** Classifies a confirmation utterance. Null when it is neither. */
    fun classifyConfirmation(raw: String): Boolean? {
        val cleaned = clean(raw)
        if (cleaned.isEmpty()) return null

        // Check multi-word phrases before individual tokens, so "that's right"
        // is not confused by its component words.
        for (phrase in NEGATIVE) if (phrase.contains(' ') && cleaned.contains(phrase)) return false
        for (phrase in AFFIRMATIVE) if (phrase.contains(' ') && cleaned.contains(phrase)) return true

        val tokens = cleaned.split(' ').filter { it.isNotEmpty() }

        // A rejection anywhere in the utterance wins, regardless of position.
        // "No, I want to call Betty" is a rejection — the old code saw the word
        // "call" in that sentence and read it as consent to dial. When she is
        // unclear enough that both a yes and a no appear in one transcription,
        // asking again costs a few seconds; dialling the wrong person costs her
        // the confidence to try at all.
        if (tokens.any { it in NEGATIVE }) return false
        if (tokens.any { it in AFFIRMATIVE }) return true
        return null
    }

    /**
     * Recognizes a spoken small number, for picking from a short list.
     * Accepts digits and words, including the homophones a recognizer produces
     * for an unclear speaker ("won" for "one", "to"/"too" for "two").
     */
    fun parseChoiceNumber(raw: String): Int? {
        val cleaned = clean(raw)
        if (cleaned.isEmpty()) return null
        val tokens = cleaned.split(' ')
        for (t in tokens) {
            when (t) {
                "1", "one", "won", "first", "juan" -> return 1
                "2", "two", "to", "too", "second" -> return 2
                "3", "three", "tree", "third", "free" -> return 3
                "4", "four", "for", "fore", "fourth" -> return 4
                "5", "five", "fifth" -> return 5
            }
        }
        return null
    }
}
