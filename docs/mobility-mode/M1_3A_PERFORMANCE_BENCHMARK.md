# VisionEye — M1.3A: Object Detection Performance Benchmarking and Warning Reliability

> [!IMPORTANT]
> **Manual Device Benchmarking Pending**: VisionEye's POCO F5 hardware measurements for M1.3A must be collected on-device through **Help (5-tap VisionEye title) → Camera Test → Performance benchmarks (developer)**. No on-device numbers are fabricated in this document.

---

## 1. Purpose

Phase M1.3A establishes:
1. **Repeatable On-Device Object Detection Performance Benchmarks** on the active POCO F5 phone-camera pipeline (`YOLOv8n` + `TFLite 2.16.1`) using monotonic nanosecond timing, bounded percentile collection, controlled thread-count comparison, and sustained thermal telemetry.
2. **Targeted Warning-Reliability Corrections** resolving M1.2A defects in hazard tier precedence, urgent obstacle speech preemption, expired-track queue/utterance cleanup, confirmed delivery vs failure/cancellation state tracking, and stale perception invalidation.

---

## 2. Inspected Model & Runtime Configuration

Verified directly from [yolov8n.tflite](file:///c:/Users/benny/College/VisionEye/app/src/main/assets/models/yolov8n.tflite), [DetectorConfig.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/DetectorConfig.kt), [ModelValidator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ModelValidator.kt), [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), and [libs.versions.toml](file:///c:/Users/benny/College/VisionEye/gradle/libs.versions.toml):

| Parameter | Verified Production Value |
| :--- | :--- |
| Model Asset Path | `models/yolov8n.tflite` (`12,841,243` bytes) |
| Class Labels | `models/coco_labels.txt` (`701` bytes, COCO 80 classes) |
| Runtime | `tensorflow-lite` `2.16.1` CPU Interpreter (`Interpreter.Options().setNumThreads(4)`) |
| Execution Note | TFLite CPU / runtime default (XNNPACK CPU default in TFLite runtime; GPU/NNAPI delegates not enabled) |
| Input Tensor | `NCHW` `[1, 3, 640, 640]` `FLOAT32` (`4,915,200` bytes) |
| Output Tensor | `[1, 84, 8400]` `FLOAT32` (decoder also supports `[1, 8400, 84]`) |
| Production Confidence / NMS IoU / Cap | `0.40f` / `0.45f` / `20` detections |
| Production Scheduler Target | `FrameScheduler(targetFps = 5.0)` (`200 ms` minimum interval) |

> [!NOTE]
> Earlier pre-M1.3A metrics (`1280x720 NV21` Direct UVC webcam: `17.2` camera FPS, `3.1` inference FPS, `12 ms` conversion, `274 ms` detector, `322 ms` age) belong to an earlier external-webcam implementation and are **not** valid as a POCO F5 phone-camera benchmark.

---

## 3. Pipeline Instrumentation Stages & Host Freshness

Implemented in [PerformanceModels.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/PerformanceModels.kt), [ObjectDetector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ObjectDetector.kt), [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), and [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt):

### Measured Stage Latencies (`System.nanoTime()`)
1. `conversion` (`frame.toBitmap()`)
2. `rotationPreprocess` (`ImagePreprocessor.rotateBitmap` + `letterbox`)
3. `tensorPrep` (`ImagePreprocessor.bitmapToFloatBuffer` + output array preparation)
4. `interpreter` (`Interpreter.run(inputBuffer, outputArray)`)
5. `decode` (`decodeYoloOutput`)
6. `nms` (`applyNms`)
7. `detectorTotal` (end-to-end detector stage; initialization excluded)
8. `decisionEngine` (`DefaultDecisionEngine.process`)
9. `speechSubmission` (`SpeechEventArbitrator.submitForGeneration` / controller submit overhead)
10. `totalFrameProcessing` (total analysis worker pass)

### Host-Monotonic Freshness (`SystemClock.elapsedRealtime()`)
- `arrivalToAdmissionMs`: time from host frame callback arrival to analyzer start.
- `analysisStartToCompletionMs`: analyzer execution start to inference completion.
- `arrivalToInferenceCompletionMs`: host frame arrival to inference completion.
- `arrivalToPublicationMs`: host frame arrival to atomic `YoloDebugState` publication.
- `sensorFrameAgeMs` is reported separately (only when verified against `elapsedRealtimeNanos` bounds in `FrameAnalysisDispatcher`) and is never subtracted across incompatible clock bases.

---

## 4. Benchmark Suites & Bounded Statistics

Implemented in [PerformanceStats.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/PerformanceStats.kt), [ControlledBenchmarkFixture.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/ControlledBenchmarkFixture.kt), [DeviceThermalMonitor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/DeviceThermalMonitor.kt), and [InferenceBenchmarkCoordinator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/InferenceBenchmarkCoordinator.kt):

- **Bounded Statistics (`BoundedLatencyRecorder`)**: Keeps exact global `sampleCount`, `min`, `max`, and `mean` alongside a fixed `512`-sample ring buffer for nearest-rank `P50`, `P90`, and `P95` without unbounded memory growth.
- **Controlled Detector Benchmark**:
  - Uses deterministic offline synthetic geometric fixture (`640x480` ARGB_8888, non-personal) — validates deterministic latency & thread scaling stability only, not real-world recall.
  - Compares candidate CPU thread counts (`1, 2, 4, 6, 8` bounded by CPU core count), keeps interpreter initialization separate from steady state, excludes warm-up iterations (`10` default, `50` measured), checks output stability via `OutputConsistencyComparator` (count delta, class multiset overlap, confidence diff, IoU tolerance), and restores production `4` threads on completion, cancel, error, or screen exit.
- **Live Phone-Camera Benchmark**:
  - Uses active CameraX phone stream (`10s` warm-up excluded, `60s` measured default).
  - Supports developer scheduler mode selection (`5.0 FPS` cap vs `Unthrottled`), restores original `targetFps` afterward, and classifies `SCHEDULER_LIMITED` vs `COMPUTE_LIMITED` regimes from actual timings.
- **Sustained Thermal Stability Benchmark**:
  - Compares **Early window (first 60s)** vs **Late window (last 60s)** latency/FPS (`60s` quick or `300s` 5-min standard) alongside public Android telemetry (`PowerManager.currentThermalStatus` on API 29+, `BatteryManager` level/charging status, and `EXTRA_TEMPERATURE` explicitly labeled **Battery temp**, never CPU/SoC temp).

---

## 5. Developer UI Access (`CameraTestScreen`)

Accessible only through developer diagnostics (**Home → 5-tap VisionEye title → Help → Camera Test → Performance benchmarks (developer)**):
- Shows active model metadata, thread count, execution backend note, and live thermal/battery state.
- Lets developer pick candidate CPU threads, scheduler mode (`5.0 FPS` vs `Unthrottled`), sustained duration (`1 min` vs `5 min`), start/cancel benchmarks cleanly, inspect summarized results, and copy a structured text report via **Copy benchmark report**.
- Automatically cancels active benchmarks and restores production settings when leaving `CameraTestScreen`.

---

## 6. M1.2A Warning-Reliability Fixes Summarized

- [DecisionEngine.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt): Step 5 sorts by `hazardLevel.rank` desc **before** `hazardScore`; Step 7 reserves `pendingSpoken*` until `onWarningSpeechDelivered` commits `lastSpoken*`, while `onWarningSpeechFailed` retries failed/rejected speech with backoff (`maxWarningRetries = 2`, `warningRetryBackoffMs = 1200L`) and avoids re-spamming cancelled/interrupted obsolete warnings.
- [SpeechModels.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/speech/SpeechModels.kt) & [SpeechController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/speech/SpeechController.kt): Introduces `SpeechPriority.URGENT_OBSTACLE` (rank `5`) strictly above `HIGH` (`4`) and below `IMMEDIATE_SAFETY` (`SOS`, rank `6`), plus narrow `cancelUtterance(utteranceId)`.
- [SpeechEventArbitrator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/speech/SpeechEventArbitrator.kt): `spokenSemanticKeys` updates only on `onUtteranceCompleted`; `onTracksExpired` purges pending queued items and cancels only expired active utterances without disturbing unrelated alerts or `SOS`.
- [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) & [CameraSessionCoordinator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/CameraSessionCoordinator.kt): `clearObsoleteHazards()` increments `analysisGeneration` cleanly (and syncs `uvcAnalysisRunner`) without erasing `lastValidInferenceElapsedMs` staleness.

---

## 7. POCO F5 Manual On-Device Benchmarking Procedure

Perform all steps safely in a stationary, controlled indoor environment on **Phone Camera (`PHONE_CAMERA`)**:

1. **Controlled Synthetic Benchmark**:
   - Open `Help` → **Camera Test** (do not need active camera preview).
   - Select candidate threads (e.g. `1T`, `2T`, `4T`, `6T`, `8T`) and tap **Run controlled benchmark (10w / 50m)**.
   - Wait for completion; verify status returns to `COMPLETED` and production `4` threads are restored.
   - Tap **Copy benchmark report** and save the full thread-comparison metrics.
2. **Live Phone-Camera Benchmark (`5.0 FPS` Cap & `Unthrottled`)**:
   - Select **Phone Camera (CameraX)** in Camera Test, tap **Start preview**, enable **Test object detection**, and hold the phone steady facing stationary indoor objects (chair, table).
   - Select **Production cap (5.0 FPS)** → tap **Run live phone benchmark (10s / 60s)** → wait `70s` → **Copy benchmark report**.
   - Switch scheduler option to **Unthrottled inference capacity** → tap **Run live phone benchmark (10s / 60s)** → wait `70s` → **Copy benchmark report** → verify scheduler automatically restores `5.0 FPS`.
3. **Sustained Thermal Benchmark (`5 min standard`)**:
   - Keep **Phone Camera (CameraX)** streaming with **Test object detection** on and **Unthrottled** scheduler selected.
   - Select **5 min standard (`300s`)** → tap **Run sustained thermal (`300s`)** → keep phone stationary for ~5m10s → verify early-60s vs late-60s latency/FPS and thermal/battery delta → **Copy benchmark report**.
4. **Thread Decision Record**:
   - Compare POCO F5 `4T` vs `1T/2T/6T/8T` controlled P50/P95, output consistency, live sustained FPS, and thermal delta before deciding whether production `DetectorConfig.numThreads = 4` remains optimal or warrants a future measured update.

### Captured POCO F5 Results
- *Status*: **Pending physical-device execution by user in Android Studio.**

---

## 8. Regression Tests (Pending Manual Gradle Verification)

- [PerformanceBenchmarkTest.kt](file:///c:/Users/benny/College/VisionEye/app/src/test/java/com/bibin/visioneye/ai/benchmark/PerformanceBenchmarkTest.kt)
- [WarningReliabilityTest.kt](file:///c:/Users/benny/College/VisionEye/app/src/test/java/com/bibin/visioneye/fusion/decision/WarningReliabilityTest.kt)
