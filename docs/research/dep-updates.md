# Dependency update survey (2026-12-10)

Read-only research; versions queried from Maven Central / Google Maven / GitHub / services.gradle.org on 2026-12-10 (stable channel only).

## Dependabot
- Security alerts (open): none. Security advisories: none.
- Open PR #6 "Bump the gradle-dependencies group ... 15 updates" (opened 2026-11-23, mergeable_state `unstable`). It is computed against the OLD baseline (AGP 8.7.3, Kotlin 2.0.21, Gradle 8.10.2, Compose BOM 2024.12.01), so it is largely superseded by branch stage/4-agp8-compose-bom work. Targets it proposes: AGP 9.5.2, Gradle 9.9.2, Kotlin 2.4.21, KSP 2.3.14, BOM 2026.11.01, nav 2.10.2, okhttp/mockwebserver 5.5.1, Room 2.8.5, DataStore 1.3.0, coroutines 1.11.0. Recommend closing/rebasing after stages land.

## Table

| Item | Current | Latest stable | Bump | Risk | Dependabot-flagged |
|---|---|---|---|---|---|
| AGP (com.android.application) | 8.13.2 | 9.5.3 | major | HIGH: AGP 9 needs Gradle >= 9.x, built-in Kotlin (kotlin-android plugin removal/opt-out), new DSL, KSP/Room compat; needs compileSdk/build-tools check | yes (9.5.2) |
| Gradle wrapper | 8.14.6 | 9.9.3 | major | HIGH: coupled to AGP 9; 8.14.x is last 8.x. Move together with AGP | yes (9.9.2) |
| Kotlin / kotlin-compose plugin | 2.4.21 | 2.5.0 | minor | MED: KSP + Compose compiler version must match; wait for KSP 2.5.x line | yes (2.4.21, already done) |
| KSP | 2.3.7 | 2.3.15 | patch-ish | LOW-MED: KSP 2.3.x is decoupled from Kotlin version, safe with 2.4.21; verify Room 2.8.5 | yes (2.3.14) |
| Compose BOM | 2026.03.01 | 2026.12.00 | minor (stage-4 target) | LOW-MED: bumps Material3/UI together; check deprecations | yes (2026.11.01) |
| navigation-compose | 2.8.5 | 2.10.2 | minor | MED: 2.9+ type-safe routes/Nav3 era; check minSdk/compileSdk | yes |
| lifecycle (runtime, viewmodel, runtime-compose) | 2.8.7 | 2.11.1 | minor | MED: may require newer compileSdk/AGP | no |
| activity-compose | 1.9.3 | 1.13.0 | minor | LOW-MED: newer activity needs recent compileSdk | no |
| core-ktx | 1.15.0 | 1.19.1 | minor | LOW-MED: later core versions need compileSdk 36+/AGP 8.9+ | no |
| Room (runtime/ktx/compiler) | 2.8.5 | 2.8.5 | none | none | yes (done) |
| DataStore preferences | 1.3.0 | 1.3.0 | none | none | yes (done) |
| OkHttp | 5.3.2 | 5.5.1 | minor | LOW: 5.5.1 blocks compromised eMudhra intermediates (security-relevant); 5.5 adds opt-in ECH | yes (5.5.1) |
| mockwebserver (hard-coded in app/build.gradle.kts, not in catalog) | 5.3.2 | 5.5.1 | minor | LOW; keep equal to okhttp. Suggest moving into catalog | yes |
| kotlinx-coroutines (android, test) | 1.11.0 | 1.11.0 | none | none | yes (done) |
| junit | 4.13.2 | 4.13.2 | none | none | no |
| onnxruntime-android | 1.32.0 | 1.32.0 | none | none (D43: CPU variant only; do not use -qnn variant) | no |
| executorch-android-qnn | 1.5.1 | 1.5.1 | none | none | no |
| qnn-runtime (gradle prop qnnRuntimeVersion default) | 2.39.3 | 2.53.0 | minor series | HIGH: must match the QNN libs ExecuTorch 1.5.1 was built against (D36); V81 skel needs >=2.39.3. Do not bump without on-device test. Keep pinned | no |
| compileSdk / targetSdk | 36 / 35 | n/a | | LOW-MED: targetSdk 36 optional (Play requirement is API 35 for 2026 submissions; raising needs behaviour-change review). Newer androidx may require compileSdk 36 (already satisfied) | no |
| NDK | 27.2.12479018 (r27c) | 31.0.16996043 (29.x/30.x also available) | major | MED: changes llama.cpp/ggml build flags; 16 KB page-size alignment is default from r28+ (matters for Android 15+ devices/Play) | no |
| CMake | 3.22.1 | (SDK 3.22.1 is the standard SDK-manager pin) | none | none | no |
| llama.cpp (vendored, docs/BUILD.md) | b11899 | upstream now tags `v1.1.1` (scheme changed from bNNNN; `v1.0.0-b12359-...` bridge tag) | major scheme | MED: large API drift over ~460 builds; replace dirs, keep local patches | no |
| whisper.cpp (vendored) | v1.9.5 | v1.9.6 | patch | LOW: re-delete ggml/, keep src/aneforge in CMake | no |
| GH action actions/checkout | v7 | v7.0.1 | patch | none (major tag floats) | no |
| GH action actions/setup-java | v6 | v6.3.0 | none | none | no |
| GH action gradle/actions/setup-gradle | v6 | v6.4.1 | none | none | no |
| GH action actions/upload-artifact | v7 | v7.0.2 | none | none | no |

## Count
Updates available: 15 items behind latest stable (AGP, Gradle, Kotlin, KSP, BOM, nav, lifecycle x1 group, activity, core-ktx, okhttp, mockwebserver, qnn-runtime [pinned on purpose], NDK, llama.cpp, whisper.cpp). GH actions are already on current major tags. Room, DataStore, coroutines, ORT, ExecuTorch, junit are current.

## Compatibility constraints / recommended order
1. Stage 4 (current branch): AGP 8.13.2 + Compose BOM 2026.12.00 (BOM is the latest; Gradle 8.14.6 OK). Also okhttp/mockwebserver 5.5.1 (security fix), KSP 2.3.15, nav 2.10.2, lifecycle/activity/core-ktx; check each androidx artifact's compileSdk requirement (36 is set).
2. AGP 9.5.x + Gradle 9.9.3 as its own stage: expect removal of `org.jetbrains.kotlin.android` plugin (built-in Kotlin), new DSL interfaces, KSP/Room generated-source handling changes, and `ksp {}`/`kotlin {}` block moves. Needs JDK 17+ (already 17). Highest-risk upgrade.
3. Kotlin 2.5.0 after confirming a KSP release supporting it (KSP 2.3.x already independent of Kotlin patch) and Compose compiler plugin (ships with Kotlin).
4. NDK r27c -> newer: do separately, rebuild all native; benefit is 16 KB alignment.
5. Leave qnn-runtime 2.39.3 pinned (D36, ExecuTorch ABI coupling); ORT stays on CPU artifact (D43).
6. Vendored llama.cpp/whisper.cpp: whisper v1.9.6 is a safe patch; llama.cpp jump is a project of its own (new tag scheme, API drift).
