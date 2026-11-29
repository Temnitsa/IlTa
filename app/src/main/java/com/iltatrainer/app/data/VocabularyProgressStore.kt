package com.iltatrainer.app.data

import android.content.Context
import com.iltatrainer.app.domain.ReviewRating
import com.iltatrainer.app.domain.VocabularySrs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalDate

/**
 * Scheduling state of one flashcard (one word sense).
 *
 * [stabilityDays] is the FSRS-6 memory stability in days (not the next interval itself) and
 * [difficulty] is the FSRS difficulty in 1..10. [state], [step], [scheduledDays] and [elapsedDays]
 * describe the FSRS card lifecycle; all of them have defaults so JSON saved by the old simplified
 * scheduler still decodes. Legacy cards load with `state = 0` (NEW) and are migrated to REVIEW by
 * [com.iltatrainer.app.domain.VocabularySrs.next] when they have a review history (reps > 0 and
 * stability > 0).
 */
@Serializable
data class CardSchedule(
    val stabilityDays: Double = 0.0,
    val difficulty: Double = 5.0,
    val dueAt: Long = 0L,
    val reps: Int = 0,
    val lapses: Int = 0,
    val lastReview: Long = 0L,
    val lastRating: Int = 0,
    /** FSRS state: 0 = NEW, 1 = LEARNING, 2 = REVIEW, 3 = RELEARNING. */
    val state: Int = 0,
    /** Current learning/relearning step index; 0 for NEW and REVIEW cards. */
    val step: Int = 0,
    /** Whole days between the last review and the due date (0 for minute-level steps). */
    val scheduledDays: Int = 0,
    /** Days elapsed since the previous review when this schedule was produced (fractional). */
    val elapsedDays: Double = 0.0,
)

/**
 * Familiarity of one word across the axes that can be measured with the current card modes.
 * Values are 0..1; the radar chart shows them as percentages.
 */
@Serializable
data class WordFamiliarity(
    val recall: Float = 0f,
    val spelling: Float = 0f,
    val pronunciation: Float = 0f,
    val reviews: Int = 0,
    val lastSeen: Long = 0L,
)

@Serializable
data class VocabularyState(
    val version: Int = CURRENT_VERSION,
    val cards: Map<String, CardSchedule> = emptyMap(),
    val familiarity: Map<String, WordFamiliarity> = emptyMap(),
    /** Cards that have been shown at least once, so "new" cards are not repeated forever. */
    val introduced: Set<String> = emptySet(),
    /** Reviews per day: ISO date -> count. */
    val days: Map<String, Int> = emptyMap(),
    val totalReviews: Int = 0,
    val correctReviews: Int = 0,
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

/** Result of one card review, used by the UI for feedback and by the store for scheduling. */
data class VocabularyReview(
    val card: VocabularyCard,
    val rating: ReviewRating,
    val answeredWithVoice: Boolean,
    val correct: Boolean,
    val almost: Boolean,
    val exactSpelling: Boolean,
    val responseMs: Long,
)

/**
 * Offline storage for vocabulary schedules and familiarity. Follows the same pattern as
 * [ProgressStore]: a single JSON blob in SharedPreferences and a [StateFlow] for Compose.
 */
class VocabularyProgressStore(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<VocabularyState> = _state.asStateFlow()

    fun scheduleFor(card: VocabularyCard): CardSchedule =
        _state.value.cards[card.id] ?: CardSchedule()

    fun familiarityFor(wordId: String): WordFamiliarity =
        _state.value.familiarity[wordId] ?: WordFamiliarity()

    /** Cards that are due now, soonest first. */
    fun dueCards(cards: List<VocabularyCard>, now: Long = System.currentTimeMillis()): List<VocabularyCard> {
        val schedules = _state.value.cards
        return cards
            .filter { card -> schedules[card.id]?.let { it.reps > 0 && it.dueAt <= now } == true }
            .sortedBy { card -> schedules[card.id]?.dueAt ?: Long.MAX_VALUE }
    }

    /** Cards never shown before, ordered by word frequency rank (most frequent first). */
    fun newCards(cards: List<VocabularyCard>, limit: Int): List<VocabularyCard> {
        if (limit <= 0) return emptyList()
        val introduced = _state.value.introduced
        return cards
            .filter { it.id !in introduced }
            .sortedBy { it.word.rank }
            .take(limit)
    }

    /** Reviews done today. */
    fun reviewedToday(today: LocalDate = LocalDate.now()): Int =
        _state.value.days[today.toString()] ?: 0

    /** Number of words where recall familiarity is at least [threshold]. */
    fun knownWords(threshold: Float = 0.8f): Int =
        _state.value.familiarity.values.count { it.recall >= threshold }

    fun record(
        review: VocabularyReview,
        now: Long = System.currentTimeMillis(),
        today: LocalDate = LocalDate.now(),
    ) {
        synchronized(this) {
            val cards = _state.value.cards
            val familiarity = _state.value.familiarity
            val currentSchedule = cards[review.card.id]
                ?: VocabularySrs.newCard(now).copy(reps = 0, dueAt = 0L)
            val nextSchedule = VocabularySrs.next(currentSchedule, review.rating, now)
            val wordId = review.card.word.id
            val currentFamiliarity = familiarity[wordId] ?: WordFamiliarity()
            val updatedFamiliarity = updateFamiliarity(currentFamiliarity, review, now)
            val dayKey = today.toString()
            val updated = _state.value.copy(
                cards = cards + (review.card.id to nextSchedule),
                familiarity = familiarity + (wordId to updatedFamiliarity),
                introduced = _state.value.introduced + review.card.id,
                days = _state.value.days + (dayKey to (_state.value.days[dayKey] ?: 0) + 1),
                totalReviews = _state.value.totalReviews + 1,
                correctReviews = _state.value.correctReviews + if (review.correct) 1 else 0,
            )
            save(updated)
        }
    }

    fun resetAll() {
        synchronized(this) {
            save(VocabularyState())
        }
    }

    private fun updateFamiliarity(
        current: WordFamiliarity,
        review: VocabularyReview,
        now: Long,
    ): WordFamiliarity {
        var recall = current.recall
        var spelling = current.spelling
        var pronunciation = current.pronunciation
        if (review.answeredWithVoice) {
            if (review.correct) {
                recall = grow(recall, RECALL_STEP)
                pronunciation = grow(pronunciation, PRONUNCIATION_STEP)
            } else {
                recall = shrink(recall, FAIL_STEP)
                pronunciation = shrink(pronunciation, FAIL_STEP)
            }
        } else {
            if (review.correct) {
                recall = grow(recall, RECALL_STEP)
                if (review.exactSpelling && !review.almost) {
                    spelling = grow(spelling, SPELLING_STEP)
                } else if (review.almost) {
                    spelling = shrink(spelling, FAIL_STEP * 0.5f)
                } else {
                    // Right word, accepted inflected form: spelling of the headword is not proven yet.
                    spelling = grow(spelling, SPELLING_STEP * 0.4f)
                }
            } else {
                recall = shrink(recall, FAIL_STEP)
                spelling = shrink(spelling, FAIL_STEP)
            }
        }
        return current.copy(
            recall = recall.coerceIn(0f, 1f),
            spelling = spelling.coerceIn(0f, 1f),
            pronunciation = pronunciation.coerceIn(0f, 1f),
            reviews = current.reviews + 1,
            lastSeen = now,
        )
    }

    private fun grow(current: Float, step: Float): Float = current + (1f - current) * step

    private fun shrink(current: Float, step: Float): Float = current * (1f - step)

    private fun save(newState: VocabularyState) {
        _state.value = newState
        prefs.edit()
            .putString(KEY_STATE, json.encodeToString(VocabularyState.serializer(), newState))
            .apply()
    }

    private fun load(): VocabularyState {
        val raw = prefs.getString(KEY_STATE, null) ?: return VocabularyState()
        return runCatching {
            json.decodeFromString(VocabularyState.serializer(), raw)
        }.getOrElse { VocabularyState() }
    }

    companion object {
        private const val PREFS = "ilta_vocabulary"
        private const val KEY_STATE = "vocabulary_state_v1"
        private const val RECALL_STEP = 0.22f
        private const val SPELLING_STEP = 0.25f
        private const val PRONUNCIATION_STEP = 0.3f
        private const val FAIL_STEP = 0.18f
    }
}
