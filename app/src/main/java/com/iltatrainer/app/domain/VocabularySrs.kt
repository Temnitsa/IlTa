package com.iltatrainer.app.domain

import com.iltatrainer.app.data.CardSchedule
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round

/** How well a card was recalled. The ordinal order is the FSRS rating order (1..4). */
enum class ReviewRating {
    AGAIN,
    HARD,
    GOOD,
    EASY,
}

/**
 * Full FSRS-6 scheduler for vocabulary cards, ported from py-fsrs `fsrs/scheduler.py`.
 *
 * The implementation uses the default FSRS-6 parameters, desired retention 0.9, learning steps
 * [1 min, 10 min], relearning steps [10 min], maximum interval 36500 days and no fuzzing, so
 * scheduling is deterministic and testable.
 *
 * [CardSchedule.stabilityDays] stores the FSRS memory stability in days (not the next interval
 * directly) and [CardSchedule.difficulty] stores the FSRS difficulty (1..10). The interval and the
 * due date are derived from them with [next].
 *
 * Card states are persisted in [CardSchedule.state]: [STATE_NEW], [STATE_LEARNING],
 * [STATE_REVIEW] and [STATE_RELEARNING]. Cards saved by the old (pre-FSRS-6) scheduler have no
 * state field and therefore load as [STATE_NEW]; [next] migrates them on first use: a card with
 * reps > 0 and stability > 0 is treated as a [STATE_REVIEW] card instead of a new one, so old
 * progress keeps its stability/difficulty instead of being reset to the initial values.
 */
object VocabularySrs {

    const val DAY_MS = 24L * 60 * 60 * 1000

    /** Card has never been reviewed (also the value used by legacy saved states). */
    const val STATE_NEW = 0

    /** Card is in the learning phase (minute-level steps). */
    const val STATE_LEARNING = 1

    /** Card is scheduled by day-level FSRS intervals. */
    const val STATE_REVIEW = 2

    /** Previously learned card failed and is relearning (minute-level step). */
    const val STATE_RELEARNING = 3

    /** Brand new card: due in an hour so it does not flood the current session. */
    fun newCard(now: Long = System.currentTimeMillis()): CardSchedule = CardSchedule(
        stabilityDays = 0.0,
        difficulty = 5.0,
        dueAt = now + NEW_CARD_DELAY_MS,
        state = STATE_NEW,
        step = 0,
    )

    /** Rating derived from the answer: mistakes -> Again, slow correct -> Hard, fast -> Easy. */
    fun ratingFor(correct: Boolean, responseMs: Long): ReviewRating = when {
        !correct -> ReviewRating.AGAIN
        responseMs in 1..FAST_RESPONSE_MS -> ReviewRating.EASY
        responseMs > SLOW_RESPONSE_MS -> ReviewRating.HARD
        else -> ReviewRating.GOOD
    }

    /**
     * Probability (0..1] that the card is still recalled at [now]. Matches py-fsrs
     * `get_card_retrievability`: elapsed time is measured in whole days (Python ``timedelta.days``).
     */
    fun retrievability(state: CardSchedule, now: Long): Double {
        if (!state.stabilityDays.isFinite() || state.stabilityDays <= 0.0) return 0.0
        val elapsedDays = floor(elapsedMs(state, now).toDouble() / DAY_MS)
        return retrievability(state.stabilityDays, elapsedDays)
    }

    /** FSRS retrievability R = (1 + FACTOR * elapsedDays / S) ^ DECAY. */
    fun retrievability(stabilityDays: Double, elapsedDays: Double): Double {
        if (!stabilityDays.isFinite() || stabilityDays <= 0.0) return 0.0
        val days = if (elapsedDays.isFinite()) elapsedDays.coerceAtLeast(0.0) else 0.0
        val retrievability = (1.0 + FACTOR * days / stabilityDays).pow(DECAY)
        return if (!retrievability.isFinite() || retrievability <= 0.0) {
            0.0
        } else {
            retrievability.coerceAtMost(1.0)
        }
    }

    /**
     * Applies one review of [rating] at [now] and returns the updated card: new stability,
     * difficulty, state, learning step and due date.
     */
    fun next(state: CardSchedule, rating: ReviewRating, now: Long): CardSchedule {
        val elapsedMs = elapsedMs(state, now)
        val elapsedDays = elapsedMs.toDouble() / DAY_MS
        val wholeElapsedDays = floor(elapsedDays)
        // py-fsrs compares whole days: < 1 day means the same-day/short-term branch.
        val sameDay = elapsedMs < DAY_MS

        var stability = state.stabilityDays
        var difficulty = state.difficulty
        if (!stability.isFinite() || stability < 0.0) stability = 0.0
        if (!difficulty.isFinite()) difficulty = 5.0

        val previousState = effectiveState(state)
        var nextState = previousState
        var nextStep = state.step.coerceAtLeast(0)
        var scheduledDays = 0
        var lapse = false
        val intervalMs: Long

        when (previousState) {
            STATE_NEW, STATE_LEARNING -> {
                // A first review leaves the card in LEARNING unless a transition below graduates it.
                nextState = STATE_LEARNING
                if (previousState == STATE_NEW || stability <= 0.0) {
                    stability = initialStability(rating)
                    difficulty = initialDifficulty(rating, clamp = true)
                } else if (sameDay) {
                    stability = shortTermStability(stability, rating)
                    difficulty = nextDifficulty(difficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = difficulty,
                        stability = stability,
                        retrievability = retrievability(stability, wholeElapsedDays),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(difficulty, rating)
                }
                val step = nextStep.coerceIn(0, LEARNING_STEPS_MS.lastIndex)
                if (nextStep >= LEARNING_STEPS_MS.size && rating != ReviewRating.AGAIN) {
                    // Card was scheduled with more learning steps than this scheduler has.
                    nextState = STATE_REVIEW
                    nextStep = 0
                    scheduledDays = nextIntervalDays(stability)
                    intervalMs = scheduledDays * DAY_MS
                } else {
                    when (rating) {
                        ReviewRating.AGAIN -> {
                            nextStep = 0
                            intervalMs = LEARNING_STEPS_MS[0]
                        }
                        ReviewRating.HARD -> {
                            nextStep = step
                            intervalMs = hardStepInterval(LEARNING_STEPS_MS, step)
                        }
                        ReviewRating.GOOD -> {
                            if (step + 1 == LEARNING_STEPS_MS.size) {
                                nextState = STATE_REVIEW
                                nextStep = 0
                                scheduledDays = nextIntervalDays(stability)
                                intervalMs = scheduledDays * DAY_MS
                            } else {
                                nextStep = step + 1
                                intervalMs = LEARNING_STEPS_MS[nextStep]
                            }
                        }
                        ReviewRating.EASY -> {
                            nextState = STATE_REVIEW
                            nextStep = 0
                            scheduledDays = nextIntervalDays(stability)
                            intervalMs = scheduledDays * DAY_MS
                        }
                    }
                }
            }

            STATE_REVIEW -> {
                if (stability <= 0.0) {
                    // Corrupt/legacy card without usable stability: re-initialise instead of NaN.
                    stability = initialStability(rating)
                    difficulty = initialDifficulty(rating, clamp = true)
                } else if (sameDay) {
                    stability = shortTermStability(stability, rating)
                    difficulty = nextDifficulty(difficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = difficulty,
                        stability = stability,
                        retrievability = retrievability(stability, wholeElapsedDays),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(difficulty, rating)
                }
                if (rating == ReviewRating.AGAIN) {
                    lapse = true
                    nextState = STATE_RELEARNING
                    nextStep = 0
                    intervalMs = RELEARNING_STEPS_MS[0]
                } else {
                    scheduledDays = nextIntervalDays(stability)
                    intervalMs = scheduledDays * DAY_MS
                }
            }

            STATE_RELEARNING -> {
                if (stability <= 0.0) {
                    stability = initialStability(rating)
                    difficulty = initialDifficulty(rating, clamp = true)
                } else if (sameDay) {
                    stability = shortTermStability(stability, rating)
                    difficulty = nextDifficulty(difficulty, rating)
                } else {
                    stability = nextStability(
                        difficulty = difficulty,
                        stability = stability,
                        retrievability = retrievability(stability, wholeElapsedDays),
                        rating = rating,
                    )
                    difficulty = nextDifficulty(difficulty, rating)
                }
                val step = nextStep.coerceIn(0, RELEARNING_STEPS_MS.lastIndex)
                if (nextStep >= RELEARNING_STEPS_MS.size && rating != ReviewRating.AGAIN) {
                    nextState = STATE_REVIEW
                    nextStep = 0
                    scheduledDays = nextIntervalDays(stability)
                    intervalMs = scheduledDays * DAY_MS
                } else {
                    when (rating) {
                        ReviewRating.AGAIN -> {
                            nextStep = 0
                            intervalMs = RELEARNING_STEPS_MS[0]
                        }
                        ReviewRating.HARD -> {
                            nextStep = step
                            intervalMs = hardStepInterval(RELEARNING_STEPS_MS, step)
                        }
                        ReviewRating.GOOD -> {
                            if (step + 1 == RELEARNING_STEPS_MS.size) {
                                nextState = STATE_REVIEW
                                nextStep = 0
                                scheduledDays = nextIntervalDays(stability)
                                intervalMs = scheduledDays * DAY_MS
                            } else {
                                nextStep = step + 1
                                intervalMs = RELEARNING_STEPS_MS[nextStep]
                            }
                        }
                        ReviewRating.EASY -> {
                            nextState = STATE_REVIEW
                            nextStep = 0
                            scheduledDays = nextIntervalDays(stability)
                            intervalMs = scheduledDays * DAY_MS
                        }
                    }
                }
            }

            else -> {
                // Unreachable: effectiveState only returns the four states above.
                nextState = STATE_NEW
                intervalMs = NEW_CARD_DELAY_MS
            }
        }

        return state.copy(
            stabilityDays = stability,
            difficulty = difficulty,
            dueAt = now + intervalMs,
            reps = state.reps + 1,
            lapses = state.lapses + if (lapse) 1 else 0,
            lastReview = now,
            lastRating = rating.ordinal,
            state = nextState,
            step = nextStep,
            scheduledDays = scheduledDays,
            elapsedDays = elapsedDays,
        )
    }

    fun isDue(state: CardSchedule, now: Long): Boolean = state.reps > 0 && state.dueAt <= now

    // --- FSRS-6 internals ---------------------------------------------------------------

    /**
     * Effective state, including migration of cards saved before FSRS-6 existed: those cards have
     * state 0 (NEW), but a card with history (reps > 0, stability > 0) is really a REVIEW card.
     */
    private fun effectiveState(state: CardSchedule): Int = when (state.state) {
        STATE_LEARNING, STATE_REVIEW, STATE_RELEARNING -> state.state
        else -> if (state.reps > 0 && state.stabilityDays > 0.0) STATE_REVIEW else STATE_NEW
    }

    private fun elapsedMs(state: CardSchedule, now: Long): Long =
        if (state.lastReview != 0L) (now - state.lastReview).coerceAtLeast(0L) else 0L

    private fun initialStability(rating: ReviewRating): Double =
        clampStability(W[rating.ordinal])

    private fun initialDifficulty(rating: ReviewRating, clamp: Boolean): Double {
        val difficulty = W[4] - exp(W[5] * rating.ordinal) + 1.0
        return if (clamp) clampDifficulty(difficulty) else difficulty
    }

    private fun nextDifficulty(difficulty: Double, rating: ReviewRating): Double {
        val arg1 = initialDifficulty(ReviewRating.EASY, clamp = false)
        val delta = -(W[6] * (rating.ordinal - 2))
        val linearDamping = (10.0 - difficulty) * delta / 9.0
        val arg2 = difficulty + linearDamping
        return clampDifficulty(W[7] * arg1 + (1.0 - W[7]) * arg2)
    }

    private fun nextStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: ReviewRating,
    ): Double = clampStability(
        when (rating) {
            ReviewRating.AGAIN -> forgetStability(difficulty, stability, retrievability)
            ReviewRating.HARD,
            ReviewRating.GOOD,
            ReviewRating.EASY,
            -> recallStability(difficulty, stability, retrievability, rating)
        },
    )

    private fun forgetStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
    ): Double {
        val longTerm = W[11] *
            difficulty.pow(-W[12]) *
            ((stability + 1.0).pow(W[13]) - 1.0) *
            exp((1.0 - retrievability) * W[14])
        val shortTerm = stability / exp(W[17] * W[18])
        return minOf(longTerm, shortTerm)
    }

    private fun recallStability(
        difficulty: Double,
        stability: Double,
        retrievability: Double,
        rating: ReviewRating,
    ): Double {
        val hardPenalty = if (rating == ReviewRating.HARD) W[15] else 1.0
        val easyBonus = if (rating == ReviewRating.EASY) W[16] else 1.0
        return stability * (
            1.0 +
                exp(W[8]) *
                (11.0 - difficulty) *
                stability.pow(-W[9]) *
                (exp((1.0 - retrievability) * W[10]) - 1.0) *
                hardPenalty *
                easyBonus
            )
    }

    private fun shortTermStability(stability: Double, rating: ReviewRating): Double {
        var increase = exp(W[17] * (rating.ordinal - 2 + W[18])) * stability.pow(-W[19])
        // py-fsrs never lets a correct answer shrink stability in the short-term formula.
        if (rating != ReviewRating.AGAIN) increase = increase.coerceAtLeast(1.0)
        return clampStability(stability * increase)
    }

    /** next interval in whole days: round((S / FACTOR) * (0.9^(1/DECAY) - 1)), clamped 1..36500. */
    private fun nextIntervalDays(stability: Double): Int {
        val interval = (stability / FACTOR) * (DESIRED_RETENTION.pow(1.0 / DECAY) - 1.0)
        return round(interval).toInt().coerceIn(1, MAXIMUM_INTERVAL_DAYS)
    }

    /** py-fsrs' Hard handling inside learning/relearning steps. */
    private fun hardStepInterval(steps: LongArray, step: Int): Long = when {
        step == 0 && steps.size == 1 -> (steps[0] * 1.5).toLong()
        step == 0 && steps.size >= 2 -> ((steps[0] + steps[1]) / 2.0).toLong()
        else -> steps[step]
    }

    private fun clampStability(stability: Double): Double = when {
        stability.isNaN() -> STABILITY_MIN
        stability < STABILITY_MIN -> STABILITY_MIN
        else -> stability
    }

    private fun clampDifficulty(difficulty: Double): Double = when {
        difficulty.isNaN() -> 5.0
        difficulty < MIN_DIFFICULTY -> MIN_DIFFICULTY
        difficulty > MAX_DIFFICULTY -> MAX_DIFFICULTY
        else -> difficulty
    }

    /** FSRS-6 default parameters (py-fsrs `DEFAULT_PARAMETERS`). */
    private val W = doubleArrayOf(
        0.212, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.001, 1.8722, 0.1666,
        0.796, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014, 1.8729, 0.5425, 0.0912, 0.0658,
        0.1542,
    )

    private val DECAY = -W[20]
    private val FACTOR = 0.9.pow(1.0 / DECAY) - 1.0

    private const val DESIRED_RETENTION = 0.9
    private const val MAXIMUM_INTERVAL_DAYS = 36500
    private const val MIN_DIFFICULTY = 1.0
    private const val MAX_DIFFICULTY = 10.0
    private const val STABILITY_MIN = 0.001

    private val LEARNING_STEPS_MS = longArrayOf(60_000L, 600_000L)
    private val RELEARNING_STEPS_MS = longArrayOf(600_000L)

    private const val NEW_CARD_DELAY_MS = 60L * 60 * 1000
    private const val FAST_RESPONSE_MS = 3_500L
    private const val SLOW_RESPONSE_MS = 12_000L
}
