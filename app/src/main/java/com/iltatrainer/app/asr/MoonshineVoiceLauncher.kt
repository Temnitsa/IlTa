package com.iltatrainer.app.asr

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.iltatrainer.app.ui.VoiceAnswerLauncher
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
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
 * It records a short answer with [AudioRecord] into a temporary 16 kHz mono PCM16 WAV in
 * `cacheDir`, stops automatically after ~1.2 s of silence that follows detected speech, or 10 s
 * maximum, then transcribes that file with the expected word as a key term. Callbacks are
 * delivered on the main thread. The temporary WAV is always deleted, including when the user
 * cancels.
 *
 * The UI owns the RECORD_AUDIO permission request; this class only guards against a missing
 * grant and reports a Russian error instead of crashing.
 */
class MoonshineVoiceLauncher(context: Context) : VoiceAnswerLauncher {

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var activeRecorder: AudioRecord? = null

    private var job: Job? = null

    override val isAvailable: Boolean
        get() = AsrEngine.isAvailable(appContext)

    /**
     * Starts one recording + recognition session. A previous session, if any, is cancelled
     * first. [onResult] receives the recognized text; [onError] receives a short Russian message.
     */
    override fun startListening(
        keyterms: List<String>,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    ) {
        if (!isAvailable) {
            onError("Офлайн-распознавание недоступно на этом устройстве")
            return
        }

        cancel()
        val myGeneration = ++generation
        val context = appContext
        val terms = keyterms.toList()

        job = scope.launch {
            var wavFile: File? = null
            try {
                val outputFile = File.createTempFile("voice-answer-", ".wav", context.cacheDir)
                wavFile = outputFile
                withContext(Dispatchers.IO) { recordWav(outputFile, myGeneration) }
                if (myGeneration != generation) return@launch

                val result = AsrEngine.transcribe(context, outputFile, terms)
                if (myGeneration != generation) return@launch

                if (result.isSuccess) {
                    onResult(result.text.orEmpty())
                } else {
                    onError(result.error ?: "Не удалось распознать речь")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SecurityException) {
                if (myGeneration == generation) {
                    onError("Нужен доступ к микрофону, чтобы ответить голосом.")
                }
            } catch (e: Throwable) {
                if (myGeneration == generation) {
                    onError("Не удалось записать ответ. Попробуйте ещё раз.")
                }
            } finally {
                wavFile?.delete()
            }
        }
    }

    /**
     * Stops an in-flight recording or recognition. No callback is invoked after this call.
     * Safe to call when idle.
     */
    override fun cancel() {
        generation++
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

    /**
     * Records until ~1.2 s of silence that follows detected speech (and at least 900 ms of
     * audio), or 10 s in total, then writes the captured PCM into a WAV file in the cache
     * directory. The silence detector uses a median of three 20 ms RMS windows so an isolated
     * click or noise spike neither starts nor ends an answer.
     */
    private suspend fun recordWav(outputFile: File, myGeneration: Long) {
        val sampleRate = chooseSampleRate()
        val chunkSamples = sampleRate / 50 // 20 ms
        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            error("AudioRecord.getMinBufferSize returned $minBufferBytes")
        }

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBufferBytes, chunkSamples * 2 * 2),
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("AudioRecord is not initialized")
        }

        activeRecorder = recorder
        val pcm = ByteArrayOutputStream(sampleRate * 2 * MAX_RECORD_SECONDS)
        val buffer = ShortArray(chunkSamples)
        val rmsSmoother = RmsSmoother()
        var totalSamples = 0L
        var silentSamples = 0L
        var heardSpeech = false
        var started = false
        val wallStartMs = SystemClock.elapsedRealtime()

        try {
            currentCoroutineContext().ensureActive()
            recorder.startRecording()
            started = true
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord did not enter recording state")
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                val read = recorder.read(buffer, 0, buffer.size)
                if (read < 0) {
                    throw IllegalStateException("AudioRecord.read returned $read")
                }
                if (read == 0) {
                    // Blocking reads normally wait for data, but never spin forever if a
                    // broken capture path keeps returning zero.
                    if (SystemClock.elapsedRealtime() - wallStartMs >= MAX_RECORD_MS) break
                    continue
                }

                for (index in 0 until read) {
                    val sample = buffer[index].toInt()
                    pcm.write(sample and 0xFF)
                    pcm.write((sample shr 8) and 0xFF)
                }
                totalSamples += read

                val smoothedRms = rmsSmoother.add(rootMeanSquare(buffer, read))
                if (smoothedRms >= SILENCE_RMS) {
                    heardSpeech = true
                    silentSamples = 0L
                } else if (heardSpeech) {
                    silentSamples += read
                }

                val elapsedMs = totalSamples * 1000L / sampleRate
                val silentMs = silentSamples * 1000L / sampleRate
                if (heardSpeech && elapsedMs >= MIN_RECORD_MS && silentMs >= SILENCE_STOP_MS) break
                if (elapsedMs >= MAX_RECORD_MS) break
                if (SystemClock.elapsedRealtime() - wallStartMs >= MAX_RECORD_MS) break
            }
        } finally {
            if (started) {
                try {
                    recorder.stop()
                } catch (_: IllegalStateException) {
                    // read() may already have unblocked because cancel() stopped it.
                }
            }
            recorder.release()
            if (activeRecorder === recorder) activeRecorder = null
        }

        if (totalSamples <= 0L) {
            error("No audio was captured")
        }
        if (myGeneration != generation) {
            currentCoroutineContext().ensureActive()
        }
        writeWav(outputFile, pcm.toByteArray(), sampleRate)
    }

    /** 16 kHz is the model's native rate; 44.1 kHz is a fallback for rare devices. */
    private fun chooseSampleRate(): Int {
        for (rate in intArrayOf(16_000, 44_100)) {
            val minBuffer = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer > 0) return rate
        }
        throw IllegalStateException("No supported AudioRecord sample rate")
    }

    private fun writeWav(file: File, pcm: ByteArray, sampleRate: Int) {
        try {
            val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + pcm.size)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM fmt chunk size
            header.putShort(1.toShort()) // PCM
            header.putShort(1.toShort()) // mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2) // byte rate: mono * 16 bit
            header.putShort(2.toShort()) // block align
            header.putShort(16.toShort()) // bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(pcm.size)

            FileOutputStream(file).use { output ->
                output.write(header.array())
                output.write(pcm)
            }
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    /** Median of the last few 20 ms RMS values: a single spike cannot flip the silence state. */
    private class RmsSmoother(private val windowSize: Int = 3) {
        private val values = FloatArray(windowSize)
        private var count = 0
        private var index = 0

        fun add(rms: Float): Float {
            values[index] = rms
            index = (index + 1) % windowSize
            if (count < windowSize) count++
            val sorted = values.copyOf(count)
            sorted.sort()
            return sorted[count / 2]
        }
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

    companion object {
        /** RMS below this is treated as silence (about -42 dBFS); deliberately forgiving. */
        private const val SILENCE_RMS = 0.008f

        /** Stop after this much continuous silence, counted only once speech was detected. */
        private const val SILENCE_STOP_MS = 1_200L

        /** Never auto-stop before this much audio, even if the detector hears silence. */
        private const val MIN_RECORD_MS = 900L

        /** Hard cap for one answer. */
        private const val MAX_RECORD_MS = 10_000L

        private const val MAX_RECORD_SECONDS = 10
        private const val WAV_HEADER_BYTES = 44

        /** Preferred construction point for the cards UI. */
        fun create(context: Context): VoiceAnswerLauncher = MoonshineVoiceLauncher(context)

        /** Alias for [create], usable as a small factory reference. */
        fun from(context: Context): VoiceAnswerLauncher = MoonshineVoiceLauncher(context)
    }
}
