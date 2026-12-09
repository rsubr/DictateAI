# STT wiring map (for adding a second, streaming engine: NVIDIA parakeet_realtime_eou_120m via ONNX)

Generated 2026-12-10 on branch `stage/4-agp8-compose-bom`. Read-only investigation; no source modified. Uncommitted dependency-bump changes
(compileSdk 36, AGP 8.13.2, Compose BOM 2026.03.01, Gradle 8.14.6) were left alone. Source root: `app/src/main/java/com/voiceclean/app/`.

## 1. Where Whisper is called

| Layer | File | Role |
|---|---|---|
| Native (C++) | `app/src/main/cpp/core/whisper_core.{h,cpp}` | `vc_whisper_load/transcribe/free`, wraps whisper.cpp v1.9.5 |
| JNI | `app/src/main/cpp/voiceclean_jni.cpp` | `Java_..._NativeBridge_whisperLoad/whisperTranscribe/whisperTimings/whisperFree` |
| Kotlin JNI facade | `NativeBridge.kt` | `external fun whisperLoad(path, flashAttn)`, `whisperTranscribe(handle, pcm, threads, beam, audioCtx, partial, initialPrompt): String`; also `initBackends(nativeLibDir)` for ggml CPU variants |
| Engine | `stt/WhisperEngine.kt` | `WhisperEngine : SttEngine`. Tunables: threads, beam, flashMode, audio_ctx. Flash-attn benchmark (prefs `stt_bench`), warm-up decode, RW lock around handle |
| Wrapper | `stt/WhisperEngine.kt` (bottom) `FallbackSttEngine(primary, fallback)` | Uses real engine once a load succeeded, otherwise `FakeSttEngine`. Has Whisper-specific pass-throughs (`threads`, `flashMode`, `whisper`) |
| Streaming | `stt/StreamingTranscriber.kt` | Sliding-window two-tier streaming on top of the non-streaming engine; the ONLY place that calls `engine.transcribe` (line ~209) |
| Post-filter | `stt/HallucinationFilter.kt` | Whisper-specific ("you"/"Thank you" on silence) |
| Lifecycle | `di/EngineProvider.kt` `RealEngineProvider` | load/unload/idle-release, EngineState flow |
| Wiring | `di/AppContainer.kt` | `sttEngine = FallbackSttEngine(WhisperEngine(appContext), FakeSttEngine())` |
| Consumer | `ui/HomeViewModel.kt` ~L125-190 | `StreamingTranscriber(container.sttEngine, EnergyVad())` |
| Diagnostics | `diag/Diagnostics.kt` L87-115 | casts `container.sttEngine as? FallbackSttEngine` -> `.whisper` for benchmark/flash UI |

## 2. Existing abstraction

`stt/SttEngine.kt` already defines an interface, but it is **batch-oriented**:
```kotlin
data class DecodeOpts(val partial: Boolean = false, val beam: Int = 0)
interface SttEngine {
    suspend fun load(path: String)
    fun transcribe(pcm: FloatArray, prompt: String?): String
    fun transcribe(pcm: FloatArray, prompt: String?, opts: DecodeOpts): String = transcribe(pcm, prompt)
    suspend fun awaitReady() {}
    fun unload()
}
```
Plus `FakeSttEngine`. The interface takes a whole window and returns the full text; `prompt` and `DecodeOpts.beam/partial` are Whisper concepts.
A cache-aware streaming RNNT/EOU model (Parakeet realtime EOU) wants incremental chunks + persistent decoder/encoder cache state and emits
tokens plus an end-of-utterance (`<EOU>`) signal. It cannot be expressed cleanly through `transcribe(window)` without throwing away its streaming advantage.

LLM side has the analogous pattern (reference for routing): `llm/LlmEngine.kt`, `RoutingLlmEngine` (chooses by file extension `.pte` vs GGUF), `FallbackLlmEngine`.

## 3. Model download / management

- `models/ModelCatalog.kt`: `ModelKind {STT("stt"), LLM("llm")}`; `CatalogModel(id, kind, displayName, repo, fileName, sizeBytes, quant, ramHintMb, description, tags, sha256, revision, gated, custom, urlOverride)`. STT entries are all ggerganov/whisper.cpp single `.bin` files. URL = `https://huggingface.co/<repo>/resolve/<rev>/<file>`.
- `models/ModelRepository.kt`: catalog + custom, `fileFor(m) = <getExternalFilesDir>/models/{stt,llm}/<file>`, `activeSttPath(): Flow<String?>`, `select/download/pause/cancel/delete/addCustom`. First completed download of a kind is auto-selected.
- `models/DownloadManager.kt`, `ResumableDownloader.kt`, `DownloadService.kt` (foreground dataSync service): one file per `DownloadSpec(id,url,dest,size,sha256)`, resumable `.part`, SHA256 check, optional HF Bearer token.
- `models/CustomModelSpec.kt`: `safeModelFileName` (STT must end `.bin`), `magicMatches` (STT = whisper ggml magic "lmgg"). **Hard-coded to whisper.**
- Gaps for Parakeet: model = a **set of files** (encoder.onnx(+.data), decoder/joint .onnx, tokenizer/vocab, maybe config), not one file; `activeSttPath()` returns a single path; STT magic/extension checks reject it.

## 4. Settings / UI for model selection

- `data/SettingsRepository.kt` (DataStore): `Settings.activeSttModel` (catalog id), `whisperFlashAttn`, `threads`. No "engine" setting; engine is implied by the model.
- `ui/ModelsScreen.kt` + `ModelsViewModel.kt`: lists per `ModelKind`; cards with Download/Pause/Select/Delete; "Add custom" dialog.
- `ui/SettingsScreen.kt`: "Recommended speech models" (from `diag/DeviceProfile.recommendedStt` ids), Diagnostics with Whisper flash-attn chips + benchmark (Whisper-only).
- Selecting a model just sets the id; `RealEngineProvider` observes `activeSttPath()` and reloads lazily.

## 5. Audio capture / streaming pipeline

- `audio/AudioRecorder.kt`: `AudioSource.chunks(): Flow<FloatArray>`, AudioRecord VOICE_RECOGNITION, 16 kHz mono, **100 ms chunks**, float [-1,1]. `SAMPLE_RATE = 16000`. Good fit for Parakeet (16 kHz mono float).
- `audio/Vad.kt`: `Vad` interface + `EnergyVad` (adaptive noise floor).
- `HomeViewModel.startRecording`: captures chunks into an unbounded `Channel` immediately (buffers while model loads), `ensureSttLoaded()`, then `StreamingTranscriber.start(scope, channel.receiveAsFlow())`. Observes `transcript` (committed/partial), `level`, `error`, `autoStopped`.
- `StreamingTranscriber`: tier-1 provisional decode every >=1 s of new audio on the growing window (`partial=true`), tier-2 final decode on VAD silence >=0.8 s / 25 s window / stop; committed tail used as Whisper `prompt`; VAD speech gating; fast-stop; paragraph break; auto-stop after 8 s silence. Output: `Transcript(committed, partial)` -> `DictationInsert` renders into the text box. Tests exist for this with a fake engine (`app/src/test`).
- Key point: a native streaming engine would **replace** the window/re-decode logic (tier 1/2), while keeping the same `Transcript(committed, partial)` output, `level`, `autoStopped`, `error`, `insertBreak()`, `stop(): String` surface so HomeViewModel/UI is unchanged.

## 6. Build setup

- Gradle (`app/build.gradle.kts`, `gradle/libs.versions.toml`): minSdk 31, targetSdk 35, compileSdk 36 (uncommitted), `abiFilters arm64-v8a`, NDK 27.2.12479018, CMake 3.22.1, `-DANDROID_STL=c++_shared`, `jniLibs.useLegacyPackaging = true` (ggml loads CPU-variant .so by path from nativeLibraryDir). `isMinifyEnabled=false`.
- Deps: OkHttp 5.3.2, coroutines 1.11.0, DataStore 1.3.0, Room 2.8.5, Compose, `org.pytorch:executorch-android-qnn:1.5.1`, `com.qualcomm.qti:qnn-runtime:2.39.3` (Maven Central; for the QNN LLM backend, see docs/QNN.md, D36).
- CMake (`app/src/main/cpp/CMakeLists.txt`): vendored `third_party/llama.cpp` (b11899) built with shared ggml (`GGML_BACKEND_DL`, `GGML_CPU_ALL_VARIANTS`); `third_party/whisper.cpp` v1.9.5 compiled as a static lib against that ggml (own ggml deleted); `voiceclean_core` (whisper_core + llama_core) -> `voiceclean_jni` (SHARED). Native libs shipped: libvoiceclean_jni, libllama, libggml*, libggml-cpu-android_armv*.so, libc++_shared.
- No ONNX Runtime, sherpa-onnx, or Parakeet anywhere in the repo. Only docs/WHISPER_QNN.md section 3c/3d discusses ORT-QNN (`com.microsoft.onnxruntime:onnxruntime-android-qnn` 1.29.0, depends on qnn-runtime 2.42.0, which is a **version clash risk** with the pinned 2.39.3) and sherpa-onnx (lists QNN support but not Whisper/Parakeet).
- Docs: STATE.md notes nothing has been run on a device; BUILD.md versions are stale vs the working tree (still list AGP 8.7.3 / Gradle 8.10.2 / Compose BOM 2024.12.01; also lists Kotlin 2.0.21, but libs.versions.toml now has Kotlin 2.4.21, Room 2.8.5, OkHttp 5.3.2, coroutines 1.11.0 from Stages 1-3). Keep in mind when updating BUILD.md.
- Relevant DECISIONS: D4 (whisper.cpp), D5/D12/D33 (sliding-window streaming, two-tier), D22 (EngineProvider owns lifecycle), D34/D35 (warm-up, flash-attn), D36 (ExecuTorch+QNN direct deps), D37 (proposed: Whisper on Hexagon via ggml-hexagon). Do not relitigate; a new D-entry is needed for a second STT engine.

## 7. Proposed refactor

### 7.1 New streaming-capable interface (keep batch path working)

```kotlin
package com.voiceclean.app.stt

enum class SttCaps { BATCH_WINDOW, NATIVE_STREAMING }

sealed interface SttEvent {
    data class Partial(val text: String) : SttEvent          // provisional text of the current utterance
    data class Final(val text: String) : SttEvent            // utterance finished (EOU / VAD / stop)
    data class Error(val t: Throwable) : SttEvent
}

interface SttEngine {                       // evolve the existing one
    val id: String                          // "whisper" | "parakeet-eou"
    val capabilities: Set<SttCaps>
    val sampleRate: Int get() = 16_000
    suspend fun load(model: SttModelFiles)   // was load(path: String); see 7.2
    suspend fun awaitReady() {}
    fun unload()
    /** BATCH_WINDOW engines (Whisper). */
    fun transcribe(pcm: FloatArray, prompt: String?, opts: DecodeOpts = DecodeOpts()): String
    /** NATIVE_STREAMING engines (Parakeet): open a stateful session. */
    fun openSession(): SttSession
}

interface SttSession : AutoCloseable {
    /** Feed 16 kHz mono float chunk of any length (engine re-chunks to its frame size, e.g. 160/320/1280 ms). */
    fun accept(pcm: FloatArray): List<SttEvent>
    /** Flush decoder (end of input) and return trailing events. */
    fun finish(): List<SttEvent>
    fun reset()                              // keep weights, drop caches (new utterance after EOU)
}
```
Lowest-risk variant: leave `SttEngine` as is (rename to `WindowSttEngine` or keep name) and add a **second** interface `StreamingSttEngine`
with `openSession()`; engines implement one or both. Whisper implements the batch one only; Parakeet the streaming one only.

### 7.2 Transcriber split

- Extract `interface Transcriber { val transcript; val level; val autoStopped; val error; val modelLoading; fun start(scope, audio): Job; suspend fun stop(): String; fun insertBreak() }` from `StreamingTranscriber` (it already effectively is this surface; `HomeViewModel` uses only these members).
- `StreamingTranscriber` -> rename `WindowedTranscriber` (Whisper, unchanged behaviour, tests untouched).
- New `NativeStreamingTranscriber(engine: StreamingSttEngine, vad)`: per 100 ms chunk -> `session.accept`; `Partial` -> `Transcript.partial`, `Final`/EOU -> append to `committed` (+ `session.reset()`); level + auto-stop (8 s silence) + `insertBreak()` + `stop()` via `finish()`. No prompt, no HallucinationFilter (Whisper-specific), no re-decode tier; reuse `Transcript`, level smoothing, DictationInsert rendering.
- `HomeViewModel.startRecording` creates the transcriber through a factory: `container.transcriberFor(engine)` (replaces the direct `StreamingTranscriber(container.sttEngine, EnergyVad())` at L168).

### 7.3 Engine selection / lifecycle

- Add `engine` to `CatalogModel` (`SttBackend { WHISPER_CPP, PARAKEET_ONNX }`), or derive from model (like `RoutingLlmEngine` does by extension). Add `RoutingSttEngine(whisper, parakeet)` choosing by the active model's backend; keep `FallbackSttEngine` generic (remove the Whisper casts: move `threads`/`flashMode` to a `WhisperTuning` interface implemented by `WhisperEngine`, and make `Diagnostics` look through `RoutingSttEngine`).
- `RealEngineProvider.ensureSttLoaded()` keys the "already loaded" check on `(path, flash)`; generalize to `(modelId, backend, settings-hash)`. `unloadStt` already engine-agnostic. Parakeet 120M is small (~0.5 GB RAM) so the low-RAM eviction logic works unchanged.
- Setting: no new "engine" pref strictly needed (model implies engine); optionally `Settings.sttEngineMode` later.

### 7.4 Model management for multi-file models

- `CatalogModel.fileName` -> `files: List<ModelFile(name, sizeBytes, sha256, url?)>` (single-file models = list of 1). `fileFor(m)` -> `dirFor(m)`; `activeSttPath()` -> `activeSttModel(): Flow<SttModelFiles?>` (dir + backend). `DownloadSpec` per file, group progress/completion in `DownloadManager` (completion fires when all files done); `.part` per file unchanged. Directory layout: `models/stt/<modelId>/...`.
- Relax `safeModelFileName` / `magicMatches` for STT by backend (ONNX protobuf has no magic; validate by size/SHA256 from catalog; custom ONNX models: allow only catalog entries initially).
- Catalog entry source: an ONNX export of `nvidia/parakeet_realtime_eou_120m-v1` on Hugging Face (NeMo -> ONNX; verify license (NVIDIA Open Model License) and an ungated mirror with exact file list and SHA256 before adding; not verified here). The `.nemo` checkpoint itself is not usable on device.

### 7.5 Native / runtime options

1. **ONNX Runtime Android AAR (Java API)** `com.microsoft.onnxruntime:onnxruntime-android` (CPU, optionally NNAPI/XNNPACK) from Maven Central. No CMake change; implement the RNNT loop in Kotlin (`ParakeetEngine`): log-mel feature extraction (128/80 mel, 16 kHz, 10 ms hop; may need a Kotlin/C++ FFT) -> cache-aware FastConformer encoder step (carries cache_last_channel/cache_last_time/len tensors) -> RNNT decoder+joint greedy loop -> SentencePiece/vocab detokenize; detect `<EOU>`. Simplest to ship; JNI tensor copying overhead is small at 120M params and chunk sizes of 80-160 ms. **Recommended first.** Avoid `onnxruntime-android-qnn` initially (qnn-runtime 2.42 vs pinned 2.39.3 clash, see section 6).
2. **sherpa-onnx** (prebuilt AAR / JNI): has online transducer streaming + endpointing; check whether it supports NeMo cache-aware streaming transducers (`parakeet` EOU export) before committing. Less code if supported; adds ~its own libonnxruntime.so (watch for duplicate `libonnxruntime.so`/`libc++_shared` conflicts with ORT AAR; use only one).
3. Custom C++ ORT via CMake (`voiceclean_core`) alongside ggml: more work, only if Kotlin loop proves too slow. Constraint: arm64-v8a only, `useLegacyPackaging=true` already set.
- Feature extraction: reuse 100 ms `AudioRecorder` chunks; engine re-buffers to the model's chunk (e.g. 160 ms, 1280 ms variants).
- Packaging impact: ORT AAR adds ~10-15 MB arm64 `.so`; APK is already ~60 MB.

### 7.6 Step plan (smallest working slice first)

1. Introduce `Transcriber` interface + `StreamingSttEngine`/`SttSession`; rename existing classes; wire factory in HomeViewModel. No behaviour change; existing JVM tests must stay green.
2. `ParakeetEngine` + `NativeStreamingTranscriber` with a fake session for JVM tests (`FakeStreamingSttEngine`), mirroring how `StreamingTranscriber` is tested with a fake engine.
3. Multi-file model support in catalog/repository/downloader; add Parakeet catalog entry; Models UI shows backend label.
4. Add ORT dependency; implement mel + encoder/decoder/joint loop; run on a device (nothing has been device-tested in this project so far; latency/accuracy numbers unknown).
5. `RoutingSttEngine`; generalize Diagnostics/Settings (hide flash-attn when not Whisper).
6. Update docs: STATE.md, BUILD.md (deps), DECISIONS.md (new D-entry: second STT engine, native streaming, ORT choice).

## 8. Risks / open questions

- Parakeet realtime EOU 120M is English-only (fits product) but outputs lowercase/no or minimal punctuation depending on export; the LLM cleanup stage can compensate (`autoCleanup`).
- Exact ONNX export (single vs split encoder/decoder/joint, cache tensor names, chunk size) must be confirmed against a real exported artifact before designing the Kotlin loop.
- ORT version vs Qualcomm qnn-runtime (2.39.3 pinned) only matters if the QNN EP is used.
- History/`HallucinationFilter`/`prompt` plumbing assume Whisper; keep them out of the native streaming path.
- BUILD.md/STATE.md are stale relative to the working tree (dependency stages 1-4).
