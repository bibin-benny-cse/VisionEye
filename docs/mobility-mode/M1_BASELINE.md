# VisionEye — Mode 1 (Mobility Assistance) Baseline Architecture & Roadmap

> [!IMPORTANT]
> **Safety Boundary**: VisionEye is an **assistive prototype** designed to complement traditional primary mobility aids such as a white cane or guide dog. It is **not** a certified collision-avoidance or primary safety system and must **never** be relied upon as a replacement for a cane or guide dog, nor claim guaranteed safe passage or calibrated metric distance measurements.

> [!NOTE]
> **Architecture Update (M1.1R-A)**: Mode-specific camera selection and `MobilitySessionCoordinator` introduced in M1.2 have been superseded by global camera selection and [CameraSessionCoordinator](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/CameraSessionCoordinator.kt). See [M1_1_REDESIGN.md](file:///c:/Users/benny/College/VisionEye/docs/mobility-mode/M1_1_REDESIGN.md).

---

## 1. End-to-End Mobility Perception Pipeline (M1.1)

```
Camera Acquisition (Phone CameraX ImageProxy OR Debug Direct UVC NV21/RGBA)
  │
  ├─► CameraX: FrameAnalysisDispatcher (captures activeGeneration at admission)
  │     └─► CameraXFrameAdapter (closeProxyOnRelease = false; closed once in finally)
  │
  └─► Direct UVC: AndroidUvcPreviewBackend (validates exact packed NV21/RGBA size)
        └─► LatestFrameAnalysisRunner (bounded: 1 active worker + 1 pending latest frame)
              └─► UvcCameraFrame (lazy NV21/RGBA -> Bitmap with borrow-safe buffer retirement)
                    │
                    ▼
        [Outside Locks] frame.toBitmap()  ──►  YoloV8Detector.detect() (under inferenceLock)
                    │
                    ▼
        [Short Atomic commitLock] YoloFrameAnalyzer.analyzeFrameWithGeneration()
          1. Re-verify capturedGeneration == analysisGeneration && generationActive && session valid
          2. DefaultDecisionEngine.process(detections, wallNowMs, elapsedNowMs)
             └─ Integer trackId state keys + monotonic SystemClock.elapsedRealtime() cooldowns
          3. SpeechEventArbitrator.submitForGeneration(alerts, capturedGeneration)
             └─ Tags obstacle utterances with "obstacle_gen_<N>"; cancels only SpeechSource.OBSTACLE
          4. Publish YoloDebugState + trigger PerceptionHealthEvaluator refresh
```

---

## 2. Concurrency, Buffer Ownership & Lock Ordering

### Strict Lock Hierarchy
To guarantee bounded `<1 ms` lifecycle invalidation on mode switches, toggles, pauses, or USB detachments without risking deadlock against `270 ms+` TensorFlow Lite inference:

1. **`LatestFrameAnalysisRunner.lock`** — protects bounded `pendingFrame`, generation transitions, and metrics. Never invokes conversion, inference, or external callbacks while held.
2. **`YoloV8Detector.inferenceLock`** — serializes TFLite `Interpreter` access across sources so no detector instance runs concurrently. Never acquires `commitLock` or `LatestFrameAnalysisRunner.lock`.
3. **`YoloFrameAnalyzer.commitLock`** — tiny atomic commit boundary **only** covering generation re-validation, `DecisionEngine.process(...)`, obstacle speech submission, and `_yoloState` update. Image conversion (`toBitmap()`) and `detector.detect()` execute strictly **outside** `commitLock`.
4. **`DefaultDecisionEngine.lock`** — guards track lifecycle (`Map<Int, TrackedObject>`, integer `trackId` sets) and monotonic elapsed cooldown timestamps.
5. **`DefaultSpeechEventArbitrator.lock`** — guards pending/active obstacle alert queue (`submitForGeneration`, `invalidateGeneration`); released before invoking `SpeechController.stopForSource(SpeechSource.OBSTACLE)`.
6. **`UvcReusableConversionBuffers.bufferLock`** (standalone leaf lock) — tracks active `borrowCount` so `stopMonitoring()` / `release()` defers `Bitmap.recycle()` until in-flight `endBorrow()` completes cleanly.

### Buffer Validation & Ownership Rules
- **CameraX (`CameraXFrameAdapter`)**: Owns `ImageProxy` release contract; guarantees single closure (`ImageProxy` closed once in dispatcher `finally`).
- **Direct UVC (`UvcPixelConverter.validateLayout` + `UvcCameraFrame`)**:
  - **NV21**: Requires positive, even width & height and **exact** tightly packed size `width * height * 3 / 2` (rejects truncated, odd-dimension, and oversized padded/ambiguous buffers).
  - **RGBA**: Requires positive width & height and **exact** tightly packed size `width * height * 4`.
  - **Borrow-safe Scratch/Bitmap Lifetime**: `UvcCameraFrame.toBitmap()` acquires `reusableBuffers.beginBorrow()`, released symmetrically in `UvcCameraFrame.release()`.

---

## 3. Generation-Based Invalidation & Speech Safety

- Camera acquisition identity (`sessionGeneration` / `bindingGeneration`) is decoupled from inference activation identity (`analysisGeneration`).
- Any detection disable, rapid disable → re-enable toggle inside the same camera session, mode exit (`NAVIGATE -> READ/CURRENCY/PEOPLE/NAVIGATION/SOS`), pause, stop, source switch, or USB detach atomically increments `analysisGeneration`:
  - Drops stale queued pending frames and releases their native/managed resources.
  - Discards in-flight conversion or TFLite results before `commitLock` mutates detections, tracking history, metrics, consecutive error counts, or obstacle speech.
  - Cancels only `SpeechSource.OBSTACLE` via `SpeechEventArbitrator.invalidateGeneration(...)`; **never** calls global `SpeechController.stop()`, preserving `SOS` emergency alerts and non-obstacle voice feedback.

---

## 4. Perception Health Model (`PerceptionHealth.kt`)

| State | Meaning |
| :--- | :--- |
| `INACTIVE` | Mobility perception disabled or mode is not `NAVIGATE` |
| `INITIALIZING` | Camera stream binding or `YoloV8Detector` initialization in progress |
| `WAITING_FOR_FRAMES` | Camera open within startup timeout, waiting for first fresh valid inference |
| `OPERATIONAL` | Fresh camera frames and valid detector inference completed within monotonic thresholds (including 0-object scenes) |
| `DEGRADED` | Live stream running with elevated inference duration (`>= 600 ms`), borderline latency, or non-persistent transient error |
| `STALE` | Frame age (`>= 2000 ms`), inference age (`>= 2500 ms`), or startup wait (`>= 3000 ms`) exceeded; overlays hidden |
| `UNAVAILABLE` | Camera disconnected, stopped, permission missing, or TFLite model missing |
| `ERROR` | Fatal model load/schema error or `>= 3` consecutive inference failures in active generation |

*Thresholds above are provisional M1.1 engineering limits and will be calibrated with device benchmark telemetry in M1.3.*

---

## 5. Confirmed Hardware & Diagnostic Baseline (POCO F5)

- **Phone**: POCO F5 (Android 10+ / arm64-v8a)
- **External Webcam**: USB Composite Device (`VID 0x4C4A`, `PID 0x4A55`, USB OTG)
- **Camera2 / CameraX External Exposure**: Unavailable on device; Direct UVC streaming required (`AndroidUSBCamera 3.6.0`, debug-only)
- **Validated Direct UVC + Shared YOLOv8n Measurements (`1280x720` NV21)**:
  - Packed buffer size: `1,382,400` bytes
  - Valid / invalid frames: `1211` valid, `0` invalid
  - Camera capture rate: `17.2 FPS`
  - Admitted / completed inference rate: `3.1 FPS` (`156` analyzed, `1028` dropped/skipped)
  - Image conversion latency: `12 ms`
  - Detector latency: `274 ms`
  - Total processing duration: `286 ms`
  - Frame arrival-to-inference completion age: `322 ms` (note: measures frame arrival in Android callback to inference completion, not glass-to-glass optical sensor latency)

---

## 6. Mode 1 Engineering Roadmap (`M1.1` – `M1.9`)

1. **M1.1 (Completed — unverified on device)**: Mobility Perception Foundation & Inference Lifecycle Hardening (`analysisGeneration`, `commitLock`, bounded executor/buffer safety, monotonic cooldowns, `PerceptionHealth`, unified diagnostics).
2. **M1.2 (Current)**: Production External Webcam Integration (centralized `MobilitySessionCoordinator`, persisted preference store, Direct UVC in normal `NAVIGATE` mode, pause/resume, disconnect/reconnect recovery, main build promotion).
3. **M1.3 (Next)**: On-Device Benchmarking & Thermal/Sustained Performance Profiling (latency histograms across 640x480 vs 720p, CPU/NNAPI/XNNPACK delegate evaluation).
3. **M1.3**: Calibrated Spatial Zones, Bounding-Box Grounding & Proximity Estimation (monocular ground-plane heuristics + threshold tuning with real indoor/outdoor datasets).
4. **M1.4**: Walkable-Path & Curb/Drop-Off Hazard Analysis (lightweight segmentation/free-space feasibility on device budget).
5. **M1.5**: Depth Sensor / Monocular Relative Depth Fusion (`SensorFusionCoordinator` integration without inflating frame latency).
6. **M1.6**: Multi-Frame Motion Trend & Approach Velocity Alerts (true approaching vs receding filtering for `COLLISION_WARNING` priority).
7. **M1.7**: Hands-Free Mode-1 Voice Commands & Bluetooth Audio Haptic Profile Integration.
8. **M1.8**: Production External Wearable Camera Support (promotable transport beyond debug UVC bridge once validated on target OTG/Wi-Fi hardware).
9. **M1.9**: Structured Accessibility Field Validation & Safety Audit Gate (TalkBack + cane-complement non-visual trials prior to advancing mode priorities).
