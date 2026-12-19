# VisionEye Experimental Evaluation & Artifact Audit Status

**Date Generated**: 2026-12-19 | **Repository Baseline**: `main` (`8ff1b83`)

---

## 1. Repository Audit Findings

An exhaustive search of both the working tree and entire Git commit history confirmed:
- **Training Logs (`results.csv`, `args.yaml`, `data.yaml`, Ultralytics `results.png`, PR/F1/P/R curves)**: **0 files found**.
- **Dataset Splits & Evaluation Confusion Matrices**: **0 files found** (a previous dossier referenced an out-of-repo path under `ml/currency/` that was never committed to Git).
- **Physical Device Benchmarks (POCO F5 ADB timing / `dumpsys meminfo`)**: **0 logs recorded in repository**.
- **Verified TFLite Model Binaries**: All **5** `.tflite` binaries (`yolov8n.tflite`, `deeplabv3_ade20k.tflite`, `bisenetv2_cityscapes.tflite`, `currency_yolo11n.tflite`, `mobilefacenet.tflite`) were verified directly via `research/scripts/inspect_models.py` and recorded in `research/data/experimental/model_specs_calculated.json`.

---

## 2. Mode-by-Mode Readiness Matrix

| Mode | Model / Engine | Published Reference Available | Calculated Asset Specs | Empirical Dataset / Device Eval | Blocking Gap |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **`NAVIGATE`** | `yolov8n.tflite` | Yes (Ultralytics COCO `val2017`) | Verified | **PENDING EVALUATION** | Annotated obstacle validation frames + POCO F5 ADB logs |
| **`PATH_ASSISTANCE`** | `deeplabv3_ade20k.tflite` + `bisenetv2_cityscapes.tflite` | Yes (TF Zoo ADE20K + Cityscapes papers) | Verified (`151.59 MiB` output!) | **PENDING EVALUATION** | Ground-truth Indian floor/sidewalk masks + POCO F5 memory trace |
| **`CURRENCY`** | `currency_yolo11n.tflite` | Yes (YOLO11n COCO architecture + IEEE IPCRF) | Verified | **PENDING EVALUATION** | INR test set + original `results.csv` training log |
| **`PEOPLE`** | ML Kit Face + `mobilefacenet.tflite` | Yes (`arXiv:1804.07573` Tables 2–3) | Verified (`192-d` output) | **PENDING EVALUATION** | Consent-collected genuine/impostor similarity pairs |
| **`READ`** | `PageDetector` + ML Kit Latin OCR | ML Kit Docs | Maven binary verified | **PENDING EVALUATION** | Printed page / signboard transcript benchmark set |

All evaluation scripts under `research/scripts/evaluation/` are implemented, tested for missing-data resilience, and ready to produce verified `PROJECT MEASUREMENT` figures as soon as real datasets or POCO F5 logs are collected per [`EVALUATION_GUIDE.md`](../EVALUATION_GUIDE.md).
