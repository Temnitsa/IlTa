# Offline speech recognition (ASR)

IlTa can check a short **spoken** answer fully offline: the APK bundles the
[Moonshine Voice](https://github.com/moonshine-ai/moonshine) Tiny Streaming English model and
streams the microphone audio into it while the learner speaks, biased toward the expected word.

The words appear in the answer field as they are recognized, and the answer is finished about a
second after the speaker stops talking — not after a fixed recording cap. No network access, no
model download, and no Google/cloud speech service is involved; audio is processed in-process by
ONNX Runtime.

## Public API

Package: `com.iltatrainer.app.asr`; the UI-facing interface is
`com.iltatrainer.app.ui.VoiceAnswerLauncher`:

```kotlin
enum class VoiceInputState { PREPARING, LISTENING, RECOGNIZING, IDLE }

interface VoiceAnswerLauncher {
    val isAvailable: Boolean
    fun prewarm()
    fun startListening(
        keyterms: List<String>,
        onState: (VoiceInputState) -> Unit,
        onPartial: (transcript: String) -> Unit,
        onResult: (transcript: String) -> Unit,
        onError: (message: String) -> Unit,
    )
    fun stopListening()
    fun cancel()
}
```

### `MoonshineVoiceLauncher` — what the cards UI uses

```kotlin
class MoonshineVoiceLauncher(context: Context) : VoiceAnswerLauncher { ... }

companion object {
    fun create(context: Context): VoiceAnswerLauncher
    fun from(context: Context): VoiceAnswerLauncher   // alias
}
```

`prewarm()` loads (and on first use extracts) the model in the background while the learner reads
the card, so the first held press does not wait for the 43 MiB extraction.

`startListening(...)` opens `AudioRecord` (16 kHz mono PCM16, with `VOICE_RECOGNITION` → `MIC` →
`DEFAULT` source and 16 kHz → 44.1 kHz → 48 kHz fallbacks for unusual devices), prepares a live
`AsrEngine` session, and streams 20 ms chunks into it:

* `onState(PREPARING)` while the model is still loading;
* `onState(LISTENING)` when recording starts, followed by `onPartial(...)` a few times per second
  with the words recognized so far (the cards screen shows them in the answer field);
* `onState(RECOGNIZING)` after recording ends;
* exactly one `onResult(transcript)` or `onError(message)` after that, then `onState(IDLE)`.

Recording ends when the answer is complete: after ~0.9 s of silence relative to the measured
room-noise floor and to the loudest part of the utterance, or as soon as the recognizer's own VAD
completes the transcript line. If nothing speech-like is heard, the attempt ends after 6 s with
"Не слышу вас" instead of waiting for the 10 s cap. The energy-based endpointing is described in
[End of speech](#end-of-speech-endpointing).

The recognizer's transcript is the authority on whether an answer was spoken: if the model heard
the expected word but the energy detector did not confirm it (quiet or aggressively processed
microphones), the transcript is accepted as long as the captured signal is above digital
silence. This prevents a valid answer from being discarded when the mic button is released.
If recognizing still fails after the learner saw partial text, the partial transcript is kept in
the answer field so it can be corrected by hand.

`stopListening()` ends the recording and starts the final recognition (the cards screen calls it
when the learner releases the microphone button: press-and-hold). `cancel()` aborts without
callbacks, e.g. when leaving the screen. A press shorter than the model preparation, or a quick
tap that never recorded speech, ends silently. All callbacks are delivered on the main thread;
if `RECORD_AUDIO` was revoked, `onError` receives a Russian message instead of crashing.

### `AsrEngine` — lower-level API

```kotlin
data class VoiceResult(
    val text: String?,          // recognized answer on success, null on failure
    val error: String? = null,  // short Russian message suitable for the UI
) {
    val isSuccess: Boolean
}

object AsrEngine {
    fun isAvailable(context: Context): Boolean
    suspend fun prewarm(context: Context)

    // Live session used by the launcher: feed audio while recording, get partial text.
    suspend fun startLiveSession(
        context: Context,
        keyterms: List<String>,
        onPartialText: (String) -> Unit,
    ): LiveSession
    class LiveSession {
        val speechHeard: Boolean      // the model's VAD heard something
        val finishedLines: Int        // completed transcript lines (one utterance = one line)
        val partialText: String
        fun addAudio(samples: FloatArray, sampleRate: Int)
        fun finish(audioDurationSeconds: Float, sampleRate: Int): VoiceResult
        fun abort()
    }

    // One-shot WAV transcription (tests, imports, callers that already have a file).
    suspend fun transcribe(context: Context, wavFile: File, keyterms: List<String> = emptyList()): VoiceResult
    suspend fun transcribeWav(...): VoiceResult   // alias
    suspend fun close()
}
```

All methods are `suspend` (or run on the caller's recording thread) and do blocking native work on
`Dispatchers.IO`. Native access is serialized: a live session holds the engine until `finish()` or
`abort()`, so a batch `transcribe` cannot corrupt it.

`isAvailable` is cheap and cached. It returns `false` on a device whose ABI has no Moonshine native
library (32-bit x86) or if the model assets are missing from the build. Use it to hide the
microphone button gracefully.

#### Streaming decoder and key-term bias

The bundled model is a **streaming** architecture, driven through the SDK's streaming API:

1. `Transcriber.setKeyterms(list)` — bias toward the expected answer.
2. `Transcriber.start()` — reset the default stream and its transcript.
3. `Transcriber.addAudio(floatArray, sampleRate)` on every 20 ms microphone chunk. Moonshine runs
   its own VAD and emits interim line events as decode passes become due (every 0.25 s in a live
   session).
4. `Transcriber.stop()` — force the final decode of the trailing segment.
5. A `java.util.function.Consumer<TranscriptEvent>` added with `addListener(...)` collects
   `LineStarted` / `LineUpdated` / `LineTextChanged` / `LineCompleted` text per line id; lines are
   joined in start-time order and whitespace-normalized, and the changed text is passed to the UI
   for the live field.

The model is loaded with `vad_threshold=0.35` (default 0.5) so quiet answers still produce a
speech segment, and with `keyterm_boost=8.0` instead of the default 2.0. The stronger boost is
required because the cards ask for one word in isolation: "know" and "no" (or "write" and
"right") are acoustically identical, and only the bias can pick the expected spelling. Probes with
unrelated speech and prose show that the boost does not force the expected word into other audio.

`transcribe` (the WAV path) additionally retries once with 200 ms chunks and a 0.45 s update
interval; only if both streaming passes are empty does it try the batch
`transcribeWithoutStreaming(...)` helper as a last resort. If that fails too, the error message
reports duration, sample rate and whether the failure was an exception or an empty transcript.

### UI call

```kotlin
val launcher = remember { MoonshineVoiceLauncher.create(context) }
if (launcher.isAvailable) {
    launcher.startListening(
        keyterms = listOf(card.word.lemma) + card.word.forms,
        onState = { state -> voiceState = state },
        onPartial = { text -> liveText = text },      // shown in the answer field
        onResult = { transcript -> checkAnswer(transcript) },
        onError = { message -> showError(message) },
    )
}
// holding the mic button: startListening() on press, stopListening() on release
// leaving the screen: launcher.cancel()
```

`VocabularyAnswer.checkSpoken` is deliberately more forgiving than the written checker: it accepts
homophones ("no" for "know"), repeated or filler-wrapped answers ("above above", "it is above") and
one small recognition slip on longer words.

### End of speech (endpointing)

`SpeechEndpointer` receives 20 ms RMS frames while recording and decides when the answer is over.
Thresholds are **relative**, not fixed dBFS values:

* the noise floor is the median of the last second of smoothed levels (capped at 0.2 so very loud
  rooms cannot push the threshold out of reach);
* speech starts after three consecutive frames above `max(0.006, 2.5 x noiseFloor)`;
* speech ends after 0.9 s below `max(0.006, 2.2 x noiseFloor, 0.2 x loudestLevel)`;
* no speech at all ends the attempt after 6 s, and the hard cap is 10 s.

This matters on real hardware: a phone microphone always has a noise floor (and voice-recognition
sources often amplify it with AGC), so the old fixed `0.008` threshold never fired in a normally
noisy room. The recorder then ran until the 10 s cap, which is why every spoken answer took about
ten seconds to be counted. The median/noise-relative thresholds plus the recognizer's own
line-completion signal end the recording roughly one second after the last word.

### Recording requirements

`MoonshineVoiceLauncher` handles the microphone and feeds the recognizer directly; the constraints
below matter if you go through the WAV API (`AsrEngine.transcribe`). Record with `AudioRecord`
(not `MediaRecorder`, which cannot produce WAV) and write a standard RIFF/WAVE file:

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
* **Measured `debug` APK: 107,458,694 bytes (102.5 MiB)** at
  `app/build/outputs/apk/debug/app-debug.apk`; **release APK: 103,069,929 bytes (98.3 MiB)** at
  `app/build/outputs/apk/release/app-release.apk` (same assets, minify disabled; the debug
  variant also carries Compose UI tooling).

For a single APK this is expected: every device gets all three ABIs. A Play App Bundle or ABI
splits deliver roughly one third of the native libraries per device; dropping `armeabi-v7a`
also helps. Do **not** remove model files individually — the streaming loader requires the whole
set.

## Verification performed

* `./scripts/gradle.sh :app:testDebugUnitTest` — all JVM tests pass, including
  `SpeechEndpointerTest` (8 cases: quiet room, noisy room, quiet speaker, noise only, hard cap,
  click rejection), `AsrModelAssetsTest` (asset sizes + SDK-compatible encoder SHA-256) and
  `VocabularyAnswerTest` (homophone, filler and repeat tolerance for spoken answers).
* `./scripts/gradle.sh :app:connectedDebugAndroidTest` on an Android 10 (API 29) `arm64-v8a`
  emulator — **runtime transcription and live streaming verified on-device**:
  * `AsrEngineInstrumentedTest` — model extraction (43 MiB), native load and streaming decode of a
    spoken sentence produced `"It was the best of times, it was the worst of times."`; a single
    spoken word (`"above"`, key term `above`) produced `"above."`; the same word through the
    **live session** produced partials
    (`"It was"`, `"It was the best."`, … `"It was the best of times, it was the worst of times."`)
    and the final transcript; a cleanly spoken `"know"` — acoustically identical to `"no"` — is
    spelled `"know"` thanks to the key-term bias.
  * `MoonshineVoiceLauncherInstrumentedTest` — the launcher opens `AudioRecord`, streams audio
    into the recognizer and reports exactly one main-thread callback. On the silent CI emulator
    microphone it ends with "Не слышу вас" in under 9 s (the old implementation always burned the
    10 s recording cap), never misreporting the recognizer's silence hallucination as an answer.
  * End-to-end through the real cards UI on the emulator with audio injected into the emulator
    microphone (gRPC `injectAudio`): holding 🎤 with a noisy recording (`"know"`, room-noise floor
    well above the old fixed threshold) stopped the recording 0.9 s after the word, marked the
    card "≈ Почти" for the homophone transcript `"No."`, and the whole press-to-verdict was about
    3 s. The previous 3.8.1 build needed **11 s** for the same recording.
  * With the `quantized_26_11_07` encoder the same engine tests failed with
    `Failed to encode: Missing Input: cache`; after switching to `quantized_26_11_02` they pass.
* 3.8.3 follow-up fixes (checked on the emulator with injected audio and through the real UI):
  * releasing the microphone button right after a word keeps the answer: the transcript is
    recognized and the card is marked, instead of the live text disappearing with a false
    "Не слышу";
  * a transcript the recognizer heard is accepted when the energy detector misses quiet capture
    (guarded by digital-silence rejection, so a muted microphone still reports "Не слышу");
  * the cards screen no longer shows an instructional hint line and uses a flat vector
    microphone icon instead of the colour emoji.
* Released APK check: `IlTa-v3.8.0-release.apk` bundles the incompatible encoder
  (SHA-256 `1d54417b…`); the 3.8.1 release bundles the pinned one (`617e403b…`). Installing a newer
  build over an older one keeps app data and re-extracts the model on the first voice answer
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
* The microphone itself can only be exercised on real hardware; the emulator microphone was fed
  with a recorded/ synthesized WAV via its gRPC API. Real-device AGC/noise behaviour and the
  `VOICE_RECOGNITION` source still deserve a hardware check.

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
* `MoonshineVoiceLauncher` holds a process-wide coroutine scope; call `cancel()` when leaving the
  cards screen (the cards screen does this in `DisposableEffect`). It does not request the
  permission itself — the cards UI owns the `RECORD_AUDIO` request.
* The model is loaded once per process with `vad_threshold=0.35` and `keyterm_boost=8.0`; key
  terms themselves are replaced for every card. A future SDK/model upgrade should re-check both
  values — the bias strength is model-specific.
* Energy-based endpointing assumes the answer is a short utterance. If a learner speaks
  continuously without a pause, the 10 s cap still ends the recording; if they speak very quietly
  in a loud room, the attempt may end with "Не слышу" and they retry.
* Homophone tolerance in `VocabularyAnswer.checkSpoken` is a curated list, not a pronunciation
  dictionary: it covers common English homophones used in the word pack, so an unusual ASR
  spelling of a rare word can still be marked wrong.
* Minification is currently disabled (`isMinifyEnabled = false`). If R8 is enabled later, keep
  `ai.moonshine.voice.**` (JNI callbacks and native method names) or ASR will fail at link time.
* On a device where the mic is already in use, `AudioRecord` initialization or `read` fails; all
  source/rate fallbacks are tried first, then the UI receives the Russian "Не удалось записать
  ответ" message.
