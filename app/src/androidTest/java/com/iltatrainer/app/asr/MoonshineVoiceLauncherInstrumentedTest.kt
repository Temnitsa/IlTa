package com.iltatrainer.app.asr

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end check of the microphone side of the cards screen: [MoonshineVoiceLauncher] opens
 * `AudioRecord`, detects the end of the answer, writes the WAV and hands it to [AsrEngine], then
 * reports exactly one callback on the main thread.
 *
 * CI emulators have no host microphone, so the recording is silence. The point of the test is that
 * the whole chain runs without crashing and ends in a recognizer verdict (a transcript or the
 * "speech not recognized" message) rather than the generic recording failure.
 */
@RunWith(AndroidJUnit4::class)
class MoonshineVoiceLauncherInstrumentedTest {

    @get:Rule
    val recordAudioPermission: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test
    fun recordsAnAnswerAndReportsAVerdict() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launcher = MoonshineVoiceLauncher.create(context)
        assertTrue("offline launcher must be available", launcher.isAvailable)

        val done = CountDownLatch(1)
        val transcript = AtomicReference<String?>(null)
        val error = AtomicReference<String?>(null)

        launcher.startListening(
            keyterms = listOf("above"),
            onResult = { text ->
                transcript.set(text)
                done.countDown()
            },
            onError = { message ->
                error.set(message)
                done.countDown()
            },
        )

        assertTrue(
            "no result/error callback within 40 s",
            done.await(40, TimeUnit.SECONDS),
        )
        launcher.cancel()

        val text = transcript.get()
        val message = error.get()
        Log.i(TAG, "launcher finished: transcript='$text' error='$message'")
        assertTrue("exactly one callback kind expected", (text == null) xor (message == null))
        if (message != null) {
            assertNotNull(message)
            assertFalse(
                "recording failed instead of just hearing silence: $message",
                message.contains("Не удалось записать ответ"),
            )
            assertFalse(
                "permission should have been granted: $message",
                message.contains("доступ к микрофону"),
            )
        }
    }

    private companion object {
        const val TAG = "VoiceLauncherTest"
    }
}
