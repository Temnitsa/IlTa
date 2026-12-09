package com.iltatrainer.app.asr

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.iltatrainer.app.ui.VoiceAnswerLauncher
import com.iltatrainer.app.ui.VoiceInputState
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [VoiceAnswerLauncher] implementation backed by [AsrEngine] and the bundled Moonshine model.
 *
 * The microphone audio is streamed into the recognizer while the learner speaks instead of being
 * recorded to a file first: the UI gets a partial transcript within a few hundred milliseconds,
 * and the answer is finished as soon as the speaker stops, not after the hard recording cap.
 *
 * End of speech is decided by two independent signals:
 *  - [SpeechEndpointer], which compares the level to the measured room-noise floor (a fixed
 *    threshold never fires in a normally noisy room and used to make every answer wait 10 s);
 *  - the recognizer itself, which reports a finished transcript line when its VAD hears silence.
 *
 * The UI owns the RECORD_AUDIO permission request; this class only guards against a missing
 * grant and reports a Russian error instead of crashing. Callbacks are delivered on the main
 * thread.
 */
class MoonshineVoiceLauncher(context: Context) : VoiceAnswerLauncher {

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var activeRecorder: AudioRecord? = null

    private var job: Job? = null

    override val isAvailable: Boolean
        get() = AsrEngine.isAvailable(appContext)

    override fun prewarm() {
        if (!isAvailable) return
        scope.launch {
            runCatching { AsrEngine.prewarm(appContext) }
        }
    }

    override fun startListening(
        keyterms: List<String>,
        onState: (VoiceInputState) -> Unit,
        onPartial: (transcript: String) -> Unit,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    ) {
        if (!isAvailable) {
            onState(VoiceInputState.IDLE)
            onError("Офлайн-распознавание недоступно на этом устройстве")
            return
        }

        cancel()
        val myGeneration = ++generation
        stopRequested = false
        val terms = keyterms.toList()

        job = scope.launch {
            runSession(
                terms = terms,
                myGeneration = myGeneration,
                onState = onState,
                onPartial = onPartial,
                onResult = onResult,
                onError = onError,
            )
        }
    }

    override fun stopListening() {
        stopRequested = true
    }

    override fun cancel() {
        generation++
        stopRequested = true
        activeRecorder?.let { recorder ->
            try {
                recorder.stop()
            } catch (_: IllegalStateException) {
                // Already stopped/released, or never started.
            }
        }
        job?.cancel()
        job = null
    }

    /** Runs one live voice-answer session on a background thread. */
    private suspend fun runSession(
        terms: List<String>,
        myGeneration: Long,
        onState: (VoiceInputState) -> Unit,
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var session: AsrEngine.LiveSession? = null
        var recorder: ActiveRecorder? = null
        var stopReason: StopReason? = null
        var released = false

        fun deliver(action: () -> Unit) {
            scope.launch {
                if (myGeneration == generation) action()
            }
        }

        fun finishWithResult(result: String) {
            deliver {
                onState(VoiceInputState.IDLE)
                onResult(result)
            }
        }

        fun finishWithError(message: String) {
            deliver {
                onState(VoiceInputState.IDLE)
                onError(message)
            }
        }

        try {
            deliver { onState(VoiceInputState.PREPARING) }
            val live = try {
                AsrEngine.startLiveSession(appContext, terms) { text ->
                    if (text.isNotBlank()) deliver { onPartial(text) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Cannot start the live ASR session", e)
                val message = when {
                    e is UnsatisfiedLinkError || e.cause is UnsatisfiedLinkError ->
                        "Офлайн-распознавание недоступно на этом устройстве"
                    e is AsrEngine.AsrException -> e.userMessage
                    else -> "Не удалось подготовить офлайн-модель. Попробуйте ещё раз."
                }
                finishWithError(message)
                return@withContext
            }
            session = live

            // Press was shorter than the model preparation: nothing could have been said yet.
            if (stopRequested) {
                live.abort()
                deliver { onState(VoiceInputState.IDLE) }
                return@withContext
            }

            deliver { onState(VoiceInputState.LISTENING) }
            val active = openRecorder()
            recorder = active
            activeRecorder = active.recorder

            val endpointer = SpeechEndpointer()
            val chunkSamples = active.sampleRate / 50 // 20 ms
            val buffer = ShortArray(chunkSamples)
            val floats = FloatArray(chunkSamples)
            var totalSamples = 0L
            var peakRms = 0f
            val wallStartMs = SystemClock.elapsedRealtime()

            val audio = active.recorder
            currentCoroutineContext().ensureActive()
            audio.startRecording()
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord did not enter recording state")
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                val read = audio.read(buffer, 0, buffer.size)
                if (read < 0) {
                    throw IllegalStateException("AudioRecord.read returned $read")
                }
                if (read == 0) {
                    if (stopRequested) {
                        released = true
                        break
                    }
                    if (SystemClock.elapsedRealtime() - wallStartMs >= MAX_WALL_CLOCK_MS) {
                        stopReason = StopReason.MAX_DURATION
                        break
                    }
                    continue
                }

                val frameMs = read * 1000L / active.sampleRate
                for (index in 0 until read) floats[index] = buffer[index] / 32768f
                live.addAudio(if (read == floats.size) floats else floats.copyOf(read), active.sampleRate)
                totalSamples += read

                val frameRms = rootMeanSquare(buffer, read)
                if (frameRms > peakRms) peakRms = frameRms
                val decision = endpointer.addFrame(frameRms, frameMs)

                // The recognizer saw text: either the energy detector agrees that there was
                // speech, or (for quiet/aggressively processed microphones) at least some
                // signal was captured. Real text on a digitally silent buffer is a model
                // hallucination and must not become the learner's answer.
                val speechEvident = endpointer.speechHeard ||
                    (live.speechHeard && peakRms >= MIN_SIGNAL_RMS)

                // A finished transcript line means the recognizer's VAD heard the utterance end.
                if (live.finishedLines > 0 && speechEvident) {
                    stopReason = StopReason.MODEL_LINE_COMPLETED
                    break
                }
                when (decision.stopReason) {
                    SpeechEndpointer.StopReason.SILENCE_AFTER_SPEECH -> {
                        stopReason = StopReason.SILENCE_AFTER_SPEECH
                        break
                    }
                    SpeechEndpointer.StopReason.NO_SPEECH -> {
                        // The energy detector gave up, but the recognizer may still have heard
                        // the (quiet) answer; finish instead of discarding it.
                        if (live.speechHeard && peakRms >= MIN_SIGNAL_RMS) {
                            stopReason = StopReason.MODEL_LINE_COMPLETED
                        } else {
                            stopReason = StopReason.NO_SPEECH
                        }
                        break
                    }
                    SpeechEndpointer.StopReason.MAX_DURATION -> {
                        stopReason = StopReason.MAX_DURATION
                        break
                    }
                    null -> Unit
                }
                if (stopRequested) {
                    released = true
                    break
                }
                if (SystemClock.elapsedRealtime() - wallStartMs >= MAX_WALL_CLOCK_MS) {
                    stopReason = StopReason.MAX_DURATION
                    break
                }
            }

            val durationSeconds = totalSamples.toFloat() / active.sampleRate
            // Trust the transcript when the recognizer heard speech and the capture was not
            // digitally silent. The energy detector alone is too strict for quiet microphones:
            // it used to discard a valid partial transcript the learner could already see.
            val speechHeard = endpointer.speechHeard ||
                (live.speechHeard && peakRms >= MIN_SIGNAL_RMS)
            Log.i(
                TAG,
                "Voice session: duration=${durationSeconds}s peakRms=$peakRms energyHeard=${endpointer.speechHeard} " +
                    "modelHeard=${live.speechHeard} lines=${live.finishedLines} stop=$stopReason",
            )

            if (released && !speechHeard && totalSamples < active.sampleRate / 3) {
                // A quick tap-and-release without saying anything: stay silent instead of
                // showing a scary error for an accidental press.
                live.abort()
                deliver { onState(VoiceInputState.IDLE) }
                return@withContext
            }

            deliver { onState(VoiceInputState.RECOGNIZING) }
            if (!speechHeard) {
                // Do not ask the recognizer about pure silence: tiny models can hallucinate a
                // short word on an empty buffer, and "Не слышу" is the honest answer here.
                live.abort()
                finishWithError("Не слышу вас. Проверьте доступ к микрофону и попробуйте ещё раз.")
                return@withContext
            }
            val result = live.finish(durationSeconds, active.sampleRate)
            when {
                result.isSuccess -> finishWithResult(result.text.orEmpty())
                else -> finishWithError(
                    result.error ?: "Речь не распознана. Попробуйте ещё раз.",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            finishWithError("Нужен доступ к микрофону, чтобы ответить голосом.")
        } catch (e: Throwable) {
            Log.e(TAG, "Voice session failed", e)
            finishWithError("Не удалось записать ответ. Попробуйте ещё раз.")
        } finally {
            val active = recorder
            if (active != null) {
                try {
                    if (active.recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        active.recorder.stop()
                    }
                } catch (_: IllegalStateException) {
                    // read() may already have unblocked because cancel() stopped it.
                }
                active.recorder.release()
                if (activeRecorder === active.recorder) activeRecorder = null
            }
            session?.abort()
        }
    }

    /** Opens the microphone with the best supported configuration. */
    private fun openRecorder(): ActiveRecorder {
        var lastError: Throwable? = null
        for (sampleRate in SAMPLE_RATES) {
            for (source in AUDIO_SOURCES) {
                val minBufferBytes = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBufferBytes <= 0) continue
                val chunkSamples = sampleRate / 50
                val recorder = try {
                    AudioRecord(
                        source,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBufferBytes, chunkSamples * 2 * 2),
                    )
                } catch (e: Throwable) {
                    lastError = e
                    continue
                }
                if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord ready: source=$source rate=$sampleRate Hz")
                    return ActiveRecorder(recorder, sampleRate)
                }
                lastError = IllegalStateException("AudioRecord is not initialized")
                runCatching { recorder.release() }
            }
        }
        throw lastError ?: IllegalStateException("No supported AudioRecord configuration")
    }

    private fun rootMeanSquare(samples: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (index in 0 until count) {
            val value = samples[index] / 32768.0
            sum += value * value
        }
        return sqrt(sum / count).toFloat()
    }

    private class ActiveRecorder(val recorder: AudioRecord, val sampleRate: Int)

    private enum class StopReason {
        SILENCE_AFTER_SPEECH,
        MODEL_LINE_COMPLETED,
        NO_SPEECH,
        MAX_DURATION,
    }

    companion object {
        private const val TAG = "VoiceLauncher"

        /** Source preference: voice-recognition processing first, then plain mic paths. */
        private val AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
        )

        /** 16 kHz is the model's native rate; higher rates are a fallback for rare devices. */
        private val SAMPLE_RATES = intArrayOf(16_000, 44_100, 48_000)

        /** When the capture read never returns data, give up instead of spinning forever. */
        private const val MAX_WALL_CLOCK_MS = 12_000L

        /**
         * Minimum captured level that makes a recognizer transcript believable. Digital silence
         * (a muted or disconnected microphone) stays below it, while even a quiet microphone is
         * above it; the point is to accept quiet real answers the energy detector missed.
         */
        private const val MIN_SIGNAL_RMS = 0.0015f

        /** Preferred construction point for the cards UI. */
        fun create(context: Context): VoiceAnswerLauncher = MoonshineVoiceLauncher(context)

        /** Alias for [create]. */
        fun from(context: Context): VoiceAnswerLauncher = MoonshineVoiceLauncher(context)
    }
}
