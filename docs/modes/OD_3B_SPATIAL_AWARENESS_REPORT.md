# VisionEye — OD-3B: Spatial Awareness and Relative Proximity Report

**Date:** 2026-12-15  
**Target Hardware:** POCO F5 (built-in rear camera via CameraX, built-in mic, Bluetooth earbuds intended; external USB webcam/mic deferred).  
**Model Contract:** `yolov8n.tflite` preserved unmodified (`[1, 3, 640, 640]` NCHW Float32 -> `[1, 84, 8400]` Float32, `confidenceThreshold = 0.40f`, `iouThreshold = 0.45f`).  
**Verification Status:** Source-code edits and static cross-reference inspection complete. **No Gradle builds, unit tests, instrumentation tests, or physical POCO F5 runs were executed** (manual Android Studio validation required).

---

## 1. Previous Spatial Assessment Implementation & Task 0 Baseline

### 1.1 Baseline Status
Confirmed OD-2 and OD-3A changes are present across `ai/`, `camera/`, `fusion/decision/`, `speech/`, `ui/`, and `voice/`. As observed in OD-2 and OD-3A, deferred USB/UVC files (`AndroidUvcPreviewBackend.kt`, `UsbDeviceDiagnostics.kt`, `DirectUvcContract.kt`, `CameraTestScreen.kt`, etc.) remain in the working tree and were not refactored.

### 1.2 Prior Spatial Implementation (Task 1 Audit)
- **Direction Zones:** `YoloV8Detector.applyNms()` (`ai/YoloV8Detector.kt`) assigned `Detection.position` using `DetectorConfig.positionLeftBoundary` (`0.33f`) and `positionRightBoundary` (`0.67f`). `DefaultDecisionEngine.process()` (`fusion/decision/DecisionEngine.kt`) read `det.position` directly, ignoring `DecisionConfig.leftZoneBoundary` and `DecisionConfig.rightZoneBoundary`.
- **Coordinate Space:** `ImagePreprocessor.rotateBitmap()` + `letterbox()` + `LetterboxTransform.mapBoxToNormalized()` (`ai/ImagePreprocessor.kt`) mapped detections back to normalized `[0.0, 1.0]` coordinates in the upright un-cropped source image, while `PreviewCoordinateMapper.mapBoxToView()` (`ai/PreviewCoordinateMapper.kt`) handled `PreviewView.ScaleType.FILL_CENTER` projection solely for overlay rendering.
- **Proximity Estimation:** `ProximityEstimator` (`fusion/decision/ProximityEstimator.kt`) relied exclusively on `smoothedHeight` vs. class-tiered height thresholds (`ProximityThresholds`) with EMA (`0.35f`), hysteresis (`0.04f`), and 2-frame persistence (`DecisionConfig`), ignoring wide-object apparent area, edge truncation, center-zone overlap, and uncertainty.

---

## 2. Confirmed Defects Before OD-3B

1. **Ignored `DecisionConfig` Zone Boundaries:** Changing `DecisionConfig.leftZoneBoundary` or `rightZoneBoundary` had no effect because `DefaultDecisionEngine` consumed `det.position` precomputed by `YoloV8Detector` (`DetectorConfig`).
2. **Incomplete Bounding-Box Validation:** `LetterboxTransform.mapBoxToNormalized()` and `DefaultDecisionEngine.process()` did not reject `NaN`/`Infinity` values or zero-area degenerate boxes (e.g., boxes lying entirely inside letterbox padding).
3. **No Zone-Boundary Hysteresis / Persistence Coupling:** Single-track direction switches used raw `positionObservationCount` without a boundary hysteresis band (`±0.03f`) around `0.33f`/`0.67f`.
4. **No Center-Zone Overlap Evidence:** Wide objects whose `centerX` lay outside `[L, R]` but whose bounding box extended across the center sector reported only `LEFT` or `RIGHT` with no overlap fraction exposed.
5. **Height-Only Proximity Limitations & No Uncertainty Model:** Broadside wide objects (high `width`, high `area`, moderate `height`) and frame-edge-truncated close objects were underestimated by height alone, and no `SpatialUncertainty` representation existed.

---

## 3. Coordinate-Space Conventions

- **Spatial Source of Truth:** All spatial calculations (`classifyDirection`, `computeCenterOverlapFraction`, `isEdgeTruncated`, `computeEffectiveSizeScore`, `applyTruncationFloor`) operate on **normalized `[0.0, 1.0]` coordinates in the upright, un-letterboxed, un-cropped source image** produced by `ImagePreprocessor.rotateBitmap()` -> `letterbox()` -> `LetterboxTransform.mapBoxToNormalized()`—never on 640×640 model pixels or `FILL_CENTER`-cropped preview coordinates.
- **Validation & Sanitization:**
  - `BoundingBox` (`ai/Detection.kt`) adds `area`, `isValid`, and `sanitized(minDimension = 1e-4f)` (verifies finiteness, clamps to `[0.0f, 1.0f]`, and rejects zero/negative-span boxes).
  - `LetterboxTransform.mapBoxToNormalized()` (`ai/ImagePreprocessor.kt`) guards non-finite inputs, non-positive box width/height, and invalid scale/image sizes, enforcing `0 <= normLeft <= normRight <= 1` and `0 <= normTop <= normBottom <= 1`.
  - `YoloV8Detector.decodeYoloOutput()` (`ai/YoloV8Detector.kt`) skips non-finite/non-positive raw predictions and discards degenerate boxes (`sanitized() == null`) before NMS.
  - `DefaultDecisionEngine.process()` (`fusion/decision/DecisionEngine.kt`) sanitizes every incoming `Detection.boundingBox` and drops invalid/degenerate boxes.

---

## 4. Configurable Direction Zones

- `DecisionConfig` (`fusion/decision/DecisionConfig.kt`) validates in `init` that `leftZoneBoundary` and `rightZoneBoundary` are finite and satisfy `0f < leftZoneBoundary < rightZoneBoundary < 1f`, and adds `classifyDirection(normalizedX)`.
- `DefaultDecisionEngine.process()` always computes `configDirection = config.classifyDirection(sanitizedBox.centerX)` rather than trusting precomputed `det.position`, making `DecisionConfig` the single authoritative zone configuration across decisioning, spatial assessment, and `YoloDebugState.spatialConfig`.
- **Camera-Relative Semantics:** `LEFT`, `CENTER`, and `RIGHT` represent horizontal sectors of the **camera view**, not a guaranteed physical walking heading.

---

## 5. Center Overlap Formula

Implemented in `ProximityEstimator.computeCenterOverlapFraction()` (`fusion/decision/ProximityEstimator.kt`):
```kotlin
boxWidth = x2 - x1
intersectionWidth = max(0f, min(x2, R) - max(x1, L))
centerOverlapFraction = if (boxWidth > 0f) (intersectionWidth / boxWidth).coerceIn(0f, 1f) else 0f
```
where `[x1, x2]` are the object's normalized `[left, right]` coordinates and `[L, R]` are `DecisionConfig.leftZoneBoundary` and `DecisionConfig.rightZoneBoundary`.
- Kept strictly separate from `rawDirection` / `stabilizedDirection` inside `SpatialAssessment` (`fusion/decision/ProximityLevel.kt`) and `AlertCandidate` (`fusion/decision/AlertCandidate.kt`).
- Does not modify OD-3C obstacle-relevance ranking during OD-3B.

---

## 6. Relative Proximity Formulas & Uncertainty

Refined inside `ProximityEstimator` (`fusion/decision/ProximityEstimator.kt`) and `ProximityLevel.kt` while preserving existing `ProximityLevel` (`NEAR`, `MEDIUM`, `FAR`), `estimate()`, `estimateFromHeight()`, and `resolveWithHysteresis()` contracts:

1. **Wide-Object Area Score (`computeEffectiveSizeScore`):**
   - Baseline remains EMA-smoothed height `smoothedHeight` (`alpha = 0.35f`).
   - When an object is horizontally wide (`box.width > smoothedHeight`) and occupies substantial frame area (`box.area >= wideBoxAreaThreshold`, default `0.20f`), effective size score becomes `max(smoothedHeight, sqrt(box.area))`.
2. **Conservative Edge-Truncation Floor (`isEdgeTruncated`, `applyTruncationFloor`):**
   - `isEdgeTruncated()` checks whether any edge lies within `edgeTruncationMargin` (`0.02f`) of `[0.0f, 1.0f]`.
   - `applyTruncationFloor()` only elevates boxes whose `area >= 0.20f`: if clipped across both top and bottom edges (`top <= 0.02f && bottom >= 0.98f`), floors to `NEAR`; if clipped on top or bottom edge while `FAR`, floors to `MEDIUM`. Small lower-image objects (`area < 0.20f`) are **never** promoted solely for low `bottom` coordinates.
3. **Qualitative Uncertainty (`SpatialUncertainty`: `LOW`, `MEDIUM`, `HIGH`):**
   - `assessUncertainty()` assigns:
     - `HIGH`: `(isTruncated && confidence < 0.55f) || missedFrames > 0 || (observationCount < minimumStableObservations && isTruncated)`
     - `MEDIUM`: `isTruncated || confidence < 0.55f || isZoneTransitioning || observationCount < minimumStableObservations`
     - `LOW`: consistent non-truncated observations at `confidence >= 0.55f`.
4. **Safe Spoken Descriptions (`AlertMessageFormatter.formatWithUncertainty` in `AlertCandidate.kt`):**
   - Keeps `AlertMessageFormatter.format()` unchanged (`"<object>, <close|medium|far>, <on your left|ahead|on your right>"`).
   - Prefixes `"possible "` when `uncertainty == SpatialUncertainty.HIGH` (e.g., `"possible person, close, ahead"`), avoiding metric distances, collision promises, or path-clear claims.

---

## 7. Temporal Spatial Stabilization

Implemented per track in `DefaultDecisionEngine.updateMatchedTrackLocked()` (`fusion/decision/DecisionEngine.kt`) using `ProximityEstimator.resolveDirectionWithHysteresis()`:
- **Direction Hysteresis & Confirmation:** Applies `directionHysteresisMargin = 0.03f` around `leftZoneBoundary` and `rightZoneBoundary` and requires `directionPersistenceObservations = 2` consecutive matching frames before updating `track.lastPosition`, while preserving `track.rawDirection` for diagnostics.
- **Proximity Hysteresis & Confirmation:** Preserves EMA (`0.35f`), hysteresis (`0.04f`), and 2-frame persistence (`proximityPersistenceObservations = 2`) per track.
- **Missing & Expired Tracks:** `TEMPORARILY_MISSING` tracks update `SpatialAssessment.uncertainty = SpatialUncertainty.HIGH` and `lastObservationAgeMs` without generating new alerts or phantom detections; `EXPIRED` tracks are purged cleanly and cleared on session reset.

---

## 8. Configuration Parameters Before and After OD-3B

| Parameter (`DecisionConfig`) | Before OD-3B | After OD-3B | Purpose |
| :--- | :--- | :--- | :--- |
| `leftZoneBoundary` / `rightZoneBoundary` | `0.33f` / `0.67f` (unused in `DecisionEngine`) | `0.33f` / `0.67f` (validated `0 < L < R < 1`, enforced) | Authoritative camera-relative sectors |
| `directionHysteresisMargin` | *None* | `0.03f` | Suppresses zone-edge oscillation |
| `directionPersistenceObservations` | Coupled to `minimumStableObservations = 2` | `2` (validated `>= 1`) | Explicit direction transition persistence |
| `wideBoxAreaThreshold` | *None* | `0.20f` | Area gate for wide-object & truncation heuristics |
| `edgeTruncationMargin` | *None* | `0.02f` | Frame-border clipping margin |
| `proximitySmoothingAlpha` / `Margin` / `Persistence` | `0.35f` / `0.04f` / `2` | `0.35f` / `0.04f` / `2` (unchanged) | Existing proximity baseline preserved |

---

## 9. DecisionEngine Integration & Diagnostic Additions

- **Data Structures:**
  - `SpatialUncertainty` & `SpatialAssessment` added in `fusion/decision/ProximityLevel.kt`.
  - `AlertCandidate.spatialAssessment` (plus convenience getters `centerOverlapFraction`, `apparentArea`, `bottomEdge`, `uncertainty`) added in `fusion/decision/AlertCandidate.kt`.
  - `TrackingDiagnostics` (`fusion/decision/DecisionEngine.kt`) extended with `leftZoneBoundary`, `rightZoneBoundary`, and `spatialAssessments: List<SpatialAssessment>`.
  - `SpatialConfigSnapshot` added to `YoloDebugState` (`ai/YoloFrameAnalyzer.kt`).
- **Diagnostic Surfaces:**
  - `CameraManager.buildDiagnosticReport()` (`camera/CameraManager.kt`) prints configured zone boundaries, spatial stabilization parameters, and per-track `SpatialAssessment` lines.
  - `CameraTestScreen` (`ui/screens/CameraTestScreen.kt`) displays zone boundaries, confirmed/active track counts, and primary track spatial telemetry when `objectDetectionEnabled` is enabled.
  - `DetectionOverlay` (`ui/screens/CameraAssistanceScreen.kt`) draws subtle vertical zone-boundary guides using `PreviewCoordinateMapper.mapPointToView()` in `NAVIGATE` and `CameraTestScreen` (`showZoneGuides = true`; kept `false` for `CURRENCY` and `PEOPLE`).

---

## 10. Modified Files (OD-3B)

- [Detection.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/Detection.kt) — `BoundingBox.area`, `isValid`, `sanitized()`.
- [ImagePreprocessor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt) — Finite/degenerate bounds guard in `LetterboxTransform.mapBoxToNormalized()`.
- [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt) — Non-finite and degenerate box filtering in `decodeYoloOutput()`.
- [ProximityLevel.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityLevel.kt) — `SpatialUncertainty` and `SpatialAssessment`.
- [DecisionConfig.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionConfig.kt) — Zone boundary validation, `classifyDirection()`, direction hysteresis/persistence, area/truncation parameters.
- [ProximityEstimator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityEstimator.kt) — `computeCenterOverlapFraction()`, `resolveDirectionWithHysteresis()`, `isEdgeTruncated()`, `computeEffectiveSizeScore()`, `applyTruncationFloor()`, `assessUncertainty()`.
- [AlertCandidate.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt) — Optional `spatialAssessment` and `AlertMessageFormatter.formatWithUncertainty()`.
- [DecisionEngine.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt) — `DecisionConfig` zone enforcement, sanitized box filtering, per-track direction hysteresis/persistence, `SpatialAssessment` population, and `TrackingDiagnostics.spatialAssessments`.
- [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) — `SpatialConfigSnapshot` in `YoloDebugState` and reset boundary propagation.
- [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) — Spatial config & per-track spatial lines in `buildDiagnosticReport()`.
- [CameraAssistanceScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt) — Zone-boundary guide overlay mapped via `PreviewCoordinateMapper` for `NAVIGATE`.
- [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) — Spatial diagnostic lines & `showZoneGuides = true` when testing object detection.
- `docs/modes/OD_3B_SPATIAL_AWARENESS_REPORT.md` (this report).

---

## 11. Safety Limitations & Remaining Uncertainties

- **Monocular Heuristic Only:** Proximity (`NEAR`/`MEDIUM`/`FAR`) remains a coarse visual angular-size estimate without metric calibration, stereo disparity, or depth sensing; real-world object sizes vary (e.g., child vs. adult, sedan vs. bus).
- **Camera-Relative Direction:** `LEFT`/`CENTER`/`RIGHT` reflect where an object appears inside the rear camera's 2D field of view, not the user's true body heading if the phone is tilted or turned.
- **Unprioritized Relevance Ranking:** `DefaultDecisionEngine` still passes all 80 COCO classes and ranks primarily by `DEFAULT_PRIORITY_ORDER` rather than proximity or center-overlap relevance (explicitly deferred to **OD-3C**).
- **Unverified Physically:** Threshold tuning (`wideBoxAreaThreshold = 0.20f`, `directionHysteresisMargin = 0.03f`, `edgeTruncationMargin = 0.02f`) has not yet been tested on live **POCO F5** frames.

---

## 12. Manual Android Studio Validation Plan (POCO F5)

1. **Compile & Deploy:** Open `VisionEye` in Android Studio (Gradle JDK: Android Studio JBR / Java 21), run **Build → Make Project** (`debug`), and deploy to the **POCO F5**.
2. **Zone Guide Alignment:** Open `NAVIGATE` (and `Camera Test` with `Test object detection: On`); verify the two vertical zone guide lines align visually with `LEFT` / `CENTER` / `RIGHT` transitions when panning an object horizontally across the screen.
3. **Zone Boundary Jitter Resistance:** Hold an object right near the left/right guide lines (`~0.33` or `~0.67`); confirm direction does not rapidly flip between `"on your left"` and `"ahead"` on minor hand tremor.
4. **Center-Zone Overlap & Wide Objects:** Stand beside a wide obstacle (e.g., parked car or dining table) extending from the side into the center zone; inspect `Camera Test` diagnostic metrics / copied diagnostic report to verify non-zero `overlap=%` and `area` values, and verify wide close objects reach `NEAR` (`"close"`).
5. **Edge Truncation & Uncertainty:** Move very close to a large object so top/bottom edges clip the frame; verify `trunc=true`, `uncert=MEDIUM/HIGH`, and `"possible ..."` hedging when confidence is borderline (`< 0.55`).
6. **Cross-Mode Check:** Verify `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, and `SOS` show no zone guides and operate unchanged.

---

## 13. Git Diff Summary (OD-2 + OD-3A + OD-3B Modified Source Files)

```text
 .../main/java/com/bibin/visioneye/ai/Detection.kt  |  43 +-
 .../com/bibin/visioneye/ai/ImagePreprocessor.kt    |  22 +-
 .../java/com/bibin/visioneye/ai/ObjectDetector.kt  |  23 +
 .../com/bibin/visioneye/ai/YoloFrameAnalyzer.kt    | 598 ++++++++++++++++++---
 .../java/com/bibin/visioneye/ai/YoloV8Detector.kt  | 153 +++++-
 .../com/bibin/visioneye/camera/CameraController.kt |  10 +
 .../com/bibin/visioneye/camera/CameraManager.kt    | 331 +++++++++++-
 .../com/bibin/visioneye/camera/FrameAnalyzer.kt    | 181 +++++--
 .../visioneye/fusion/decision/AlertCandidate.kt    |  28 +-
 .../visioneye/fusion/decision/DecisionConfig.kt    |  54 +-
 .../visioneye/fusion/decision/DecisionEngine.kt    | 596 +++++++++++++++++---
 .../fusion/decision/ProximityEstimator.kt          | 148 ++++-
 .../visioneye/fusion/decision/ProximityLevel.kt    |  32 ++
 .../visioneye/speech/SpeechEventArbitrator.kt      |  81 ++-
 .../visioneye/ui/screens/CameraAssistanceScreen.kt | 124 ++++-
 .../bibin/visioneye/ui/screens/CameraTestScreen.kt | 183 +++++--
 .../bibin/visioneye/voice/ScreenVoiceActions.kt    |  45 +-
 17 files changed, 2323 insertions(+), 329 deletions(-)
```
*(Plus newly created `docs/modes/OD_3B_SPATIAL_AWARENESS_REPORT.md`. No builds or automated tests were executed; physical verification on POCO F5 is pending.)*

---

## 14. OD-3B Kotlin Compilation Hotfix (`YoloDebugState`)

### 14.1 Confirmed Root Cause
During `:app:compileDebugKotlin`, `YoloFrameAnalyzer.kt` failed compilation at lines 52 and 55 (`Parameter 'relevantObstacles' is uninitialized here`) because `YoloDebugState`'s primary constructor declared `primaryAlert` and `alertStatus` with default value expressions referencing `relevantObstacles` before `relevantObstacles` was declared later in the same primary constructor parameter list (formerly line 63).

### 14.2 Exact Before and After Code (`ai/YoloFrameAnalyzer.kt`)
**Before:**
```kotlin
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val suppressedAlertCount: Int = 0,
    val primaryAlert: AlertCandidate? = relevantObstacles.firstOrNull() ?: selectedAlerts.firstOrNull(),
    val alertStatus: String = when {
        selectedAlerts.isNotEmpty() -> "ACTIVE"
        relevantObstacles.isNotEmpty() -> "COOLDOWN"
        detections.isNotEmpty() -> "STABILIZING"
        else -> "IDLE"
    },
    val ttsStatus: String = "IDLE",
    val newAlertEvent: AlertCandidate? = null,
    val ttsQueuedCount: Int = 0,
    val ttsActiveMessage: String? = null,
    val relevantObstacles: List<AlertCandidate> = emptyList(),
```

**After:**
```kotlin
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val relevantObstacles: List<AlertCandidate> = emptyList(),
    val suppressedAlertCount: Int = 0,
    val primaryAlert: AlertCandidate? = relevantObstacles.firstOrNull() ?: selectedAlerts.firstOrNull(),
    val alertStatus: String = when {
        selectedAlerts.isNotEmpty() -> "ACTIVE"
        relevantObstacles.isNotEmpty() -> "COOLDOWN"
        detections.isNotEmpty() -> "STABILIZING"
        else -> "IDLE"
    },
    val ttsStatus: String = "IDLE",
    val newAlertEvent: AlertCandidate? = null,
    val ttsQueuedCount: Int = 0,
    val ttsActiveMessage: String? = null,
```

### 14.3 Modified Files & Constructor Compatibility Review
- **Modified Source File:** [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) (`YoloDebugState` primary constructor).
- **Constructor Callers Reviewed:** All 14 `YoloDebugState(...)` call sites across `app/src/main`, `app/src/test`, and `app/src/androidTest` (`YoloFrameAnalyzer.kt`, `DecisionEngineTest.kt`, `NavigationSpeechSynchronizationTest.kt`, `CameraControllerTest.kt`, `CurrencyModeIsolationTest.kt`, `ScreenVoiceActionsTest.kt`, `NavigationWorkflowsUiTest.kt`) use either zero-argument `YoloDebugState()` or named arguments, and `onFrameStalled()` uses `.copy(primaryAlert = null, alertStatus = "IDLE")`. Keeping `primaryAlert` and `alertStatus` as constructor parameters after `relevantObstacles` preserves full compatibility.
- **Static Review of Other OD-3B Data Classes:** Inspected primary constructors and default expressions of `SpatialConfigSnapshot`, `TrackingDiagnostics`, `DecisionResult`, `TrackedObject`, `AlertCandidate`, `Detection`, `BoundingBox`, `SpatialAssessment`, `DecisionConfig`, and `FrameAnalysisDiagnostics`; no other forward parameter references exist.

### 14.4 Remaining Compilation Risks
- No Gradle compilation or unit test execution was performed after this hotfix per project rules; `:app:compileDebugKotlin` must still be verified manually in **Android Studio** on the project owner's machine.

