# VisionEye — Phase 2A: Common Camera Frame Architecture Report

> [!NOTE]
> **Verification Status**: Per Phase 2A rules, no Gradle builds, unit test suites, instrumentation tests, or emulator tests were executed. All compilation and physical-device behavior remain **unverified** until built and tested by the project owner in Android Studio on the target **POCO F5**.
>
> **Safety Boundary**: VisionEye is an **assistive prototype**, not a replacement for a white cane or guide dog. No new collision-prevention claims, distance-estimation claims, or safety guarantees are introduced.

---

## 1. Original Frame Pipeline and Identified Coupling

### 1.1 Pipeline Flow Before Phase 2A
1. `CameraManager` bound CameraX `Preview`, `ImageAnalysis` (`STRATEGY_KEEP_ONLY_LATEST`, `OUTPUT_IMAGE_FORMAT_YUV_420_888`), and `ImageCapture` (profile-dependent) using `DEFAULT_BACK_CAMERA` (or an external CameraX camera in debug diagnostics) on `analysisExecutor` (`VisionEye-FrameAnalyzer`, single background thread).
2. `FrameAnalysisDispatcher` (implementing `ImageAnalysis.Analyzer`) measured incoming frame metrics, throttled downstream execution via `FrameScheduler` (~5 FPS), invoked registered `FrameAnalyzer`s synchronously, and closed `ImageProxy` unconditionally in a `finally` block.
3. Every real-time frame consumer implemented `FrameAnalyzer` and directly coupled to CameraX `androidx.camera.core.ImageProxy`.

### 1.2 Every `ImageProxy` Consumer & Coupling Behavior

| Component | Entry Point | Threading | Frame Conversion & Rotation | Ownership / Retention |
| :--- | :--- | :--- | :--- | :--- |
| **`FrameAnalysisDispatcher`** (`camera/FrameAnalyzer.kt`) | `analyze(imageProxy)` | `VisionEye-FrameAnalyzer` | Reads `width`, `height`, `imageInfo.timestamp` only; no `Bitmap` allocation. | Closes `imageProxy` in `finally`; synchronous only. |
| **`YoloFrameAnalyzer`** (`ai/YoloFrameAnalyzer.kt`) | `FrameAnalyzer` | `VisionEye-FrameAnalyzer` | `imageProxy.toBitmap()` + `imageProxy.imageInfo.rotationDegrees`; `YoloV8Detector.detect` rotates upright (`ImagePreprocessor.rotateBitmap`), letterboxes 640×640, packs NCHW Float32. | Synchronous only; does not retain `ImageProxy`. |
| **`ReadCoordinator`** (`read/ReadCoordinator.kt`) | `frameAnalyzer` (preview) + `captureProvider` (still) | Preview: `VisionEye-FrameAnalyzer`; OCR: `Dispatchers.Default` coroutine | Preview: `imageProxy.toBitmap()` + `Matrix.postRotate`; Still OCR: `CameraManager.captureImage()` converts `ImageCapture` `ImageProxy` -> upright `Bitmap`, passes `Bitmap` asynchronously to `PageImageProcessor` -> `OcrTextExtractor` (`InputImage.fromBitmap(bitmap, 0)`). | Synchronous on preview `ImageProxy`; async OCR stage operates solely on the copied `Bitmap`, never on `ImageProxy`. |
| **`CurrencyCoordinator`** (`currency/CurrencyCoordinator.kt`) | `frameAnalyzer` | `VisionEye-FrameAnalyzer` | `imageProxy.toBitmap()` + `imageInfo.rotationDegrees` passed to `CurrencyDetector.detectCurrency()` -> `ImagePreprocessor.rotateBitmap`. | Synchronous only; does not retain `ImageProxy`. |
| **`PeopleCoordinator`** (`people/PeopleCoordinator.kt`) | `frameAnalyzer` | `VisionEye-FrameAnalyzer` | `imageProxy.toBitmap()` + `Matrix.postRotate` (recycles raw bitmap) -> `MlKitFaceDetector.detectFaces` (`InputImage.fromBitmap(bitmap, 0)` + `Tasks.await`) -> `MobileFaceNetEmbeddingModel`, recycles `bitmap`. | Synchronous on `VisionEye-FrameAnalyzer` (`Tasks.await` blocks analysis thread, never UI thread). |
| **`EnrollmentCoordinator`** (`people/EnrollmentCoordinator.kt`) | `frameAnalyzer` | `VisionEye-FrameAnalyzer` | `imageProxy.toBitmap()` + `Matrix.postRotate` (recycles raw bitmap) -> `processFrame(bitmap)`, recycles `bitmap`. | Synchronous only; does not retain `ImageProxy`. |
| **`CameraManager.captureImage()`** (`camera/CameraManager.kt`) | `ImageCapture.OnImageCapturedCallback` | `VisionEye-FrameAnalyzer` | `imageProxy.toBitmap()` + `Matrix.postRotate` (recycles raw bitmap if rotated), closes `imageProxy` in `finally`, invokes `onSuccess(uprightBitmap)`. | Synchronous closure of `ImageProxy`; downstream `Bitmap` passed asynchronously. |

**Key findings**:
- None of the consumers retain `ImageProxy` asynchronously (ML Kit `OcrTextExtractor` and `MlKitFaceDetector` both receive upright `Bitmap`s via `InputImage.fromBitmap(bitmap, 0)`).
- Every `FrameAnalyzer` was strictly typed against CameraX `ImageProxy`, preventing Direct UVC NV21 callbacks (`AndroidUvcPreviewBackend`) from entering the AI pipeline without creating fake `ImageProxy` objects.

---

## 2. Proposed and Implemented Frame Abstraction

Created package `com.bibin.visioneye.camera.frame` with minimal, source-independent contracts in [VisionFrame.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt):

- **`VisionFrameSource`**: `CAMERAX_BACK`, `CAMERAX_EXTERNAL_USB`, `DIRECT_UVC`.
- **`VisionPixelFormat`**: `YUV_420_888`, `NV21`, `RGBA_8888`.
- **`FramePlane`**: `(buffer: ByteBuffer, rowStride: Int, pixelStride: Int)` — captures arbitrary row and pixel strides without copying pixels.
- **`VisionFrameData`** (sealed interface):
  - `Yuv420_888(yPlane, uPlane, vPlane)` for CameraX multi-planar frames.
  - `Nv21(bytes: ByteArray, rowStride: Int)` for future Direct UVC NV21 frames.
  - `Rgba8888(bytes: ByteArray, rowStride: Int)` for packed RGBA frames.
- **`VisionFrame`** (`AutoCloseable`):
  - Metadata: `source`, `sourceId`, `width`, `height`, `format`, `rotationDegrees`, `timestampNs` (monotonic nanoseconds), `isReleased`.
  - `readData(): VisionFrameData` — zero-copy or direct buffer access (never triggers `Bitmap` conversion).
  - `toBitmap(): Bitmap` — on-demand conversion only when a consumer explicitly requests a `Bitmap`.
  - `close()` — idempotent release of the frame and any owned underlying camera buffer.
- **`VisionFrameAnalyzer`**: `fun interface VisionFrameAnalyzer { fun analyze(frame: VisionFrame) }`.

---

## 3. Frame Data Ownership and Release Contract

1. **Dispatcher Ownership**: The producer/dispatcher creating or accepting a `VisionFrame` owns its lifecycle and MUST call `frame.close()` in a `finally` block once synchronous `VisionFrameAnalyzer.analyze(frame)` calls complete.
2. **No Consumer Release or Retention**: `VisionFrameAnalyzer` implementations must NOT call `frame.close()` or retain references to `VisionFrame` or `VisionFrameData` buffers after `analyze(frame)` returns.
3. **Post-Release Guard**: Calling `readData()` or `toBitmap()` after `close()` throws `IllegalStateException("VisionFrame has already been released.")`.
4. **Zero-Copy Plane Views**: `CameraXVisionFrame.readData()` exposes `planes[i].buffer.asReadOnlyBuffer().apply { rewind() }` without copying pixel data.
5. **No Universal Bitmap Conversion**: `CameraXVisionFrame` does NOT convert frames to `Bitmap` on creation. Skipped frames (throttled by `FrameScheduler` or when no analyzer is attached) never allocate a `VisionFrame` or a `Bitmap`. `Bitmap` conversion occurs only on demand when `YoloFrameAnalyzer` calls `frame.toBitmap()`.
6. **Single `ImageProxy` Closure Guarantee**: `CameraXVisionFrame` guards release with `AtomicBoolean(false)`. When `closeImageProxyOnRelease` is `true`, `close()` closes the underlying `ImageProxy` at most once. When both `VisionFrameAnalyzer` and legacy `FrameAnalyzer` are registered simultaneously, `closeImageProxyOnRelease` is `false` so `VisionFrame` becomes released before legacy analyzers run, and `FrameAnalysisDispatcher`'s outer `finally` closes `ImageProxy` exactly once.

---

## 4. Modified and Newly Created Files

### Newly Created Files (Phase 2A — 3 files)
1. [VisionFrame.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt) — source-independent `VisionFrame`, `VisionFrameData`, `FramePlane`, `VisionFrameSource`, `VisionPixelFormat`, and `VisionFrameAnalyzer` contracts.
2. [CameraXFrameAdapter.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/CameraXFrameAdapter.kt) — `CameraXVisionFrame` and `CameraXFrameAdapter` bridging CameraX `ImageProxy` to `VisionFrame`.
3. [PHASE_2A_FRAME_ARCHITECTURE_REPORT.md](file:///c:/Users/benny/College/VisionEye/docs/PHASE_2A_FRAME_ARCHITECTURE_REPORT.md) — this Phase 2A architecture and migration report.

### Modified Files (Phase 2A — 4 files)
1. [FrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt) — updated `FrameAnalysisDispatcher` to support `VisionFrameAnalyzer` alongside legacy `FrameAnalyzer`, added source tracking (`setActiveSource`), added source-independent `dispatchFrame(frame: VisionFrame)`, shared `dispatchWithScheduler(...)` throttling/metrics logic, and adapted admitted `ImageProxy` via `CameraXFrameAdapter` with single-close safety.
2. [CameraController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraController.kt) — added default `fun setVisionFrameAnalyzer(analyzer: VisionFrameAnalyzer) {}` while preserving `setFrameAnalyzer(analyzer: FrameAnalyzer)` for existing test doubles.
3. [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) — implemented `setVisionFrameAnalyzer`, switched `yoloAnalyzer` attachments (`NAVIGATE` mode, `stopPersonEnrollment` restore, and diagnostic object detection) to `setVisionFrameAnalyzer(yoloAnalyzer)`, and updated `bindCameraInternal` to report `VisionFrameSource` (`CAMERAX_BACK` vs `CAMERAX_EXTERNAL_USB`) and camera ID to `frameDispatcher`.
4. [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt) — migrated `YoloFrameAnalyzer` from `FrameAnalyzer` (`ImageProxy`) to `VisionFrameAnalyzer` (`VisionFrame`), removing all CameraX `ImageProxy` imports and references while keeping `ObjectDetector`, `DecisionEngine`, `SpeechEventArbitrator`, and `YoloDebugState` behavior unchanged.

---

## 5. Changes to Existing CameraX Frame Delivery

- CameraX `ImageAnalysis` configuration (`RATIO_4_3`, `STRATEGY_KEEP_ONLY_LATEST`, `OUTPUT_IMAGE_FORMAT_YUV_420_888`), `FrameScheduler` (~5 FPS), `analysisExecutor` (`VisionEye-FrameAnalyzer`), and `DEFAULT_BACK_CAMERA` default remain unchanged.
- `FrameAnalysisDispatcher.analyze(imageProxy)` now:
  1. Updates received FPS and frame age in `dispatchWithScheduler(...)`.
  2. Checks `scheduler.shouldProcess(now)`. If rejected (throttled), publishes skipped diagnostics and closes `imageProxy` immediately without wrapping or converting.
  3. If admitted and `visionAnalyzers` are registered, adapts `imageProxy` using `CameraXFrameAdapter.adapt(...)`, executes `visionAnalyzers`, and releases `visionFrame` (marking it released and closing `imageProxy` once unless a legacy `FrameAnalyzer` also needs it).
  4. Executes any registered legacy `FrameAnalyzer`s and guarantees `imageProxy.close()` runs exactly once on all paths.

---

## 6. Existing Consumers Migrated to the Common Contract

- **`YoloFrameAnalyzer`** ([YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt)): Now implements `VisionFrameAnalyzer`, reads `frame.rotationDegrees` and calls `frame.toBitmap()` on demand, and has zero CameraX `ImageProxy` dependency. No inference thresholds, preprocessing (`ImagePreprocessor`), model validation (`ModelValidator`), or speech arbitration (`DecisionEngine`, `SpeechEventArbitrator`) were modified.

---

## 7. Existing Consumers Intentionally Left Unchanged

- **`ReadCoordinator`** (`read/ReadCoordinator.kt`) — remains on legacy `FrameAnalyzer` for preview page boundary detection and `CameraManager.captureImage()` (`ImageCapture`) for high-res still OCR.
- **`CurrencyCoordinator`** (`currency/CurrencyCoordinator.kt`) — remains on legacy `FrameAnalyzer` (`ImageProxy`).
- **`PeopleCoordinator`** (`people/PeopleCoordinator.kt`) — remains on legacy `FrameAnalyzer` (`ImageProxy`).
- **`EnrollmentCoordinator`** (`people/EnrollmentCoordinator.kt`) — remains on legacy `FrameAnalyzer` (`ImageProxy`).
- **USB & Direct UVC Diagnostic Components** — all 6 required components remain 100% untouched:
  - `CameraTestScreen.kt`
  - `UsbDeviceDiagnostics.kt`
  - `CameraHardwareInspector.kt`
  - `DirectUvcContract.kt`
  - `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`
  - `app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`
- **Compatibility Boundary**: `FrameAnalysisDispatcher` and `CameraController` expose both `VisionFrameAnalyzer` (`setVisionFrameAnalyzer`) and legacy `FrameAnalyzer` (`setFrameAnalyzer`) so unmigrated modes (`READ`, `CURRENCY`, `PEOPLE`, face enrollment) and existing unit/UI test fakes continue operating without forced migration.

---

## 8. How Future UVC NV21 Frames Will Enter the Same Pipeline

In a future phase (Phase 2B+), without fabricating fake `ImageProxy` objects or changing `YoloFrameAnalyzer`:
1. A future `Nv21VisionFrame` implementation (under `camera/frame/`) will wrap a bounded NV21 `ByteArray` buffer from `IPreviewDataCallBack` with `source = VisionFrameSource.DIRECT_UVC`, `format = VisionPixelFormat.NV21`, configured `rotationDegrees`, and monotonic `SystemClock.elapsedRealtimeNanos()` timestamp.
2. `Nv21VisionFrame.readData()` will return `VisionFrameData.Nv21(bytes, rowStride)`, and `Nv21VisionFrame.toBitmap()` (or a future direct NV21->NCHW path in `ImagePreprocessor`) will convert NV21 to ARGB/tensor only when admitted by `FrameScheduler`.
3. The UVC frame producer will submit frames on a background executor to `FrameAnalysisDispatcher.dispatchFrame(uvcFrame)`, reusing the exact same `FrameScheduler`, `FrameAnalysisDiagnostics`, `YoloFrameAnalyzer`, `DecisionEngine`, and `SpeechEventArbitrator`.

---

## 9. Potential Compilation and Runtime Risks

1. **Unverified Compilation**: Neither `:app:compileDebugKotlin`, `:app:compileReleaseKotlin`, nor unit/UI test compilation was executed.
2. **Legacy Test Fakes**: Existing test doubles implementing `CameraController` (`CameraControllerTest`, `CurrencyModeIsolationTest`, `ScreenVoiceActionsTest`, `NavigationWorkflowsUiTest`) rely on the default interface implementation of `setVisionFrameAnalyzer` in `CameraController.kt`; verified by inspection that none define a conflicting signature.
3. **`ImageProxy.toBitmap()` Format Assumption**: `CameraXVisionFrame.toBitmap()` delegates to CameraX's `ImageProxy.toBitmap()`. If a future CameraX `ImageAnalysis` configuration ever switches away from `YUV_420_888` / `RGBA_8888`, `readData()` throws `IllegalStateException` unless extended.
4. **Incomplete Mode Migration (Intentional)**: `READ`, `CURRENCY`, `PEOPLE`, and `EnrollmentCoordinator` still depend on CameraX `ImageProxy` and `ImageCapture`; until migrated in a future phase, switching those modes onto a Direct UVC stream will not work automatically.
5. **Phase 1 Cumulative Working Tree**: Phase 1 edits (unused import cleanup, template test removal, guidance updates, `PHASE_1_CLEANUP_REPORT.md`) remain in the same local working tree alongside Phase 2A.

---

## 10. Manual Android Studio Validation Instructions

1. Open `C:\Users\benny\College\VisionEye` in **Android Studio** and confirm Gradle JDK is Java 21 (Android Studio JBR).
2. Verify `:app` Build Variant is **`debug`** and run **Build → Make Project** (`Ctrl + F9`) to verify clean compilation of `camera/frame/`, `FrameAnalyzer.kt`, `CameraController.kt`, `CameraManager.kt`, and `YoloFrameAnalyzer.kt`.
3. Optionally switch Build Variant to **`release`** and run **Build → Make Project** to confirm no debug-only dependency leaked into `main`, then switch back to **`debug`**.
4. Connect the **POCO F5** over ADB and click **Run → Run 'app'** (`Shift + F10`).
5. Manually verify on the **POCO F5**:
   - **NAVIGATE mode** (phone back camera): Live preview renders, YOLOv8n detections and bounding-box overlays appear, spoken alerts fire normally without lag or crashes, and switching away to `NAVIGATION` / `SOS` / Home releases the camera cleanly.
   - **READ / CURRENCY / PEOPLE / Saved People Enrollment**: Each mode activates, processes frames / captures pages / enrolls faces via the preserved legacy path without regressions.
   - **Camera Test (`CameraTestScreen`)**: Open from Home (debug build), toggle **Phone camera (Back)** with **Test object detection: On** to confirm `YoloFrameAnalyzer` works through `VisionFrame`, and verify **USB webcam (Direct UVC)** preview diagnostics remain intact when an OTG webcam is attached.
6. Optionally run unit tests from Android Studio's Gradle/Test runner (`app/src/test/`) to confirm `ObjectDetectorTest`, `CameraControllerTest`, and `EnrollmentFrameDeliveryTest` pass.

---

## 11. Git Diff Summary

### Phase 2A Tracked File Diff (`git diff --stat` on Phase 2A files)
- `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` | 18 changes (`+9/-9` approx., migrated `FrameAnalyzer` -> `VisionFrameAnalyzer`)
- `app/src/main/java/com/bibin/visioneye/camera/CameraController.kt` | +2 lines (`setVisionFrameAnalyzer` contract)
- `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | 25 changes (`+20/-5`, source tracking + `setVisionFrameAnalyzer` wiring)
- `app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt` | 161 changes (`+120/-41`, `VisionFrameAnalyzer` + `CameraXFrameAdapter` + `dispatchFrame` integration)
- **Phase 2A tracked total**: 4 files changed, 159 insertions(+), 47 deletions(-)

### Phase 2A Untracked New Files
- `app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt`
- `app/src/main/java/com/bibin/visioneye/camera/frame/CameraXFrameAdapter.kt`
- `docs/PHASE_2A_FRAME_ARCHITECTURE_REPORT.md`

### Cumulative Local Working Tree (Phase 1 + Phase 2A)
- 31 tracked files changed (212 insertions, 201 deletions, including 2 deleted template test files from Phase 1), plus `app/src/main/java/com/bibin/visioneye/camera/frame/` and `docs/` untracked. All changes remain local and uncommitted on `main`.
