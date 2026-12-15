# VisionEye AI Models

Place the TensorFlow Lite models in this directory before building:

| Mode | Model File | Source / Contract |
| :--- | :--- | :--- |
| `NAVIGATE` | `yolov8n.tflite` | YOLOv8n COCO (`640x640` or `[1, 3, 640, 640]`), labels in `coco_labels.txt` |
| `PATH_ASSISTANCE` | `bisenetv2_cityscapes.tflite` | Pretrained BiSeNetV2 Cityscapes from `PINTO0309/PINTO_model_zoo` (`057_BiSeNetV2`, `bisenetv2_cityscapes_480x640_float16_quant.tflite`, `4,997,600` bytes): Float32 `[1, 480, 640, 3]` RGB `[-1, 1]` input → Int64 `[480, 640]` output; labels in `cityscapes_labels.txt` (`0 = road`, `1 = sidewalk`) |

See [docs/modes/PATH_MODEL_SETUP.md](../../../docs/modes/PATH_MODEL_SETUP.md) for full provenance, license, and tensor details.
