# VisionEye — OD-5A: Performance Instrumentation and Inference Buffer Reuse Report

> **Verification Status Notice**: Per project policy (`AGENTS.md` and OD-5A constraints), **no Gradle commands, compilations, JVM unit tests, instrumentation tests, or POCO F5 benchmarks were executed** during this phase. All findings below are grounded in static source-code inspection and must be compiled and physically verified on the target hardware (POCO F5) using Android Studio.

---

## 1. Executive Summary

OD-5A targeted the two highest-frequency per-frame heap allocations in the **NAVIGATE** obstacle detection pipeline and established monotonic stage-level performance observability:

1. **Output Tensor Reuse (`YoloV8Detector.kt`)**: Eliminated per-frame allocation of the `Array(1) { Array(84) { FloatArray(8400) } }` TFLite output buffer (~2.69 MB/frame excluding object headers) by caching it per interpreter lifecycle under `interpreterLock`, protected by a strict `hasValidOutputData` invalidation guard so failed or interrupted inferences cannot leak stale output.
2. **Letterbox & Scratch Buffer Reuse (`ImagePreprocessor.kt`, `YoloV8Detector.kt`)**: Replaced per-frame `640×640 ARGB_8888` letterbox `Bitmap` (~1.56 MB), `Canvas`, `RectF`, `Matrix`, candidate `ArrayList`, and NMS selection `ArrayList` allocations with interpreter-scoped reusable containers explicitly recycled/cleared in `closeInterpreterLocked()`.
3. **Hardened Direct Input Buffer Reuse (`ImagePreprocessor.kt`, `YoloV8Detector.kt`)**: Verified that `cachedInputBuffer` (`4,915,200`-byte direct `ByteBuffer`) and `cachedPixelArray` (`409,600` `Int`s) were already cached on `YoloV8Detector`, and hardened `ImagePreprocessor.packPixelsToFloatBuffer()` to explicitly `clear()` before writing all planar NCHW floats and `flip()` before returning so stale bytes or leftover buffer position/limit state cannot survive between calls.
4. **Monotonic Stage Timing & Bounded Rolling Telemetry (`PerformanceMetrics.kt`, `DecisionEngine.kt`, `YoloFrameAnalyzer.kt`)**: Instrumented conversion, preprocessing, tensor preparation, TFLite inference, postprocessing/NMS, tracking/spatial assessment, relevance/ranking, total analysis duration, and clock-safe frame age using `System.nanoTime()` and monotonic `SystemClock.uptimeMillis()` / `elapsedRealtimeNanos()` guards (`RollingPerformanceTracker` with a 30-frame circular window and throttled nearest-rank percentiles).
5. **Diagnostics Integration & Production Isolation (`CameraTestScreen.kt`, `CameraManager.kt`)**: Surfaced measured metrics and buffer allocation/reuse counters strictly inside developer diagnostics (`YoloDebugState`, `CameraTestScreen`, and `CameraManager.buildDiagnosticReport()`), leaving spoken assistance and the production `CameraAssistanceScreen` card unaffected.

---

## 2. Audited Allocation Inventory (Per Admitted NAVIGATE Frame)

| Pipeline Stage | Buffer / Object | Before OD-5A | After OD-5A | Lifecycle Ownership |
| :--- | :--- | :--- | :--- | :--- |
| Frame acquisition & decode (`YoloFrameAnalyzer`) | `VisionFrame.toBitmap()` intermediate `Bitmap` | Allocated per admitted frame, recycled in `finally` | **Unchanged** (retained outside OD-5A per constraint against full YUV-to-tensor redesign) | Recycled at end of `YoloFrameAnalyzer.analyze()` |
| Rotation (`ImagePreprocessor.rotateBitmap`) | `Matrix()` + rotated `Bitmap` (if `orientationDegrees != 0`) | Both `Matrix` and rotated `Bitmap` allocated per frame | `Matrix` reused via `cachedRotationMatrix`; rotated `Bitmap` still created when `orientationDegrees != 0` and recycled in `finally` | `YoloV8Detector` owns `cachedRotationMatrix`; rotated `Bitmap` recycled in `detectWithTelemetry()` `finally` |
| Letterboxing (`ImagePreprocessor.letterbox`) | `640×640 ARGB_8888` `Bitmap` (~1.56 MB) + `Canvas` + `RectF` | Allocated & recycled on every frame | **Reused** via `cachedLetterboxBitmap`, `cachedLetterboxCanvas`, `cachedDestRect` | Allocated once per interpreter initialization; recycled in `closeInterpreterLocked()` |
| Tensor packing (`ImagePreprocessor.bitmapToFloatBuffer` / `packPixelsToFloatBuffer`) | `409,600`-int pixel array (~1.64 MB) & `4,915,200`-byte direct `ByteBuffer` (~4.69 MB) | Already cached in `YoloV8Detector`, but `targetBuffer` assumed clean position=0 | Explicitly `clear()`ed before fill and `flip()`ed after fill; lifetime alloc/reuse tracked | Owned by `YoloV8Detector` under `interpreterLock`; nulled in `closeInterpreterLocked()` |
| TFLite output (`YoloV8Detector.detectWithTelemetry`) | `Array(1) { Array(outputDim1) { FloatArray(outputDim2) } }` (~2.69 MB for `[1, 84, 8400]`) | **Allocated fresh on every frame** | **Pre-allocated & reused** via `cachedOutputArray` guarded by `hasValidOutputData` | Owned by `YoloV8Detector` under `interpreterLock`; nulled in `closeInterpreterLocked()` |
| Decoding & NMS (`YoloV8Detector`) | Candidate & NMS `ArrayList`s | Allocated fresh per frame | **Reused** via `cachedCandidates` and `cachedNmsSelected` (`clear()`ed per frame) | Owned by `YoloV8Detector` under `interpreterLock`; cleared on close |
| External publication (`List<Detection>`, `AlertCandidate`, `YoloDebugState`) | Published immutable outputs | Fresh immutable list/data classes | **Intentionally immutable** (safe for asynchronous `StateFlow` & Compose UI) | Downstream UI / `SpeechEventArbitrator` |

---

## 3. Model Tensor Contract Verification

Verified from [`DetectorConfig.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/DetectorConfig.kt) and [`ModelValidator.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ModelValidator.kt):

- **Model asset**: `models/yolov8n.tflite`
- **Labels asset**: `models/coco_labels.txt` (fallback `YoloV8Detector.DEFAULT_COCO_LABELS`)
- **Input tensor**: Single tensor, shape `[1, 3, 640, 640]`, layout `TensorLayout.NCHW`, data type `DataType.FLOAT32` (`4,915,200` bytes), normalized `[0.0f, 1.0f]` RGB planar.
- **Output tensor**: Single `FLOAT32` tensor validated as `[1, 84, 8400]` (channels-first) or `[1, 8400, 84]` (channels-last), i.e., `80` COCO classes + `4` box coordinates (`cx, cy, w, h`).
- **Thresholds & runtime config**: `confidenceThreshold = 0.40f`, `iouThreshold = 0.45f`, `maxDetections = 20`, `numThreads = 4`, CPU-only `Interpreter.Options` (no GPU/NNAPI delegates enabled).

None of these contract parameters were altered.

---

## 4. Output Buffer Reuse Design

In [`YoloV8Detector.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt):

- `cachedOutputArray` (`Array<Array<FloatArray>>?`) is allocated once during `initializeLocked()` using the validated dimensions `[1, outputDim1, outputDim2]`, incrementing `outputBufferAllocations`.
- On each `detectWithTelemetry()` call under `interpreterLock`:
  - The shape of `cachedOutputArray` is verified against `outputDim1` and `outputDim2`; if matching, `outputBufferReuses` is incremented, otherwise it is reallocated and `outputBufferAllocations` increments.
  - `hasValidOutputData` is reset to `false` **before** `currentInterpreter.run(inputBuffer, outputArray)`.
  - Only after both `currentInterpreter.run(...)` and `decodeYoloOutputIntoLocked(...)` complete without exception is `hasValidOutputData` set to `true`.
  - If any exception occurs, `catch` forces `hasValidOutputData = false`, transitions `_state` to `DetectorState.InferenceError`, and returns empty detections with `inferenceSucceeded = false`.
- `cachedOutputArray` never leaves `interpreterLock`; only immutable `List<Detection>` snapshots created during `applyNmsLocked()` are returned.
- `closeInterpreterLocked()` clears `cachedOutputArray = null` and `hasValidOutputData = false`.

---

## 5. Input & Preprocessing Buffer Reuse Design

1. **Planar Float32 Input Buffer & RGB Pixel Scratch (`ImagePreprocessor.kt` + `YoloV8Detector.kt`)**:
   - `YoloV8Detector.initializeLocked()` pre-allocates `cachedInputBuffer` (`ByteBuffer.allocateDirect(4_915_200).order(ByteOrder.nativeOrder())`) and `cachedPixelArray` (`IntArray(409_600)`).
   - `ImagePreprocessor.packPixelsToFloatBuffer()` now calls `targetBuffer.clear()` whenever reusing `targetBuffer` (`capacity >= requiredBytes`), writes every pixel across all 3 channels (in NCHW or NHWC), and calls `buffer.flip()` at completion so `position == 0` and `limit == requiredBytes` on return regardless of prior read offsets.
   - `YoloV8Detector.detectWithTelemetry()` tracks `inputBufferReuses` vs `inputBufferAllocations` via identity check (`inputBuffer === expectedInput`).
2. **Letterbox Bitmap, Canvas, RectF, and Rotation Matrix (`ImagePreprocessor.kt` + `YoloV8Detector.kt`)**:
   - `ImagePreprocessor.letterbox()` accepts optional `reusableBitmap`, `reusableCanvas`, and `reusableDestRect`. When `!reusableBitmap.isRecycled && reusableBitmap.isMutable` and dimensions/config match (`640×640 ARGB_8888`), it draws `Color.rgb(114, 114, 114)` over the entire canvas to overwrite stale pixels before drawing the rescaled frame.
   - `YoloV8Detector` pre-allocates `cachedLetterboxBitmap`, `cachedLetterboxCanvas`, `cachedDestRect`, and `cachedRotationMatrix` once per interpreter initialization (`letterboxBitmapAllocations++`), counts `letterboxBitmapReuses`, and avoids recycling `cachedLetterboxBitmap` in `detectWithTelemetry()` `finally` unless it was an uncached fallback allocation (`!reusedBoxBitmap`).
   - `ImagePreprocessor.rotateBitmap()` accepts optional `reusableMatrix`, calling `reset()` and `postRotate()` under `interpreterLock`.

---

## 6. Other Allocation Reductions & Intentionally Deferred Work

- **Candidate & NMS Scratch Lists**: `YoloV8Detector` reuses `cachedCandidates` (`ArrayList<CandidateBox>`) and `cachedNmsSelected` (`ArrayList<CandidateBox>`) across frames under `interpreterLock`, clearing them per frame instead of allocating new `ArrayList` instances.
- **Intentionally Retained Allocations**:
  - `CameraXVisionFrame.toBitmap()` and rotated `Bitmap` allocation (when `orientationDegrees != 0`) are preserved in OD-5A because direct YUV-to-tensor preprocessing is explicitly deferred to a future phase (`OD-5B`).
  - Published `Detection`, `AlertCandidate`, `TrackingDiagnostics`, and `YoloDebugState` remain freshly constructed immutable snapshots so `StateFlow` collectors and Compose UI overlays remain thread-safe without copy-on-write aliasing.

---

## 7. Interpreter Lifecycle & Concurrency Guarantees

- All interpreter initialization (`initialize()`, `retryInitialize()`, `attemptBoundedRecovery()`), inference (`detectWithTelemetry()`), buffer stats queries (`getBufferStats()`), and teardown (`close()`) serialize on `interpreterLock`.
- Main-thread initialization remains forbidden (`initializeEagerly = false` in `CameraManager`); background initialization is serialized via `YoloFrameAnalyzer.ensureInitializedAsync()`.
- `closeInterpreterLocked()` safely releases TFLite native resources (`interpreter?.close()`), zeroes `cachedInputBuffer`, `cachedPixelArray`, `cachedOutputArray`, `cachedLetterboxCanvas`, recycles and nulls `cachedLetterboxBitmap`, clears scratch lists, and resets `hasValidOutputData`.
- Bounded recovery (`MAX_AUTO_RECOVERY_ATTEMPTS = 2`, `RECOVERY_COOLDOWN_MS = 1500L`) cleanly calls `closeInterpreterLocked()` followed by `initializeLocked()`, reconstructing fresh buffers only when a new `Interpreter` is created.
- Session generation fencing (`activeSessionGeneration`) continues to prevent stale background sessions from publishing detections or audio events after mode exit or camera stop.

---

## 8. Pipeline Stage Timing Instrumentation & Clock Domains

### 8.1 Stage Breakdown

Every admitted frame in [`YoloFrameAnalyzer.analyze()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt), [`YoloV8Detector.detectWithTelemetry()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), and [`DecisionEngine.process()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt) is timed with `System.nanoTime()`:

1. **Admission timestamp**: `SystemClock.uptimeMillis()` (fallback `System.currentTimeMillis()` in JVM unit tests).
2. **Frame conversion duration (`lastFrameConversionMs`)**: Around `frame.toBitmap()`.
3. **Image preprocessing duration (`lastPreprocessingMs`)**: Rotation + letterboxing in `YoloV8Detector`.
4. **Tensor preparation duration (`lastTensorPreparationMs`)**: `getPixels()` + NCHW Float32 packing in `ImagePreprocessor.bitmapToFloatBuffer()`.
5. **TFLite inference duration (`lastInferenceMs`)**: Strictly around `currentInterpreter.run(inputBuffer, outputArray)`.
6. **Decoding & NMS duration (`lastPostprocessingMs`)**: `decodeYoloOutputIntoLocked()` + `applyNmsLocked()`.
7. **Tracking & spatial assessment duration (`lastTrackingAndSpatialMs`)**: Steps 1–3 of `DecisionEngine.process()` (`associationDurationUs / 1_000.0`).
8. **Relevance & candidate ranking duration (`lastRelevanceAndRankingMs`)**: Steps 4–7 of `DecisionEngine.process()` (`relevanceRankingDurationUs / 1_000.0`).
9. **Total analysis duration (`lastTotalAnalysisMs`)**: Monotonic `analysisStartNs` to result publication before `_yoloState.value` assignment.
10. **Frame age at publish (`lastFrameAgeMs`)**: Uses verified `SystemClock.elapsedRealtimeNanos()` minus `frame.timestampNs` only when the delta lies in `[0, 10_000]` ms (tagged `"Sensor+Pipeline"`), adding `totalAnalysisMs`; if the source timestamp uses a different clock domain or is absent (`<= 0`), falls back strictly to monotonic `totalAnalysisMs` (tagged `"PipelineOnly"`), never mixing wall-clock and monotonic clocks.

---

## 9. Bounded Rolling Statistics (`RollingPerformanceTracker`)

Defined in [`PerformanceMetrics.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/PerformanceMetrics.kt):

- **Rolling Window**: Fixed circular `DoubleArray` buffers (`DEFAULT_WINDOW_SIZE = 30`) for total analysis, inference, preprocessing, postprocessing, and valid frame ages. Zero unbounded lists are retained.
- **Percentile Method**: **Nearest-rank percentile** computed over the valid window entries using a fixed `sortScratch` array: `rank = ceil(p * count).coerceIn(1, count)`, reading `sortScratch[rank - 1]` for `p = 0.50` (median) and `p = 0.95` (P95).
- **Throttle Policy**: Aggregates (`avg*`, `medianInferenceMs`, `p95InferenceMs`, `p95FrameAgeMs`) are recomputed for the first 2 samples, whenever `!inferenceSucceeded`, and every `DEFAULT_STATS_REFRESH_FRAMES = 5` successful inferences thereafter to avoid sorting on every frame.
- **Lifetime Counters vs Rolling Window**:
  - Rolling window: `sampleCount`, `avgAnalysisMs`, `avgInferenceMs`, `medianInferenceMs`, `p95InferenceMs`, `avgPreprocessingMs`, `avgPostprocessingMs`, `avgFrameAgeMs`, `p95FrameAgeMs`.
  - Lifetime/session counters: `analyzedFrameCount`, `successfulInferenceCount`, `failedInferenceCount`, `maxObservedAnalysisMs`, `schedulerDroppedFrameCount`, `cameraArrivalFps`, `analyzedFps`, `successfulInferenceFps`, and `DetectorBufferStats`.
- **Reset Semantics**: `YoloFrameAnalyzer.activateSession()` and `reset()` call `performanceTracker.reset()` so prior sessions' timing distributions do not pollute newly started sessions, while interpreter-scoped `DetectorBufferStats` reflect actual buffer allocations/reuses.

---

## 10. Diagnostic UI & Report Integration

- **`YoloDebugState`**: Added `val performanceDiagnostics: PerformanceDiagnosticsSnapshot = PerformanceDiagnosticsSnapshot()` with full default-argument compatibility.
- **`CameraManager.kt`**: Wired `diagnosticsProvider = { frameDispatcher.diagnostics.value }` into `YoloFrameAnalyzer` and extended `buildDiagnosticReport()` with `performance:`, `perfStats:`, and `perfRatesAndBuffers:` lines (or `"Collecting samples..."` before samples accumulate).
- **`CameraTestScreen.kt`**: Extended `DiagnosticMetricsSection` (inside `if (objectDetectionEnabled)`) with compact `Performance (pre/inf/post/tot)`, `Latency (avg/med/p95 inf)`, `Rate & frame age`, and `Buffers (alloc / reuse)` lines.
- **Strict Production Isolation**: `CameraAssistanceScreen.kt`, `SpeechController`, `DefaultSpeechController`, and `SpeechEventArbitrator` were not modified; spoken output and the production NAVIGATE UI do not surface performance metrics.

---

## 11. Unit Tests Added (Not Yet Executed)

Created [`PerformanceMetricsAndBufferTest.kt`](file:///c:/Users/benny/College/VisionEye/app/src/test/java/com/bibin/visioneye/ai/PerformanceMetricsAndBufferTest.kt):

1. `rollingPerformanceTracker_respectsWindowCapacityAndAggregates`: Verifies fixed circular window bounding (capacity 5 over 12 samples), lifetime counters, rolling averages, max tracking, and buffer stats propagation.
2. `rollingPerformanceTracker_nearestRankPercentilesAndThrottling`: Verifies reverse-sorted nearest-rank `P50` and `P95` calculations and throttled aggregate updates (`statsRefreshIntervalFrames = 5`).
3. `rollingPerformanceTracker_failureAndResetSemantics`: Confirms failed inferences increment `failedInferenceCount` without diluting valid inference averages, and `reset()` restores clean initial state.
4. `imagePreprocessor_reusesDirectInputBufferAndOverwritesStaleValues`: Confirms exact `ByteBuffer` identity preservation (`assertSame`), stale offset/sentinel overwrite, `position() == 0`, `limit() == requiredBytes`, and clean second-pass reuse.

---

## 12. Static Regression Check Summary

Searched all Kotlin call sites across `app/src` (`Get-ChildItem -Path "app/src" -Recurse -Filter "*.kt" | Select-String ...`):

- Existing callers of `YoloV8Detector(context)`, `YoloFrameAnalyzer(...)`, `YoloDebugState(...)`, `TrackingDiagnostics(...)`, `ImagePreprocessor.rotateBitmap(...)`, `ImagePreprocessor.letterbox(...)`, and `ImagePreprocessor.packPixelsToFloatBuffer(...)` in `CurrencyDetector.kt`, `ObjectDetectorTest.kt`, `CurrencyPreprocessingTest.kt`, `DecisionEngineTest.kt`, `NavigationSpeechSynchronizationTest.kt`, `ScreenVoiceActionsTest.kt`, `CameraControllerTest.kt`, and `NavigationWorkflowsUiTest.kt` preserve full source compatibility via default parameters.

---

## 13. POCO F5 Repeatable Benchmark Protocol (Pending Manual Run)

Because no emulator or physical run was executed, use this repeatable protocol on the **POCO F5** (`release`/`debug` build note: benchmark in consistent thermal & charging conditions, and record build variant because debug vs release affects Kotlin/ART JIT speed):

1. **Setup**: Connect POCO F5 via ADB; launch VisionEye -> open **Camera Test / Diagnostics** screen with **Object Detection enabled** (rear camera, fixed tripod/mount pointing at a repeatable indoor scene containing 2–4 COCO objects such as a chair, person, bottle, laptop; normal room lighting).
2. **Warmup (10 seconds / ~50 frames)**: Allow model initialization (`DetectorStatusCode.MODEL_READY`) and TFLite CPU thread pool warmup to complete. Discard the first 10 seconds before recording steady-state values.
3. **Steady-State Run (60 seconds)**: Capture a diagnostic snapshot at `t = 60s` using the **Copy / Export Diagnostic Report** action (reading `CameraManager.buildDiagnosticReport()`).
4. **Metrics to Record (from `buildDiagnosticReport()` / `CameraTestScreen`)**:
   - `camFps` (CameraX arrival FPS), `analyzedFps` (scheduler-admitted FPS), `succInfFps`
   - `preproc`, `tensor`, `inf`, `post`, `track`, `rank`, `total` stage durations (ms)
   - `avgInf`, `medInf`, `p95Inf`, `avgTotal`, `maxTotal` (ms)
   - `frameAge` (`avg`, `p95`, and source tag `"Sensor+Pipeline"` vs `"PipelineOnly"`)
   - `drop` (scheduler skipped frames), `fail` (failed inferences)
   - `alloc(in, out, bmp)` and `reuse(in, out, bmp)`
5. **Memory / GC Inspection (Android Studio Profiler)**: Attach Android Studio Memory Profiler for 60 seconds during `YoloFrameAnalyzer` steady state; record Java heap sawtooth frequency, minor GC pause count, and native heap plateau compared to pre-OD-5A commit (`a1d54b7`).

> **Pending Results Table (Populate During Physical Test)**:
> - Average `inf` ms (POCO F5): *Pending physical test*
> - Median / P95 `inf` ms (POCO F5): *Pending physical test*
> - Average `total` ms (POCO F5): *Pending physical test*
> - Observed `succInfFps` vs target `5.0` FPS: *Pending physical test*
> - `alloc` / `reuse` ratio over 60s: *Pending physical test*

---

## 14. Modified & Created Files (`git status --short` / `git diff --stat`)

- **Created**:
  - `app/src/main/java/com/bibin/visioneye/ai/PerformanceMetrics.kt`
  - `app/src/test/java/com/bibin/visioneye/ai/PerformanceMetricsAndBufferTest.kt`
  - `docs/modes/OD_5A_INFERENCE_PERFORMANCE_REPORT.md`
- **Modified**:
  - `app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt` (+48 / -1 lines in `diff --stat` baseline)
  - `app/src/main/java/com/bibin/visioneye/ai/ObjectDetector.kt` (+21 lines)
  - `app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt` (+160 net / +223 -63 lines)
  - `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` (+107 net / +116 -9 lines)
  - `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt` (+6 lines)
  - `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` (+34 net / +35 -1 lines)
  - `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` (+30 lines)

---

## 15. Remaining Optimization Candidates (Deferred to OD-5B)

1. **Direct YUV-420-888 -> Letterboxed Planar NCHW Tensor Conversion**: Eliminates `VisionFrame.toBitmap()`, intermediate `ARGB_8888` bitmap allocation, and rotated intermediate `Bitmap` allocation (remaining per-frame allocations intentionally left out of OD-5A).
2. **Thread/Batch Tuning & Delegate Evaluation (only after CPU baseline)**: Benchmark `numThreads` and XNNPACK/GPU/NNAPI delegates on the POCO F5 (`Snapdragon 7+ Gen 2`) only after collecting CPU baseline telemetry with the OD-5A protocol.

---

## 16. Manual Android Studio Validation Plan

1. Open `VisionEye` in Android Studio using the configured Java 21 JBR (`D:\UserData\AndriodStudio\jbr`).
2. Sync Gradle if prompted, then execute **Build → Make Project** (`debug` variant) and verify zero Kotlin or Java compilation errors across `:app:compileDebugKotlin` and `:app:compileDebugUnitTestKotlin`.
3. Right-click `app/src/test/java/com/bibin/visioneye/ai/PerformanceMetricsAndBufferTest.kt` (and existing tests in `com.bibin.visioneye.ai` / `fusion.decision`) and run the JVM unit tests inside Android Studio.
4. Deploy `debug` build to the physical **POCO F5** over ADB:
   - Open **Camera Test** (`CameraTestScreen`) with object detection active and confirm `Performance (pre/inf/post/tot)`, `Latency (avg/med/p95 inf)`, `Rate & frame age`, and `Buffers (alloc / reuse)` update continuously.
   - Verify `alloc` counts remain `1` (`in=1`, `out=1`, `bmp=1`) while `reuse` counters increment linearly with every frame (`~300` reuses/minute at `5` FPS).
   - Switch out of NAVIGATE (`READ` / `CURRENCY` / `PEOPLE` / Home) and back into NAVIGATE: confirm buffer counts behave deterministically and detection accuracy/spoken alerts remain unaffected.
   - Export/copy the diagnostic report and verify `performance:`, `perfStats:`, and `perfRatesAndBuffers:` sections appear cleanly without affecting normal **NAVIGATE** spoken alerts or `CameraAssistanceScreen`.
