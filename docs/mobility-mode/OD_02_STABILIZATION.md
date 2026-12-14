# VisionEye — OD-02 Stabilization Closeout

> [!IMPORTANT]
> **Status**: Corrective cleanup applied to restore the validated **M1.3B** CPU obstacle detection baseline (`7e487332442212e572c83c8e1881a36b965ec6e0`). **No Gradle builds, APK assembly, unit tests, instrumentation tests, ADB commands, or device runs were executed by Antigravity.** User manual Android Studio regression verification is pending before OD-03 (AI relative depth estimation) begins.

---

## 1. Git Reference & Cleanup Scope

- **Starting HEAD**: `12133e24c07d9f7c117ca7faa61ad09da7fcd4f4`
- **Restored Reference Baseline**: `7e487332442212e572c83c8e1881a36b965ec6e0` (M1.3B verified POCO F5 tensor optimization baseline)
- **Branch / Remote**: `main` -> `https://github.com/bibin-benny-cse/VisionEye.git`

### Restored Tracked Files (10 files restored verbatim from `7e48733`)
- `app/src/main/java/com/bibin/visioneye/ai/DetectorConfig.kt`
- `app/src/main/java/com/bibin/visioneye/ai/ModelValidator.kt`
- `app/src/main/java/com/bibin/visioneye/ai/ObjectDetector.kt`
- `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt`
- `app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt`
- `app/src/main/java/com/bibin/visioneye/ai/benchmark/InferenceBenchmarkCoordinator.kt`
- `app/src/main/java/com/bibin/visioneye/ai/benchmark/PerformanceModels.kt`
- `app/src/main/java/com/bibin/visioneye/camera/CameraController.kt`
- `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt`
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt`

### Removed Abandoned Experimental Files (9 files removed via `git rm`)
- `app/src/main/java/com/bibin/visioneye/ai/ObstacleModelVariant.kt`
- `app/src/main/java/com/bibin/visioneye/ai/YoloOutputDecoder.kt`
- `app/src/main/java/com/bibin/visioneye/ai/benchmark/ModelComparisonHelper.kt`
- `app/src/main/java/com/bibin/visioneye/ai/benchmark/ModelComparisonModels.kt`
- `app/src/main/java/com/bibin/visioneye/ai/benchmark/ModelComparisonRunner.kt`
- `app/src/test/java/com/bibin/visioneye/ai/benchmark/ModelVariantEvaluationTest.kt`
- `tools/models/export_yolov8n_cpu.py`
- `tools/models/requirements-export.txt`
- `tools/models/validate_tflite_model.py`

### Retained Historical Documents (with Closure Banners)
- [M1_3C_A_GPU_ACCELERATION.md](file:///c:/Users/benny/College/VisionEye/docs/mobility-mode/M1_3C_A_GPU_ACCELERATION.md)
- [M1_3C_B_CPU_MODEL_OPTIMIZATION.md](file:///c:/Users/benny/College/VisionEye/docs/mobility-mode/M1_3C_B_CPU_MODEL_OPTIMIZATION.md)

---

## 2. Preserved Working Baseline & Observed Device Results

- **Model Asset**: `app/src/main/assets/models/yolov8n.tflite` (`12,841,243` bytes, SHA-256 `85FC2DAC2FB2EB9B79926539D55F9A297CD4E21EDA6C69330599CB01BEE5D8A0`, unchanged).
- **Pipeline**: TensorFlow Lite `2.16.1`, `4` CPU threads, `NCHW Float32 [1, 3, 640, 640] -> [1, 84, 8400]`, confidence `0.40`, NMS IoU `0.45`, max detections `20`, `OPTIMIZED_BULK` tensor packing, `5.0 FPS` live scheduler target.
- **Preserved Subsystems**: M1.3B tensor packing & existing controlled/live/sustained benchmarks, M1.3A warning priority/retry/cancellation/lifecycle fixes, M1.2A hazard assessment & tracking, centralized TTS, Home UI, and global camera source switching.
- **Measured POCO F5 Results (M1.3B / M1.3C-A)**:
  - Tensor preparation mean: `2.85 ms` (`P95 = 3.38 ms`, bitwise identical across `1,228,800` elements)
  - Live `4T` throughput: `3.5 FPS` (up from `1.9 FPS`), live `4T` detector mean: `285.38 ms`
  - Controlled CPU `4T` means: `272.4 ms` interpreter, `278.3 ms` detector
  - Functional confirmation: Computer mouse detected at `87%` confidence with spoken warning *"Mouse ahead."*
  - Discontinued GPU experiment: `CompatibilityList` returned `false`, `1` controlled GPU failure (exact cause unknown; GPU latencies unavailable); CPU preserved.
  - Discontinued `512` experiment: Candidate never exported or validated; no candidate performance numbers exist.

---

## 3. Pending Regression Verification (Before OD-03)

> [!NOTE]
> VisionEye is an assistive prototype and not a replacement for a white cane or guide dog. Basic functional detection does not constitute complete mobility safety validation.

Manual steps for the user in Android Studio on **POCO F5 (`23049PCD8I`)**:
1. Run `gradlew.bat test assembleDebug` and verify a clean build and green unit test suite.
2. Install debug APK and confirm normal `NAVIGATE` Obstacle Detection detects objects and speaks alerts cleanly.
3. Verify Camera Test diagnostics and existing M1.3B benchmarks (`A/B tensor`, `controlled thread sweep`, `live phone benchmark`) work without any GPU or 512 UI controls present.
4. Complete pending safety/functional checks (non-empty same-frame verification, directional left/center/right, proximity, repetition suppression, warning cancellation on exit, sustained thermal).
