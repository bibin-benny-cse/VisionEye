# VisionEye IEEE Paper Figure Index

Every figure listed below is stored in **SVG** (editable vector), **PDF** (LaTeX/Overleaf vector), and **PNG** (600 DPI raster) under `research/figures/`. Each entry carries an explicit provenance category (`ARCHITECTURE`, `PUBLISHED BENCHMARK`, `CALCULATED METRIC`, or `PENDING EVALUATION`).

---

## 1. Architecture & Methodology Diagrams (`figures/architecture/`)

| Fig # | Filename Stem | Category | Suggested IEEE Paper Section | Publication Caption |
| :---: | :--- | :---: | :--- | :--- |
| **Fig. 1** | `fig01_system_architecture` | `ARCHITECTURE` | Section III — System Architecture | Overall layered architecture of VisionEye illustrating accessibility UI, voice/mode orchestration, mutually exclusive AI pipelines, decision arbitration, and TTS output. |
| **Fig. 2** | `fig02_mode_state_machine` | `ARCHITECTURE` | Section III-A — Mode Management | Strict mode-based state machine (`DefaultModeManager`) governing exclusive pipeline activation and deterministic cleanup across seven assistive modes. |
| **Fig. 3** | `fig03_camera_frame_scheduling` | `ARCHITECTURE` | Section III-B — Acquisition & Scheduling | CameraX frame acquisition, `FrameScheduler` backpressure throttling, `VisionFrame` abstraction, and deterministic buffer release lifecycle. |
| **Fig. 4** | `fig04_navigate_obstacle_pipeline` | `ARCHITECTURE` | Section IV-A — Obstacle Detection | End-to-end `NAVIGATE` pipeline combining YOLOv8n TFLite inference, OD-3A object tracking, OD-3B spatial zoning, OD-3C relevance ranking, and OD-3D speech arbitration. |
| **Fig. 5** | `fig05_path_assistance_pipeline` | `ARCHITECTURE` | Section IV-B — Walkable Path Assistance | Semantic segmentation pipeline using DeepLabV3 ADE20K (and preserved BiSeNetV2 fallback), lower-half region statistics, temporal stability, and overlay rendering. |
| **Fig. 6** | `fig06_read_ocr_pipeline` | `ARCHITECTURE` | Section IV-C — Document Reading | `READ` pipeline featuring automatic page stability capture, perspective rectification, ML Kit Latin OCR, reading-order restoration, and chunked TTS playback. |
| **Fig. 7** | `fig07_currency_pipeline` | `ARCHITECTURE` | Section IV-D — Indian Currency Recognition | Dedicated `CURRENCY` pipeline executing YOLO11n inference over six INR denominations, class-agnostic NMS, and two-frame temporal confirmation. |
| **Fig. 8** | `fig08_people_recognition_pipeline` | `ARCHITECTURE` | Section IV-E — Biometric People Mode | `PEOPLE` mode combining ML Kit face pose/size quality gates, MobileFaceNet 192-d embeddings, local cosine matching, and consent-gated enrollment. |
| **Fig. 9** | `fig09_decision_engine_priority` | `ARCHITECTURE` | Section III-C — Decision & Safety Arbitration | Normalized spatial zoning, center-zone overlap scoring, semantic categorization, and four-tier safety preemption hierarchy inside `DecisionEngine`. |
| **Fig. 10** | `fig10_speech_voice_coordination` | `ARCHITECTURE` | Section III-D — Speech & Voice Coordination | Half-duplex coordination between `DefaultSpeechController` and Android `SpeechRecognizer` preventing TTS self-recognition via `suspendNonCriticalSpeech()`. |
| **Fig. 11** | `fig11_gps_navigation_pipeline` | `ARCHITECTURE` | Section IV-F — Pedestrian GPS Guidance | Outdoor pedestrian navigation flow fusing GPS fixes, compass azimuth, Nominatim geocoding, and OSRM routing independently of vision obstacle detection. |
| **Fig. 12** | `fig12_sos_emergency_workflow` | `ARCHITECTURE` | Section IV-G — Emergency SOS Workflow | Accidental-trigger-protected SOS workflow incorporating a three-second cancellable countdown, bounded GPS timeout, and local-contact SMS dispatch. |
| **Fig. 13** | `fig13_threading_memory_lifecycle` | `ARCHITECTURE` | Section III-E — Concurrency & Memory | Thread isolation, `sessionGeneration` fencing, and interpreter-scoped direct tensor buffer reuse eliminating per-frame GC allocations. |
| **Fig. 14** | `fig14_accessibility_ui_flow` | `ARCHITECTURE` | Section V — Accessibility Engineering | WCAG AAA high-contrast styling, >= 48–72 dp touch targets, TalkBack `LiveRegion` containment, haptic cues, and screen-awake policy. |

---

## 2. Published Literature Benchmarks (`figures/model_comparison/`)

| Fig # | Filename Stem | Category | Dataset & Protocol | Publication Caption |
| :---: | :--- | :---: | :--- | :--- |
| **Fig. 15** | `fig15_yolo_coco_map_comparison` | `PUBLISHED BENCHMARK` | COCO `val2017` (`640×640`) | Published COCO `mAP@0.50:0.95` comparison across Ultralytics YOLOv5u, YOLOv8, and YOLO11 model scales (Ultralytics official benchmarks). |
| **Fig. 16** | `fig16_yolo_params_flops_comparison` | `PUBLISHED BENCHMARK` | `640×640` Reference | Parameter count (M) and computational complexity (GFLOPs) across mobile-tier nano and small YOLO architectures (`YOLOv8n` in `NAVIGATE`, `YOLO11n` architecture in `CURRENCY`). |
| **Fig. 17** | `fig17_yolo_map_vs_params_latency` | `PUBLISHED BENCHMARK` | COCO `val2017` / EPYC ONNX FP32 | Accuracy-efficiency trade-offs of YOLOv5u, YOLOv8, and YOLO11 families versus parameter footprint and reference CPU latency (excluding pre/postprocessing). |
| **Fig. 18** | `fig18_cityscapes_segmentation_benchmark` | `PUBLISHED BENCHMARK` | Cityscapes `val` (Strict same-dataset) | Cityscapes validation mIoU comparison across lightweight segmentation networks, highlighting BiSeNetV2 (`73.4%` val), VisionEye's preserved outdoor fallback. |
| **Fig. 19** | `fig19_ade20k_segmentation_benchmark` | `PUBLISHED BENCHMARK` | ADE20K `val` (150 classes) | ADE20K validation mIoU across lightweight CNN and Transformer baselines, contextualizing VisionEye's active `mobilenetv2_ade20k_train` checkpoint (`32.04%` val mIoU). |
| **Fig. 20** | `fig20_face_verification_lfw_speed` | `PUBLISHED BENCHMARK` | CASIA-Webface + ArcFace (arXiv:1804.07573 Table 2) | Verification accuracy on LFW/AgeDB-30 and mobile NCNN CPU latency (Snapdragon 820, 4 threads) comparing MobileFaceNet against mobile CNN baselines. |

---

## 3. Calculated On-Device Model Profiles (`figures/performance/`)

| Fig # | Filename Stem | Category | Source | Publication Caption |
| :---: | :--- | :---: | :--- | :--- |
| **Fig. 21** | `fig21_visioneye_tflite_size_memory` | `CALCULATED METRIC` | `app/src/main/assets/models/*.tflite` | Comparison of installed APK asset binary sizes (MiB) versus calculated dense native I/O tensor memory requirements across VisionEye's five TFLite models. |
| **Fig. 22** | `fig22_visioneye_model_profile_matrix` | `CALCULATED METRIC` | `inspect_models.py` | TFLite FlatBuffer graph operator node counts and semantic class/embedding dimensionality across VisionEye's installed neural models. |

---

## 4. Pending Physical & Empirical Evaluations

Reproducible scripts under `research/scripts/evaluation/` are supplied to generate the remaining paper figures once empirical datasets or POCO F5 measurements are collected (see [`EVALUATION_GUIDE.md`](./EVALUATION_GUIDE.md) and [`EVALUATION_STATUS_REPORT.md`](./reports/EVALUATION_STATUS_REPORT.md)):
- **Object & Currency Detection Confusion Matrices / PR / Training Curves** (`evaluate_detection.py`) — `PENDING EVALUATION`
- **Walkable Path Segmentation Pixel IoU / Confusion Matrix / 4-Panel Qualitative Comparisons** (`evaluate_segmentation.py`) — `PENDING EVALUATION`
- **MobileFaceNet 192-d ROC / FAR-FRR Threshold Calibration Curve** (`evaluate_face_verification.py`) — `PENDING EVALUATION`
- **ML Kit Latin OCR Condition-Stratified CER/WER Table** (`evaluate_ocr.py`) — `PENDING EVALUATION`
- **POCO F5 Per-Mode Latency Boxplots & Peak PSS Memory** (`evaluate_latency.py`) — `PENDING EVALUATION`
