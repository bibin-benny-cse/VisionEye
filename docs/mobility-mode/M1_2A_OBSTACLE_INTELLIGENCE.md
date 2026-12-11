# VisionEye — M1.2A: Intelligent Obstacle Detection and Decision Engine Re-engineering

> [!IMPORTANT]
> **Safety & Assistive Boundary**: VisionEye is an **assistive prototype** designed strictly to complement traditional primary mobility aids such as a white cane or guide dog. It is **not** a replacement for a cane or guide dog, does **not** perform verified walkable-terrain segmentation or metric distance measurement, never declares paths `"clear"` or `"safe"`, and must **never** be used as a standalone collision-prevention system.

---

## 1. Confirmed Limitations of Previous M1.1 Obstacle Logic

1. **Class-Dominated Alert Ordering**: `DefaultDecisionEngine` sorted candidates strictly by COCO class priority (`person` → `car` → `chair` → `cup`). A high-confidence peripheral distant person outranked a close chair directly ahead.
2. **Height-Only Proximity**: [ProximityEstimator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityEstimator.kt) evaluated normalized height alone without `width * height` footprint, lower-edge grounding (`bottom`), edge-clipping reliability, or an `UNKNOWN` tier.
3. **Centroid-Only Greedy Tracker**: Track association lacked IoU overlap, lacked global 1-to-1 pair resolution, lacked missed-frame accounting, and stored `lastSpokenPositions` globally by `className` (causing interference between two instances of the same class).
4. **Disconnected Duplicate Cooldown & Speech Memory**: `DefaultSpeechEventArbitrator.spokenSemanticKeys` retained spoken strings indefinitely (`onObjectDisappeared` was never wired to track expiration), preventing re-detection announcements after an object left and returned, while `DecisionEngine` + `DefaultSpeechController` duplicated overlapping cooldown suppression.
5. **Robotic Alert Phrasing**: Spoken strings formatted raw enums (`"chair, medium, on your left"`) rather than concise contextual speech (`"Chair ahead."`, `"Caution, chair ahead."`).

---

## 2. Re-engineered Decision Architecture (`M1.2A`)

```
YOLOv8n Normalized Detections (upright [0, 1] space)
  │
  ▼ (confidence >= alertConfidenceThreshold)
DefaultDecisionEngine.process()
  1. Expire missing tracks (> objectDisappearanceTimeoutMs) ──► SpeechEventArbitrator.onTracksExpired()
  2. Global 1-to-1 Track Association (IoU + center distance + scale similarity; trackId Int keys)
  3. SpatialAssessor (LEFT / CENTER / RIGHT + lower central trapezoid ROI overlap + edge clipping)
  4. ProximityEstimator.assess() (height + area + bottom + reliability + UNKNOWN fallback + EMA/hysteresis)
  5. Cautious ApparentScaleTrend (INSUFFICIENT_EVIDENCE until minObservations & minDuration & reliability)
  6. HazardAssessor.assessRelevance() (clutter filter preserving close/central hazards)
  7. HazardAssessor.assessHazard() (0..100 transparent score → LOW / MODERATE / HIGH / URGENT + hysteresis)
  8. Deterministic Ranking + Urgent Fast-Track / Cooldown Bypass + Per-Track Speech Emission
  │
  ▼
DefaultSpeechEventArbitrator (single-channel queue, trackId-scoped keys, SOS-preserving generation lock)
  │
  ▼
DefaultSpeechController (Android TTS, priority preemption)
```

---

## 3. Spatial Assessment (`SpatialAssessor.kt`)

Implemented in [SpatialAssessor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/SpatialAssessor.kt) operating in upright normalized `[0.0, 1.0]` coordinates:
- **Horizontal Sectors**: `LEFT` (`< 0.33`), `CENTER` (`[0.33, 0.67)`), `RIGHT` (`>= 0.67`), plus wide-object intrusion: objects with `centralRegionOverlap >= 0.45` near boundaries resolve to `CENTER`.
- **Provisional Central Trapezoid ROI**: `y ∈ [0.35, 1.0]`, widening from `[0.38, 0.62]` at `y = 0.35` to `[0.18, 0.82]` at `y = 1.0`, evaluated via fast 8-strip geometric overlap (`centralRegionOverlap ∈ [0, 1]`).
- **Edge & Partial-Visibility Metrics**: Counts clipped box edges within `edgeMargin = 0.02` (`clippedEdgeCount`, `isPartiallyVisible`, `isPeripheralEdge`).

> [!WARNING]
> **Explicit Spatial ROI Limitation**: The central trapezoid is purely an **image-space heuristic** assuming an approximately upright forward-held smartphone camera. It is **not** semantic segmentation, does **not** represent verified walkable terrain, does **not** prove user heading, and is affected by phone pitch/tilt, hand swing, mounting height, and field of view.

---

## 4. Relative Proximity Estimation & Movement-Trend Limits

Implemented in [ProximityLevel.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityLevel.kt) and [ProximityEstimator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityEstimator.kt):
- **Levels**: `UNKNOWN`, `FAR`, `MEDIUM`, `NEAR` paired with `ProximityReliability` (`LOW`, `MEDIUM`, `HIGH`).
- **Multi-Feature Composite Cue**: Blends normalized height (`0.65 * height`), normalized footprint (`0.35 * sqrt(area) * 1.15`), and lower-image elevation (`bottom >= 0.72` bonus up to `0.22`), smoothed with EMA (`alpha = 0.35`) and dual-threshold hysteresis (`margin = 0.04`, 2-frame confirmation).
- **`UNKNOWN` / Unreliable Cases**: Degenerate boxes (`area <= 0.0005` or sliver ratio `> 7.5`), low-confidence oversized frame boxes (`area >= 0.88`, `conf < 0.55`), and multi-edge severely clipped low-confidence boxes classify as `UNKNOWN` (`LOW` reliability).
- **Cautious `ApparentScaleTrend`**: Remains `INSUFFICIENT_EVIDENCE` until `observationCount >= 3`, `elapsedDuration >= 400ms`, and `reliability != LOW`. Because bounding-box growth can arise from user sway, phone rotation, partial occlusion clearing, or detector jitter, `INCREASING` scale is used strictly as a mild internal tie/score weight (`+6`) and never announces speeds, velocities, or time-to-collision.

---

## 5. Obstacle Relevance & Context-Aware Hazard Ranking (`HazardAssessor.kt`)

Implemented in [HazardAssessor.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/HazardAssessor.kt):
1. **Relevance Filtering (`assessRelevance`)**: Filters small peripheral low-severity objects (`cup`, `book`, `bottle`, `remote`, etc. when `FAR`/`MEDIUM`, `area < 0.030`, `centralRegionOverlap < 0.20`) and tiny far background edge boxes without permanently blacklisting any class—if nearby or occupying the center, even small items promote to relevant hazards.
2. **Additive Hazard Scoring (`0..100`)**:
   - **Proximity (`0..40`)**: `NEAR = 40`, `MEDIUM = 24`, `FAR = 8`, `UNKNOWN = 6..14`.
   - **Spatial ROI & Direction (`0..30`)**: `centralRegionOverlap * 24` + `CENTER = 6` (`LEFT/RIGHT` non-edge `= 3`).
   - **Bounded Class Hazard Weight (`2..12`)**: vehicles/cyclists `12`, person/stairs/door `9`, furniture `6`, bags `4`, others `2`.
   - **Confidence & Persistence (`<= 12`, `-10` penalty if `LOW` reliability)**.
   - **Scale Trend (`-3..+6`)**: cautious boost for `INCREASING` central obstacles.
3. **Hazard Tiers & Guarantees**: `URGENT` (`near & central`, or `>= 78` **and** `conf >= 0.55` & non-`LOW` reliability & non-`UNKNOWN` proximity), `HIGH` (`>= 50`), `MODERATE` (`>= 28`), `LOW` (`< 28`). Uncertain or `LOW`-reliability observations cannot become `URGENT`.
4. **Deterministic Tie-Breaking (updated M1.3A)**: `hazardLevel.rank` desc → `hazardScore` desc → `centralRegionOverlap` desc → `confidence` desc → `observationCount` desc → `trackId` asc → `position.ordinal` asc → `className` asc (`URGENT` always outranks `HIGH` even across slight numeric score variations).

---

## 6. Temporal Tracking, Escalation, Speech & Perception Health Integration

- **Tracking ([DecisionEngine.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt))**: Global sorted 1-to-1 pairing (`IoU >= 0.15` or `dist <= 0.25` with scale similarity `>= 0.35`), brief missed-detection tolerance within `objectDisappearanceTimeoutMs = 1000ms`, expiration cleanup, and resets on mode exit, pause, generation change, source change, and mid-session camera `rotationDegrees` change.
- **Urgent Fast-Track & Hysteresis**: Reliable high-confidence urgent central obstacles (`URGENT`, `conf >= 0.72`, `HIGH` reliability, `centralRegionOverlap >= 0.35`) confirm in `1` observation; normal hazards require `minimumStableObservations = 2` and smooth hysteresis (`margin = 4.0`).
- **Speech Phrasing ([AlertCandidate.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt))**: Natural concise phrases (`"Caution, chair ahead."`, `"Person nearby on your left."`, `"Chair ahead."`, `"Vehicle nearby on your right."`).
- **Escalation & Deduplication ([SpeechEventArbitrator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/speech/SpeechEventArbitrator.kt))**: Track-scoped keys prevent stale duplicate locks and commit to `spokenSemanticKeys` only on confirmed completion (bounded retries handle failed playback while cancelled/expired tracks are purged without retry spam); track expiration triggers `onTracksExpired(...)` (cancelling expired queued and active utterances narrowly); hazard/proximity escalations set `isEscalation = true`, bypass ordinary `cooldownPeriodMs` (bounded by `minEscalationIntervalMs = 500ms`), and map `URGENT` hazards to `SpeechPriority.URGENT_OBSTACLE` (`PREEMPT_LOWER`) above `HIGH` while **never** interrupting `SpeechPriority.IMMEDIATE_SAFETY` / `SpeechSource.SOS`.
- **Perception Health Integration ([CameraSessionCoordinator.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/source/CameraSessionCoordinator.kt), [YoloFrameAnalyzer.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt))**: When `PerceptionHealthState` becomes `STALE` or errors occur, `clearObsoleteHazards()` clears `detections`, `activeHazards`, `selectedAlerts`, and obsolete obstacle speech so stale warnings never remain displayed or spoken. Empty detections return silence without implying a safe path.
- **Simplified UI & Developer Diagnostics ([CameraAssistanceScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraAssistanceScreen.kt), [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt))**: User UI displays only concise status (`Starting assistance`, `Monitoring active`, `Assistance paused`, `Camera unavailable`, `Unable to process images`) and steady `activeHazards.firstOrNull()?.message`; developer `CameraManager.buildDiagnosticReport()` exposes `tracksActive`, `relevantObstacles`, `selectedHazard`, `proximity`, `roiOverlap`, `trend`, `expiredTracks`, and `suppressed` reasons inside Camera Test.

---

## 7. Future Depth & Segmentation Integration Points

`DecisionEngine.process(..., perceptionContext: PerceptionContext)` accepts optional `PerceptionContext(externalDepthScore, walkableRegionConfidence, cameraMotionStable)` consumed inside `HazardAssessor.assessHazard(...)`:
- Future metric/relative depth models (M1.3+) can populate `externalDepthScore` per tracked bounding box without modifying `DefaultDecisionEngine` tracking, speech arbitration, or UI.
- Future walkable-region segmentation can populate `walkableRegionConfidence` alongside IMU camera-motion stability without replacing `SpatialAssessor` fallbacks.

---

## 8. Configuration Defaults (`DecisionConfig`)

| Parameter | Default | Role |
| :--- | :---: | :--- |
| `alertConfidenceThreshold` | `0.40f` | Minimum raw detection admission score |
| `minimumStableObservations` | `2` | Normal frame stability before alerting |
| `urgentFastTrackConfidence` | `0.72f` | Minimum confidence to fast-track central `URGENT` hazards (1 obs) |
| `cooldownPeriodMs` | `2500L` | Re-selection cooldown for unchanged tracked alerts |
| `minEscalationIntervalMs` | `150L` | Minimum guard between escalating hazard announcements |
| `objectDisappearanceTimeoutMs` | `1000L` | Track survival window across temporary missed frames |
| `trackingMinIoU` / `trackingMaxDisplacement` | `0.15f` / `0.25f` | 1-to-1 class-aware matching gates |
| `proximitySmoothingAlpha` / `Hysteresis` | `0.35f` / `0.04f` | EMA smoothing & de-escalation margin |
| `minTrendObservations` / `minTrendDurationMs` | `3` / `400L` | Minimum evidence before leaving `INSUFFICIENT_EVIDENCE` |

---

## 9. Manual Phone-Camera Validation Procedure (POCO F5 — Stationary / Controlled Indoor Tests)

Ensure the Home header switch is set to **Phone** (`PHONE_CAMERA`), tap **Obstacle Detection**, and run these 14 controlled indoor scenarios safely while seated or standing stationary:

| # | Controlled Scenario | Expected Behavior |
| :---: | :--- | :--- |
| 1 | Point camera at a stationary chair directly ahead (`1.5–2 m`) | Brief `"Starting assistance"` transitions to `"Monitoring active"`. Speaks once (`"Chair ahead."` or `"Caution, chair ahead."` if close) and holds steady text on screen without repeating every frame. |
| 2 | Point at stationary object near left edge | Spoken `"<Object> on your left."` (unless tiny far peripheral clutter like a distant cup). |
| 3 | Point at stationary object near right edge | Spoken `"<Object> on your right."` |
| 4 | Place 3–4 objects (e.g., chair, bottle, person, backpack) in view | Speaks prioritized hazards concisely (never enumerates a long list of all raw boxes); caps active alerts at 2. |
| 5 | Place a chair close & centered while a person stands far near the left/right edge | The nearby central chair speaks/ranks **before** the distant peripheral person (`"Caution, chair ahead."`). |
| 6 | Two chairs simultaneously visible (`LEFT` and `RIGHT`) | Both remain tracked with distinct identities; both appear properly localized without one suppressing or stealing the other's track. |
| 7 | Briefly cover/remove an object for `< 0.5s` then wait `> 1.5s` empty and show it again | Brief `<0.5s` occlusion stays silent when uncovered; absent `>1.5s` clears UI banner cleanly, and re-introducing it announces it again once stabilized. |
| 8 | Slowly move phone or hold chair closer (`FAR/MEDIUM` -> close) | Escalates smoothly (`"Chair ahead."` → `"Caution, chair ahead."`) without announcing exact metres/speed. |
| 9 | Slowly pan camera left-to-right across a stationary object | Direction shifts smoothly (`LEFT` → `CENTER` → `RIGHT`) with updated concise speech after brief stabilization. |
| 10 | Hold steady on an unchanged stationary chair for 10+ seconds | Speaks **once**; remains silent for unchanged position/proximity. |
| 11 | Tap **Pause assistance**, wait 3s, tap **Resume assistance** | Pause immediately clears displayed warnings & stops obstacle speech (`"Assistance paused"`); Resume restarts fresh tracking & allows announcing active obstacles again. |
| 12 | Tap **Back** or **Home** while an obstacle utterance is playing | Immediately cancels pending/active obstacle speech and releases camera (`SOS` speech would remain preserved). |
| 13 | Cover lens completely or deny camera permission | Shows concise `"Camera unavailable"` (or permission prompt) cleanly; clears obsolete hazard banners & warnings. |
| 14 | Aim at a plain blank wall (0 detections) | Banner calmly reads `"Monitoring active"`, speech stays silent, and UI **never** says `"Path clear"` or `"Safe"`. |

---

## 10. Pending Build & Test Execution

Per workflow constraints, automated builds, unit tests (`ObstacleIntelligenceTest`, `DecisionEngineTest`, `NavigationAlertEngineTest`, `NavigationSpeechSynchronizationTest`, `ProximityEstimationTest`, `DecisionEngineM1HardeningTest`), APK packaging, and POCO F5 runtime tests remain **pending manual verification in Android Studio**.
