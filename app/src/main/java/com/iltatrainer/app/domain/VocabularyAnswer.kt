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
     * Voice answers come from ASR, so they get more slack than typing: the transcript can add
     * fillers or repeat the word ("above above"), the recognizer can pick a homophone
     * ("know" -> "no") or make a small slip. [transcript] is the raw recognizer output.
     */
    fun checkSpoken(word: VocabularyWord, transcript: String): Result {
        val normalizedInput = normalize(transcript)
        if (normalizedInput.isEmpty()) return Result.WRONG
        val headword = normalize(word.lemma)
        if (normalizedInput == headword) {
            return Result(correct = true, almost = false, exactSpelling = true, matchedForm = word.lemma)
        }
        val forms = word.formsOrLemma.map { normalize(it) }.filter { it.isNotEmpty() }.distinct()
        val matchedForm = forms.firstOrNull { it == normalizedInput }
        if (matchedForm != null) {
            return Result(correct = true, almost = false, exactSpelling = false, matchedForm = matchedForm)
        }

        // Recognizers often wrap a short answer in extra words or repeat it. Accept the expected
        // word when it appears as a whole token of the transcript.
        val tokens = normalizedInput.split(' ').filter { it.isNotEmpty() }
        if (tokens.any { it == headword }) {
            return Result(correct = true, almost = false, exactSpelling = false, matchedForm = word.lemma)
        }
        val tokenForm = tokens.firstOrNull { token -> forms.any { it == token } }
        if (tokenForm != null) {
            return Result(correct = true, almost = false, exactSpelling = false, matchedForm = tokenForm)
        }

        // Words that sound identical cannot be told apart by the acoustic model. Accept the
        // usual homophone spellings of the expected answer.
        val homophones = HOMOPHONES[headword].orEmpty() + forms.flatMap { HOMOPHONES[it].orEmpty() }
        if (homophones.isNotEmpty() && tokens.any { it in homophones }) {
            return Result(correct = true, almost = true, exactSpelling = false, matchedForm = null)
        }

        val tolerance = spokenTolerance(headword.length)
        if (isNearMiss(normalizedInput, headword, tolerance)) {
            return Result(correct = true, almost = true, exactSpelling = false, matchedForm = null)
        }
        if (tokens.any { isNearMiss(it, headword, tolerance) }) {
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

    /**
     * Common English homophones (normalized, lowercase). Only used for spoken answers: they are
     * indistinguishable acoustically, so a recognizer is allowed to return any spelling of the
     * expected pronunciation.
     */
    private val HOMOPHONES: Map<String, Set<String>> = buildMap {
        fun group(vararg words: String) {
            val set = words.toSet()
            for (word in words) put(word, set - word)
        }
        group("know", "no")
        group("new", "knew", "gnu")
        group("right", "write", "wright")
        group("hear", "here")
        group("see", "sea")
        group("two", "to", "too")
        group("meet", "meat")
        group("week", "weak")
        group("whole", "hole")
        group("wait", "weight")
        group("four", "for")
        group("one", "won")
        group("son", "sun")
        group("way", "weigh")
        group("buy", "by", "bye")
        group("blue", "blew")
        group("red", "read")
        group("road", "rode")
        group("wear", "where", "ware")
        group("break", "brake")
        group("fair", "fare")
        group("flower", "flour")
        group("hair", "hare")
        group("pair", "pear")
        group("plain", "plane")
        group("threw", "through")
        group("weather", "whether")
        group("wood", "would")
        group("board", "bored")
        group("cell", "sell")
        group("dear", "deer")
        group("die", "dye")
        group("great", "grate")
        group("heal", "heel")
        group("knight", "night")
        group("mail", "male")
        group("peace", "piece")
        group("rain", "reign")
        group("sail", "sale")
        group("scene", "seen")
        group("sole", "soul")
        group("stair", "stare")
        group("steal", "steel")
        group("tail", "tale")
        group("toe", "tow")
        group("waist", "waste")
        group("passed", "past")
        group("allowed", "aloud")
        group("which", "witch")
        group("not", "knot")
        group("in", "inn")
        group("our", "hour")
        group("oar", "or", "ore")
        group("ate", "eight")
        group("ball", "bawl")
        group("be", "bee")
        group("beat", "beet")
        group("berry", "bury")
        group("bread", "bred")
        group("ceiling", "sealing")
        group("check", "cheque")
        group("earn", "urn")
        group("flew", "flu", "flue")
        group("groan", "grown")
        group("hall", "haul")
        group("idle", "idol")
        group("lesson", "lessen")
        group("loan", "lone")
        group("made", "maid")
        group("mind", "mined")
        group("morning", "mourning")
        group("none", "nun")
        group("principal", "principle")
        group("profit", "prophet")
        group("real", "reel")
        group("role", "roll")
        group("root", "route")
        group("sight", "site", "cite")
        group("some", "sum")
        group("stationary", "stationery")
        group("straight", "strait")
        group("throne", "thrown")
        group("tide", "tied")
        group("vain", "vein")
        group("vary", "very")
        group("wail", "whale")
        group("warn", "worn")
        group("wave", "waive")
    }
}
