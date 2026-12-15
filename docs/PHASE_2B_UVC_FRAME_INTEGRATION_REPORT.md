# VisionEye — Phase 2B: Direct UVC Frame Adapter & Dispatcher Integration Report

> [!NOTE]
> **Verification & Hardware Testing Status**: Per Phase 2B rules, no Gradle builds, unit test suites, instrumentation tests, or emulator tests were executed. All compilation, **POCO F5** + **EMEET SmartCam C950** streaming behavior, USB audio/microphone support, and simultaneous Bluetooth earbud behavior remain **unverified on physical hardware** until tested manually by the project owner in Android Studio.
>
> **Safety Boundary**: VisionEye is an **assistive prototype**, not a replacement for a white cane or guide dog. Direct UVC YOLO object detection, spoken obstacle alerts, and safety decisions remain disabled in Phase 2B.

---

## 1. Existing UVC Callback Behavior (Source-Code Inspection)

From inspecting [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt), [DirectUvcContract.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt), and the cached `com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0` AAR entries:

- `AndroidUvcPreviewBackend` configures `CameraRequest.Builder()` with `RenderMode.NORMAL`, `RotateType.ANGLE_0`, `AudioSource.NONE`, `PreviewFormat.FORMAT_MJPEG`, `setRawPreviewData(true)`, `setCaptureRawImage(false)`, and default requested resolution `640 × 480` (`UvcRequestedResolution.VGA_640X480`).
- `CameraUVC` delivers frames through `IPreviewDataCallBack.onPreviewData(data: ByteArray?, width: Int, height: Int, format: IPreviewDataCallBack.DataFormat)`.
- `IPreviewDataCallBack.DataFormat` defines two formats: `NV21` and `RGBA`.
- **Source-code inspection vs. hardware verification**: `libausbc` documentation and `CameraRequest.RenderMode.NORMAL` indicate decoded callback delivery in `NV21`, while `RenderMode.OPENGL` / alternate paths may emit `RGBA`. Actual codec negotiation (`MJPEG` vs. `YUY2`/`YUYV` fallback), callback `DataFormat`, and frame rate on the **POCO F5 + EMEET SmartCam C950** have **not yet been verified on physical hardware**.

---

## 2. Callback Format and Ownership Assumptions

1. **No Implicit NV21 Assumption**: Even when `CameraRequest` requests `FORMAT_MJPEG`, `UvcFrameAdapter` validates `format == UvcRawPixelFormat.NV21` explicitly rather than assuming `NV21`. Non-NV21 callbacks (including `RGBA`) are rejected safely before copying any bytes, and the decoded format + rejection reason are surfaced in diagnostics.
2. **Tightly Packed NV21 Validation**: For `NV21`, `UvcFrameAdapter` requires `width > 0`, `height > 0`, even dimensions (`width % 2 == 0 && height % 2 == 0`), non-null/non-empty `data`, and exact length `data.size == (width * height * 3) / 2`.
3. **Callback Buffer Ownership**: Because `libausbc` / `libuvc` invokes `onPreviewData` on a native/camera callback thread and may reuse or overwrite `data` after `onPreviewData` returns, `UvcFrameAdapter` copies `data.copyOf()` **only after** all format, dimension, and length checks pass.
4. **Rotation Assumption**: `CameraRequest` uses `RotateType.ANGLE_0` and `UvcFrameAdapter` defaults `rotationDegrees = 0` (explicitly recorded on `VisionFrame.rotationDegrees`). Physical upright orientation of the EMEET SmartCam C950 mounted on a chest/lanyard rig remains to be verified on the POCO F5.
5. **Zero Fake `ImageProxy` Objects**: UVC frames never fabricate or wrap CameraX `ImageProxy` instances.

---

## 3. New Adapter Architecture

- **[UvcFrameAdapter.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/UvcFrameAdapter.kt)** (`main` source set):
  - `UvcRawPixelFormat` (`NV21`, `RGBA`, `UNKNOWN`): isolates `main` from debug-only `com.jiangdg.ausbc.*` types.
  - `UvcFrameAdaptationResult` (`Accepted(frame: VisionFrame)` | `Rejected(reason: String)`).
  - `UvcVisionFrame` (`VisionFrame`): holds exclusive ownership of the copied `ByteArray`, sets `source = VisionFrameSource.DIRECT_UVC`, `format = VisionPixelFormat.NV21`, `rotationDegrees`, and monotonic `SystemClock.elapsedRealtimeNanos()` timestamp. Exposes `VisionFrameData.Nv21(bytes, rowStride = width)` via `readData()`, and provides lazy on-demand `toBitmap()` (direct ITU-R BT.601 integer conversion without JPEG encode/decode) only if explicitly requested.
  - `UvcFrameAdapter.adapt(...)`: validates format, dimensions, evenness, buffer non-null/non-empty, and expected byte count before copying.
- **[DiagnosticFrameConsumer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/DiagnosticFrameConsumer.kt)** (`main` source set):
  - Implements `VisionFrameAnalyzer`. Reads frame metadata and `readData()` payload size without allocating `Bitmap`s, running YOLO, or speaking alerts, emitting `DiagnosticFrameSummary`.

---

## 4. `VisionFrame` Ownership and Release Rules

1. **Adapter-to-Mailbox Ownership**: On `UvcFrameAdaptationResult.Accepted(frame)`, `UvcVisionFrame` owns its `ByteArray` copy exclusively.
2. **Single-Slot Replacement Release**: When a newer frame arrives in `pendingFrameSlot` before the worker drains the previous one, `pendingFrameSlot.getAndSet(newPending)` immediately calls `replaced.frame.close()` and increments `rejectedOrDroppedFrameCount`.
3. **Sink Ownership Transfer**: `DirectUvcFrameSink.onFrame(frame)` transfers ownership to `FrameAnalysisDispatcher.dispatchFrame(frame)`, which invokes `VisionFrameAnalyzer.analyze(frame)` and unconditionally calls `frame.close()` in `finally`. As a secondary safety net, the UVC worker loop also calls `pending.frame.close()` in `finally` (safe because `close()` is idempotent via `AtomicBoolean`).
4. **Post-Release Protection**: Calling `readData()` or `toBitmap()` on `UvcVisionFrame` after `close()` throws `IllegalStateException("VisionFrame has already been released.")`, and `close()` clears the internal `ByteArray` reference for GC reclamation.

---

## 5. Dispatcher Integration

- **[DirectUvcContract.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt)**:
  - Added `UvcFrameDeliveryState`, `DirectUvcFrameSink`, extended `UvcFrameMetadata` fields, `DirectUvcBridge.setFrameSink(sink: DirectUvcFrameSink?)`, and updated `formatDiagnosticReportSection()`.
- **[FrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt)**:
  - Added `source: VisionFrameSource?` and `sourceId: String?` to `FrameAnalysisDiagnostics`.
  - Updated `FrameAnalysisDispatcher.dispatchFrame(frame)` to reject already-released frames, update active source metadata, throttle via `FrameScheduler`, execute registered `VisionFrameAnalyzer`s, update `FrameAnalysisDiagnostics`, and close `frame` in `finally`.
- **[CameraController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraController.kt)** & **[CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt)**:
  - Added `diagnosticFrameSummary`, `startDirectUvcFrameDiagnostics(bridge)`, and `stopDirectUvcFrameDiagnostics(bridge)`.
  - `CameraManager.startDirectUvcFrameDiagnostics` unbinds CameraX (`releaseCurrentBindingsOnly()`), resets scheduler/diagnostics, registers **only** `DiagnosticFrameConsumer` (never `yoloAnalyzer`), sets `VisionFrameSource.DIRECT_UVC`, and attaches `bridge.setFrameSink { frame -> frameDispatcher.dispatchFrame(frame) }`.
  - Added an explicit `diagnosticSource != CameraSourceType.DIRECT_UVC` guard in `onFirstDiagnosticOrSessionFrameArrived()`.
- **Release Variant**: [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt) implements `override fun setFrameSink(sink: DirectUvcFrameSink?) = Unit` with zero USB resource acquisition.

---

## 6. Threading and Backpressure Strategy

- **Callback Thread Isolation**: `IPreviewDataCallBack.onPreviewData` only performs validation, one defensive `ByteArray` copy for accepted NV21 frames, atomic slot insertion, and coalesced executor wake-up (`drainScheduled: AtomicBoolean`). It never blocks on downstream analysis or `Bitmap` creation.
- **Bounded Latest-Frame Retention (`capacity = 1`)**: `pendingFrameSlot: AtomicReference<PendingUvcFrame?>` retains at most 1 unconsumed frame; older unconsumed frames are immediately replaced and closed.
- **Dedicated Background Executor**: `VisionEye-UvcFrameDelivery` (single-thread `ExecutorService`, priority `NORM_PRIORITY - 1`) drains `pendingFrameSlot` and invokes `FrameAnalysisDispatcher.dispatchFrame(frame)`, which applies `FrameScheduler` (~5 FPS throttling) and runs `DiagnosticFrameConsumer`.

---

## 7. Session Isolation and Disconnect Handling

- **Mutual Exclusion (CameraX vs. Direct UVC)**: Starting Direct UVC diagnostics calls `releaseCurrentBindingsOnly()` (stopping CameraX); starting CameraX preview (`startDiagnosticPreview`, `bindCameraInternal`, `stopDiagnosticMonitoring`) calls `stopDirectUvcFrameDiagnostics()` / `setFrameSink(null)`. Neither pipeline can simultaneously own an active frame session.
- **Session Generation Token**: `activeSessionGeneration: AtomicLong` increments on preview start, resolution change, preview stop, `onDetachDec`, `onDisConnectDec`, `onCancelDev`, `onSurfaceTextureDestroyed`, `stopMonitoring`, and `setFrameSink(null)`. Stale frames from a prior generation are closed and dropped before reaching `FrameAnalysisDispatcher`.
- **Lifecycle & Backgrounding**: `CameraTestScreen` observes `Lifecycle.Event.ON_STOP` to stop active preview and detach `DirectUvcFrameSink`, releasing pending frames when backgrounded, and cleans up in `exitScreen()` / `onDispose`.
- **No Silent Fallback**: Direct UVC failures or disconnects report `ERROR` / `DISCONNECTED` and never silently bind `DEFAULT_BACK_CAMERA`.

---

## 8. Added Diagnostic Metrics

Displayed in [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) (under `CameraSourceType.DIRECT_UVC`) and exported via **Copy diagnostic report**:
- Selected camera source & active camera source (`frameDiagnostics.source`)
- USB webcam product name & USB permission state
- UVC connection state & frame delivery session state (`UvcFrameDeliveryState`)
- Negotiated resolution, transport format (`MJPEG`/`YUYV`/`Unknown`), and decoded callback format (`NV21`/`RGBA`)
- Raw UVC callback count (`rawCallbackCount`) vs. valid `VisionFrame` count (`validVisionFrameCount`)
- Dispatcher-received frame count & diagnostic consumer-processed frame count
- Dropped / rejected frame counts (both UVC adapter/delivery and dispatcher)
- Frame age (`frameAgeMs`), actual received FPS (UVC callback FPS & dispatcher FPS), and latest frame-processing error

---

## 9. Modified and Newly Created Files

### Newly Created Files (Phase 2B — 3 files)
1. [UvcFrameAdapter.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/UvcFrameAdapter.kt)
2. [DiagnosticFrameConsumer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/DiagnosticFrameConsumer.kt)
3. [PHASE_2B_UVC_FRAME_INTEGRATION_REPORT.md](file:///c:/Users/benny/College/VisionEye/docs/PHASE_2B_UVC_FRAME_INTEGRATION_REPORT.md)

### Modified Files (Phase 2B — 8 files)
1. [VisionFrame.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/frame/VisionFrame.kt) — added `displayName` to `VisionFrameSource`.
2. [DirectUvcContract.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt) — added `UvcFrameDeliveryState`, `DirectUvcFrameSink`, diagnostic metadata fields, `setFrameSink`, and expanded diagnostic report export.
3. [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt) — integrated `UvcFrameAdapter`, single-slot latest-frame handoff, `VisionEye-UvcFrameDelivery` executor, session generation checks, and diagnostic counters.
4. [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt) — added no-op `setFrameSink`.
5. [FrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt) — added `source`/`sourceId` tracking to `FrameAnalysisDiagnostics` and released-frame guard in `dispatchFrame`.
6. [CameraController.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraController.kt) — added `diagnosticFrameSummary`, `startDirectUvcFrameDiagnostics`, and `stopDirectUvcFrameDiagnostics`.
7. [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) — wired `DiagnosticFrameConsumer` and `DirectUvcBridge` to `FrameAnalysisDispatcher` with CameraX mutual exclusion.
8. [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) — wired UVC frame diagnostics, `ON_STOP` background cleanup, and expanded Direct UVC diagnostic metrics UI.

*(Note: `AGENTS.md` was already updated with the confirmed EMEET SmartCam C950 + POCO F5 hardware configuration prior to Phase 2B.)*

---

## 10. Known Limitations

1. **Direct UVC YOLO/AI Inference Disabled**: Only `DiagnosticFrameConsumer` is wired to Direct UVC in Phase 2B; `NAVIGATE`, `READ`, `CURRENCY`, and `PEOPLE` production modes remain on CameraX `DEFAULT_BACK_CAMERA`.
2. **Tightly Packed NV21 Only**: `UvcFrameAdapter` accepts tightly packed `NV21` (`width * height * 3 / 2`) and rejects `RGBA` or stride-padded buffers with explicit diagnostics. If physical testing on the POCO F5 shows `CameraUVC` delivering `RGBA` or padded strides, Phase 2C can add an explicit adapter path after observing actual metrics.
3. **MJPEG Initial Request Only**: `AndroidUvcPreviewBackend` currently requests `CameraRequest.PreviewFormat.FORMAT_MJPEG` without an automatic `FORMAT_YUYV` retry fallback yet.
4. **Debug-Only UVC Capability**: `libausbc`/`libuvc` remain `debugImplementation` only; release builds intentionally expose the no-op stub.
5. **USB Audio / Bluetooth Unimplemented**: Microphone capture over USB and Bluetooth routing were not modified or tested.

---

## 11. Potential Compilation and Runtime Risks

1. **Unverified Compilation**: Neither `debug` nor `release` variants nor unit/UI tests have been compiled in Android Studio.
2. **Thread Contention / `ByteArray.copyOf()` Allocation Rate**: At 30 FPS (`640 × 480` NV21 ≈ 460 KB/frame), `data.copyOf()` allocates ~13.8 MB/s in young-gen while UVC is streaming in `CameraTestScreen`. If profiling on the POCO F5 shows GC pressure, a 2-buffer pool can replace `copyOf()` in Phase 2C.
3. **`libausbc` `CameraUVC` Device Quirks on POCO F5**: Physical enumeration, USB permission prompts, `RenderMode.NORMAL` callback format (`NV21` vs. `RGBA`), and power draw (`5V, 500mA`) on the POCO F5 USB-C OTG port remain unverified until hardware testing.
4. **`FrameAnalysisDiagnostics.frameAgeMs`**: UVC frames use `SystemClock.elapsedRealtimeNanos()` at callback receipt, so `frameAgeMs` measures adapter-to-dispatcher latency rather than hardware shutter-to-app latency (since `libausbc` does not expose UVC PTS timestamps in `IPreviewDataCallBack`).

---

## 12. Manual Android Studio Validation Instructions

1. Open `C:\Users\benny\College\VisionEye` in **Android Studio** (Gradle JDK: Java 21 / Studio JBR).
2. Select `:app` **`debug`** Build Variant and run **Build → Make Project** (`Ctrl + F9`) to verify clean compilation.
3. Switch `:app` Build Variant to **`release`** and run **Build → Make Project** to confirm `ReleaseNoOpUvcBridge` compiles cleanly without debug UVC types, then switch back to **`debug`**.
4. Connect the **POCO F5** over ADB and launch **`debug`** (`Shift + F10`).
5. **Verify Phone Camera Unchanged**:
   - Open **Obstacle Detection (`NAVIGATE`)** and verify rear phone camera preview, YOLOv8n overlays, and spoken alerts work normally.
6. **Verify Direct UVC Diagnostics on EMEET SmartCam C950**:
   - Connect the **EMEET SmartCam C950** via USB-C OTG to the **POCO F5**.
   - Open **Camera Test** from the Home screen.
   - Select **USB webcam (Direct UVC)** (640 × 480 MJPEG preferred), grant USB permission if prompted, and tap **Start preview**.
   - Confirm:
     - Live preview renders from the webcam, and **Test object detection** remains disabled/Off with zero spoken obstacle alerts.
     - **Raw UVC callback count**, **Valid VisionFrame count**, **Dispatcher-received frame count**, and **Diagnostic consumer-processed count** increment, with **Active camera source** showing `USB webcam (Direct UVC)`.
     - **Transport format** and **Decoded callback format** match actual negotiated output (or show an explicit diagnostic rejection reason if `RGBA` / mismatched size is received).
   - Test **Stop camera**, **source switching** (Direct UVC ↔ Phone camera), **unplugging/replugging** the webcam mid-stream, and **backgrounding/reopening** the app.
   - Tap **Copy diagnostic report** and inspect the exported metrics.

---

## 13. Git Diff Summary

### Phase 2B Tracked File Diff (`git diff --stat` on Phase 2B modified files)
- `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt` | 256 changes (+239/-17)
- `app/src/main/java/com/bibin/visioneye/camera/CameraController.kt` | +9 lines
- `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | 111 changes (+106/-5 approx.)
- `app/src/main/java/com/bibin/visioneye/camera/FrameAnalyzer.kt` | 178 changes
- `app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt` | 43 changes (+40/-3)
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | 81 changes
- `app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt` | +1 line
- **Phase 2B tracked total**: 7 files modified (`594 insertions(+), 85 deletions(-)`), plus Phase 2A's `VisionFrame.kt` updated (+4/-4) and 3 new files (`UvcFrameAdapter.kt`, `DiagnosticFrameConsumer.kt`, `PHASE_2B_UVC_FRAME_INTEGRATION_REPORT.md`).

All Phase 1, Phase 2A, hardware doc, and Phase 2B changes remain local and uncommitted on `main`.
