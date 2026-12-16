# VisionEye AI Models

Place the TensorFlow Lite models in this directory before building:

| Mode | Model File | Source / Contract |
| :--- | :--- | :--- |
| `NAVIGATE` | `yolov8n.tflite` | YOLOv8n COCO (`640x640` or `[1, 3, 640, 640]`), labels in `coco_labels.txt` |
| `CURRENCY` | `currency_yolo11n.tflite` | YOLO11n 6-class Indian banknotes (`[1, 3, 640, 640]` -> `[1, 10, 8400]`), labels in `currency_labels.txt` |
| `PATH_ASSISTANCE` (active) | `deeplabv3_ade20k.tflite` | Pretrained DeepLabV3 MobileNetV2 ADE20K (`sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`, `2,419,921` bytes, Apache-2.0): Float32 `[1, 513, 513, 3]` RGB `(pixel / 127.5 - 1.0)` → Float32 `[1, 513, 513, 151]`; embedded labels in `ade20k_labels.txt` (`4 = floor;flooring`, `7 = road;route`, `12 = sidewalk;pavement`) |
| `PATH_ASSISTANCE` (fallback) | `bisenetv2_cityscapes.tflite` | Optional Cityscapes outdoor fallback from `PINTO0309/PINTO_model_zoo` (`057_BiSeNetV2`, `4,997,600` bytes); labels in `cityscapes_labels.txt` |

See [docs/modes/PATH_MODEL_SETUP.md](../../../docs/modes/PATH_MODEL_SETUP.md) for full provenance, license, and tensor details.
