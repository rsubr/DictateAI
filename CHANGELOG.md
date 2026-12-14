# Changelog

## 0.5.1

### Changed
- Voice keyboard: recording starts as soon as the keyboard appears, and **Back** finishes the dictation, inserts it and returns to the previous keyboard. Cancel discards. Nothing is ever sent.
- Voice keyboard: a dictation interrupted by hiding the keyboard or changing field can be brought back with "Restore previous text".

## 0.5.0

### Added
- New voice keyboard (DictateAI Voice): dictate into any app, review the text, then insert. Enable it under Settings > Voice keyboard. **The voice keyboard has not yet been tested on a physical device.**

### Changed
- The cleanup language model is released from memory when idle.

## 0.4.1

### Fixed
- Mic button spinner no longer stays stuck after stopping dictation (stop joined a job that never completed; the observer now runs in viewModelScope and `finishing` is reset on start).

## 0.4.0

### Added
- Parakeet EOU 120M streaming speech-to-text engine (ONNX Runtime), selectable in Models next to Whisper. Licensed under the NVIDIA Open Model License; about 153 MB download. Output is lowercase and unpunctuated (cleanup can fix this).

### Fixed
- Words clipped at the start and end of dictation, for all engines: capture is now buffered and drained gracefully on stop, stale partials are no longer reused on fast stop, the microphone is prepared ahead of time, and Whisper pre-roll is 1.0 s.

### Changed
- Dependency bumps: Kotlin 2.4.21, KSP 2.3.7, Room 2.8.5, kotlinx-coroutines 1.11.0, DataStore 1.3.0, OkHttp and MockWebServer 5.3.2, AGP 8.13.2, Gradle 8.14.6, Compose BOM 2026.03.01, ONNX Runtime Android 1.32.0.
- APK is about 36 MB larger because of ONNX Runtime.

### Not verified on a device
Parakeet latency, memory and download through the in-app downloader; real AudioRecord start/stop behaviour.
