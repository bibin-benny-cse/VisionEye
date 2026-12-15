# VisionEye — OD-4A: Hands-Free Voice Control and Speech Coordination Report

> **Scope & Verification Notice**: This report documents **source-code modifications and static analysis** completed during **OD-4A**. Per project constraints (`AGENTS.md`, `.agents/rules/development-rules.md`), **no Gradle builds, JVM tests, instrumentation tests, or emulator runs were executed**, and physical microphone/audio routing on the **POCO F5** has not yet been tested. Compilation and runtime behavior remain pending manual Android Studio verification.

---

## 1. Existing Voice Recognition Architecture

VisionEye's voice system consists of:
- **`VoiceController` / `DefaultVoiceController`** (`app/src/main/java/com/bibin/visioneye/voice/VoiceController.kt`): Single-utterance state machine exposed via `StateFlow<VoiceInputState>` and wired in `VisionEyeApplication.onCreate()`.
- **`SpeechRecognitionEngine` / `AndroidSpeechRecognitionEngine`** (`app/src/main/java/com/bibin/visioneye/voice/SpeechRecognitionEngine.kt`): Main-Looper wrapper around Android's `SpeechRecognizer` (default locale `en-IN`, `EXTRA_PARTIAL_RESULTS = false`).
- **`VoiceCommandRegistry` & `VoiceMatcher`** (`VoiceCommandRegistry.kt`, `VoiceMatcher.kt`): Context-scoped exact normalized command matcher (`screenContext` first, then global `What can I do here?`), invoked by screens via `DisposableEffect`.
- **`ScreenVoiceActions`** (`ScreenVoiceActions.kt`): Screen-specific factory defining canonical labels, aliases, and execution handlers.
- **`VoiceControlButton`** (`ui/components/VoiceControlButton.kt`): High-contrast Compose button handling `RECORD_AUDIO` permission and single-tap start/stop.
- **`DefaultSpeechController` & `DefaultSpeechEventArbitrator`** (`speech/`): Shared TTS queue enforcing `SpeechPriority` ordering (`IMMEDIATE_SAFETY > HIGH > USER_REQUESTED > NORMAL > BACKGROUND_INFO`) and supporting `suspendNonCriticalSpeech()`, `resumeNonCriticalSpeech()`, `notifyListeningActive()`, and `safetyInterruptedListening`.

---

## 2. Confirmed Lifecycle and Coordination Defects

| Defect | Location | Confirmed Behavior & Root Cause |
| :--- | :--- | :--- |
| **TTS listening coordination APIs unused** | `VoiceController.kt:198` | `DefaultVoiceController.startListening()` only called `speechController?.stop()` once; it never called `suspendNonCriticalSpeech()`, `resumeNonCriticalSpeech()`, or `notifyListeningActive()`. Ongoing/incoming obstacle TTS could talk during active microphone capture, risking self-recognition. |
| **Self-recognition overlap during startup cue** | `VoiceController.kt:214-217` | Called `speakFeedback("Listening")` immediately followed by `engine.startListening(...)` without waiting for the prompt utterance to finish on Android hardware. |
| **Unfenced recognition callbacks & double dispatch risk** | `VoiceController.kt`, `SpeechRecognitionEngine.kt` | No per-session generation/ID or single-consumption flag guarded `RecognitionCallback` (`onReadyForSpeech`, `onBeginningOfSpeech`, `onEndOfSpeech`, `onError`, `onResults`). Delayed or duplicate callbacks from cancelled sessions could mutate state or re-trigger execution. Additionally, `AndroidSpeechRecognitionEngine.startListening()` posted asynchronously without session cancellation checks. |
| **Unsynchronized `resetToIdleAfterDelay()`** | `VoiceController.kt:431` | Delayed `Idle` reset coroutines were neither stored/cancelled nor fenced by session ID, allowing a prior session's timer to clobber a newer `Listening` session. |
| **Missing mode-change & background cleanup** | `VisionEyeApplication.kt`, `MainActivity.kt` | `DefaultVoiceController` was not registered with `ModeManager` (`addListener`) and did not cancel on `MainActivity.onStop()`. Switching modes or backgrounding could leave listening or TTS suspension active. |
| **NAVIGATE voice command gaps** | `ScreenVoiceActions.kt` | `CAMERA_NAVIGATE` lacked `"What is ahead?"` aliases, `"Start obstacle detection"`, `"Repeat"`, `"Stop speaking"`, mode-switching commands (`"Read mode"`, `"Currency mode"`, `"People mode"`), and `"Go home"`. `camera_navigate_status` did not verify frame age or active track recency cleanly. |
| **Incomplete `SpeechRecognizer` error mapping** | `VoiceController.kt:272-277` | Only matched substrings for `"No speech"`, `"permission"`, and `"Network"`, omitting explicit handling for `ERROR_RECOGNIZER_BUSY`, `ERROR_AUDIO`, `ERROR_NO_MATCH`, `ERROR_SERVER`, and `ERROR_CLIENT`. |

---

## 3. Implemented Microphone and TTS Coordination

- **Suspension on Start (`DefaultVoiceController.startListening()`)**:
  - Acquires `listeningLockHeld`, calls `speechController?.notifyListeningActive(true)` and `speechController?.suspendNonCriticalSpeech("voice_listening")`.
  - On real device capture (`waitForCueBeforeCapture = true`), announces `"Listening"` cleanly via `SpeechSource.VOICE` and waits for TTS utterance completion (`playPromptAndWaitCompletion`, capped at `900ms` + `120ms` tail) **before** calling `suspendNonCriticalSpeech("voice_listening")` and `engine.startListening(...)`. On synchronous JVM test mocks (`MockSpeechRecognitionEngine`), runs synchronously to keep test execution deterministic.
- **Eviction of Stale Pre-Listening Obstacle Alerts (`DefaultSpeechController.suspendNonCriticalSpeech()`)**:
  - Cancels pending `SpeechSource.OBSTACLE` items below `IMMEDIATE_SAFETY` (`cancelPendingMatchingLocked`) when suspension activates so pre-listening obstacle warnings cannot play stale when `resumeNonCriticalSpeech()` runs later.
  - Preserves OD-3D `ttlMs` / `pendingAlertMaxAgeMs` expiration and session fencing.
- **Guaranteed Restoration (`releaseTtsListeningCoordinationLocked()`)**:
  - Executed on **every** terminal path: command completion (immediately before speaking command result at `SpeechPriority.USER_REQUESTED`), recognition error, `cancel()`, watchdog timeout, permission denial, mode transition (`onModeChanged`), and app backgrounding (`onAppBackgrounded`).

---

## 4. Recognition Session Ownership

- Added `sessionSequence: AtomicLong` in both `DefaultVoiceController` and `AndroidSpeechRecognitionEngine`:
  - Each `startListening()` (and `StartDictation` capture) allocates a unique `sessionId`, binds `SessionRecognitionCallback(sessionId)` to the engine, and records `activeSessionScreenContext`.
  - `cancel()`, `destroy()`, `onModeChanged()`, `onAppBackgrounded()`, and `handleSessionError()` advance `sessionSequence`, immediately causing any pending `Handler.post` start calls or delayed `RecognitionListener` callbacks from prior sessions to be ignored.
  - `idleResetJob` is tracked and cancelled on new sessions and fenced by `if (activeSessionId == expectedSessionId)`.

---

## 5. Duplicate Command & Self-Recognition Prevention

- `activeSessionResultConsumed` ensures a completed or errored recognition session executes at most **once**.
- Added `RecognitionCallback.onPartialResults()` which is **explicitly ignored** for command matching (`handleSessionPartialResults` only updates diagnostics), preventing partial transcripts from triggering commands.
- `activeSessionScreenContext` is re-verified before both matching (`registry.match`) and execution dispatch, discarding results if the user switched screens before recognition finished.
- Rapid duplicate `startListening()` taps while `Listening`, `Dictating`, or `startupCueJob?.isActive` are ignored cleanly.
- **Acoustic echo limitation**: Even with `"Listening"` completed prior to mic open and obstacle TTS suspended during listening, residual Bluetooth earbud/speaker acoustic delay or loud environmental speech (`IMMEDIATE_SAFETY` alerts) remains physically testable only on the POCO F5.

---

## 6. Supported NAVIGATE Commands and Aliases

Updated `ScreenVoiceActions.kt` (`main_navigate` alias + `createCameraAssistanceActions()`):

- **`camera_stop`** (`STOP CAMERA`): `"Stop camera"`, `"Stop"`, `"Exit camera"`, `"Close camera"`, `"Back"`, plus in `NAVIGATE`: `"Stop obstacle detection"`, `"Go home"`, `"Return home"`, `"Home"`.
- **`camera_navigate_start`** (`START OBSTACLE DETECTION`): Starts camera if `Idle`/`Paused`/`Error`, otherwise reports live readiness via `buildNavigateStatusMessage()`.
- **`camera_navigate_status`** (`NAVIGATE`): Aliases `"Status"`, `"Obstacle status"`, `"What is ahead"`, `"What is ahead?"`, `"What's ahead"`, `"What's ahead?"`, `"What is in front"`, `"Scan ahead"`.
  - Uses `cameraState`, `yoloState`, `diagnostics`, frame monotonic age (`maxFrameAgeMs = 5000L`), and current non-missing `relevantObstacles` (never using `TEMPORARILY_MISSING`/`EXPIRED` tracks, and never claiming empty detections imply a safe/clear path).
- **`camera_navigate_repeat`** (`REPEAT`): Repeats `lastCompletedMessage ?: activeAlertMessage` **only** when camera/detector are live and fresh AND at least one track ID in `associatedTrackIds` remains active in `trackingDiagnostics.activeTrackIds` and `relevantObstacles` within `repeatMaxAgeMs`; otherwise replies `"Previous warning is no longer current. <fresh status>"`.
- **`camera_stop_speaking`** (`STOP SPEAKING`): Calls `onStopSpeaking?.invoke()` -> `voiceController.stopSpeakingOutput()` -> `speechController.stop()`, halting current non-emergency speech without disabling future alerts or cancelling `SOS`/`IMMEDIATE_SAFETY`.
- **`camera_switch_read` / `camera_switch_currency` / `camera_switch_people`**: Hands-free mode transitions from `NAVIGATE` when `onSwitchMode` is supplied (`VisionEyeApp` -> `modeManager.setMode(...)`).

---

## 7. Error Recovery Behavior

`DefaultVoiceController.mapErrorFeedback()` handles all Android `SpeechRecognizer` error codes cleanly without auto-reopening the microphone loop or repeating error speech:
- `ERROR_SPEECH_TIMEOUT` / `"No speech"`: `"No speech detected. Tap Speak a command to try again."`
- `ERROR_NO_MATCH`: `"I did not hear a matching command. Tap Speak a command to try again."`
- `ERROR_INSUFFICIENT_PERMISSIONS` / `"permission"`: `"Microphone permission is required."`
- `ERROR_RECOGNIZER_BUSY` / `"busy"`: resets recognizer via `engine.cancel()` and prompts `"Speech recognizer was busy. Please try again."`
- `ERROR_AUDIO`: `"Audio capture error. Please check the microphone."`
- `ERROR_NETWORK`, `ERROR_NETWORK_TIMEOUT`: `"Network error during speech recognition."` (does not claim guaranteed offline availability when network is required).
- `ERROR_SERVER`, `ERROR_CLIENT`: `"Speech recognition service is unavailable right now."`

Every error path restores `resumeNonCriticalSpeech()`, `notifyListeningActive(false)`, updates `VoiceInputState.Error`, and schedules a session-fenced return to `VoiceInputState.Idle`.

---

## 8. Emergency Speech Interaction

- `DefaultVoiceController` observes `speechController.coordinationState` in `safetyObserverJob`:
  - When `coord.safetyInterruptedListening` becomes `true` (an `IMMEDIATE_SAFETY` / `SOS` speech event preempted listening), active recognition cancels immediately (`engine.cancel()`), restores `resumeNonCriticalSpeech()` / `notifyListeningActive(false)`, calls `speechController.acknowledgeSafetyInterruption()`, resets to `Idle`, and records `"Safety announcement interrupted recognition"`.
- `EMERGENCY SOS` / `TRIGGER SOS` requires exact normalized match on its screen context (never triggered by partial recognition) and preserves existing SOS confirmation/countdown behavior.

---

## 9. Cross-Mode Regression Considerations

- Registered `DefaultVoiceController` as a `ModeChangeListener` on `ModeManager` (`VisionEyeApplication.kt`) and wired `MainActivity.onStop()` -> `onAppBackgrounded()`.
- `onModeChanged()` terminates active recognition cleanly without invoking `speechController.stop()` (allowing `DefaultSpeechController.onModeChanged()` to manage cross-mode announcements and `SOS` continuity independently).
- Optional defaulted parameters (`onSwitchMode`, `onStopSpeaking`, `waitForCueBeforeCapture`, `voiceController`) preserve full compatibility with `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`, and existing Compose previews/tests.

---

## 10. Diagnostics

Added `VoiceCoordinationDiagnostics` (`StateFlow` on `VoiceController`) exposing:
- `recognitionState` (`Idle`, `StartingRecognition`, `Listening`, `Dictating:*`, `Processing`, `SpeakingResult`, `Error`, `RequestingPermission`, `PartialSpeech`)
- `activeSessionId`
- `microphonePermissionGranted`
- `speechSuspendedForListening`
- `listeningActive`
- `lastRecognitionError`
- `lastCommandType` (action ID or `NO_MATCH` / `DICTATION:<field>`, never raw free-form transcripts or mic audio)
- `lastCommandOutcome`
- `lastSessionTerminationReason`
- `offlineRecognitionAvailable`

Surfaced in `CameraTestScreen` metrics card and diagnostic clipboard report export cleanly without cluttering production `CameraAssistanceScreen`.

---

## 11. Modified Files

| File | Summary of OD-4A Changes |
| :--- | :--- |
| `app/src/main/java/com/bibin/visioneye/speech/DefaultSpeechController.kt` | Flushed non-critical pending `OBSTACLE` queue items inside `suspendNonCriticalSpeech()` to prevent stale post-listening playback. |
| `app/src/main/java/com/bibin/visioneye/voice/SpeechRecognitionEngine.kt` | Added `onPartialResults()` callback, session-generation fencing in `AndroidSpeechRecognitionEngine`, and pre-start duplicate cancellation. |
| `app/src/main/java/com/bibin/visioneye/voice/VoiceController.kt` | Added `VoiceCoordinationDiagnostics`, session ownership, TTS suspension/restoration (`suspendNonCriticalSpeech`/`notifyListeningActive`), pre-capture prompt timing, `safetyInterruptedListening` observer, single-shot result/error handling, `ModeChangeListener` + `onAppBackgrounded()`, `stopSpeakingOutput()`, and full error code mapping. |
| `app/src/main/java/com/bibin/visioneye/voice/ScreenVoiceActions.kt` | Added `"Start obstacle detection"` alias, `camera_navigate_start`, `"What is ahead?"` aliases, freshness-gated `camera_navigate_repeat`, `camera_stop_speaking`, mode switches from `NAVIGATE`, `"Go home"` aliases, and `buildNavigateStatusMessage()`. |
| `app/src/main/java/com/bibin/visioneye/ui/components/VoiceControlButton.kt` | Reflected `"Starting voice..."` vs `"Listening..."` accurately from `VoiceInputState.Listening`. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt` | Wired `onSwitchMode` and `onStopSpeaking` into `ScreenVoiceActions.createCameraAssistanceActions()`. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | Surfaced `VoiceCoordinationDiagnostics` metrics and export block. |
| `app/src/main/java/com/bibin/visioneye/ui/VisionEyeApp.kt` | Wired `onSwitchMode` to `CameraAssistanceScreen` and `voiceController` to `CameraTestScreen`. |
| `app/src/main/java/com/bibin/visioneye/VisionEyeApplication.kt` | Registered `voiceController` on `modeManager` via `addListener(vc)`. |
| `app/src/main/java/com/bibin/visioneye/ui/MainActivity.kt` | Cancelled active voice session via `onAppBackgrounded()` in `onStop()`. |
| `app/src/test/java/com/bibin/visioneye/voice/VoiceControllerTest.kt` | Updated `FakeVoiceSpeechController` and added 5 OD-4A coordination/fencing/dedup tests. |
| `app/src/test/java/com/bibin/visioneye/voice/ScreenVoiceActionsTest.kt` | Added `cameraNavigate_statusAndRepeatPreventStaleOrUnsafeClaims()`. |
| `docs/modes/OD_4A_VOICE_COORDINATION_REPORT.md` | Created this implementation report. |

---

## 12. New or Updated Test Cases

Added (unexecuted — pending manual Android Studio test run):
- `VoiceControllerTest`:
  - `startListening_suspendsNonCriticalSpeechAndRestoresOnCompletion`
  - `recognitionError_restoresSpeechSuspensionCleanly`
  - `partialAndDuplicateResults_executeCommandAtMostOnce`
  - `obsoleteCallbacksAfterCancel_areIgnoredAndSuspensionReleased`
  - `modeChangeDuringListening_cancelsSessionAndRestoresTts`
- `ScreenVoiceActionsTest`:
  - `cameraNavigate_statusAndRepeatPreventStaleOrUnsafeClaims`

---

## 13. Remaining Limitations

- **Unverified compilation & test run**: No Gradle commands or test suites were run.
- **Physical acoustic echo & Bluetooth routing**: Hardware microphone/TTS turnaround timing (`playPromptAndWaitCompletion` `120ms` tail) and POCO F5 + Bluetooth SCO/A2DP behavior have not been measured on physical hardware (Bluetooth routing improvements are deferred).
- **Offline speech recognition**: Depends on POCO F5 OS on-device speech pack availability; network errors still occur if on-device packs are absent.

---

## 14. Manual Android Studio Validation Plan

Execute manually in Android Studio on the **POCO F5**:

1. **Sync & Build**: Open `VisionEye` in Android Studio (Java 21 JBR at `D:\UserData\AndriodStudio\jbr`) and run **Build -> Make Project** (`debug`).
2. **Unit Tests**: Run `app/src/test/java/com/bibin/visioneye/voice/` (`VoiceControllerTest`, `ScreenVoiceActionsTest`, `VoiceCommandRegistryTest`, `VoiceMatcherTest`) plus `speech/` and `fusion/decision/` tests cleanly.
3. **Physical POCO F5 Checks (`NAVIGATE` + `CameraTestScreen`)**:
   - **Self-recognition & TTS suspension**: Point rear camera at an active scene (with `Person` / `Chair` alerts firing), tap `Speak a command`, verify TTS pauses during `Listening` and `"Listening"` itself does not trigger any false command.
   - **Resume without stale replay**: Wait >5s while muted or walk away from the object, cancel or fail recognition, and confirm the disappeared object's pre-listening warning does NOT speak after `Listening` ends.
   - **NAVIGATE commands**: Test `"What is ahead?"`, `"Status"`, `"Repeat"` (both active object and after object leaves), `"Stop speaking"` (mid-announcement, confirming future obstacles still announce cleanly), `"Read mode"`, `"Currency mode"`, `"People mode"`, and `"Stop obstacle detection"` / `"Go home"`.
   - **Error & lifecycle paths**: Test silent timeout (`No speech detected`), rapid double-tap on `Speak a command`, pressing Home (`onStop()` -> `onAppBackgrounded()`), and triggering `EMERGENCY SOS` mid-listening; confirm `CameraTestScreen` shows `suspended=false` and `Idle` recovery afterward.

---

## 15. Git Diff Summary

Working tree (`HEAD` at `b869513`) contains 12 modified Kotlin files (`+1209 / -194` lines) plus `docs/modes/OD_4A_VOICE_COORDINATION_REPORT.md` untracked. No dependencies, models, Gradle configs, or unrelated assistance mode behaviors were changed, and no commits or pushes were executed.
