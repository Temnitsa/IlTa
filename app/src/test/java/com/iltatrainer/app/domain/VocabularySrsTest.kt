package com.iltatrainer.app.domain

import com.iltatrainer.app.data.CardSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VocabularySrsTest {

    private val hour = 60L * 60 * 1000
    private val day = VocabularySrs.DAY_MS

    @Test
    fun `rating comes from correctness and response time`() {
        assertEquals(ReviewRating.AGAIN, VocabularySrs.ratingFor(correct = false, responseMs = 1_000))
        assertEquals(ReviewRating.EASY, VocabularySrs.ratingFor(correct = true, responseMs = 1_000))
        assertEquals(ReviewRating.GOOD, VocabularySrs.ratingFor(correct = true, responseMs = 7_000))
        assertEquals(ReviewRating.HARD, VocabularySrs.ratingFor(correct = true, responseMs = 20_000))
    }

    @Test
    fun `first good answer schedules a multi-day review`() {
        val now = 1_000_000L
        val next = VocabularySrs.next(CardSchedule(), ReviewRating.GOOD, now)
        assertTrue(next.stabilityDays >= 2.0)
        assertTrue(next.dueAt >= now + day)
        assertEquals(1, next.reps)
        assertEquals(0, next.lapses)
    }

    @Test
    fun `easy answer schedules further than good and hard`() {
        val now = 0L
        val hard = VocabularySrs.next(CardSchedule(), ReviewRating.HARD, now)
        val good = VocabularySrs.next(CardSchedule(), ReviewRating.GOOD, now)
        val easy = VocabularySrs.next(CardSchedule(), ReviewRating.EASY, now)
        assertTrue(hard.stabilityDays < good.stabilityDays)
        assertTrue(good.stabilityDays < easy.stabilityDays)
    }

    @Test
    fun `mistake shrinks interval and schedules a short retry`() {
        val now = 10 * day
        val grown = CardSchedule(stabilityDays = 20.0, difficulty = 4.0, reps = 3, dueAt = now)
        val next = VocabularySrs.next(grown, ReviewRating.AGAIN, now)
        assertTrue(next.stabilityDays < grown.stabilityDays)
        assertEquals(1, next.lapses)
        assertEquals(4, next.reps)
        assertTrue(next.dueAt in (now + 1)..(now + hour))
    }

    @Test
    fun `repeated good answers keep increasing the interval`() {
        var schedule = CardSchedule()
        var now = 0L
        var previous = 0.0
        repeat(5) {
            schedule = VocabularySrs.next(schedule, ReviewRating.GOOD, now)
            assertTrue(schedule.stabilityDays > previous)
            previous = schedule.stabilityDays
            now = schedule.dueAt
        }
    }

    @Test
    fun `interval is capped at one year`() {
        val schedule = CardSchedule(stabilityDays = 300.0, difficulty = 1.0, reps = 10)
        val next = VocabularySrs.next(schedule, ReviewRating.EASY, now = 0L)
        assertTrue(next.stabilityDays <= 365.0)
    }

    @Test
    fun `new card is scheduled but not marked as reviewed`() {
        val now = 5_000_000L
        val schedule = VocabularySrs.newCard(now)
        assertEquals(0, schedule.reps)
        assertFalse(VocabularySrs.isDue(schedule, now))
        assertTrue(schedule.dueAt > now)
    }
}
