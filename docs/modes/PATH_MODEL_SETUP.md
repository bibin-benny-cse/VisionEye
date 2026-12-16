# Walkable Path Assistance Model Setup (`deeplabv3_ade20k.tflite`)

## Overview

VisionEye's `PATH_ASSISTANCE` mode uses a single pretrained **DeepLabV3 MobileNetV2 ADE20K** TensorFlow Lite model so the same on-device pipeline recognizes **indoor floors/corridors** (`floor;flooring`), **outdoor sidewalks** (`sidewalk;pavement`), and **roads** (`road;route`) automatically without switching models.

Installed assets:
- Active model: `app/src/main/assets/models/deeplabv3_ade20k.tflite` (`2,419,921` bytes)
- Verified label map (extracted from embedded TFLite metadata): `app/src/main/assets/models/ade20k_labels.txt` (151 entries, `0..150`)
- Preserved outdoor-only Cityscapes fallback: `app/src/main/assets/models/bisenetv2_cityscapes.tflite` (`PathConfig.bisenetv2Fallback()`, never loaded alongside ADE20K)

---

## Verified Model Provenance & License

| Field | Value |
| :--- | :--- |
| **TFHub Model Card** | [`sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`](https://github.com/tensorflow/tfhub.dev/blob/master/assets/docs/sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2.md) |
| **Direct Download URL** | `https://tfhub.dev/sayakpaul/lite-model/deeplabv3-mobilenetv2-ade20k/1/default/2?lite-format=tflite` |
| **Base Checkpoint** | [`deeplabv3_mnv2_ade20k_train_2018_12_03.tar.gz`](https://github.com/tensorflow/models/blob/master/research/deeplab/g3doc/model_zoo.md) |
| **Conversion Reference** | [`sayakpaul/Adventures-in-TensorFlow-Lite/DeepLabV3/DeepLab_TFLite_ADE20k.ipynb`](https://github.com/sayakpaul/Adventures-in-TensorFlow-Lite/blob/master/DeepLabV3/DeepLab_TFLite_ADE20k.ipynb) |
| **Installed Asset Filename** | `app/src/main/assets/models/deeplabv3_ade20k.tflite` |
| **File Size** | `2,419,921` bytes (~2.31 MB, dynamic-range weight quantization + embedded metadata) |
| **License / Redistribution** | **Apache License 2.0** (verified both in TFHub model metadata `license: apache-2.0` and inside the FlatBuffer metadata string) |

---

## Verified TFLite Tensor Contract & Runtime Compatibility

Inspected directly from `deeplabv3_ade20k.tflite`:

| Property | Value |
| :--- | :--- |
| **Input Tensor Name** | `sub_7` |
| **Input Tensor Shape** | `[1, 513, 513, 3]` (NHWC: Height = 513, Width = 513, RGB Channels = 3) |
| **Input Data Type** | `FLOAT32` |
| **Input Normalization** | `(pixel_rgb / 127.5f) - 1.0f` (`[-1.0, 1.0]`, verified from embedded metadata and conversion notebook) |
| **Output Tensor Name** | `ResizeBilinear_2` |
| **Output Tensor Shape** | `[1, 513, 513, 151]` (NHWC per-pixel class logits for `151` ADE20K classes `0..150`) |
| **Output Data Type** | `FLOAT32` (`~151.6 MB` native direct `ByteBuffer`, allocated once per interpreter lifecycle) |
| **Built-in Operators** | 10 standard built-in TFLite ops (`ADD`, `AVERAGE_POOL_2D`, `CONCATENATION`, `CONV_2D`, `DEPTHWISE_CONV_2D`, `DEQUANTIZE`, `MUL`, `RESIZE_BILINEAR`, `BATCH_TO_SPACE_ND`, `SPACE_TO_BATCH_ND`) — zero custom or Flex ops; compatible with `tensorflow-lite:2.16.1` |

---

## Verified 0-Based Label Indexing (`ade20k_labels.txt` Extracted From Binary)

Verified directly from `labels.txt` embedded inside `deeplabv3_ade20k.tflite` (0-based class ID = 1-based line number − 1):

- **`4`**: `floor;flooring` — **Indoor floor** (green mask + `"Floor ahead."` / `"Floor on the left."` / `"Floor on the right."`)
- **`7`**: `road;route` — **Road** (violet mask + `"Road ahead."`, never treated as pedestrian-safe)
- **`12`**: `sidewalk;pavement` — **Outdoor sidewalk** (green mask + `"Sidewalk ahead."` / `"Sidewalk on the left."` / `"Sidewalk on the right."`)
- **Excluded / Non-walkable**: `0 = others`, `1 = wall`, `14 = earth;ground`, `54 = stairs;steps`, `60 = stairway;staircase`, `122 = step;stair`, etc. map to transparent `CLASS_OTHER` (`-1`) because ADE20K MobileNetV2 `val mIoU` (`32.04%`) does not reliably support fine stair-step warnings.
