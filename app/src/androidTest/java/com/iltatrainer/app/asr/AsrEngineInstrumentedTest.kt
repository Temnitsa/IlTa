package com.iltatrainer.app.asr

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device smoke tests for the bundled offline speech recognizer.
 *
 * The microphone side ([MoonshineVoiceLauncher]) is covered separately; these tests focus on the
 * engine: model extraction, native model load, WAV transcription and the live streaming session
 * used while the learner speaks. They need a connected emulator/device:
 *
 *     scripts/gradle.sh :app:connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class AsrEngineInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /** Copies a WAV from the *test* APK assets into the app's cache dir. */
    private fun copyVoiceAsset(assetName: String): File {
        val target = File(instrumentation.targetContext.cacheDir, assetName.substringAfterLast('/'))
        instrumentation.context.assets.open("voice/$assetName").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        assertTrue("asset copy is empty: ${target.length()}", target.length() > 44)
        return target
    }

    /** Reads a mono 16-bit PCM WAV from the test assets into float samples. */
    private fun readPcm16Wav(assetName: String): Pair<FloatArray, Int> {
        val bytes = instrumentation.context.assets.open("voice/$assetName").use { it.readBytes() }
        assertTrue("not a RIFF/WAVE file: $assetName", bytes.size > 44)
        var offset = 12
        var sampleRate = 16_000
        var dataOffset = -1
        var dataLength = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = le32(bytes, offset + 4)
            val body = offset + 8
            if (body > bytes.size) break
            when (id) {
                "fmt " -> sampleRate = le32(bytes, body + 4)
                "data" -> {
                    dataOffset = body
                    dataLength = minOf(size, bytes.size - body)
                }
            }
            val padding = size and 1
            val next = body + size + padding
            if (next <= body) break
            offset = next
        }
        require(dataOffset >= 0 && dataLength > 0) { "no audio data in $assetName" }
        val sampleCount = dataLength / 2
        val samples = FloatArray(sampleCount) { index ->
            val base = dataOffset + index * 2
            val value = ((bytes[base].toInt() and 0xFF) or (bytes[base + 1].toInt() shl 8)).toShort()
            value / 32768f
        }
        return samples to sampleRate
    }

    private fun le32(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    @Test
    fun availableOnThisDevice() {
        assertTrue(
            "Offline ASR should be available on a supported ABI with bundled assets",
            AsrEngine.isAvailable(instrumentation.targetContext),
        )
    }

    /**
     * A short single-word answer ("above") with the expected word as a key term: this is the
     * exact flow the cards screen uses when a learner says the answer.
     */
    @Test
    fun transcribesShortWordAnswer() = runBlocking {
        val wav = copyVoiceAsset("above.wav")
        val result = AsrEngine.transcribe(
            context = instrumentation.targetContext,
            wavFile = wav,
            keyterms = listOf("above"),
        )
        Log.i(TAG, "word answer text='${result.text}' error='${result.error}'")
        assertTrue("transcription failed: ${result.error}", result.isSuccess)
        assertTrue(
            "expected 'above', got '${result.text}'",
            result.text.orEmpty().lowercase().contains("above"),
        )
    }

    /**
     * "know" and "no" are acoustically identical; only the key-term bias can pick the expected
     * spelling. This is why the transcriber is loaded with a strong keyterm boost — without it
     * a correct spoken answer to the "know" card came back as "No." and was marked wrong.
     */
    @Test
    fun transcribesHomophoneUsingKeytermBias() = runBlocking {
        val wav = copyVoiceAsset("know.wav")
        val result = AsrEngine.transcribe(
            context = instrumentation.targetContext,
            wavFile = wav,
            keyterms = listOf("know", "knew", "knowing", "known", "knows"),
        )
        Log.i(TAG, "homophone text='${result.text}' error='${result.error}'")
        assertTrue("transcription failed: ${result.error}", result.isSuccess)
        assertTrue(
            "key-term bias should spell the expected word 'know', got '${result.text}'",
            result.text.orEmpty().lowercase().contains("know"),
        )
    }

    /** Running English prose without key terms must come back as readable text. */
    @Test
    fun transcribesConnectedSpeech() = runBlocking {
        val wav = copyVoiceAsset("prose_best_of_times.wav")
        val result = AsrEngine.transcribe(
            context = instrumentation.targetContext,
            wavFile = wav,
            keyterms = emptyList(),
        )
        Log.i(TAG, "prose text='${result.text}' error='${result.error}'")
        assertTrue("transcription failed: ${result.error}", result.isSuccess)
        val text = result.text.orEmpty().lowercase()
        assertTrue("expected 'best of times', got '$text'", text.contains("best of times"))
    }

    /**
     * The microphone path feeds the live session while the learner speaks: partial text must
     * become available before the session is finished, and the finished transcript must match
     * the recording.
     */
    @Test
    fun liveSessionStreamsPartialTextAndFinalTranscript() = runBlocking {
        val (samples, sampleRate) = readPcm16Wav("prose_best_of_times.wav")
        val partials = Collections.synchronizedList(mutableListOf<String>())
        val session = AsrEngine.startLiveSession(
            context = instrumentation.targetContext,
            keyterms = emptyList(),
        ) { text -> partials.add(text) }
        try {
            var offset = 0
            var speechHeardDuringStreaming = false
            val chunkSamples = sampleRate / 50 // 20 ms, like the microphone loop
            while (offset < samples.size) {
                val end = minOf(offset + chunkSamples, samples.size)
                session.addAudio(samples.copyOfRange(offset, end), sampleRate)
                offset = end
                if (offset >= sampleRate * 3 / 2 && session.speechHeard) {
                    speechHeardDuringStreaming = true
                }
            }
            assertTrue(
                "the recognizer must report that it heard speech while streaming",
                speechHeardDuringStreaming,
            )
            val beforeFinish = partials.toList()
            Log.i(TAG, "partials before finish=$beforeFinish")
            assertTrue(
                "the live session must produce partial text while streaming, got $beforeFinish",
                beforeFinish.isNotEmpty(),
            )

            val result = session.finish(samples.size.toFloat() / sampleRate, sampleRate)
            Log.i(TAG, "live text='${result.text}' error='${result.error}'")
            assertTrue("live transcription failed: ${result.error}", result.isSuccess)
            assertTrue(
                "expected 'best of times' in '${result.text}'",
                result.text.orEmpty().lowercase().contains("best of times"),
            )
        } finally {
            session.abort()
        }
    }

    private companion object {
        const val TAG = "AsrInstrumentedTest"
    }
}
