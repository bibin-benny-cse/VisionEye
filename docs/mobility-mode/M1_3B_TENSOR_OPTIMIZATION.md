# VisionEye — M1.3B: Tensor Preparation and CPU Inference Optimization

> [!IMPORTANT]
> **Post-Optimization Device Measurements Pending**: All post-optimization benchmarks on the POCO F5 (`23049PCD8I`, Android 15 / API 35) must be executed manually by the developer via Android Studio. No post-optimization numbers are fabricated in this document, and no Gradle builds, tests, or ADB runs were executed by Antigravity.

---

## 1. Historical Measured Baseline (M1.3A on POCO F5)

Measured on the physical **POCO F5 / Xiaomi 23049PCD8I** (Android 15, API 35) prior to M1.3B optimizations:

### Controlled Synthetic-Fixture Thread Benchmark (50 measured iterations/config)
| CPU Threads | Mean Detector (ms) | P50 Detector (ms) | P95 Detector (ms) |
| :---: | :---: | :---: | :---: |
| 1 | 422.35 | 422.32 | 424.09 |
| 2 | 325.11 | 269.16 | 423.55 |
| 4 | 379.51 | 426.14 | 429.57 |
| 6 | 373.58 | 421.86 | 425.58 |
| 8 | 422.68 | 422.60 | 424.23 |

- **Observation**: The 2-thread configuration achieved the lowest mean (`325.11 ms`) and median (`269.16 ms`) latency in the controlled run, while P95 slow-tail latency remained ~`422–430 ms` across all thread counts.
- **Fixture Limitation**: All controlled synthetic-fixture outputs contained **zero detections**, so the synthetic consistency check was not meaningful evidence of real-world detection equivalence.

### Live Phone-Camera Benchmark (Production Baseline)
- **Camera**: CameraX rear camera, ID `0` (`640x480`), `STRATEGY_KEEP_ONLY_LATEST`
- **Model Input / Threads / Scheduler**: `640x640` Float32 NCHW / `4` threads / `5.0 FPS` target
- **Window**: `10 s` warm-up excluded, `60.1 s` measured (`116` completed samples, `1.9 FPS`, `0` failed frames, compute-limited regime)
- **Telemetry**: Thermal status `NONE -> NONE`, Battery sensor temperature `38.4 C` (no sustained thermal benchmark performed yet)

| Stage / Metric | Measured M1.3A Mean / Value |
| :--- | :--- |
| Image conversion (`toBitmap`) | `0.98 ms` |
| Rotation & letterbox preprocessing | `5.14 ms` |
| **Tensor preparation (`tensorPrep`)** | **`185.80 ms` (~35.8% of total frame processing)** |
| TFLite interpreter execution | `322.53 ms` |
| Output decode | `3.00 ms` |
| Non-Maximum Suppression (NMS) | `0.15 ms` |
| Total detector (`detectorTotal`) | `516.64 ms` |
| Decision engine | `0.64 ms` |
| Speech submission overhead | `0.12 ms` |
| **Total frame processing** | **`518.51 ms` (P95 `594.91 ms`)** |
| Host arrival-to-publication | `518.55 ms` (P95 `595 ms`) |

---

## 2. Confirmed Source-Code Bottleneck

Inspection of [ImagePreprocessor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt) and [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt) confirmed why `tensorPrep` consumed `185.80 ms`:
1. **Three separate pixel traversals for NCHW**: `packPixelsToFloatBuffer` iterated over all `409,600` (`640x640`) pixels three times (once each for R, G, B).
2. **1,228,800 individual `ByteBuffer.putFloat()` calls**: Each float write invoked a per-element direct-buffer JNI/virtual bounds check and byte-order write (`640 * 640 * 3 = 1,228,800` calls/frame).
3. **Repeated per-pixel Float32 divisions**: Computed `((pixel shr ...) and 0xFF) / 255.0f` 1,228,800 times per frame.
4. **Per-frame output array allocation**: `YoloV8Detector.detectWithTimings` allocated `Array(1) { Array(84) { FloatArray(8400) } }` (`2,822,400` bytes ≈ `2.69 MiB`) on every frame inside the `tensorPrep` timing window.

---

## 3. Reference vs Optimized Tensor-Packing Implementations

Both implementations are available in [ImagePreprocessor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt) via `TensorPackingStrategy`:

### Reference (`TensorPackingStrategy.REFERENCE_SCALAR`)
Retains the original 3-pass NCHW / interleaved NHWC algorithm using per-element `buffer.putFloat(...)` and `((pixel shr ...) and 0xFF) / 255.0f` for deterministic A/B benchmarking and bitwise verification.

### Optimized (`TensorPackingStrategy.OPTIMIZED_BULK`, Production Default)
1. **256-entry exact Float32 LUT**: `NORMALIZATION_LUT = FloatArray(256) { value -> value / 255.0f }`, guaranteeing **bitwise IEEE-754 equality** with the scalar `/ 255.0f` expression for all `0..255` channel values while eliminating runtime divisions.
2. **Single pixel traversal**: Extracts R, G, B once per pixel and writes planar NCHW (`floats[i]`, `floats[pixelCount + i]`, `floats[2 * pixelCount + i]`) or interleaved NHWC into a reusable `FloatArray`.
3. **Bulk `FloatBuffer` transfer**: Reuses a cached native-order `FloatBuffer` view over the reusable direct `ByteBuffer`, executes a single `floatView.put(floats, 0, floatCount)` bulk copy, and normalizes `buffer.position(0)` and `buffer.limit(requiredBytes)`.
4. **Reusable output array**: [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt) and [CurrencyDetector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/currency/CurrencyDetector.kt) reuse their `[1, outputDim1, outputDim2]` output tensor array across frames.

---

## 4. Buffer Ownership and Additional Scratch-Memory Cost

- **Ownership**: Reusable scratch buffers are encapsulated in `TensorPreparationScratchBuffers` and owned **per detector instance** (`YoloV8Detector` and `CurrencyDetector`), guarded by each detector's `inferenceLock` and released in `close()`. There are **no unsynchronized global mutable scratch arrays**.
- **Dimension/Layout Safety**: Input dimensions are validated positive and overflow-checked (`Long` arithmetic before `Int` allocation). Buffers expand automatically if larger dimensions are requested; `position(0)` and `limit(requiredBytes)` prevent stale data when smaller dimensions follow larger ones.
- **Memory Accounting (`640x640` RGB Float32, `[1, 84, 8400]` output)**:
  - `pixelArray` (`IntArray(409_600)`): `1,638,400` bytes (~`1.56 MiB`, already cached in M1.3A)
  - `byteBuffer` (direct Float32 `ByteBuffer`): `4,915,200` bytes (~`4.69 MiB`, already cached in M1.3A)
  - **`floatArray` (`FloatArray(1_228_800)`)**: **`4,915,200` bytes (~`4.69 MiB` new reusable scratch memory)**
  - `cachedOutputArray` (`[1, 84, 8400]` `FloatArray`): `2,822,400` bytes (~`2.69 MiB` retained across frames instead of re-allocated per frame)

---

## 5. Sub-Stage Instrumentation & Correctness Verification

Within `tensorPrepNs` (`YoloV8Detector.detectWithTensorStrategy`), non-overlapping monotonic nanosecond sub-stages are recorded without double-counting:
1. `pixelExtractionNs` (`Bitmap.getPixels`)
2. `rgbNormalizeAndPackNs` (RGB extraction, LUT normalization, and `FloatArray` population — or scalar `putFloat` in reference mode)
3. `bulkBufferTransferNs` (`FloatBuffer.put` + position/limit setup; `0` in reference mode)
4. `outputBufferPrepNs` (ensuring/validating reusable `[1, outputDim1, outputDim2]` output array)

Raw tensor equivalence is checked via `ImagePreprocessor.compareTensorBuffers()` (bitwise `Float.floatToRawIntBits`, `maxAbsDiff`, mismatched element count).

---

## 6. A/B Benchmark & CPU-Thread Comparison Protocols

Implemented in [InferenceBenchmarkCoordinator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/InferenceBenchmarkCoordinator.kt) and exposed in [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt):

### Controlled A/B Tensor Benchmark (`startAbTensorBenchmark`)
- Uses identical model (`yolov8n.tflite`), `640x480` synthetic fixture -> `640x640` letterbox, and production `4` CPU threads.
- Acquires `YoloFrameAnalyzer.beginExclusiveDetectorBenchmark()` so live inference cannot interleave.
- Executes `10` warm-up + `50` measured iterations for `REFERENCE_SCALAR`, then `10` warm-up + `50` measured iterations for `OPTIMIZED_BULK`.
- Reports `tensorPrep` & `detectorTotal` (mean, P50, P95), raw tensor bitwise equivalence, scratch-memory bytes, and detection consistency (explicitly labeling zero-detection synthetic comparisons as insufficient evidence of detection correctness).

### Same-Frame Live Camera A/B Verification (`startSameFrameCameraAbComparison`)
- Captures **one** in-memory `Bitmap` + `rotationDegrees` via `FrameAnalysisDispatcher.requestSingleFrameCapture()` without saving or uploading the frame, runs both `REFERENCE_SCALAR` and `OPTIMIZED_BULK` on that exact frame, compares raw tensors, class IDs, detection counts, confidence differences, and matched IoU, and immediately recycles the frame in `finally`.
- Distinguishes raw tensor equivalence, single-frame detection consistency, and overall real-world model accuracy.

### Live `2T` vs `4T` CPU-Thread Comparison (`startLiveThreadComparisonBenchmark`)
- Production `DetectorConfig.numThreads` remains `4` until sufficient comparative evidence is collected.
- Runs paired alternating legs (`1x` = `[4, 2]`, `2x` = `[4, 2, 2, 4]`) under identical scheduler settings and camera resolution (`640x480`) to reduce ordering and thermal/frequency drift effects.
- Thread reconfiguration (`YoloV8Detector.reconfigureThreadCount`) is serialized under `initLock` -> `inferenceLock`, preventing concurrent reconfiguration and inference, and production `4` threads + original scheduler `targetFps` are unconditionally restored and verified.

---

## 7. Benchmark Lifecycle & Metric Semantic Corrections

- **Lifecycle & Restoration (`BenchmarkLifecycleState.RESTORING`)**: Terminal states (`COMPLETED`, `CANCELLED`, `ERROR`) are no longer published before `finally` cleanup completes. The session stays `isRunning == true` during `RESTORING`, rejects concurrent benchmark starts until cleanup completes, verifies actual `activeThreadCount()`, `DetectorState.Ready`, and `scheduler.targetFps`, and publishes `ERROR` explicitly if restoration fails.
- **Controlled Isolation**: `YoloFrameAnalyzer.beginExclusiveDetectorBenchmark()` / `endExclusiveDetectorBenchmark()` drains any in-flight live inference pass and suppresses new live frame dispatch during controlled/A-B benchmarks.
- **CameraX Backpressure & Counter Semantics**: With `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST`, CameraX drops intermediate frames internally while `analysisExecutor` is busy inside `analyze()`. Consequently:
  - `analyzerDelivered` (`receivedFrames`) counts frames delivered to `FrameAnalysisDispatcher.analyze`, **not** physical sensor frames.
  - `appSkipped` (`droppedFrames`) counts `FrameScheduler` skips only, excluding upstream CameraX overwrites.
  - Physical camera capture FPS is explicitly marked **Unavailable**.
- **Latency Distinctions**: Host arrival-to-publication latency (`arrivalElapsedMs` -> `YoloDebugState`), sensor acquisition age (`sensorFrameAgeMs`), and `speechSubmission` (queue/arbitrator overhead only, excluding TTS audio playback latency) are kept strictly distinct. Rolling-window percentiles (`P50`/`P90`/`P95` over the `512`-sample ring buffer) are labeled with `rollingWindow`.

---

## 8. Provisional Engineering Targets vs Pending Measurements

Provisional M1.3B targets for **4-thread live operation** (not confirmed results):
- Mean `tensorPrep`: `< 30 ms` (projected down from `185.80 ms`)
- Mean total frame processing: `< 370 ms` (projected down from `518.51 ms`)
- Completed inference throughput: `>= 2.7 FPS` (projected up from `1.9 FPS`)
- Zero inference failures, preserved tensor semantics, bounded memory, no detection-output regression

> [!NOTE]
> Even if `tensorPrep` drops below `15–30 ms`, TFLite CPU interpreter execution alone measured `322.53 ms` per live frame in M1.3A. Tensor-preparation optimization alone cannot reach `5.0 FPS` (`200 ms` total budget).

### Post-Optimization Measurement Status
- **Status**: **Pending manual execution on POCO F5 by user.**

---

## 9. Manual POCO F5 Validation Instructions

1. Build and install debug APK in Android Studio (`assembleDebug` / Run on POCO F5 `23049PCD8I`).
2. Open **Help (5-tap VisionEye title) -> Camera Test -> Performance benchmarks (developer)**.
3. **Controlled A/B Benchmark**: Tap **Run A/B tensor benchmark (10w / 50m)** -> verify `COMPLETED`, bitwise raw tensor equality, sub-stage breakdown, and `4` threads restored -> **Copy benchmark report**.
4. **Same-Frame Live A/B Verification**: Start Phone Camera preview pointing at stationary indoor objects (e.g., chair, bottle, person) -> tap **Verify A/B on 1 live camera frame** -> verify non-empty detections match (`classOverlap`, `meanIoU`, `maxConfDiff`, `tensorEquivalence.isBitwiseEqual`) -> **Copy benchmark report**.
5. **Live 4T Baseline & Paired 2T vs 4T Comparison**: Enable **Test object detection** -> run **Run live phone benchmark (4T · 10s / 60s)** (at `5.0 FPS` cap or `Unthrottled`), then run **Run paired 2T vs 4T live comparison (2x · 10s / 30s)** under matching lighting and scene conditions -> verify `4T` and `5.0 FPS` restore cleanly -> **Copy benchmark report**.
6. **Sustained Thermal Run (optional follow-up)**: Run **Run sustained thermal (300s)** once ready to evaluate thermal throttling drift.

---

## 10. Remaining Optimization Opportunities (Out of Scope for M1.3B)

- Evaluating `2` vs `4` CPU threads on live POCO F5 runs after M1.3B data is collected before changing `DetectorConfig.numThreads`.
- Addressing the ~`322.53 ms` TFLite CPU interpreter bottleneck in future milestones (e.g., delegate/quantization/input-resolution evaluation once M1.3B CPU baseline is recorded).
