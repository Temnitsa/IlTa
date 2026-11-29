package com.iltatrainer.app.data

import android.content.res.AssetManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class VocabularyExample(
    val en: String = "",
    val ru: String = "",
)

/** One meaning of a word. A flashcard is created per sense. */
@Serializable
data class VocabularySense(
    val id: String,
    val definition: String = "",
    val examples: List<VocabularyExample> = emptyList(),
)

/**
 * One dictionary entry = one word (lemma). Senses inside give the meanings used by cards.
 */
@Serializable
data class VocabularyWord(
    val id: String,
    val lemma: String,
    val pos: String = "",
    val rank: Int = 0,
    val band: String = "core",
    val forms: List<String> = emptyList(),
    val ipa: String = "",
    val senses: List<VocabularySense> = emptyList(),
    /** Optional knowledge-graph position (normalised 0..1) and semantic links to other words. */
    val graphX: Float = Float.NaN,
    val graphY: Float = Float.NaN,
    val links: List<String> = emptyList(),
) {
    val primaryDefinition: String get() = senses.firstOrNull()?.definition.orEmpty()
    val formsOrLemma: List<String> get() = if (forms.isEmpty()) listOf(lemma) else forms
}

@Serializable
data class VocabularyPack(
    val version: Int = 1,
    val sources: List<String> = emptyList(),
    val words: List<VocabularyWord> = emptyList(),
)

/** A flashcard: a word sense plus the word it belongs to. */
data class VocabularyCard(
    val word: VocabularyWord,
    val sense: VocabularySense,
) {
    val id: String get() = cardId(word.id, sense.id)

    companion object {
        fun cardId(wordId: String, senseId: String): String = "$wordId#$senseId"
    }
}

data class VocabularyLoadResult(
    val words: List<VocabularyWord> = emptyList(),
    val errors: List<String> = emptyList(),
) {
    val wordsById: Map<String, VocabularyWord> = words.associateBy { it.id }
    val cards: List<VocabularyCard> = words.flatMap { word ->
        word.senses.map { sense -> VocabularyCard(word, sense) }
    }
    val cardsById: Map<String, VocabularyCard> = cards.associateBy { it.id }
    val isEmpty: Boolean get() = words.isEmpty()
}

/**
 * Loads the bundled vocabulary pack from `assets/data/vocabulary/words_1000.json`.
 * Everything is offline; a missing or broken pack is reported through [VocabularyLoadResult.errors].
 */
class VocabularyRepository(private val assets: AssetManager) {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun load(): VocabularyLoadResult {
        val errors = mutableListOf<String>()
        val raw = try {
            assets.open(PACK_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (t: Throwable) {
            errors += "Cannot open $PACK_PATH: ${t.message ?: t.javaClass.simpleName}"
            return VocabularyLoadResult(errors = errors)
        }
        val pack = try {
            json.decodeFromString<VocabularyPack>(raw)
        } catch (t: Throwable) {
            errors += "Cannot parse $PACK_PATH: ${t.message ?: t.javaClass.simpleName}"
            return VocabularyLoadResult(errors = errors)
        }
        val seen = LinkedHashMap<String, VocabularyWord>()
        pack.words.forEach { word ->
            when {
                word.id.isBlank() || word.lemma.isBlank() ->
                    errors += "Vocabulary word with empty id/lemma skipped"
                word.senses.isEmpty() ->
                    errors += "Vocabulary word '${word.id}' has no senses and was skipped"
                seen.putIfAbsent(word.id, word) != null ->
                    errors += "Duplicate vocabulary word id '${word.id}' skipped"
                else -> Unit
            }
        }
        return VocabularyLoadResult(
            words = seen.values.sortedBy { it.rank },
            errors = errors,
        )
    }

    companion object {
        const val PACK_PATH = "data/vocabulary/words_1000.json"
    }
}
