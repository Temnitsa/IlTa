package com.iltatrainer.app.asr

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechEndpointerTest {

    private val frameMs = 20L

    /** Feeds [levels] as 20 ms frames and returns the frame index where the detector stopped. */
    private fun run(
        endpointer: SpeechEndpointer,
        levels: List<Float>,
    ): Pair<Int, SpeechEndpointer.Result> {
        levels.forEachIndexed { index, level ->
            val result = endpointer.addFrame(level, frameMs)
            if (result.stopReason != null) return index to result
        }
        error("the endpointer never stopped")
    }

    private fun noisy(rms: Float, random: Random): Float =
        (rms + (random.nextDouble() - 0.5) * rms * 1.2).toFloat().coerceAtLeast(0f)

    private fun frames(
        count: Int,
        rms: Float,
        random: Random,
        jitter: Boolean = true,
    ): List<Float> = List(count) { if (jitter) noisy(rms, random) else rms }

    @Test
    fun quietRoomSpeechEndsAboutOneSecondAfterTheLastWord() {
        val random = Random(1)
        val levels = frames(50, 0.002f, random) +
            frames(50, 0.12f, random) +
            frames(150, 0.002f, random)
        val (stoppedAt, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH, result.stopReason)
        assertTrue(result.speechDetected)
        // Speech ends at frame 99; the 900 ms silence window is ~45 frames.
        assertTrue("stopped too early at $stoppedAt", stoppedAt >= 99 + 40)
        assertTrue("stopped too late at $stoppedAt", stoppedAt <= 99 + 50)
        assertFalse("did not stop by itself", stoppedAt >= levels.size)
    }

    /**
     * Regression for 3.8.1: room noise above the old absolute threshold kept the recorder
     * running until the 10 s cap, so the learner waited ten seconds for a one-word answer.
     */
    @Test
    fun roomNoiseDoesNotPreventTheSilenceStop() {
        val random = Random(2)
        val noiseRms = 0.04f // about -28 dBFS, typical air-conditioner / AGC floor
        val levels = frames(50, noiseRms, random) +
            frames(40, 0.20f, random) +
            frames(300, noiseRms, random)
        val (stoppedAt, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH, result.stopReason)
        assertTrue(result.speechDetected)
        // Speech ends at frame 89; expect the stop after the 900 ms silence window.
        assertTrue("stopped too early at $stoppedAt", stoppedAt >= 89 + 40)
        assertTrue("stopped too late at $stoppedAt", stoppedAt <= 89 + 50)
    }

    /**
     * Some phones capture voice at a very low level (aggressive AGC/noise processing), yet the
     * recognizer still hears it. The old absolute 0.006 floor never triggered there, so a valid
     * partial transcript was discarded when the microphone button was released.
     */
    @Test
    fun veryQuietCaptureIsStillDetected() {
        val random = Random(9)
        val levels = frames(50, 0.0012f, random) +
            frames(60, 0.0045f, random) +
            frames(200, 0.0012f, random)
        val (_, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH, result.stopReason)
        assertTrue(result.speechDetected)
    }

    @Test
    fun quietSpeakerInAQuietRoomIsStillDetected() {
        val random = Random(3)
        val levels = frames(50, 0.002f, random) +
            frames(60, 0.025f, random) +
            frames(200, 0.002f, random)
        val (_, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH, result.stopReason)
        assertTrue(result.speechDetected)
    }

    @Test
    fun microphoneThatOnlyDeliversNoiseStopsAtTheNoSpeechTimeout() {
        val random = Random(4)
        val levels = frames(500, 0.004f, random)
        val (stoppedAt, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.NO_SPEECH, result.stopReason)
        assertTrue("gave up too early at $stoppedAt", stoppedAt >= 290)
        assertTrue("gave up too late at $stoppedAt", stoppedAt <= 310)
    }

    @Test
    fun nonStopSpeechIsCappedAtTheMaximumDuration() {
        val random = Random(5)
        val levels = frames(600, 0.2f, random)
        val (stoppedAt, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.MAX_DURATION, result.stopReason)
        assertEquals(10_000L, (stoppedAt + 1) * frameMs)
    }

    @Test
    fun speechThatStartsOnTheVeryFirstFrameIsDetectedAndStopsAfterThePause() {
        val random = Random(8)
        val levels = frames(100, 0.2f, random) + frames(150, 0.002f, random)
        val (stoppedAt, result) = run(SpeechEndpointer(), levels)
        assertEquals(SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH, result.stopReason)
        assertTrue("stopped too early at $stoppedAt", stoppedAt >= 99 + 40)
        assertTrue("stopped too late at $stoppedAt", stoppedAt <= 99 + 50)
    }

    @Test
    fun aSingleClickDoesNotCountAsSpeech() {
        val random = Random(6)
        val levels = frames(50, 0.002f, random) +
            listOf(0.5f) +
            frames(400, 0.002f, random)
        val (_, result) = run(SpeechEndpointer(noSpeechTimeoutMs = 2_000), levels)
        assertEquals(SpeechEndpointer.StopReason.NO_SPEECH, result.stopReason)
        assertFalse(result.speechDetected)
    }

}
