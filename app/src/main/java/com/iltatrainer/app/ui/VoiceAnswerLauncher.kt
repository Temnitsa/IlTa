package com.iltatrainer.app.ui

/**
 * Small abstraction over the on-device speech recognizer so the cards UI does not depend on the
 * ASR implementation directly. [isAvailable] is false when the model/SDK is not usable, and the
 * UI then hides the microphone.
 */
interface VoiceAnswerLauncher {
    val isAvailable: Boolean

    fun startListening(
        keyterms: List<String>,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    )

    fun cancel()
}
