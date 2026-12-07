package com.iltatrainer.app.asr

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.Log
import ai.moonshine.voice.JNI as MoonshineJni
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptLine
import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriberOption
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.function.Consumer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Result of one offline speech-recognition attempt.
 *
 * [text] is the recognized answer (already whitespace-normalized) on success, or `null` when
 * recognition failed. [error] is a short Russian message suitable for showing in the UI.
 */
data class VoiceResult(
    val text: String?,
    val error: String? = null,
) {
    val isSuccess: Boolean get() = !text.isNullOrBlank()
}

/**
 * Offline speech recognition for short spoken answers.
 *
 * The APK bundles the Moonshine **Tiny Streaming English** model (MIT-licensed English STT,
 * ~43 MiB of model files). The model is extracted from `assets/` into the app's private
 * storage on first use, then loaded into the process once and reused. No network access is
 * needed at runtime.
 *
 * The intended UI flow is: record a short answer to a 16 kHz mono PCM16 WAV file with
 * [android.media.AudioRecord], then call [transcribe] with the expected answer as a key term:
 *
 * ```
 * if (AsrEngine.isAvailable(context)) {
 *     val result = AsrEngine.transcribe(context, wavFile, keyterms = listOf(expectedAnswer))
 *     if (result.isSuccess) show(result.text!!) else show(result.error)
 * }
 * ```
 *
 * All methods are safe to call from the main thread: the blocking model work runs on
 * [Dispatchers.IO]. Only one transcription runs at a time; concurrent calls are serialized.
 */
object AsrEngine {

    /** Asset directory that contains the bundled model files. */
    const val MODEL_ASSET_DIR: String = "moonshine/tiny-streaming-en"

    private const val TAG = "AsrEngine"

    /** Moonshine model architecture id for tiny-streaming (see ai.moonshine.voice.JNI). */
    private const val MODEL_ARCH = MoonshineJni.MOONSHINE_MODEL_ARCH_TINY_STREAMING

    /**
     * Bump when the bundled file set changes. Used to invalidate the extracted copy after an
     * app update that ships a different model version.
     *
     * The bundled files must be the revision that the pinned `ai.moonshine:moonshine-voice:0.1.6`
     * native library was built against (`quantized_26_11_02`). The newer `quantized_26_11_07`
     * encoder takes extra `cache` inputs that 0.1.6 does not feed, so ONNX Runtime fails with
     * "Missing Input: cache" and every transcription returns an error.
     */
    private const val MODEL_VERSION = "tiny-streaming-en/quantized_26_11_02/v2"

    private const val MIN_AUDIO_SECONDS = 0.15f

    /** Seconds between streaming decode passes while the learner is still speaking. */
    private const val LIVE_UPDATE_INTERVAL_SECONDS = 0.25
    private const val EXTRACTION_MARGIN_BYTES = 4L * 1024L * 1024L

    /**
     * Lower the VAD speech-probability threshold (default 0.5) so quiet, short card answers
     * still produce a segment. Options are read at model-load time, not per transcription.
     */
    private val TRANSCRIBER_OPTIONS = listOf(
        TranscriberOption("vad_threshold", "0.35"),
        // The cards ask for one expected word, so the built-in key-term bias can be strong:
        // without it short answers are often decoded as a homophone ("know" -> "no").
        TranscriberOption("keyterm_boost", "8.0"),
    )

    /**
     * Exact files (and uncompressed sizes) the Moonshine streaming loader expects in the model
     * directory. `frontend.model.ort` + `frontend.weights.ort` are the split frontend the
     * loader prefers; the optional attention decoder for word timestamps is deliberately not
     * bundled because the cards UI only needs the final text.
     *
     * `internal` so a JVM unit test can assert the bundled assets match these sizes and the
     * pinned SDK revision (see `AsrModelAssetsTest`).
     */
    internal val MODEL_FILES: Map<String, Long> = linkedMapOf(
        "streaming_config.json" to 509L,
        "tokenizer.bin" to 249_974L,
        "frontend.model.ort" to 23_392L,
        "frontend.weights.ort" to 2_093_416L,
        "encoder.ort" to 7_675_392L,
        "adapter.ort" to 1_319_616L,
        "cross_kv.ort" to 1_287_504L,
        "decoder_kv.ort" to 32_748_720L,
    )

    private val TOTAL_MODEL_BYTES: Long = MODEL_FILES.values.sum()

    /** ABIs shipped by ai.moonshine:moonshine-voice:0.1.6; there is no 32-bit x86 native lib. */
    private val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")

    private val loadMutex = Mutex()
    private val transcribeMutex = Mutex()

    @Volatile
    private var transcriber: Transcriber? = null

    @Volatile
    private var cachedAvailability: Boolean? = null

    /**
     * True when this build contains the model and the device ABI is supported. Cheap, cached,
     * and safe to call from Compose; use it to hide the microphone button when speech input
     * cannot work at all. A malformed/undownloadable model still surfaces through [transcribe].
     */
    fun isAvailable(context: Context): Boolean {
        cachedAvailability?.let { return it }
        val available = hasSupportedAbi() && hasBundledModel(context.applicationContext)
        cachedAvailability = available
        return available
    }

    /**
     * Transcribes a WAV recording of a short spoken answer.
     *
     * @param wavFile 16 kHz mono PCM16 is recommended; PCM 8/16/24/32-bit and 32-bit float are
     *  accepted, and the native engine resamples other sample rates.
     * @param keyterms words to bias the decoder towards, e.g. `listOf("above")`. Matching is
     *  case-insensitive in practice, but the SDK asks callers to pass the spelling they want
     *  to see. Terms containing commas are ignored because commas separate terms internally.
     * @return [VoiceResult] with recognized text or a user-presentable error. Never throws.
     */
    suspend fun transcribe(
        context: Context,
        wavFile: File,
        keyterms: List<String> = emptyList(),
    ): VoiceResult = withContext(Dispatchers.IO) {
        if (!wavFile.isFile) {
            return@withContext VoiceResult(null, "Запись не найдена")
        }

        var phase = "audio"
        try {
            val audio = WavDecoder.decode(wavFile)
            if (audio.samples.size < audio.sampleRate * MIN_AUDIO_SECONDS) {
                return@withContext VoiceResult(null, "Запись слишком короткая")
            }
            phase = "model"
            val engine = ensureLoaded(context.applicationContext)
            phase = "recognize"
            val coroutineContext = currentCoroutineContext()

            transcribeMutex.lock()
            try {
                if (!engine.isLoaded) {
                    return@withContext VoiceResult(null, "Распознавание речи остановлено")
                }
                engine.setKeyterms(sanitizeKeyterms(keyterms))

                // The bundled Tiny Streaming model is a streaming architecture: feed the WAV
                // incrementally through the stream API and let stop() flush the final line.
                // This is the primary path; a second streaming pass with a different chunk
                // size/update interval covers edge cases, and the batch API is only a last
                // resort for native builds where the streaming path returns nothing.
                val streaming = runStreamingAttempt(
                    engine = engine,
                    audio = audio,
                    chunkSeconds = 0.10,
                    updateInterval = 0.30,
                    coroutineContext = coroutineContext,
                )
                if (streaming.text.isNotBlank()) {
                    return@withContext VoiceResult(streaming.text)
                }
                Log.w(TAG, "Streaming pass 1 produced no text (${streaming.error ?: "empty"})")

                val retry = runStreamingAttempt(
                    engine = engine,
                    audio = audio,
                    chunkSeconds = 0.20,
                    updateInterval = 0.45,
                    coroutineContext = coroutineContext,
                )
                if (retry.text.isNotBlank()) {
                    return@withContext VoiceResult(retry.text)
                }
                Log.w(TAG, "Streaming pass 2 produced no text (${retry.error ?: "empty"})")

                val batch = runBatchAttempt(engine, audio)
                if (batch.text.isNotBlank()) {
                    return@withContext VoiceResult(batch.text)
                }

                // The batch fallback is optional and known to differ across native builds;
                // report an engine error only when a streaming pass itself failed.
                val hadError = streaming.error != null || retry.error != null
                Log.w(
                    TAG,
                    "ASR empty: duration=${audio.durationSeconds}s rate=${audio.sampleRate}Hz " +
                        "errors=${streaming.error ?: retry.error ?: batch.error ?: "none"}",
                )
                VoiceResult(null, diagnosticMessage(audio.durationSeconds, audio.sampleRate, hadError))
            } finally {
                transcribeMutex.unlock()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: WavDecoder.WavException) {
            VoiceResult(null, "Не удалось прочитать запись: ${e.message}")
        } catch (e: AsrException) {
            VoiceResult(null, e.message ?: "Офлайн-распознавание недоступно")
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Moonshine native library could not be loaded", e)
            VoiceResult(null, "Офлайн-распознавание недоступно на этом устройстве")
        } catch (e: Throwable) {
            Log.e(TAG, "transcribe failed in phase=$phase", e)
            val nativeFailure = e.cause is UnsatisfiedLinkError
            val message = when {
                nativeFailure -> "Офлайн-распознавание недоступно на этом устройстве"
                phase == "audio" -> "Не удалось прочитать запись. Попробуйте ещё раз."
                phase == "model" -> "Не удалось подготовить офлайн-модель. Попробуйте ещё раз."
                else -> "Не удалось распознать речь (ошибка движка). Попробуйте ещё раз."
            }
            VoiceResult(null, message)
        }
    }

    /** Alias kept for callers that prefer an explicit name; identical to [transcribe]. */
    suspend fun transcribeWav(
        context: Context,
        wavFile: File,
        keyterms: List<String> = emptyList(),
    ): VoiceResult = transcribe(context, wavFile, keyterms)

    /**
     * Loads (and extracts on first use) the model ahead of time so the first microphone press
     * does not have to wait for the 43 MiB extraction and the native load. Failures are ignored
     * here; [transcribe] and [startLiveSession] report them to the UI.
     */
    suspend fun prewarm(context: Context) {
        withContext(Dispatchers.IO) {
            try {
                ensureLoaded(context.applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "Model prewarm failed", e)
            }
        }
    }

    /**
     * Starts a live transcription session fed by the microphone.
     *
     * The caller pushes 20-100 ms chunks with [LiveSession.addAudio] while the learner speaks,
     * receives partial transcripts through [onPartialText] (a few times per second, so the UI
     * can show the words as they are recognized), and must finish the session with
     * [LiveSession.finish] or [LiveSession.abort] — the native engine stays locked for the whole
     * session so batch transcription cannot run at the same time.
     */
    suspend fun startLiveSession(
        context: Context,
        keyterms: List<String>,
        onPartialText: (String) -> Unit,
    ): LiveSession = withContext(Dispatchers.IO) {
        val engine = ensureLoaded(context.applicationContext)
        transcribeMutex.lock()
        try {
            currentCoroutineContext().ensureActive()
            if (!engine.isLoaded) throw AsrException("Распознавание речи остановлено")
            engine.setKeyterms(sanitizeKeyterms(keyterms))
            engine.setUpdateInterval(LIVE_UPDATE_INTERVAL_SECONDS)
            val collector = StreamingTranscriptCollector(onTextChanged = onPartialText)
            engine.addListener(collector)
            try {
                engine.start()
            } catch (t: Throwable) {
                engine.removeListener(collector)
                throw t
            }
            LiveSession(engine, collector) { transcribeMutex.unlock() }
        } catch (t: Throwable) {
            transcribeMutex.unlock()
            throw t
        }
    }

    /**
     * One live transcription session. All methods must be called from a single thread; [finish]
     * and [abort] are idempotent and always release the engine.
     */
    class LiveSession internal constructor(
        private val engine: Transcriber,
        private val collector: StreamingTranscriptCollector,
        private val releaseLock: () -> Unit,
    ) {
        private val closeGuard = Any()
        private var closed = false

        @Volatile
        private var failure: Throwable? = null

        /** True when the model's VAD has already heard something in this session. */
        val speechHeard: Boolean get() = collector.speechHeard

        /** Number of finished transcript lines (one spoken utterance = one line). */
        val finishedLines: Int get() = collector.completedLines

        /** Best transcript so far, partial while the learner is still speaking. */
        val partialText: String get() = collector.text()

        /** Feeds microphone audio. Streaming decode errors are recorded and reported by [finish]. */
        fun addAudio(samples: FloatArray, sampleRate: Int) {
            if (samples.isEmpty() || closed) return
            try {
                engine.addAudio(samples, sampleRate)
            } catch (t: Throwable) {
                failure = t
                Log.w(TAG, "Live ASR pass failed", t)
            }
        }

        /**
         * Stops the stream, forces the final decode and returns the recognized answer.
         * [audioDurationSeconds]/[sampleRate] are only used for the diagnostic message.
         */
        fun finish(audioDurationSeconds: Float, sampleRate: Int): VoiceResult {
            if (!close()) return VoiceResult(null, "Распознавание отменено")
            var stopError: Throwable? = null
            try {
                engine.stop()
            } catch (t: Throwable) {
                stopError = t
                Log.w(TAG, "Stopping the live ASR stream failed", t)
            }
            val text = collector.text()
            val error = failure ?: stopError ?: collector.error
            releaseNativeResources()
            return when {
                text.isNotBlank() -> VoiceResult(text)
                error != null -> {
                    Log.w(TAG, "Live ASR produced no text: ${error.message}")
                    VoiceResult(null, "Не удалось распознать речь (ошибка движка). Попробуйте ещё раз.")
                }
                else -> VoiceResult(null, diagnosticMessage(audioDurationSeconds, sampleRate, hadError = false))
            }
        }

        /** Stops the stream and discards the result. No further callbacks are delivered. */
        fun abort() {
            if (!close()) return
            runCatching { engine.stop() }
            releaseNativeResources()
        }

        private fun close(): Boolean = synchronized(closeGuard) {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }

        private fun releaseNativeResources() {
            runCatching { engine.removeListener(collector) }
            runCatching { releaseLock() }
        }
    }

    /**
     * One streaming transcription attempt: start the stream, feed the whole recording in
     * chunks, force the final update with stop(), and collect line events from a listener.
     * The stream is stopped even when feeding throws, so the next attempt starts clean.
     */
    private fun runStreamingAttempt(
        engine: Transcriber,
        audio: WavDecoder.Audio,
        chunkSeconds: Double,
        updateInterval: Double,
        coroutineContext: CoroutineContext,
    ): AttemptResult {
        val collector = StreamingTranscriptCollector()
        engine.setUpdateInterval(updateInterval)
        engine.addListener(collector)

        var started = false
        var stopped = false
        var failure: Throwable? = null
        try {
            engine.start()
            started = true

            val chunkSamples = maxOf(1, (audio.sampleRate * chunkSeconds).toInt())
            var offset = 0
            while (offset < audio.samples.size) {
                coroutineContext.ensureActive()
                val end = minOf(offset + chunkSamples, audio.samples.size)
                engine.addAudio(audio.samples.copyOfRange(offset, end), audio.sampleRate)
                offset = end
            }
            engine.stop()
            stopped = true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failure = t
        } finally {
            // Leave the native stream clean for the next attempt, even if start/addAudio failed.
            if (!stopped) {
                runCatching { engine.stop() }
            }
            engine.removeListener(collector)
        }

        return AttemptResult(collector.text(), failure ?: collector.error)
    }

    /** Last-resort decode through the batch helper; kept for native builds where streams fail. */
    private fun runBatchAttempt(engine: Transcriber, audio: WavDecoder.Audio): AttemptResult {
        return try {
            val transcript = engine.transcribeWithoutStreaming(audio.samples, audio.sampleRate)
            AttemptResult(collectLineText(transcript.lines), null)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AttemptResult("", t)
        }
    }

    private fun collectLineText(lines: List<TranscriptLine>?): String {
        return (lines ?: emptyList()).asSequence()
            .map { it.text.orEmpty() }
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun diagnosticMessage(audio: WavDecoder.Audio, hadError: Boolean): String =
        diagnosticMessage(audio.durationSeconds, audio.sampleRate, hadError)

    private fun diagnosticMessage(durationSeconds: Float, sampleRate: Int, hadError: Boolean): String {
        val seconds = String.format(Locale.US, "%.1f", durationSeconds)
        val rate = if (sampleRate % 1000 == 0) {
            "${sampleRate / 1000} кГц"
        } else {
            String.format(Locale.US, "%.1f кГц", sampleRate / 1000.0)
        }
        return if (hadError) {
            "Не удалось распознать речь (запись $seconds с, $rate; ошибка движка). Попробуйте ещё раз."
        } else {
            "Речь не распознана (запись $seconds с, $rate; пустая расшифровка). Попробуйте ещё раз."
        }
    }

    private data class AttemptResult(val text: String, val error: Throwable?)

    /**
     * Collects the latest text per transcript line from [TranscriptEvent]s. Lines are joined
     * in start-time order; a later empty update never erases text that was already emitted.
     * [onTextChanged] is called (from the audio thread) whenever the collected text changes,
     * which is what makes the live partial transcript possible.
     */
    internal class StreamingTranscriptCollector(
        private val onTextChanged: ((String) -> Unit)? = null,
    ) : Consumer<TranscriptEvent> {

        private data class Line(val text: String, val startTime: Float)

        private val lines = LinkedHashMap<Long, Line>()
        private var lastNotifiedText = ""

        @Volatile
        var error: Throwable? = null
            private set

        /** True once the recognizer emitted any line, i.e. its VAD heard speech. */
        @Volatile
        var speechHeard: Boolean = false
            private set

        /** Number of finished transcript lines (one spoken utterance = one line). */
        @Volatile
        var completedLines: Int = 0
            private set

        @Synchronized
        override fun accept(event: TranscriptEvent) {
            when (event) {
                is TranscriptEvent.LineStarted -> {
                    speechHeard = true
                    record(event.line)
                }
                is TranscriptEvent.LineUpdated -> {
                    speechHeard = true
                    record(event.line)
                }
                is TranscriptEvent.LineTextChanged -> {
                    speechHeard = true
                    record(event.line)
                }
                is TranscriptEvent.LineCompleted -> {
                    speechHeard = true
                    completedLines += 1
                    record(event.line)
                }
                is TranscriptEvent.Error -> {
                    error = event.cause
                    return
                }
                else -> return
            }
            notifyIfTextChanged()
        }

        @Synchronized
        private fun record(line: TranscriptLine) {
            val incoming = line.text?.trim().orEmpty()
            val previous = lines[line.id]
            lines[line.id] = Line(
                text = incoming.ifEmpty { previous?.text.orEmpty() },
                startTime = line.startTime,
            )
        }

        @Synchronized
        private fun notifyIfTextChanged() {
            val callback = onTextChanged ?: return
            val current = text()
            if (current != lastNotifiedText) {
                lastNotifiedText = current
                callback(current)
            }
        }

        @Synchronized
        fun text(): String {
            return lines.values
                .sortedBy { it.startTime }
                .joinToString(" ") { it.text }
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }

    /**
     * Frees the native model and the memory it holds. Optional: the model lives for the process
     * lifetime otherwise. Safe to call while no transcription is in flight; waits for one.
     */
    suspend fun close() {
        withContext(Dispatchers.IO) {
            transcribeMutex.withLock {
                loadMutex.withLock {
                    transcriber?.close()
                    transcriber = null
                }
            }
        }
    }

    private suspend fun ensureLoaded(context: Context): Transcriber = loadMutex.withLock {
        transcriber?.takeIf { it.isLoaded }?.let { return@withLock it }
        transcriber?.close()
        transcriber = null

        var modelDir = extractModel(context)
        try {
            loadTranscriber(modelDir)
        } catch (first: Exception) {
            // A copy interrupted in a previous run can leave files with the right size but
            // corrupt content. Re-extracting once is cheap compared with failing the user.
            Log.w(TAG, "Model load failed; re-extracting bundled files once", first)
            deleteRecursively(modelDir)
            modelDir = extractModel(context)
            loadTranscriber(modelDir)
        }
    }

    private fun loadTranscriber(modelDir: File): Transcriber {
        val engine = Transcriber(TRANSCRIBER_OPTIONS)
        try {
            engine.loadFromFiles(modelDir.absolutePath, MODEL_ARCH)
        } catch (t: Throwable) {
            engine.close()
            throw t
        }
        transcriber = engine
        return engine
    }

    /**
     * Extracts the bundled model to `filesDir` once. Moonshine's `loadFromFiles` needs real
     * files (it memory-maps the `.ort` weights), and assets inside the APK are compressed, so
     * a one-time copy to private storage is required before the first transcription.
     */
    private fun extractModel(context: Context): File {
        val dir = File(context.filesDir, MODEL_ASSET_DIR)
        if (isExtractionComplete(dir)) return dir

        val assetNames = try {
            context.assets.list(MODEL_ASSET_DIR)?.toSet().orEmpty()
        } catch (e: IOException) {
            Log.e(TAG, "Cannot list model assets", e)
            emptySet()
        }
        val missing = MODEL_FILES.keys.filterNot { it in assetNames }
        if (missing.isNotEmpty()) {
            Log.e(TAG, "Bundled model is incomplete, missing: $missing")
            throw AsrException("Офлайн-модель не входит в сборку приложения")
        }

        val availableBytes = try {
            StatFs(context.filesDir.absolutePath).availableBytes
        } catch (e: Exception) {
            Log.w(TAG, "Cannot check free space", e)
            Long.MAX_VALUE
        }
        if (availableBytes < TOTAL_MODEL_BYTES + EXTRACTION_MARGIN_BYTES) {
            throw AsrException("Не хватает места для офлайн-модели (нужно около 44 МБ)")
        }

        deleteRecursively(dir)
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw AsrException("Не удалось подготовить офлайн-модель")
        }

        for ((name, expectedSize) in MODEL_FILES) {
            val target = File(dir, name)
            val part = File(dir, "$name.part")
            try {
                context.assets.open("$MODEL_ASSET_DIR/$name").use { input ->
                    part.outputStream().buffered(256 * 1024).use { output ->
                        input.copyTo(output, 256 * 1024)
                    }
                }
                if (part.length() != expectedSize) {
                    throw AsrException("Файл модели $name повреждён")
                }
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
            } catch (e: IOException) {
                part.delete()
                Log.e(TAG, "Cannot extract model file $name", e)
                throw AsrException("Не удалось подготовить офлайн-модель")
            }
        }

        try {
            File(dir, ".model-version").writeText(MODEL_VERSION)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot write model version marker", e)
        }
        Log.i(TAG, "Extracted ${TOTAL_MODEL_BYTES / (1024 * 1024)} MiB ASR model to $dir")
        return dir
    }

    private fun isExtractionComplete(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val marker = File(dir, ".model-version")
        if (!marker.isFile) return false
        val version = try {
            marker.readText().trim()
        } catch (e: IOException) {
            return false
        }
        if (version != MODEL_VERSION) return false
        return MODEL_FILES.all { (name, expectedSize) ->
            File(dir, name).length() == expectedSize
        }
    }

    private fun hasSupportedAbi(): Boolean {
        val abis = Build.SUPPORTED_ABIS
        return abis.any { it in SUPPORTED_ABIS }
    }

    private fun hasBundledModel(context: Context): Boolean {
        return try {
            val names = context.assets.list(MODEL_ASSET_DIR)?.toSet().orEmpty()
            MODEL_FILES.keys.all { it in names }
        } catch (e: IOException) {
            Log.e(TAG, "Cannot list model assets", e)
            false
        }
    }

    private fun sanitizeKeyterms(keyterms: List<String>): List<String> {
        return keyterms.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { ',' !in it }
            .distinct()
            .take(50)
            .toList()
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        file.listFiles()?.forEach { child -> deleteRecursively(child) }
        if (!file.delete()) Log.w(TAG, "Cannot delete $file")
    }

    /** Internal failure with a message that is safe to show to the user. */
    internal class AsrException(message: String) : Exception(message) {
        /** The message is written for the learner, so the UI can show it as-is. */
        val userMessage: String get() = message ?: "Офлайн-распознавание недоступно"
    }
}
