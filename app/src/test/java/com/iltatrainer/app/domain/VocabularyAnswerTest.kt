package com.iltatrainer.app.domain

import com.iltatrainer.app.data.VocabularyWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VocabularyAnswerTest {

    private val word = VocabularyWord(
        id = "time",
        lemma = "time",
        pos = "noun",
        forms = listOf("time", "times"),
    )

    @Test
    fun `exact headword is correct and credits spelling`() {
        val result = VocabularyAnswer.checkWritten(word, " time ")
        assertTrue(result.correct)
        assertTrue(result.exactSpelling)
        assertFalse(result.almost)
        assertNotNull(result.matchedForm)
    }

    @Test
    fun `accepted inflected form is correct but does not credit headword spelling`() {
        val result = VocabularyAnswer.checkWritten(word, "Times")
        assertTrue(result.correct)
        assertFalse(result.exactSpelling)
        assertEquals("times", result.matchedForm)
    }

    @Test
    fun `one typo on a long word counts as almost correct`() {
        val longWord = VocabularyWord(id = "above", lemma = "above", forms = listOf("above"))
        val result = VocabularyAnswer.checkWritten(longWord, "abowe")
        assertTrue(result.correct)
        assertTrue(result.almost)
        assertFalse(result.exactSpelling)
    }

    @Test
    fun `short words do not forgive typos`() {
        val shortWord = VocabularyWord(id = "cat", lemma = "cat", forms = listOf("cat", "cats"))
        assertFalse(VocabularyAnswer.checkWritten(shortWord, "cut").correct)
    }

    @Test
    fun `unrelated input is wrong`() {
        assertFalse(VocabularyAnswer.checkWritten(word, "moment").correct)
        assertFalse(VocabularyAnswer.checkWritten(word, "").correct)
    }

    @Test
    fun `spoken answer accepts the headword and tolerates one asr slip`() {
        assertTrue(VocabularyAnswer.checkSpoken(word, "Time.").correct)
        val longWord = VocabularyWord(id = "above", lemma = "above", forms = listOf("above"))
        val spoken = VocabularyAnswer.checkSpoken(longWord, "abov")
        assertTrue(spoken.correct)
        assertTrue(spoken.almost)
        assertFalse(VocabularyAnswer.checkSpoken(word, "team").correct)
    }

    @Test
    fun `normalization strips punctuation and collapses spaces`() {
        val phrase = VocabularyWord(id = "look-up", lemma = "look up", forms = listOf("look up"))
        assertEquals("look up", VocabularyAnswer.normalize("  Look   UP! "))
        assertTrue(VocabularyAnswer.checkWritten(phrase, "look up").correct)
    }

    @Test
    fun `spoken answer accepts the acoustic homophone of the expected word`() {
        val know = VocabularyWord(id = "know", lemma = "know", forms = listOf("know", "knew", "known", "knows"))
        val result = VocabularyAnswer.checkSpoken(know, "No.")
        assertTrue("'no' is how 'know' sounds", result.correct)
        assertFalse(result.exactSpelling)
    }

    @Test
    fun `written answers do not allow homophones`() {
        val know = VocabularyWord(id = "know", lemma = "know", forms = listOf("know", "knew", "known", "knows"))
        assertFalse(VocabularyAnswer.checkWritten(know, "no").correct)
    }

    @Test
    fun `spoken answer tolerates recognizer fillers and repeated words`() {
        val above = VocabularyWord(id = "above", lemma = "above", forms = listOf("above"))
        assertTrue(VocabularyAnswer.checkSpoken(above, "above above.").correct)
        assertTrue(VocabularyAnswer.checkSpoken(above, "it is above").correct)
        assertTrue(VocabularyAnswer.checkSpoken(above, "Above!").correct)
        assertFalse(VocabularyAnswer.checkSpoken(above, "below").correct)
    }

    @Test
    fun `accepted spoken inflected forms are reported`() {
        val know = VocabularyWord(id = "know", lemma = "know", forms = listOf("know", "knew", "known"))
        val result = VocabularyAnswer.checkSpoken(know, "knew")
        assertTrue(result.correct)
        assertEquals("knew", result.matchedForm)
    }

    @Test
    fun `levenshtein distance is correct for small examples`() {
        assertEquals(0, VocabularyAnswer.levenshtein("time", "time"))
        assertEquals(1, VocabularyAnswer.levenshtein("time", "times"))
        assertEquals(1, VocabularyAnswer.levenshtein("above", "abowe"))
        assertEquals(5, VocabularyAnswer.levenshtein("cat", "mouse"))
    }
}
