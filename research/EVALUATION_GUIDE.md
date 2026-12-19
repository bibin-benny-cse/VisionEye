# VisionEye Experimental & Hardware Evaluation Guide

This guide defines the exact protocol required to collect **real empirical accuracy, latency, and memory benchmarks** on VisionEye's target smartphone (**POCO F5**, Qualcomm Snapdragon 7+ Gen 2) without modifying application behavior or fabricating results.

---

## 1. Prerequisites & Environment

1. **Physical Target Hardware**: Xiaomi **POCO F5** connected via USB debugging (`adb devices`), with optional Bluetooth earbuds paired to validate real-world audio output latency.
2. **Android Studio Build Variant**: Compile the `debug` (or `release`) build via Android Studio (**Build → Make Project** / **Run 'app'**) using Java 21 (`D:\UserData\AndriodStudio\jbr`).
3. **Python Environment**: Install dependencies from `research/requirements.txt`:
   ```bash
   pip install -r research/requirements.txt
   ```

---

## 2. Collecting On-Device POCO F5 Latency & RAM via ADB

### 2.1 Protocol Rules (Mandatory for IEEE Reporting)
- **Thermal / Warmup Policy**: Discard the first **10 frames** after activating each mode to exclude cold JIT compilation and initial buffer allocation.
- **Sample Count**: Record at least **100 consecutive frames** per active mode (`NAVIGATE`, `PATH_ASSISTANCE`, `CURRENCY`, `PEOPLE`), and **15 document captures** for `READ`.
- **Thread Count**: Keep production defaults (`4` CPU threads for YOLOv8n, YOLO11n, and DeepLabV3 ADE20K; GPU/NNAPI disabled).
- **Test Conditions**: Log ambient lighting (`indoor daylight`, `indoor low-light <50 lux`, `outdoor sunny`) and background app state (airplane mode / clean restart before capture).

### 2.2 Capturing Frame Timing & Memory Snapshots
Start clean `logcat` telemetry before opening a mode on the POCO F5:

```bash
adb logcat -c
adb logcat -v time | grep -E "YoloFrameAnalyzer|PathFrameAnalyzer|CurrencyCoordinator|PeopleCoordinator|ReadCoordinator" > research/data/experimental/poco_f5_logcat.txt
```

Capture native + Dalvik memory usage while `PATH_ASSISTANCE` (`151.59 MiB` DeepLabV3 output tensor) or `NAVIGATE` is steady-state active:

```bash
adb shell dumpsys meminfo com.bibin.visioneye > research/data/experimental/poco_f5_meminfo.txt
```

Analyze logged latency distributions:

```bash
python research/scripts/evaluation/evaluate_latency.py --logcat research/data/experimental/poco_f5_logcat.txt
```
*(Or pass `--csv research/data/experimental/poco_f5_latency.csv` matching the CSV schema below.)*

---

## 3. Dataset Schemas & Execution Commands

### 3.1 Obstacle Detection (`NAVIGATE`) & Currency (`CURRENCY`)
Prepare `research/data/experimental/detection_eval.json`:
```json
{
  "class_names": ["10", "100", "20", "200", "50", "500"],
  "samples": [
    {
      "image_id": "inr_001.jpg",
      "gt_boxes": [{"label": 1, "bbox": [0.15, 0.22, 0.78, 0.65]}],
      "pred_boxes": [{"label": 1, "score": 0.91, "bbox": [0.16, 0.21, 0.77, 0.66]}]
    }
  ]
}
```
If original Ultralytics training logs exist (`results.csv`), place them at `research/data/experimental/currency_training_results.csv`, then run:
```bash
python research/scripts/evaluation/evaluate_detection.py --iou-thresh 0.50 --conf-thresh 0.50
```

### 3.2 Walkable Path Semantic Segmentation (`PATH_ASSISTANCE`)
Prepare `research/data/experimental/segmentation_eval.json` pointing to aligned ground-truth and predicted PNG masks (`4=floor`, `7=road`, `12=sidewalk` for ADE20K):
```bash
python research/scripts/evaluation/evaluate_segmentation.py
```

### 3.3 Registered Face Verification (`PEOPLE`)
Prepare `research/data/experimental/face_verification_pairs.csv` with header `pair_id,is_same,cosine_similarity`, then run:
```bash
python research/scripts/evaluation/evaluate_face_verification.py --prod-threshold 0.70
```

### 3.4 Document & Signboard OCR (`READ`)
Prepare `research/data/experimental/ocr_eval.csv` with header `sample_id,condition,ground_truth,predicted_text`, then run:
```bash
python research/scripts/evaluation/evaluate_ocr.py
```
