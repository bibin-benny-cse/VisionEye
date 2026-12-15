# VisionEye Development Rules & Guidelines

## Project Purpose
VisionEye is a smartphone-based AI assistance system for visually impaired users.

## Primary Architecture
The system uses a mode-based architecture.

- **Default mode**: `NAVIGATE`
- **Available modes**:
  - `NAVIGATE`
  - `READ`
  - `CURRENCY`
  - `PEOPLE`
  - `NAVIGATION`
  - `SOS`

## Engineering Workflow & Tool Roles
- **ChatGPT**: Architectural planning and engineering decisions.
- **Antigravity**: Source-code implementation.
- **Android Studio**: User-controlled compilation and manual validation on physical hardware (e.g., POCO F5).

## Development Principles
- Use Kotlin.
- Use Jetpack Compose for UI.
- Keep camera processing separate from UI.
- Keep AI models behind interfaces.
- Do not run every AI model continuously.
- Heavy inference must not run on the UI thread.
- Prefer on-device processing where practical.
- Keep modules independent.
- Avoid unnecessary dependencies.
- Do not execute automated builds, unit test suites, or emulator tests automatically unless explicitly instructed.
- Always provide clear manual Android Studio compilation and physical-device validation steps after changes.
- Do not claim functionality compiles or works without manual verification by the project owner.

## Safety & Ethics
- VisionEye is an assistive prototype.
- It is not a replacement for a white cane or a guide dog, and must not be described as a guaranteed safety system.
- Face recognition must require explicit consent during enrollment.
- Face information and biometric embeddings must be stored locally on-device.
