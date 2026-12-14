# Plan: floating voice-typing widget for DictateAI

Status: **shelved** (D49): Play Protect blocks the sideloaded accessibility-service APK. The voice keyboard (option (b)) was built instead; see docs/KEYBOARD_TEST.md. The M0 spike code and M0_TEST.md were removed (never committed). Text below is the original plan.

## 1. What exists today

Not built: there is no AccessibilityService, overlay, IME, tile or microphone foreground service anywhere (source, manifest, git log). Manifest permissions: INTERNET, RECORD_AUDIO, FOREGROUND_SERVICE(+DATA_SYNC), POST_NOTIFICATIONS. One activity, one download service. minSdk 31, targetSdk 35, compileSdk 36. User's phone (STATE device report): SM-S948B, Android 17 / API 37, 11 GB RAM.

Reusable as is:
- `di/AppContainer` is Application-scoped, so a service in the same process shares engines and settings.
- `audio/AudioRecorder`, `AudioPump`, `Vad`: capture, buffering while the model loads, graceful stop (D44).
- `stt/Transcriber` via `container.createTranscriber()` (Whisper and Parakeet), auto-stop, `insertBreak()`.
- `di/EngineProvider` (lazy load, `ensureSttLoaded`, idle release of STT).
- `llm/CleanupService` + `PromptBuilder` (guards fall back to raw).
- `ui/DictationInsert` (pure spacing / selection replacement logic, unit tested).
- `data/SettingsRepository` (DataStore), `HistoryRepository`, `diag/DebugLog`.

Needs work:
- The session orchestration (start capture, load, transcribe, stop, drain, finish) lives inside `ui/HomeViewModel` (`startRecording`/`stopRecording`). It must be extracted so the service can use it.
- `VoiceCleanApp.onCreate` always warms up STT. An accessibility service makes the process start at boot and after restarts, so this needs gating.
- Only STT is released when idle. The language model is unloaded only on selection change or low RAM, so a background cleanup would leave several GB resident.
- Edge case: `warmUpStt()` schedules the idle release after loading; a session starting in between could have the model released under it after 5 minutes. The shared controller should hold a "session active" lock.

## 2. Options

| | (a) Overlay + AccessibilityService | (b) Custom voice IME | (c) Hybrid |
|---|---|---|---|
| Matches "floating button in any app" | Yes | No (replaces the keyboard) | Yes |
| Insertion reliability | Good on API 33+ (commitText), fallbacks needed | Best, native InputConnection | Best |
| Setup | Accessibility toggle; sideload restriction step | Enable keyboard + switch | Both |
| Mic in background | Expected to work (must be proven on device) | Works normally | Works |
| Effort | Medium | Medium | Larger |
| Trust/security cost | High privilege (can read screen) | Moderate | High |

Recommendation: (a) now, structured so that the IME (b) can be added later as a second front end over the same controller. Reasons: it is what was asked, the user keeps Samsung Keyboard/Gboard, the app is sideloaded so Play policy does not block it, and on API 33+ the service can type through a real input connection, which removes most of the historical weakness of accessibility text insertion.

No separate "draw over other apps" permission is needed: the service uses `TYPE_ACCESSIBILITY_OVERLAY`.

### How the IME alternative would work (optional milestone)
- `InputMethodService` with a compact voice panel (mic, live text, Insert, Cancel, backspace, newline, "previous keyboard"). No letter keys.
- Enable once in Settings > Keyboard list. Switch with the keyboard button in the navigation bar, or `InputMethodManager.showInputMethodPicker()`; return with `switchToPreviousInputMethod()`.
- Declaring a voice subtype (`imeSubtypeMode="voice"`) lets some keyboards hand their mic key to it. Whether Samsung Keyboard offers third-party voice input is unverified.
- With (a) enabled, the service can switch to our IME for the user (`SoftKeyboardController.switchToInputMethod`).

## 3. Design

### 3.1 Trigger and visibility
- Handle: slim pill on a screen edge (about 8x56 dp visible, 48 dp touch width). Gesture exclusion rect so dragging it does not trigger the Back gesture (Android caps exclusion height per edge). Samsung Edge panel handle may compete; the user can drag to the other side.
- Default: visible only while a non-password text field is focused. Setting: "always show".
- Focus signal: `InputMethod.onStartInput/onFinishInput` (API 33+), with `findFocus(FOCUS_INPUT)` and focus events as fallback. API 31-32: accessibility events only.
- Hidden on lock screen, on password fields, and inside DictateAI itself.
- Extra triggers, cheap, later: Quick Settings tile, accessibility shortcut button.

### 3.2 UX flow
1. Idle: handle.
2. Tap: capture the target (package, window id, field, selection); start the mic immediately (audio is buffered while the model loads); panel opens above the keyboard. Window is `FLAG_NOT_FOCUSABLE` so the target field keeps focus and the keyboard stays.
3. Recording: level meter, live transcript (provisional dimmed), "Loading model..." if needed, New paragraph, Cancel, Stop. Auto-stop after 8 s silence goes to review.
4. Review: transcript (read-only; editing in the overlay would steal focus), Insert, Clean (runs the LLM on demand, with revert), Copy, Re-record, Cancel. If auto-cleanup is on, Clean runs automatically.
5. Insert: panel closes back to the handle. Never press Send. If the target changed or vanished, do not guess: copy to clipboard and say so.
6. Save to History (D9/D32).

### 3.3 Movement and persistence
- Long-press or drag moves the handle; on release it snaps to the nearer side edge.
- Persist side (left/right) + vertical position as a fraction (0..1) of the usable height in DataStore. Recompute on rotation, fold, display size change; clamp to insets and cutout.
- If the keyboard would cover it, shift up temporarily without overwriting the saved position.
- "Reset position" and "Turn widget off" in Settings; a drag-to-dismiss zone hides it until the next field focus.

### 3.4 Insertion, in order
1. API 33+: service declares `flagInputMethodEditor`, overrides `onCreateInputMethod()`, and calls `currentInputConnection.commitText()`. Replaces the selection, keeps the caret, preserves surrounding rich text. Use `getSurroundingText` to compute leading/trailing spaces with `DictationInsert`. commitText gives no success result, so read back and verify.
2. `ACTION_PASTE` on the focused node. Set the clip with the sensitive flag. The previous clipboard probably cannot be read and restored from the background; document that it is overwritten.
3. `ACTION_SET_TEXT` only for plain single-field EditTexts: treat `isShowingHintText` (or text equal to `hintText`) as empty; splice at `textSelectionStart/End`; then `ACTION_SET_SELECTION`. Never on WebViews or rich editors, because it replaces the whole content (a Gmail body with signature and quoted reply would be flattened or lost).
4. Clipboard only, with "Long-press to paste".

Do not retry a lower method after a commit that may have succeeded (double insertion). If verification is inconclusive, show "Copy" instead of pasting again.

Per app (all to be confirmed on the phone, none verified):
- Google Messages: plain/Compose field; commitText expected to work; hint text "Text message" must not be merged.
- WhatsApp: placeholder "Message" can appear as node text; affects path 3 only.
- Gmail: To/Subject are plain; the body is a WebView where node text and selection are unreliable. Paths 1 and 2 only.

### 3.5 Password and privacy
- Refuse on `isPassword` or password `inputType` variations (text, visible, web, numeric PIN).
- Event types and flags kept minimal. Never log field contents or dictated text to DebugLog; do not store surrounding text.
- Everything stays on device (the app has INTERNET for model downloads only; say so in the disclosure).

### 3.6 Platform constraints
- Restricted settings (Android 13+): a sideloaded APK opened from a file manager/browser gets the accessibility toggle greyed out. Fix: try the toggle once, then App info > menu > Allow restricted settings. `adb install` generally avoids it. Put this in onboarding.
- Samsung Auto Blocker can block the sideload itself. Android 17 Advanced Protection blocks accessibility for apps that are not declared accessibility tools: the widget cannot work with it on. Do not falsely declare `isAccessibilityTool`.
- Some banking apps refuse to run while a third-party accessibility service is enabled.
- Microphone from the background: Android 14+ does not allow creating a microphone foreground service from the background, apart from listed exemptions; accessibility services are not named in that list. However AOSP binds accessibility services with `BIND_INCLUDE_CAPABILITIES` (and `BIND_FOREGROUND_SERVICE_WHILE_AWAKE`), and the audio-sharing docs give accessibility services priority. Expectation: plain AudioRecord from the service works. This is inference, not proof; One UI may differ. Spike order: (1) record in the service, check for non-zero audio and `isClientSilenced`; (2) add a `microphone` foreground service with FOREGROUND_SERVICE_MICROPHONE; (3) briefly launch a transparent activity that starts that service. A `SYSTEM_ALERT_WINDOW` grant does not by itself lift the microphone rule.
- Battery: ask the user to set the app to Unrestricted and keep it out of Sleeping/Deep sleeping apps. A force-stop disables the accessibility service until re-enabled. A native crash in an engine takes the service down with it; keep the self-test and handle "service off" visibly in the app.

### 3.7 Latency and memory
- Device data (2026-10-26, older build): Qwen3-4B load 5.1 s, first token 1.3 s, about 12 tok/s; whisper small.en load 0.4 s but slow cold decode (7.4 s for 1 s of silence; warm-up and two-tier work followed, not re-measured). Parakeet never measured on device.
- STT: load on handle tap (audio buffered), or when a field gains focus; keep the 5 min idle release.
- LLM: load only when Clean is used (or auto-cleanup on); add idle release (about 2 min) and release on `onTrimMemory`.
- Gate the app-start warm-up so boot does not load a model.
- Parakeet output is lowercase and unpunctuated, so for messaging a Whisper model, or Clean, will read much better.

### 3.8 Play policy
Only relevant if published. Play requires prominent disclosure, consent and a Console declaration for Accessibility API use, and limits the accessibility-tool flag to disability-assistance apps. Dictation insertion may or may not pass review; not planned here. The IME route avoids this issue.

## 4. Milestones and files

M0 Feasibility spike (debug build, on phone)
- New `widget/VoiceAccessibilityService.kt`, `res/xml/accessibility_service.xml`, manifest entry, one overlay button, 3 s record + RMS log, commitText of a fixed string.
- Exit: non-silent audio while WhatsApp is in front; text lands in Messages, WhatsApp, Gmail subject and body. Decides whether a mic foreground service is needed and which fallbacks matter. Stop and rethink (IME first) if mic capture cannot be made reliable.

M1 Shared dictation controller
- New `dictation/DictationController.kt` (state: Idle, Loading, Recording, Finishing, Review, Error) extracted from HomeViewModel; `HomeViewModel` delegates to it (or, lower risk, the controller is new and Home is migrated afterwards). One session at a time across Home and widget.
- `di/AppContainer` exposes it; `di/EngineProvider` gains LLM idle release; `VoiceCleanApp` warm-up gating.
- JVM tests with fake AudioSource/engines.

M2 Insertion layer
- `widget/insert/InsertionPlanner.kt` (pure: choose method, hint/password/WebView rules, splice text, caret) and `widget/insert/AccessibilityInserter.kt`.
- JVM tests for the planner and reuse of `DictationInsert`.

M3 Widget UI
- `widget/OverlayController.kt`, `widget/HandleView`, `widget/PanelView` (Compose needs a lifecycle/saved-state owner supplied by the service; plain Views for the handle are fine), `widget/HandlePosition.kt` (pure fraction/snap math, tested).
- `SettingsRepository`: widgetEnabled, showOnlyOnTextField, handleSide, handleYFraction.

M4 Setup and settings
- Settings card: mic permission, accessibility status and deep link, restricted-settings instructions, battery exemption, disclosure text. The mic permission must be granted in the app (a service cannot show the prompt).

M5 Hardening
- Rotation, split screen, pop-up view, fold, calls in progress, another app holding the mic, process death, memory pressure, Diagnostics section for the service (no user text). Update docs/STATE, DECISIONS (D46+), BUILD, README.

M6 Optional: voice IME (`ime/VoiceImeService.kt`, `res/xml/method.xml`) over the same controller.

## 5. Testing
Verifiable here (no emulator or device on this host): compile, `testDebugUnitTest`, assembleDebug, manifest merge; unit tests for controller state machine, insertion planner, position math, settings.
Phone only: accessibility enablement, overlay look and drag, mic from background, every insertion path per app, rotation, Samsung battery behavior, latency and memory, IME switching. Proposed per-app checklist: empty field, mid-sentence caret, selection, multi-line, emoji nearby, Gmail body with signature, password field, field closed before Insert.
Useful: a debug "insertion log" reporting method used, app package and result, never text, copyable from Diagnostics.

## 6. Risks
1. Mic silent or blocked from the background on One UI 9 / Android 17 (M0 decides).
2. Insertion quirks, especially Gmail body.
3. Memory/process kills with a large LLM; slow first use after idle.
4. Setup friction (restricted settings, Auto Blocker, Advanced Protection).
5. Refactoring HomeViewModel, which has no tests today, could regress in-app dictation.
6. Privacy weight of an accessibility service in an app.

## 7. Conflicts with DECISIONS.md / docs
- D23 (recording stops on ON_STOP, no foreground mic service): stays for the Home screen; the widget needs a new decision allowing capture while DictateAI is in the background. D23's rationale ("Android 14+ blocks background mic anyway") is too broad for this case.
- D22/D34: add LLM idle release and gate app-start STT warm-up.
- D32: widget dictations also create History rows (new rule needed: raw = dictated, cleaned = inserted text).
- D7 (accuracy over speed): the widget is latency sensitive; consider the existing model choice as is, no override.
- D30/D31 unaffected (Home editor only). PLAN.md has no system-wide input milestone; add it.
- Side note: docs/BUILD.md and STATE.md still reference the old path `/home/agent/tmp/zz-null`.

## 8. Open questions (recommended default)
1. Review before inserting, or insert immediately on stop? Default: review with Insert; optional "insert immediately" later.
2. Handle only when a text field is focused, or always? Default: only when focused.
3. Will this stay a sideloaded personal app (no Play, Advanced Protection off)? Default: yes. If Play or Advanced Protection matters, do the IME first.

## Sources
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- https://developer.android.com/media/platform/sharing-audio-input
- AOSP AccessibilityServiceConnection.java (aosp-mirror/platform_frameworks_base, master)
- https://support.google.com/googleplay/android-developer/answer/10964491
- https://thehackernews.com/2026/03/android-17-blocks-non-accessibility.html
Restricted settings, Auto Blocker, InputMethod API and per-app behavior are from prior platform knowledge and were not re-checked online.
