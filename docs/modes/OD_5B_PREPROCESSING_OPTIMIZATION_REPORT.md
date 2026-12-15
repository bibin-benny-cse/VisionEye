# VisionEye — OD-5B: Image Preprocessing and Bitmap Allocation Optimization Report

> **Verification Status Notice**: Per project constraints (`AGENTS.md` and OD-5B policy), **no Gradle commands, builds, JVM unit tests, instrumentation tests, or POCO F5 physical benchmarks were executed** during this phase. All behavioral descriptions reflect static source-code analysis and await manual compilation and physical validation in Android Studio on the target device (POCO F5).

---

## 1. Actual Post-OD-5A Preprocessing Pipeline

Following **OD-5A**, an admitted **NAVIGATE** frame (`FrameScheduler` ~5 FPS, `ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888`) traveled through:

1. [`VisibilityAssessor.assessFrame()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/VisibilityAssessor.kt): Zero-Bitmap Y-plane luminance grid sampling via `VisionFrame.readData()`, releasing no buffer references.
2. [`CameraXVisionFrame.toBitmap()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/CameraXFrameAdapter.kt): Delegated to AndroidX `ImageProxy.toBitmap()`, returning a newly allocated `ARGB_8888` `Bitmap` of `(frame.width × frame.height)`.
3. [`YoloV8Detector.detectWithTelemetry()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt):
   - Called `ImagePreprocessor.rotateBitmap(source, orientationDegrees, cachedRotationMatrix)` — which **still allocated a second full-resolution `Bitmap`** on portrait rear-camera frames (`90°`).
   - Called `ImagePreprocessor.letterbox(uprightBitmap, 640, 640, ...)` — drawing into `cachedLetterboxBitmap`.
   - Called `ImagePreprocessor.bitmapToFloatBuffer(...)` — executing `getPixels()` into `cachedPixelArray` (`409,600` ints) and `1,228,800` scalar `(channel / 255.0f)` divisions into `cachedInputBuffer` (`4,915,200` bytes).
   - Recycled `uprightBitmap` in `YoloV8Detector`'s `finally` block and `frameBitmap` in `YoloFrameAnalyzer`'s `finally` block.

---

## 2. Remaining Allocation Hotspots Identified in Task 1

1. **Intermediate Rotated Full-Resolution Bitmap (`ImagePreprocessor.rotateBitmap`)**: Every portrait rear-camera frame (`rotationDegrees = 90` or `270`) triggered `Bitmap.createBitmap(...)` inside `rotateBitmap()` just to immediately downscale/draw it onto the already-cached `640×640` `cachedLetterboxBitmap`.
2. **Per-Pixel Float Division in Tensor Packing (`ImagePreprocessor.packPixelsToFloatBuffer`)**: Performed `1,228,800` integer-to-float conversions and floating-point `/ 255.0f` divisions per frame.
3. **CameraX YUV-to-Bitmap Destination Limitation (`CameraXVisionFrame.toBitmap`)**: AndroidX CameraX `ImageProxy.toBitmap()` does not accept a caller-owned reusable destination `Bitmap` and therefore allocates a new `Bitmap(width, height, ARGB_8888)` per admitted frame internally via CameraX native `ImageProcessingUtil` / `libyuv`.
4. **Uninstrumented Pixel Scratch & Source Conversion Counters**: `cachedPixelArray`, intermediate rotation Bitmap count, source conversion Bitmap reuse vs allocation, source resolution/rotation, and buffer reallocation reasons were absent from `DetectorBufferStats` / `PerformanceMetrics.kt`.

---

## 3. Before and After OD-5B Allocation Inventory

| Buffer / Object | Before OD-5B (Post-OD-5A) | After OD-5B | Theoretical Per-Frame Savings |
| :--- | :--- | :--- | :--- |
| Source YUV->ARGB conversion `Bitmap` (`CameraXVisionFrame.toBitmap()`) | Allocated per frame via `ImageProxy.toBitmap()` | Preserved honestly (CameraX native SIMD API lacks destination-reuse overload); tracked via `FrameBitmapResult` counters (`sourceConversionBitmapAllocations`) | `0 B` saved natively without unverified YUV rewrite (documented limitation) |
| Intermediate rotated `Bitmap` (`ImagePreprocessor.rotateBitmap()`) | **Allocated per frame** when `orientationDegrees != 0` (`srcW × srcH × 4 B`, e.g., `~1.23 MB` at `640×480`, `~3.69 MB` at `1280×720`) | **Eliminated (`0` allocations)** via single-pass `ImagePreprocessor.rotateAndLetterbox()` directly into `cachedLetterboxBitmap` | **`~1.23–3.69 MB/frame`** (`~6.1–18.4 MB/s` at 5 FPS, plus eliminated extra pixel copy pass) |
| Letterbox destination `Bitmap`, `Canvas`, `Matrix`, `RectF` | Reused (`640×640 ARGB_8888`, `~1.56 MB`) under `interpreterLock` | Reused (`cachedLetterboxBitmap`, `cachedLetterboxCanvas`, `cachedRotationMatrix`, `cachedBoundsRect`) | Retained OD-5A savings |
| Pixel scratch `IntArray(409_600)` (`~1.64 MB`) | Reused inside `YoloV8Detector`, uncounted | Reused and explicitly counted (`pixelScratchArrayAllocations` vs `pixelScratchArrayReuses`) | Retained OD-5A savings |
| Input `ByteBuffer` (`4,915,200 B`) & normalization math | Reused with `clear()`/`flip()`; `1.23M` `/ 255.0f` float divisions/frame | Reused; bit-exact static 256-entry `BYTE_TO_NORM_FLOAT` LUT (1 KB static array) eliminates all `1.23M` per-frame float divisions | `0` extra arrays allocated; `1.23M` fewer float divisions/frame |
| Output tensor `Array(1){Array(84){FloatArray(8400)}}` (`~2.69 MB`) | Reused under `interpreterLock` + `hasValidOutputData` | Verified isolated; `cachedNmsSelected.clear()` also hardened on empty candidate frames | Retained OD-5A savings |

---

## 4. Reusable Conversion Resources & CameraX Limitation

- **Contract Addition ([`VisionFrame.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt))**: Added `FrameBitmapResult(val bitmap: Bitmap, val reusedDestination: Boolean = false)` and `VisionFrame.toBitmapResult()`.
- **Ownership in [`YoloFrameAnalyzer.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt)**: Calls `frame.toBitmapResult()`, records actual `reusedDestination` status into `RollingPerformanceTracker` (`sourceConversionBitmapAllocations` vs `sourceConversionBitmapReuses`), and recycles `frameBitmap` in `finally` **only** when `!reusedSourceBitmap`.
- **CameraX YUV Conversion Limitation Documented**: `CameraXVisionFrame` wraps `androidx.camera.core.ImageProxy` (`YUV_420_888` planes with `rowStride`, `pixelStride`, and `cropRect` handled by CameraX `ImageProxy.toBitmap()`). Because AndroidX `ImageProxy.toBitmap()` exposes no reusable-destination overload and writing a bespoke Kotlin pixel-by-pixel YUV->RGB converter without device benchmarking risks BT.601/BT.709 color drift, stride edge-case regressions, and lower performance than CameraX's C++ NEON `libyuv`, `CameraXVisionFrame` preserves `imageProxy.toBitmap()` and accurately reports `reusedDestination = false` per **Task 2**. No global mutable Bitmap pool was introduced, and zero camera buffers are retained after `VisionFrame.close()`.

---

## 5. Rotation and Letterbox Optimization

Implemented [`ImagePreprocessor.rotateAndLetterbox()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt) and replaced the two-step `rotateBitmap()` -> `letterbox()` sequence in [`YoloV8Detector.detectWithTelemetry()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt):

- Computes upright dimensions for orthogonal orientations (`0°`, `90°`, `180°`, `270°`) or arbitrary angles via `Matrix.mapRect` into `cachedBoundsRect`.
- Composes a single affine transformation matrix (`cachedRotationMatrix`) in order:
  1. `postRotate(normalizedDegrees)`
  2. `postTranslate(originShiftX, originShiftY)` so rotated bounds start at `(0, 0)`
  3. `postScale(scale, scale)` (aspect-ratio-preserving `min(targetW / uprightW, targetH / uprightH)`)
  4. `postTranslate(padX, padY)` centered on `640×640`
- Clears **every pixel** of `cachedLetterboxBitmap` with `canvas.drawColor(Color.rgb(114, 114, 114))` before `canvas.drawBitmap(source, matrix, reusablePaint)`, eliminating stale margins whenever source aspect ratio or orientation changes.
- `reusablePaint` defaults to `null`, matching existing `letterbox()` filtering semantics (`Canvas.drawBitmap(..., null)`).
- Never modifies or recycles `source`.

---

## 6. Coordinate Mapping Preservation

- Extracted pure-Kotlin [`ImagePreprocessor.computeRotateAndLetterboxTransform()`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt) shared by both `letterbox()` and `rotateAndLetterbox()`.
- Verifies that `LetterboxTransform` `(scale, padX, padY, originalWidth, originalHeight, targetWidth, targetHeight)` uses the **upright uncropped source image dimensions**, preserving exact inverse mapping (`mapBoxToNormalized()`), `PreviewCoordinateMapper.mapBoxToView()` (`FILL_CENTER` preview projection), and OD-3B normalized spatial zones (`leftZoneBoundary`, `rightZoneBoundary`).
- Pure clockwise `postRotate(90/180/270)` followed by translation (`+srcH, 0` / `+srcW, +srcH` / `0, +srcW`) has determinant `+1`, preventing accidental horizontal mirroring.

---

## 7. Pixel Extraction and Tensor Preparation

- **Static LUT Normalization (`ImagePreprocessor.BYTE_TO_NORM_FLOAT`)**: Precomputes `FloatArray(256) { it / 255.0f }`, replacing all `1,228,800` per-frame int-to-float divisions in both `NCHW` and `NHWC` loops with bit-exact lookups (`channel / 255.0f`) while adding zero per-frame allocations and zero extra full-tensor `FloatArray` copies.
- **Input & Pixel Scratch Ownership (`YoloV8Detector.kt`)**:
  - `cachedPixelArray` (`409,600` ints) and direct `cachedInputBuffer` (`4,915,200` bytes, `ByteOrder.nativeOrder()`) remain exclusively owned under `interpreterLock`.
  - Every `packPixelsToFloatBuffer()` call executes `clear()` prior to writing all channels and `flip()` upon completion, guarantees complete overwrite of stale elements, and enforces `position() == 0` and `limit() == requiredBytes`.

---

## 8. Resource Ownership and Synchronization

- All cached preprocessor and TFLite resources (`cachedInputBuffer`, `cachedPixelArray`, `cachedOutputArray`, `cachedLetterboxBitmap`, `cachedLetterboxCanvas`, `cachedBoundsRect`, `cachedRotationMatrix`, `cachedCandidates`, `cachedNmsSelected`) are accessed strictly inside `synchronized(interpreterLock)`.
- `closeInterpreterLocked()` recycles and nulls `cachedLetterboxBitmap`, nulls all arrays/buffers, clears candidate lists, and resets `hasValidOutputData = false`.
- `attemptBoundedRecovery()` and `retryInitialize()` call `closeInterpreterLocked()` -> `initializeLocked()` cleanly and record the reallocation reason in `lastBufferReallocationReason`.
- Session fencing (`activeSessionGeneration`) continues discarding late frames if the camera session stops or mode changes mid-analysis.

---

## 9. OD-5A Mutable Collection Isolation Review

Inspected [`YoloV8Detector.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt), [`DecisionEngine.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt), and [`YoloFrameAnalyzer.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt):

- `cachedOutputArray` is never returned externally and is fenced by `hasValidOutputData = false` before `interpreter.run(...)` and in every failure/close path.
- `cachedCandidates` and `cachedNmsSelected` are never published; `applyNmsLocked()` constructs a fresh immutable `ArrayList<Detection>` on every frame, and now clears `cachedNmsSelected` even when `candidates.isEmpty()`.
- `DecisionEngine.process()` constructs fresh `trackedDetections`, `rankedRelevantObstacles`, `selected`, `newAlerts`, `activeTrackIds`, `spatialAssessments`, and `candidateDiagnostics` collections per cycle, preventing published `YoloDebugState` snapshots from mutating when subsequent frames run.

---

## 10. Performance Diagnostic Changes

Extended [`PerformanceMetrics.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/PerformanceMetrics.kt), [`CameraManager.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt), and [`CameraTestScreen.kt`](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt):

- **`DetectorBufferStats`**: Added `intermediateRotationBitmapAllocations`, `pixelScratchArrayAllocations`, `pixelScratchArrayReuses`, and `lastBufferReallocationReason`.
- **`PerformanceDiagnosticsSnapshot`**: Added `sourceConversionBitmapAllocations`, `sourceConversionBitmapReuses`, `lastSourceWidth`, `lastSourceHeight`, and `lastFrameRotationDegrees`.
- **Clock Discipline**: Preserved OD-5A's `"Sensor+Pipeline"` (`elapsedRealtimeNanos()`) vs `"PipelineOnly"` guard cleanly without mixing clock domains.
- **Production Isolation**: All diagnostics remain confined to `YoloDebugState`, `CameraTestScreen`, and `CameraManager.buildDiagnosticReport()` (never spoken in `NAVIGATE` TTS or displayed on `CameraAssistanceScreen`).

---

## 11. New or Updated Tests (Not Executed)

1. [`PreprocessingEquivalenceTest.kt`](file:///c:/Users/benny/College/VisionEye/app/src/test/java/com/bibin/visioneye/ai/PreprocessingEquivalenceTest.kt) (Pure JVM):
   - Bit-exact verification of `BYTE_TO_NORM_FLOAT` vs `channel / 255.0f` across all `0..255` values.
   - Asymmetric non-square (`3×2`) NCHW RGB channel packing and full stale-buffer overwrite on reuse.
   - `computeRotateAndLetterboxTransform()` across `0°`, `90°`, `180°`, `270°` and non-square `640×480` / `1920×1080` resolutions plus inverse `mapBoxToNormalized()` verification.
   - Invalid dimension and non-finite `NaN`/`Infinity` coordinate guards.
   - `RollingPerformanceTracker` source conversion / resolution / rotation / pixel scratch telemetry verification.
   - Published `YoloDebugState` / `DecisionResult` collection isolation across consecutive frames.
2. [`ImagePreprocessorBitmapInstrumentedTest.kt`](file:///c:/Users/benny/College/VisionEye/app/src/androidTest/java/com/bibin/visioneye/ai/ImagePreprocessorBitmapInstrumentedTest.kt) (Android Instrumented):
   - Compares single-pass `rotateAndLetterbox()` against legacy `rotateBitmap() + letterbox()` across `0°`, `90°`, `180°`, `270°` on an asymmetric `32×16` quadrant image (`maxChannelDiff <= 2`), verifying identical `LetterboxTransform`, destination Bitmap identity reuse, and untouched `source`.
   - Verifies aspect/orientation change (`0°` green -> `90°` blue) completely clears former foreground pixels with YOLO neutral gray `(114, 114, 114)`.

---

## 12. Modified & Created Files

- **Created in OD-5B**:
  - `app/src/test/java/com/bibin/visioneye/ai/PreprocessingEquivalenceTest.kt`
  - `app/src/androidTest/java/com/bibin/visioneye/ai/ImagePreprocessorBitmapInstrumentedTest.kt`
  - `docs/modes/OD_5B_PREPROCESSING_OPTIMIZATION_REPORT.md`
- **Modified in OD-5B** *(plus cumulative OD-5A uncommitted delta)*:
  - `app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt`
  - `app/src/main/java/com/bibin/visioneye/ai/PerformanceMetrics.kt`
  - `app/src/main/java/com/bibin/visioneye/ai/ImagePreprocessor.kt`
  - `app/src/main/java/com/bibin/visioneye/ai/YoloV8Detector.kt`
  - `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt`
  - `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt`
  - `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt`

---

## 13. Cross-Mode & Visibility Compatibility

- **CURRENCY (`CurrencyDetector.kt`)**: Preserved `ImagePreprocessor.rotateBitmap()` and `ImagePreprocessor.letterbox()` signatures intact alongside shared `computeRotateAndLetterboxTransform()` geometry, maintaining full compatibility with Indian Rupee classification; benefits automatically from `BYTE_TO_NORM_FLOAT` LUT inside `packPixelsToFloatBuffer()`.
- **Visibility (`VisibilityAssessor.kt`)**: Unchanged; runs before `frame.toBitmapResult()` using read-only `YUV_420_888` Y-plane strides with zero Bitmap allocation.
- **READ, PEOPLE, NAVIGATION, SOS, OD-3D Speech, OD-4A Voice, OD-4B Accessibility**: Untouched and fully preserved.

---

## 14. Remaining Limitations

1. **CameraX Source Conversion Allocation**: `CameraXVisionFrame.toBitmap()` still allocates one `ARGB_8888` `Bitmap` (`width × height`) per admitted frame because AndroidX `ImageProxy.toBitmap()` has no reusable-destination overload.
2. **Physical Benchmark & Numerical Validation Pending**: No Android compilation, pixel equivalence instrumented run, or POCO F5 timing/Profiler measurement has been executed yet.

---

## 15. Manual Benchmark & Equivalence Protocol (POCO F5)

Execute controlled A/B comparison between pre-OD-5B (`OD-5A` baseline or commit `a1d54b7`) and `OD-5B` on the **POCO F5**:

1. **Controlled Conditions**: Same build variant (`debug`), same battery/charging state (`>50%`, unplugged, room temperature), same `yolov8n.tflite` and `5.0` FPS `FrameScheduler`, fixed phone tripod/mount aimed at the same indoor multi-object test scene under consistent lighting (`portrait`, `rotationDegrees = 90`).
2. **Warmup & Measurement Window**: Run `10 s` warmup, then record `60 s` steady state on **Camera Test (`CameraTestScreen`)** and export `CameraManager.buildDiagnosticReport()` + Android Studio **Memory Profiler** capture (total allocations/sec, GC pause count, native/graphics heap).
3. **Metrics to Compare**:
   - Stage breakdown: `conv`, `preproc` (target of `rotateAndLetterbox`), `tensor` (target of LUT packing), `inf`, `post`, `total`, `p95Inf`, `succInfFps`
   - Buffer counters: verify `rotBmpAlloc=0` (previously 1 rotated Bitmap/frame), `bmp(alloc=1, reuse=~300)`, `pix(alloc=1, reuse=~300)`, `in(alloc=1, reuse=~300)`, `out(alloc=1, reuse=~300)`, and honest `srcBmp` count
4. **Visual Alignment & Spatial Verification**:
   - Visually inspect `DetectionOverlay` boxes and `LEFT` / `CENTER` / `RIGHT` zone guides on `NAVIGATE` and `CameraTestScreen` across `0°` / `90°` / `180°` / `270°` orientations to confirm boxes match scene objects cleanly without mirroring, cropping offset, or stale edge noise.
5. **Test Execution in Android Studio**:
   - Run `PerformanceMetricsAndBufferTest`, `PreprocessingEquivalenceTest`, `ObjectDetectorTest`, and `CurrencyPreprocessingTest` (JVM), plus `ImagePreprocessorBitmapInstrumentedTest` on the connected POCO F5.

---

## 16. Git Diff Summary (Cumulative Uncommitted OD-5A + OD-5B)

```text
 .../com/bibin/visioneye/ai/ImagePreprocessor.kt    | 248 +++++++++++++++----
 .../java/com/bibin/visioneye/ai/ObjectDetector.kt  |  21 ++
 .../com/bibin/visioneye/ai/YoloFrameAnalyzer.kt    | 143 ++++++++++-
 .../java/com/bibin/visioneye/ai/YoloV8Detector.kt  | 271 ++++++++++++++++-----
 .../com/bibin/visioneye/camera/CameraManager.kt    |  39 ++-
 .../bibin/visioneye/camera/frame/VisionFrame.kt    |  23 ++
 .../visioneye/fusion/decision/DecisionEngine.kt    |   6 +
 .../bibin/visioneye/ui/screens/CameraTestScreen.kt |  42 ++++
 8 files changed, 678 insertions(+), 115 deletions(-)
```
Plus untracked `PerformanceMetrics.kt`, `PerformanceMetricsAndBufferTest.kt`, `PreprocessingEquivalenceTest.kt`, `ImagePreprocessorBitmapInstrumentedTest.kt`, `OD_5A_INFERENCE_PERFORMANCE_REPORT.md`, and `OD_5B_PREPROCESSING_OPTIMIZATION_REPORT.md`. No builds or tests were executed and no commits or pushes were made.
