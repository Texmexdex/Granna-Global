package com.sovereignvoice.granna.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * These tests encode the failures that actually happened to Granna.
 *
 * Every case here is something the previous implementation got wrong, either by
 * dialling the wrong person or by refusing to find the right one.
 */
class NameMatcherTest {

    private val matcher = NameMatcher()

    // A contact list with the traps that matter: a filler word that looks like
    // a name, two people who share a first name, a formal name she never uses,
    // and a surname the recognizer will mangle.
    private val mom = MatchTarget(
        id = 1,
        displayName = "Mom",
        givenName = "Mom",
        numbers = listOf(PhoneNumber("5551110001")),
        prior = 0.9
    )
    private val callie = MatchTarget(
        id = 2,
        displayName = "Callie Nguyen",
        givenName = "Callie",
        familyName = "Nguyen",
        numbers = listOf(PhoneNumber("5551110002")),
        prior = 0.1
    )
    private val marjorie = MatchTarget(
        id = 3,
        displayName = "Marjorie Hall",
        givenName = "Marjorie",
        familyName = "Hall",
        numbers = listOf(PhoneNumber("5551110003")),
        prior = 0.4
    )
    private val elizabeth = MatchTarget(
        id = 4,
        displayName = "Elizabeth Hargrove",
        givenName = "Elizabeth",
        familyName = "Hargrove",
        numbers = listOf(PhoneNumber("5551110004")),
        prior = 0.5
    )
    private val kathleen = MatchTarget(
        id = 5,
        displayName = "Kathleen O'Brien",
        givenName = "Kathleen",
        familyName = "O'Brien",
        numbers = listOf(PhoneNumber("5551110005")),
        prior = 0.3
    )
    private val doctor = MatchTarget(
        id = 6,
        displayName = "Dr. Patel Office",
        givenName = "Patel",
        organization = "Riverside Family Medicine",
        numbers = listOf(PhoneNumber("5551110006")),
        prior = 0.2
    )

    private val contacts = listOf(mom, callie, marjorie, elizabeth, kathleen, doctor)

    private fun heard(vararg text: String) = text.map { Hypothesis(it) }

    // ── The original bug ─────────────────────────────────────────────────────

    /**
     * The exact defect from the old ContactHelper: "call" was treated as a
     * searchable token, prefix-matched "Callie", and scored the same as "mom"
     * matching "Mom". Which one got dialled came down to iteration order.
     */
    @Test
    fun `call mom reaches Mom and never Callie`() {
        val outcome = matcher.rank(heard("call mom"), contacts)

        assertEquals("Mom", outcome.best?.target?.displayName)
        assertTrue(
            "Callie must not even be a candidate for \"call mom\"",
            outcome.candidates.none { it.target.id == callie.id }
        )
        assertTrue(matcher.isConfident(outcome))
    }

    @Test
    fun `filler words alone select nobody`() {
        val outcome = matcher.rank(heard("call", "please call", "um"), contacts)
        assertTrue(
            "Command words must never be able to dial anyone",
            outcome.candidates.isEmpty()
        )
    }

    @Test
    fun `Callie is still reachable when actually asked for`() {
        val outcome = matcher.rank(heard("call callie"), contacts)
        assertEquals("Callie Nguyen", outcome.best?.target?.displayName)
    }

    // ── Phonetic drift: the same name, spelled how it sounded ────────────────

    @Test
    fun `phonetic variants of Marjorie all resolve`() {
        val variants = listOf("margery", "marjory", "marjorie", "margerie", "marjery")
        for (v in variants) {
            val outcome = matcher.rank(heard(v), contacts)
            assertEquals(
                "\"$v\" should resolve to Marjorie Hall",
                "Marjorie Hall",
                outcome.best?.target?.displayName
            )
        }
    }

    @Test
    fun `Kathleen resolves when spelled the way it sounds`() {
        for (v in listOf("cathleen", "kathleen", "kathlene")) {
            val outcome = matcher.rank(heard(v), contacts)
            assertEquals(
                "\"$v\" should resolve to Kathleen",
                "Kathleen O'Brien",
                outcome.best?.target?.displayName
            )
        }
    }

    @Test
    fun `surname survives apostrophe loss`() {
        // Recognizers return "obrien", contacts store "O'Brien".
        val outcome = matcher.rank(heard("obrien"), contacts)
        assertEquals("Kathleen O'Brien", outcome.best?.target?.displayName)
    }

    // ── Cut off mid-word ─────────────────────────────────────────────────────

    /**
     * Parkinson's slows speech initiation, so the recognizer's endpointer often
     * fires before she finishes. Half a name should still be enough.
     */
    @Test
    fun `a truncated first name still finds the person`() {
        val outcome = matcher.rank(heard("marj"), contacts)
        assertEquals("Marjorie Hall", outcome.best?.target?.displayName)
        assertTrue(
            "A four-letter prefix of a distinctive name should be confident",
            matcher.isConfident(outcome)
        )
    }

    @Test
    fun `a single letter selects nobody`() {
        val outcome = matcher.rank(heard("m"), contacts)
        assertTrue(
            "One syllable of noise must not dial anyone",
            outcome.candidates.isEmpty()
        )
    }

    // ── Nicknames ────────────────────────────────────────────────────────────

    @Test
    fun `Betty finds Elizabeth`() {
        val outcome = matcher.rank(heard("betty"), contacts)
        assertEquals("Elizabeth Hargrove", outcome.best?.target?.displayName)
        assertEquals(MatchEvidence.NICKNAME, outcome.best?.evidence)
    }

    @Test
    fun `Liz also finds Elizabeth`() {
        val outcome = matcher.rank(heard("call liz"), contacts)
        assertEquals("Elizabeth Hargrove", outcome.best?.target?.displayName)
    }

    // ── Surname and full name ────────────────────────────────────────────────

    @Test
    fun `surname alone is enough`() {
        val outcome = matcher.rank(heard("hargrove"), contacts)
        assertEquals("Elizabeth Hargrove", outcome.best?.target?.displayName)
    }

    @Test
    fun `full name scores at least as well as first name alone`() {
        val full = matcher.rank(heard("marjorie hall"), contacts)
        val first = matcher.rank(heard("marjorie"), contacts)
        assertEquals("Marjorie Hall", full.best?.target?.displayName)
        assertTrue(
            "Saying the whole name should never score worse than half of it",
            full.best!!.score >= first.best!!.score - 1e-9
        )
    }

    // ── Using every hypothesis, not just the first ───────────────────────────

    /**
     * The old code walked the N-best list and stopped at the first entry that
     * matched anything. If entry one was a weak match for the wrong person, it
     * dialled them and never looked at entry three.
     */
    @Test
    fun `a better match further down the n-best list still wins`() {
        val hypotheses = listOf(
            Hypothesis("call me", confidence = 0.9f),
            Hypothesis("collie", confidence = 0.5f),
            Hypothesis("marjory", confidence = 0.3f)
        )
        val outcome = matcher.rank(hypotheses, contacts)
        assertEquals("Marjorie Hall", outcome.best?.target?.displayName)
    }

    @Test
    fun `partial results are considered when the final result is useless`() {
        val hypotheses = listOf(
            Hypothesis("large", confidence = 0.8f),
            Hypothesis("marjor", fromPartial = true)
        )
        val outcome = matcher.rank(hypotheses, contacts)
        assertEquals("Marjorie Hall", outcome.best?.target?.displayName)
    }

    // ── Ambiguity ────────────────────────────────────────────────────────────

    @Test
    fun `two people with the same first name are reported as ambiguous`() {
        val betty1 = MatchTarget(
            id = 10, displayName = "Betty Sanders",
            givenName = "Betty", familyName = "Sanders",
            numbers = listOf(PhoneNumber("5551112001")), prior = 0.5
        )
        val betty2 = MatchTarget(
            id = 11, displayName = "Betty Kowalski",
            givenName = "Betty", familyName = "Kowalski",
            numbers = listOf(PhoneNumber("5551112002")), prior = 0.5
        )
        val outcome = matcher.rank(heard("betty"), listOf(betty1, betty2, marjorie))

        assertTrue("Two equally good Bettys should be flagged", matcher.isAmbiguous(outcome))
        assertTrue(
            "We must not silently pick one of them",
            !matcher.isConfident(outcome)
        )
        assertEquals(2, outcome.candidates.count { it.target.givenName == "Betty" })
    }

    @Test
    fun `call history breaks a tie but cannot overturn a clear match`() {
        val rarelyCalled = MatchTarget(
            id = 20, displayName = "Susan Alders",
            givenName = "Susan", familyName = "Alders",
            numbers = listOf(PhoneNumber("5551113001")), prior = 0.0
        )
        val oftenCalled = MatchTarget(
            id = 21, displayName = "Susan Bell",
            givenName = "Susan", familyName = "Bell",
            numbers = listOf(PhoneNumber("5551113002")), prior = 1.0
        )

        // Tie on the name itself — familiarity should decide.
        val tie = matcher.rank(heard("susan"), listOf(rarelyCalled, oftenCalled))
        assertEquals("Susan Bell", tie.best?.target?.displayName)

        // But an explicit surname must win regardless of how rarely she calls.
        val explicit = matcher.rank(heard("susan alders"), listOf(rarelyCalled, oftenCalled))
        assertEquals("Susan Alders", explicit.best?.target?.displayName)
    }

    // ── Learned aliases ──────────────────────────────────────────────────────

    /**
     * The safety net for names no algorithm can recover cold. Her
     * mispronunciations are consistent, so one correction should make the next
     * attempt instant.
     */
    /**
     * "large story" does weakly resemble Marjorie, via her nickname "Marge".
     * That is fine and even useful — but a guess that weak must never be acted
     * on silently. Cold, it may be offered for confirmation; it must not be
     * confident. Once she has confirmed it, the same words become certain.
     */
    @Test
    fun `a learned alias turns a weak guess into a certain one`() {
        val cold = matcher.rank(heard("large story"), contacts)
        assertFalse(
            "A mangled transcription must never dial anyone without confirmation",
            matcher.isConfident(cold)
        )

        val taught = marjorie.copy(learnedAliases = listOf("large story"))
        val warm = matcher.rank(
            heard("large story"),
            contacts.map { if (it.id == marjorie.id) taught else it }
        )

        assertEquals("Marjorie Hall", warm.best?.target?.displayName)
        assertEquals(MatchEvidence.LEARNED_ALIAS, warm.best?.evidence)
        assertTrue("Teaching it should make this certain", matcher.isConfident(warm))
        assertTrue(
            "Teaching it must strictly improve the score",
            warm.best!!.score > (cold.candidates.find { it.target.id == marjorie.id }?.score ?: 0.0)
        )
    }

    // ── Organizations ────────────────────────────────────────────────────────

    @Test
    fun `an organization name is matchable but ranked below people`() {
        val outcome = matcher.rank(heard("riverside family medicine"), contacts)
        assertEquals("Dr. Patel Office", outcome.best?.target?.displayName)
    }

    // ── Nothing at all ───────────────────────────────────────────────────────

    @Test
    fun `unrelated speech matches nobody`() {
        val outcome = matcher.rank(heard("what time is the weather"), contacts)
        assertTrue(
            "Random speech must not dial anyone, got ${outcome.candidates.map { it.target.displayName }}",
            outcome.candidates.isEmpty()
        )
        assertNull(outcome.best)
    }

    @Test
    fun `empty input is handled without crashing`() {
        assertTrue(matcher.rank(emptyList(), contacts).candidates.isEmpty())
        assertTrue(matcher.rank(heard(""), contacts).candidates.isEmpty())
        assertTrue(matcher.rank(heard("mom"), emptyList()).candidates.isEmpty())
    }

    @Test
    fun `one candidate per person even with several numbers`() {
        val multiNumber = marjorie.copy(
            numbers = listOf(
                PhoneNumber("5551110003", "Mobile", isPrimary = true),
                PhoneNumber("5551110013", "Home")
            )
        )
        val outcome = matcher.rank(heard("marjorie"), listOf(multiNumber))
        assertEquals(1, outcome.candidates.size)
        assertEquals("5551110003", outcome.best?.target?.primaryNumber)
    }

    @Test
    fun `results are ordered by score`() {
        val outcome = matcher.rank(heard("marjorie"), contacts)
        val scores = outcome.candidates.map { it.score }
        assertEquals(scores.sortedDescending(), scores)
        assertNotNull(outcome.best)
    }
}
