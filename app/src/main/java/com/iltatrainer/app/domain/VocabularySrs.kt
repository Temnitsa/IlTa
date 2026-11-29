package com.iltatrainer.app.domain

import com.iltatrainer.app.data.CardSchedule

/**
 * Simplified FSRS-style scheduler for vocabulary cards.
 *
 * Each card keeps a stability (how many days the memory is expected to last) and a difficulty
 * (1..10). A review rating moves stability up and schedules the next repetition; a failed recall
 * ("Again") shrinks stability and schedules a short re-check in ~10 minutes. The numbers are
 * inspired by FSRS but deliberately simplified so they are easy to test and tune later.
 */
enum class ReviewRating {
    AGAIN,
    HARD,
    GOOD,
    EASY,
}

object VocabularySrs {

    /** Brand new card: due in an hour so it does not flood the current session. */
    fun newCard(now: Long = System.currentTimeMillis()): CardSchedule = CardSchedule(
        stabilityDays = 0.0,
        difficulty = 5.0,
        dueAt = now + 60 * 60 * 1000L,
    )

    /** Rating derived from the answer: mistakes -> Again, slow correct -> Hard, fast -> Easy. */
    fun ratingFor(correct: Boolean, responseMs: Long): ReviewRating = when {
        !correct -> ReviewRating.AGAIN
        responseMs in 1..FAST_RESPONSE_MS -> ReviewRating.EASY
        responseMs > SLOW_RESPONSE_MS -> ReviewRating.HARD
        else -> ReviewRating.GOOD
    }

    fun next(state: CardSchedule, rating: ReviewRating, now: Long): CardSchedule {
        val previousInterval = state.stabilityDays.coerceAtLeast(0.0)
        val difficulty = adjustedDifficulty(state.difficulty, rating)
        val intervalDays = when (rating) {
            ReviewRating.AGAIN -> (previousInterval * 0.25).coerceIn(0.4, MAX_INTERVAL_DAYS)
            ReviewRating.HARD -> grow(previousInterval, difficulty, 1.15, floor = 0.8)
            ReviewRating.GOOD -> grow(previousInterval, difficulty, 1.0, floor = 2.0)
            ReviewRating.EASY -> grow(previousInterval, difficulty, 1.3, floor = 4.0)
        }
        val stability = intervalDays.coerceIn(MIN_STABILITY_DAYS, MAX_INTERVAL_DAYS)
        val dueAt = if (rating == ReviewRating.AGAIN) {
            now + AGAIN_DELAY_MS
        } else {
            now + (stability * DAY_MS).toLong()
        }
        return state.copy(
            stabilityDays = stability,
            difficulty = difficulty,
            dueAt = dueAt,
            reps = state.reps + 1,
            lapses = state.lapses + if (rating == ReviewRating.AGAIN) 1 else 0,
            lastReview = now,
            lastRating = rating.ordinal,
        )
    }

    fun isDue(state: CardSchedule, now: Long): Boolean = state.reps > 0 && state.dueAt <= now

    private fun grow(previous: Double, difficulty: Double, bonus: Double, floor: Double): Double {
        if (previous <= 0.0) return floor
        val ease = (2.6 - (difficulty - 5.0) * 0.18).coerceIn(1.3, 3.4)
        return (previous * ease * bonus).coerceIn(floor, MAX_INTERVAL_DAYS)
    }

    private fun adjustedDifficulty(difficulty: Double, rating: ReviewRating): Double {
        val delta = when (rating) {
            ReviewRating.AGAIN -> 0.8
            ReviewRating.HARD -> 0.15
            ReviewRating.GOOD -> -0.1
            ReviewRating.EASY -> -0.35
        }
        return (difficulty + delta).coerceIn(1.0, 10.0)
    }

    const val DAY_MS = 24L * 60 * 60 * 1000
    private const val AGAIN_DELAY_MS = 10L * 60 * 1000
    private const val MIN_STABILITY_DAYS = 0.4
    private const val MAX_INTERVAL_DAYS = 365.0
    private const val FAST_RESPONSE_MS = 3_500L
    private const val SLOW_RESPONSE_MS = 12_000L
}
