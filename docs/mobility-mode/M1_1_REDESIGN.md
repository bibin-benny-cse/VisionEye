# VisionEye — M1.1R-A: Global Camera Architecture, Home Camera Switch & UI Simplification

> [!IMPORTANT]
> **Safety & Assistive Boundary**: VisionEye is an **assistive prototype** designed to complement traditional primary mobility aids such as a white cane or guide dog. It is **not** a replacement for a cane or guide dog, must never claim `"Path clear"`, `"safe"`, or calibrated metric distance, and always preserves Emergency SOS alerts regardless of camera lifecycle transitions.

---

## 1. Supersession of M1.1/M1.2 Mode-Specific Camera Selection

In M1.2, camera selection (`PHONE_CAMERA` vs `USB_WEBCAM`), multi-webcam selection, resolution controls, and phone-fallback buttons lived inside `VisionMode.NAVIGATE` (`CameraAssistanceScreen`) and were owned by `MobilitySessionCoordinator` + `MobilityCameraPreferencesRepository`.

**M1.1R-A replaces that design globally across VisionEye**:
- Camera preference is now an **application-wide global setting** ([GlobalCameraPreferences.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/GlobalCameraPreferences.kt)) switched directly from the **Home screen header**.
- [CameraSessionCoordinator](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/CameraSessionCoordinator.kt) supersedes `MobilitySessionCoordinator` as the single authoritative coordinator inside [CameraManager](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt).
- Individual assistance mode screens contain **zero** camera-source selectors, webcam pickers, resolution selectors, phone-fallback buttons, or technical FPS/latency metrics.

---

## 2. Target Architecture

```
Home Header Camera Switch (Phone ↔ USB)
  → GlobalCameraPreferencesRepository (GlobalCameraSource)
    → CameraSessionCoordinator (single active source & consumer owner)
      ├─► Phone CameraX Backend (CameraSelector.DEFAULT_BACK_CAMERA)
      └─► Direct UVC Backend (AndroidUvcPreviewBackend, AudioSource.NONE)
            │
            ▼
      Shared CameraFrame Pipeline (CameraXFrameAdapter / UvcCameraFrame)
            │
            ▼
      ActiveCameraConsumer Analyzer (OBSTACLE_DETECTION, READ_TEXT, CURRENCY, PEOPLE, FACE_ENROLLMENT)
            │
            ▼
      Centralized SpeechController (mode/system speech & generation-scoped obstacle arbitration)
```

---

## 3. Global Camera Preference Model & Migration

- **Source Enum**: `GlobalCameraSource` (`PHONE_CAMERA`, `USB_WEBCAM`) in [GlobalCameraPreferences.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/GlobalCameraPreferences.kt).
- **Selected vs Active Separation**: `GlobalCameraState.selectedSource` is strictly separated from `GlobalCameraState.activeSource`. Unplugging the USB webcam transitions `lifecycleState` to `UNAVAILABLE` (`activeSource = null`) while **retaining** `USB_WEBCAM` as the user's global choice.
- **No Silent Fallback**: VisionEye never silently opens `PHONE_CAMERA` when `USB_WEBCAM` is selected.
- **No Ephemeral Path Persistence**: Only the source enum key (`phone_camera` / `usb_webcam`) is stored in `SharedPreferences` (`visioneye_global_camera_prefs`). Temporary OS USB device nodes (`/dev/bus/usb/...`) are never persisted.
- **One-Time Legacy Migration**: `SharedPreferencesGlobalCameraPreferencesRepository` performs an idempotent migration on initialization from `visioneye_mobility_camera_prefs` (`preferred_mobility_source`), carries forward `usb_webcam` if global prefs have not been set, and clears legacy keys so stale preferences cannot reappear.

---

## 4. Home Screen Camera Switch Design & Help Access

- **Header Replacement**: [MainScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/MainScreen.kt) preserves the Home dashboard structure (`Speak a command`, 5 assistance modes, `Saved People`, persistent `Emergency SOS`), replacing **only** the top-right `Help` button with the global camera-switch control.
- **Visual & Accessibility Encoding**:
  - Phone selected: Phone vector icon ([VisionIconType.PHONE_CAMERA](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/components/VisionIcons.kt)), `"Phone"` label, `contentDescription = "Phone camera selected. Switch to USB webcam."`
  - USB selected (connected): Webcam vector icon ([VisionIconType.USB_WEBCAM](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/components/VisionIcons.kt)), elevated border highlight, `"USB"` label, `contentDescription = "USB webcam selected, camera connected. Switch to phone camera."`
  - USB selected (not connected): `contentDescription = "USB webcam selected, camera not connected. Switch to phone camera."`
- **No Home Camera Acquisition**: Home only runs lightweight USB host attachment monitoring (`startHomeUsbMonitoring()` / `stopHomeUsbMonitoring()`) via [VisionEyeApp.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/VisionEyeApp.kt); it never opens CameraX, Direct UVC streaming, or ML inference.
- **Preserved Debug Access to Help & Camera Test**: In `BuildConfig.DEBUG` builds, tapping the `"VisionEye"` Home header title **5 times** opens `VisionHelpDialog`, preserving access to instructions and **Camera Test** without adding another visible button to Home.
- **Toggle Speech**: Toggling speaks one concise `SpeechPriority.HIGH` `PREEMPT_LOWER` system announcement (`"Phone camera selected."`, `"USB webcam selected."`, or `"USB webcam selected. Camera not connected."`).

---

## 5. Active Camera Consumers & Feature Compatibility Matrix

Defined in [ActiveCameraConsumer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/ActiveCameraConsumer.kt):

| Consumer / Feature | Requires Camera | Phone Camera (`CameraX`) | USB Webcam (`Direct UVC`) | Behavior When `USB_WEBCAM` Selected |
| :--- | :---: | :---: | :---: | :--- |
| `OBSTACLE_DETECTION` (`NAVIGATE`) | Yes | Supported | **Supported** | Opens Direct UVC with automatic `640x480` preference and shared `YoloFrameAnalyzer` |
| `READ_TEXT` (`READ`) | Yes | Supported | Not yet migrated (M1.1R-B) | Shows `"This mode does not support the selected camera yet. Return Home to use the phone camera."` + `Return Home`; never opens Phone CameraX |
| `CURRENCY_RECOGNITION` (`CURRENCY`) | Yes | Supported | Not yet migrated (M1.1R-B) | Same strict non-fallback unsupported screen + `Return Home` |
| `PEOPLE_RECOGNITION` (`PEOPLE`) | Yes | Supported | Not yet migrated (M1.1R-B) | Same strict non-fallback unsupported screen + `Return Home` |
| `FACE_ENROLLMENT` (Enroll Person) | Yes | Supported | Not yet migrated (M1.1R-B) | [EnrollPersonScreen](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/EnrollPersonScreen.kt) shows the same unsupported screen before capture; never silently falls back |
| `DEVELOPER_DIAGNOSTICS` (Camera Test) | Debug-only | Temporary override | Temporary override | Explicitly tests either backend via isolated `diagnosticOverrideSource` without mutating global preference |
| Home / Saved People / GPS Navigation / SOS | No | Releases camera | Releases camera | Releases any active acquisition on entry; `SOS` alerts remain untouched |

---

## 6. Internal UVC Automatic Resolution Selection Policy

User-facing resolution buttons have been removed from normal assistance modes. Instead, `UvcAutomaticResolutionPolicy.resolveForConsumer(...)` selects an appropriate resolution automatically:

- **Provisional policy limits**:
  - `OBSTACLE_DETECTION`, `PEOPLE_RECOGNITION`: prefers `640x480` first for responsive latency, falling back conservatively only within hardware-reported resolutions.
  - `READ_TEXT`, `CURRENCY_RECOGNITION`, `FACE_ENROLLMENT`: prefers `1280x720` when supported for fine print/denomination/face detail.
- **Strict Hardware Grounding**: Only requests resolutions reported by `UvcDiagnosticState.supportedResolutions` (never hardcodes device VID/PID or unsupported 1080p presets; defaults conservatively to `640x480` before discovery).

---

## 7. Single-Session Ownership, Concurrency & Lifecycle

- **Strict Mutual Exclusion**: `CameraSessionCoordinator` serializes all consumer transitions under `lifecycleLock`: invalidating `analysisGeneration`, clearing Direct UVC consumer & stopping UVC preview, clearing `FrameAnalysisDispatcher`, unbinding CameraX, recovering transient detector errors, and then starting only the single required backend.
- **Unified Background / Permission Lifecycle**:
  - `ON_STOP` invokes `handleAppBackgroundStop()`, releasing active hardware while preserving `isPausedByUser` and **ignoring** transient background transitions during `UvcSessionState.WAITING_USB_PERMISSION` (system USB grant dialog).
  - `ON_START` invokes `handleAppForegroundStart()`, restoring acquisition only if `!isPausedByUser`.
- **Developer Diagnostics Isolation**: [CameraTestScreen](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt) retains manual USB diagnostics, CameraX/UVC overrides, resolution tests, and report export via `setDiagnosticSessionFlags`, leaving `GlobalCameraPreferencesRepository` unchanged and re-applying `NONE` on exit.

---

## 8. Simplified Assistance Screen UI & Voice Action Cleanup

- **Obstacle Detection UI**: Shows live detection summary / simple user status (`Starting camera`, `Waiting for camera`, `Waiting for permission`, `Camera unavailable`, `Assistance paused`, `Unable to process image`), primary **Pause / Resume assistance**, optional conditional **Allow permission** / **Retry camera**, visual bounding-box toggle, and `VisionHomeAndVoiceBar`.
- **Camera Test UI**: Retains detailed perception telemetry, multi-source test overrides, resolution test selection, and raw USB/Camera2/CameraX diagnostic export.
- **Voice Actions ([ScreenVoiceActions.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/voice/ScreenVoiceActions.kt))**: Removed `Use phone camera` / `Use USB webcam` per-mode Obstacle Detection commands (`camera_mobility_phone`, `camera_mobility_usb`); updated `Status`, `Pause assistance`, `Resume assistance`, and `Retry camera` to operate on `globalCameraState`.

---

## 9. Preserved Hardware & Speech Foundations + M1.1R-B Readiness

- **Preserved Baseline**: Maintains M1.1 generation-safe `YoloFrameAnalyzer`, `commitLock` / lock hierarchy, packed NV21/RGBA buffer validation, `AudioSource.NONE` UVC policy, debug/release `libausbc`/`libuvc` main integration, and centralized `SpeechController` priority & SOS preservation.
- **M1.1R-B Next Slice Readiness**: Because `READ_TEXT`, `CURRENCY_RECOGNITION`, `PEOPLE_RECOGNITION`, and `FACE_ENROLLMENT` now route through `ActiveCameraConsumer` and `CameraSessionCoordinator` with explicit `supportsDirectUvc` flags, migrating those remaining consumers onto shared `CameraFrame` in **M1.1R-B** will only require flipping each consumer's Direct UVC frame path and `supportsDirectUvc = true`—without altering global UI or preference architecture.

---

## 10. Verification & Pending Validation

- **JVM Unit Tests**: Added [GlobalCameraArchitectureTest.kt](file:///c:/Users/benny/College/VisionEye/app/src/test/java/com/bibin/visioneye/camera/GlobalCameraArchitectureTest.kt) (superseding `MobilityCameraIntegrationTest.kt`) covering global preference migration, Home toggle semantics, non-fallback enforcement for unmigrated USB consumers, Phone/USB mutual exclusion, automatic UVC resolution selection, pause/backgrounding, disconnect/reconnect speech, diagnostic isolation, and SOS preservation.
- **Compose UI Accessibility Tests**: Updated [MainScreenAccessibilityTest.kt](file:///c:/Users/benny/College/VisionEye/app/src/androidTest/java/com/bibin/visioneye/ui/MainScreenAccessibilityTest.kt) for the Home camera-switch button and debug 5-tap Help dialog trigger at 2.0x font scale.
- **Physical Device & Build Status**: **Compilation, Gradle test execution, APK builds, and physical POCO F5 validation remain pending** (not executed by the agent per project workflow rules).
