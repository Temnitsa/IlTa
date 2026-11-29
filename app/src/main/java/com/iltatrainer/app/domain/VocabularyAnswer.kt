package com.iltatrainer.app.domain

import com.iltatrainer.app.data.VocabularyWord

/**
 * Answer checking for vocabulary cards.
 *
 * Semantics: the card asks to recall the English word by its English definition. The learner may
 * type the word or say it. We accept the headword and any standard inflected form (a generated
 * form is still the same word), tolerate one typo/ASR slip on longer words, and report separately
 * whether the spelling exactly matched the headword (that feeds the "spelling" familiarity axis).
 */
object VocabularyAnswer {

    data class Result(
        val correct: Boolean,
        val almost: Boolean,
        val exactSpelling: Boolean,
        val matchedForm: String?,
    ) {
        companion object {
            val WRONG = Result(correct = false, almost = false, exactSpelling = false, matchedForm = null)
        }
    }

    private val PUNCTUATION = Regex("[^\\p{L}\\p{N}' -]+")

    fun normalize(raw: String): String = raw
        .replace('\u00A0', ' ')
        .trim()
        .lowercase()
        .replace(PUNCTUATION, " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun checkWritten(word: VocabularyWord, input: String): Result {
        val normalizedInput = normalize(input)
        if (normalizedInput.isEmpty()) return Result.WRONG
        val headword = normalize(word.lemma)
        if (normalizedInput == headword) {
            return Result(correct = true, almost = false, exactSpelling = true, matchedForm = word.lemma)
        }
        val matchedForm = word.formsOrLemma.firstOrNull { normalize(it) == normalizedInput }
        if (matchedForm != null) {
            return Result(correct = true, almost = false, exactSpelling = false, matchedForm = matchedForm)
        }
        if (isNearMiss(normalizedInput, headword)) {
            return Result(correct = true, almost = true, exactSpelling = false, matchedForm = null)
        }
        return Result.WRONG
    }

    /**
     * Voice answers come from ASR, so one wrong/extra character is tolerated more often than for
     * typing. [transcript] is the raw recognizer output.
     */
    fun checkSpoken(word: VocabularyWord, transcript: String): Result {
        val normalizedInput = normalize(transcript)
        if (normalizedInput.isEmpty()) return Result.WRONG
        val headword = normalize(word.lemma)
        if (normalizedInput == headword) {
            return Result(correct = true, almost = false, exactSpelling = true, matchedForm = word.lemma)
        }
        val matchedForm = word.formsOrLemma.firstOrNull { normalize(it) == normalizedInput }
        if (matchedForm != null) {
            return Result(correct = true, almost = false, exactSpelling = false, matchedForm = matchedForm)
        }
        if (isNearMiss(normalizedInput, headword, tolerance = spokenTolerance(headword.length))) {
            return Result(correct = true, almost = true, exactSpelling = false, matchedForm = null)
        }
        return Result.WRONG
    }

    /** Levenshtein distance with early exit; returns true when the input is one small slip away. */
    fun isNearMiss(input: String, expected: String, tolerance: Int = writtenTolerance(expected.length)): Boolean {
        if (input.isEmpty() || expected.isEmpty()) return false
        if (kotlin.math.abs(input.length - expected.length) > tolerance) return false
        return levenshtein(input, expected, tolerance) <= tolerance
    }

    fun levenshtein(a: String, b: String, maxDistance: Int = Int.MAX_VALUE): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        a.forEachIndexed { i, charA ->
            current[0] = i + 1
            var rowMin = current[0]
            b.forEachIndexed { j, charB ->
                val insertion = current[j] + 1
                val deletion = previous[j + 1] + 1
                val substitution = previous[j] + if (charA == charB) 0 else 1
                current[j + 1] = minOf(insertion, deletion, substitution)
                rowMin = minOf(rowMin, current[j + 1])
            }
            if (rowMin > maxDistance) return maxDistance + 1
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    private fun writtenTolerance(length: Int): Int = when {
        length >= 5 -> 1
        else -> 0
    }

    private fun spokenTolerance(length: Int): Int = when {
        length >= 7 -> 2
        length >= 4 -> 1
        else -> 0
    }
}
