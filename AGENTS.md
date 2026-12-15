# VisionEye — Agent & Developer Guide

## Project Purpose
**VisionEye** is a smartphone-based AI assistance system for visually impaired users. It uses on-device computer vision, sensor fusion, spatial awareness, and audio feedback to enhance user mobility, independence, and environmental perception.

---

## Primary Architecture

The system uses a strict **mode-based architecture**.

### Default Mode
- **`NAVIGATE`** (active upon application startup)

### Available Modes
1. **`NAVIGATE`** — Object detection and coarse relative proximity estimation
2. **`READ`** — Optical Character Recognition (OCR) for text and documents
3. **`CURRENCY`** — Indian banknote denomination recognition
4. **`PEOPLE`** — Registered face recognition
5. **`NAVIGATION`** — Turn-by-turn pedestrian GPS navigation
6. **`SOS`** — Emergency assistance and location dispatch

---

## Engineering Workflow & Tool Roles

VisionEye follows a strict three-role workflow:
- **ChatGPT**: Architectural planning and engineering decisions.
- **Antigravity**: Source-code implementation.
- **Android Studio**: User-controlled compilation and manual validation on the target hardware (primary device: **POCO F5**, external **EMEET SmartCam C950 (1080p)** USB UVC webcam via USB OTG, Bluetooth earbud audio output).

---

## Target Hardware Configuration

- **Primary Processing Device**: POCO F5
- **External Camera**: EMEET SmartCam C950 (1080p version)
- **Connection**: USB-C OTG to USB-A
- **Video Protocol**: UVC 1.0–1.5
- **Supported Video Codecs**: MJPEG and YUY2
- **Maximum Advertised Resolution**: 1920 × 1080 at 30 FPS
- **Camera Focus**: Fixed focus
- **Field of View**: 70 degrees
- **Microphone**: Built-in omnidirectional noise-cancelling microphone
- **Rated Power Input**: 5V, 500mA
- **Audio Output**: Bluetooth earbud

### Hardware Integration Guardrails
- **Initial Negotiation Preference**: For future external camera integration, prefer **640 × 480 MJPEG** initially, subject to actual device negotiation, and retain **YUY2** as a possible fallback.
- **No Hardcoded Device Identifiers**: Do **not** hardcode USB vendor IDs, product IDs, supported resolutions, audio device IDs, or microphone sample rates without actual device enumeration.
- **No UVC Compatibility Assumptions**: Do **not** assume Android compatibility based solely on UVC compliance; verify Camera2/CameraX exposure, direct UVC streaming, and USB audio routing dynamically via diagnostics and physical testing.
- **Pipeline Preservation**: Preserve both the existing CameraX phone camera pipeline and the direct UVC diagnostic/bridge implementation.
- **Manual Hardware Validation**: All physical hardware validation is performed manually by the project owner using Android Studio and the **POCO F5**.

---

## Development Principles

Developers and AI agents working on VisionEye must adhere to the following principles:

1. **Language & UI**: Use **Kotlin** for application logic and **Jetpack Compose** (Material3) for all UI components.
2. **Separation of Concerns**: Keep camera acquisition and processing strictly separate from the UI layer.
3. **Interface Abstraction**: Keep all AI models and hardware services behind clean interfaces (e.g., `AiModelManager`, `CameraController`).
4. **No Continuous Model Execution**: Do **not** run every AI model continuously. Only the pipeline required by the active `VisionMode` may be scheduled or active.
5. **Threading & Performance**: Heavy inference and compute-intensive sensor processing must **never** run on the UI thread. Always offload to background coroutine dispatchers (e.g., `Dispatchers.Default` or custom background executors).
6. **On-Device Inference**: Prefer on-device processing (e.g., TensorFlow Lite / LiteRT, ML Kit) where practical to maintain privacy, zero-latency feedback, and offline availability.
7. **Module Independence**: Keep subsystems modular and decoupled. Subsystems communicate via state streams (`StateFlow`/`SharedFlow`), contracts (`ModeAwareComponent`), and mode coordinators.
8. **Minimal Dependencies**: Avoid introducing unnecessary third-party libraries or bloated frameworks.
9. **User-Controlled Builds & Manual Validation**: Do **not** run automated builds, unit test suites, or emulator tests automatically unless explicitly requested. After code changes, provide step-by-step **Android Studio compilation and manual validation steps** for the project owner to execute on the physical Android device (POCO F5).
10. **Honest Verification**: Never claim compilation succeeded or functionality works without manual verification by the project owner.

---

## Safety & Ethics

> [!WARNING]
> **Safety Critical Boundary**: VisionEye is an **assistive prototype**. It is **not** a replacement for a white cane or a guide dog, and must **never** be described or marketed as a guaranteed safety or collision-prevention system.

- **Non-Replacement Rule**: All documentation, UI banners, and user-facing announcements must emphasize that VisionEye is a secondary assistive tool to complement traditional mobility aids (such as the white cane).
- **Consent During Enrollment**: Facial recognition (`PEOPLE` mode) must strictly require explicit, informed consent before any individual's face is enrolled or embedded.
- **Local Biometric Storage**: All facial embeddings, biometric vectors, and personal contact information must be stored locally on the user's device and must not be transmitted to third-party cloud servers without explicit authorization.

---

## Detailed Operational Specifications

### 1. Navigate Mode (Default)
- **Status**: Default mode on application launch.
- **Input**: Camera frames.
- **Primary Processing**:
  - Real-time Object Detection (`YoloV8Detector`)
  - Coarse Relative Proximity Estimation via bounding-box height heuristics (`ProximityEstimator`)
- **Output**: Short prioritized voice alerts.
- **Sample Utterances**:
  - *"Person ahead."*
  - *"Vehicle on your left."*
  - *"Obstacle close."*

---

### 2. Read Mode
- **Voice Command**: `"Read"`
- **Pipeline**:
  $$\text{Camera} \longrightarrow \text{OCR} \longrightarrow \text{Text Extraction} \longrightarrow \text{Text-to-Speech (TTS)}$$
- **Behavior**: Single-snapshot or low-frame-rate capture. Aligns and recognizes printed documents, storefront signs, and labels.

---

### 3. Currency Mode
- **Voice Command**: `"Currency"`
- **Pipeline**:
  $$\text{Camera} \longrightarrow \text{Currency Recognition Model} \longrightarrow \text{Denomination} \longrightarrow \text{Text-to-Speech (TTS)}$$
- **Behavior**: Optimized on-device classification for Indian Rupee (INR) banknotes (₹10, ₹20, ₹50, ₹100, ₹200, ₹500).

---

### 4. People Mode
- **Voice Command**: `"Who is this?"`
- **Pipeline**:
  $$\text{Camera} \longrightarrow \text{Face Detection} \longrightarrow \text{Face Embedding} \longrightarrow \text{Local Registered Comparison} \longrightarrow \text{Text-to-Speech (TTS)}$$
- **Behavior**: Local on-device vector comparison against registered profiles with mandatory enrollment consent.

---

### 5. Navigation Mode
- **Voice Command**: `"Go to <destination>"`
- **Pipeline**:
  $$\text{Voice Command} \longrightarrow \text{Destination Resolution} \longrightarrow \text{Route Guidance} \longrightarrow \text{Spoken Navigation}$$
- **Independence Principle**: Camera-based obstacle detection remains independent and active in parallel when safety demands.

---

### 6. SOS Mode
- **Triggers**:
  - Voice command (*"SOS"* / *"Emergency"*)
  - Long press on screen / physical button
- **Pipeline**:
  $$\text{Trigger} \longrightarrow \text{Current GPS Location} \longrightarrow \text{Emergency Message} \longrightarrow \text{Emergency Contact Alerting}$$
- **Behavior**: Initiates immediate visual/auditory countdown with quick cancel option, followed by automated SMS and contact dialing.

---

### 7. Decision Engine & Alert Prioritization

The **Decision Engine** (`fusion/decision/DecisionEngine.kt`) arbitrates sensory information, resolves conflicts between simultaneous events, and determines the voice delivery schedule.

#### Priority Hierarchy (Strict Order)
$$\textbf{Collision Warning} > \textbf{Immediate Obstacle} > \textbf{Navigation Instruction} > \textbf{General Object Information}$$

| Priority Level | Rank | Typical Event | Example Alert |
| :--- | :---: | :--- | :--- |
| **`COLLISION_WARNING`** | 4 | Imminent collision or fast-approaching vehicle | *"Stop! Vehicle approaching on left."* |
| **`IMMEDIATE_OBSTACLE`** | 3 | Direct obstruction in walking path | *"Obstacle close."*, *"Person ahead."* |
| **`NAVIGATION_INSTRUCTION`**| 2 | Route guidance instruction | *"In 20 meters, turn right."* |
| **`GENERAL_OBJECT_INFO`** | 1 | Background or non-urgent object description | *"Bench on right."* |

#### Cooldown & Suppression Logic
- **Repetition Suppression**: Identical or duplicate alerts (keyed by semantic tag) are suppressed within a configurable cooldown period (`cooldownPeriodMs`, default: 3–4 seconds).
- **Preemption**: Higher-priority alerts immediately preempt lower-priority speech.
- **Safety Bypass**: `COLLISION_WARNING` events bypass standard cooldown to ensure immediate user protection.

---

## Package Structure & Architecture

All application code resides under `com.bibin.visioneye`:

```
app/src/main/java/com/bibin/visioneye/
├── VisionEyeApplication.kt               # Central Application class; instantiates ModeManager
│
├── core/                                 # Foundational abstractions and mode state
│   ├── mode/
│   │   ├── VisionMode.kt                 # Enum containing all 6 modes, voice triggers, & pipelines
│   │   └── ModeManager.kt                # ModeManager interface & DefaultModeManager (StateFlow + listeners)
│   └── contract/
│       └── ModeAwareComponent.kt         # Contract enforcing mode-based activation/deactivation
│
├── ui/                                   # Presentation layer (Jetpack Compose + Material3)
│   ├── MainActivity.kt                   # Single Activity hosting Compose content
│   ├── VisionEyeApp.kt                   # Root Composable wiring ModeManager state
│   ├── screens/
│   │   └── MainScreen.kt                 # Accessible screen with high-contrast UI and mode switcher
│   └── theme/
│       ├── Color.kt                      # WCAG AAA accessible high-contrast color palette
│       ├── Theme.kt                      # VisionEye Dark Theme
│       └── Type.kt                       # Accessible, large typography
│
├── camera/                               # Camera acquisition pipeline (CameraX)
│   └── CameraController.kt               # Mode-aware camera lifecycle controller interface & CameraState
│
├── ai/                                   # Machine learning inference pipelines
│   └── AiModelManager.kt                 # Mode-aware model coordinator; unloads inactive models
│
├── fusion/                               # Multi-sensor fusion & arbitration
│   ├── SensorFusionCoordinator.kt        # Combines visual, depth, and motion data into PerceptionEvents
│   └── decision/
│       └── DecisionEngine.kt             # Alert prioritization engine and repetition cooldown tracker
│
├── speech/                               # Audio & Voice feedback
│   └── SpeechController.kt               # Text-to-Speech (TTS) priority queue and mode announcements
│
├── navigation/                           # GPS wayfinding
│   └── NavigationController.kt           # Mode-aware pedestrian route guidance and NavigationState
│
├── emergency/                            # SOS alert handling
│   └── EmergencyController.kt            # Mode-aware SOS pipeline, countdown, and EmergencyState
│
└── data/                                 # Data storage and preferences
    ├── model/
    │   └── UserPreferences.kt            # Accessibility and application configuration data class
    └── repository/
        └── SettingsRepository.kt         # Repository contract for persisting user preferences
```

---

## Accessibility Standards (UI & UX)

Because this app serves visually impaired users:
1. **TalkBack & Semantics**: Every interactive element must provide explicit `contentDescription` and semantic `Role`.
2. **High Contrast**: Maintain high-contrast visual elements (WCAG AAA compliant). Deep black background (`#000000`) with vivid accents (Yellow `#FFD600`, Cyan `#00E5FF`, Red `#FF1744` for SOS).
3. **Touch Targets**: Minimum touch target size must be **at least 48dp × 48dp** (current mode buttons are 72dp high with full-width tap targets).
4. **Haptic & Audio Feedback**: Mode switches and safety alerts must trigger immediate feedback (auditory announcements and vibration).

---

## Build & Development Environment

### Prerequisites
- **Language**: Kotlin 2.2+
- **UI Toolkit**: Jetpack Compose (Material3)
- **Android Gradle Plugin (AGP)**: 9.3+
- **Compile SDK**: 37 (`compileSdk = release(37)`)
- **Min SDK**: 29 (Android 10+)
- **Target SDK**: 36
- **Java**: Java 21 (uses Android Studio JBR located at `D:\UserData\AndriodStudio\jbr`)

### Android Studio Validation Workflow
Compilation and physical-device validation are user-controlled in **Android Studio**:
1. Open the `VisionEye` project in Android Studio and verify the Gradle JDK is set to the Android Studio JBR (Java 21, e.g. `D:\UserData\AndriodStudio\jbr`).
2. Run **File → Sync Project with Gradle Files** if Gradle scripts or dependencies changed.
3. Select the `debug` build variant and build via **Build → Make Project** (or **Build → Rebuild Project**).
4. Deploy to the physical **POCO F5** over ADB and manually verify affected modes, audio output, and USB OTG / UVC diagnostics as applicable.
