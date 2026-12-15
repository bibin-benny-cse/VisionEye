# VisionEye — OD-1: Obstacle Detection (`NAVIGATE`) Mode Technical Audit

**Audit Date:** 2026-12-15  
**Scope:** `NAVIGATE` (Obstacle Detection) mode and directly related camera, inference, decision, speech, UI, and mode-management components.  
**Target Hardware Context:** POCO F5 (primary compute), built-in rear camera, built-in microphone, Bluetooth earbuds (audio output). External USB UVC camera/mic integration is deferred and excluded from redesign.  
**Audit Type:** Static read-only source-code audit (no code modified, no Gradle builds or inference executed, no runtime metrics fabricated).

---

## 1. Executive Summary

VisionEye's `NAVIGATE` mode already contains a solid foundational architecture: CameraX `ImageAnalysis` with `STRATEGY_KEEP_ONLY_LATEST`, a 5 FPS `FrameScheduler`, a source-independent `VisionFrame` abstraction, an NCHW-validated `YoloV8Detector` with reusable input buffers, a spatial-temporal `TrackedObject` tracker with EMA height smoothing and hysteresis (`DefaultDecisionEngine`), a single-channel `DefaultSpeechEventArbitrator`, and a priority-aware `DefaultSpeechController` with watchdog recovery.

However, this audit identified **several critical and high-severity defects** that directly undermine reliability, spoken accuracy, and assistive safety for a visually impaired user:

1. **Silent Permanent Suppression in `DefaultSpeechEventArbitrator` (Critical):** `spokenSemanticKeys` is populated when an obstacle alert is spoken, and `onObjectDisappeared(className)` is **never called anywhere in the codebase**. Once an object is spoken at `(className, position, proximity)`, that exact alert is **permanently blocked for the rest of the session** even after the object leaves and a new obstacle of the same class appears in that zone later (until mode reset or the same class appears in a different zone/proximity).
2. **Unsafe `"Path clear"` Claim & Missing Error Speech (Critical):** The `"Status"` / `"Navigate"` voice command in `ScreenVoiceActions.kt` speaks `"Path clear. Scanning forward for obstacles."` whenever `yoloState.detections` is empty—ignoring model failure (`!isReady`), camera errors (`CameraState.Error`), COCO's 80-class blind spots (no walls, stairs, doors, poles, curbs, potholes), and low-light limitations. Additionally, if `yolov8n.tflite` fails to load or throws an inference error, `YoloFrameAnalyzer` never speaks an audio failure warning while `CameraManager` still announces `"Navigate mode active. Scanning path for obstacles."`
3. **Production Rear-Camera Errors Ignored (High):** `CameraManager.attachCameraXStateObserver()` only surfaces `CameraXCameraState` errors to `_state` when `isDiagnosticSessionActive && isExternal` is true. In production `NAVIGATE` mode on the rear camera, fatal CameraX errors are logged and silently swallowed, leaving the UI showing `"Live"` and `"Scanning path ahead"`.
4. **Main-Thread Startup Blocking (High):** `VisionEyeApplication.onCreate()` synchronously instantiates `CameraManager`, whose property initializer constructs `YoloFrameAnalyzer`, whose `init` block synchronously calls `YoloV8Detector.initialize()` (loading `coco_labels.txt`, memory-mapping `yolov8n.tflite`, constructing `Interpreter`, running `ModelValidator.validate()`, and allocating ~5 MB of direct/heap buffers) on the **UI main thread**, even if the user only needs `NAVIGATION` or `SOS`.
5. **Decision Cooldown vs. UI/Alert State Bug & Missing Proximity Priority (High):** `DefaultDecisionEngine` updates `lastAlertTimestamps` and suppresses `selectedAlerts` during cooldown even after speech has already been suppressed by Step 7 (`lastSpokenPosition`), causing `YoloDebugState.selectedAlerts` and the UI banner (plus TalkBack `LiveRegionMode.Polite`) to flicker every 2.5 seconds. Furthermore, `sortedCandidates` does not sort by `ProximityLevel` (`NEAR` vs `FAR`), and `DEFAULT_PRIORITY_ORDER` contains duplicate/normalized alias entries (`dining table`, `handbag`, `suitcase`, `backpack`) plus non-COCO classes (`door`, `stairs`), shifting `chair` and `table` into `AlertPriority.URGENT`.
6. **Voice Listening Collision & Arbitration Gaps (High):** `DefaultVoiceController.startListening()` calls `speechController?.stop()` instead of `suspendNonCriticalSpeech()` / `notifyListeningActive(true)`, allowing 5 FPS obstacle speech to interrupt active microphone listening 200 ms later. `DefaultSpeechEventArbitrator` also uses a FIFO `ArrayDeque` without priority preemption, allowing a `FAR` low-priority item to block an incoming `NEAR` `person` alert until the earlier TTS finishes.
7. **Per-Frame Memory & Preprocessing Overhead (Medium/High):** `YoloFrameAnalyzer` calls `frame.toBitmap()` instead of zero-copy `frame.readData()`, then `YoloV8Detector.detect()` allocates two more `Bitmap`s (rotation + 640×640 letterbox) without recycling, executes 1,228,800 scalar `ByteBuffer.putFloat()` calls, and allocates a fresh `Array(1) { Array(84) { FloatArray(8400) } }` (~2.82 MB) per frame.

---

## 2. Current Architecture

### 2.1 Subsystem Inventory & Ownership

| Subsystem | Inspected Files | Actual Role in `NAVIGATE` Mode |
| :--- | :--- | :--- |
| **App & Mode** | `VisionEyeApplication.kt`, `core/mode/VisionMode.kt`, `core/mode/ModeManager.kt`, `core/contract/ModeAwareComponent.kt` | `VisionEyeApplication` creates singleton `DefaultModeManager` (initial mode `VisionMode.NAVIGATE`), `DefaultSpeechController`, and `CameraManager`. `ModeManager` notifies registered `ModeChangeListener`s (`DefaultSpeechController`, `CameraManager`, `DefaultNavigationController`, `DefaultEmergencyController`). |
| **Camera** | `camera/CameraController.kt`, `camera/CameraManager.kt`, `camera/FrameAnalyzer.kt`, `camera/FrameScheduler.kt`, `camera/frame/VisionFrame.kt`, `camera/frame/CameraXFrameAdapter.kt` | `CameraManager` binds CameraX `Preview` + `ImageAnalysis` + `ImageCapture` (`FULL_THREE_USE_CASES`) to `DEFAULT_BACK_CAMERA` on `VisionEye-FrameAnalyzer` single-thread executor. `FrameAnalysisDispatcher` throttles frames via `FrameScheduler` (5.0 FPS default), adapts `ImageProxy` via `CameraXFrameAdapter`, and invokes `YoloFrameAnalyzer`. |
| **AI** | `ai/AiModelManager.kt`, `ai/ObjectDetector.kt`, `ai/YoloV8Detector.kt`, `ai/DetectorConfig.kt`, `ai/ModelValidator.kt`, `ai/ImagePreprocessor.kt`, `ai/Detection.kt`, `ai/YoloFrameAnalyzer.kt`, `ai/PreviewCoordinateMapper.kt` | `AiModelManager` is an **unimplemented interface** (unused at runtime). `CameraManager` directly owns `YoloV8Detector` and `YoloFrameAnalyzer`. `YoloFrameAnalyzer` bridges `VisionFrame` -> `YoloV8Detector.detect()` -> `DefaultDecisionEngine.process()` -> `DefaultSpeechEventArbitrator.submit()` and publishes `YoloDebugState`. |
| **Decision / Fusion** | `fusion/SensorFusionCoordinator.kt`, `fusion/decision/DecisionEngine.kt`, `fusion/decision/DecisionConfig.kt`, `fusion/decision/AlertCandidate.kt`, `fusion/decision/AlertPriority.kt`, `fusion/decision/ProximityEstimator.kt`, `fusion/decision/ProximityLevel.kt` | `SensorFusionCoordinator` is an **unimplemented interface** (unused at runtime). `DefaultDecisionEngine` maintains `TrackedObject`s, smooths normalized box height with EMA + hysteresis (`ProximityEstimator`), filters by confidence, ranks candidates, applies cooldowns, and selects `newAlertEvents`. |
| **Speech & Voice** | `speech/SpeechController.kt`, `speech/DefaultSpeechController.kt`, `speech/SpeechEngine.kt`, `speech/SpeechEventArbitrator.kt`, `speech/SpeechModels.kt`, `voice/VoiceController.kt`, `voice/ScreenVoiceActions.kt` | `DefaultSpeechEventArbitrator` serializes `OBSTACLE` alerts into `DefaultSpeechController`, which arbitrates priorities across all `SpeechSource`s and drives `AndroidTtsSpeechEngine` (`TextToSpeech`). `ScreenVoiceActions` exposes `"Stop camera"`, `"Boxes on/off"`, and `"Navigate"`/`"Status"` voice actions. |
| **UI** | `ui/MainActivity.kt`, `ui/VisionEyeApp.kt`, `ui/screens/MainScreen.kt`, `ui/screens/CameraAssistanceScreen.kt`, `ui/screens/CameraTestScreen.kt`, `ui/components/VisionComponents.kt`, `ui/theme/Color.kt` | `MainScreen` launches `CameraAssistanceScreen` with `VisionMode.NAVIGATE`. `CameraAssistanceScreen` hosts `PreviewView` (`FILL_CENTER`), `DetectionOverlay` (`PreviewCoordinateMapper`), status HUD, and `VisionHomeAndVoiceBar`. `CameraTestScreen` is debug-only (`BuildConfig.DEBUG`) for USB/CameraX diagnostics. |

### 2.2 Architectural Observations on Unused Contracts
- `AiModelManager` (`ai/AiModelManager.kt:34-66`) defines `loadModelForTask(task)` and `unloadActiveModels()`, and `SensorFusionCoordinator` (`fusion/SensorFusionCoordinator.kt:30-38`) defines `perceptionStream`, **but neither interface has any concrete implementation**. `CameraManager` holds strong references to `YoloV8Detector`, `CurrencyCoordinator`, `ReadCoordinator`, `MlKitFaceDetector`, and `MobileFaceNetEmbeddingModel` directly (`CameraManager.kt:69, 92-125`), so models are never unloaded when switching modes (e.g., to `NAVIGATION` or `SOS`).

---

## 3. Actual End-to-End Processing Pipeline

```
[CameraX ImageAnalysis (YUV_420_888, 4:3, KEEP_ONLY_LATEST)]
   │  (on VisionEye-FrameAnalyzer single-thread executor)
   ▼
[FrameAnalysisDispatcher.analyze(imageProxy)]  (FrameAnalyzer.kt:160)
   ├── Computes receivedFps, frameAgeMs
   ├── FrameScheduler.shouldProcess(now)  (targetFps=5.0 -> minIntervalMs=200ms, isProcessingCAS)
   │     ├── false -> publishSkippedDiagnostics(); imageProxy.close()
   │     └── true  -> CameraXFrameAdapter.adapt(imageProxy) -> VisionFrame
   ▼
[YoloFrameAnalyzer.analyze(frame)]  (YoloFrameAnalyzer.kt:83)
   ├── Checks detector.state.value is DetectorState.Ready
   ├── frame.toBitmap() -> imageProxy.toBitmap()  (YUV->ARGB Bitmap #1)
   ▼
[YoloV8Detector.detect(bitmap, rotationDegrees)]  (YoloV8Detector.kt:129)
   ├── ImagePreprocessor.rotateBitmap()           (Bitmap #2 if rotationDegrees != 0)
   ├── ImagePreprocessor.letterbox(640, 640)      (Bitmap #3, RGB 114 pad)
   ├── ImagePreprocessor.bitmapToFloatBuffer()    (getPixels -> IntArray -> Float32 NCHW ByteBuffer)
   ├── Interpreter.run(inputBuffer, outputArray)  (fresh Array(1){Array(84){FloatArray(8400)}})
   ├── decodeYoloOutput()                         (conf >= 0.40f -> LetterboxTransform.mapBoxToNormalized)
   └── applyNms()                                 (class-specific IoU >= 0.45f, max 20)
   ▼
[DefaultDecisionEngine.process(detections, now)]  (DecisionEngine.kt:165)
   ├── Purge tracks unseen > 1000ms
   ├── Filter detections >= 0.40f
   ├── Greedy same-class nearest-centroid track matching (dist <= 0.25f)
   ├── EMA height smoothing (alpha=0.35f) + hysteresis (0.04f) + 2-obs persistence -> ProximityLevel
   ├── Filter tracks with observationCount >= 2 && positionObservationCount >= 2
   ├── Sort: priorityRank -> CENTER vs side -> confidence -> observationCount -> position -> className
   ├── Cooldown (2500ms per class_position_proximity) + maxSelectedAlerts (2)
   └── Emit newAlertEvents on position change or proximity escalation (FAR->MEDIUM->NEAR)
   ▼
[DefaultSpeechEventArbitrator.submit(alertsToSubmit)]  (SpeechEventArbitrator.kt:103)
   ├── Reject if key in activeOrPendingKeys or spokenSemanticKeys
   ├── If idle -> startSpeakingLocked(); else -> pendingQueue.addLast() (4000ms max age)
   ▼
[DefaultSpeechController.submit(SpeechEvent)]  (DefaultSpeechController.kt:192)
   ├── Checks TtsStatus, TTL, active mode/session, nonCriticalSuspended, dedup (1500ms)
   ├── Priority queue (max 12) + preemption (if PREEMPT_LOWER and higher SpeechPriority)
   └── AndroidTtsSpeechEngine.speak() -> Android TextToSpeech -> Bluetooth Earbud / Speaker
   ▼
[YoloFrameAnalyzer updates _yoloState] -> [CameraAssistanceScreen recomposes HUD + DetectionOverlay]
```

---

## 4. Model Configuration

### 4.1 Confirmed Code & Project Asset Configuration vs. Binary Assumptions

| Parameter | Confirmed Value in Source / Project Assets | Source Reference | Status / Assumption Note |
| :--- | :--- | :--- | :--- |
| **Model Asset Path** | `"models/yolov8n.tflite"` (`12,841,243` bytes on disk) | `DetectorConfig.kt:38`, asset file `app/src/main/assets/models/yolov8n.tflite` | File presence and byte size confirmed; binary internals (weights, exact ops, quantization metadata) are **not inspected by running inference**. |
| **Asset Compression** | `noCompress += "tflite"` | `app/build.gradle.kts:38` | Confirmed; required for `assets.openFd()` memory-mapping (`YoloV8Detector.kt:336-341`). |
| **TFLite Runtime** | `org.tensorflow:tensorflow-lite:2.16.1` | `gradle/libs.versions.toml:15,44` | Confirmed dependency version. |
| **Input Tensor Dimensions** | `[1, 3, 640, 640]` (`batchSize=1, inputChannels=3, inputHeight=640, inputWidth=640`) | `DetectorConfig.kt:40-43`, `ModelValidator.kt:146-149` | Confirmed enforced by `ModelValidator`. Assumed to match `yolov8n.tflite` binary per `MODEL_SETUP.md:36`. |
| **Input Tensor Layout** | `TensorLayout.NCHW` (planar R, G, B) | `DetectorConfig.kt:44`, `ImagePreprocessor.kt:159-181`, `ModelValidator.kt:151-175` | Confirmed enforced (`NHWC` `[1, 640, 640, 3]` is rejected with `MODEL_SCHEMA_MISMATCH`). |
| **Input Data Type & Range** | `DataType.FLOAT32`, RGB `[0.0f, 1.0f]` (`byteCount = 4,915,200`) | `DetectorConfig.kt:45,57-62`, `ImagePreprocessor.kt:164-179` | Confirmed. Note: `ModelValidator` rejects quantized INT8/UINT8 models (`ModelValidator.kt:179-193`). |
| **Output Tensor Shape & Type** | `1` tensor, `[1, 84, 8400]`, `DataType.FLOAT32` | `ModelValidator.kt:196-274` | Confirmed enforced by `ModelValidator`. Note: `YoloV8Detector.kt:109, 231-265` includes a `[1, 8400, 84]` branch, which is unreachable because `ModelValidator.kt:242` strictly requires `outShape[1] == 84 && outShape[2] == 8400`. |
| **Model Class Labels** | 80 COCO classes from `"models/coco_labels.txt"` (fallback `DEFAULT_COCO_LABELS`) | `DetectorConfig.kt:39`, `coco_labels.txt:1-80`, `YoloV8Detector.kt:344-367,387-398` | Confirmed 80 labels in code & asset; assumed to match `yolov8n.tflite` class indices 0..79. |
| **Confidence Threshold** | `0.40f` (also mirrored in `DecisionConfig.alertConfidenceThreshold = 0.40f`) | `DetectorConfig.kt:46`, `DecisionConfig.kt:22` | Confirmed in code. |
| **NMS Threshold & Mode** | Class-aware greedy NMS, `iouThreshold = 0.45f` (`nms=False` raw tensor) | `DetectorConfig.kt:47`, `YoloV8Detector.kt:270-316`, `ModelValidator.kt:197-218` | Confirmed in code. |
| **Maximum Detections** | `20` per frame | `DetectorConfig.kt:48`, `YoloV8Detector.kt:282` | Confirmed in code. |
| **Interpreter Thread Count** | `4` CPU threads (`options.setNumThreads(4)`) | `DetectorConfig.kt:49`, `YoloV8Detector.kt:86-88` | Confirmed in code. |
| **Hardware Acceleration** | None explicitly configured (CPU `Interpreter.Options` only; no GPU/NNAPI delegate) | `YoloV8Detector.kt:86-89` | Confirmed in code (relies on TFLite 2.16.1 default CPU/XNNPACK behavior). |

### 4.2 Initialization Lifecycle & Error Handling
- **Lifecycle:** `YoloV8Detector.initialize()` (`YoloV8Detector.kt:59-127`) is invoked inside `YoloFrameAnalyzer.init` (`YoloFrameAnalyzer.kt:79`), which is constructed eagerly as a field of `CameraManager` (`CameraManager.kt:92`) during `VisionEyeApplication.onCreate()` (`VisionEyeApplication.kt:92`).
- **State Machine:** `Uninitialized` -> `Ready` / `ModelMissing` / `ModelLoadError` / `ModelSchemaMismatch` / `InferenceError` / `Closed` (`ObjectDetector.kt:26-97`).
- **Error Handling Gap:** In `YoloV8Detector.detect()` (`YoloV8Detector.kt:177-181`), any `Exception` transitions `_state.value` permanently to `DetectorState.InferenceError`! Because `YoloFrameAnalyzer.analyze()` (`YoloFrameAnalyzer.kt:86-89`) returns early whenever `detector.state.value !is DetectorState.Ready`, **a single transient inference exception permanently disables `YoloV8Detector` for the rest of the app lifetime** (no re-initialization or recovery path exists). Also, `catch (e: Exception)` does not catch `OutOfMemoryError` (`Error`), which instead propagates to `YoloFrameAnalyzer.kt:167` (`catch (t: Throwable)`) leaving `YoloV8Detector._state` stuck in `Ready` while `YoloFrameAnalyzer._yoloState` flips to `INFERENCE_ERROR`—and on the next frame, `YoloFrameAnalyzer` overwrites `_yoloState` back to `READY` if it succeeds!

---

## 5. Image Preprocessing Review

### 5.1 Step-by-Step Trace
1. **Frame Acquisition (`CameraManager.kt:618-625`, `FrameAnalyzer.kt:160-212`, `CameraXFrameAdapter.kt:20-81`):**
   - `ImageAnalysis` requests `AspectRatio.RATIO_4_3`, `STRATEGY_KEEP_ONLY_LATEST`, `OUTPUT_IMAGE_FORMAT_YUV_420_888`.
   - `CameraXFrameAdapter` wraps `ImageProxy` in `CameraXVisionFrame` without copying planes.
2. **YUV to RGB Conversion (`YoloFrameAnalyzer.kt:94`, `CameraXFrameAdapter.kt:72-75`):**
   - Instead of reading `frame.readData()` (`VisionFrameData.Yuv420_888`), `YoloFrameAnalyzer` calls `frame.toBitmap()`, which calls CameraX's `imageProxy.toBitmap()`—allocating a fresh unrotated `ARGB_8888` `Bitmap` on every analyzed frame.
3. **Rotation (`YoloV8Detector.kt:144`, `ImagePreprocessor.kt:71-75`):**
   - `ImagePreprocessor.rotateBitmap(bitmap, orientationDegrees)` applies `Matrix().postRotate(orientationDegrees.toFloat())` via `Bitmap.createBitmap(...)` whenever `orientationDegrees != 0` (typically `90°` on rear portrait camera).
   - **Allocation / Leak Risk:** Allocates Bitmap #2 while Bitmap #1 (`frame.toBitmap()`) is neither reused nor explicitly `.recycle()`d.
4. **Resize & Letterboxing (`YoloV8Detector.kt:147-151`, `ImagePreprocessor.kt:84-118`):**
   - Computes uniform `scale = min(640 / origW, 640 / origH)`, `padX = (640 - scaledW) / 2f`, `padY = (640 - scaledH) / 2f`.
   - Allocates Bitmap #3 (`Bitmap.createBitmap(640, 640, ARGB_8888)`), creates a new `Canvas`, fills with `Color.rgb(114, 114, 114)`, and draws `uprightBitmap` into `destRect` with `Paint = null` (note: without `Paint(Paint.FILTER_BITMAP_FLAG)` / bilinear filtering, `Canvas.drawBitmap` on some Android API/Canvas paths defaults to nearest-neighbor/non-filtered downscaling when `paint == null`, though hardware/software bitmap scaling varies; explicitly setting `FILTER_BITMAP_FLAG` is safer).
   - **Allocation:** Bitmap #3 (`640×640×4 ≈ 1.64 MB`), `Canvas`, and `RectF` are allocated on every analyzed frame and never recycled/reused.
5. **Pixel Normalization & NCHW Tensor Preparation (`YoloV8Detector.kt:154-159`, `ImagePreprocessor.kt:142-231`):**
   - `bitmapToFloatBuffer()` extracts `640×640 = 409,600` pixels into reusable `cachedPixelArray: IntArray` via `bitmap.getPixels(...)`.
   - `packPixelsToFloatBuffer()` rewinds reusable direct `cachedInputBuffer` (`4,915,200` bytes) and writes three planar passes (all R, then all G, then all B) normalized by `/ 255.0f` using **1,228,800 individual `ByteBuffer.putFloat()` JNI/bounds-checked calls** per frame instead of writing into a `FloatArray` / `FloatBuffer.put(floatArray)` bulk copy.
6. **Bounding Box Coordinate Restoration (`YoloV8Detector.kt:219-227`, `ImagePreprocessor.kt:39-53`):**
   - In `decodeYoloOutput()`, coordinates `(cx, cy, w, h)` are optionally scaled by `(640, 640)` if `cx <= 1.0f && w <= 1.0f && config.inputWidth > 10`.
     - **Correctness Risk:** Per-box threshold `cx <= 1.0f && w <= 1.0f` can mis-scale a tiny pixel-space detection near the left edge (`cx <= 1.0px, w <= 1.0px`) by 640×, or fail to scale a normalized box whose center/width slightly exceeds `1.0` due to regression overshoot.
   - `LetterboxTransform.mapBoxToNormalized()` removes `padX`/`padY`, divides by `scale`, divides by `originalWidth`/`originalHeight`, and clamps to `[0f, 1f]`.
     - **Minor Edge Case:** Detections whose boxes lie purely in the letterbox padding clamp to `0f` or `1f` with zero width/height. `YoloV8Detector` still emits these zero-area detections, and `DecisionEngine` creates `TrackedObject`s for them before `ProximityEstimator` classifies them as `FAR`.
7. **Preview Overlay Mapping (`PreviewCoordinateMapper.kt:39-97`, `CameraAssistanceScreen.kt:200-207, 555-629`):**
   - `CameraAssistanceScreen` uses `PreviewView.ScaleType.FILL_CENTER` (`CameraAssistanceScreen.kt:187`), matching `PreviewCoordinateMapper.mapBoxToView()`.
   - `FrameAnalysisDispatcher` publishes unrotated sensor `imageWidth × imageHeight` (e.g., `640×480`) in `FrameAnalysisDiagnostics`, and `PreviewCoordinateMapper` swaps width/height when `viewHeight >= viewWidth`.
   - **Correctness Risks:**
     - If `Preview` and `ImageAnalysis` resolve to different aspect ratios on a specific Camera2 device despite `RATIO_4_3` (deprecated in CameraX 1.4), `PreviewCoordinateMapper` assumes identical crop/aspect ratio and overlay alignment will drift.
     - `DetectionOverlay` (`CameraAssistanceScreen.kt:587-589`) matches `selectedAlerts` to bounding boxes by `(className, position)` instead of `trackId` or coordinates, causing two objects of the same class in the same sector (e.g., two chairs on the left) to both display the same proximity badge.

---

## 6. Detection and Tracking Review

### 6.1 What Exists Today
`DefaultDecisionEngine` (`fusion/decision/DecisionEngine.kt:74-92, 165-288`) implements a **genuine lightweight nearest-centroid spatial-temporal tracker**, going beyond simple speech cooldowns:
- **Persistent Track IDs:** `TrackedObject.trackId` assigned monotonically via `nextTrackId++`.
- **Association Between Frames:** Greedy same-class Euclidean center distance (`sqrt(dx^2 + dy^2) <= trackingMaxDisplacement` = `0.25f`).
- **Temporal Stability Gate:** Requires `observationCount >= 2` and `positionObservationCount >= 2` before generating an `AlertCandidate` (`DecisionConfig.minimumStableObservations = 2`).
- **Height & Proximity Smoothing:** EMA on `smoothedHeight` (`alpha = 0.35f`), dual-threshold hysteresis (`0.04f`), and 2-frame state persistence (`proximityPersistenceObservations = 2`).
- **Expiration:** Purges tracks where `timestampMs - lastSeenTimestampMs > 1000L` (`objectDisappearanceTimeoutMs`).

### 6.2 Tracking Deficits & Bugs
1. **No Bounding-Box Coordinate or Confidence Smoothing:** `track.lastBoundingBox` and `track.confidence` (`DecisionEngine.kt:222-223`) are overwritten with raw single-frame values on every match; only `smoothedHeight` is filtered. Jittery boxes near `0.33f` / `0.67f` cause `position` oscillation (`positionObservationCount` resets to `1`), delaying alerts or triggering repeated `"on your left"` / `"ahead"` switches.
2. **No Missing-Frame Tolerance in Alert Emission:** Candidates are only formed from `updatedTracksInThisCycle` (`DecisionEngine.kt:294`). A single dropped detection frame (200 ms) removes the track from `selectedAlerts` for that cycle, and if `detections.isEmpty()` (`DecisionEngine.kt:176-184`), `process()` returns early immediately after stale-track purging.
3. **Greedy Order-Dependent Matching & ID Switching:** Iteration order over `trackedObjects` (`DecisionEngine.kt:195`) greedily claims the nearest centroid without IoU, box-size consistency, or global assignment (e.g., Hungarian/cost matrix). Crossing people or multiple chairs can swap `trackId`s, corrupting `smoothedHeight`, `currentProximity`, and `lastSpokenPosition`.
4. **No Camera-Pan / Ego-Motion Compensation:** A `0.25f` normalized displacement threshold across 200 ms breaks tracks during normal user head/hand panning, resetting `observationCount` to `1` and re-triggering announcements for stationary obstacles.
5. **Broken `SpeechEventArbitrator.spokenSemanticKeys` Lifecycle (Critical):** `DefaultSpeechEventArbitrator` adds `"${className}|${position}|${proximity}"` to `spokenSemanticKeys` when speaking (`SpeechEventArbitrator.kt:169`), and relies on `onObjectDisappeared(className)` (`SpeechEventArbitrator.kt:296-300`) to clear it when an object leaves. **`onObjectDisappeared()` is never called anywhere.** Consequently, once an alert key is spoken, it is **silently rejected for the rest of the session** even after the track expires (`> 1000 ms`) and a new object of the same class later enters that sector at that proximity!
6. **Class-Level `lastSpokenPositions` Cross-Track Interference (`DecisionEngine.kt:171-173`):** Removing `stale.className.lowercase()` from `lastSpokenPositions` when one instance disappears mutates shared class state while other tracks of the same class remain active.
7. **Cooldown-Induced UI Flicker & Same-Class Blocking (`DecisionEngine.kt:354-382`):** `lastAlertTimestamps` is keyed by `"${className}_${position}_${proximity}"` (not `trackId`) and is updated even when Step 7 suppresses speech, removing the track from `selectedAlerts` for the next 2500 ms. As a result: (a) `CameraAssistanceScreen` flickers between `"<object>, ..."` and `"Scanning path ahead"`, and (b) a second distinct `person` entering `(CENTER, NEAR)` within 2500 ms of a previous `person` is suppressed.

---

## 7. Spatial Awareness and Proximity Review

### 7.1 Formulas, Thresholds, and Heuristics Observed

1. **Horizontal Direction (`Detection.kt:22-32`, `DecisionConfig.kt:26-27`):**
   - `centerX = (left + right) / 2f` (normalized `[0.0, 1.0]` upright frame)
   - `LEFT`: `centerX < 0.33f`; `CENTER`: `0.33f <= centerX < 0.67f`; `RIGHT`: `centerX >= 0.67f`.
   - **Defect:** `DefaultDecisionEngine` reads `det.position` computed by `YoloV8Detector` using `DetectorConfig.positionLeftBoundary / positionRightBoundary` (`0.33f / 0.67f`), **ignoring** `DecisionConfig.leftZoneBoundary` and `rightZoneBoundary`.
   - **Limitation:** Uses only `centerX`, ignoring box horizontal span (`left..right`). A wide vehicle or table with `centerX = 0.28f` and `right = 0.65f` encroaches across most of the `CENTER` walking corridor yet is reported solely as `"on your left"`.

2. **Relative Proximity (`ProximityEstimator.kt:23-103`, `DecisionConfig.kt:34-36, 79-105`):**
   - **Evidence used:** Monocular normalized bounding-box height `height = bottom - top` only (area `width * height` is checked only for `<= 0f`). Vertical image position (`bottom` / ground contact), depth maps, IMU pitch, and camera FOV/calibration are **not** used.
   - **EMA Smoothing:** `smoothedHeight_t = 0.35 * rawHeight_t + 0.65 * smoothedHeight_{t-1}` (`DecisionConfig.kt:34`, `DecisionEngine.kt:230`).
   - **Thresholds (`DecisionConfig.kt:79-105`):**
     - Tall (`nearHeight = 0.60f, mediumHeight = 0.30f`): `person`, `door`*, `refrigerator`, `stairs`*
     - Medium (`nearHeight = 0.55f, mediumHeight = 0.25f`): `chair`, `table` (`dining table`), `bed`, `car`, `bus`, `truck`, `bicycle`, `motorcycle`
     - Small (`nearHeight = 0.38f, mediumHeight = 0.15f`): `bag` (`backpack`, `handbag`, `suitcase`), `book`, `cup`
     - Fallback (`nearHeight = 0.55f, mediumHeight = 0.25f`): all remaining COCO classes
     - *(\*Note: `door` and `stairs` do not exist in `coco_labels.txt`, so those rules never trigger with `yolov8n.tflite`.)*
   - **Hysteresis (`ProximityEstimator.kt:72-103`):** `hysteresis = 0.04f`. Upgrades (`FAR -> MEDIUM`, `MEDIUM -> NEAR`) trigger at `>= mediumHeight` / `>= nearHeight`; downgrades (`NEAR -> MEDIUM`, `MEDIUM -> FAR`) trigger only below `nearHeight - 0.04f` / `mediumHeight - 0.04f`, plus `proximityPersistenceObservations = 2` consecutive frames.
   - **Monocular Validity Caveat:** Bounding-box height is a coarse angular-size heuristic, **not** metric distance. Cropped close-up obstacles (e.g., hood of a car or torso of a close person clipped by frame bounds) or horizontally oriented obstacles (parked car broadside) can yield `height < nearHeight` and be underestimated as `MEDIUM` or `FAR`.

3. **Walking-Path Relevance & Approach/Movement:**
   - **No class relevance filtering:** All 80 COCO classes (including `toothbrush`, `fork`, `spoon`, `tie`, `tv`, `clock`, `remote`, `banana`, `airplane`) are treated as valid obstacle alerts if `confidence >= 0.40f`.
   - **No movement or approach estimation:** Neither `dx/dt` nor `d(height)/dt` (expansion / loom rate) is computed; `COLLISION_WARNING` and `IMMEDIATE_OBSTACLE` are never generated.
   - **Unsupported Safety Claim:** `ScreenVoiceActions.kt:211` states `"Path clear. Scanning forward for obstacles."` when `detections.isEmpty()`, violating the project safety boundary (`AGENTS.md` Safety & Ethics and prompt constraints).

---

## 8. Decision Engine Review

Tracing `DefaultDecisionEngine.process()` (`DecisionEngine.kt:165-433`):

1. **Object Relevance Filtering:** Only `confidence >= 0.40f` (`DecisionEngine.kt:189`); no COCO class allowlist/blocklist and no minimum box area filter.
2. **Priority Hierarchy & Alias Indexing Bug (`DecisionConfig.kt:42-64, 111-134`):**
   - `normalizeClassName()` maps `"dining table" -> "table"` and `"backpack", "handbag", "suitcase" -> "bag"`.
   - Yet `DEFAULT_PRIORITY_ORDER` (19 items) includes `"dining table"`, `"backpack"`, `"handbag"`, and `"suitcase"` as separate entries! Because `getPriorityRank()` searches the list using `canonical` (`"table"`, `"bag"`), indices 9, 14, 15, 16 are unreachable, inflating `(priorityOrder.size - index) * 10` for earlier entries:
     - `person` = 200 (`URGENT`), ..., `table` = 110 (`URGENT`), **`chair` = 100 (`URGENT`)**, `bed` = 90 (`HIGH`), `refrigerator` = 80 (`HIGH`), `bag` = 70 (`HIGH`), `book` = 30 (`MEDIUM`), `cup` = 20 (`LOW`).
   - Meanwhile, real obstacles like `bench`, `couch`, `fire hydrant`, `stop sign`, `potted plant`, `dog` fall into `defaultPriority = LOW` (`rank = 10` -> `SpeechPriority.BACKGROUND_INFO`).
3. **Sorting Comparator Misses Proximity (`DecisionEngine.kt:325-347`):**
   - Ranks by: `priorityRank` -> `CENTER vs side` -> `confidence` -> `observationCount` -> `position.ordinal` -> `className`.
   - **Missing term:** `ProximityLevel` (`NEAR > MEDIUM > FAR`) is completely omitted! A `FAR` `person` (`LEFT`, conf 0.70) outranks a `NEAR` `chair` or `NEAR` `car` (`CENTER`, conf 0.85) when `maxSelectedAlerts = 2`.
4. **Cooldown, Expiration, and Speech Triggering:**
   - `cooldownPeriodMs = 2500L`, `maxSelectedAlerts = 2`, `objectDisappearanceTimeoutMs = 1000L`.
   - Step 7 (`DecisionEngine.kt:389-423`) triggers `newAlertEvents` only on `isPositionChange` (`lastSpokenPosition != candidate.position`) or `isEscalation` (`FAR->MEDIUM`, `FAR->NEAR`, `MEDIUM->NEAR`). De-escalations remain silent, and stable `NEAR` does not repeat.
   - **Bug:** If an obstacle steps `NEAR -> MEDIUM -> NEAR` within 2500 ms, Step 6 (`lastAlertTimestamps[key]`) suppresses the re-escalation back to `NEAR` until cooldown expires.
5. **Interaction with Other Modes:**
   - `CameraManager.onModeChanged()` (`CameraManager.kt:1023-1075`) resets `yoloAnalyzer` and switches analyzers on mode transitions. However, switching to `VisionMode.NAVIGATION` calls `stopCamera()` (`CameraManager.kt:1072-1075`) because `VisionMode.NAVIGATION.requiresCamera == false`, so `NAVIGATE` obstacle detection and `NAVIGATION` GPS guidance cannot currently run together despite `VisionMode.kt:91`.

---

## 9. Speech Coordination Review

1. **Single-Channel Obstacle Arbitration (`DefaultSpeechEventArbitrator.kt:71-317`):**
   - Enforces one spoken obstacle at a time (`_activeAlert`), queueing extras in an `ArrayDeque` with `pendingAlertMaxAgeMs = 4000L` and `activeUtteranceTimeoutMs = 10000L`.
   - **Defects:**
     - `spokenSemanticKeys` is never cleared on disappearance (`onObjectDisappeared` uncalled — see Section 6.2).
     - `pendingQueue` is strict FIFO (`ArrayDeque`), **not** prioritized and **cannot preempt** a lower-priority active obstacle utterance when a `NEAR` `person` or `car` arrives (`SpeechEventArbitrator.kt:136-142`).
     - `checkActiveTimeout()` (`SpeechEventArbitrator.kt:150`) is never scheduled; recovery relies solely on `DefaultSpeechController`'s watchdog (`>= 8000 ms`) or the next `submit()` call.
2. **Central Speech Controller (`DefaultSpeechController.kt:37-929`):**
   - Well-structured `PriorityQueue`, `dedupWindowMs = 1500L`, `maxPendingQueueSize = 12`, TTL expiry check, mode/session invalidation (`isInactiveModeOrSessionLocked`), and daemon watchdog (`MIN_WATCHDOG_TIMEOUT_MS = 8000L`, `150 ms/char`).
   - **Mode Announcement Cut-off:** `CameraManager.bindCameraInternal()` (`CameraManager.kt:658`) announces `VisionMode.NAVIGATE` at `SpeechPriority.NORMAL`. Any `chair`/`table`/`person` detected within the first ~400 ms emits `AlertPriority.URGENT`/`HIGH` -> `SpeechPriority.HIGH` (`PREEMPT_LOWER`), cutting off the mode intro mid-sentence.
3. **Voice Input Collision (`DefaultVoiceController.kt:197-221`):**
   - `startListening()` only calls `speechController?.stop()` once (`DefaultVoiceController.kt:198`), **never** calling `speechController.suspendNonCriticalSpeech()` or `notifyListeningActive(true)` (and never calling `resumeNonCriticalSpeech()` / `notifyListeningActive(false)` afterward). At 5 FPS, `YoloFrameAnalyzer` will submit new obstacle alerts while the user is speaking into the microphone.
4. **TTS Engine & Bluetooth Earbud Considerations (`AndroidTtsSpeechEngine` in `SpeechEngine.kt:38-187`):**
   - Uses `TextToSpeech(context.applicationContext, this)` with `Locale.US` (fallback `Locale.getDefault()`), `speechRate = 1.05f`, `speechPitch = 1.0f`, and `tts.speak(text, queueMode, null, utteranceId)`.
   - Does not configure `AudioAttributes` (`USAGE_ASSISTANCE_ACCESSIBILITY` / `CONTENT_TYPE_SPEECH`) or `AudioManager` focus/Bluetooth routing; Bluetooth A2DP wake-up latency / initial-syllable clipping requires physical testing on POCO F5.

---

## 10. Accessibility and Failure Handling

| Scenario | Current Behavior & Source Evidence | Assessment |
| :--- | :--- | :--- |
| **Mode Activation** | `MainScreen` -> `VisionEyeApp` sets `VisionMode.NAVIGATE` and opens `CameraAssistanceScreen`; `bindCameraInternal` attaches `yoloAnalyzer` and announces mode (`CameraManager.kt:656-659`). | Works when model/camera succeed; announces `"Scanning path for obstacles"` even if `yoloState.isReady == false`. |
| **Camera Permission** | `CameraAssistanceScreen.kt:143-175` checks permission and shows `CameraPermissionScreen` with accessible `"Allow camera access"` button. | **Good** visual/TalkBack flow; no automatic spoken prompt on permission screen entry unless user uses TalkBack. |
| **Camera Init / Runtime Failure** | `bindCameraInternal` catches binding exceptions -> `CameraState.Error` (`CameraManager.kt:723-728`), rendered by `CameraAssistanceScreen.kt:336-349`. **However**, `attachCameraXStateObserver` (`CameraManager.kt:775-792`) ignores runtime `CameraXCameraState` errors for the production rear camera, and `CameraState.Error` is never spoken via `SpeechController`. | **Critical/High Gap:** Blind users receive no spoken notification when the camera fails at startup or disconnects/errors mid-session. |
| **Model Init / Inference Failure** | `YoloV8Detector` sets `DetectorState.ModelMissing` / `ModelLoadError` / `ModelSchemaMismatch` / `InferenceError`. `CameraAssistanceScreen.kt:353-354` shows `yoloState.statusMessage`, **but `SpeechController` speaks nothing**, and `InferenceError` is unrecoverable (`YoloFrameAnalyzer.kt:86`). | **High Gap:** Blind user hears no failure alert when object detection is offline, and `"Status"` voice command still says `"Path clear"`. |
| **Loss of Camera Frames** | `FrameAnalysisDispatcher` tracks `receivedFrameCount` and `frameAgeMs`, **but no watchdog or UI/speech alert** triggers if frames stop arriving while state stays `Streaming`. | **Medium Gap:** Silent degradation if CameraX stalls. |
| **Mode Switching & Stop/Restart** | `CameraManager.onModeChanged()` resets `yoloAnalyzer` and deactivates other coordinators (`CameraManager.kt:1032-1041`). `CameraAssistanceScreen` `DisposableEffect` calls `unbindCamera()` on dispose (`CameraAssistanceScreen.kt:160-164`); `BackHandler` and `"Stop camera"` call `stopCamera()` (`CameraAssistanceScreen.kt:114-117, 156-158`). | Clean analyzer/arbitrator reset, though `AndroidView.update` re-binds whenever `cameraState is CameraState.Idle` (`CameraAssistanceScreen.kt:193-195`). |
| **Screen Semantics & TalkBack** | High-contrast palette (`VisionEyeDarkColors`), `>= 48dp` touch targets (`VisionComponents.kt`), `heading()` and `contentDescription` on buttons/headers. **Conflict:** `primaryAlert` uses `liveRegion = LiveRegionMode.Polite` (`CameraAssistanceScreen.kt:359`), causing TalkBack to speak UI updates over VisionEye's own TTS, exacerbated by the 2.5s `"Scanning path ahead"` flicker. | **High Accessibility Issue:** Double-speech and chatter under TalkBack. |
| **Haptic Feedback** | `UserPreferences.hapticFeedbackEnabled = true` (`UserPreferences.kt:13`) exists in data model, **but zero haptic/vibration APIs exist anywhere in `app/src/main`**. | **Missing Requirement** (`AGENTS.md` Accessibility #4). |
| **Screen Wake / Low-Light / Safety** | No `keepScreenOn` flag in `CameraAssistanceScreen` or `MainActivity` (screen timeout pauses CameraX silently). No low-light brightness check. `MainScreen.kt:240, 373` displays the white-cane non-replacement disclaimer, **but `ScreenVoiceActions.kt:211` says `"Path clear"`** when `detections` is empty. | **Critical Safety Violation** in voice status response; missing wake lock and low-light warning. |

---

## 11. Performance Risks

> [!NOTE]
> Per audit rules, **no runtime FPS, inference latency, CPU, memory, or battery numbers are estimated or fabricated**. The items below are static code-level bottlenecks requiring physical profiling on the **POCO F5**.

1. **Synchronous Main-Thread Cold-Start Blocking (`VisionEyeApplication.onCreate` -> `CameraManager` -> `YoloFrameAnalyzer.init` -> `YoloV8Detector.initialize`):** Loads labels, mmaps 12.84 MB `yolov8n.tflite`, initializes 4-thread TFLite `Interpreter`, validates tensors, and allocates ~6.5 MB of buffers synchronously on the UI thread at app launch (`VisionEyeApplication.kt:92`, `CameraManager.kt:92`, `YoloFrameAnalyzer.kt:79`, `YoloV8Detector.kt:59-127`).
2. **Per-Frame Bitmap Churn (3 `Bitmap` Allocations per Analyzed Frame):**
   - `frame.toBitmap()` (`YoloFrameAnalyzer.kt:94`) allocates ARGB `Bitmap` #1 via CameraX YUV->RGB conversion (ignoring zero-copy `VisionFrame.readData()`).
   - `rotateBitmap()` (`ImagePreprocessor.kt:74`) allocates `Bitmap` #2 (`90°` rear sensor rotation).
   - `letterbox()` (`ImagePreprocessor.kt:99`) allocates `Bitmap` #3 (`640×640` ARGB_8888 ≈ 1.64 MB) + `Canvas` + `RectF`.
   - None of these intermediate bitmaps are recycled or pooled.
3. **Per-Frame Output Tensor Heap Allocation (`YoloV8Detector.kt:162`):** `Array(1) { Array(84) { FloatArray(8400) } }` allocates 86 array objects totaling ~2.82 MB of heap floats on every frame (~14.1 MB/s GC pressure at 5 FPS).
4. **Scalar `ByteBuffer.putFloat()` Loop (`ImagePreprocessor.kt:162-180`):** 1,228,800 individual `putFloat()` calls per frame on a direct `ByteBuffer` instead of bulk array writes (`FloatBuffer.put(FloatArray)`).
5. **Unnecessary `ImageCapture` Use Case Bound in `NAVIGATE` (`CameraManager.kt:282, 632-641`):** `bindCamera()` binds `FULL_THREE_USE_CASES` (`Preview` + `ImageAnalysis` + `ImageCapture`), though `NAVIGATE` never calls `captureImage()`.
6. **CPU-Only TFLite Execution (`YoloV8Detector.kt:86-88`):** `Interpreter.Options` configures `numThreads = 4` without GPU/NNAPI or explicit XNNPACK delegate tuning.
7. **Frame Scheduler & Age Behavior:** `FrameScheduler` (`FrameScheduler.kt:43-56`) uses `AtomicBoolean` CAS + `minIntervalMs = 200L` (5 FPS) and `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST`, which prevents unbounded frame queues. However, `FrameAnalysisDiagnostics.frameAgeMs` is only computed for observability (`FrameAnalyzer.kt:263-267`) and never drops stale frames if CameraX stalls/buffers.
8. **Resource Release Gap (`MainActivity.kt`):** `CameraManager.release()`, `DefaultSpeechController.shutdown()`, and `DefaultVoiceController.destroy()` are never called in `MainActivity.onDestroy()` (though `CameraManager` unbinds CameraX via `LifecycleOwner` and `onDispose`).

---

## 12. Confirmed Defects

| ID | Summary | Source Location |
| :--- | :--- | :--- |
| **DEF-01** | `DefaultSpeechEventArbitrator.spokenSemanticKeys` permanently blocks recurring alerts for the same `(class, position, proximity)` because `onObjectDisappeared()` is never invoked anywhere. | `SpeechEventArbitrator.kt:81,112,169,296-300`; `YoloFrameAnalyzer.kt` |
| **DEF-02** | `"Navigate"` / `"Status"` voice action speaks `"Path clear. Scanning forward for obstacles."` on 0 detections—even when camera/detector failed or non-COCO obstacles exist. | `ScreenVoiceActions.kt:205-214` |
| **DEF-03** | `CameraManager.attachCameraXStateObserver()` ignores `CameraXCameraState` errors in production rear-camera mode (`isDiagnosticSessionActive == false`). | `CameraManager.kt:775-792` |
| **DEF-04** | `YoloV8Detector.initialize()` runs synchronously on the UI main thread during `VisionEyeApplication.onCreate()`. | `VisionEyeApplication.kt:92`; `CameraManager.kt:92`; `YoloFrameAnalyzer.kt:79` |
| **DEF-05** | `YoloV8Detector.detect()` transitions permanently to `DetectorState.InferenceError` on any exception with no recovery path. | `YoloV8Detector.kt:177-181`; `YoloFrameAnalyzer.kt:86-89` |
| **DEF-06** | `DecisionEngine` updates `lastAlertTimestamps` and suppresses `selectedAlerts` during cooldown even when speech wasn't triggered, causing 2.5s UI/TalkBack banner flickering and cross-track suppression. | `DecisionEngine.kt:354-382`; `CameraAssistanceScreen.kt:353-359` |
| **DEF-07** | `DEFAULT_PRIORITY_ORDER` contains redundant alias entries (`dining table`, `backpack`, `handbag`, `suitcase`) that inflate ranks and elevate `chair`/`table` to `AlertPriority.URGENT`, plus unmapped non-COCO classes (`door`, `stairs`). | `DecisionConfig.kt:42-64,87-89,111-134` |
| **DEF-08** | `DefaultDecisionEngine` ignores `DecisionConfig.leftZoneBoundary`/`rightZoneBoundary` (uses `DetectorConfig` via `det.position` instead), and `sortedCandidates` omits `ProximityLevel` (`NEAR` vs `FAR`). | `DecisionEngine.kt:216,325-347`; `YoloV8Detector.kt:308-312` |
| **DEF-09** | `DefaultVoiceController.startListening()` never calls `suspendNonCriticalSpeech()` / `notifyListeningActive(true)`, allowing 5 FPS obstacle TTS to talk over the microphone. | `DefaultVoiceController.kt:197-221`; `DefaultSpeechController.kt:420-460` |
| **DEF-10** | `DetectionOverlay` matches `selectedAlerts` to boxes by `(className, position)` instead of `trackId`/box, mislabeling duplicate-class objects in the same sector. | `CameraAssistanceScreen.kt:587-590` |

---

## 13. Missing Functionality & Reusable Assets

### 13.1 Missing Functionality in `NAVIGATE`
- **Audio Error & Stalled-Stream Announcements:** No spoken warning when camera binding fails, frames stop arriving, or `YoloV8Detector` enters `ModelMissing` / `ModelLoadError` / `ModelSchemaMismatch` / `InferenceError`.
- **COCO Class Relevance Filtering:** No allowlist/denylist separating physical navigation hazards from indoor clutter (`toothbrush`, `fork`, `tie`, `clock`, `tv`, etc.).
- **Width-Aware Path Corridor Overlap:** Horizontal zoning uses `centerX` only, ignoring wide obstacles extending into the center path.
- **Approach / Looming Velocity & `COLLISION_WARNING` Emission:** `TrackedObject` does not track `d(height)/dt` or `dx/dt`, so fast-approaching objects never escalate to `COLLISION_WARNING` / `IMMEDIATE_SAFETY`.
- **Bounding-Box & Confidence Smoothing / Missing-Frame Coasting:** Only `smoothedHeight` is EMA-filtered; single missed frames drop `selectedAlerts`.
- **Priority-Aware Preemption in `SpeechEventArbitrator`:** Pending queue is FIFO (`ArrayDeque`) and cannot preempt lower-priority active speech.
- **Haptic Feedback & Screen Keep-Awake:** Zero vibration feedback (`UserPreferences.hapticFeedbackEnabled` unused) and no `keepScreenOn` during active `NAVIGATE` walking.
- **Low-Light / Occluded Lens Detection:** No frame luma check to warn the user when visual detection is degraded by darkness.
- **Lazy Mode-Scoped Model Lifecycle:** `AiModelManager` is unimplemented; `yolov8n.tflite` is loaded at app start and never unloaded when switching to `NAVIGATION`/`SOS`.

### 13.2 Existing Reusable Implementations in Repo
- `VisionFrame.readData()` (`VisionFrame.kt:90`, `CameraXFrameAdapter.kt:38-59`): Zero-copy `YUV_420_888` plane access ready for direct YUV->RGB/letterbox preprocessing without `imageProxy.toBitmap()`.
- `DefaultSpeechController.suspendNonCriticalSpeech()` / `resumeNonCriticalSpeech()` / `notifyListeningActive()` (`DefaultSpeechController.kt:420-460`): Already implemented and unit-tested; simply not wired by `DefaultVoiceController`.
- `DefaultSpeechEventArbitrator.onObjectDisappeared()` & `checkActiveTimeout()` (`SpeechEventArbitrator.kt:150, 296`): Already implemented; simply never invoked by `YoloFrameAnalyzer`.
- `PageStabilityTracker` (`read/PageStabilityTracker.kt:29-131`): Demonstrates normalized center-drift and relative area-variation stability metrics that can inform bounding-box stability checks.

---

## 14. Prioritized Improvement Backlog

### OD-01 — Wire Track Disappearance to `SpeechEventArbitrator` & Fix Cooldown/UI State Coupling
- **Severity:** Critical
- **Affected Files & Lines:** `fusion/decision/DecisionEngine.kt:169-175, 354-382`, `ai/YoloFrameAnalyzer.kt:100-114`, `speech/SpeechEventArbitrator.kt:112, 169, 296-300`
- **Current Behavior:** `spokenSemanticKeys` in `DefaultSpeechEventArbitrator` is never cleared when a tracked object disappears (`onObjectDisappeared` is uncalled), permanently blocking repeat alerts for the same `(class, position, proximity)` in a session. Simultaneously, `DecisionEngine` suppresses `selectedAlerts` during the 2500 ms cooldown even when no new speech was requested, causing UI banner flickering.
- **Evidence from Source Code:** `SpeechEventArbitrator.kt:112,169` adds key to `spokenSemanticKeys`; `Select-String` across `app/src/main` confirms zero callers of `onObjectDisappeared`; `DecisionEngine.kt:360-368` drops `candidate` from `selected` on cooldown.
- **Root Cause:** `DecisionResult` does not report expired/disappeared tracks or classes to `YoloFrameAnalyzer`, and `DecisionEngine` conflates UI active-track visibility (`selectedAlerts`) with speech emission cooldowns (`lastAlertTimestamps`).
- **Recommended Correction:** (1) Return disappeared track IDs/classes in `DecisionResult` (or time-expire `spokenSemanticKeys` in `SpeechEventArbitrator` keyed by `trackId` + TTL) and invoke `onObjectDisappeared` from `YoloFrameAnalyzer`; (2) Keep stable active tracks in `selectedAlerts` for UI/overlay display, while gating only `newAlertEvents` by per-track/per-zone cooldown and escalation state.
- **Expected Benefit:** Restores reliable re-alerting when obstacles reappear and eliminates 2.5s UI/TalkBack flickering.
- **Implementation Complexity:** Low–Medium.
- **Dependencies:** None.
- **Manual Validation Method:** On POCO F5 in `NAVIGATE`, walk past a person/chair, point camera away for >2 seconds, point back at a person/chair in the same sector/distance, and verify audio alert fires reliably each time while HUD text remains steady while visible.

### OD-02 — Remove Unsafe `"Path clear"` Voice Claim & Speak Camera/Detector Failures
- **Severity:** Critical
- **Affected Files & Lines:** `voice/ScreenVoiceActions.kt:205-214`, `ai/YoloFrameAnalyzer.kt:79-89, 130-139`, `camera/CameraManager.kt:656-659, 745, 770-793`
- **Current Behavior:** `"Navigate"` / `"Status"` voice command speaks `"Path clear. Scanning forward for obstacles."` whenever `yoloState.detections` is empty, even if the model failed or camera errored. `CameraManager` announces `"Navigate mode active. Scanning path for obstacles"` even when `YoloV8Detector` is not `Ready`, and `attachCameraXStateObserver()` ignores production rear-camera `CameraXCameraState` errors.
- **Evidence from Source Code:** `ScreenVoiceActions.kt:208-212`; `CameraManager.kt:658, 775-792`; `YoloFrameAnalyzer.kt:85-89`.
- **Root Cause:** Missing readiness/camera-health checks in `ScreenVoiceActions` and `YoloFrameAnalyzer`, unsafe safety phrasing, and `isDiagnosticSessionActive && isExternal` guard blocking rear-camera error handling.
- **Recommended Correction:** (1) Replace `"Path clear..."` with `"No known obstacles detected. Continue using your white cane."` when `cameraState is Streaming && yoloState.isReady`, and report explicit unavailability when camera or detector is not ready; (2) Emit spoken TTS alert on `CameraState.Error` and `DetectorState` failures (`ModelMissing`, `ModelLoadError`, `ModelSchemaMismatch`, `InferenceError`); (3) Propagate `CameraXCameraState` fatal/error states in production rear-camera sessions.
- **Expected Benefit:** Eliminates false safety assurances and ensures blind users are immediately notified if visual assistance fails.
- **Implementation Complexity:** Low.
- **Dependencies:** None.
- **Manual Validation Method:** Revoke camera permission or test with missing model / covered lens / `"Status"` voice command on POCO F5; verify spoken status never claims `"Path clear"` and announces unavailability on errors.

### OD-03 — Move `YoloV8Detector.initialize()` Off the UI Main Thread & Add Inference Recovery
- **Severity:** High
- **Affected Files & Lines:** `VisionEyeApplication.kt:92`, `camera/CameraManager.kt:92`, `ai/YoloFrameAnalyzer.kt:77-81`, `ai/YoloV8Detector.kt:59-127, 177-181`
- **Current Behavior:** `YoloV8Detector.initialize()` loads labels, mmaps 12.84 MB `yolov8n.tflite`, constructs `Interpreter`, runs `ModelValidator`, and allocates buffers synchronously during `VisionEyeApplication.onCreate()`. Any transient exception in `detect()` permanently locks state to `InferenceError`.
- **Evidence from Source Code:** `VisionEyeApplication.kt:92` -> `CameraManager.kt:92` -> `YoloFrameAnalyzer.kt:79`; `YoloV8Detector.kt:179`.
- **Root Cause:** Eager initialization in `YoloFrameAnalyzer.init` on the constructing thread and permanent error state transition without retry counter or reset.
- **Recommended Correction:** Initialize `YoloV8Detector` lazily on `analysisExecutor` (or `Dispatchers.Default`) when `NAVIGATE` activates, emit `Initializing` status until ready, and implement bounded retry/recovery (e.g., reset to `Ready` or re-initialize once after transient `InferenceError` rather than permanent lockout).
- **Expected Benefit:** Eliminates main-thread cold-start ANR/jank risk and avoids loading `yolov8n.tflite` when launching `NAVIGATION` or `SOS`.
- **Implementation Complexity:** Medium.
- **Dependencies:** OD-02 (so initialization failure/readiness is clearly communicated).
- **Manual Validation Method:** Cold-launch VisionEye on POCO F5 via Android Studio; verify immediate Home screen responsiveness and smooth transition into `NAVIGATE` with `"READY"` status once background init completes.

### OD-04 — Wire `DefaultVoiceController` to `SpeechController.suspendNonCriticalSpeech()`
- **Severity:** High
- **Affected Files & Lines:** `voice/VoiceController.kt:197-241, 266-303, 366-403`, `speech/DefaultSpeechController.kt:420-460`
- **Current Behavior:** `DefaultVoiceController.startListening()` calls `speechController?.stop()` once, leaving 5 FPS `NAVIGATE` alerts free to speak over the user's voice command 200 ms later.
- **Evidence from Source Code:** `VoiceController.kt:198` calls `stop()`; `Select-String` confirms `suspendNonCriticalSpeech` and `notifyListeningActive` are never called.
- **Root Cause:** Incomplete integration between `DefaultVoiceController` and existing `DefaultSpeechController` listening-coordination APIs.
- **Recommended Correction:** Call `speechController?.notifyListeningActive(true)` and `speechController?.suspendNonCriticalSpeech("voice_listening")` when starting listening, and `resumeNonCriticalSpeech()` + `notifyListeningActive(false)` on results, error, cancel, or watchdog timeout.
- **Expected Benefit:** Prevents obstacle TTS from colliding with `SpeechRecognizer` audio capture while preserving `IMMEDIATE_SAFETY` interruptions.
- **Implementation Complexity:** Low.
- **Dependencies:** None.
- **Manual Validation Method:** In `NAVIGATE` mode facing an obstacle on POCO F5, tap `"Speak a command"` and say `"Stop camera"` or `"Status"`; verify obstacle alerts pause during listening and resume cleanly if staying in `NAVIGATE`.

### OD-05 — Fix `DecisionConfig` Priority/Zone Bugs & Add Proximity-First Ranking + Class Relevance Filter
- **Severity:** High
- **Affected Files & Lines:** `fusion/decision/DecisionConfig.kt:42-64, 84-134`, `fusion/decision/DecisionEngine.kt:189, 216, 325-347`, `ai/YoloV8Detector.kt:308-312`
- **Current Behavior:** `DEFAULT_PRIORITY_ORDER` contains duplicate normalized aliases (`dining table`, `backpack`, `handbag`, `suitcase`) and non-COCO classes (`door`, `stairs`), elevating `chair`/`table` to `URGENT`; `sortedCandidates` ignores `ProximityLevel`; `DecisionConfig.leftZoneBoundary`/`rightZoneBoundary` are ignored; all 80 COCO classes (e.g., `toothbrush`, `fork`, `clock`) trigger spoken alerts.
- **Evidence from Source Code:** `DecisionConfig.kt:43-48, 56-64, 111-134`; `DecisionEngine.kt:189, 325-347`; `coco_labels.txt:1-80`.
- **Root Cause:** List-index rank formula mixed with `normalizeClassName()` aliases, missing `proximity` comparator term, and absence of an obstacle-relevant COCO class filter.
- **Recommended Correction:** (1) Clean `DEFAULT_PRIORITY_ORDER` to canonical COCO obstacle classes and use explicit `Map<String, AlertPriority>` / rank tiers; (2) Sort candidates with `NEAR` proximity weighted alongside/above class priority (`proximity` -> `priorityRank` -> path-overlap `CENTER` -> `confidence`); (3) Add configurable obstacle-relevant COCO class allowlist (filtering out tiny/irrelevant items like `fork`, `tie`, `toothbrush`, `airplane` unless explicitly enabled); (4) Recompute `HorizontalPosition` inside `DecisionEngine` using `DecisionConfig.leftZoneBoundary`/`rightZoneBoundary`.
- **Expected Benefit:** Ensures close obstacles (`NEAR`) are prioritized over distant ones (`FAR`) and stops noisy alerts for irrelevant household items.
- **Implementation Complexity:** Low–Medium.
- **Dependencies:** None.
- **Manual Validation Method:** Place a cup/phone/book alongside a close chair and a distant person on POCO F5; verify `NEAR` obstacle ahead is prioritized and non-obstacle clutter stays silent.

### OD-06 — Add Priority Preemption & Staleness Guard in `SpeechEventArbitrator` and Prevent Mode-Intro Cut-off
- **Severity:** High
- **Affected Files & Lines:** `speech/SpeechEventArbitrator.kt:136-143`, `camera/CameraManager.kt:658, 1038-1040`, `speech/SpeechController.kt:128-147`
- **Current Behavior:** `DefaultSpeechEventArbitrator` uses a FIFO `ArrayDeque` and cannot preempt an active low-priority obstacle utterance when a `NEAR` `person`/`car` arrives. Mode introduction (`SpeechPriority.NORMAL`) is immediately cut off if any `chair`/`person` (`HIGH`) is seen in the first 400 ms.
- **Evidence from Source Code:** `SpeechEventArbitrator.kt:136-142`; `CameraManager.kt:658`; `SpeechModels.kt:43-49, 159-168`.
- **Root Cause:** `ArrayDeque` lacks priority ordering/preemption, and non-urgent `MEDIUM`/`FAR` furniture gets `SpeechPriority.HIGH` (`PREEMPT_LOWER`).
- **Recommended Correction:** (1) Map `FAR`/`MEDIUM` non-urgent obstacles to `BACKGROUND_INFO`/`NORMAL` (`QUEUE`) and reserve `HIGH` (`PREEMPT_LOWER`) for `NEAR` or high-risk `CENTER` obstacles; (2) Allow `DefaultSpeechEventArbitrator` to preempt `_activeAlert` when an incoming alert has strictly higher `SpeechPriority` and order `pendingQueue` by priority then timestamp.
- **Expected Benefit:** Urgent close obstacles preempt background chatter, while the `NAVIGATE` mode intro isn't cut off by distant furniture.
- **Implementation Complexity:** Medium.
- **Dependencies:** OD-05.
- **Manual Validation Method:** Enter `NAVIGATE` facing a distant chair, then introduce a `NEAR` person; verify mode announcement finishes cleanly over distant chair and `NEAR` person preempts lower-priority speech.

### OD-07 — Fix `DetectionOverlay` Track Matching & TalkBack Double-Speech Conflict
- **Severity:** High
- **Affected Files & Lines:** `ui/screens/CameraAssistanceScreen.kt:352-360, 587-590`, `ui/components/VisionComponents.kt`
- **Current Behavior:** `primaryAlert` Text uses `liveRegion = LiveRegionMode.Polite`, causing TalkBack to speak every state change alongside `DefaultSpeechController` TTS. `DetectionOverlay` matches `selectedAlerts` by `(className, position)` instead of `trackId` or box coordinates.
- **Evidence from Source Code:** `CameraAssistanceScreen.kt:359, 587-590`.
- **Root Cause:** `LiveRegionMode.Polite` applied to a rapidly updating status banner while TTS already handles spoken obstacle output; `Detection` lacks `trackId`.
- **Recommended Correction:** Remove `liveRegion = LiveRegionMode.Polite` from `primaryAlert` when TTS is active (or gate to error/ready transitions only), and pass box-matched / `trackId`-matched proximity labels into `DetectionOverlay`.
- **Expected Benefit:** Eliminates TalkBack + TTS audio collisions and fixes duplicate proximity badges on same-class objects.
- **Implementation Complexity:** Low.
- **Dependencies:** OD-01.
- **Manual Validation Method:** Enable TalkBack on POCO F5, open `NAVIGATE`, and verify no overlapping double announcements occur while pointing at two chairs in the same sector.

### OD-08 — Reduce Per-Frame Bitmap & Output-Array Allocations and Bind Minimal Camera Use Cases
- **Severity:** Medium–High
- **Affected Files & Lines:** `ai/YoloFrameAnalyzer.kt:94`, `ai/YoloV8Detector.kt:144-166`, `ai/ImagePreprocessor.kt:71-118, 159-195`, `camera/CameraManager.kt:282, 609-641`
- **Current Behavior:** Every analyzed frame allocates 3 `Bitmap`s (`frame.toBitmap()`, `rotateBitmap()`, `letterbox()`), 1 `Canvas`, 1 `RectF`, 86 output float arrays (~2.82 MB), and runs 1.23M scalar `putFloat()` calls. `CameraManager.bindCamera()` also binds unused `ImageCapture` in `NAVIGATE` mode.
- **Evidence from Source Code:** `YoloFrameAnalyzer.kt:94`; `YoloV8Detector.kt:144-165`; `ImagePreprocessor.kt:74, 99, 162-180`; `CameraManager.kt:282, 632-641`.
- **Root Cause:** Convenience `Bitmap` APIs used instead of `VisionFrame.readData()` (`Yuv420_888`), unpooled intermediate bitmaps/output arrays, and fixed `FULL_THREE_USE_CASES` profile.
- **Recommended Correction:** (1) Pre-allocate and reuse `cachedOutputArray` (or direct `ByteBuffer`) in `YoloV8Detector` and a `FloatArray` staging buffer for `FloatBuffer.put()`; (2) Recycle intermediate rotated/letterboxed bitmaps or reuse a single `640×640` `Bitmap` + `Canvas` (and ultimately convert `VisionFrameData.Yuv420_888` directly to rotated letterboxed NCHW floats); (3) Bind `PREVIEW_AND_ANALYSIS` for `NAVIGATE`/`CURRENCY`/`PEOPLE`, reserving `FULL_THREE_USE_CASES` for `READ`; (4) Replace deprecated `setTargetAspectRatio(RATIO_4_3)` with `ResolutionSelector` and verify `Preview`/`ImageAnalysis` alignment.
- **Expected Benefit:** Lower GC pressure, lower thermal throttling, and potentially faster preprocessing/inference on POCO F5.
- **Implementation Complexity:** Medium.
- **Dependencies:** None (reuse of `cachedOutputArray` is trivial; direct YUV->NCHW is medium).
- **Manual Validation Method:** Run `NAVIGATE` continuously for 5–10 minutes on POCO F5 and monitor Android Studio Profiler (CPU, Memory/GC) and `FrameAnalysisDiagnostics` (`lastProcessingDurationMs`, `processedInferenceFps`).

### OD-09 — Improve Spatial Corridor Coverage, Bounding-Box Smoothing, and Missing-Frame Tolerance
- **Severity:** Medium
- **Affected Files & Lines:** `ai/Detection.kt:22-32`, `fusion/decision/DecisionEngine.kt:191-299`, `fusion/decision/ProximityEstimator.kt:23-54`
- **Current Behavior:** Horizontal direction uses only `centerX`, missing wide obstacles intruding into the center path. `lastBoundingBox` and `confidence` are unsmoothed, and 1 missed frame pauses candidate generation.
- **Evidence from Source Code:** `Detection.kt:22-32, 75`; `DecisionEngine.kt:203-225, 294`.
- **Root Cause:** Point-centroid horizontal check and raw-box storage without short coasting or IoU matching.
- **Recommended Correction:** (1) Compute walking-path overlap (e.g., box `[left, right]` intersecting `[0.33, 0.67]`) to flag wide encroaching obstacles as `CENTER` / path-relevant; (2) Smooth bounding-box coordinates (`EMA`) or apply IoU + centroid cost for track association; (3) Add 1-frame grace coasting (`missedFrames <= 1`) before dropping UI/track continuity; (4) Factor box width/area or clipping heuristics when boxes touch top/bottom frame edges to avoid underestimating very close cropped obstacles.
- **Expected Benefit:** Fewer missed wide obstacles, reduced label chatter near `0.33` / `0.67`, and steadier proximity tracking.
- **Implementation Complexity:** Medium.
- **Dependencies:** OD-01, OD-05.
- **Manual Validation Method:** Test wide objects (parked car, table) entering from the side and objects straddling the 1/3 boundary on POCO F5.

### OD-10 — Add Haptic Alerts, Screen Keep-Awake, Low-Light Warning, and Frame-Stall Watchdog
- **Severity:** Medium
- **Affected Files & Lines:** `ui/screens/CameraAssistanceScreen.kt`, `camera/FrameAnalyzer.kt`, `ai/YoloFrameAnalyzer.kt`, `data/model/UserPreferences.kt:13`
- **Current Behavior:** No haptic feedback is triggered despite `UserPreferences.hapticFeedbackEnabled = true` and `AGENTS.md` Accessibility #4. No `keepScreenOn` is set during `NAVIGATE`. No low-light luma check or frame-stall watchdog exists.
- **Evidence from Source Code:** `Select-String` found zero `Vibrat`/`Haptic`/`keepScreenOn` usages in `app/src/main`; `FrameAnalyzer.kt:223` computes `frameAgeMs` without alerting on stalls.
- **Root Cause:** Features not yet implemented in the UI/camera/feedback layers.
- **Recommended Correction:** (1) Set `keepScreenOn = true` on `CameraAssistanceScreen` while `currentMode == VisionMode.NAVIGATE && cameraState is Streaming`; (2) Trigger distinct tactile patterns via `Vibrator`/`VibrationEffect` on `NEAR` alerts and mode activation (respecting `UserPreferences.hapticFeedbackEnabled`); (3) Add lightweight Y-plane mean luma check on `VisionFrameData.Yuv420_888` to warn once if camera view is very dark/covered; (4) Trigger spoken warning if `receivedFrameCount` stalls for >3 seconds while `Streaming`.
- **Expected Benefit:** Hands-free walking continuity without screen sleep, non-audio tactile cues in noisy environments, and explicit low-light/stall warnings.
- **Implementation Complexity:** Low–Medium.
- **Dependencies:** OD-02.
- **Manual Validation Method:** Walk with POCO F5 without touching screen for >2 minutes (verify screen stays on), cover rear lens (verify low-light/obstruction warning), and verify vibration on `NEAR` alerts.

### OD-11 — Fix `YoloV8Detector` Coordinate Scaling Heuristic, Delegate Benchmarking, and Lifecycle Cleanup
- **Severity:** Low–Medium
- **Affected Files & Lines:** `ai/YoloV8Detector.kt:86-89, 220, 254, 369-382`, `ui/MainActivity.kt`
- **Current Behavior:** Per-box `if (cx <= 1.0f && w <= 1.0f)` scaling heuristic can mis-scale tiny edge boxes; `YoloV8Detector` runs CPU-only with 4 threads (no delegate benchmark/option); `MainActivity` never calls `cameraController.release()` or `speechController.shutdown()` on destroy.
- **Evidence from Source Code:** `YoloV8Detector.kt:86-88, 220, 254`; `MainActivity.kt:9-31`.
- **Root Cause:** Heuristic per-box check instead of tensor-wide inspection, conservative CPU default, and missing `onDestroy` teardown.
- **Recommended Correction:** Determine normalized vs. pixel coordinate space once per model/frame from sample ranges rather than per-box `cx <= 1.0f && w <= 1.0f`; add safe `MainActivity.onDestroy()` cleanup when finishing (`isFinishing`); benchmark XNNPACK/GPU delegate behavior physically on POCO F5 before enabling delegates.
- **Expected Benefit:** Eliminates edge-case box distortion and ensures clean resource teardown on exit.
- **Implementation Complexity:** Low.
- **Dependencies:** None.
- **Manual Validation Method:** Verify bounding-box alignment near left/top edges and inspect Logcat for clean detector/TTS shutdown when closing the app.

---

## 15. Recommended Implementation Phases

Prioritize minimal, surgical reliability fixes before introducing tracking complexity, delegates, or model changes:

### Phase 1 — Critical Reliability, Safety & Audio Hygiene (Minimal Code Changes)
- **OD-01:** Fix `SpeechEventArbitrator.onObjectDisappeared` wiring and decouple `DecisionEngine` UI `selectedAlerts` from speech cooldowns.
- **OD-02:** Remove `"Path clear"` claim in `ScreenVoiceActions`, propagate production rear-camera `CameraXCameraState` errors, and speak camera/detector failure states.
- **OD-04:** Wire `DefaultVoiceController` to `suspendNonCriticalSpeech()` / `notifyListeningActive()`.
- **OD-07:** Fix `CameraAssistanceScreen` TalkBack `liveRegion` double-speech and `DetectionOverlay` badge matching.

### Phase 2 — Decision Quality, Startup Performance & Speech Prioritization
- **OD-03:** Move `YoloV8Detector.initialize()` off the main thread into lazy background initialization + add bounded `InferenceError` recovery.
- **OD-05:** Clean `DEFAULT_PRIORITY_ORDER` aliases/non-COCO entries, add `ProximityLevel` to candidate sorting, add COCO obstacle relevance filtering, and honor `DecisionConfig` zone boundaries.
- **OD-06:** Add priority ordering/preemption to `SpeechEventArbitrator` and tune `SpeechPriority` tiers so distant furniture doesn't cut off mode intros.

### Phase 3 — Preprocessing Efficiency, Corridor Awareness & Field Hardening
- **OD-08:** Reuse `YoloV8Detector` output array, pool/recycle bitmaps or move to direct `VisionFrame.readData()` YUV->NCHW preprocessing, and bind `PREVIEW_AND_ANALYSIS` for `NAVIGATE`.
- **OD-09:** Add path-corridor overlap (`left..right` intersection with center zone), box/IoU association, and 1-frame missing-frame coasting.
- **OD-10 & OD-11:** Add `keepScreenOn`, haptic alerts, low-light Y-luma warning, frame-stall watchdog, coordinate-scaling cleanup, and `MainActivity` teardown; benchmark TFLite delegates on POCO F5.

---

## 16. Manual Android Studio Validation Plan (POCO F5)

Because compilation and physical-device validation are controlled manually in Android Studio on the **POCO F5**, use the following verification protocol after each implementation phase (and as a baseline today):

1. **Android Studio Build & Deployment:**
   - Open `VisionEye` in Android Studio; confirm Gradle JDK is set to Android Studio JBR (Java 21, e.g. `D:\UserData\AndriodStudio\jbr`).
   - Select `debug` build variant -> **Build → Make Project**.
   - Connect **POCO F5** via ADB, pair **Bluetooth earbuds** for audio output, and run (`Shift+F10`).
2. **Baseline & Post-Fix Checks (Metrics to Measure on POCO F5):**
   - **Cold-Start Timing:** Watch Android Studio Logcat (`Displayed com.bibin.visioneye/.ui.MainActivity`) and `YoloV8Detector` init logs to measure main-thread startup latency before vs. after OD-03.
   - **Real Inference & Pipeline Throughput:** Inspect `YoloFrameAnalyzer` / `FrameAnalysisDispatcher` metrics (visible in `CameraTestScreen` with `Test object detection: On` on Phone Back camera, or Logcat `YoloV8Detector` tag) to record actual POCO F5 `inferenceTimeMs`, `processedInferenceFps`, `receivedFps`, `frameAgeMs`, and Android Studio Memory Profiler GC frequency.
   - **Disappearance & Re-Alerting (OD-01):** Approach a person/chair until `"person, medium, ahead"` is spoken, turn away >2s, turn back; confirm repeat announcement fires.
   - **Safety & Error Announcements (OD-02):** Deny camera permission, cover the lens, and say `"Status"` via `"Speak a command"`; confirm VisionEye never claims `"Path clear"` and speaks explicit unavailability when camera/model fails.
   - **Voice & Bluetooth Audio Coexistence (OD-04, OD-06):** Wearing Bluetooth earbuds in `NAVIGATE` mode, tap `"Speak a command"` while obstacles are visible; verify obstacle TTS pauses during listening, Bluetooth audio does not clip or drop first syllables, and `NEAR` obstacles preempt lower-priority speech.
   - **TalkBack & Haptics (OD-07, OD-10):** Enable Android TalkBack, enter `NAVIGATE`, verify single clean spoken alerts without TalkBack double-speech, verify screen stays awake during a 2-minute walk test, and verify vibration triggers on `NEAR` alerts (Phase 3).
