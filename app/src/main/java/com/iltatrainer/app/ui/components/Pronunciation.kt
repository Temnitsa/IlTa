package com.iltatrainer.app.ui.components

import android.speech.tts.TextToSpeech
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

/**
 * Offline pronunciation via the platform TextToSpeech engine (English voice, installed offline
 * on almost every Android device). Bundled high-quality audio can replace it later without
 * changing the screens.
 */
@Composable
fun rememberSpeaker(): (String) -> Unit {
    val context = LocalContext.current
    val speaker = remember(context) {
        var tts: TextToSpeech? = null
        var ready = false
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(0.9f)
                ready = true
            }
        }
        object {
            fun speak(text: String) {
                if (ready && text.isNotBlank()) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "word-$text")
                }
            }

            fun shutdown() {
                tts?.stop()
                tts?.shutdown()
                tts = null
                ready = false
            }
        }
    }
    DisposableEffect(speaker) {
        onDispose { speaker.shutdown() }
    }
    return { text -> speaker.speak(text) }
}
