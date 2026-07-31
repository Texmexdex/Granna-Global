package com.sovereignvoice.granna.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextNormalizerTest {

    @Test
    fun `filler words are stripped from the matchable part`() {
        val n = TextNormalizer.normalize("I want to call Marjorie please")
        assertEquals("marjorie", n.content)
    }

    @Test
    fun `an utterance of pure filler leaves nothing to match`() {
        assertTrue(TextNormalizer.normalize("call").isBlank)
        assertTrue(TextNormalizer.normalize("um, can you please").isBlank)
    }

    @Test
    fun `punctuation and accents are folded`() {
        assertEquals("obrien", TextNormalizer.clean("O'Brien"))
        assertEquals("renee", TextNormalizer.clean("Renée"))
        assertEquals("mary jane", TextNormalizer.clean("Mary-Jane"))
        assertEquals("dr patel", TextNormalizer.clean("Dr. Patel"))
    }

    // ── The confirmation bug ─────────────────────────────────────────────────

    /**
     * The old code kept "call" in its list of affirmatives and used substring
     * matching, so answering "no, I want to call Betty" dialled whoever was
     * pending. A rejection has to read as a rejection.
     */
    @Test
    fun `no followed by a name is a rejection`() {
        assertEquals(false, TextNormalizer.classifyConfirmation("no, I want to call Betty"))
        assertEquals(false, TextNormalizer.classifyConfirmation("no call someone else"))
        assertEquals(false, TextNormalizer.classifyConfirmation("nope"))
        assertEquals(false, TextNormalizer.classifyConfirmation("that's the wrong one"))
    }

    @Test
    fun `plain agreement is accepted`() {
        assertEquals(true, TextNormalizer.classifyConfirmation("yes"))
        assertEquals(true, TextNormalizer.classifyConfirmation("yeah that's right"))
        assertEquals(true, TextNormalizer.classifyConfirmation("yep please"))
        assertEquals(true, TextNormalizer.classifyConfirmation("okay"))
        assertEquals(true, TextNormalizer.classifyConfirmation("uh huh"))
    }

    @Test
    fun `an ambiguous answer is reported as unknown rather than guessed`() {
        assertNull(TextNormalizer.classifyConfirmation("marjorie"))
        assertNull(TextNormalizer.classifyConfirmation("hello"))
        assertNull(TextNormalizer.classifyConfirmation(""))
    }

    @Test
    fun `when both yes and no appear we treat it as no`() {
        // Dialling the wrong person is worse than asking a second time.
        assertFalse(TextNormalizer.classifyConfirmation("yes no wait")!!)
    }

    // ── Numeric choice ───────────────────────────────────────────────────────

    @Test
    fun `spoken numbers and their homophones are understood`() {
        assertEquals(1, TextNormalizer.parseChoiceNumber("one"))
        assertEquals(1, TextNormalizer.parseChoiceNumber("won"))
        assertEquals(2, TextNormalizer.parseChoiceNumber("two"))
        assertEquals(2, TextNormalizer.parseChoiceNumber("to"))
        assertEquals(2, TextNormalizer.parseChoiceNumber("number 2"))
        assertEquals(3, TextNormalizer.parseChoiceNumber("three"))
        assertNull(TextNormalizer.parseChoiceNumber("marjorie"))
    }
}
