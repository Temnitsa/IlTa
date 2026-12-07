# Offline speech recognition (ASR)

IlTa can check a short **spoken** answer fully offline: the APK bundles the
[Moonshine Voice](https://github.com/moonshine-ai/moonshine) Tiny Streaming English model and
transcribes a WAV recording of the answer, biased toward the expected word.

No network access, no model download, and no Google/cloud speech service is involved. The
recording is processed in-process by ONNX Runtime.

## Public API

Package: `com.iltatrainer.app.asr`.

### `MoonshineVoiceLauncher` — what the cards UI should use

Implements the existing `com.iltatrainer.app.ui.VoiceAnswerLauncher` interface:

```kotlin
class MoonshineVoiceLauncher(context: Context) : VoiceAnswerLauncher {
    override val isAvailable: Boolean
    override fun startListening(
        keyterms: List<String>,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    )
    override fun cancel()

    companion object {
        fun create(context: Context): VoiceAnswerLauncher
        fun from(context: Context): VoiceAnswerLauncher   // alias
    }
}
```

`startListening` records a 16 kHz mono PCM16 answer with `AudioRecord` into a temporary WAV in
`context.cacheDir`, auto-stops after ~1.2 s of **silence following detected speech** (RMS
threshold 0.008, median of three 20 ms windows), or 10 s maximum, then calls
`AsrEngine.transcribe` with the supplied key terms. It never auto-stops before 900 ms of audio;
if no speech is detected the hard 10 s cap ends the recording. `onResult`/`onError` are delivered
on the main thread and the temporary file is always deleted.
`cancel()` stops the recording or cancels the pending recognition without invoking a callback.
If `RECORD_AUDIO` was revoked, `onError` receives a Russian message instead of a
`SecurityException` crash.

### `AsrEngine` — lower-level WAV API

Use this only if the UI already has its own WAV file (the launcher covers the normal path):

```kotlin
data class VoiceResult(
    val text: String?,          // recognized answer on success, null on failure
    val error: String? = null,  // short Russian message suitable for the UI
) {
    val isSuccess: Boolean
}

object AsrEngine {
    fun isAvailable(context: Context): Boolean
    suspend fun transcribe(
        context: Context,
        wavFile: File,
        keyterms: List<String> = emptyList(),
    ): VoiceResult
    suspend fun transcribeWav(...): VoiceResult   // alias, same behavior
    suspend fun close()
}
```

`transcribe` and `close` are `suspend` and do all blocking work on `Dispatchers.IO`; they are safe
to call from a Compose coroutine. Transcriptions are serialized internally, so two cards cannot
corrupt the native state.

`isAvailable` is cheap and cached. It returns `false` on a device whose ABI has no Moonshine native
library (32-bit x86) or if the model assets are missing from the build. Use it to hide the
microphone button gracefully.

#### Streaming decoder

The bundled model is a **streaming** architecture. `transcribe` therefore drives the SDK's
streaming API rather than the one-shot helper:

1. `Transcriber.setKeyterms(list)` — bias toward the expected answer.
2. `Transcriber.start()` — reset the default stream and its transcript.
3. `Transcriber.addAudio(floatArray, sampleRate)` — feed the decoded WAV in 100 ms chunks
   (~1600 samples at 16 kHz); Moonshine runs its own VAD and emits interim line events.
4. `Transcriber.stop()` — force the final decode of the trailing segment.
5. A `java.util.function.Consumer<TranscriptEvent>` added with `addListener(...)` collects
   `LineStarted` / `LineUpdated` / `LineTextChanged` / `LineCompleted` text per line id; lines
   are joined in start-time order and whitespace-normalized.

If the first pass returns no text, `transcribe` retries once with 200 ms chunks and a 0.45 s
update interval. Only if both streaming passes are empty does it try the batch
`transcribeWithoutStreaming(...)` helper as a last resort (some native builds differ); if that
fails too, the error message reports duration, sample rate and whether the failure was an
exception or an empty transcript. The model is loaded with `vad_threshold=0.35` (default 0.5)
so quiet card answers still produce a speech segment.

### UI call

```kotlin
val expected = question.answer.orEmpty()          // e.g. "above"
val launcher = remember { MoonshineVoiceLauncher.create(context) }

if (launcher.isAvailable) {
    launcher.startListening(
        keyterms = listOf(expected),
        onResult = { transcript -> checkAnswer(transcript) },   // AnswerChecker.normalize(...)
        onError = { message -> showError(message) },
    )
}
// when leaving the screen or tapping the mic again: launcher.cancel()
```

The same flow through the lower-level API:

```kotlin
val result = AsrEngine.transcribe(context, wavFile, keyterms = listOf(expected))
if (result.isSuccess) checkAnswer(result.text!!) else showError(result.error)
```


### Recording requirements

`MoonshineVoiceLauncher` handles recording; the constraints below matter if you build a WAV
yourself. Record with `AudioRecord` (not `MediaRecorder`, which cannot produce WAV) and write a
standard RIFF/WAVE file:

| Property | Recommendation | Accepted by the decoder |
| --- | --- | --- |
| Sample rate | **16 000 Hz** | 8 000–192 000 Hz; the native VAD resamples to 16 kHz |
| Channels | **1 (mono)** | 1–8; extra channels are averaged to mono |
| Encoding | **PCM 16-bit signed little-endian** | PCM 8/16/24/32-bit and IEEE float32 |

Limits: 0.15 s minimum, 60 s maximum, 64 MiB file. A typical card answer (1–4 s) is well below
these. `AudioRecord` must be granted `android.permission.RECORD_AUDIO` at runtime; the manifest
already declares it, and the `<uses-feature android:name="android.hardware.microphone"
android:required="false">` entry keeps the app installable on devices without a mic.

### Key terms

Pass the expected answer as a key term so the decoder prefers it over acoustically similar words
(for example `above` vs `a boat`, or `through` vs `threw`). The list is replaced on every call,
so there is no stale bias between cards. Terms containing commas are ignored (the SDK uses commas
as its internal separator), and the list is capped at 50 terms. `keyterms = emptyList()` disables
the bias.

## Bundled model

| | |
| --- | --- |
| Model | Moonshine **Tiny Streaming English**, quantized `quantized_26_11_02` |
| HF source | `moonshine-ai/moonshine-voice-assets/model/tiny-streaming-en/quantized_26_11_02/` |
| Architecture | `MOONSHINE_MODEL_ARCH_TINY_STREAMING` (`2`) |
| Library | `ai.moonshine:moonshine-voice:0.1.6` (AAR, minSdk 26) |
| Asset root | `app/src/main/assets/moonshine/tiny-streaming-en/` |
| Total model size | **45 398 523 bytes (43.3 MiB / 45.4 MB)** |

Files (all required; the loader also prefers the split frontend, which is what is bundled):

| File | Bytes | Purpose |
| --- | ---: | --- |
| `decoder_kv.ort` | 32 748 720 | KV-cached decoder |
| `encoder.ort` | 7 675 392 | Audio encoder |
| `frontend.weights.ort` | 2 093 416 | Frontend weights (split frontend) |
| `adapter.ort` | 1 319 616 | Encoder/decoder adapter |
| `cross_kv.ort` | 1 287 504 | Cross-attention KV cache |
| `tokenizer.bin` | 249 974 | SentencePiece-style BPE tokenizer |
| `frontend.model.ort` | 23 392 | Frontend graph (split frontend) |
| `streaming_config.json` | 509 | Streaming dimensions / state shapes |

> **Keep the model revision aligned with the pinned SDK.** `ai.moonshine:moonshine-voice:0.1.6`
> feeds the encoder with a single `features` input and reads a single `encoded` output. The newer
> `quantized_26_11_07` release replaced `encoder.ort` with a cache-based encoder that also expects
> `cache` / `cache_valid` inputs; 0.1.6 does not feed them, so ONNX Runtime aborts with
> `Missing Input: cache` in `node_select_5/GatherSliceToSplitFusion` and every transcription fails
> with "ошибка движка". `quantized_26_11_02` is the revision the 0.1.6 catalog pins. When upgrading
> the AAR, re-check the encoder I/O first (`strings encoder.ort | grep -E '^(features|encoded|cache)$'`).
> The app keeps these sizes in `AsrEngine.MODEL_FILES`; extraction rejects a file whose size differs.

Deliberately not bundled: `decoder_kv_with_attention.ort` (32.7 MB) is only needed for word-level
timestamps and `frontend.ort` is the pre-split single-file frontend; the engine prefers
`frontend.model.ort` + `frontend.weights.ort`, so neither is needed for text-only answers.

### How the model is loaded

Moonshine's streaming loader memory-maps `.ort` files from a directory
(`Transcriber.loadFromFiles(path, modelArch)`), and APK assets are compressed, so the model is
extracted once into private storage:

```
context.filesDir/moonshine/tiny-streaming-en/
    encoder.ort, decoder_kv.ort, ..., streaming_config.json
    .model-version          # marker; bump MODEL_VERSION in AsrEngine.kt if files change
```

* Extraction happens on the first `transcribe()` call, on `Dispatchers.IO`.
* It needs **~44 MB of free internal storage** in addition to the APK; if space is insufficient
  `transcribe` returns a Russian "not enough space" error instead of failing.
* Subsequent calls reuse the extracted copy (the marker and exact per-file sizes are checked).
* If extraction is interrupted or the copy is corrupt, a failed model load triggers one clean
  re-extraction.
* The native `Transcriber` is created once and kept for the process lifetime. `close()` frees it
  (optional; the process exit does the same).

The APK keeps assets compressed to limit download size; first-run extraction of ~45 MB is a
one-time cost. Model load itself takes a moment on first use; do not call `transcribe` from a
main-thread blocking context.

## Licence

* **Moonshine Voice library** (`ai.moonshine:moonshine-voice:0.1.6`): MIT (Maven POM).
* **English speech-to-text model files**: MIT. The
  [model asset repository](https://huggingface.co/moonshine-ai/moonshine-voice-assets) states that
  English speech-to-text models are MIT-licensed; other-language models are under a different,
  non-commercial licence and are **not** bundled here.
* ONNX Runtime and other transitive AndroidX/Material dependencies keep their own licences.

The model files are redistributed inside the APK under those MIT terms. Keep this document and
the upstream licence notices with the source distribution.

## APK / size impact

* Model files: 45.4 MB uncompressed, stored compressed in the APK (the eight assets occupy
  ~39 MB in the compressed APK).
* Moonshine AAR native libraries: 49,514,108 bytes uncompressed for `arm64-v8a` +
  `armeabi-v7a` + `x86_64` (stored uncompressed in the APK so Android can load them directly).
* Transitive runtime dependencies kept: AppCompat + Material (needed by the AAR's public
  signatures). The unused model-download path (`androidx.work` / OkHttp) is excluded in
  `app/build.gradle.kts`, so WorkManager's boot/foreground-service permissions and
  components are not merged into the app.
* **Measured `debug` APK: 114,521,364 bytes (109.2 MiB)** at
  `app/build/outputs/apk/debug/app-debug.apk`; **release APK: 103,053,545 bytes (98.3 MiB)** at
  `app/build/outputs/apk/release/app-release.apk` (same assets, minify disabled; the debug
  variant also carries Compose UI tooling).

For a single APK this is expected: every device gets all three ABIs. A Play App Bundle or ABI
splits deliver roughly one third of the native libraries per device; dropping `armeabi-v7a`
also helps. Do **not** remove model files individually — the streaming loader requires the whole
set.

## Verification performed

* `./scripts/gradle.sh :app:testDebugUnitTest` — all JVM tests pass, including
  `AsrModelAssetsTest`, which pins the bundled asset sizes and the SDK-compatible encoder
  SHA-256 (the guard for the 3.8.0 regression described above).
* `./scripts/gradle.sh :app:connectedDebugAndroidTest` on an Android 10 (API 29) `arm64-v8a`
  emulator — **runtime transcription verified on-device**:
  * `AsrEngineInstrumentedTest` — model extraction (43 MiB), native load and streaming decode
    of a spoken sentence produced `"It was the best of times, it was the worst of times."`;
    a single spoken word (`"above"`, key term `above`) produced `"above."`; `isAvailable()` is
    true and `transcribe` returns success/failure results instead of throwing.
  * `MoonshineVoiceLauncherInstrumentedTest` — the launcher opens `AudioRecord`, records, writes
    the WAV and reports exactly one main-thread callback. On the silent CI emulator microphone
    the verdict is either the "Речь не распознана" message or a one-word hallucination from the
    silence; either way the record → WAV → ASR chain ran end to end without the generic
    "Не удалось записать ответ" error. (The real microphone can only be exercised on hardware.)
  * With the `quantized_26_11_07` encoder the same tests failed with
    `Failed to encode: Missing Input: cache`; after switching to `quantized_26_11_02` they pass.
* Released APK check: `IlTa-v3.8.0-release.apk` bundles the incompatible encoder
  (SHA-256 `1d54417b…`), `IlTa-v3.8.1-release.apk` bundles the pinned one (`617e403b…`). Installing
  3.8.1 over 3.8.0 keeps app data and re-extracts the model on the first voice answer
  (the extraction marker changed), after which the streaming decode runs without ONNX errors.
* `./scripts/gradle.sh :app:assembleDebug` — success. APK contains all 8 model assets under
  `assets/moonshine/tiny-streaming-en/`.
* `./scripts/gradle.sh :app:assembleRelease` — success, including `lintVitalRelease`. Release APK
  also contains all 8 model assets and the arm64/armv7/x86_64 Moonshine libraries.
* `aapt2 dump badging` — package `com.iltatrainer.app`, `RECORD_AUDIO` present, microphone
  declared as not required.
* Native `.so` files were checked for 16 KB ELF `PT_LOAD` alignment (all `arm64-v8a` Moonshine
  libraries are aligned to `0x4000`), so Android 15 16 KB-page devices are supported.
* A throwaway JVM unit test exercised `WavDecoder` (PCM16 mono, stereo mix-down, float32, extra
  `JUNK` chunk, non-WAV rejection): 5/5 passed.
* The microphone itself can only be exercised on real hardware; the emulator returns silence.
  Recording quality (AGC/noise suppression of `VOICE_RECOGNITION`) and the 1.2 s silence
  auto-stop therefore remain verified structurally plus by the silent-mic end-to-end test.

## Caveats

* Only English is supported by the bundled model. IlTa's UI is Russian, but the answers being
  spoken are English prepositions/words, which matches the model.
* 32-bit x86 devices are not supported by the AAR (no `x86` `.so`); `arm64-v8a`, `armeabi-v7a`
  and `x86_64` are.
* First transcription waits for model extraction + native load; show a small progress state in
  the UI rather than assuming instant results.
* The engine expects a file, not a byte array; write the WAV header correctly (RIFF, fmt, data).
  `WavDecoder` tolerates extra chunks (`LIST`, `JUNK`) and streamed `0xFFFFFFFF` data sizes.
* `VoiceResult.error` is user-facing Russian with a short diagnostic parenthetical: recording
  duration, sample rate, and whether the transcript was empty or the engine raised an error.
  The full exception/stack is logged under the `AsrEngine` logcat tag.
* `MoonshineVoiceLauncher` is stateless between sessions and holds a process-wide coroutine
  scope; call `cancel()` when leaving the cards screen. It does not request the permission
  itself — the cards UI keeps its existing `RECORD_AUDIO` request.
* The first streaming pass is 0.1 s chunks; if it is empty, a 0.2 s-chunk pass runs before the
  legacy batch fallback. This costs a couple of seconds only when recognition fails.
* Minification is currently disabled (`isMinifyEnabled = false`). If R8 is enabled later, keep
  `ai.moonshine.voice.**` (JNI callbacks and native method names) or ASR will fail at link time.
* On a device where the mic is already in use, `AudioRecord` initialization or `read` fails and
  the UI receives the Russian "Не удалось записать ответ" message.
