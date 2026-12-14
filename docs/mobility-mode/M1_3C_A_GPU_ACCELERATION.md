# VisionEye — M1.3C-A: Experimental GPU Inference Acceleration & Backend Evaluation

> [!WARNING]
> **CLOSED / DISCONTINUED EXPERIMENT (OD-02 Stabilization — Historical Record Only)**
> This document is retained strictly as a historical record and is **not a current setup guide**. Active GPU dependencies, GPU runtime code, tests, and UI controls were removed during **OD-02 Stabilization** to restore the validated `7e48733` CPU obstacle baseline.
>
> **Actual POCO F5 (`23049PCD8I`, Android 15 / API 35) Outcome**:
> - `CompatibilityList` check returned **`false`**.
> - Controlled GPU measurement **failed** (`1` failure; GPU interpreter and detector latencies unavailable; exact failure cause unknown).
> - Production 4-thread CPU execution was restored and preserved cleanly.
> - Normal Obstacle Detection successfully identified a computer mouse at `87%` confidence and spoke *"Mouse ahead."*

---

## 1. M1.3B Verified CPU Baseline (Reference)

Measured on **POCO F5 / Xiaomi 23049PCD8I** (Android 15, API 35) prior to M1.3C-A:

- **Model**: `app/src/main/assets/models/yolov8n.tflite` (`12,841,243` bytes)
- **Input / Output**: `NCHW Float32 [1, 3, 640, 640]` -> `Float32 [1, 84, 8400]`
- **Runtime**: TensorFlow Lite `2.16.1`, `4` CPU threads (`OPTIMIZED_BULK` tensor packing)
- **Thresholds**: confidence `0.40`, NMS IoU `0.45`, max detections `20`
- **Controlled Tensor Preparation**:
  - Reference scalar mean: `152.32 ms`
  - Optimized bulk mean: `2.85 ms` (`P95 = 3.38 ms`)
  - Tensor equivalence (`1,228,800` elements): `isBitwiseEqual = true`, `mismatchedElements = 0`, `maxAbsDiff = 0`
- **Paired Live Phone-Camera Benchmark**:
  - `2T` mean detector: `286.43 ms` (~`3.5 FPS`)
  - `4T` mean detector: `285.38 ms` (~`3.5 FPS`), approximate `4T` interpreter mean: `276.03 ms`
  - Thermal status: `NONE -> NONE`
- **Functional Device Evidence**: Live preview, object labeling, bounding-box alignment, mouse detection at `87%`, spoken *"Mouse ahead."* alert verified. Pending full safety checks: non-empty same-frame detection equivalence, directional verification, relative proximity verification, repetition suppression, warning cancellation on exit, and sustained thermal validation.

### Provisional M1.3C-A Evaluation Targets (Not Verified Results)
- Mean interpreter latency: `< 180 ms`
- Mean total frame processing: `< 200 ms`
- Completed inference throughput: `>= 5.0 FPS` (where thermally sustainable)
- Zero inference failures, no detection-consistency regression, no severe thermal degradation, and verified CPU restoration.

---

## 2. Official Documentation Sources

- LiteRT / TFLite GPU Delegate on Android: <https://developers.google.com/edge/litert/android/gpu>
- TensorFlow Lite GPU Delegate Guide: <https://github.com/tensorflow/tensorflow/blob/master/tensorflow/lite/g3doc/android/delegates/gpu.md>
- `CompatibilityList` API Reference: <https://developers.google.com/edge/api/tflite/java/org/tensorflow/lite/gpu/CompatibilityList>
- LiteRT Migration Guide: <https://developers.google.com/edge/litert/migration>

---

## 3. Dependency Selection & Compatibility Rationale

Verified against Maven Central POMs and AAR contents for TensorFlow Lite **`2.16.1`** (matching existing `libs.versions.toml` `tensorflowLite = "2.16.1"` without mixing TFLite and LiteRT runtimes):

- `org.tensorflow:tensorflow-lite-gpu:2.16.1` (`gpu.aar`, `3,282,313` bytes, Apache-2.0)
  - Provides `CompatibilityList`, `GpuDelegate`, and `libtensorflowlite_gpu_jni.so`.
  - Its POM declares only `org.tensorflow:tensorflow-lite-api:[2.16.1]`.
- `org.tensorflow:tensorflow-lite-gpu-api:2.16.1` (`gpu-api.aar`, `10,025` bytes, Apache-2.0)
  - **Required alongside `tensorflow-lite-gpu`**: supplies `GpuDelegateFactory`, `GpuDelegateFactory.Options` (inherited by `GpuDelegate.Options`, including `setPrecisionLossAllowed`, `setQuantizedModelsAllowed`, `setInferencePreference`, `getForceBackend`), ProGuard `@UsedByReflection` keep rules, and the AAR manifest `<uses-native-library>` declarations for Android 12+.

### Native Libraries, ABIs, Size, Manifest & 16 KB Page Alignment
- **Bundled ABIs in `tensorflow-lite-gpu:2.16.1`**:
  - `arm64-v8a/libtensorflowlite_gpu_jni.so`: `1,962,408` bytes (~`1.87 MiB`)
  - `armeabi-v7a/libtensorflowlite_gpu_jni.so`: `1,268,084` bytes (~`1.21 MiB`)
  - `x86/libtensorflowlite_gpu_jni.so`: `2,267,200` bytes (~`2.16 MiB`)
  - `x86_64/libtensorflowlite_gpu_jni.so`: `2,176,000` bytes (~`2.08 MiB`)
- **Android 12+ OpenCL Namespace Access**: `tensorflow-lite-gpu-api:2.16.1` merges `<uses-native-library android:name="libOpenCL.so" android:required="false" />`, `libOpenCL-car.so`, and `libOpenCL-pixel.so` automatically via Gradle manifest merger.
- **R8 / ProGuard**: `app/proguard-rules.pro` adds explicit `-keep class org.tensorflow.lite.gpu.**` rules alongside `tensorflow-lite-gpu-api`'s `@UsedByReflection` rules (currently `release.optimization.enable = false`).
- **16 KB ELF Page Alignment Caveat**: Direct ELF `PT_LOAD` inspection of `arm64-v8a/libtensorflowlite_jni.so` (`2.16.1`) and `arm64-v8a/libtensorflowlite_gpu_jni.so` (`2.16.1`) shows `p_align = 0x1000` (**4 KB alignment**). Both match the existing `2.16.1` runtime, so M1.3C-A introduces no regression relative to the current APK, but full 16 KB Play Store page-size compliance (`0x4000`) requires a separate future migration to `com.google.ai.edge.litert:litert` / `litert-gpu`.

---

## 4. Backend Representation & GPU Thread-Ownership Design

### Backend State ([InferenceBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/InferenceBackend.kt))
- `InferenceBackend` (`CPU`, `GPU`), `BackendInitializationState` (`UNINITIALIZED`, `INITIALIZING`, `READY`, `UNSUPPORTED`, `FAILED`, `RESTORING`, `CLOSED`), and `GpuFailureCategory`.
- `BackendExecutionStatus` tracks `requestedBackend` and `activeBackend` independently. GPU is never reported active unless `CompatibilityList`, `GpuDelegate` creation, `Interpreter` creation, and `ModelValidator` all succeed.

### Thread-Affinity Architecture ([ExperimentalGpuDetectorSession.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ExperimentalGpuDetectorSession.kt))
In M1.3B, `YoloV8Detector` used `initLock` + `inferenceLock` across `main` (init), `VisionEye-FrameAnalyzer` (live frames), and `VisionEye-BenchmarkRunner` (controlled benchmarks). Mutual exclusion alone does not guarantee OpenGL/OpenCL GPU thread affinity.

To avoid destabilizing the production CPU path:
- `YoloV8Detector` remains untouched as the production CPU reference.
- `ExperimentalGpuDetectorSession` isolates all experimental GPU operations onto **one dedicated single-thread executor** (`"VisionEye-ExperimentalGpu"`):
  - `CompatibilityList` check (`use {}` to release native handle immediately)
  - `GpuDelegate` creation
  - `Interpreter` creation and `ModelValidator.validate`
  - `interpreter.run(...)` and output finite/shape validation
  - Resource closure (`interpreter.close()` strictly before `delegate.close()`)
- Every native operation verifies `Thread.currentThread().id == ownerThreadId`.
- During live/sustained GPU benchmarks, `YoloFrameAnalyzer` (`VisionEye-FrameAnalyzer` background thread) routes frames to the active `ExperimentalInferenceSession` only while attached under `beginExclusiveDetectorBenchmark()` / `endExclusiveDetectorBenchmark()`. The Android UI thread never creates GPU interpreters or blocks on inference.
- **Trade-off**: Synchronous handoff from `VisionEye-FrameAnalyzer` or `VisionEye-BenchmarkRunner` to `VisionEye-ExperimentalGpu` adds minimal thread-dispatch overhead (<0.1 ms) in exchange for zero changes to production CPU scheduling and guaranteed single-thread GPU context ownership.

---

## 5. Model Compatibility & Precision Configuration

- **NCHW `[1, 3, 640, 640]`**: `ModelValidator` remains active; the model file, tensor layout, weights, preprocessing (`ImagePreprocessor` `OPTIMIZED_BULK`), and decoder/NMS (`YoloOutputDecoder`) are preserved unchanged.
- **Partial Delegation Note**: TFLite's Java `GpuDelegate` (`2.16.1`) may fall back unsupported or NCHW-incompatible ops to CPU subgraphs without throwing. `delegateActivationResult` explicitly notes that per-op delegated counts, GPU utilization, and GPU memory usage are **Unavailable** in the TFLite `2.16.1` Java API.
- **Precision Options**: `GpuPrecisionConfig` defaults to strict Float32 for initial correctness evaluation:
  - `setPrecisionLossAllowed(false)`
  - `setQuantizedModelsAllowed(false)`
  - `setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)`
  - `forceBackend = UNSET` (via `CompatibilityList.bestOptionsForThisDevice`, inspecting actual chosen value).

---

## 6. Failure Handling, CPU Fallback & Restoration

- **No Silent Metric Mixing**: If GPU initialization fails, device is unsupported, inference throws, or output tensors have invalid shapes or `NaN`/`Infinity` values, the GPU leg terminates immediately, records the exact `GpuFailureCategory`, excludes failed samples from latency statistics, and never feeds failed outputs as valid empty detections to `DecisionEngine`.
- **Unconditional Restoration**: `InferenceBenchmarkCoordinator.finalizeBenchmarkRun` runs in `RESTORING` (`isRunning == true`) to:
  1. Drain any in-flight live frame pass via `beginExclusiveDetectorBenchmark()`.
  2. Clear `yoloAnalyzer.setExperimentalBackendSession(null)`.
  3. Close the GPU session (`interpreter.close()` then `delegate.close()`) on `"VisionEye-ExperimentalGpu"`.
  4. Restore production `4` CPU threads and original scheduler `targetFps`.
  5. Verify `objectDetector.activeThreadCount() == 4` and `objectDetector.state.value is DetectorState.Ready` before publishing `COMPLETED` (or `ERROR` if restoration fails).

---

## 7. Benchmark Procedures & Consistency Criteria

Implemented via [GpuBackendBenchmarkRunner.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/GpuBackendBenchmarkRunner.kt), [BackendComparisonHelper.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/BackendComparisonHelper.kt), and **Camera Test -> Performance benchmarks (developer)**:

1. **Check GPU Compatibility**: Queries `CompatibilityList` on `"VisionEye-ExperimentalGpu"` without activating GPU.
2. **Controlled CPU vs GPU (`10` warm-up / `50` measured)**: Runs `1x` (`CPU -> GPU`) or `2x` (`CPU -> GPU -> GPU -> CPU`) on the deterministic `640x480` fixture, reporting init time, `tensorPrep`, `interpreter`, `detectorTotal` (mean/P50/P95), success/fail counts, thermal state, battery temp, and scratch bytes.
3. **Same-Frame CPU vs GPU Verification**: Captures **one** in-memory camera frame (never saved/uploaded), compares input tensor buffers, raw output tensor shape/finiteness/error (`maxAbsDiff`, `meanAbsDiff`, `rmse`), and detections using provisional criteria:
   - Same class ID, matched-box IoU `>= 0.90`, absolute confidence diff `<= 0.05`.
   - Reports all matched pairs, unmatched CPU/GPU detections, and missing high-confidence central detections (`centerX in [0.33, 0.67]`, `confidence >= 0.50`).
   - Requires non-empty detections (`0 vs 0` is explicitly marked insufficient evidence).
4. **Live Phone-Camera CPU vs GPU Comparison (`10s` warm-up / `60s` measured)**: Alternates backends on CameraX rear camera with exclusive drain/invalidation across transitions, preserving M1.3B CameraX semantics (`analyzerDelivered` != physical camera capture FPS; host `arrivalToPublication` != sensor-to-audio latency).
5. **Sustained GPU Evaluation (`10s` warm-up / `300s` default)**: Compares early vs late window throughput, P95 latency, thermal status, and battery temperature, stopping safely if `PowerManager.THERMAL_STATUS_SEVERE` (`>= 3`) or persistent GPU failures (`>= 3` or session failure) occur.

---

## 8. Manual Android Studio & POCO F5 Verification Steps

1. Open the project in Android Studio and run unit tests + debug build (`test assembleDebug`) — Antigravity did **not** execute any builds or tests.
2. Install debug APK on **POCO F5 (`23049PCD8I`)** and navigate to **Help (5-tap title) -> Camera Test -> Performance benchmarks (developer)**.
3. Tap **Check GPU compatibility** and record `CompatibilityList` output.
4. Tap **Run CPU vs GPU controlled (1x or 2x · 10w / 50m)** and copy the structured report.
5. Start **Phone camera (Back)** preview pointing at stationary indoor objects (e.g., chair, bottle, mouse), tap **Verify CPU vs GPU on 1 camera frame**, and verify non-empty detection consistency (`meetsCriteria`, `rawOutputComparison`, `missingHighConfCentral`). Repeat across multiple objects.
6. Enable **Test object detection**, run **Run live CPU vs GPU comparison (10s / 60s)**, and verify CPU `4T` + `5.0 FPS` restore cleanly.
7. Optionally run **Run sustained GPU benchmark (300s)** and copy the final benchmark report to decide whether GPU warrants adoption or if model quantization (M1.3C-B) is needed.
