package com.sovereignvoice.granna.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneticsTest {

    private fun sameSound(a: String, b: String) =
        DoubleMetaphone.encode(a).matches(DoubleMetaphone.encode(b))

    @Test
    fun `names that sound alike encode alike`() {
        val pairs = listOf(
            "Smith" to "Smyth",
            "Katherine" to "Catherine",
            "Kathleen" to "Cathleen",
            "Marjorie" to "Margery",
            "Steven" to "Stephen",
            "Jon" to "John",
            "Rachel" to "Rachael",
            "Sara" to "Sarah",
            "Ann" to "Anne",
            "Carey" to "Cary",
            "Deborah" to "Debora",
            "Phillip" to "Philip",
            "Alan" to "Allan"
        )
        for ((a, b) in pairs) {
            assertTrue("\"$a\" and \"$b\" should encode alike", sameSound(a, b))
        }
    }

    @Test
    fun `names that sound different encode differently`() {
        val pairs = listOf(
            "Marjorie" to "Kathleen",
            "Smith" to "Nguyen",
            "Robert" to "Susan",
            "Mom" to "Callie"
        )
        for ((a, b) in pairs) {
            assertTrue("\"$a\" and \"$b\" should not encode alike", !sameSound(a, b))
        }
    }

    @Test
    fun `similarity is bounded and symmetric`() {
        val words = listOf("marjorie", "margery", "kathleen", "mom", "callie", "")
        for (a in words) for (b in words) {
            val s = DoubleMetaphone.similarity(a, b)
            assertTrue("similarity out of range for ($a,$b): $s", s in 0.0..1.0)
            assertEquals(
                "similarity should be symmetric for ($a,$b)",
                s, DoubleMetaphone.similarity(b, a), 1e-9
            )
        }
    }

    @Test
    fun `encoding empty or non alphabetic input is safe`() {
        assertEquals(DoubleMetaphone.Key("", ""), DoubleMetaphone.encode(""))
        assertEquals(DoubleMetaphone.Key("", ""), DoubleMetaphone.encode("123 !!"))
    }

    @Test
    fun `silent leading letters are skipped`() {
        assertTrue(sameSound("Knight", "Night"))
        assertTrue(sameSound("Wright", "Rite"))
    }
}

class StringDistanceTest {

    @Test
    fun `levenshtein basics`() {
        assertEquals(0, StringDistance.levenshtein("marjorie", "marjorie"))
        assertEquals(1, StringDistance.levenshtein("marjorie", "marjori"))
        assertEquals(8, StringDistance.levenshtein("", "marjorie"))
    }

    @Test
    fun `similarity measures stay in range`() {
        val words = listOf("marjorie", "margery", "", "a", "kathleen o brien")
        for (a in words) for (b in words) {
            assertTrue(StringDistance.levenshteinSimilarity(a, b) in 0.0..1.0)
            assertTrue(StringDistance.jaro(a, b) in 0.0..1.0)
            assertTrue(StringDistance.jaroWinkler(a, b) in 0.0..1.0)
            assertTrue(StringDistance.diceBigram(a, b) in 0.0..1.0)
        }
    }

    @Test
    fun `jaro winkler rewards a shared prefix`() {
        val sharedPrefix = StringDistance.jaroWinkler("marjorie", "marjory")
        val sharedSuffix = StringDistance.jaroWinkler("marjorie", "banjorie")
        assertTrue(
            "prefix agreement should score higher than suffix agreement",
            sharedPrefix > sharedSuffix
        )
    }

    @Test
    fun `identical strings score one`() {
        assertEquals(1.0, StringDistance.jaroWinkler("mom", "mom"), 1e-9)
        assertEquals(1.0, StringDistance.diceBigram("mom", "mom"), 1e-9)
        assertEquals(1.0, StringDistance.levenshteinSimilarity("mom", "mom"), 1e-9)
    }

    @Test
    fun `short prefixes are damped`() {
        val long = StringDistance.prefixSimilarity("marjo", "marjorie")
        val short = StringDistance.prefixSimilarity("ma", "marjorie")
        assertTrue("a two letter prefix must be weaker than a five letter one", short < long)
    }
}
