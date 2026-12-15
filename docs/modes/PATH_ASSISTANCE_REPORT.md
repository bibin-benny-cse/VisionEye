# Walkable Path Assistance Mode (`PATH_ASSISTANCE`) — Implementation Report

## 1. Summary

Implemented a dedicated **Walkable Path Assistance (`PATH_ASSISTANCE`)** mode using the existing VisionEye Kotlin, Jetpack Compose, CameraX, Speech, and TensorFlow Lite architecture, powered by a pretrained **BiSeNetV2 Cityscapes** semantic segmentation model from `PINTO0309/PINTO_model_zoo` (`057_BiSeNetV2`).

All unrelated assistance modes (`NAVIGATE`, `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`) remain preserved. No Gradle build or physical device test was executed by the agent; Android Studio compilation and physical validation on the POCO F5 remain with the project owner.

---

## 2. Model Source, License, and Tensor Configuration

| Attribute | Value |
| :--- | :--- |
| **Source** | [`PINTO0309/PINTO_model_zoo/057_BiSeNetV2`](https://github.com/PINTO0309/PINTO_model_zoo/tree/main/057_BiSeNetV2) (`https://s3.ap-northeast-2.wasabisys.com/pinto-model-zoo/057_BiSeNetV2/resources.tar.gz`) |
| **Original Archive File** | `01_cityscapes/04_float16_quantization/bisenetv2_cityscapes_480x640_float16_quant.tflite` |
| **Installed Asset Path** | `app/src/main/assets/models/bisenetv2_cityscapes.tflite` |
| **File Size** | `4,997,600` bytes (~4.77 MB) |
| **Upstream Implementation** | [`MaybeShewill-CV/bisenetv2-tensorflow`](https://github.com/MaybeShewill-CV/bisenetv2-tensorflow) |
| **License** | MIT License (`MaybeShewill-CV/bisenetv2-tensorflow/blob/master/LICENSE`); trained on Cityscapes (academic / non-commercial dataset terms) |
| **Input Tensor** | `input_tensor`: `[1, 480, 640, 3]` (NHWC), `FLOAT32`, RGB normalized via `(pixel / 255.0 - 0.5) / 0.5` (`[-1.0, 1.0]`) |
| **Output Tensor** | `final_output`: `[480, 640]` (2D class-ID map after graph-internal `RESIZE_BILINEAR` → `SOFTMAX` → `ARG_MAX` → `RESHAPE`), `INT64` |
| **Built-in Operators** | 14 standard TFLite built-in ops (zero custom / Flex ops; FP16 weight storage dequantized internally) |
| **Supported Target Classes** | Cityscapes `trainId 0 = road`, `trainId 1 = sidewalk` (full 19-class list in `app/src/main/assets/models/cityscapes_labels.txt`) |

See [PATH_MODEL_SETUP.md](PATH_MODEL_SETUP.md) for the complete verified FlatBuffer contract.

---

## 3. Architecture & Modified / Added Files

### Added Files
- `app/src/main/assets/models/bisenetv2_cityscapes.tflite`: Verified pretrained BiSeNetV2 Cityscapes segmentation binary (`4,997,600` bytes).
- `app/src/main/assets/models/cityscapes_labels.txt`: 19 canonical Cityscapes semantic class names matching `trainId 0..18`.
- `app/src/main/java/com/bibin/visioneye/path/PathModels.kt`: `PathConfig` (RGB `mean=0.5f, std=0.5f`, `roadClassId=0`, `sidewalkClassId=1`), `PathSurfaceType`, `PathRegionStats`, `PathSegmentationMask`, `PathSegmentationOutput`, `PathDecisionResult`, and `PathAssistanceState`.
- `app/src/main/java/com/bibin/visioneye/path/PathSegmenter.kt`: `BiSeNetV2PathSegmenter` with background TFLite interpreter initialization, rank-2/3/4 output tensor validation (supporting the PINTO `[480, 640]` `INT64` class map output), upright camera rotation followed by single-pass direct bilinear resizing (`Paint.FILTER_BITMAP_FLAG`, zero gray letterbox bars) into reusable `640 x 480` scratch buffers, RGB `(pixel / 127.5 - 1.0)` LUT normalization, and direct output sampling onto the lower half (`roiTopFraction = 0.50f`) across left, center, and right regions plus a compact overlay grid (`96 x 96`).
- `app/src/main/java/com/bibin/visioneye/path/PathDecisionEngine.kt`: Region threshold evaluation (confirmed sidewalk >= `22%`, uncertain `[16%..22%)`, road >= `22%`), consecutive-frame stability (`2` frames), announcement cooldown (`5000 ms`), and conservative speech wording (`"Sidewalk ahead."`, `"Sidewalk on the left."`, `"Sidewalk on the right."`, `"Road ahead."`, `"No sidewalk detected."`) without safety or clear-path claims.
- `app/src/main/java/com/bibin/visioneye/path/PathFrameAnalyzer.kt`: Mode-aware `FrameAnalyzer` running at a modest default cadence (`700 ms`), bounded to `VisionMode.PATH_ASSISTANCE`, using session fencing, reusable `VisionFrame` conversion, and `SpeechController` priority announcements.
- `app/src/main/java/com/bibin/visioneye/ui/components/PathOverlay.kt`: Translucent green (sidewalk) and purple (road) mask overlay mapped with exact camera-preview scaling (`FILL_CENTER` aspect-ratio crop compensation) so rendered overlays match live CameraX preview framing.
- `docs/modes/PATH_MODEL_SETUP.md`: Verified model provenance, tensor schema, normalization, and manual installation guide.
- `app/src/test/java/com/bibin/visioneye/path/PathDecisionAndVoiceTest.kt`: Pure-JVM unit tests for `PathDecisionEngine`, `PathConfig` model contract defaults, and `PATH_ASSISTANCE` voice actions.

### Updated Files
- `app/src/main/java/com/bibin/visioneye/core/mode/VisionMode.kt`: Added `PATH_ASSISTANCE` mode and voice aliases.
- `app/src/main/java/com/bibin/visioneye/camera/CameraController.kt` & `CameraManager.kt`: Added `pathState: StateFlow<PathAssistanceState>` and `PATH_ASSISTANCE` pipeline/speech lifecycle wiring so only the active mode's analyzer runs.
- `app/src/main/java/com/bibin/visioneye/VisionEyeApplication.kt`: Wired `PathSegmenter`, `PathDecisionEngine`, and `PathFrameAnalyzer`, and ensured proper cleanup.
- `app/src/main/java/com/bibin/visioneye/voice/ScreenVoiceActions.kt`: Added main-screen launch aliases (`"Walkable path mode"`, `"Path assistance"`) and `PATH_ASSISTANCE` voice actions (`"Status"`, `"Repeat"`, `"Stop speaking"`, `"Go home"`).
- `app/src/main/java/com/bibin/visioneye/ui/VisionEyeApp.kt`: Routed `VisionMode.PATH_ASSISTANCE` to `CameraAssistanceScreen` with path analyzer lifecycle binding.
- `app/src/main/java/com/bibin/visioneye/ui/screens/MainScreen.kt`: Added accessible "Walkable Path Assistance" launch button preserving existing modes.
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt`: Added `PATH_ASSISTANCE` status banner, live surface description, `PathMaskOverlay`, and recovery/retry wiring while preserving existing NAVIGATE UI.

---

## 4. Safety & Technical Limitations

1. **Semantic Segmentation Only (No Depth or Obstacle Avoidance)**: BiSeNetV2 classifies pixels (`road`, `sidewalk`, etc.) from a single monocular RGB image; it cannot measure metric distance, detect drop-offs/potholes/curbs reliably, or guarantee a physically safe or unobstructed path.
2. **Road Surfaces Are Not Safe**: Recognized `road` pixels trigger `"Road ahead."` as a caution indicator and are never presented as pedestrian-safe surfaces.
3. **Domain Shift**: The model is pretrained on European urban street scenes (Cityscapes); lighting, weather, wet glare, camera tilt, and Indian sidewalk textures/surfaces may affect accuracy and require physical testing on the POCO F5.
4. **No Physical Build/Run Yet**: Android Studio compilation (`:app:compileDebugKotlin` / APK build) and POCO F5 on-device verification have not been executed yet.

---

## 5. Manual Validation Checklist (Android Studio + POCO F5)

1. Open `VisionEye` in Android Studio and verify `app/src/main/assets/models/bisenetv2_cityscapes.tflite` (`4,997,600` bytes) is present.
2. Select the `debug` variant and run **Build -> Make Project** to verify Kotlin compilation and APK asset packaging.
3. Deploy to the POCO F5 over ADB and verify:
   - Tapping **Walkable Path Assistance** (or speaking *"Walkable path mode"* / *"Path assistance"*) activates `PATH_ASSISTANCE` without leaving `NAVIGATE` YOLO inference active.
   - Sidewalk regions render in translucent green and road regions in translucent purple aligned with the camera preview.
   - Speech announcements remain concise (`"Sidewalk ahead."`, `"Sidewalk on the left."`, `"Sidewalk on the right."`, `"Road ahead."`, `"No sidewalk detected."`) without repetition spam or false `"safe"` / `"clear"` claims.
   - Voice commands `"Status"`, `"Repeat"`, `"Stop speaking"`, and `"Go home"` respond accurately and exit cleanly back to the main screen.
