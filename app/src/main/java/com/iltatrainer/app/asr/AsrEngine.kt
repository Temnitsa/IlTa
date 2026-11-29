package com.iltatrainer.app.asr

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.Log
import ai.moonshine.voice.JNI as MoonshineJni
import ai.moonshine.voice.Transcriber
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
     */
    private const val MODEL_VERSION = "tiny-streaming-en/quantized_26_11_07/v1"

    private const val MIN_AUDIO_SECONDS = 0.15f
    private const val EXTRACTION_MARGIN_BYTES = 4L * 1024L * 1024L

    /**
     * Exact files (and uncompressed sizes) the Moonshine streaming loader expects in the model
     * directory. `frontend.model.ort` + `frontend.weights.ort` are the split frontend the
     * loader prefers; the optional attention decoder for word timestamps is deliberately not
     * bundled because the cards UI only needs the final text.
     */
    private val MODEL_FILES: Map<String, Long> = linkedMapOf(
        "streaming_config.json" to 509L,
        "tokenizer.bin" to 249_974L,
        "frontend.model.ort" to 23_392L,
        "frontend.weights.ort" to 2_093_416L,
        "encoder.ort" to 7_674_856L,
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

        try {
            val audio = WavDecoder.decode(wavFile)
            if (audio.samples.size < audio.sampleRate * MIN_AUDIO_SECONDS) {
                return@withContext VoiceResult(null, "Запись слишком короткая")
            }
            val engine = ensureLoaded(context.applicationContext)

            transcribeMutex.withLock {
                if (!engine.isLoaded) {
                    return@withLock VoiceResult(null, "Распознавание речи остановлено")
                }
                engine.setKeyterms(sanitizeKeyterms(keyterms))
                val transcript = engine.transcribeWithoutStreaming(audio.samples, audio.sampleRate)
                val text = (transcript.lines ?: emptyList()).asSequence()
                    .map { it.text.orEmpty() }
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .replace(Regex("\\s+"), " ")
                    .trim()

                if (text.isEmpty()) {
                    VoiceResult(null, "Речь не распознана, попробуйте ещё раз")
                } else {
                    VoiceResult(text)
                }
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
            Log.e(TAG, "transcribe failed", e)
            val nativeFailure = e.cause is UnsatisfiedLinkError
            val message = if (nativeFailure) {
                "Офлайн-распознавание недоступно на этом устройстве"
            } else {
                "Не удалось распознать речь"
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
        val engine = Transcriber()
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
    private class AsrException(message: String) : Exception(message)
}
