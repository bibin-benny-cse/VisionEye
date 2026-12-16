# Walkable Path Assistance Mode (`PATH_ASSISTANCE`) — Indoor & Outdoor Report

## 1. Summary

Extended VisionEye's single **Walkable Path Assistance (`PATH_ASSISTANCE`)** mode to support **both indoor floors/corridors and outdoor sidewalks/roads** using one pretrained on-device semantic segmentation model: **DeepLabV3 MobileNetV2 ADE20K** (`deeplabv3_ade20k.tflite`).

No separate indoor mode was created. Only one segmentation model is ever loaded or run at a time, while `PathConfig.bisenetv2Fallback()` preserves the previous Cityscapes configuration cleanly. All unrelated modes (`NAVIGATE`, `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`) remain untouched.

---

## 2. Verified Pretrained Model & Tensor Configuration

| Attribute | Value |
| :--- | :--- |
| **Model Source** | [`sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`](https://github.com/tensorflow/tfhub.dev/blob/master/assets/docs/sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2.md) (`https://tfhub.dev/sayakpaul/lite-model/deeplabv3-mobilenetv2-ade20k/1/default/2?lite-format=tflite`) |
| **Installed Model Asset** | `app/src/main/assets/models/deeplabv3_ade20k.tflite` (`2,419,921` bytes) |
| **Installed Label Asset** | `app/src/main/assets/models/ade20k_labels.txt` (`2,835` bytes, extracted directly from model metadata) |
| **License** | Apache License 2.0 (permitted for redistribution) |
| **Input Tensor** | `sub_7`: `[1, 513, 513, 3]` (NHWC), `FLOAT32`, RGB `(pixel / 127.5f) - 1.0f` (`[-1.0, 1.0]`) |
| **Output Tensor** | `ResizeBilinear_2`: `[1, 513, 513, 151]` (NHWC), `FLOAT32` (151 ADE20K classes `0..150`) |
| **Runtime Ops** | 10 standard built-in TFLite ops (`ADD`, `AVERAGE_POOL_2D`, `CONCATENATION`, `CONV_2D`, `DEPTHWISE_CONV_2D`, `DEQUANTIZE`, `MUL`, `RESIZE_BILINEAR`, `BATCH_TO_SPACE_ND`, `SPACE_TO_BATCH_ND`) |
| **Supported Target Classes** | `4 = floor;flooring` (Indoor floor), `12 = sidewalk;pavement` (Outdoor sidewalk), `7 = road;route` (Road) |
| **Stairs Policy** | Excluded from walkable classification and omitted due to low ADE20K MobileNetV2 stair reliability (`32.04%` overall val mIoU) |

---

## 3. Exact Files Modified & Added

- `app/src/main/assets/models/deeplabv3_ade20k.tflite`: Installed verified Apache-2.0 DeepLabV3 ADE20K TFLite binary (`2,419,921` bytes).
- `app/src/main/assets/models/ade20k_labels.txt`: Installed 151-class label file extracted directly from the model's embedded metadata.
- `app/src/main/assets/models/README.md`: Updated model inventory table.
- `app/src/main/java/com/bibin/visioneye/path/PathModels.kt`: Switched default `PathConfig()` to ADE20K (`floorClassId = 4`, `roadClassId = 7`, `sidewalkClassId = 12`, RGB `[-1.0, 1.0]`), preserved `PathConfig.bisenetv2Fallback()`, added `PathSurfaceType.FLOOR_AHEAD/FLOOR_LEFT/FLOOR_RIGHT/NO_PATH` (`"Path not identified."`), `PathRegionStats.floorRatio`, `PathSegmentationMask.CLASS_FLOOR`, and `PathAssistanceState` floor ratios.
- `app/src/main/java/com/bibin/visioneye/path/PathSegmenter.kt`: Configured defaults for `[1, 513, 513, 3] -> [1, 513, 513, 151]` `NHWC_LOGITS`, preserved single-pass upright rotation + direct bilinear resize + `(pixel / 127.5 - 1.0)` LUT packing, validated `floorClassId` against output channels, and counted floor/sidewalk/road proportions in the lower half (`roiTopFraction = 0.50f`).
- `app/src/main/java/com/bibin/visioneye/path/PathDecisionEngine.kt`: Extended directional regional classification to recognize indoor floors (`"Floor ahead."`, `"Floor on the left."`, `"Floor on the right."`), outdoor sidewalks (`"Sidewalk ahead."`, etc.), roads (`"Road ahead."`), uncertain surfaces (silent), and `"Path not identified."` without merging walls/stairs/terrain or altering conservative thresholds.
- `app/src/main/java/com/bibin/visioneye/path/PathFrameAnalyzer.kt`: Propagated `leftFloorRatio`, `centerFloorRatio`, `rightFloorRatio` to `PathAssistanceState`.
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt`: Rendered both `CLASS_FLOOR` and `CLASS_SIDEWALK` as translucent green (`0x6600E676`), `CLASS_ROAD` as translucent purple (`0x66AA00FF`), and other classes transparent in `PathMaskOverlay`; updated status caption cleanly.
- `app/src/main/java/com/bibin/visioneye/voice/ScreenVoiceActions.kt`: Updated mask/status action descriptions; preserves `Status`, `Repeat`, `Stop speaking`, `Mask on`/`off`, and `Go home`.
- `app/src/test/java/com/bibin/visioneye/path/PathDecisionAndVoiceTest.kt`: Added indoor floor directional tests, `"Path not identified."` test, and ADE20K + BiSeNetV2 fallback config assertions.
- `docs/modes/PATH_MODEL_SETUP.md` & `docs/modes/PATH_ASSISTANCE_REPORT.md`: Updated provenance, schema, and validation documentation.

---

## 4. Remaining Limitations

1. **Output Tensor Native Memory Footprint**: `deeplabv3_ade20k.tflite` outputs `[1, 513, 513, 151]` `FLOAT32` (~`151.6 MB` native direct `ByteBuffer`), allocated once per interpreter session and freed on `close()`. Physical latency and memory pressure on the POCO F5 must still be verified manually.
2. **Pretrained ADE20K Accuracy (`32.04%` val mIoU)**: MobileNetV2 ADE20K covers 150 classes at modest accuracy; polished/glare floors, patterned rugs, steep downward tilt, stairs/drop-offs, and uneven Indian pavements remain reliability boundaries. VisionEye stays strictly an assistive guide complementary to a white cane.
3. **No Automated Build/Test Execution**: Gradle compilation and JVM tests were not executed automatically per repository workflow.
