# VisionEye — OD-3A: Lightweight Object Tracking and Temporal Stability Report

**Date:** 2026-12-15  
**Target Hardware:** POCO F5 (built-in rear camera via CameraX, built-in mic, Bluetooth earbud audio target; external USB webcam/mic deferred).  
**Detection Model:** `yolov8n.tflite` (preserved unmodified; confidence threshold `0.40f`, NMS IoU `0.45f`).  
**Verification Status:** Source-code implementation and static cross-reference inspection complete. **No Gradle builds, automated tests, or physical POCO F5 runs were executed** (manual Android Studio validation required).

---

## 1. Baseline Confirmation & Existing Tracking Implementation

### 1.1 Baseline Inspection (Task 0)
Inspected [OBSTACLE_DETECTION_AUDIT.md](file:///c:/Users/benny/College/VisionEye/docs/modes/OBSTACLE_DETECTION_AUDIT.md), [OD_2_CRITICAL_RELIABILITY_REPORT.md](file:///c:/Users/benny/College/VisionEye/docs/modes/OD_2_CRITICAL_RELIABILITY_REPORT.md), and `git diff --stat`:
- All OD-2 reliability corrections (`DEF-01` through `DEF-06`) were confirmed present across `DecisionEngine.kt`, `SpeechEventArbitrator.kt`, `YoloFrameAnalyzer.kt`, `YoloV8Detector.kt`, `ObjectDetector.kt`, `CameraManager.kt`, `FrameAnalyzer.kt`, `CameraAssistanceScreen.kt`, and `ScreenVoiceActions.kt`.
- As noted in OD-2 Task 0, deferred USB/UVC files (`AndroidUvcPreviewBackend.kt`, `UsbDeviceDiagnostics.kt`, `DirectUvcContract.kt`, `CameraTestScreen.kt`, etc.) remain in the working tree untouched and were not modified.

### 1.2 Existing Association Foundation (Task 1)
Before OD-3A, `DefaultDecisionEngine` (`fusion/decision/DecisionEngine.kt`) already maintained `TrackedObject`s with monotonic `trackId`, same-class greedy centroid distance (`<= 0.25f`), `observationCount`, `positionObservationCount`, EMA `smoothedHeight`, proximity hysteresis, and `1000L` ms `objectDisappearanceTimeoutMs`, along with OD-2's `DisappearedObject` lifecycle wired to `DefaultSpeechEventArbitrator`.

---

## 2. Confirmed Association Defects Before OD-3A

1. **Track-Order Greedy Bias:** `DefaultDecisionEngine.process()` iterated `trackedObjects` in insertion order (`for (track in trackedObjects)`), allowing an earlier track to claim a detection that had better spatial alignment with a later track, causing ID swaps among nearby same-class objects.
2. **Centroid-Only Matching Without IoU or Scale Consistency:** Association checked only Euclidean center distance (`dist <= 0.25f`), ignoring bounding-box overlap (IoU) and area/scale consistency—allowing large-scale mismatches or failing when a large box shifted slightly beyond centroid threshold despite strong overlap.
3. **Raw Box / Confidence Jitter & Unbounded Track List:** Only `smoothedHeight` was filtered; `lastBoundingBox` and `confidence` were unsmoothed, `trackedObjects` had no explicit capacity cap, and there were no explicit lifecycle stages (`TENTATIVE`, `CONFIRMED`, `TEMPORARILY_MISSING`, `EXPIRED`).
4. **Wall-Clock Timestamp Default in `YoloFrameAnalyzer`:** `YoloFrameAnalyzer.analyze()` called `decisionEngine.process(detections)` without passing monotonic `SystemClock.uptimeMillis()`.
5. **Missing `trackId` on `Detection` & Overlay Fallback:** `Detection` (`ai/Detection.kt`) lacked `trackId` and `smoothedBoundingBox`, forcing `DetectionOverlay` (`CameraAssistanceScreen.kt`) to match `selectedAlerts` by `(className, position)` and label duplicate-class objects in the same sector identically.

---

## 3. Implemented Association Strategy

Extended the existing `DefaultDecisionEngine` (`fusion/decision/DecisionEngine.kt`) rather than introducing a second tracker:
- **Cost-Sorted One-to-One Matching:**
  - Filters detections at `config.alertConfidenceThreshold` (`0.40f`, unchanged).
  - Builds candidate pairs `(trackIndex, detectionIndex, cost)` for all same-class pairs (`track.className.equals(det.className, ignoreCase = true)`) against each track's `smoothedBoundingBox`.
  - **Compatibility gate:** `(dist <= config.trackingMaxDisplacement || iou >= config.trackingMinIoU) && scaleRatio >= config.trackingMinScaleRatio`, where `scaleRatio = min(areaTrack, areaDet) / max(areaTrack, areaDet)`.
  - **Combined matching cost:** `cost = normDist * 0.6f + (1f - iou) * 0.4f`, where `normDist = (dist / trackingMaxDisplacement).coerceAtMost(2.0f)`.
  - Sorts candidate pairs globally by `(cost, track.trackId, detectionIndex)` and assigns strictly **one-to-one** (`matchedTrackIndices`, `matchedDetectionIndices`) so no detection can be assigned to multiple tracks and no track can steal a worse match ahead of a better pair.
- **Unmatched Detections:** Assigned new session-scoped `trackId`s (`nextTrackId++`), bounded by `config.maxActiveTracks` (`32`) via `evictTrackIfAtCapacityLocked()` (evicting oldest `TEMPORARILY_MISSING` first, then oldest `TENTATIVE`, then oldest track).

---

## 4. Track Identity & Lifecycle

Added `TrackLifecycleState` (`fusion/decision/DecisionEngine.kt`):
- **`TENTATIVE`:** Newly created track with `observationCount < config.minimumStableObservations` (default `2`). Does not emit alerts yet.
- **`CONFIRMED`:** Matched in the current cycle with `observationCount >= config.minimumStableObservations`. Eligible for `relevantObstacles` and speech arbitration (once `positionObservationCount >= config.minimumStableObservations`).
- **`TEMPORARILY_MISSING`:** Unmatched in the current cycle (including `detections.isEmpty()` frames) while `(timestampMs - track.lastSeenTimestampMs) <= config.objectDisappearanceTimeoutMs` (`1000L` ms). Preserves `trackId`, smoothed geometry, proximity, and spoken state without resetting `observationCount`, **and** emits neither new speech alerts nor historical phantom boxes into `trackedDetections`.
- **`EXPIRED`:** Exceeded `objectDisappearanceTimeoutMs` (`1000L` ms) based on elapsed monotonic time (`SystemClock.uptimeMillis()` passed by `YoloFrameAnalyzer.analyze()`). Purged from `trackedObjects`, counted in `totalExpiredTracks`, and emitted in `DisappearedObject`.

---

## 5. Temporal Stability Configuration

Centralized in `DecisionConfig` (`fusion/decision/DecisionConfig.kt`) with defaults preserving existing unit-test contracts:
- `trackingMaxDisplacement: Float = 0.25f`
- `trackingMinIoU: Float = 0.15f`
- `trackingMinScaleRatio: Float = 0.25f`
- `maxActiveTracks: Int = 32`
- `boxSmoothingAlpha: Float = 0.45f` (EMA on `TrackedObject.smoothedBoundingBox`)
- `confidenceSmoothingAlpha: Float = 0.40f` (EMA on `TrackedObject.smoothedConfidence`)
- `objectDisappearanceTimeoutMs: Long = 1000L`
- Existing `minimumStableObservations = 2`, `proximitySmoothingAlpha = 0.35f`, `proximityHysteresisMargin = 0.04f`, `proximityPersistenceObservations = 2` remain unchanged.

**Raw vs. Smoothed Separation:** `TrackedObject.lastBoundingBox` and `TrackedObject.confidence` (and `Detection.boundingBox` / `Detection.confidence`) always retain the **raw current observation**, while `TrackedObject.smoothedBoundingBox` / `Detection.smoothedBoundingBox` and `TrackedObject.smoothedConfidence` store the EMA-filtered tracking values. Tracking does not estimate physical velocity, collision probability, or metric distance.

---

## 6. Integration with OD-2 Disappearance & Speech Suppression

- `YoloFrameAnalyzer.analyze()` passes monotonic uptime timestamps into `decisionEngine.process(detections, monotonicTimestampMs)`.
- Temporarily missing tracks (`<= 1000L` ms) remain in `trackedObjects` as `TEMPORARILY_MISSING`, so `DisappearedObject` is NOT emitted and `SpeechEventArbitrator.spokenSemanticTimestamps` is NOT cleared during brief 1–2 frame dropouts.
- Only when a track transitions to `EXPIRED` (`> 1000L` ms) does `DecisionEngine` emit `DisappearedObject`, allowing `YoloFrameAnalyzer` to clear that key in `DefaultSpeechEventArbitrator` (provided no other active `relevantObstacles` track still holds that semantic `(className, position, proximity)` key).
- Multiple simultaneously visible objects of the same class receive distinct `trackId`s while retaining semantic `deduplicationKey` cooldown (`2500L` ms) in `DecisionEngine` Step 6 so the user is not flooded by duplicate spoken phrases for identical-zone items.
- Mode switches, camera unbinds, failures, and frame stalls invoke `yoloAnalyzer.reset(reason)` / `clearActiveObstacleState(reason)` -> `decisionEngine.resetTracking(reason)` + `speechEventArbitrator.clear(stopActiveSpeech = true)`.

---

## 7. Overlay Identity Mapping (`Task 6`)

- `Detection` (`ai/Detection.kt`) adds optional `trackId: Int? = null` and `smoothedBoundingBox: BoundingBox? = null`.
- `DecisionResult.trackedDetections` returns the current frame's valid `Detection`s annotated with `trackId` and `smoothedBoundingBox`, stored by `YoloFrameAnalyzer` into `YoloDebugState.detections`.
- In `CameraAssistanceScreen.kt` (`DetectionOverlay`):
  - Renders `det.smoothedBoundingBox ?: det.boundingBox` for jitter-reduced box display while keeping raw `det.confidence` in the label.
  - Matches `selectedAlerts` (`yoloState.relevantObstacles.ifEmpty { yoloState.selectedAlerts }`) by `det.trackId == it.trackId` when `det.trackId != null`, falling back to `(className, position)` only when `trackId` is unavailable.
  - Displays `#<trackId>` in the overlay badge alongside class name, raw confidence, horizontal sector, and proximity tier.

---

## 8. Threading, Efficiency & Diagnostics (`Tasks 7 & 8`)

- **Off-Main-Thread Execution:** All association and EMA updates run inside `DefaultDecisionEngine.process()` on `VisionEye-FrameAnalyzer` (`analysisExecutor`), with $O(T \cdot D \log(T \cdot D))$ complexity bounded by `maxDetections = 20` and `maxActiveTracks = 32`.
- **Zero Extra Image Copies:** No `Bitmap` or tensor copies were added; `FrameScheduler` (`5.0 FPS`) and OD-2 session-generation fencing remain intact.
- **Observed Diagnostics (`TrackingDiagnostics`):** Exposed on `DecisionResult.trackingDiagnostics`, `YoloDebugState.trackingDiagnostics`, `CameraManager.buildDiagnosticReport()`, and concisely in `CameraAssistanceScreen` (`confirmed/active tracked` count):
  - `rawDetectionCount`, `activeTrackCount`, `tentativeTrackCount`, `confirmedTrackCount`, `missingTrackCount`, `expiredTrackCount`, `activeTrackIds`, `maxTrackAgeMs`, `maxLastObservationAgeMs`, `associationDurationMs` / `associationDurationUs`, `lastResetReason`.
  - Zero per-frame Logcat spam added.

---

## 9. Modified Files (OD-3A)

- [Detection.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/Detection.kt) — Added optional `trackId` and `smoothedBoundingBox`.
- [DecisionConfig.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionConfig.kt) — Added `trackingMinIoU`, `trackingMinScaleRatio`, `maxActiveTracks`, `boxSmoothingAlpha`, `confidenceSmoothingAlpha`.
- [DecisionEngine.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt) — Added `TrackLifecycleState`, `TrackingDiagnostics`, global cost-sorted 1-to-1 association, `TEMPORARILY_MISSING` lifecycle, bounded eviction, box/confidence EMA smoothing, `trackedDetections`, and `resetTracking(reason)`.
- [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) — Passes monotonic uptime timestamp, publishes `trackedDetections` & `trackingDiagnostics`, and propagates reset reasons.
- [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) — Passes explicit reset reasons to `yoloAnalyzer.reset(reason)` and appends `TrackingDiagnostics` to `buildDiagnosticReport()`.
- [CameraAssistanceScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt) — Uses `trackId` matching, `smoothedBoundingBox`, `#trackId` badge in `DetectionOverlay`, and concise tracked counts in the HUD detail line.
- `docs/modes/OD_3A_OBJECT_TRACKING_REPORT.md` (this report).

---

## 10. Known Tracking Limitations

- **Occlusion & Crossing Objects:** Because association uses appearance-free box geometry (centroid + IoU + area ratio) without appearance re-identification or motion prediction, two same-class objects (e.g., two people) crossing paths or fully occluding one another for `> 1000 ms` can swap IDs or receive a new `trackId` upon re-emergence.
- **Rapid Phone Movement:** Fast handheld panning can shift static objects across the image by more than `trackingMaxDisplacement` (`0.25f`) with `IoU < 0.15f` in a single 200 ms interval, breaking tracks and triggering new tentative IDs.
- **Class-Label Instability:** Association enforces same-class compatibility (`track.className.equals(det.className, ignoreCase = true)`). If YOLOv8n flickers between two classes on adjacent frames (e.g., `"chair"` vs `"couch"` or `"truck"` vs `"car"`), separate tracks are created.
- **No Motion / Metric Estimation:** Tracking provides identity continuity and box smoothing only; it does not compute physical velocity, time-to-contact, or metric distance.

---

## 11. Manual Android Studio Validation Plan (POCO F5)

1. **Build & Deploy:** Open `VisionEye` in Android Studio (Gradle JDK: Android Studio JBR / Java 21), run **Build → Make Project** (`debug`), and deploy to the **POCO F5** with Bluetooth earbuds paired.
2. **Same-Class Multi-Object Identity:** Place two chairs (or two people) side-by-side in `NAVIGATE` with visual boxes enabled; verify distinct `#trackId` badges (e.g., `#1`, `#2`) and verify each box displays its own matching proximity badge without swapping or clobbering.
3. **Jitter & Short-Gap Tolerance:** Hold the phone steady facing an object and verify smoother box edges without sluggish lag; briefly wave a hand across the lens (<1 second) and verify the existing `#trackId` resumes without re-speaking.
4. **Genuine Disappearance & Reset:** Point camera away for >1.5 seconds, then back; verify `expired` increments, a new `#trackId` is assigned, and speech re-announces once stabilized. Exit to Home or switch to `READ` and back to `NAVIGATE`; verify `trackId` resets to `#1` with appropriate `resetReason` in `buildDiagnosticReport()`.
5. **Cross-Mode Regression Check:** Verify `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, and `SOS` continue operating unchanged.

---

## 12. Git Diff Summary (OD-2 + OD-3A Modified Source Files)

```text
 .../main/java/com/bibin/visioneye/ai/Detection.kt  |   4 +-
 .../java/com/bibin/visioneye/ai/ObjectDetector.kt  |  23 +
 .../com/bibin/visioneye/ai/YoloFrameAnalyzer.kt    | 548 ++++++++++++++++++---
 .../java/com/bibin/visioneye/ai/YoloV8Detector.kt  | 141 +++++-
 .../com/bibin/visioneye/camera/CameraController.kt |  10 +
 .../com/bibin/visioneye/camera/CameraManager.kt    | 315 +++++++++++-
 .../com/bibin/visioneye/camera/FrameAnalyzer.kt    | 181 +++++--
 .../visioneye/fusion/decision/DecisionConfig.kt    |  10 +
 .../visioneye/fusion/decision/DecisionEngine.kt    | 449 ++++++++++++++---
 .../visioneye/speech/SpeechEventArbitrator.kt      |  81 ++-
 .../visioneye/ui/screens/CameraAssistanceScreen.kt |  86 +++-
 .../bibin/visioneye/voice/ScreenVoiceActions.kt    |  45 +-
 12 files changed, 1629 insertions(+), 264 deletions(-)
```
*(Plus newly created `docs/modes/OD_3A_OBJECT_TRACKING_REPORT.md`. No builds or automated tests were executed; physical verification on POCO F5 is pending.)*
