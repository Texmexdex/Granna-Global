package com.sovereignvoice.granna.match

import kotlin.math.max
import kotlin.math.min

/**
 * Decides who she meant.
 *
 * The original implementation compared spoken text to contact names with exact
 * word equality and a prefix check. That fails on essentially every
 * mis-transcription, which is most of them when the speaker's articulation is
 * affected by Parkinson's. This replaces it with a layered comparison:
 *
 *  1. learned aliases — strings she has already confirmed mean this person
 *  2. exact and nickname matches
 *  3. phonetic matching via Double Metaphone, so spelling drift is irrelevant
 *  4. fuzzy string similarity for everything else
 *
 * Every hypothesis the recognizer produced is scored against every surface form
 * of every contact, and the global best wins — rather than the old behaviour of
 * taking the first hypothesis that matched anything at all.
 */
class NameMatcher(
    private val config: Config = Config()
) {

    private companion object {
        /** A spoken word at or above this clearly identifies part of a name. */
        const val ANCHOR_THRESHOLD = 0.78

        /** Applied when no spoken word anchors the match. */
        const val NO_ANCHOR_PENALTY = 0.75

        /**
         * Strength of the token-level nickname bridge. Kept just below the
         * weight of a dedicated nickname surface so that "Betty" is reported as
         * having matched the nickname rather than the name "Elizabeth", while
         * still rescuing multi-word cases like "Betty Hargrove".
         */
        const val NICKNAME_BRIDGE = 0.93
    }

    data class Config(
        /** Below this, a candidate is not offered at all. */
        val minimumScore: Double = 0.62,
        /** At or above this, we are confident enough to just confirm and dial. */
        val confidentScore: Double = 0.82,
        /** Top two closer than this means we ask which one she meant. */
        val ambiguityMargin: Double = 0.07,
        /** Maximum contribution of call-history familiarity. Deliberately tiny. */
        val maxPriorBonus: Double = 0.05,
        /** How many candidates to return. */
        val maxCandidates: Int = 5,
        /** Tokens shorter than this cannot select a contact on their own. */
        val minTokenLength: Int = 2
    )

    /** A single matchable string for a contact, with a trust weight. */
    private data class Surface(
        val text: String,
        val weight: Double,
        val evidence: MatchEvidence
    )

    // ── Public API ───────────────────────────────────────────────────────────

    fun rank(hypotheses: List<Hypothesis>, targets: List<MatchTarget>): MatchOutcome {
        val usable = hypotheses
            .map { it.copy(text = it.text.trim()) }
            .filter { it.text.isNotEmpty() }
            .distinctBy { it.text.lowercase() to it.fromPartial }

        if (usable.isEmpty() || targets.isEmpty()) {
            return MatchOutcome(emptyList(), usable.map { it.text })
        }

        // Pre-normalize each hypothesis once rather than per contact.
        val normalized = usable.map { it to TextNormalizer.normalize(it.text) }
            .filter { (_, n) -> n.contentTokens.isNotEmpty() }

        if (normalized.isEmpty()) {
            return MatchOutcome(emptyList(), usable.map { it.text })
        }

        val scored = targets.mapNotNull { target ->
            val surfaces = surfacesFor(target)
            if (surfaces.isEmpty()) return@mapNotNull null

            var bestScore = 0.0
            var bestEvidence = MatchEvidence.FUZZY
            var bestHypothesis = ""
            var bestSurface = ""

            for ((hypothesis, norm) in normalized) {
                val hypWeight = hypothesisWeight(hypothesis)
                for (surface in surfaces) {
                    val raw = compare(norm, surface)
                    if (raw <= 0.0) continue
                    val weighted = raw * surface.weight * hypWeight
                    if (weighted > bestScore) {
                        bestScore = weighted
                        bestEvidence = surface.evidence
                        bestHypothesis = hypothesis.text
                        bestSurface = surface.text
                    }
                }
            }

            // Qualify on the name evidence alone. Applying familiarity before
            // this test would let a well-known contact be dialled on a match
            // too weak to stand on its own.
            if (bestScore < config.minimumScore) return@mapNotNull null

            // Familiarity only ever nudges, to order candidates that already qualify.
            val withPrior = min(1.0, bestScore + target.prior * config.maxPriorBonus)

            Candidate(
                target = target,
                score = withPrior,
                evidence = bestEvidence,
                matchedHypothesis = bestHypothesis,
                matchedSurface = bestSurface
            )
        }

        val ranked = scored
            .sortedWith(
                compareByDescending<Candidate> { it.score }
                    .thenByDescending { it.target.prior }
                    .thenBy { it.target.displayName }
            )
            // One entry per person, even if several surfaces matched.
            .distinctBy { it.target.id }
            .take(config.maxCandidates)

        return MatchOutcome(ranked, usable.map { it.text })
    }

    /** True when [outcome] is clear enough to confirm a single name. */
    fun isConfident(outcome: MatchOutcome): Boolean {
        val best = outcome.best ?: return false
        if (best.score < config.confidentScore) return false
        val runnerUp = outcome.runnerUp ?: return true
        // Two numbers for the same person is not a real ambiguity.
        if (runnerUp.target.id == best.target.id) return true
        return outcome.margin >= config.ambiguityMargin
    }

    /** True when there are several plausible people and we should ask. */
    fun isAmbiguous(outcome: MatchOutcome): Boolean {
        val best = outcome.best ?: return false
        val runnerUp = outcome.runnerUp ?: return false
        return best.score >= config.minimumScore &&
            runnerUp.score >= config.minimumScore &&
            outcome.margin < config.ambiguityMargin
    }

    // ── Surface forms ────────────────────────────────────────────────────────

    /**
     * Every string that could reasonably be spoken to mean this contact.
     *
     * Weights are trust multipliers. A string she has personally confirmed is
     * trusted above the contact's filed name, because it reflects how she
     * actually says it.
     */
    private fun surfacesFor(target: MatchTarget): List<Surface> {
        val out = mutableListOf<Surface>()
        val seen = mutableSetOf<String>()

        fun add(raw: String?, weight: Double, evidence: MatchEvidence) {
            val text = TextNormalizer.clean(raw ?: return)
            if (text.isEmpty()) return
            if (!seen.add(text + "|" + evidence.name)) return
            out += Surface(text, weight, evidence)
        }

        for (alias in target.learnedAliases) add(alias, 1.0, MatchEvidence.LEARNED_ALIAS)

        add(target.displayName, 1.0, MatchEvidence.EXACT_NAME)
        add(target.givenName, 1.0, MatchEvidence.EXACT_NAME)
        add(target.familyName, 0.97, MatchEvidence.EXACT_NAME)

        if (target.givenName.isNotBlank() && target.familyName.isNotBlank()) {
            add("${target.givenName} ${target.familyName}", 1.0, MatchEvidence.EXACT_NAME)
        }

        for (n in target.nicknames) add(n, 1.0, MatchEvidence.NICKNAME)

        // Nickname expansion in both directions: she may say "Betty" for a
        // contact filed as "Elizabeth", or "Elizabeth" for one filed as "Betty".
        val firstToken = TextNormalizer.clean(target.givenName).ifEmpty {
            TextNormalizer.clean(target.displayName).split(' ').firstOrNull().orEmpty()
        }
        if (firstToken.isNotEmpty()) {
            for (variant in Nicknames.variantsOf(firstToken)) {
                if (variant != firstToken) add(variant, 0.94, MatchEvidence.NICKNAME)
            }
        }

        add(target.organization, 0.80, MatchEvidence.ORGANIZATION)

        return out
    }

    /**
     * Partial results are slightly discounted, and low recognizer confidence is
     * damped — but never to zero. Confidence scores are unreliable for atypical
     * speech, so they inform the ranking rather than gate it.
     */
    private fun hypothesisWeight(h: Hypothesis): Double {
        val base = if (h.fromPartial) 0.97 else 1.0
        if (h.confidence < 0f) return base // engine gave us nothing to go on
        val confidenceFactor = 0.93 + 0.07 * h.confidence.coerceIn(0f, 1f)
        return base * confidenceFactor
    }

    // ── Comparison ───────────────────────────────────────────────────────────

    private fun compare(heard: TextNormalizer.Normalized, surface: Surface): Double {
        val surfaceTokens = surface.text.split(' ').filter { it.isNotEmpty() }
        if (surfaceTokens.isEmpty()) return 0.0

        // Whole-phrase equality first — the cheap, common, decisive case.
        if (heard.content == surface.text || heard.full == surface.text) return 1.0

        val tokenAligned = alignTokens(heard.contentTokens, surfaceTokens)

        // Also compare with spaces removed. Recognizers split and join names
        // unpredictably: "Mary Ann" becomes "maryann", "Marjorie" becomes
        // "marge or ee".
        val joinedHeard = heard.contentTokens.joinToString("")
        val joinedSurface = surfaceTokens.joinToString("")
        val joined = if (joinedHeard.length >= 3 && joinedSurface.length >= 3) {
            tokenSimilarity(joinedHeard, joinedSurface)
        } else 0.0

        return max(tokenAligned, joined * 0.98)
    }

    /**
     * Recall-oriented token alignment: every heard token must find a home in
     * the contact's name, but the contact may have extra tokens the speaker
     * didn't say. Saying "Marjorie" should fully match "Marjorie Hall".
     */
    private fun alignTokens(heardTokens: List<String>, surfaceTokens: List<String>): Double {
        val usable = heardTokens.filter { it.length >= config.minTokenLength }
        if (usable.isEmpty()) return 0.0

        var weightedSum = 0.0
        var weightTotal = 0.0
        var strongestToken = 0.0

        for (h in usable) {
            var best = 0.0
            for (s in surfaceTokens) {
                val sim = tokenSimilarity(h, s)
                if (sim > best) best = sim
            }
            if (best > strongestToken) strongestToken = best
            // Longer tokens are more informative and carry more of the verdict.
            val weight = h.length.toDouble()
            weightedSum += best * weight
            weightTotal += weight
        }

        if (weightTotal == 0.0) return 0.0
        var score = weightedSum / weightTotal

        // A genuine name match has an anchor: at least one spoken word that
        // clearly lands on the contact. Without one, this is several words each
        // vaguely resembling something — which is what a sentence of unrelated
        // speech looks like, and it should not average its way to a match.
        if (strongestToken < ANCHOR_THRESHOLD) score *= NO_ANCHOR_PENALTY

        // Saying more of the name than required is corroboration, not noise.
        if (usable.size >= 2 && surfaceTokens.size >= 2) {
            val covered = surfaceTokens.count { s ->
                usable.any { h -> tokenSimilarity(h, s) >= 0.85 }
            }
            if (covered >= 2) score = min(1.0, score + 0.03)
        }

        return score
    }

    /**
     * Similarity of two single words, taking the strongest available evidence.
     *
     * Each measure is discounted according to how much it can be trusted on its
     * own, and independent agreement between measures earns a small bonus. That
     * keeps recall high — a missed match costs her the call — without letting
     * any one noisy measure promote a stranger to the top of the list.
     */
    internal fun tokenSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0

        if (Nicknames.areRelated(a, b)) return NICKNAME_BRIDGE

        val jw = StringDistance.jaroWinkler(a, b)
        val phonetic = DoubleMetaphone.similarity(a, b) * 0.96
        val dice = StringDistance.diceBigram(a, b) * 0.88
        val prefix = when {
            a.length < b.length -> StringDistance.prefixSimilarity(a, b) * 0.93
            b.length < a.length -> StringDistance.prefixSimilarity(b, a) * 0.93
            else -> 0.0
        }

        val best = maxOf(jw, phonetic, dice, prefix)

        // Corroboration: two measures independently agreeing is worth more than
        // one measure shouting.
        val strong = listOf(jw, phonetic, dice, prefix).count { it >= 0.80 }
        val bonus = if (strong >= 2) 0.02 else 0.0

        return min(1.0, best + bonus)
    }
}
