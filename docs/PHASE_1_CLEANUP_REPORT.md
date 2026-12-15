# VisionEye — Phase 1 Cleanup & Architecture Preparation Report

> [!NOTE]
> **Verification Status**: Per Phase 1 rules, no automated Gradle builds, unit test suites, or emulator/device tests were executed. All compilation and runtime behavior remain **unverified** until the project owner builds and tests in Android Studio on the target **POCO F5**.
>
> **Safety Boundary**: VisionEye is an **assistive prototype**, not a replacement for a white cane or guide dog.

---

## 1. Repository Architecture Summary

VisionEye (`com.bibin.visioneye`) is a Kotlin + Jetpack Compose (Material 3) Android assistive application organized around a strict **mode-based architecture** (`VisionMode` + `ModeManager`), where `VisionEyeApplication` wires core singletons and registers `ModeChangeListener`s so only the active mode's pipeline runs:

- **`core/`** — `VisionMode` (`NAVIGATE` default, `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`), `ModeManager` / `DefaultModeManager`, and `ModeAwareComponent`.
- **`camera/`** — `CameraController` and `CameraManager` (CameraX `Preview`, `ImageAnalysis` via `FrameAnalysisDispatcher` + `FrameScheduler` at ~5 FPS, `ImageCapture` for `READ`), plus isolated hardware diagnostic and feasibility layers:
  - `camera/external/CameraHardwareInspector.kt` (Camera2 + CameraX enumeration)
  - `camera/usb/UsbDeviceDiagnostics.kt` (`UsbDiagnosticsMonitor`)
  - `camera/uvc/DirectUvcContract.kt` + variant-isolated `AndroidUvcPreviewBackend.kt` (`src/debug/` backed by `libausbc`/`libuvc`, `src/release/` no-op stub)
- **`ai/`** — `ObjectDetector`, `YoloV8Detector` (`models/yolov8n.tflite`, `coco_labels.txt`), `ImagePreprocessor`, `ModelValidator`, `YoloFrameAnalyzer`, `PreviewCoordinateMapper`, and `AiModelManager` contract.
- **`fusion/decision/`** — `DecisionEngine` / `DefaultDecisionEngine`, `ProximityEstimator` (bounding-box height heuristics with EMA smoothing and hysteresis), and `AlertPriority` hierarchy (`COLLISION_WARNING` > `IMMEDIATE_OBSTACLE` > `NAVIGATION_INSTRUCTION` > `GENERAL_OBJECT_INFO`).
- **`read/`** — `ReadCoordinator`, `PageDetector`, `PageStabilityTracker`, `PageImageProcessor`, `OcrTextExtractor` (ML Kit Text Recognition), `ReadingOrderOrganizer`, `TextChunker`, and `ReadDebugStore`.
- **`currency/`** — `CurrencyCoordinator`, `CurrencyDetector` (`models/currency_yolo11n.tflite`, `currency_labels.txt`), `CurrencyModelValidator`, `CurrencyPostProcessor`, and `CurrencyDecisionEngine` (2-frame confirmation).
- **`people/`** — `PeopleCoordinator`, `EnrollmentCoordinator` (explicit consent gated in UI, 5-sample capture), `FaceDetector` (`MlKitFaceDetector`), `FaceRecognitionEngine` (`MobileFaceNetEmbeddingModel` using `models/mobilefacenet.tflite`), `PeopleDecisionEngine`, and `LocalFilePeopleRepository` (`people_profiles.dat`).
- **`navigation/`** — `DefaultNavigationController`, `DefaultLocationEngine`, `DefaultOrientationEngine`, `NominatimGeocodingService`, `OsrmPedestrianRoutingService`, `NavigationGuidanceEngine`, and `GeoMathUtils`.
- **`emergency/`** — `DefaultEmergencyController` (3-second cancelable countdown), `SharedPreferencesEmergencyContactRepository`, `EmergencyMessageFormatter`, and `DefaultSmsSender`.
- **`speech/`** — `DefaultSpeechController` wrapping `AndroidTtsSpeechEngine` with `SpeechPriority` arbitration, watchdog timeout recovery, and `DefaultSpeechEventArbitrator`.
- **`voice/`** — `DefaultVoiceController`, `AndroidSpeechRecognitionEngine`, `VoiceCommandRegistry`, `VoiceMatcher`, and `ScreenVoiceActions` (push-to-talk single-utterance command & dictation handling).
- **`ui/`** — `MainActivity`, `VisionEyeApp`, `MainScreen`, `CameraAssistanceScreen`, `EnrollPersonScreen`, `ManagePeopleScreen`, `NavigationGpsScreen`, `SosScreen`, debug-only `CameraTestScreen`, accessible `components/`, and high-contrast `theme/`.

---

## 2. Cleanup Inventory Classification

| Category | Items | Action Taken |
| :--- | :--- | :--- |
| **A. Required Production Functionality** | `VisionEyeApplication`, `core/`, `ai/` (runtime detection), `camera/` (CameraX + `FrameScheduler`/`FrameAnalysisDispatcher`), `currency/`, `people/`, `read/`, `fusion/decision/`, `navigation/`, `emergency/`, `speech/`, `voice/`, production `ui/`, `assets/models/*` | Preserved (unused imports cleaned only) |
| **B. Required Development & Hardware Diagnostics** | `CameraTestScreen.kt`, `CameraHardwareInspector.kt`, `UsbDeviceDiagnostics.kt`, `DirectUvcContract.kt`, `src/debug/.../AndroidUvcPreviewBackend.kt`, `src/release/.../AndroidUvcPreviewBackend.kt`, `src/debug/AndroidManifest.xml`, `ReadDebugStore.kt`, 41 feature unit tests in `app/src/test/`, 2 Compose UI tests in `app/src/androidTest/` | Preserved (unused imports cleaned only) |
| **C. Confirmed Generated / Unused Artifacts** | `ExampleUnitTest.kt`, `ExampleInstrumentedTest.kt`, confirmed unused imports in 8 main `.kt` and 13 test `.kt` files, `.kotlin/` & `.tmp/` missing from `.gitignore`, inaccurate `[1, 640, 640, 3]` tensor assertion in `MODEL_SETUP.md` | Cleaned / removed |
| **D. Potentially Obsolete (Needs Investigation)** | `AiModelManager.kt` (`AiInferenceResult`), `SensorFusionCoordinator.kt`, `SettingsRepository.kt`, `UserPreferences.kt`, `EmergencyController.kt` `Standby` typealias, `values-night/themes.xml` & `values/colors.xml`, Gradle entries (`androidx-appcompat`, `androidx-compose-ui-tooling-preview`, `androidx-espresso-core`, `androidx-junit`, `kotlin-android` catalog plugin), local Gradle user-home folders in repo root (`caches/`, `daemon/`, `jdks/`, `kotlin-profile/`, `native/`, `wrapper/`, `android/`) | Preserved & documented below |
| **E. Documentation to Consolidate / Archive** | `AGENTS.md`, `.agents/rules/development-rules.md`, `MODEL_SETUP.md`, `app/src/main/assets/models/README.md`, `VisionEye_Complete_Project_Information_Dossier.md` | Guidance updated & model README consolidated; academic dossier preserved |

---

## 3. Files Removed, With Reasons

1. `app/src/test/java/com/bibin/visioneye/ExampleUnitTest.kt`
   - **Reason**: Default Android Studio project template test (`assertEquals(4, 2 + 2)`); zero references anywhere in the repository and documents no VisionEye feature behavior.
2. `app/src/androidTest/java/com/bibin/visioneye/ExampleInstrumentedTest.kt`
   - **Reason**: Default Android Studio project template instrumented test (`useAppContext`); zero references anywhere in the repository and documents no VisionEye feature behavior.

> [!NOTE]
> All 41 feature unit tests in `app/src/test/` and both Compose UI/accessibility tests in `app/src/androidTest/java/com/bibin/visioneye/ui/` were intentionally preserved.

---

## 4. Files Modified, With Reasons

### 4.1 Unused Import Cleanup (Main Source Set — 8 files)
Removed confirmed unused `import` statements (Compose `getValue`/`setValue` delegation imports were explicitly verified and retained):
1. `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` — removed unused `SpeechPriority`.
2. `app/src/main/java/com/bibin/visioneye/currency/CurrencyDetector.kt` — removed unused `BoundingBox`, `HorizontalPosition`, `kotlin.math.max`, `kotlin.math.min`.
3. `app/src/main/java/com/bibin/visioneye/people/FaceRecognitionEngine.kt` — removed unused `java.io.IOException`, `kotlin.math.max`, `kotlin.math.min`.
4. `app/src/main/java/com/bibin/visioneye/read/PageDetector.kt` — removed unused `android.util.Log`.
5. `app/src/main/java/com/bibin/visioneye/ui/components/VoiceControlButton.kt` — removed unused `androidx.compose.foundation.layout.padding`.
6. `app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt` — removed unused `androidx.compose.foundation.layout.Row`, `androidx.compose.ui.Alignment`.
7. `app/src/main/java/com/bibin/visioneye/ui/screens/SosScreen.kt` — removed unused `androidx.compose.ui.text.font.FontWeight`.
8. `app/src/main/java/com/bibin/visioneye/voice/VoiceController.kt` — removed unused `android.os.Handler`, `android.os.Looper`.

### 4.2 Unused Import Cleanup (Unit Test Source Set — 13 files)
Removed confirmed unused `import` statements without altering any test logic or assertions:
1. `app/src/test/java/com/bibin/visioneye/camera/CameraControllerTest.kt` — `StateFlow`
2. `app/src/test/java/com/bibin/visioneye/camera/EnrollmentFrameDeliveryTest.kt` — `VisionMode`
3. `app/src/test/java/com/bibin/visioneye/currency/CurrencyDecisionEngineTest.kt` — `assertNotNull`
4. `app/src/test/java/com/bibin/visioneye/currency/CurrencyDecoderAndNmsTest.kt` — `assertFalse`
5. `app/src/test/java/com/bibin/visioneye/currency/CurrencyDenominationTest.kt` — `assertNotNull`
6. `app/src/test/java/com/bibin/visioneye/currency/CurrencyModeIsolationTest.kt` — `StateFlow`
7. `app/src/test/java/com/bibin/visioneye/emergency/EmergencyControllerTest.kt` — `assertNotNull`, `assertNull`
8. `app/src/test/java/com/bibin/visioneye/fusion/decision/NavigationAlertEngineTest.kt` — `assertNotEquals`, `assertNotNull`
9. `app/src/test/java/com/bibin/visioneye/fusion/decision/NavigationSpeechSynchronizationTest.kt` — `DetectorConfig`, `DetectorState`, `HorizontalPosition`, `ObjectDetector`
10. `app/src/test/java/com/bibin/visioneye/navigation/guidance/NavigationGuidanceEngineTest.kt` — `first`, `runBlocking`
11. `app/src/test/java/com/bibin/visioneye/navigation/routing/PedestrianRoutingServiceTest.kt` — `assertNotNull`
12. `app/src/test/java/com/bibin/visioneye/people/EnrollmentAndRepositoryTest.kt` — `assertNotNull`
13. `app/src/test/java/com/bibin/visioneye/speech/SpeechEventArbitratorTest.kt` — `DetectorState`, `ObjectDetector`, `YoloFrameAnalyzer`, `MutableStateFlow`

### 4.3 Build Ignore & Documentation Updates (5 files)
1. `.gitignore` — added `.kotlin/` and `.tmp/` to prevent local compiler/temp directories from cluttering git status.
2. `MODEL_SETUP.md` — corrected line 115 in the Colab validation script from `[1, 640, 640, 3]` (NHWC) to `[1, 3, 640, 640]` (NCHW) so it matches the documented contract (`MODEL_SETUP.md` section 3) and `ModelValidator.kt`.
3. `app/src/main/assets/models/README.md` — removed the duplicated Colab export snippet (deferring to `MODEL_SETUP.md`) and added the verified asset table covering all three deployed models (`yolov8n.tflite`, `currency_yolo11n.tflite`, `mobilefacenet.tflite`).
4. `AGENTS.md` — updated workflow roles (ChatGPT: architectural planning & engineering decisions; Antigravity: source-code implementation; Android Studio: user-controlled compilation & manual validation), replaced mandatory `gradlew.bat` build/test execution commands with Android Studio manual validation instructions, updated `NAVIGATE` description from metric depth estimation to coarse relative proximity estimation, and retained all safety constraints.
5. `.agents/rules/development-rules.md` — updated to match the three-role workflow, prohibited automatic build/test execution unless explicitly instructed, required manual Android Studio validation steps, and retained all safety & local biometric storage rules.

### 4.4 Functionality Potentially Affected by Phase 1 Changes
- **Runtime behavior**: **None expected.** Only unused imports, two unused default template test classes, `.gitignore`, and documentation/guidance files were modified or removed.
- **Test compilation**: Removing `ExampleUnitTest.kt` and `ExampleInstrumentedTest.kt` removes two trivial checks; all feature unit tests and Compose UI tests remain intact.

---

## 5. Dependencies Removed

**None.**

No dependencies were removed from `app/build.gradle.kts` or `gradle/libs.versions.toml` in Phase 1. Several dependencies have zero direct Kotlin/XML source references (listed in Section 6), but removing them without running a Gradle sync/build could break transitive requirements (for example, `Theme.MaterialComponents.*` or Compose UI test/preview tooling). They are flagged for owner review rather than removed blindly.

---

## 6. Code Intentionally Preserved

All production features, models, diagnostics, and hardware abstractions were preserved untouched:
- **Direct UVC & USB Diagnostics**:
  - `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`
  - `app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`
  - `app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt`
  - `app/src/main/java/com/bibin/visioneye/camera/usb/UsbDeviceDiagnostics.kt`
  - `app/src/main/java/com/bibin/visioneye/camera/external/CameraHardwareInspector.kt`
  - `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt`
  - `app/src/debug/AndroidManifest.xml`
  - `libs.android.usb.camera` / `libs.android.usb.uvc` (`debugImplementation`)
- **Production Subsystems**: CameraX `CameraManager`, `YoloV8Detector` & `DecisionEngine` & `ProximityEstimator`, `ReadCoordinator` & ML Kit OCR & `ReadDebugStore`, `CurrencyCoordinator` & `CurrencyDetector`, `PeopleCoordinator` & `EnrollmentCoordinator` & `MobileFaceNetEmbeddingModel`, `DefaultNavigationController` (Nominatim/OSRM/GPS/Compass), `DefaultEmergencyController` & `DefaultSmsSender`, `DefaultSpeechController` & `SpeechEventArbitrator`, `DefaultVoiceController` & `ScreenVoiceActions`, and accessible WCAG AAA Compose UI.
- **On-Device Model Assets**: `yolov8n.tflite`, `coco_labels.txt`, `currency_yolo11n.tflite`, `currency_labels.txt`, `mobilefacenet.tflite`.
- **Feature Tests**: All 41 feature unit test files in `app/src/test/` and both UI/accessibility tests in `app/src/androidTest/java/com/bibin/visioneye/ui/`.

---

## 7. Suspected but Unconfirmed Unused Code & Artifacts

1. **Unimplemented Architectural Contracts**:
   - `app/src/main/java/com/bibin/visioneye/ai/AiModelManager.kt`: `AiInferenceResult` has 0 references; `AiModelManager` and `AiTaskType` are referenced only by `CurrencyModeIsolationTest.kt` (no production class implements `AiModelManager`, as `CameraManager` coordinates models directly).
   - `app/src/main/java/com/bibin/visioneye/fusion/SensorFusionCoordinator.kt`: `SensorFusionCoordinator`, `PerceptionEvent`, and `UrgencyLevel` have 0 references outside the file itself (explicitly marked for a future milestone).
   - `app/src/main/java/com/bibin/visioneye/data/model/UserPreferences.kt` and `app/src/main/java/com/bibin/visioneye/data/repository/SettingsRepository.kt`: 0 references outside `data/` (explicitly marked for future DataStore/Room milestone).
2. **Legacy Typealias**:
   - `app/src/main/java/com/bibin/visioneye/emergency/EmergencyController.kt:39`: `typealias Standby = EmergencyState.Idle` has 0 Kotlin references.
3. **Template Theme / Color Resources**:
   - `app/src/main/res/values-night/themes.xml` (`Theme.MaterialComponents.DayNight.DarkActionBar` referencing `purple_200`/`teal_200` in `app/src/main/res/values/colors.xml`) was not updated when `app/src/main/res/values/themes.xml` was switched to `Theme.MaterialComponents.DayNight.NoActionBar` with black bars. Kept untouched in Phase 1 to avoid unverified runtime UI changes.
4. **Gradle Dependencies / Catalog Entries with Zero Direct Source References**:
   - `libs.androidx.appcompat` (`app/build.gradle.kts`) — `MainActivity` extends `ComponentActivity`, and `themes.xml` uses `Theme.MaterialComponents.*` (which transitively uses AppCompat).
   - `libs.androidx.compose.ui.tooling.preview` (`app/build.gradle.kts`) — no `@Preview` composables exist.
   - `libs.androidx.espresso.core` and `libs.androidx.junit` (`androidTestImplementation`) — `MainScreenAccessibilityTest` and `NavigationWorkflowsUiTest` use `createAndroidComposeRule<ComponentActivity>()` and `org.junit.*` rather than `Espresso` or `AndroidJUnit4` directly.
   - `kotlin-android` plugin entry in `gradle/libs.versions.toml` (`[plugins]`) — not applied in `build.gradle.kts` or `app/build.gradle.kts` (AGP 9.3.3 includes built-in Kotlin support).
5. **Local Gradle User-Home Directories in Repository Root**:
   - `android/`, `caches/`, `daemon/`, `jdks/`, `kotlin-profile/`, `native/`, `wrapper/` exist in the repository root (all gitignored). Recent timestamps (e.g., `daemon/9.5.0`, `kotlin-profile/`) indicate the local environment or IDE has used the repository root as `GRADLE_USER_HOME`. They were **not** deleted in Phase 1 to avoid disrupting the owner's local Android Studio cache.
6. **Large Academic Reference Dossier**:
   - `VisionEye_Complete_Project_Information_Dossier.md` (1,113 lines) remains at the repository root as academic reference documentation.

---

## 8. Known Technical Risks

1. **Dark-Mode Theme Mismatch (`values-night/themes.xml`)**: Because `values-night/themes.xml` still specifies `Theme.MaterialComponents.DayNight.DarkActionBar` with purple/teal colors, running VisionEye on a POCO F5 with Android Dark Mode enabled may briefly show an ActionBar or purple tint during cold launch before Compose draws.
2. **External USB OTG / UVC Scope**: Direct UVC (`AndroidUvcPreviewBackend`) is intentionally isolated to `debug` builds and `CameraTestScreen` only; production modes (`NAVIGATE`, `READ`, `CURRENCY`, `PEOPLE`) remain bound to CameraX `DEFAULT_BACK_CAMERA`.
3. **Unencrypted Local Biometric & Contact Storage**: `LocalFilePeopleRepository` stores face embeddings in plain UTF-8 text (`people_profiles.dat`), and `SharedPreferencesEmergencyContactRepository` stores contact details in `MODE_PRIVATE` `SharedPreferences`. Both remain on-device only.
4. **Root-Level `caches/` / `jdks/` Disk Footprint**: Having Gradle User Home directories inside the repository root slows recursive directory scans unless `GRADLE_USER_HOME` is pointed outside the project folder (e.g., `%USERPROFILE%\.gradle`).
5. **No Automated Verification Run in Phase 1**: All edits (especially unused import removals across 21 `.kt` files) must be verified via Android Studio compilation.

---

## 9. Android Studio Manual Compilation Instructions

1. Open `C:\Users\benny\College\VisionEye` in **Android Studio**.
2. Confirm **Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK** is set to Java 21 (Android Studio JBR, e.g., `D:\UserData\AndriodStudio\jbr`).
3. If prompted or after reviewing changes, click **File → Sync Project with Gradle Files**.
4. In the **Build Variants** tool window, verify `:app` is set to **`debug`** (required for `CameraTestScreen` and `AndroidUvcPreviewBackend` UVC testing).
5. Run **Build → Make Project** (`Ctrl + F9`) and verify zero Kotlin or resource compilation errors.
6. Optionally switch Build Variant to **`release`** and run **Build → Make Project** to verify the `release` `ReleaseNoOpUvcBridge` stub compiles cleanly as well, then switch back to **`debug`**.
7. Connect the **POCO F5** via ADB and click **Run → Run 'app'** (`Shift + F10`) to manually smoke-test:
   - Home screen (`MainScreen`), TalkBack labels, and voice control button
   - `NAVIGATE`, `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, and `SOS` entry/exit flows
   - `Camera Test` (`CameraTestScreen`) USB OTG & Direct UVC diagnostics (when USB webcam is connected)

---

## 10. Potential Build Issues That Have Not Been Verified

1. **Import Removal Regression Risk**: If any Kotlin compiler plugin, KDoc link, or implicit extension resolution relied on one of the removed imports in the 8 main or 13 test files, Android Studio's **Make Project** or test compile (`Run` unit tests) will report an `Unresolved reference`.
2. **Release Build Variant Compilation**: `app/src/release/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt` was inspected but not compiled.
3. **AndroidX / Compose / AGP 9.3.3 Sync**: Compatibility of `app/build.gradle.kts` (`compileSdk = release(37)`, AGP `9.3.3`, Kotlin `2.2.10`, `libausbc:3.6.0` from JitPack) was not executed in Phase 1.
4. **Compose UI & Unit Test Compilation**: Because `ExampleUnitTest.kt` and `ExampleInstrumentedTest.kt` were removed and 13 test files had imports cleaned, test source sets (`testDebugUnitTest` / `androidTest`) have not been compiled or executed.

---

## 11. Git Diff Summary

Created from `git status -s` and `git diff --stat` prior to writing this report:

- **Files added (1)**:
  - `docs/PHASE_1_CLEANUP_REPORT.md` (this report)
- **Files removed (2)**:
  - `app/src/androidTest/java/com/bibin/visioneye/ExampleInstrumentedTest.kt` (-24 lines)
  - `app/src/test/java/com/bibin/visioneye/ExampleUnitTest.kt` (-17 lines)
- **Files modified (26)**:
  - `.agents/rules/development-rules.md`
  - `.gitignore` (+2 lines)
  - `AGENTS.md`
  - `MODEL_SETUP.md` (+1 / -1 line)
  - `app/src/main/assets/models/README.md`
  - 8 production `.kt` files (`YoloFrameAnalyzer.kt`, `CurrencyDetector.kt`, `FaceRecognitionEngine.kt`, `PageDetector.kt`, `VoiceControlButton.kt`, `CameraAssistanceScreen.kt`, `SosScreen.kt`, `VoiceController.kt`) — unused import removals only
  - 13 unit test `.kt` files (`CameraControllerTest.kt`, `EnrollmentFrameDeliveryTest.kt`, `CurrencyDecisionEngineTest.kt`, `CurrencyDecoderAndNmsTest.kt`, `CurrencyDenominationTest.kt`, `CurrencyModeIsolationTest.kt`, `EmergencyControllerTest.kt`, `NavigationAlertEngineTest.kt`, `NavigationSpeechSynchronizationTest.kt`, `NavigationGuidanceEngineTest.kt`, `PedestrianRoutingServiceTest.kt`, `EnrollmentAndRepositoryTest.kt`, `SpeechEventArbitratorTest.kt`) — unused import removals only
- **Total tracked diff before this report**: 28 files changed, 53 insertions(+), 155 deletions(-). All changes remain local and uncommitted on branch `main`.
