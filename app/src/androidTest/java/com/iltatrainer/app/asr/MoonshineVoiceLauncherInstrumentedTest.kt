package com.iltatrainer.app.asr

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.iltatrainer.app.ui.VoiceInputState
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end check of the microphone side of the cards screen: [MoonshineVoiceLauncher] opens
 * `AudioRecord`, streams audio into the recognizer, reports partial transcripts and finishes with
 * exactly one callback.
 *
 * CI emulators have no host microphone, so the recording is silence: the launcher must stop on
 * its own after a few seconds (not at the 10 s hard cap) and report "Не слышу вас".
 */
@RunWith(AndroidJUnit4::class)
class MoonshineVoiceLauncherInstrumentedTest {

    @get:Rule
    val recordAudioPermission: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @Test
    fun silentMicrophoneIsDetectedAsNoSpeechAndStopsEarly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launcher = MoonshineVoiceLauncher.create(context)
        assertTrue("offline launcher must be available", launcher.isAvailable)

        val done = CountDownLatch(1)
        val transcript = AtomicReference<String?>(null)
        val error = AtomicReference<String?>(null)
        val states = Collections.synchronizedList(mutableListOf<VoiceInputState>())
        val partials = Collections.synchronizedList(mutableListOf<String>())
        val startedAt = System.currentTimeMillis()

        launcher.startListening(
            keyterms = listOf("above"),
            onState = { states.add(it) },
            onPartial = { partials.add(it) },
            onResult = { text ->
                transcript.set(text)
                done.countDown()
            },
            onError = { message ->
                error.set(message)
                done.countDown()
            },
        )

        assertTrue("no result/error callback within 30 s", done.await(30, TimeUnit.SECONDS))
        val elapsedMs = System.currentTimeMillis() - startedAt
        launcher.cancel()

        val text = transcript.get()
        val message = error.get()
        Log.i(TAG, "launcher finished in ${elapsedMs}ms: transcript='$text' error='$message' states=$states partials=$partials")

        assertTrue("exactly one callback kind expected", (text == null) xor (message == null))
        assertNotNull(message)
        assertTrue(
            "silence should be reported as no speech, got: $message",
            message!!.contains("Не слышу"),
        )
        assertFalse(
            "recording failed instead of hearing silence: $message",
            message.contains("Не удалось записать ответ"),
        )
        // The old implementation always burned the full 10 s recording cap on a silent mic.
        assertTrue("silent mic took ${elapsedMs}ms, expected an early stop", elapsedMs < 9_000)
        assertTrue("never reached the listening state: $states", states.contains(VoiceInputState.LISTENING))
        assertTrue("never returned to idle: $states", states.last() == VoiceInputState.IDLE)
    }

    private companion object {
        const val TAG = "VoiceLauncherTest"
    }
}
