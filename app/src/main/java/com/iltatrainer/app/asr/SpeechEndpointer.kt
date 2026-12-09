package com.iltatrainer.app.asr

import kotlin.math.max
import kotlin.math.min

/**
 * Energy-based end-of-speech detector for one short spoken answer.
 *
 * The recorder feeds 20 ms RMS frames in real time; the detector decides when the answer has
 * ended. Thresholds are **relative to the measured noise floor** and to the loudest part of the
 * utterance instead of a fixed dBFS value. A phone microphone always picks up room noise (and
 * speech-recognition audio sources often amplify it with automatic gain control), so a fixed
 * "silence" threshold either never fires — the recorder runs until the hard cap and the learner
 * waits ten seconds for one word, which was the 3.8.1 bug — or cuts quiet speakers off.
 *
 * The noise floor is the median of the last second of smoothed levels, capped so that it cannot
 * be dragged up by speech or by very loud rooms. Speech starts after several consecutive frames
 * above `max(absoluteFloor, 2.5 x noiseFloor)`, and ends after [silenceStopMs] below
 * `max(absoluteFloor, 2.2 x noiseFloor, 0.2 x speechPeak)`. If nothing speech-like arrives within
 * [noSpeechTimeoutMs] the detector gives up early instead of making the learner wait.
 */
internal class SpeechEndpointer(
    /** Silence after speech that finishes the utterance. */
    private val silenceStopMs: Long = 900L,
    /** Give up when nothing speech-like arrived in this time. */
    private val noSpeechTimeoutMs: Long = 6_000L,
    /** Absolute cap for one answer. */
    private val maxRecordMs: Long = 10_000L,
    /** Minimum time between speech start and the silence stop (guards against clicks). */
    private val minSpeechMs: Long = 140L,
    /** Noise below this is treated as silence regardless of the relative threshold. */
    private val absoluteFloor: Float = 0.0025f,
) {

    enum class StopReason {
        /** Speech was heard and then stopped; the answer is complete. */
        SILENCE_AFTER_SPEECH,

        /** Nothing speech-like was heard before [noSpeechTimeoutMs]. */
        NO_SPEECH,

        /** The hard duration cap was reached. */
        MAX_DURATION,
    }

    data class Result(
        /** True once speech has been confirmed during this recording. */
        val speechDetected: Boolean,
        /** True while the last frames still looked like speech. */
        val speaking: Boolean,
        /** Non-null when recording should stop now. */
        val stopReason: StopReason?,
        /** Current smoothed level, for diagnostics. */
        val level: Float,
        /** Current noise floor estimate, for diagnostics. */
        val noiseFloor: Float,
    )

    private var elapsedMs: Long = 0L
    private var smoothedLevel: Float = 0f
    private var levelInitialized: Boolean = false

    private val recentLevels = FloatArray(NOISE_WINDOW_FRAMES)
    private var recentCount = 0
    private var recentIndex = 0
    private var noiseFloor: Float = absoluteFloor

    private var candidateFrames: Int = 0
    private var speechDetected: Boolean = false
    private var speaking: Boolean = false
    private var speechStartedMs: Long = 0L
    private var speechPeak: Float = 0f
    private var silentMs: Long = 0L

    val speechHeard: Boolean get() = speechDetected

    /**
     * Feeds one frame. [rms] is the root-mean-square level in `[0, 1]`, [frameMs] its duration.
     */
    fun addFrame(rms: Float, frameMs: Long = 20L): Result {
        elapsedMs += frameMs
        smoothedLevel = if (!levelInitialized) {
            levelInitialized = true
            rms
        } else {
            smoothedLevel + (rms - smoothedLevel) * LEVEL_SMOOTHING
        }
        val level = smoothedLevel
        rememberLevel(level)
        if (!speechDetected) updateNoiseFloor()

        if (!speechDetected) {
            val startThreshold = max(
                absoluteFloor,
                min(noiseFloor * 2.5f, START_THRESHOLD_CAP),
            )
            if (rms >= startThreshold) {
                candidateFrames += 1
            } else {
                candidateFrames = 0
            }
            if (candidateFrames >= CANDIDATE_FRAMES_NEEDED) {
                speechDetected = true
                speaking = true
                speechStartedMs = elapsedMs - candidateFrames * frameMs
                speechPeak = level
                silentMs = 0L
                candidateFrames = 0
                return Result(speechDetected, speaking, null, level, noiseFloor)
            }
            if (elapsedMs >= noSpeechTimeoutMs) {
                return finish(StopReason.NO_SPEECH, level)
            }
            if (elapsedMs >= maxRecordMs) return finish(StopReason.MAX_DURATION, level)
            return Result(speechDetected, speaking, null, level, noiseFloor)
        }

        // Speech is confirmed: track its loudest part and decide when it has ended.
        if (level > speechPeak) speechPeak = level
        val endThreshold = endThreshold()
        if (level < endThreshold) {
            silentMs += frameMs
            speaking = false
        } else {
            silentMs = 0L
            speaking = true
        }
        if (silentMs >= silenceStopMs && elapsedMs - speechStartedMs >= minSpeechMs) {
            return finish(StopReason.SILENCE_AFTER_SPEECH, level)
        }
        if (elapsedMs >= maxRecordMs) return finish(StopReason.MAX_DURATION, level)
        return Result(speechDetected, speaking, null, level, noiseFloor)
    }

    private fun rememberLevel(level: Float) {
        recentLevels[recentIndex] = level
        recentIndex = (recentIndex + 1) % NOISE_WINDOW_FRAMES
        if (recentCount < NOISE_WINDOW_FRAMES) recentCount += 1
    }

    /** Median of the recent levels: robust against a few loud frames inside the noise. */
    private fun updateNoiseFloor() {
        if (recentCount < MIN_NOISE_WINDOW_FRAMES) {
            noiseFloor = max(noiseFloor, min(smoothedLevel, START_THRESHOLD_CAP))
            return
        }
        val copy = recentLevels.copyOf(recentCount)
        copy.sort()
        val median = copy[recentCount / 2]
        noiseFloor = min(max(median, MIN_NOISE_FLOOR), NOISE_FLOOR_CAP)
    }

    private fun endThreshold(): Float = max(
        absoluteFloor,
        max(min(noiseFloor * END_NOISE_FACTOR, END_THRESHOLD_CAP), speechPeak * END_PEAK_FACTOR),
    )

    private fun finish(reason: StopReason, level: Float): Result =
        Result(speechDetected, speaking, reason, level, noiseFloor)

    private companion object {
        const val CANDIDATE_FRAMES_NEEDED = 3
        const val LEVEL_SMOOTHING = 0.3f

        /** 1 s of 20 ms frames. */
        const val NOISE_WINDOW_FRAMES = 50
        const val MIN_NOISE_WINDOW_FRAMES = 5
        const val MIN_NOISE_FLOOR = 0.0005f

        /** Noise above this is not tracked precisely: only used to stop the threshold growing. */
        const val NOISE_FLOOR_CAP = 0.2f

        /** Speech start threshold is capped so speaking from the very first frame still counts. */
        const val START_THRESHOLD_CAP = 0.15f

        /** Noise component of the end threshold: 2.2 x floor, but never above this. */
        const val END_NOISE_FACTOR = 2.2f
        const val END_THRESHOLD_CAP = 0.12f

        /** Speech is considered over below 20 % of its loudest level even in a loud room. */
        const val END_PEAK_FACTOR = 0.2f
    }
}
