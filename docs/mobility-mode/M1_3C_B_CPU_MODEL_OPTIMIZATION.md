# VisionEye — M1.3C-B: CPU Model Optimization & GPU Cleanup

> [!WARNING]
> **CLOSED / DEFERRED EXPERIMENT (OD-02 Stabilization — Historical Record Only)**
> This document is retained strictly as a historical record and is **not a current setup guide**. Active 512×512 model-variant code, comparison UI, tests, and export scripts were removed during **OD-02 Stabilization** to restore the validated `7e48733` CPU obstacle baseline.
>
> **Outcome**:
> - The `512×512` candidate model (`yolov8n_512_fp32.tflite`) was **never exported or validated** (Colab/Linux export toolchain incomplete on the Windows host).
> - No candidate inference performance numbers exist.
> - The user explicitly discontinued optimization experiments to prioritize core functionality and stabilize before relative depth estimation (OD-03).

---

## 1. M1.3C-A Historical GPU Outcome & Cleanup

### Actual Measured Device Results (POCO F5 / Xiaomi 23049PCD8I, Android 15 / API 35)
- **Production CPU Baseline (`models/yolov8n.tflite`, `12,841,243` B, `NCHW [1, 3, 640, 640]`, `4` threads, `OPTIMIZED_BULK`)**:
  - Original live throughput: `1.9 FPS` -> Optimized live throughput: `3.5 FPS`
  - Optimized tensor preparation mean: `2.85 ms` (bitwise identical to scalar reference)
  - Live `4T` detector mean: `285.38 ms`
  - Latest controlled CPU interpreter mean: `272.4 ms`; controlled CPU detector mean: `278.3 ms`
  - Functional confirmation: Computer mouse detected at `87%` confidence with spoken warning *"Mouse ahead."*
- **Experimental GPU Outcome**:
  - GPU `CompatibilityList` check returned **`false`**.
  - Controlled GPU measurement **failed** (`1` GPU failure; GPU interpreter/detector latency unavailable; exact failure category not supplied).
  - Production CPU `4`-thread configuration remained preserved.

### Experimental GPU Integration Removed in M1.3C-B
- Removed `org.tensorflow:tensorflow-lite-gpu:2.16.1` and `org.tensorflow:tensorflow-lite-gpu-api:2.16.1` from [libs.versions.toml](file:///c:/Users/benny/College/VisionEye/gradle/libs.versions.toml) and [build.gradle.kts](file:///c:/Users/benny/College/VisionEye/app/build.gradle.kts).
- Removed GPU ProGuard keep rules from [proguard-rules.pro](file:///c:/Users/benny/College/VisionEye/app/proguard-rules.pro).
- Deleted GPU-only source and test files (`InferenceBackend.kt`, `ExperimentalGpuDetectorSession.kt`, `GpuBackendBenchmarkRunner.kt`, `BackendComparisonModels.kt`, `BackendComparisonHelper.kt`, `GpuBackendEvaluationTest.kt`).
- Removed GPU session override hooks, lifecycle controls, and UI cards from [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt), [ObjectDetector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ObjectDetector.kt), [YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), [InferenceBenchmarkCoordinator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/InferenceBenchmarkCoordinator.kt), [CameraController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraController.kt), [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt), and [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt).
- Retained [YoloOutputDecoder.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloOutputDecoder.kt) and generalized it for dynamic prediction counts and coordinate conventions.

---

## 2. Model Variants, Dynamic Preprocessing & Generalized Decoding

- **Production Asset Preserved**: `app/src/main/assets/models/yolov8n.tflite` (`12,841,243` bytes, SHA-256 `85FC2DAC2FB2EB9B79926539D55F9A297CD4E21EDA6C69330599CB01BEE5D8A0`) remains the active production default.
- **Candidate Asset Target**: `app/src/main/assets/models/yolov8n_512_fp32.tflite` (pending export; see Section 5).
- **Variant Configuration ([ObstacleModelVariant.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ObstacleModelVariant.kt))**:
  - `YOLOV8N_640_FP32`: `models/yolov8n.tflite`, `640x640`, `NCHW`, `8400` anchors.
  - `YOLOV8N_512_FP32`: `models/yolov8n_512_fp32.tflite`, `512x512`, auto-accepts verified `NCHW` `[1, 3, 512, 512]` or `NHWC` `[1, 512, 512, 3]` without silently reinterpreting layout, `5376` anchors (`64*64 + 32*32 + 16*16`).
- **Schema Validation ([ModelValidator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ModelValidator.kt))**:
  - Supports `[1, 84, N]` and transposed `[1, N, 84]` raw outputs (`N = 8400`, `5376`, etc.).
  - Rejects embedded NMS (`4` output tensors), wrong feature counts, wrong input resolutions, and quantized non-Float32 tensors.
- **Reusable Buffers & Decoding ([YoloV8Detector.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), [YoloOutputDecoder.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloOutputDecoder.kt))**:
  - `reconfigureModel(newConfig)` safely closes the active interpreter, validates the candidate, resizes `TensorPreparationScratchBuffers` and `cachedOutputArray`, and selects the validated `activeInputLayout` (`NCHW` or `NHWC`).
  - `YoloOutputDecoder` detects normalized `[0, 1]` vs input-pixel `[0, inputSize]` coordinates (`OutputCoordinateConvention.AUTO`), ignores non-finite values, and retains identical `0.40` confidence, `0.45` NMS IoU, `20` max detections, and COCO 80-class ordering.

---

## 3. Checkpoint Provenance & Export Toolchain

- **Existing Production Asset Provenance**:
  - Binary inspection of `app/src/main/assets/models/yolov8n.tflite` shows Ultralytics LiteRT export subgraph nodes (`ultralytics.utils.export.engine._NormalizeCoords/ultralytics.nn.tasks.DetectionModel_model/...`).
  - The original `yolov8n.pt` checkpoint is **not** present in this repository (`MODEL_SETUP.md` notes the original export was performed via Google Colab).
  - Therefore, a newly exported `yolov8n_512_fp32.tflite` from official Ultralytics `yolov8n.pt` (`https://github.com/ultralytics/assets`, `https://docs.ultralytics.com/models/yolov8/`) must be documented as an **official replacement checkpoint** rather than assumed bitwise-identical weights, and exporting a matched `640x640` reference (`--export-matched-640`) isolates resolution effects from exporter/checkpoint differences.
- **Licensing**: Ultralytics `yolov8n.pt` and `ultralytics` export software are licensed under **AGPL-3.0** unless covered by a commercial Ultralytics license.
- **Reproducible Scripts**:
  - [requirements-export.txt](file:///c:/Users/benny/College/VisionEye/tools/models/requirements-export.txt) (pinned: `ultralytics==8.3.50`, `torch==2.5.1`, `onnx==1.16.1`, `onnxslim==0.1.39`, `onnx2tf==1.26.3`, `tensorflow==2.16.1`, `tf-keras==2.16.1`, `numpy==1.26.4`, `pillow==10.4.0`).
  - [export_yolov8n_cpu.py](file:///c:/Users/benny/College/VisionEye/tools/models/export_yolov8n_cpu.py): verifies `detect` task, 80 COCO classes matching `coco_labels.txt`, logs checkpoint SHA-256, exports `yolov8n_512_fp32.tflite` (`imgsz=512, batch=1, half=False, int8=False, nms=False, device="cpu"`) and optional matched `640` reference without touching `yolov8n.tflite`.
  - [validate_tflite_model.py](file:///c:/Users/benny/College/VisionEye/tools/models/validate_tflite_model.py): verifies shapes, dtypes, `NCHW`/`NHWC` layout, `[1, 84, N]`/`[1, N, 84]`, coordinate convention, sigmoid range, op list, SHA-256, file size, and deterministic smoke inference.

---

## 4. Developer 640 vs 512 Evaluation Controls & Lifecycle

Implemented in [ModelComparisonRunner.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/ModelComparisonRunner.kt), [ModelComparisonHelper.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/benchmark/ModelComparisonHelper.kt), and **Camera Test -> Performance benchmarks (developer)**:

1. **Run 640 vs 512 controlled benchmark (`10w / 50m`, `1x` or `2x`)**: Runs on deterministic synthetic fixture with `4` CPU threads and `OPTIMIZED_BULK`, reporting init time, `tensorPrep`, `interpreter`, `detectorTotal` (mean/P50/P95), asset size, scratch memory, and success/fail counts.
2. **Compare 640 vs 512 on 1 camera frame**: Captures 1 in-memory phone camera frame (never saved/uploaded), runs both 640 and 512 on the exact original frame, matches decoded normalized detections by class ID & IoU, flags unmatched 640 detections, additional 512 detections, and missing high-confidence central obstacles (`centerX in [0.33, 0.67]`, `confidence >= 0.50`), and releases the bitmap.
3. **Run 640 vs 512 live comparison (`10s / 60s`)**: Runs on CameraX rear camera (`4` threads, `5.0 FPS` target or selected mode), draining in-flight work (`beginExclusiveDetectorBenchmark()` / `invalidateGeneration()` / `reconfigureModel()` / `endExclusiveDetectorBenchmark()`) across transitions.
4. **Unconditional Restoration**: Always restores `YOLOV8N_640_FP32` (`models/yolov8n.tflite`, `4` threads, original scheduler FPS) and verifies `DetectorState.Ready` in `RESTORING` before publishing `COMPLETED` (or `ERROR` on restoration failure).

---

## 5. Export Blocker & Smallest Required Next Action

- **Export Status**: `app/src/main/assets/models/yolov8n_512_fp32.tflite` was **NOT** generated or validated in this session.
- **Exact Blocker**: No Python interpreter, WSL Linux distribution, or `yolov8n.pt` checkpoint is installed on this Windows 11 host (`MODEL_SETUP.md` also documents that Ultralytics LiteRT/TFLite export requires Linux x86_64 or macOS rather than native Windows 11), and installing Python + PyTorch + TensorFlow + Ultralytics requires multi-GB downloads that require explicit user approval.
- **Smallest Required Next Action**:
  Run the reproducible scripts in **Google Colab (Linux x86_64)** or an **approved isolated Linux/WSL Python venv**:
  ```bash
  python3 -m venv ~/.venvs/visioneye-export
  source ~/.venvs/visioneye-export/bin/activate
  pip install -r tools/models/requirements-export.txt
  python tools/models/export_yolov8n_cpu.py --export-matched-640
  python tools/models/validate_tflite_model.py app/src/main/assets/models/yolov8n_512_fp32.tflite
  ```
  Then place `yolov8n_512_fp32.tflite` into `app/src/main/assets/models/` (keeping `yolov8n.tflite` untouched).

---

## 6. Accuracy Evaluation & Manual POCO F5 Verification

- **Accuracy Evaluation Method**: Compare 640 vs 512 on representative non-personal scenes (people, chairs, tables, bicycles, vehicles, bags, bottles, small/occluded/cluttered/distant objects, varied lighting). Without ground-truth labels, results are labeled as **agreement with the 640 reference** rather than measured accuracy; if annotated data is used, report precision, recall, mAP, and small-object / central-obstacle misses separately.
- **Provisional Acceptance Targets (Pending Measurement)**: `>= 5.0 FPS` live completed throughput, `<= ~200 ms` mean frame processing, `0` inference failures, no material obstacle recall or central-obstacle loss, and clean 640 restoration.
- **Manual Android Studio & POCO F5 Steps**:
  1. Place exported `yolov8n_512_fp32.tflite` in `app/src/main/assets/models/`.
  2. Run `gradlew.bat test assembleDebug` in Android Studio and install on **POCO F5 (`23049PCD8I`)**.
  3. Open **Help (5-tap title) -> Camera Test -> Performance benchmarks (developer)**.
  4. Run **Run 640 vs 512 controlled benchmark**, **Compare 640 vs 512 on 1 camera frame** (across multiple real-world objects/distances), and **Run 640 vs 512 live comparison**, copying each structured report before deciding whether to keep `640` or adopt `512`.
