package com.iltatrainer.app.domain

import com.iltatrainer.app.data.CardSchedule
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FSRS-6 scheduler tests.
 *
 * The expected stability/difficulty/interval numbers below were produced with py-fsrs 6.3.4
 * (`Scheduler(enable_fuzzing=False)`) using the same default parameters and steps, so they pin the
 * Kotlin port to the reference implementation.
 */
class VocabularySrsTest {

    private val minute = 60L * 1000
    private val hour = 60 * minute
    private val day = VocabularySrs.DAY_MS

    /** Arbitrary realistic timestamp (2023-11-14), far enough from 0 to subtract whole days. */
    private val t0 = 1_700_000_000_000L

    private fun reviewCard(
        stability: Double = 10.0,
        difficulty: Double = 5.0,
        elapsedDays: Int = 10,
        reps: Int = 5,
        lapses: Int = 0,
        state: Int = VocabularySrs.STATE_REVIEW,
        step: Int = 0,
    ): CardSchedule = CardSchedule(
        stabilityDays = stability,
        difficulty = difficulty,
        dueAt = t0,
        reps = reps,
        lapses = lapses,
        lastReview = t0 - elapsedDays * day,
        lastRating = ReviewRating.GOOD.ordinal,
        state = state,
        step = step,
        scheduledDays = elapsedDays.coerceAtLeast(0),
        elapsedDays = elapsedDays.toDouble(),
    )

    // --- rating mapping -----------------------------------------------------------------

    @Test
    fun `rating comes from correctness and response time`() {
        assertEquals(ReviewRating.AGAIN, VocabularySrs.ratingFor(correct = false, responseMs = 1_000))
        assertEquals(ReviewRating.AGAIN, VocabularySrs.ratingFor(correct = false, responseMs = 20_000))
        assertEquals(ReviewRating.EASY, VocabularySrs.ratingFor(correct = true, responseMs = 1))
        assertEquals(ReviewRating.EASY, VocabularySrs.ratingFor(correct = true, responseMs = 3_500))
        assertEquals(ReviewRating.GOOD, VocabularySrs.ratingFor(correct = true, responseMs = 3_501))
        assertEquals(ReviewRating.GOOD, VocabularySrs.ratingFor(correct = true, responseMs = 7_000))
        assertEquals(ReviewRating.GOOD, VocabularySrs.ratingFor(correct = true, responseMs = 12_000))
        assertEquals(ReviewRating.HARD, VocabularySrs.ratingFor(correct = true, responseMs = 12_001))
    }

    // --- new card -----------------------------------------------------------------------

    @Test
    fun `new card is scheduled but not marked as reviewed`() {
        val schedule = VocabularySrs.newCard(t0)
        assertEquals(0, schedule.reps)
        assertEquals(VocabularySrs.STATE_NEW, schedule.state)
        assertFalse(VocabularySrs.isDue(schedule, t0))
        assertTrue(schedule.dueAt > t0)
    }

    // --- first review transitions -------------------------------------------------------

    @Test
    fun `first again stays in learning with a one minute step`() {
        val next = VocabularySrs.next(CardSchedule(), ReviewRating.AGAIN, t0)
        assertEquals(VocabularySrs.STATE_LEARNING, next.state)
        assertEquals(0, next.step)
        assertEquals(0.212, next.stabilityDays, 1e-12)
        assertEquals(6.4133, next.difficulty, 1e-12)
        assertEquals(t0 + minute, next.dueAt)
        assertEquals(0, next.scheduledDays)
        assertEquals(1, next.reps)
        assertEquals(0, next.lapses)
        assertEquals(t0, next.lastReview)
        assertEquals(ReviewRating.AGAIN.ordinal, next.lastRating)
    }

    @Test
    fun `first hard uses the average of the two learning steps`() {
        val next = VocabularySrs.next(CardSchedule(), ReviewRating.HARD, t0)
        assertEquals(VocabularySrs.STATE_LEARNING, next.state)
        assertEquals(0, next.step)
        assertEquals(1.2931, next.stabilityDays, 1e-12)
        assertEquals(5.112170705601056, next.difficulty, 1e-9)
        // py-fsrs: step 0 with two steps -> (1 min + 10 min) / 2.
        assertEquals(t0 + 330_000L, next.dueAt)
        assertEquals(0, next.scheduledDays)
    }

    @Test
    fun `first good moves to the second learning step`() {
        val next = VocabularySrs.next(CardSchedule(), ReviewRating.GOOD, t0)
        assertEquals(VocabularySrs.STATE_LEARNING, next.state)
        assertEquals(1, next.step)
        assertEquals(2.3065, next.stabilityDays, 1e-12)
        assertEquals(2.118103970459016, next.difficulty, 1e-9)
        assertEquals(t0 + 10 * minute, next.dueAt)
        assertEquals(0, next.scheduledDays)
        assertEquals(1, next.reps)
        assertEquals(0, next.lapses)
    }

    @Test
    fun `first easy graduates straight to review with a day interval`() {
        val next = VocabularySrs.next(CardSchedule(), ReviewRating.EASY, t0)
        assertEquals(VocabularySrs.STATE_REVIEW, next.state)
        assertEquals(0, next.step)
        assertEquals(8.2956, next.stabilityDays, 1e-12)
        assertEquals(1.0, next.difficulty, 0.0)
        assertEquals(8, next.scheduledDays)
        assertEquals(t0 + 8 * day, next.dueAt)
        assertTrue(VocabularySrs.isDue(next, next.dueAt))
        assertFalse(VocabularySrs.isDue(next, next.dueAt - 1))
    }

    @Test
    fun `good twice graduates to review with a two day interval`() {
        val first = VocabularySrs.next(CardSchedule(), ReviewRating.GOOD, t0)
        val second = VocabularySrs.next(first, ReviewRating.GOOD, first.dueAt)
        assertEquals(VocabularySrs.STATE_REVIEW, second.state)
        assertEquals(0, second.step)
        assertEquals(2, second.scheduledDays)
        // Same-day review: the short-term formula keeps stability at S0(Good).
        assertEquals(2.3065, second.stabilityDays, 1e-12)
        assertEquals(2.111214235785395, second.difficulty, 1e-9)
        assertEquals(first.dueAt + 2 * day, second.dueAt)
        assertEquals(2, second.reps)
        assertEquals(0, second.lapses)
        assertEquals(10.0 / (24 * 60), second.elapsedDays, 1e-12)
    }

    // --- review state -------------------------------------------------------------------

    @Test
    fun `review intervals grow with repeated good`() {
        var schedule = reviewCard(stability = 10.0, difficulty = 5.0, elapsedDays = 10)
        val intervals = mutableListOf<Int>()
        repeat(5) {
            schedule = VocabularySrs.next(schedule, ReviewRating.GOOD, schedule.dueAt)
            assertEquals(VocabularySrs.STATE_REVIEW, schedule.state)
            intervals += schedule.scheduledDays
        }
        assertEquals(listOf(32, 90, 228, 528, 1132), intervals)
        assertEquals(1132.4387453975894, schedule.stabilityDays, 1e-9)
        assertEquals(4.9512394651237654, schedule.difficulty, 1e-9)
    }

    @Test
    fun `again reduces stability and drops to relearning for ten minutes`() {
        val card = reviewCard(stability = 20.0, difficulty = 5.0, elapsedDays = 20, lapses = 0)
        val next = VocabularySrs.next(card, ReviewRating.AGAIN, card.dueAt)
        assertEquals(VocabularySrs.STATE_RELEARNING, next.state)
        assertEquals(0, next.step)
        assertEquals(1.94358119035745, next.stabilityDays, 1e-9)
        assertTrue(next.stabilityDays < card.stabilityDays)
        assertEquals(8.341762369296838, next.difficulty, 1e-9)
        assertEquals(card.dueAt + 10 * minute, next.dueAt)
        assertEquals(0, next.scheduledDays)
        assertEquals(6, next.reps)
        assertEquals(1, next.lapses)
    }

    @Test
    fun `hard gives a smaller interval than good and easy a larger one`() {
        val hard = VocabularySrs.next(reviewCard(), ReviewRating.HARD, t0)
        val good = VocabularySrs.next(reviewCard(), ReviewRating.GOOD, t0)
        val easy = VocabularySrs.next(reviewCard(), ReviewRating.EASY, t0)
        assertEquals(23, hard.scheduledDays)
        assertEquals(32, good.scheduledDays)
        assertEquals(51, easy.scheduledDays)
        assertTrue(hard.scheduledDays < good.scheduledDays)
        assertTrue(good.scheduledDays < easy.scheduledDays)
        assertTrue(hard.stabilityDays < good.stabilityDays)
        assertTrue(good.stabilityDays < easy.stabilityDays)
    }

    @Test
    fun `relearning again and hard keep short steps, good graduates`() {
        val relearning = CardSchedule(
            stabilityDays = 1.94358119035745,
            difficulty = 8.341762369296838,
            dueAt = t0,
            reps = 6,
            lastReview = t0 - 10 * minute,
            state = VocabularySrs.STATE_RELEARNING,
            step = 0,
        )
        val again = VocabularySrs.next(relearning, ReviewRating.AGAIN, t0)
        assertEquals(VocabularySrs.STATE_RELEARNING, again.state)
        assertEquals(0, again.step)
        assertEquals(t0 + 10 * minute, again.dueAt)

        val hard = VocabularySrs.next(relearning, ReviewRating.HARD, t0)
        assertEquals(VocabularySrs.STATE_RELEARNING, hard.state)
        assertEquals(t0 + 15 * minute, hard.dueAt)

        val good = VocabularySrs.next(relearning, ReviewRating.GOOD, t0)
        assertEquals(VocabularySrs.STATE_REVIEW, good.state)
        assertEquals(2, good.scheduledDays)
        assertEquals(t0 + 2 * day, good.dueAt)
    }

    // --- retrievability -----------------------------------------------------------------

    @Test
    fun `retrievability decreases with elapsed time and stays in zero one`() {
        assertEquals(1.0, VocabularySrs.retrievability(10.0, 0.0), 1e-12)
        val elapsed = listOf(0.0, 1.0, 5.0, 10.0, 20.0, 100.0)
        val values = elapsed.map { VocabularySrs.retrievability(10.0, it) }
        assertEquals(0.9856824087775146, values[1], 1e-9)
        assertEquals(0.9403442888929227, values[2], 1e-9)
        assertEquals(0.9, values[3], 1e-9)
        assertEquals(0.8458846451494336, values[4], 1e-9)
        assertEquals(0.6928266345726217, values[5], 1e-9)
        for (index in 1 until values.size) {
            assertTrue(values[index] < values[index - 1])
        }
        values.forEach { assertTrue("retrievability $it", it > 0.0 && it <= 1.0) }

        val card = reviewCard(stability = 10.0, elapsedDays = 10)
        assertEquals(0.9, VocabularySrs.retrievability(card, t0), 1e-9)
        // Even after a huge gap retrievability stays positive (never NaN/negative).
        val tiny = VocabularySrs.retrievability(0.212, 1_000_000.0)
        assertTrue(tiny > 0.0 && tiny <= 1.0)
    }

    // --- interval / difficulty bounds ---------------------------------------------------

    @Test
    fun `maximum interval is capped at 36500 days`() {
        var schedule = reviewCard(stability = 1e9, difficulty = 5.0, elapsedDays = 10)
        repeat(4) {
            schedule = VocabularySrs.next(schedule, ReviewRating.EASY, schedule.dueAt)
            assertEquals(36500, schedule.scheduledDays)
            assertEquals(schedule.lastReview + 36500L * day, schedule.dueAt)
            assertTrue(schedule.scheduledDays <= 36500)
        }
    }

    @Test
    fun `difficulty is clamped between one and ten`() {
        assertEquals(1.0, VocabularySrs.next(CardSchedule(), ReviewRating.EASY, t0).difficulty, 0.0)

        var easy: CardSchedule = reviewCard(stability = 10.0, difficulty = 1.0, elapsedDays = 10)
        repeat(3) {
            easy = VocabularySrs.next(easy, ReviewRating.EASY, easy.dueAt)
            assertEquals(1.0, easy.difficulty, 0.0)
        }

        var again: CardSchedule = reviewCard(stability = 10.0, difficulty = 10.0, elapsedDays = 10)
        repeat(3) {
            again = VocabularySrs.next(again, ReviewRating.AGAIN, again.dueAt)
            assertTrue(again.difficulty in 1.0..10.0)
        }
    }

    // --- elapsed days -------------------------------------------------------------------

    @Test
    fun `elapsed days select the short term or long term stability formula`() {
        val sameDay = VocabularySrs.next(reviewCard(elapsedDays = 0), ReviewRating.GOOD, t0)
        assertEquals(VocabularySrs.STATE_REVIEW, sameDay.state)
        assertEquals(10.0, sameDay.stabilityDays, 1e-12)
        assertEquals(10, sameDay.scheduledDays)
        assertEquals(0.0, sameDay.elapsedDays, 0.0)

        val afterOneDay = VocabularySrs.next(reviewCard(elapsedDays = 1), ReviewRating.GOOD, t0)
        assertEquals(13.047176010567354, afterOneDay.stabilityDays, 1e-9)

        val afterTenDays = VocabularySrs.next(reviewCard(elapsedDays = 10), ReviewRating.GOOD, t0)
        assertEquals(32.02672948198672, afterTenDays.stabilityDays, 1e-9)
        assertEquals(32, afterTenDays.scheduledDays)
        assertEquals(10.0, afterTenDays.elapsedDays, 0.0)
        assertTrue(afterOneDay.stabilityDays > sameDay.stabilityDays)
        assertTrue(afterTenDays.stabilityDays > afterOneDay.stabilityDays)
    }

    @Test
    fun `learning card reviewed after a day uses the long term formula`() {
        val learning = CardSchedule(
            stabilityDays = 2.3065,
            difficulty = 2.118103970459016,
            dueAt = t0 + 10 * minute,
            reps = 1,
            lastReview = t0 - 3 * day,
            state = VocabularySrs.STATE_LEARNING,
            step = 0,
        )
        val afterGap = VocabularySrs.next(learning, ReviewRating.GOOD, learning.dueAt)
        assertEquals(13.826903694354568, afterGap.stabilityDays, 1e-9)
        assertEquals(2.111214235785395, afterGap.difficulty, 1e-9)
        assertEquals(VocabularySrs.STATE_LEARNING, afterGap.state)
        assertEquals(1, afterGap.step)

        val sameDay = VocabularySrs.next(learning.copy(lastReview = learning.dueAt - 10 * minute), ReviewRating.GOOD, learning.dueAt)
        assertEquals(2.3065, sameDay.stabilityDays, 1e-12)
        assertTrue(afterGap.stabilityDays > sameDay.stabilityDays)
    }

    // --- robustness and migration -------------------------------------------------------

    @Test
    fun `no NaN or negative values across states ratings and times`() {
        val bases = listOf(
            CardSchedule(),
            CardSchedule(
                stabilityDays = 0.212, difficulty = 6.4133, reps = 1, lastReview = t0 - day,
                state = VocabularySrs.STATE_LEARNING, step = 0,
            ),
            CardSchedule(
                stabilityDays = 2.3065, difficulty = 2.118103970459016, reps = 2,
                lastReview = t0 - 10 * minute, state = VocabularySrs.STATE_LEARNING, step = 1,
            ),
            reviewCard(stability = 5.0, difficulty = 5.0, elapsedDays = 5),
            reviewCard(stability = 1.9, difficulty = 8.0, elapsedDays = 2, state = VocabularySrs.STATE_RELEARNING),
            reviewCard(stability = 1e6, difficulty = 1.0, elapsedDays = 3650),
            reviewCard(stability = 0.001, difficulty = 10.0, elapsedDays = 10_000),
            // Clock skew: last review is in the future.
            reviewCard(stability = 2.0, difficulty = 4.0, elapsedDays = -1),
        )
        val offsets = listOf(-2 * day, 0L, minute, day, 365 * day)
        for (base in bases) {
            for (rating in ReviewRating.values()) {
                for (offset in offsets) {
                    val now = t0 + offset
                    val out = VocabularySrs.next(base, rating, now)
                    assertTrue("stability ${out.stabilityDays}", out.stabilityDays.isFinite() && out.stabilityDays > 0.0)
                    assertTrue("difficulty ${out.difficulty}", out.difficulty.isFinite() && out.difficulty in 1.0..10.0)
                    assertTrue("due ${out.dueAt}", out.dueAt > now)
                    assertTrue("scheduled ${out.scheduledDays}", out.scheduledDays in 0..36500)
                    assertTrue("state ${out.state}", out.state in 0..3)
                    assertTrue("step ${out.step}", out.step >= 0)
                    assertTrue("elapsed ${out.elapsedDays}", out.elapsedDays.isFinite() && out.elapsedDays >= 0.0)
                    assertEquals(base.reps + 1, out.reps)
                }
            }
        }
    }

    @Test
    fun `legacy cards with history migrate to review instead of being reinitialised`() {
        val legacy = CardSchedule(
            stabilityDays = 10.0,
            difficulty = 5.0,
            dueAt = t0,
            reps = 3,
            lapses = 1,
            lastReview = t0 - 10 * day,
            lastRating = ReviewRating.GOOD.ordinal,
            // state/step/scheduledDays/elapsedDays are absent in old saves -> defaults (0).
        )
        assertEquals(VocabularySrs.STATE_NEW, legacy.state)
        val next = VocabularySrs.next(legacy, ReviewRating.GOOD, t0)
        assertEquals(VocabularySrs.STATE_REVIEW, next.state)
        assertEquals(32, next.scheduledDays)
        assertEquals(32.02672948198672, next.stabilityDays, 1e-9)
        assertEquals(4, next.reps)
        assertEquals(1, next.lapses)
    }

    @Test
    fun `old json keeps loading with default fsrs fields`() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<CardSchedule>(
            """{"stabilityDays":10.0,"difficulty":4.0,"dueAt":123,"reps":2,"lapses":0,"lastReview":100,"lastRating":2}""",
        )
        assertEquals(10.0, decoded.stabilityDays, 0.0)
        assertEquals(4.0, decoded.difficulty, 0.0)
        assertEquals(123L, decoded.dueAt)
        assertEquals(2, decoded.reps)
        assertEquals(VocabularySrs.STATE_NEW, decoded.state)
        assertEquals(0, decoded.step)
        assertEquals(0, decoded.scheduledDays)
        assertEquals(0.0, decoded.elapsedDays, 0.0)
    }
}
