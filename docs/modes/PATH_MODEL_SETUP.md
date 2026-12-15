# Walkable Path Assistance Model Setup (`bisenetv2_cityscapes.tflite`)

## Overview

VisionEye's `PATH_ASSISTANCE` mode uses a **pretrained BiSeNetV2 Cityscapes TensorFlow Lite model** from **PINTO0309 / PINTO_model_zoo** (entry `057_BiSeNetV2`), sourced from `MaybeShewill-CV/bisenetv2-tensorflow`.

The verified model binary is already installed at:

```text
app/src/main/assets/models/bisenetv2_cityscapes.tflite
```

---

## Verified Model Provenance & License

| Field | Value |
| :--- | :--- |
| **Model Zoo Entry** | [`PINTO0309/PINTO_model_zoo/057_BiSeNetV2`](https://github.com/PINTO0309/PINTO_model_zoo/tree/main/057_BiSeNetV2) |
| **Direct Download URL** | `https://s3.ap-northeast-2.wasabisys.com/pinto-model-zoo/057_BiSeNetV2/resources.tar.gz` |
| **Upstream Training Repository** | [`MaybeShewill-CV/bisenetv2-tensorflow`](https://github.com/MaybeShewill-CV/bisenetv2-tensorflow) |
| **Archive Member Used** | `01_cityscapes/04_float16_quantization/bisenetv2_cityscapes_480x640_float16_quant.tflite` |
| **Installed Asset Filename** | `app/src/main/assets/models/bisenetv2_cityscapes.tflite` |
| **File Size** | `4,997,600` bytes (~4.77 MB) |
| **Code License** | MIT License (`MaybeShewill-CV/bisenetv2-tensorflow/blob/master/LICENSE`) |
| **Dataset Weights Notice** | Pretrained on the **Cityscapes** dataset (subject to Cityscapes academic / non-commercial research terms) |

### Why `480x640` Float16-Quantized Variant Was Chosen

- Accepts standard **FLOAT32** RGB inputs on CPU (weights are stored in FP16 and dequantized internally via built-in `DEQUANTIZE`, avoiding INT8 activation quantization accuracy loss).
- `480 x 640` (`H x W`) matches the **4:3** aspect ratio of CameraX frames on the POCO F5 while keeping inference overhead modest compared to `512 x 1024`.
- Uses only 14 standard TensorFlow Lite built-in operators (zero custom ops and zero Flex delegate dependencies).

---

## Verified TFLite Tensor Contract

Inspected directly from the TFLite FlatBuffer schema in `bisenetv2_cityscapes.tflite`:

| Property | Value |
| :--- | :--- |
| **Input Tensor Name** | `input_tensor` |
| **Input Tensor Shape** | `[1, 480, 640, 3]` (NHWC: Height = 480, Width = 640, Channels = 3) |
| **Input Data Type** | `FLOAT32` |
| **Output Tensor Name** | `final_output` |
| **Output Tensor Shape** | `[480, 640]` (2D rank-2 per-pixel class ID map) |
| **Output Data Type** | `INT64` |
| **Internal Graph Tail** | `RESIZE_BILINEAR [1,480,640,19]` → `SOFTMAX` → `ARG_MAX` → `RESHAPE [480,640]` |

---

## Verified RGB Normalization & Class Mapping

### Normalization (`MaybeShewill-CV/bisenetv2-tensorflow`)

Confirmed in `config/cityscapes/cityscapes_bisenetv2.yaml` and `tools/cityscapes/test_bisenetv2_cityscapes.py`:
- **Color order**: `RGB` (`IMAGE_TYPE: 'rgb'`)
- **Mean / Std**: `MEAN_VALUE: [0.5, 0.5, 0.5]`, `STD_VALUE: [0.5, 0.5, 0.5]`
- **Formula**: `(pixel_rgb / 255.0 - 0.5) / 0.5` (maps `[0, 255]` to `[-1.0, 1.0]`)
- `PathConfig` defaults in `app/src/main/java/com/bibin/visioneye/path/PathModels.kt` are configured to `0.5f` for all R/G/B means and stds.

### Cityscapes Class IDs (`trainId`)

Confirmed in `test_bisenetv2_cityscapes.py` (`LABEL_CONTOURS`) and matched in `app/src/main/assets/models/cityscapes_labels.txt`:

- **`0`**: `road`
- **`1`**: `sidewalk`
- `2..18`: `building`, `wall`, `fence`, `pole`, `traffic light`, `traffic sign`, `vegetation`, `terrain`, `sky`, `person`, `rider`, `car`, `truck`, `bus`, `train`, `motorcycle`, `bicycle`

`BiSeNetV2PathSegmenter` reads the `[480, 640]` `INT64` class IDs directly via a rank-2 `OutputKind.CLASS_MAP` branch and classifies `0` as road and `1` as sidewalk.

---

## Re-Downloading / Re-Installing Manually (Optional)

If you ever need to replace the asset manually:

1. Download `https://s3.ap-northeast-2.wasabisys.com/pinto-model-zoo/057_BiSeNetV2/resources.tar.gz`.
2. Extract `01_cityscapes/04_float16_quantization/bisenetv2_cityscapes_480x640_float16_quant.tflite`.
3. Copy and rename it to `app/src/main/assets/models/bisenetv2_cityscapes.tflite`.
4. Rebuild in Android Studio (`Build -> Make Project`) so the asset is bundled in the APK (`noCompress += "tflite"` is already enabled in `app/build.gradle.kts`).
