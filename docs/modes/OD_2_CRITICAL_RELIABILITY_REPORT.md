# VisionEye — OD-2: Obstacle Detection Critical Reliability Implementation Report

**Date:** 2026-12-15  
**Target Hardware:** POCO F5, built-in rear camera (CameraX), built-in microphone, Bluetooth earbuds (intended audio output). External USB webcam/mic remains deferred.  
**Verification Status:** Source-code edits and static cross-reference inspection completed. **Compilation and physical hardware validation on POCO F5 have NOT been executed yet** (manual validation in Android Studio is required by project rules).

---

## 1. Reviewed Audit Findings & Task 0 Baseline Confirmation

### 1.1 Baseline Confirmation (Task 0)
Inspection of the working tree (`git diff --stat`) before OD-2 edits confirmed that **Phase 2R smartphone-only cleanup has NOT been completed** in the repository:
- External USB / UVC diagnostic files remain present and modified in the user's working tree: `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`, `app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`, `camera/usb/UsbDeviceDiagnostics.kt`, `camera/uvc/DirectUvcContract.kt`, `camera/external/CameraHardwareInspector.kt`, `camera/frame/UvcFrameAdapter.kt`, `camera/frame/DiagnosticFrameConsumer.kt`, and `ui/screens/CameraTestScreen.kt`.
- `CameraManager` continues to retain both the production `DEFAULT_BACK_CAMERA` pipeline and the debug-only USB/UVC diagnostic methods.
- Per OD-2 constraints, all unrelated user changes and USB diagnostic files were preserved untouched, and no broad USB refactoring was undertaken.

### 1.2 Scope of OD-2 Audit Findings Addressed
OD-2 implements the critical reliability fixes (`DEF-01` through `DEF-06`) identified in [OBSTACLE_DETECTION_AUDIT.md](file:///c:/Users/benny/College/VisionEye/docs/modes/OBSTACLE_DETECTION_AUDIT.md), while deferring OD-3 tracking upgrades, spatial/corridor heuristics, Bluetooth audio tuning, and allocation optimizations.

---

## 2. Actual Defects Confirmed in Source

1. **`DEF-01` — Permanent speech suppression:** `DefaultSpeechEventArbitrator.spokenSemanticKeys` added keys on speak (`SpeechEventArbitrator.kt`), and `onObjectDisappeared()` had zero callers anywhere in `app/src/main`. Also, `spokenSemanticKeys` was populated even if `speechController.submit()` rejected the event, and `DefaultDecisionEngine` removed `className` from `lastSpokenPositions` when one instance of a multi-instance class disappeared.
2. **`DEF-02` — Misleading `"Path clear"` claim:** `ScreenVoiceActions.createCameraAssistanceActions()` (`camera_navigate_status`) spoke `"Path clear. Scanning forward for obstacles."` whenever `yolo.detections.size == 0`, regardless of camera error, model missing/load/schema failure, initialization state, or COCO blind spots.
3. **`DEF-03` — Silent production camera failures:** `CameraManager.attachCameraXStateObserver()` only propagated `CameraXCameraState` errors when `isDiagnosticSessionActive && isExternal` was true, ignoring production rear-camera errors and unexpected camera closures. Neither permission denial, binding failure, nor frame stalls spoke unavailability alerts.
4. **`DEF-04` — Main-thread YOLO initialization:** `VisionEyeApplication.onCreate()` constructed `CameraManager` -> `YoloFrameAnalyzer` -> `YoloFrameAnalyzer.init` -> `YoloV8Detector.initialize()`, synchronously memory-mapping `yolov8n.tflite`, constructing TFLite `Interpreter`, validating tensors, and allocating buffers on the UI main thread at app startup.
5. **`DEF-05` — Permanent inference failure:** `YoloV8Detector.detect()` moved `_state` permanently to `DetectorState.InferenceError` on any exception, causing `YoloFrameAnalyzer.analyze()` to return early forever with no bounded recovery, frame validity distinction, or manual retry action.
6. **`DEF-06` — Detection HUD flicker during cooldown:** `DefaultDecisionEngine` omitted stabilized active obstacles from `selectedAlerts` during the 2500 ms speech cooldown, and `CameraAssistanceScreen` drove its primary HUD banner and `DetectionOverlay` badges exclusively from `yoloState.selectedAlerts`, causing the HUD to revert to `"Scanning path ahead"` every cooldown window and `LiveRegionMode.Polite` to trigger TalkBack double-speech.

---

## 3. DEF-01 Correction (Permanent Speech Suppression)

- **`fusion/decision/DecisionEngine.kt` (`DisappearedObject`, `DecisionResult`, `DefaultDecisionEngine.process`)**:
  - Added `DisappearedObject(trackId, className, lastPosition, lastProximity)` and exposed `disappearedObjects: List<DisappearedObject>` on `DecisionResult` (including on the `detections.isEmpty()` early-return path so expired tracks are always reported).
  - Updated `lastSpokenPositions.remove(...)` so clearing a stale track's class entry only occurs if no other active `TrackedObject` of the same class remains.
  - Preserved `cooldownPeriodMs` (2500 ms) and `objectDisappearanceTimeoutMs` (1000 ms) so temporary single-frame misses (`<= 1000 ms`) do not reset announcement state while genuine disappearances (`> 1000 ms`) do.
- **`speech/SpeechEventArbitrator.kt` (`SpeechEventArbitrator`, `DefaultSpeechEventArbitrator`)**:
  - Added `onAlertKeyDisappeared(className, position, proximity)` and promoted `onObjectDisappeared(className)` to the `SpeechEventArbitrator` interface (with default no-op implementations for test fakes).
  - Replaced unbounded `spokenSemanticKeys: MutableSet<String>` with `spokenSemanticTimestamps: MutableMap<String, Long>`, bounded by `MAX_SPOKEN_KEYS = 64` and defensive fallback TTL `spokenKeyRetentionMs = 30_000L` (`DEFAULT_SPOKEN_KEY_RETENTION_MS`), while clearing keys immediately on disappearance callbacks and mode/camera `clear()`.
  - Fixed `startSpeakingLocked()` so a semantic key is recorded in `spokenSemanticTimestamps` **only** when `speechController.submit(event).accepted` is `true` (rejected events such as `ENGINE_UNAVAILABLE` or `SUPPRESSED_LISTENING` do not poison future eligibility).
  - Removed per-frame duplicate rejection `Log.d` spam in `submit()`.
- **`ai/YoloFrameAnalyzer.kt` (`YoloFrameAnalyzer.analyze`)**:
  - Computes `activeKeys` and `activeClasses` from `decisionResult.relevantObstacles` and invokes `speechEventArbitrator.onAlertKeyDisappeared(...)` / `onObjectDisappeared(...)` for expired tracks whose keys/classes are no longer active.
- **Limitation (documented per Task 1):** `SpeechEventArbitrator` keys remain semantic (`className|position|proximity`) when `trackId` is `null` (preserving `SpeechEventArbitratorTest` compatibility); if two identical objects occupy the exact same zone and proximity simultaneously and one leaves while the other stays, `activeKeys` intentionally keeps the key suppressed until the remaining object leaves or escalates.

---

## 4. DEF-02 Correction (Misleading Path-Clear Response)

- **`voice/ScreenVoiceActions.kt` (`createMainScreenActions`, `createCameraAssistanceActions` -> `camera_navigate_status`)**:
  - Removed `"Path clear. Scanning forward for obstacles."` completely.
  - Updated `camera_navigate_status` to inspect `cameraController.state.value`, `cameraController.yoloState.value`, and `cameraController.diagnostics.value`, distinguishing:
    - Permission required -> `"Camera permission is required for visual assistance."`
    - `CameraState.Error` -> `"Camera unavailable. Visual assistance stopped."`
    - `CameraState.Idle` / `Paused` -> `"Camera is not active. Visual assistance stopped."`
    - `CameraState.Initializing` -> `"Starting visual assistance."`
    - `yolo.isInitializing` -> `"Starting visual assistance. Object detection is initializing."`
    - Deterministic model error (`MODEL_MISSING`, `MODEL_LOAD_ERROR`, `MODEL_SCHEMA_MISMATCH`, `CLOSED`) -> `"Object detection unavailable."`
    - `INFERENCE_ERROR` -> `"Visual assistance interrupted."`
    - `yolo.isFrameStale` -> `"Visual assistance interrupted. Waiting for live camera frames."`
    - Streaming before first frame -> `"Starting visual assistance."`
    - Active detections -> `"<N> object(s) detected. Primary: <message>."` (or count)
    - Zero detections with healthy stream & ready detector -> `"No objects detected at the moment."`
  - Updated `main_navigate` success message from `"Opening Navigate mode. Scanning path for obstacles."` to `"Opening Navigate mode. Starting visual assistance."`.
- **`ui/screens/CameraAssistanceScreen.kt` (`ModeResultAndActionPanel`)**:
  - Displays `"No objects detected at the moment"` and `"Point rear camera forward. Continue using your white cane."` when healthy with zero detections, and explicit status messages for initializing, unavailable, or interrupted states.

---

## 5. DEF-03 Correction (Silent Camera Failures)

- **`camera/CameraManager.kt` (`attachCameraXStateObserver`, `handleProductionCameraFailure`, `failBindingWithoutFallback`, `bindCameraInternal`, `frameStallWatchdogRunnable`)**:
  - Extended `attachCameraXStateObserver()` to handle production rear-camera sessions (`!isDiagnosticSessionActive && !isIntentionalCameraRelease`):
    - Maps `CameraXCameraState` errors (`ERROR_CAMERA_IN_USE`, `ERROR_MAX_CAMERAS_IN_USE`, `ERROR_CAMERA_DISABLED`, `ERROR_DO_NOT_DISTURB_MODE_ENABLED`, `ERROR_CAMERA_FATAL_ERROR`, `ERROR_STREAM_CONFIG`, and `ERROR_OTHER_RECOVERABLE_ERROR` on `CLOSED`/`CLOSING`) to `handleProductionCameraFailure(msg)`.
    - Detects unexpected `CameraXCameraState.Type.CLOSED` while `CameraState.Streaming` and `lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)` (distinguishing unexpected closure from intentional `unbindCamera()`/`pauseCamera()`/`stopCamera()`/`ON_STOP` lifecycle transitions via `isIntentionalCameraRelease` and `bindingGeneration`).
  - On failure (`failBindingWithoutFallback`, permission denial, or `handleProductionCameraFailure`):
    - Stops frame-stall watchdog, increments `bindingGeneration`, clears analyzers, sets `CameraState.Error` (or `PermissionRequired`), calls `yoloAnalyzer.onCameraUnavailable(...)` to clear stale detections/alerts, and speaks unavailability **once** per failure transition (`announceCameraUnavailableOnce`, reset on healthy `Streaming` or manual `startCamera()`).
  - Added a bounded `mainHandler` frame-stall watchdog (`FRAME_WATCHDOG_INTERVAL_MS = 2000L`, `FRAME_STALL_TIMEOUT_MS = 4000L`) for active production `NAVIGATE` sessions; when frames stop arriving, `yoloAnalyzer.onFrameStalled(announce = true)` clears stale detections/obstacles and announces `"Visual assistance interrupted. Waiting for live camera frames."` once.
- **`camera/FrameAnalyzer.kt` (`FrameAnalysisDiagnostics`, `FrameAnalysisDispatcher`)**:
  - Added `lastValidFrameTimestampMs` to `FrameAnalysisDiagnostics` updated whenever a valid-dimension frame arrives.
- **`ui/screens/CameraAssistanceScreen.kt`**:
  - Added an accessible `"Retry camera"` `VisionPrimaryButton` inside the `CameraState.Error` card invoking `cameraController.startCamera()`.

---

## 6. DEF-04 Correction (Main-Thread YOLO Initialization)

- **`camera/CameraManager.kt`**:
  - Instantiates `YoloFrameAnalyzer(..., initializeEagerly = false)` so `VisionEyeApplication.onCreate()` and `CameraManager` construction perform zero file-I/O, TFLite `Interpreter` creation, schema validation, or tensor buffer allocation on the main thread.
  - Triggers `yoloAnalyzer.activateSession()` + `yoloAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = ...)` only when `NAVIGATE` (or diagnostic detection) actually starts (`bindCameraInternal`, `onModeChanged`, `stopPersonEnrollment`, `setDiagnosticObjectDetectionEnabled`, `onFirstDiagnosticOrSessionFrameArrived`).
  - In `onModeChanged(VisionMode.NAVIGATE, ...)`, initializes asynchronously only if camera is already `Streaming` or `Initializing`, avoiding wasted model loading when returning from `NAVIGATION`/`SOS` to the Home dashboard.
- **`ai/YoloFrameAnalyzer.kt` (`ensureInitializedAsync`, `activateSession`, `initInFlight`)**:
  - Uses `initInFlight: AtomicBoolean` and `activeSessionGeneration: AtomicLong` so initialization runs once on `analysisExecutor`, never creates duplicate interpreters, updates `YoloDebugState.isInitializing`, and announces `VisionMode.NAVIGATE` (or `"Object detection unavailable."`) only if the `NAVIGATE` session is still active when background initialization finishes.
  - Preserves default `initializeEagerly: Boolean = true` on `YoloFrameAnalyzer`'s primary constructor so existing JVM unit tests (`ObjectDetectorTest.yoloFrameAnalyzer_initializationAndReset`) remain compatible without modification.
- **`ai/YoloV8Detector.kt` (`interpreterLock`)**:
  - Serializes `initializeLocked()`, `detect()`, `attemptBoundedRecovery()`, `retryInitialize()`, and `close()` under a single `interpreterLock`.

---

## 7. DEF-05 Correction (Permanent Inference Failure)

- **`ai/ObjectDetector.kt` & `ai/YoloV8Detector.kt`**:
  - Added `recoveryAttemptCount`, `isRecoveryExhausted`, `attemptBoundedRecovery(nowMs)`, and `retryInitialize()` (with default interface implementations on `ObjectDetector` to preserve test fakes).
  - In `YoloV8Detector.detect()`:
    - Guards recycled, zero/negative-dimension, and `Bitmap.Config.HARDWARE` bitmaps by returning `emptyList()` **without** transitioning `_state` to `InferenceError`.
    - Normalizes `orientationDegrees` modulo 360 and recycles temporary `uprightBitmap` / `letterboxedBitmap` in `finally`.
    - Removed per-frame `Log.d` inference spam; logs once on first successful inference.
  - In `YoloV8Detector.attemptBoundedRecovery()`:
    - Only attempts recovery for `DetectorState.InferenceError` (never retries `ModelMissing`, `ModelLoadError`, `ModelSchemaMismatch`, or `Closed`).
    - Enforces `MAX_AUTO_RECOVERY_ATTEMPTS = 2` and `RECOVERY_COOLDOWN_MS = 1500L`; closes the faulted interpreter and re-initializes under `interpreterLock`.
    - Successful `detect()` resets `_recoveryAttemptCount = 0` and `_isRecoveryExhausted = false`.
- **`ai/YoloFrameAnalyzer.kt`, `camera/CameraController.kt`, `camera/CameraManager.kt`, `ui/screens/CameraAssistanceScreen.kt`**:
  - `YoloFrameAnalyzer.analyze()` validates `frame.width > 0 && frame.height > 0`, catches `frame.toBitmap()` decode exceptions without poisoning the detector, clears stale detections/obstacles on `InferenceError`, runs bounded recovery, announces `"Visual assistance interrupted."` once when recovery is exhausted, and announces `"Visual assistance restored."` once if a previously announced failure recovers.
  - Added `CameraController.retryObjectDetection()` -> `CameraManager.retryObjectDetection()` -> `yoloAnalyzer.retryInitialization(analysisExecutor)`, wired to an accessible `"Retry detection"` `VisionPrimaryButton` in `CameraAssistanceScreen`.

---

## 8. DEF-06 Correction (Detection HUD Flicker During Cooldown)

- **`fusion/decision/DecisionEngine.kt`**:
  - Separated `relevantObstacles` (all stabilized active tracks in priority order, independent of speech cooldown) from `selectedAlerts` (cooldown-gated speech selection list, preserving existing `DecisionEngineTest`, `NavigationAlertEngineTest`, and `NavigationSpeechSynchronizationTest` contracts).
- **`ai/YoloFrameAnalyzer.kt` (`YoloDebugState`)**:
  - Separated `detections` (current valid raw detections), `relevantObstacles` (stabilized obstacle candidates), `selectedAlerts` (cooldown-eligible speech candidates), and `isInSpeechCooldown` / `suppressedAlertCount` / `alertStatus`.
  - Updated `primaryAlert` default to `relevantObstacles.firstOrNull() ?: selectedAlerts.firstOrNull()`.
- **`ui/screens/CameraAssistanceScreen.kt`**:
  - `DetectionOverlay` receives `yoloState.relevantObstacles.ifEmpty { yoloState.selectedAlerts }` and hides when camera is not `Streaming`, detector is not `Ready`, or `yoloState.isFrameStale`.
  - `ModeResultAndActionPanel` reads `yoloState.relevantObstacles.firstOrNull()?.message ?: yoloState.selectedAlerts.firstOrNull()?.message` so the HUD remains steady during speech cooldowns.
  - Removed `LiveRegionMode.Polite` from the continuous `NAVIGATE` primary alert text to stop TalkBack from colliding with `SpeechController` TTS.
- **Temporary limitation (documented per Task 6):** `DetectionOverlay` still matches proximity badges to boxes by `(className, position)` because `Detection` does not yet carry `trackId` (deferred to OD-3).

---

## 9. State, Lifecycle, Threading, and Resource Ownership

- **Session Generation Fencing:** `YoloFrameAnalyzer` (`activeSessionGeneration: AtomicLong`, `isSessionActive: Boolean`) and `CameraManager` (`bindingGeneration: AtomicLong`, `isIntentionalCameraRelease: Boolean`) prevent in-flight background inference or stale CameraX async callbacks from mutating state or submitting speech after `stopCamera()`, `unbindCamera()`, `pauseCamera()`, or mode switches.
- **Threading Contract:**
  - `VisionEyeApplication.onCreate()` and `CameraManager` constructor run purely lightweight field assignments on the main thread.
  - `YoloV8Detector.initialize()`, `retryInitialize()`, `attemptBoundedRecovery()`, and `detect()` execute on `VisionEye-FrameAnalyzer` (`analysisExecutor`) and are mutually serialized by `interpreterLock`.
  - CameraX binding, `CameraState` LiveData observation, and the frame-stall watchdog execute on the main looper (`mainHandler` / `ContextCompat.getMainExecutor`).
- **Bitmap Ownership:** `YoloFrameAnalyzer.analyze()` recycles `frameBitmap` obtained from `frame.toBitmap()` in `finally`; `YoloV8Detector.detect()` recycles intermediate `uprightBitmap` (when `!== bitmap`) and `letterboxedBitmap` in `finally`.

---

## 10. Modified and Newly Created Files

### Modified Source Files (OD-2)
- [ObjectDetector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ObjectDetector.kt) — Added recovery metadata and `attemptBoundedRecovery` / `retryInitialize` defaults.
- [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt) — Unified `interpreterLock`, invalid-frame guards, temporary bitmap recycling, bounded recovery, throttled first-inference logging.
- [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) — Off-main-thread `ensureInitializedAsync`, session generation fencing, disappearance wiring to `SpeechEventArbitrator`, bounded inference recovery, frame-stall/camera-unavailable handlers, expanded `YoloDebugState` observability.
- [CameraController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraController.kt) — Added `retryObjectDetection()`.
- [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) — Lazy off-main-thread YOLO init (`initializeEagerly = false`), production `CameraXCameraState` error & unexpected-close handling, frame-stall watchdog, `buildDiagnosticReport()` YOLO metrics.
- [FrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt) — Added `lastValidFrameTimestampMs` to `FrameAnalysisDiagnostics`.
- [DecisionEngine.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt) — Added `DisappearedObject`, `relevantObstacles`, `disappearedObjects`, and multi-instance `lastSpokenPositions` fix.
- [SpeechEventArbitrator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/speech/SpeechEventArbitrator.kt) — Added `onAlertKeyDisappeared` / `onObjectDisappeared` lifecycle, bounded TTL retention map, acceptance-gated spoken recording, reduced log spam.
- [CameraAssistanceScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt) — Cooldown-stable HUD & overlay via `relevantObstacles`, Retry camera / Retry detection buttons, TalkBack `liveRegion` conflict removal.
- [ScreenVoiceActions.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/voice/ScreenVoiceActions.kt) — Removed `"Path clear"` claim and derived `camera_navigate_status` from live camera + detector + frame-freshness state.

### Newly Created Report
- `docs/modes/OD_2_CRITICAL_RELIABILITY_REPORT.md` (this report).

---

## 11. Cross-Mode Regression Risk Review (Task 7)

- **`READ`, `CURRENCY`, `PEOPLE`, Enrollment:** Use legacy `FrameAnalyzer` (`ReadCoordinator`, `CurrencyCoordinator`, `PeopleCoordinator`, `EnrollmentCoordinator`), not `YoloFrameAnalyzer`. In `CameraManager.onModeChanged()` and `releaseCurrentBindingsOnly()`, `stopFrameStallWatchdog()` and `yoloAnalyzer.reset()` increment `activeSessionGeneration` and clear `OBSTACLE` speech so in-flight YOLO frames cannot emit into newly entered modes.
- **`NAVIGATION` & `SOS`:** Do not require camera (`isEnabledFor` returns `false`), triggering `stopCamera()` in `CameraManager.onModeChanged()`. Returning from `NAVIGATION`/`SOS` to `MainScreen` (which sets `VisionMode.NAVIGATE` while camera is `Idle`) no longer initializes `yolov8n.tflite` prematurely.
- **Speech Isolation:** All `NAVIGATE` announcements (`OBSTACLE` and `SYSTEM` unavailability notices) carry `mode = VisionMode.NAVIGATE`, so `DefaultSpeechController.onModeChanged()` cancels non-critical pending/active `NAVIGATE` utterances upon leaving `NAVIGATE`.

---

## 12. Remaining Unresolved Issues (Out of Scope for OD-2)

- **Phase 2R USB Cleanup Incomplete:** External USB/UVC code and `CameraTestScreen` remain in the working tree (preserved per Task 0).
- **Deferred to OD-3 / Subsequent Phases:**
  - Voice listening vs. obstacle speech suspension (`DefaultVoiceController` calling `suspendNonCriticalSpeech()` / `notifyListeningActive()`).
  - COCO obstacle relevance filtering, `DEFAULT_PRIORITY_ORDER` alias cleanup, proximity-first sorting, and width-aware corridor overlap (`OD-05`, `OD-09` in audit).
  - Priority preemption inside `DefaultSpeechEventArbitrator` (`OD-06`).
  - Per-frame Bitmap / output-array pooling and direct `VisionFrame.readData()` YUV->NCHW conversion (`OD-08`).
  - `keepScreenOn`, haptic vibration feedback, and low-light Y-luma detection (`OD-10`), plus `Detection` `trackId` propagation (`OD-07` overlay polish).

---

## 13. Manual Android Studio Validation Plan (POCO F5)

1. **Compile & Deploy in Android Studio:**
   - Open `VisionEye` in Android Studio, verify Gradle JDK is Android Studio JBR (Java 21, e.g. `D:\UserData\AndriodStudio\jbr`).
   - Run **Build → Make Project** (`debug` variant) and **Run** on physical **POCO F5** with Bluetooth earbuds paired.
2. **Verify Startup & Off-Main-Thread Init (`DEF-04`):**
   - Cold-launch app; confirm Home screen renders immediately without main-thread hitching. Tap **Obstacle Detection** (`NAVIGATE`); observe brief `"Starting visual assistance"` state transitioning cleanly to `"READY"` in Logcat (`YoloV8Detector` tag) without blocking camera preview.
3. **Verify Disappearance & Re-Alerting (`DEF-01`):**
   - Point POCO F5 at a chair or person until spoken once; remain steady for >5s (confirm no spam); turn camera away for >2s; point back at the chair/person and confirm the alert speaks again.
4. **Verify HUD Stability During Cooldown (`DEF-06`):**
   - Keep an object in view across multiple 2.5s cooldown cycles; confirm HUD primary text and bounding-box proximity badge stay continuously visible without flickering to `"No objects detected"`.
5. **Verify Status Voice Command Safety (`DEF-02`):**
   - Tap `"Speak a command"` and say `"Status"` with an empty floor/wall ahead; confirm VisionEye says `"No objects detected at the moment."` and never `"Path clear"`. Repeat with camera permission denied or camera unavailable to verify accurate unavailability wording.
6. **Verify Camera Error & Recovery (`DEF-03`, `DEF-05`):**
   - Deny camera permission or trigger camera contention (e.g., lock/background or multi-camera test); confirm single spoken `"Camera unavailable. Visual assistance stopped."`, `"Camera unavailable"` card with `"Retry camera"` button, and recovery when tapping Retry.
7. **Cross-Mode Smoke Check:**
   - Enter `NAVIGATE`, tap Back/Home, switch to `READ`, `CURRENCY`, `PEOPLE`, `GPS Navigation`, and `SOS`; verify no obstacle alerts leak into other modes and each mode operates normally.

---

## 14. Git Diff Summary (OD-2 Modified Files)

```text
 .../java/com/bibin/visioneye/ai/ObjectDetector.kt  |  23 +
 .../com/bibin/visioneye/ai/YoloFrameAnalyzer.kt    | 524 ++++++++++++++++++---
 .../java/com/bibin/visioneye/ai/YoloV8Detector.kt  | 141 ++++--
 .../com/bibin/visioneye/camera/CameraController.kt |  10 +
 .../com/bibin/visioneye/camera/CameraManager.kt    | 287 ++++++++++-
 .../com/bibin/visioneye/camera/FrameAnalyzer.kt    | 181 +++++--
 .../visioneye/fusion/decision/DecisionEngine.kt    |  54 ++-
 .../visioneye/speech/SpeechEventArbitrator.kt      |  81 +++-
 .../visioneye/ui/screens/CameraAssistanceScreen.kt |  66 ++-
 .../bibin/visioneye/voice/ScreenVoiceActions.kt    |  45 +-
 10 files changed, 1236 insertions(+), 176 deletions(-)
```
*(Plus newly created `docs/modes/OD_2_CRITICAL_RELIABILITY_REPORT.md`. All pre-existing working-tree changes outside OD-2 remain untouched.)*
