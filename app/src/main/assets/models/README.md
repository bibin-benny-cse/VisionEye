# VisionEye — On-Device Model Assets Guide

This directory holds the on-device TensorFlow Lite / LiteRT model binaries and class label files used by VisionEye.

For the complete YOLOv8n export, tensor validation script, and troubleshooting guide, see [MODEL_SETUP.md](../../../../MODEL_SETUP.md).

---

## 1. Deployed Models & Labels

| Mode | Model Asset | Labels Asset | Input Contract | Output Contract |
| :--- | :--- | :--- | :--- | :--- |
| **`NAVIGATE`** | `yolov8n.tflite` | `coco_labels.txt` (80 COCO classes) | `[1, 3, 640, 640]` Float32, RGB, NCHW planar, `[0.0, 1.0]` | `[1, 84, 8400]` Float32 raw (`nms=False`) |
| **`CURRENCY`** | `currency_yolo11n.tflite` | `currency_labels.txt` (6 INR classes: `10`, `100`, `20`, `200`, `50`, `500`) | `[1, 3, 640, 640]` Float32, RGB, NCHW planar, `[0.0, 1.0]` | `[1, 10, 8400]` Float32 raw (`nms=False`) |
| **`PEOPLE`** | `mobilefacenet.tflite` | N/A (local embeddings) | `[1, 112, 112, 3]` Float32, RGB, NHWC, `(pixel - 127.5) / 128.0` | `[1, 192]` Float32 L2-normalized embedding |

> [!NOTE]
> `ModelValidator` (for `NAVIGATE`) and `CurrencyModelValidator` (for `CURRENCY`) explicitly reject NHWC (`[1, 640, 640, 3]`) and embedded-NMS (4 output tensor) models with `MODEL_SCHEMA_MISMATCH`.

---

## 2. YOLOv8n Class Labels (`coco_labels.txt`)

- **Source**: Official Ultralytics YOLOv8 COCO dataset configuration (`coco.yaml`)
- **Format**: Newline-delimited text file with 80 class names (0-based index corresponding to output tensor slices `[4 + class_id]`):
  - Index 0: `person`, Index 1: `bicycle`, Index 2: `car`, ..., Index 56: `chair`, ..., Index 79: `toothbrush`
- Common navigation obstacle classes include: `person` (0), `bicycle` (1), `car` (2), `motorcycle` (3), `bus` (5), `truck` (7), `traffic light` (9), `fire hydrant` (10), `stop sign` (11), `bench` (13), `chair` (56), `couch` (57), `potted plant` (58), `dining table` (60).

---

## 3. Exporting & Validating `yolov8n.tflite`

Follow the Google Colab export and tensor-validation workflow in [MODEL_SETUP.md](../../../../MODEL_SETUP.md) (local Windows 11 export often fails due to toolchain/ABI issues), then place the resulting file at:
`app/src/main/assets/models/yolov8n.tflite`
