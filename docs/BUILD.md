# BUILD (verified 2026-12-10)

## Environment
```
export ANDROID_HOME=~/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # any JDK 17 (system /usr/bin/java works)
```
`local.properties` (gitignored) contains `sdk.dir=/home/agent/android-sdk`; recreate if missing.

## Versions
- Gradle 9.9.3 (wrapper), AGP 9.5.3 (built-in Kotlin; no kotlin-android plugin), Kotlin 2.5.0 (compose compiler plugin), KSP 2.3.15
- compileSdk 36, targetSdk 35, minSdk 31, abi arm64-v8a only
- NDK 27.2.12479018 (r27c), CMake 3.22.1, build-tools 35.0.0
- Compose BOM 2026.03.01, Room 2.8.5, DataStore 1.3.0, Navigation 2.8.5, OkHttp 5.3.2, coroutines 1.11.0
- Versions are in `gradle/libs.versions.toml`.

## SDK packages (already installed)
```
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "ndk;27.2.12479018" "cmake;3.22.1"
```

## Build
```
cd /home/agent/projects/DictateAI
./gradlew assembleDebug        # ~2.5 min cold, includes native CMake build
```
Unit tests (JVM): `./gradlew testDebugUnitTest` (report in `app/build/reports/tests/`). Wrap both with `flock /tmp/voiceclean-gradle.lock` when other agents are active.
APK: `app/build/outputs/apk/debug/app-debug.apk` (~60MB, debug-signed with default debug keystore, installable via `adb install -r`).

Notes:
- First wrapper run may time out downloading Gradle (10s connect timeout); just re-run.
- Native code: `app/src/main/cpp/CMakeLists.txt` (currently a stub `libvoiceclean_jni.so`; STL is `c++_shared`).
- Room schemas export to `app/schemas/`.
- Disk is tight (~4GB free after first build; ~/.gradle is ~1.5GB). Clean with `./gradlew clean` or `rm -rf app/.cxx app/build` if needed.

## Native (M2)
- Always build with `flock /tmp/voiceclean-gradle.lock ./gradlew assembleDebug` when other agents are active. Cold native build ~2.5 min (7 CPU variants of ggml + llama + whisper); .cxx lives in `app/.cxx` (`rm -rf app/.cxx` to reclaim disk).
- Third party pinned in `app/src/main/cpp/third_party` (llama.cpp b11899, whisper.cpp v1.9.6; vendored, pruned). To upgrade: replace dirs, re-delete whisper's `ggml/`, keep the `src/aneforge` file in the CMake.
- Native libs in APK: libvoiceclean_jni, libllama, libggml, libggml-base, libggml-cpu-android_armv*.so, libc++_shared.

## ONNX Runtime / Parakeet (2026-12-10)
- Dependency `com.microsoft.onnxruntime:onnxruntime-android:1.32.0` (libs.versions.toml `onnxruntime`); first build needs network (not in the offline Gradle cache). Adds `libonnxruntime.so` + `libonnxruntime4j_jni.so` (arm64, ~36 MB) to the APK.
- Verified here: `./gradlew testDebugUnitTest assembleDebug` (91 tests, 0 failures). No `adb`/emulator on this host, so no device smoke test.
- Regenerate Parakeet test fixtures (needs onnxruntime/soundfile/numpy/jiwer venv and the model files + a 16 kHz wav): `python -I tools/parakeet_spike/gen_fixtures.py app/src/test/resources MODEL_DIR WAV`. Fixtures only change if the mel/decoding contract changes.
- Sideload the model for a device test without the downloader: push the 4 files to `<externalFilesDir>/models/stt/parakeet_realtime_eou_120m/`.


## Release-signed APK for sideloading (no release)
`./gradlew assembleRelease` signs with `keystore.properties`; output `app/build/outputs/apk/release/app-release.apk` installs over the published app (same key, versionCode not lower). Check: `$ANDROID_HOME/build-tools/35.0.0/apksigner verify --print-certs` and `aapt2 dump badging`.
The manifest must not gain an accessibility service, notification listener, SMS permission or SYSTEM_ALERT_WINDOW (D49): check with `aapt2 dump xmltree --file AndroidManifest.xml <apk>`.

## Releasing
See `docs/RELEASE.md`; run `scripts/release.sh X.Y.Z [--dry-run]`.
