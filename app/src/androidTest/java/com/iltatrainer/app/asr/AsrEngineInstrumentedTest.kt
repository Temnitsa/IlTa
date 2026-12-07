package com.iltatrainer.app.asr

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device smoke tests for the bundled offline speech recognizer.
 *
 * The microphone side ([MoonshineVoiceLauncher]) is covered separately; these tests focus on the
 * part that turns a WAV into a transcript: model extraction, native model load, streaming decode
 * and key-term biasing. They need a connected emulator/device:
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

    private companion object {
        const val TAG = "AsrInstrumentedTest"
    }
}
