# ExecuTorch / qnn-runtime / ORT-QNN compatibility (2026-12-10)

Read-only research. Sources: Maven Central metadata + POMs + AAR contents, GitHub pytorch/executorch (releases, tags, compare v1.5.1...v1.6.0, issues).

## Findings

### Current usage
- `org.pytorch:executorch-android-qnn:1.5.1` + `com.qualcomm.qti:qnn-runtime:2.39.3` (gradle prop `qnnRuntimeVersion`), app/build.gradle.kts:107-108.
- Only Kotlin touch point: `ExecuTorchQnnEngine.kt` (`LlmModule(MODEL_TYPE_QNN_LLAMA=4, pte, tokenizer, 0.2f, emptyList())`, `load()`, `generate(prompt, seqLen, cb, echo, temp, numBos, numEos)`, `stop()`, `LlmCallback`). No CMake/JNI of our own for ExecuTorch (AAR supplies libexecutorch.so, libqnn_executorch_backend.so). Models: Qwen3-1.7B QNN .pte per SoC (SM8650/8750/8850, l3utterfly), unknown QNN SDK of export.
- ORT is the plain CPU `onnxruntime-android:1.32.0` for Parakeet EOU (D43).

### (1) Latest ExecuTorch
- Maven Central `executorch-android-qnn` latest = **1.5.1** (published 2026-10-01); there is no newer artifact (also none for executorch-android / -vulkan). 1.6.0 returns 404 on Maven.
- GitHub has **v1.6.0 (2026-11-12)**; its Qualcomm install script pins **QNN SDK 2.51.0.260929** (v1.5.1: 2.37.0.250724). Release notes: "Updated the QNN SDK to 2.51", flexible context binary export, no Android Java API change listed. `compare v1.5.1...v1.6.0` shows no file changes under extension/android/.../src/main/java, so the Kotlin/Java API (LlmModule etc.) is unchanged.
- 1.6.0 AAR was not published to Maven: the 1.5.1 QNN Maven publish had failed (issue #23234, fixed by manual dispatch); nobody has dispatched the 1.6.0 qnn publish yet. Building the AAR ourselves needs the QAIRT SDK (Qualcomm login/EULA) and the Android NDK build (`scripts/build_android_library.sh`, `-DqnnVersion`).
- Known open 1.5.x/1.6 issues relevant to us: #25162 (AAR libexecutorch.so SIGILL on Armv8.0 CPUs without dotprod; irrelevant on Snapdragon 8/7), #22061 (QNN static-cache decoder degenerate output via Android JNI Module vs native; unresolved, relevant risk for our LLM path).

### Why 1.5.1 is pinned to 2.39.3 (D36)
- 1.5.1's POM declares qnn-runtime 2.37.0 (built against SDK 2.37.0.250724). 2.37.x/2.38 lack the V81 skel (SM8850); V81 first appears in 2.39.3, so the app overrides to 2.39.3. Compatibility of 1.5.1 backend with 2.39.3 is untested on device (STATE says untested).
- ABI: libqnn_executorch_backend.so links QNN API via dlopen of libQnnHtp.so; QNN's C API is versioned and generally backward-compatible across minor releases (we already rely on this at 2.39.3 vs 2.37). No evidence of a documented guarantee; Qualcomm also warns context binaries should be regenerated with the same SDK. So 2.4x/2.5x with ET 1.5.1 is "probably loads, unverified"; the risk grows with distance (2.53 vs 2.37 = 16 minors). Not verifiable without a device.

### .pte compatibility
- The .pte (flatbuffer program) schema is stable across 1.5.1 -> 1.6.0 (no breaking-format note in release). The QNN delegate payload inside is a QNN **context binary** compiled for a specific HTP arch with an unknown SDK version (HF files have no README). Context binaries are only guaranteed loadable by the same or newer-compatible runtime; a mismatch fails at graph deserialisation (QNN error, not a crash we can handle gracefully). Upgrading the runtime to 2.53 raises this risk for the existing l3utterfly files; downgrading is not a concern. Only fix: re-export .pte with the target QAIRT (needs Qualcomm SDK + ExecuTorch source, docs/QNN.md section on export) or test the existing files on device.

### (2) ORT-QNN coexistence
- `onnxruntime-android-qnn` latest = **1.29.0** (older than CPU artifact 1.32.0; the QNN variant lags). Its POM depends on `com.qualcomm.qti:qnn-runtime:2.42.0`; AAR ships only libonnxruntime.so (24 MB) + libonnxruntime4j_jni.so, no libQnn*. ExecuTorch AAR ships libexecutorch.so + libqnn_executorch_backend.so, also no libQnn*. Both consume the same Maven artifact `qnn-runtime`, so there is NO duplicate-.so or pickFirst problem: Gradle conflict resolution picks one version (highest of 2.42.0 / 2.37.0 / our declared version). Currently 2.39.3 would be bumped to 2.42.0 if the -qnn ORT were added without a strict constraint.
- libonnxruntime.so vs libexecutorch.so: no symbol/lib name clash; the only collision would be loading two different QNN libs in the same process, which does not happen since there is one qnn-runtime. ORT-QNN 1.29 has a skip_qnn_version_check flag and warns about QNN SDK > 2.41 (LayerNorm on QNN CPU backend), so it tolerates other versions, but it was built/tested against 2.42.
- So one shared qnn-runtime satisfies both only if ET (built vs 2.37, 1.6.0 vs 2.51) and ORT (2.42) both tolerate it; a single version in 2.42..2.51 is the most plausible common point but untested. ORT-QNN would also be a downgrade of ORT from 1.32.0 to 1.29.0 and adds an HTP-quantisation/context-binary conversion task for Parakeet that D43 deferred.

## Recommendation
- **Do NOT upgrade ExecuTorch**: there is no newer Maven artifact (1.5.1 is the latest). 1.6.0 exists only as a GitHub tag/source (no Java API change, QNN 2.51); adopt it only when `org.pytorch:executorch-android-qnn:1.6.0` appears on Maven Central (watch pytorch/executorch #23234-style publish workflow; could file an issue asking for 1.6.0 QNN publish).
- **Do NOT bump qnn-runtime to 2.53.0 now** (blocked by lack of on-device verification and by .pte context-binary/ABI risk). Keep 2.39.3 (needed for V81). If wanting newer: when ET 1.6.0 lands, use qnn-runtime **2.51.0** (its build SDK; 2.51.0 is on Maven), not 2.53.0, and test on SM8650/8750/8850 with the existing .pte; re-export .pte with QAIRT 2.51 if load fails (flexible context binary export in 1.6 helps one-file-per-SoC).
- **Do NOT switch to onnxruntime-android-qnn** now: it is 1.29.0 (older than 1.32.0), pins 2.42.0 (forces/clashes with the pin unless a strict qnn-runtime constraint is added), and Parakeet has no QNN-quantised model. Coexistence is technically fine via the shared Maven artifact (no pickFirst needed), so this is a later experiment, if at all. If tried: `implementation("com.qualcomm.qti:qnn-runtime") { version { strictly("<chosen>") } }` and replace, not add, the CPU ORT artifact (both contain libonnxruntime.so; would need pickFirst).
- Risk summary: staying put = none; 2.39.3->2.5x with ET 1.5.1 = medium-high, device-only verification; ET 1.6.0 AAR self-built = high effort (QAIRT login) for no Java API gain.

## Blockers
1. No ExecuTorch release newer than 1.5.1 on Maven Central.
2. No device-side verification of any QNN runtime newer than 2.37/2.39.3; context binary SDK of existing .pte unknown.
3. ORT-QNN is on an older ORT line (1.29.0) and needs qnn-runtime 2.42.
