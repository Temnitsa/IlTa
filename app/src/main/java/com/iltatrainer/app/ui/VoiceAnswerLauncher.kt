package com.iltatrainer.app.ui

/**
 * State of one voice-answer attempt, reported to the cards UI.
 */
enum class VoiceInputState {
    /** The offline model is being extracted/loaded for the first time; not recording yet. */
    PREPARING,

    /** Recording; partial transcripts arrive as words are recognized. */
    LISTENING,

    /** Recording finished; the final transcript is being produced. */
    RECOGNIZING,

    /** Nothing is in flight. */
    IDLE,
}

/**
 * Small abstraction over the on-device speech recognizer so the cards UI does not depend on the
 * ASR implementation directly. [isAvailable] is false when the model/SDK is not usable, and the
 * UI then hides the microphone.
 *
 * A session is a live stream: [startListening] returns immediately, [onPartial] delivers the
 * words as they are recognized (so they can be shown in the answer field while the learner is
 * still speaking), and exactly one of [onResult]/[onError] finishes the attempt after
 * [stopListening] or after the end of speech is detected.
 */
interface VoiceAnswerLauncher {
    val isAvailable: Boolean

    /** Loads the model ahead of the first listen request; safe to call repeatedly. */
    fun prewarm()

    fun startListening(
        keyterms: List<String>,
        onState: (VoiceInputState) -> Unit,
        onPartial: (transcript: String) -> Unit,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    )

    /** Stops recording and starts the final recognition; callbacks still fire. */
    fun stopListening()

    /** Aborts the session without invoking result/error callbacks. Safe to call when idle. */
    fun cancel()
}
