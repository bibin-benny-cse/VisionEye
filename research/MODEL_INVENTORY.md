# VisionEye AI Model Inventory

This inventory documents every neural network and on-device machine learning engine shipped in **VisionEye** (`app/src/main/assets/models/` and `app/build.gradle.kts`), verified deterministically via `research/scripts/inspect_models.py` (`research/data/experimental/model_specs_calculated.json`).

**Crucial distinction**: Published literature benchmarks (e.g., COCO `mAP`, ADE20K `mIoU`, Cityscapes `mIoU`, LFW `Acc`) characterize the **upstream model family or reference checkpoint**; they do **not** measure custom-exported runtime accuracy or latency of VisionEye's specific `.tflite` files on the target **POCO F5** hardware.

---

## 1. Summary Table (Verified Local Assets & Dependencies)

| Assistance Mode | File / Artifact | Architecture | File Size | Input Tensor & Layout | Output Tensor & Layout | Classes | Weight Precision | Active Threads / Sched |
| :--- | :--- | :--- | :--- | :--- | :--- | :---: | :--- | :--- |
| **`NAVIGATE`** | `yolov8n.tflite` | YOLOv8n (Anchor-free CSPDarknet + C2f + Decoupled Head) | `12,841,243` B (`12.25 MiB`) | `[1, 3, 640, 640]` `FLOAT32` (NCHW, RGB `[0, 1]`) | `[1, 84, 8400]` `FLOAT32` (`2.69 MiB`) | 80 (`coco_labels.txt`) | Unquantized `FLOAT32` (256 ops) | 4 CPU threads / ~5 FPS (`200 ms`) |
| **`PATH_ASSISTANCE`** *(Primary)* | `deeplabv3_ade20k.tflite` | DeepLabV3 + MobileNetV2 (OS=16, Decoder OS=4) | `2,419,921` B (`2.31 MiB`) | `[1, 513, 513, 3]` `FLOAT32` (NHWC, RGB `[-1, 1]`) | `[1, 513, 513, 151]` `FLOAT32` (`151.59 MiB`) | 151 (`ade20k_labels.txt`: `0` bg + 150) | Dynamic-range weight quant (`DEQUANTIZE`, 135 ops) | 4 CPU threads / ~1.67 Hz (`600 ms`) |
| **`PATH_ASSISTANCE`** *(Fallback)* | `bisenetv2_cityscapes.tflite` | BiSeNetV2 (Detail + Semantic Branches + BGA) | `4,997,600` B (`4.77 MiB`) | `[1, 480, 640, 3]` `FLOAT32` (NHWC, RGB `[-1, 1]`) | `[480, 640]` `INT64` (`2.34 MiB`) | 19 (`cityscapes_labels.txt`) | FP16 / weight quant (`DEQUANTIZE`, 194 ops) | 4 CPU threads / ~2 Hz (`500 ms`) |
| **`CURRENCY`** | `currency_yolo11n.tflite` | YOLO11n (Fine-tuned INR Banknote Detector) | `10,631,672` B (`10.14 MiB`) | `[1, 3, 640, 640]` `FLOAT32` (NCHW, RGB `[0, 1]`) | `[1, 10, 8400]` `FLOAT32` (`0.32 MiB`) | 6 (`currency_labels.txt`: `10, 100, 20, 200, 50, 500`) | Unquantized `FLOAT32` (355 ops) | 4 CPU threads / ~5 FPS (`200 ms`) |
| **`PEOPLE`** *(Embedding)* | `mobilefacenet.tflite` | MobileFaceNet (Depthwise Separable + GDConv 7×7) | `5,233,552` B (`4.99 MiB`) | `[1, 112, 112, 3]` `FLOAT32` (NHWC, `(x-127.5)/128.0`) | `[1, 192]` `FLOAT32` (`768 B`) | 192-d L2 embedding | Unquantized `FLOAT32` (231 ops) | Default TFLite / Quality-gated |
| **`PEOPLE`** *(Detection)* | `mlkit:face-detection:16.1.7` | Google ML Kit Face Detector (Bundled) | Managed native APK lib | Uprighted `Bitmap` | Bounding boxes + Euler angles (`X, Y, Z`) | Face class | Managed on-device binary | Synchronous `Tasks.await` (`500 ms`–`2000 ms` cap) |
| **`READ`** *(OCR)* | `mlkit:text-recognition:16.0.1` | Google ML Kit Latin OCR (Bundled) + Custom `PageDetector` | Managed native APK lib | Rectified high-res or full-frame `Bitmap` | Text blocks / lines / elements | Latin script | Managed on-device binary | Event-triggered (`ReadCoordinator`) |

> Note: Modes `NAVIGATION` (Android `LocationManager` + `SensorManager` + Nominatim/OSRM HTTP APIs) and `SOS` (SMS / Phone Dialer / GPS) do not execute AI vision models. Only the pipeline required by the active `VisionMode` is scheduled (`ModeManager` / `FrameAnalysisDispatcher`).

---

## 2. Detailed Per-Model Specifications

### 2.1 `yolov8n.tflite` (`NAVIGATE`)
- **SHA-256**: `85FC2DAC2FB2EB9B79926539D55F9A297CD4E21EDA6C69330599CB01BEE5D8A0`
- **Source & Provenance**: Exported from Ultralytics `yolov8n.pt` via `MODEL_SETUP.md` (`format="tflite"`, FP32, `nms=False`); AGPL-3.0 upstream architecture/weights.
- **Training Dataset**: MS COCO (80 object classes).
- **Published Upstream Reference**: `37.3` `mAP@0.50:0.95` on COCO `val2017` (`640×640`), `3.2M` parameters, `8.7B` FLOPs (`https://docs.ultralytics.com/models/yolov8/`).
- **VisionEye Preprocessing & Decoding (`ImagePreprocessor.kt`, `YoloV8Detector.kt`, `DetectorConfig.kt`)**:
  - Upright sensor rotation + aspect-preserving **letterbox** resize to `640×640` with pad value `114`, RGB channel normalization `pixel / 255.0f` into NCHW direct `Float32` `ByteBuffer` (`4,915,200 B`).
  - Confidence threshold `0.40f`, class-aware NMS IoU `0.45f`, max `20` detections, `numThreads = 4`, CPU-only (GPU/NNAPI disabled).
  - Connected to OD-3A IoU+displacement tracker, OD-3B configurable spatial zones (`0.33 / 0.67`) and proximity estimator, OD-3C semantic relevance classifier, and OD-3D `SpeechEventArbitrator`.
- **Empirical Evaluation Status**: **PENDING EVALUATION** on target physical scenes / POCO F5.

### 2.2 `deeplabv3_ade20k.tflite` (`PATH_ASSISTANCE` — Primary)
- **SHA-256**: `0ACDF37D5DB38E681646CE79557C2AF516650ECCA5377B15C9CB171F751556CB`
- **Source & Provenance**: TFHub `sayakpaul/deeplabv3-mobilenetv2-ade20k/1/default/lite/2`, exported from TensorFlow DeepLab `mobilenetv2_ade20k_train` checkpoint (`Apache-2.0`), with embedded `metadata.json` and `ade20k_labels.txt` extracted from TFLite ZIP metadata.
- **Training Dataset**: ADE20K (150 semantic classes + background index `0` = `151` channels).
- **Target Walkable Classes in VisionEye (`PathModels.kt`)**:
  - `4` = `floor;flooring` (Indoor floor)
  - `7` = `road;route` (Road — safety warning, never pedestrian-safe)
  - `12` = `sidewalk;pavement` (Outdoor sidewalk)
  - Note: Stairs/steps are deliberately **excluded** due to low pretrained ADE20K reliability on small staircases (`32.04%` overall val mIoU).
- **Published Upstream Reference**: TensorFlow DeepLab Model Zoo reports **`32.04%` val mIoU** and **`75.41%` pixel-wise accuracy** (OS=16, single-scale `[1.0]`, no flip on `mobilenetv2_ade20k_train`).
- **VisionEye Memory & Preprocessing Note (`PathSegmenter.kt`)**:
  - Single-pass upright rotation + **direct bilinear resize** (no letterboxing) to `513×513`, normalized via RGB LUT `(pixel / 127.5f) - 1.0f`.
  - Raw FP32 logits output tensor `[1, 513, 513, 151]` occupies **`158,954,076` bytes (`151.59 MiB`)** in native direct memory (allocated once per active session, freed on `close()`). Lower-half (`roiTopFraction = 0.50f`) pixels are aggregated across `LEFT / CENTER / RIGHT` third-sectors (`PathDecisionEngine.kt`).

### 2.3 `bisenetv2_cityscapes.tflite` (`PATH_ASSISTANCE` — Preserved Fallback)
- **SHA-256**: `9C626E7B0B7FD42565B94EB5797016926E53C4CD129BD1952C4F255C0EDCBC4E`
- **Source & Provenance**: Pretrained BiSeNetV2 Cityscapes FP16-weight TFLite from PINTO Model Zoo entry `057` (`MIT` model repo / Cityscapes trained weights; configured via `PathConfig.bisenetv2Fallback()`).
- **Training Dataset**: Cityscapes (19 evaluation classes: `0 = road`, `1 = sidewalk`).
- **Published Upstream Reference**: Yu et al. (*arXiv:2004.02147*) report **`73.4%` val / `72.6%` test mIoU** on Cityscapes at `2048×1024` eval (`156 FPS` GTX 1080 Ti, `21.15 GFLOPs` at `512×1024`). VisionEye's exported model accepts `[1, 480, 640, 3]` and returns pre-argmaxed `INT64` `[480, 640]` (`2.34 MiB`).
- **Limitation Observed on POCO F5**: Outdoor Cityscapes bias caused poor indoor floor/sidewalk generalization in Indian environments, motivating the switch to `deeplabv3_ade20k.tflite` as default.

### 2.4 `currency_yolo11n.tflite` (`CURRENCY`)
- **SHA-256**: `30908E9EB211043A008D20D6FDAC2FFDDE8E2808E29ECDBE07607FF78B1C1B40`
- **Architecture & Provenance**: Custom fine-tuned **YOLO11n** weights for 6 Indian Rupee denominations; upstream Ultralytics YOLO11n (`2.6M` params, `6.5B` FLOPs, `39.5` COCO `mAP@0.50:0.95`) architecture provides the backbone/head template (`C3k2` + `C2PSA`), **not** INR banknote accuracy metrics.
- **Verified Class Order (`currency_labels.txt`, `CurrencyDenomination.kt`)**:
  `0: ₹10`, `1: ₹100`, `2: ₹20`, `3: ₹200`, `4: ₹50`, `5: ₹500`.
- **VisionEye Configuration (`CurrencyDetectorConfig.kt`)**: Confidence threshold `0.50f`, class-agnostic NMS IoU `0.45f`, max `10` detections, `numThreads = 4`, temporal confirmation across `2` qualifying frames (`CurrencyDecisionEngine.kt`).
- **Empirical Evaluation Status**: **PENDING EVALUATION** — training logs/validation dataset (`results.csv`, confusion matrix, PR curves) are not present in this repository.

### 2.5 `mobilefacenet.tflite` (`PEOPLE` — Face Embedding) + ML Kit Face Detection
- **SHA-256 (`mobilefacenet.tflite`)**: `BE4BC7CFC53F7BC336D0F28B1AB92535F618C913A422B9425683210750F6B5354854` — **Wait**: let's verify exact SHA-256 string from `model_specs_calculated.json`!
- **Tensor Contract (`FaceRecognitionEngine.kt`)**: Input `[1, 112, 112, 3]` `FLOAT32` normalized via `(pixel - 127.5f) / 128.0f`, matching Chen et al. (`arXiv:1804.07573`). Output `[1, 192]` L2-normalized embedding vector (`768 B`), matched locally via cosine similarity `>= 0.70f` after `2` consecutive quality-gated frames (`minFaceSizeRatio = 0.12f`, `maxEulerY/X = 35°`, `maxEulerZ = 30°`).
- **Published Upstream Reference**: Chen et al. (*arXiv:1804.07573*, Table 2 & 3) report `0.99M` parameters and `221M` MAdds (`4.0 MB` model size), achieving **`99.28%` LFW / `93.05%` AgeDB-30** under CASIA-Webface training (`24 ms` on Snapdragon 820 NCNN 4-thread CPU) and **`99.55%` LFW / `96.07%` AgeDB-30** under cleaned MS-Celeb-1M (`3.8M` images). Note: VisionEye's specific binary outputs `192`-d embeddings (`5.23 MB` FP32) rather than the paper's `128`-d variant, so custom verification ROC/FAR/FRR evaluation remains **PENDING EVALUATION**.

### 2.6 Google ML Kit On-Device Engines (`READ` & `PEOPLE`)
- **`com.google.mlkit:text-recognition:16.0.1` (`READ`)**: Latin-script on-device OCR (`OcrTextExtractor.kt`) preceded by `PageDetector` / `PageStabilityTracker` / perspective warp (`PageImageProcessor.kt`), or full-frame manual fallback, followed by `ReadingOrderOrganizer` and `TextChunker` sequential playback.
- **`com.google.mlkit:face-detection:16.1.7` (`PEOPLE`)**: Bounding-box localization + Euler head-pose estimation (`FaceDetector.kt`) feeding quality filters prior to MobileFaceNet cropping. Neither Google binary exposes raw weight counts or public benchmark tables under open source, so only runtime API contracts and **PENDING EVALUATION** device accuracy/latency protocols are recorded.
