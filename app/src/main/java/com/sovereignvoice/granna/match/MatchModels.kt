package com.sovereignvoice.granna.match

/**
 * Android-free data model for matching, so the whole scoring path can be unit
 * tested on the JVM without a device or emulator.
 */

/** A phone number belonging to a contact. */
data class PhoneNumber(
    val number: String,
    /** "Mobile", "Home", "Work" — spoken aloud when a contact has several. */
    val label: String = "",
    val isPrimary: Boolean = false
)

/** A contact, flattened into everything we might match a spoken name against. */
data class MatchTarget(
    val id: Long,
    val displayName: String,
    val givenName: String = "",
    val familyName: String = "",
    /** Nicknames stored in the contacts database. */
    val nicknames: List<String> = emptyList(),
    val organization: String = "",
    val numbers: List<PhoneNumber> = emptyList(),
    /** Strings previously confirmed, by her, to mean this person. */
    val learnedAliases: List<String> = emptyList(),
    /**
     * 0.0..1.0 familiarity from call history and starred status. Only ever
     * breaks near-ties; it must not be able to overturn a clear name match.
     */
    val prior: Double = 0.0,
    val hasPhoto: Boolean = false
) {
    val primaryNumber: String?
        get() = numbers.firstOrNull { it.isPrimary }?.number ?: numbers.firstOrNull()?.number
}

/**
 * One thing the recognizer thought it heard.
 *
 * The old app looked only at the final N-best list and stopped at the first
 * entry that matched anything. We keep every hypothesis — including partial
 * results and results from attempts that ended in an error — because for an
 * unclear speaker the correct name often appears in an early partial before the
 * recognizer "helpfully" rewrites it into a common English word.
 */
data class Hypothesis(
    val text: String,
    /** Recognizer confidence, or -1 when it did not supply one. */
    val confidence: Float = -1f,
    /** True when this came from a partial result rather than a final one. */
    val fromPartial: Boolean = false
)

/** How a candidate was arrived at — shown in the training screen. */
enum class MatchEvidence {
    EXACT_NAME,
    LEARNED_ALIAS,
    NICKNAME,
    PHONETIC,
    FUZZY,
    PARTIAL_NAME,
    ORGANIZATION
}

data class Candidate(
    val target: MatchTarget,
    val score: Double,
    val evidence: MatchEvidence,
    /** The hypothesis text that produced this score. */
    val matchedHypothesis: String,
    /** The surface form of the contact that it matched against. */
    val matchedSurface: String
)

/** Result of ranking every contact against everything that was heard. */
data class MatchOutcome(
    val candidates: List<Candidate>,
    val heard: List<String>
) {
    val best: Candidate? get() = candidates.firstOrNull()
    val runnerUp: Candidate? get() = candidates.getOrNull(1)

    /** Gap between the top two candidates; small means "ask which one". */
    val margin: Double
        get() {
            val b = best ?: return 0.0
            val r = runnerUp ?: return b.score
            return b.score - r.score
        }
}
