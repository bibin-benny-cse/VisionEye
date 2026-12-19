# VisionEye Experimental & Measured Data Directory

This folder stores calculated hardware/tensor specifications derived from the repository's installed `.tflite` assets (`model_specs_calculated.json`) alongside schemas for future empirical evaluation runs captured on the target **POCO F5** test device.

## Provenance Status

- `model_specs_calculated.json` — **CALCULATED METRIC** generated directly by `research/scripts/inspect_models.py` from `app/src/main/assets/models/*.tflite` (file size, SHA-256, FlatBuffer schema version, tensor shapes, dtypes, operator node counts, label counts, and theoretical dense I/O buffer footprints).
- All empirical evaluation logs below are currently **PENDING EVALUATION** (no local training logs, confusion matrices, or physical POCO F5 latency recordings exist in the repository).

## Expected Schemas for Future Physical & Dataset Evaluation

The standalone scripts under `research/scripts/evaluation/` consume the following optional schemas when empirical data are supplied:

1. **Detection Evaluation (`detection_eval.json`)**
   - `class_names`: ordered list of classes (`["10", "100", "20", "200", "50", "500"]` for Currency or 80 COCO classes)
   - `samples`: list of `{ "image_id": str, "gt_boxes": [{"label": int, "bbox": [x1, y1, x2, y2]}], "pred_boxes": [{"label": int, "score": float, "bbox": [x1, y1, x2, y2]}] }` (normalized `[0, 1]` coordinates)
   - Optional Ultralytics `results.csv` placed at `currency_training_results.csv` or `yolo_training_results.csv`

2. **Segmentation Evaluation (`segmentation_eval.json`)**
   - `class_names`: list of classes (`["road", "sidewalk"]` or `["floor", "road", "sidewalk"]`)
   - `label_ids`: matching integer IDs (`[4, 7, 12]` for ADE20K or `[0, 1]` for Cityscapes)
   - `pairs`: list of `{ "pred_mask_path": str, "gt_mask_path": str, "image_path": str (optional) }`

3. **Face Verification Evaluation (`face_verification_pairs.csv`)**
   - Columns: `pair_id,is_same,cosine_similarity` (`is_same` in `{0, 1}`, `cosine_similarity` in `[-1.0, 1.0]`)

4. **OCR Evaluation (`ocr_eval.csv`)**
   - Columns: `sample_id,condition,ground_truth,predicted_text`

5. **Device Latency & Memory Log (`poco_f5_latency.csv` or ADB `logcat` dump)**
   - Columns: `mode,run_index,preprocess_ms,inference_ms,postprocess_ms,total_frame_ms,pss_mb` (or raw Android Studio logcat containing `[PERF]` / `inferenceTimeMs` lines parsed by `evaluate_latency.py`)
