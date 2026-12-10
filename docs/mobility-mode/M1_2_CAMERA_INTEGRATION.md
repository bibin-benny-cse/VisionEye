# VisionEye — M1.2: Production External Webcam Integration

> [!IMPORTANT]
> **Safety Boundary**: VisionEye is a **secondary assistive prototype** intended to complement a white cane or guide dog. It never claims a path or road is clear or obstacle-free, does not provide calibrated metric distance estimates, and never suppresses `SOS` emergency alerts.

> [!WARNING]
> **Superseded Controls (M1.1R-A)**: The Obstacle-mode camera selectors, per-mode source preferences (`MobilityCameraPreferences`), UI resolution presets, `"Use phone camera"` fallback button, and `MobilitySessionCoordinator` documented below were **superseded in M1.1R-A** by the global Home camera switch, `GlobalCameraPreferences`, and [CameraSessionCoordinator](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/CameraSessionCoordinator.kt). See [M1_1_REDESIGN.md](file:///c:/Users/benny/College/VisionEye/docs/mobility-mode/M1_1_REDESIGN.md). Core Direct UVC integration, lock ordering, speech safety, and release build packaging remain active.

---

## 1. Centralized Camera Ownership Architecture

Before M1.2, [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) instantiated its own `DirectUvcBridge` inside Compose and wired frame consumers manually. In M1.2, single-source ownership is centralized into application-scoped **[CameraManager](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt)** backed by **[MobilitySessionCoordinator](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/MobilitySessionCoordinator.kt)**:

- **One `DirectUvcBridge` singleton** ([AndroidUvcPreviewBackend](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt) in `src/main`), created with `applicationContext` and safely detaching closed preview `View` instances via `detachPreviewView(view)`.
- **One `UsbDiagnosticsMonitor`**, owned by `CameraManager`, shared between normal `NAVIGATE` mode and developer diagnostics.
- **One shared `YoloV8Detector` & `YoloFrameAnalyzer`**, consuming `CameraFrame`s from either Phone CameraX (`CameraXFrameAdapter`) or External USB Webcam (`UvcCameraFrame`) through `analysisGeneration`.
- **UI as thin observer**: [CameraAssistanceScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt) and [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) observe StateFlows (`mobilityCameraState`, `uvcState`, `perceptionHealth`, `yoloState`) and issue intents only.

---

## 2. Mobility Source Selection & Persistence

- Implemented via [MobilityCameraPreferences.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/MobilityCameraPreferences.kt) (`SharedPreferencesMobilityCameraPreferencesRepository`, `Context.MODE_PRIVATE`).
- **Default**: Existing and new installations default to `PHONE_CAMERA` (`CameraSelector.DEFAULT_BACK_CAMERA`) and `640x480` conservative UVC resolution.
- **Scope**: Preference applies exclusively to Mobility Assistance (`VisionMode.NAVIGATE`). Non-mobility modes (`READ`, `CURRENCY`, `PEOPLE`) remain CameraX-only.
- **Disconnect Resilience**: Unplugging an external USB webcam marks `MobilityCameraStatus.UNAVAILABLE` and `PerceptionHealthState.UNAVAILABLE` while preserving the saved `USB_WEBCAM` preference. No temporary OS device-node path (`/dev/bus/usb/...`) is persisted.
- **Explicit Fallback**: Users can explicitly tap **Use phone camera** (or say `"Use phone camera"`). VisionEye never silently falls back to the phone camera.

---

## 3. Source-Switch & Lifecycle State Order

`MobilitySessionCoordinator.selectMobilityCameraSource(source)` enforces a strict serialized transition:

1. Persist the newly selected `MobilityCameraSourcePreference`.
2. Advance `analysisGeneration` in inactive state (`reEnable = false`), clear `DecisionEngine` tracking and `YoloDebugState.detections`, and cancel obsolete `SpeechSource.OBSTACLE` (outside `commitLock`, excluding the new generation session ID).
3. Detach Direct UVC `frameConsumer` and CameraX `FrameAnalysisDispatcher` analyzers; stop `LatestFrameAnalysisRunner` (`enable = false`).
4. Release the previous acquisition backend completely (`directUvcBridge.stopPreview()` and/or `releaseCurrentBindingsOnly()`).
5. Recover any transient `DetectorState.InferenceError` (`objectDetector.recoverFromTransientError()`).
6. Attach and open the newly selected backend (`bindCameraInternal` for `PHONE_CAMERA`, or `directUvcBridge.startPreview(...)` for `USB_WEBCAM`).
7. Transition `PerceptionHealthState` to `OPERATIONAL` only after fresh valid frames and valid YOLO inference commit in the new generation.

### Pause, Resume, Backgrounding & USB Permission Dialogs
- **Pause (`pauseMobilityAssistance`)**: Releases active CameraX / Direct UVC acquisition, stops frame admission, clears detections/overlays, sets `generationActive = false`, and cancels obsolete obstacle speech. `YoloFrameAnalyzer.reset()` preserves paused state (`reEnable = generationActive.get()`).
- **Resume (`resumeMobilityAssistance`)**: Clears paused flag, recovers transient errors, re-verifies connection/permissions, and opens a fresh generation waiting for valid inference.
- **Activity Lifecycle**: `CameraAssistanceScreen` pauses acquisition on **`Lifecycle.Event.ON_STOP`** (true backgrounding/screen-off) rather than `ON_PAUSE`, and skips auto-pause while `UvcSessionState.WAITING_USB_PERMISSION` is displayed so system USB permission dialogs do not abort connection setup. Resumes cleanly on `ON_START`.

---

## 4. Disconnect, Reconnect & Audio Feedback

- When `USB_WEBCAM` detaches or stalls during active assistance:
  - Inference and frame delivery halt immediately, overlays and queued buffers clear, and obsolete `SpeechSource.OBSTACLE` alerts stop.
  - Emits `"USB camera disconnected. Obstacle detection unavailable."` **once** per disconnect episode at `SpeechSource.SYSTEM` (`SpeechPriority.HIGH`, `PREEMPT_LOWER`) — preserving any `SpeechPriority.IMMEDIATE_SAFETY` / `SOS` speech.
- When reconnected & retried (`retryMobilityCamera()`):
  - Emits `"USB camera connected. Obstacle detection active."` **only after** the first valid YOLO inference commits in the new generation.

---

## 5. Preview Mapping & Accessibility (`NAVIGATE`)

- **Direct UVC Preview**: Aspect-preserving `FIT_CENTER` (`PreviewScaleMode.FIT_CENTER`, `preserveSourceAspect = true`, `isMirrored = false`, `0°` upright external webcam assumption; future wearable mounting orientation configuration remains pending). Preview is covered by an opaque status backdrop whenever paused or `!sessionState.isLiveVideoActive` so stale video frames never linger.
- **Accessible Controls**: High-contrast dark theme tokens, `>= 56dp` source radio options (`Phone camera` / `USB webcam`), optional dynamic `640x480` vs `1280x720` toggle only when device supports multiple presets, primary **Pause/Resume assistance**, **Allow USB webcam permission**, **Retry USB webcam**, and **Use phone camera**, pinned inside a non-overlapping bottom-weighted scrollable panel with TalkBack roles/headings and polite status announcements (no technical FPS/ms metrics on the normal user screen).

---

## 6. M1.1 Review Fixes Included in M1.2

1. Aligned `DefaultSpeechEventArbitrator` initial generation (`1L`) with `YoloFrameAnalyzer` (`1L`) so first-frame speech is never silently dropped before a reset.
2. Serialized `YoloFrameAnalyzer.invalidateGeneration` with `transitionLock` so `generationActive` becomes `true` **after** obsolete speech cancellation finishes, and added `SpeechController.stopForSourceExcludingSession(...)` so delayed stops never kill a newly activated generation.
3. Fixed `YoloFrameAnalyzer.reset()` to preserve `generationActive.get()` instead of re-enabling paused sessions.
4. Added `500ms` active-session health refresh ticker inside `CameraManager` so `PerceptionHealth` transitions to `STALE` even when camera callbacks cease completely.
5. Added `ObjectDetector.recoverFromTransientError()` so an isolated error on one camera source does not permanently block a switched source.

---

## 7. Debug & Release Build Compatibility

- Promoted `com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0` and explicit compile-classpath `libuvc:3.6.0` from `debugImplementation` to `implementation` in [app/build.gradle.kts](file:///c:/Users/benny/College/VisionEye/app/build.gradle.kts), and moved `AndroidUvcPreviewBackend.kt` into `src/main` (removing conflicting debug/release stubs).
- Added [app/proguard-rules.pro](file:///c:/Users/benny/College/VisionEye/app/proguard-rules.pro) keep rules for JNI native callbacks (`com.jiangdg.**`, `com.serenegiant.**`).
- Updated [app/src/main/AndroidManifest.xml](file:///c:/Users/benny/College/VisionEye/app/src/main/AndroidManifest.xml) with `tools:replace="android:required"` on `<uses-feature android:name="android.hardware.usb.host" android:required="false" />` so release manifest merging keeps USB host optional.
- Kept webcam microphone disabled via `CameraRequest.AudioSource.NONE`.
- **Cached Binary & Licensing Audit**:
  - Verified native libraries (`libnativelib.so`, `libUVCCamera.so`, `libjpeg-turbo313.so`, `libusb100.so`, `libuvc.so`) ship `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`, with all `arm64-v8a` ELF `PT_LOAD` segments 16 KB aligned (`p_align = 0x4000`).
  - Upstream `libausbc`/`libuvc` are Apache-2.0 licensed while bundled dynamic `libusb100.so` is LGPL-2.1 and `libjpeg-turbo` uses IJG/BSD-3/zlib notices (verify open-source attribution notices before external distribution).

---

## 8. Manual Acceptance Test Plan (Android Studio + POCO F5)

1. Sync Gradle and run unit tests & both debug and release builds:
   ```powershell
   .\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease --stacktrace
   ```
2. Install on POCO F5 (without OTG attached): open **Obstacle Detection** -> verify default **Phone camera** works normally with live boxes & warnings.
3. Switch to **USB webcam** without plugging OTG -> verify unavailable message and explicit **Use phone camera** + **Retry USB webcam** actions without silent fallback.
4. Plug USB OTG webcam (`VID 0x4C4A / PID 0x4A55`) -> accept USB permission dialog -> verify live UVC preview (`640x480` conservative default, optional `720p HD`), aligned `FIT_CENTER` boxes, and obstacle alerts.
5. Force-close & relaunch app -> open **Obstacle Detection** -> verify **USB webcam** preference persisted.
6. Test **Pause/Resume assistance**, physical USB unplug mid-inference (single disconnect announcement + immediate overlay removal + **Retry** recovery), mode switch to **Read Text** / **Identify Money** (phone CameraX untouched), and **Help → Camera Test** exit (preference preserved).
