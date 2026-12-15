# VisionEye — OD-4B: Accessibility, Haptics and Environmental Feedback Report

> **Scope & Verification Notice**: This report documents **source-code modifications and static analysis** completed during **OD-4B**. Per project constraints (`AGENTS.md`, `.agents/rules/development-rules.md`), **no Gradle builds, JVM tests, instrumentation tests, or emulator runs were executed**, and physical validation on the **POCO F5** has not yet been performed. Compilation, TalkBack focus ordering, haptic feedback behavior, and indoor/outdoor Y-plane lighting thresholds remain pending manual Android Studio testing.

---

## 1. Previous Accessibility Implementation

Before OD-4B:
- `VisionComponents.kt` and `VoiceControlButton.kt` already enforced `>= 48.dp` touch targets (`PrimaryTouchTarget = 72.dp`, `SecondaryTouchTarget = 56.dp`), high-contrast dark surfaces, `Role.Button` / `heading()`, and `hideFromAccessibility()` on `VisionVectorIcon`.
- However, `CameraAssistanceScreen.kt`:
  - Displayed technical telemetry in production `NAVIGATE` mode (`"${detections.size} object(s) • ${tr.confirmedTrackCount}/${tr.activeTrackCount} tracked • ${yoloState.alertStatus}"` and internal comma-separated `AlertCandidate.message` strings).
  - Lacked on-screen accessible production controls for `Status`, `Repeat`, and `Stop speech`, and did not expose `Start visual assistance` when `CameraState.Idle` or `Paused`.
  - Left `PreviewView` (`AndroidView`) and `DetectionOverlay` (`Canvas`) without explicit accessibility suppression.
  - Did not manage `FLAG_KEEP_SCREEN_ON` / `View.keepScreenOn` for foreground `NAVIGATE` assistance.
  - Had no restrained haptic feedback transitions (no haptic usage existed anywhere in the app outside `UserPreferences.hapticFeedbackEnabled = true`).
  - Had no environmental luminance or poor-visibility guidance.

---

## 2. Confirmed Accessibility Defects

| Defect | Location | Confirmed Behavior & Impact |
| :--- | :--- | :--- |
| **Developer telemetry in production NAVIGATE UI** | `CameraAssistanceScreen.kt:392-398` | Showed track confirmation counts (`confirmedTrackCount/activeTrackCount`) and raw `alertStatus` (`COOLDOWN`, `STABILIZING`) instead of concise user-facing text. |
| **Missing on-screen NAVIGATE speech/status controls** | `CameraAssistanceScreen.kt` (`ModeResultAndActionPanel`) | Sighted/TalkBack touch navigation could toggle boxes or return home, but lacked dedicated buttons for `Status`, `Repeat`, `Stop speech`, and restarting from `Paused`/`Idle`. |
| **Camera surface & overlay exposed in accessibility tree** | `CameraAssistanceScreen.kt:184, 619` | `PreviewView` and `DetectionOverlay` (`Canvas`) lacked `IMPORTANT_FOR_ACCESSIBILITY_NO` and `.clearAndSetSemantics {}`. |
| **Missing foreground screen-awake lifecycle** | `CameraAssistanceScreen.kt` | No `keepScreenOn` or `FLAG_KEEP_SCREEN_ON` existed during active continuous camera assistance, allowing screen timeout to interrupt `NAVIGATE` assistance. |
| **Missing restrained haptic feedback** | `CameraAssistanceScreen.kt`, `UserPreferences.kt` | `UserPreferences.hapticFeedbackEnabled` was defined but unused; no tactile confirmation existed for voice activation, command completion, failure, or assistance stop. |
| **No poor-visibility guidance** | `YoloFrameAnalyzer.kt`, `CameraAssistanceScreen.kt` | Near-dark or occluded scenes gave identical empty-frame feedback with no lighting caveat. |

---

## 3. Accessible Production Controls

In `CameraAssistanceScreen.kt` (`ModeResultAndActionPanel` -> `VisionMode.NAVIGATE`), all production actions meet `>= 56.dp` height (`SecondaryTouchTarget` / `PrimaryTouchTarget`), use `VisionPrimaryButton` / `VisionSecondaryButton` (with explicit `contentDescription`, `stateDescription`, and `enabled`), and reuse existing controllers/voice actions with zero duplicate business logic:

- **Voice activation & Home**: `VisionHomeAndVoiceBar` (`VoiceControlButton` + `"Home"`) + header `"Back to Home"`.
- **Assistance status (`"Status"`)**: Reuses registered voice action `"camera_navigate_status"` via `voiceController.executeActionById("camera_navigate_status")` (speaking live readiness and active obstacles).
- **Repeat current valid alert (`"Repeat"`)**: Reuses `"camera_navigate_repeat"` via `voiceController.executeActionById("camera_navigate_repeat")` (checks track freshness; never replays expired warnings).
- **Stop speech (`"Stop speech"`)**: Reuses `"camera_stop_speaking"` / `voiceController.stopSpeakingOutput()` to halt non-emergency speech immediately without disabling future alerts.
- **Retry / Start visual assistance**: `"Retry camera"` (`CameraState.Error`), `"Start visual assistance"` (`CameraState.Idle`/`Paused`), and `"Retry detection"` (`!yoloState.isReady && !yoloState.isInitializing`), disabled during active initialization (`enabled = !yoloState.isInitializing`, `stateLabel = "Retrying"` / `"Available"`).
- **Overlay toggle (`"Show/Hide visual boxes"`)**: `stateLabel = "Shown"` / `"Hidden"`.

---

## 4. TalkBack and Compose Semantics Changes

- **`DetectionOverlay`**: Wrapped `Canvas` in `.clearAndSetSemantics {}` so dynamic bounding-box updates never steal TalkBack focus or trigger accessibility events.
- **`PreviewView`**: Set `importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO`.
- **`VisionStatusIndicator`**: Passed `announceChanges = false` in `CameraAssistanceScreen` header and low-light banner so coarse UI chip updates do not duplicate or interrupt VisionEye's own TTS.
- **Heading & live-region hygiene**: Applied `semantics { heading() }` to primary assistance state title, did **not** attach `LiveRegionMode.Polite` to fast-changing detection text (avoiding TalkBack vs app TTS contention), and added optional `stateLabel` (`stateDescription`) support to `VisionSecondaryButton` (`VisionComponents.kt`).

---

## 5. Production vs. Diagnostic UI Separation

- **Production screen (`CameraAssistanceScreen.kt`)**: Shows clean OD-3D `spokenMessage` (`"Person ahead."`, `"Chair on the left."`), concise count + safety reminder (`"1 relevant obstacle(s) in view. Continue using your white cane."`), conservative low-light banner when triggered, and high-contrast accessible controls.
- **Developer/diagnostics (`CameraTestScreen.kt` + `CameraManager.buildDiagnosticReport()`)**: Retains track IDs, confirmed/active/missing/expired counts, confidence/association latency, spatial zone/overlap metrics, OD-3D announcement counters, OD-4A voice diagnostics, OD-4B sampled luma/stdDev/visibility status, and `keepScreenOn`/haptic state.

---

## 6. Haptic Feedback Policy

Implemented in `app/src/main/java/com/bibin/visioneye/ui/accessibility/AssistiveHapticPolicy.kt`:

- **Native platform API**: `NativeHapticFeedbackHelper.perform(view, eventType)` invokes `View.performHapticFeedback(..., flags = 0)` (`CONTEXT_CLICK`, `CONFIRM` on API 30+, `REJECT` on API 30+ with API 29 fallback). Strictly omits `FLAG_IGNORE_GLOBAL_SETTING` and requires zero extra manifest permissions (`VIBRATE` not added).
- **Preferences & system gating**: `AssistiveHapticTracker` checks both `hapticPreferenceEnabled` (`UserPreferences.hapticFeedbackEnabled`) and `NativeHapticFeedbackHelper.isSystemHapticEnabled(view)` (`View.isHapticFeedbackEnabled` + `Settings.System.HAPTIC_FEEDBACK_ENABLED`).
- **Restrained transitions only (`HapticEventType`)**:
  1. `VOICE_ACTIVATION`: Transition into active listening/dictating.
  2. `COMMAND_ACCEPTED`: Successful command completion (`lastCommandOutcome == "Success"`).
  3. `ASSISTANCE_FAILURE`: Deduplicated by `failureSignature` (`"CAMERA:<msg>"` / `"YOLO:<status>"`) — buzzes **once** per failure episode until cleared by recovery.
  4. `ASSISTANCE_STOPPED`: User stopping camera / exiting to Home.
- Enforces `minIntervalMs = 350L` cooldown and **never triggers** on frames, raw detections, tracked objects, or proximity alerts.

---

## 7. Screen-Awake Lifecycle

Implemented in `CameraAssistanceScreen.kt` using `LocalView.current`, `LifecycleEventObserver`, and `WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON`:

- `shouldKeepScreenOn` is `true` **only when**:
  - `currentMode.requiresCamera == true`
  - `hasCameraPermission == true`
  - Foreground lifecycle is at least `Lifecycle.State.STARTED` (`isForegroundStarted`)
  - Camera is not in `Error`, `Paused`, or `PermissionRequired`
  - Model is not in terminal failure (`MODEL_MISSING`, `MODEL_LOAD_ERROR`, `MODEL_SCHEMA_MISMATCH`, `CLOSED`)
- `DisposableEffect(shouldKeepScreenOn, hostView)` updates both `hostView.keepScreenOn` and `activity?.window` `FLAG_KEEP_SCREEN_ON`, and clears both unconditionally on `onDispose` (exit to Home, mode change, or backgrounding). Unrelated screens retain default OS timeout; no CPU `WakeLock` is used.

---

## 8. Visibility Assessment Methodology

Implemented **`VisibilityAssessor`** (`app/src/main/java/com/bibin/visioneye/ai/VisibilityAssessor.kt`) invoked on the background analysis executor inside `YoloFrameAnalyzer.analyze(frame)` before `frame.toBitmap()`:

- **Zero-Bitmap bounded Y-plane sampling**: Reads a `16 x 16` strided grid (`<= 256` luminance bytes) from `VisionFrameData.Yuv420_888.yPlane` or `VisionFrameData.Nv21.bytes` into stack accumulators (`meanLuma` and `lumaStdDev`) with zero heap allocation and zero retained buffer references. Skips cleanly if `frame` format/planes do not support Y sampling.
- **Temporal hysteresis & cooldown**: Transitions `UNKNOWN / ADEQUATE -> LIMITED` only after `enterPersistenceFrames = 5` dark/low-contrast frames, and exits back to `ADEQUATE` only after `exitPersistenceFrames = 4` bright frames above `lowLuminanceExitThreshold`.
- **Conservative messaging**: Speaks `"Visibility may be limited. Try better lighting."` at `SpeechPriority.BACKGROUND_INFO` once per transition (minimum `warningCooldownMs = 20_000L`), never claims adequate lighting guarantees accuracy/safety, and never toggles the flashlight automatically.

---

## 9. Configuration Values and Assumptions

In `VisibilityConfig` (`VisibilityAssessor.kt`, **provisional until POCO F5 indoor/outdoor testing**):
- `sampleGridSize = 16` (256 pixels max per analyzed ~5 FPS frame)
- `lowLuminanceEnterThreshold = 38f` (8-bit Y `[0..255]`)
- `lowLuminanceExitThreshold = 52f` (hysteresis gap avoids UI/speech flicker)
- `lowContrastStdDevThreshold = 14f` (catches near-dark occluded lens / featureless scenes)
- `enterPersistenceFrames = 5`, `exitPersistenceFrames = 4`
- `warningCooldownMs = 20_000L`

In `AssistiveHapticTracker`: `minIntervalMs = 350L`.

---

## 10. Camera and Model Failure Presentation

`CameraAssistanceScreen.kt` (`ModeResultAndActionPanel`) explicitly separates and renders all required states without inferring safe paths from zero detections:
1. **Starting visual assistance** (`CameraState.Initializing`)
2. **Camera ready — model initializing** (`yoloState.isInitializing`)
3. **Active visual assistance** (live `relevantObstacles.firstOrNull()?.spokenMessage` or `"No objects detected at the moment"`, plus cane reminder)
4. **Limited visibility** (`yoloState.visibilityDiagnostics.warningActive` warning chip)
5. **Camera unavailable** (`CameraState.Error` with accessible `"Retry camera"`)
6. **Model unavailable** (`MODEL_MISSING`, `MODEL_LOAD_ERROR`, `MODEL_SCHEMA_MISMATCH`, `CLOSED` with `"Retry detection"`)
7. **Inference interrupted** (`INFERENCE_ERROR` or `isFrameStale`)
8. **Visual assistance stopped** (`CameraState.Idle` or `Paused` with `"Start visual assistance"`)

---

## 11. Diagnostic Changes

- **`AccessibilityDiagnosticsState`** (`AssistiveHapticPolicy.kt`, exposed via `CameraController.accessibilityDiagnostics`): `keepScreenOnActive`, `hapticPreferenceEnabled`, `systemHapticAvailable`, `latestHapticEvent`, `accessibilityErrorState`.
- **`VisibilityDiagnostics`** (`VisibilityAssessor.kt`, exposed via `YoloDebugState.visibilityDiagnostics`): `status`, `meanLuma`, `lumaStdDev`, `warningActive`, `latestWarningMessage`, `lastSampleTimestampMs`, `sampleCount`.
- Surfaced cleanly in `CameraManager.buildDiagnosticReport()` and `CameraTestScreen` metrics card.

---

## 12. Modified Files

| File | Summary of OD-4B Changes |
| :--- | :--- |
| `app/src/main/java/com/bibin/visioneye/ai/VisibilityAssessor.kt` | New bounded Y-plane luma sampler (`VisibilityConfig`, `VisibilityDiagnostics`, hysteresis + cooldown). |
| `app/src/main/java/com/bibin/visioneye/ui/accessibility/AssistiveHapticPolicy.kt` | New restrained transition-gated haptic tracker (`AssistiveHapticTracker`, `HapticEventType`, `AccessibilityDiagnosticsState`, `NativeHapticFeedbackHelper`). |
| `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` | Integrated `VisibilityAssessor` into `analyze()` and session reset paths; added `visibilityDiagnostics` to `YoloDebugState`. |
| `app/src/main/java/com/bibin/visioneye/camera/CameraController.kt` | Added `accessibilityDiagnostics` StateFlow and `updateAccessibilityDiagnostics()`. |
| `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | Stored `accessibilityDiagnostics` and appended `visibility:` + `accessibility:` lines in `buildDiagnosticReport()`. |
| `app/src/main/java/com/bibin/visioneye/voice/VoiceController.kt` | Added `executeActionById()` to reuse registered actions cleanly from UI buttons. |
| `app/src/main/java/com/bibin/visioneye/ui/components/VisionComponents.kt` | Added `stateLabel` semantics support to `VisionSecondaryButton`. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt` | Simplified NAVIGATE production card, added accessible `Status`/`Repeat`/`Stop speech`/`Start` controls, hid overlay/preview from TalkBack, wired restrained haptics and lifecycle-scoped `keepScreenOn` + `FLAG_KEEP_SCREEN_ON`. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | Added `Visibility` and `Accessibility & haptics` diagnostic lines. |
| `app/src/test/java/com/bibin/visioneye/ai/VisibilityAndHapticPolicyTest.kt` | Added unit tests covering `VisibilityAssessor` hysteresis/cooldown/reset and `AssistiveHapticTracker` preferences/cooldown/error dedup. |
| `docs/modes/OD_4B_ACCESSIBILITY_REPORT.md` | Created this implementation report. |

---

## 13. New or Updated Tests

- Added **`app/src/test/java/com/bibin/visioneye/ai/VisibilityAndHapticPolicyTest.kt`** (not executed):
  - `visibilityAssessor_usesHysteresisPersistenceAndCooldown`
  - `visibilityAssessor_resetClearsWarningAndState`
  - `hapticTracker_respectsPreferencesSystemStateCooldownAndErrorDedup`

---

## 14. Cross-Mode Regression Considerations

- **Other modes (`READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`)**: Camera `READ`/`CURRENCY`/`PEOPLE` panels inside `CameraAssistanceScreen` preserve their existing controls cleanly while gaining proper foreground `keepScreenOn` and failure haptics. No mode logic or UI was redesigned.
- **OD-3D & OD-4A preserved**: Spoken priority rules, session fencing, `suspendNonCriticalSpeech()` / `resumeNonCriticalSpeech()` coordination, and single-shot command matching remain intact.

---

## 15. Remaining Limitations

- **Unverified compilation, tests & TalkBack audit**: Requires manual Android Studio build + TalkBack exploration on POCO F5.
- **Provisional luminance thresholds**: `38f` / `52f` / `14f` Y-plane constants depend on POCO F5 rear sensor auto-exposure / ISP behavior and must be validated in low-light rooms, nighttime sidewalks, and backlit doorways.
- **System haptic settings & Bluetooth/vibration motor feel**: `View.performHapticFeedback()` effectiveness depends on user MIUI/Android Touch Feedback settings and physical device motor response.

---

## 16. Manual Android Studio Validation Plan

Execute manually in Android Studio on the **POCO F5**:

1. **Sync & Build**: Open `VisionEye` in Android Studio (Java 21 JBR at `D:\UserData\AndriodStudio\jbr`) and run **Build -> Make Project** (`debug`).
2. **Unit Tests**: Run `VisibilityAndHapticPolicyTest`, `VoiceControllerTest`, `ScreenVoiceActionsTest`, `SpeechEventArbitratorTest`, and `fusion/decision/` tests cleanly.
3. **TalkBack & Controls Validation on POCO F5 (`NAVIGATE`)**:
   - Enable **TalkBack** -> swipe top-to-bottom on `CameraAssistanceScreen`; confirm clean focus order (`Back to Home`, `"Obstacle Detection"`, status card heading, `Retry`/`Status`/`Repeat`/`Stop speech`/`Show-Hide visual boxes`, `Speak a command`, `Home`) with ZERO bounding-box or `PreviewView` focus stops, and verify `Status` / `Repeat` / `Stop speech` buttons work reliably without duplicated speech chatter.
4. **Haptic Validation**:
   - Confirm short tactile pulse on tapping `Speak a command`, command success, camera/model failure (once per error), and `Home` stop — zero pulses while streaming frames or detecting obstacles; disable system Touch Feedback and verify haptics remain silent.
5. **Screen-Awake & Low-Light Validation**:
   - Verify display stays awake during active foreground `NAVIGATE`, and screen timeout resumes after pressing `Home`, switching modes, backgrounding (`ON_STOP`), or simulating `CameraState.Error`.
   - Cover lens / enter dimly lit room (~1–2 seconds) and verify `"Visibility may be limited. Try better lighting."` banner & single gentle prompt appear once (`CameraTestScreen` shows `meanLuma`, `stdDev`, `keepAwake=true`, `lastHaptic`), then clear smoothly under bright lighting.

---

## 17. Git Diff Summary

Cumulative uncommitted working tree contains OD-4A + OD-4B changes cleanly (`16` modified files `+1620 / -249`, plus untracked `VisibilityAssessor.kt`, `AssistiveHapticPolicy.kt`, `VisibilityAndHapticPolicyTest.kt`, `OD_4A_VOICE_COORDINATION_REPORT.md`, and `OD_4B_ACCESSIBILITY_REPORT.md`). Zero dependencies, AI model files, or Gradle configs were touched, and no commits or pushes were executed.
