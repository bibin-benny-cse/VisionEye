# VisionEye — OD-3C: Obstacle Relevance Classification and Intelligent Alert Ranking Report

> **Scope & Verification Notice**: This report documents **source-code changes and static analysis** completed during **OD-3C**. Per project constraints (`AGENTS.md`, `.agents/rules/development-rules.md`), **no Gradle builds, unit tests, instrumentation tests, or emulator runs were executed**, and physical validation on the **POCO F5** has not yet been performed. Compilation and runtime behavior remain pending manual Android Studio verification.

---

## 1. Previous Candidate Ranking Implementation

Prior to OD-3C, candidate creation and ranking in `DefaultDecisionEngine.process()` (`app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt`) operated as follows:

1. Every active track meeting `observationCount >= config.minimumStableObservations` and `positionObservationCount >= config.minimumStableObservations` became an `AlertCandidate` regardless of object class relevance (`cup`, `book`, `toothbrush`, etc. were treated equivalently to obstacles once stabilized).
2. `DecisionConfig.getPriorityRank(className)` computed `(priorityOrder.size - index) * 10` against `DEFAULT_PRIORITY_ORDER`, while `getPriorityForClass(className)` mapped `rank >= 100 -> URGENT`, `>= 60 -> HIGH`, `>= 30 -> MEDIUM`, else `LOW`.
3. Step 5 (`sortedCandidates`) sorted solely by:
   - `priorityRank` descending
   - `position == HorizontalPosition.CENTER` (`1 > 0`)
   - `confidence` descending
   - `observationCount` descending
   - `position.ordinal` ascending
   - `className` ascending

---

## 2. Confirmed Defects in the Previous Pipeline

| Defect | Location | Confirmed Behavior & Root Cause |
| :--- | :--- | :--- |
| **Non-model classes & unreachable alias inflation** | `DecisionConfig.kt` (`DEFAULT_PRIORITY_ORDER`, `DEFAULT_CLASS_PROXIMITY_THRESHOLDS`) | Contained `"door"` and `"stairs"`, which do not exist in `app/src/main/assets/models/coco_labels.txt` (80 COCO labels). Also included `"dining table"`, `"backpack"`, `"handbag"`, `"suitcase"` alongside `"table"` and `"bag"` even though `normalizeClassName()` mapped aliases away before `indexOfFirst`, making those 4 entries unreachable and inflating `(size - index) * 10` so `chair` (`rank=90`) became `HIGH` and `table` (`rank=110`) became `URGENT`. |
| **Incomplete COCO obstacle coverage** | `DecisionConfig.kt` | Model-supported walkway/indoor hazards in `coco_labels.txt` (`bench`, `couch`, `potted plant`, `fire hydrant`, `stop sign`, `parking meter`, `train`, `dog`, `toilet`, `sink`, `oven`, `tv`, `umbrella`) lacked explicit priority/semantic mapping and fell back to `LOW` (`BACKGROUND_INFO`). |
| **No semantic/spatial gating for low-relevance clutter** | `DecisionEngine.kt` Step 4 | Small peripheral `FAR` general objects (e.g., `cup`, `book`, `mouse`, `fork`, `spoon`, `toothbrush`) entered `relevantObstacles` and competed for spoken alert slots. |
| **Omission of `ProximityLevel` & center-zone overlap in sorting** | `DecisionEngine.kt` Step 5 | `sortedCandidates` ignored `ProximityLevel` (`NEAR` vs `MEDIUM` vs `FAR`) and OD-3B `centerOverlapFraction`. A `FAR` `dining table` (`rank=110`) always outranked a `NEAR` central `chair` (`rank=90`), and proximity could not break ties even between objects of the same priority tier. |
| **Raw `rank` vs ordinal mismatch hazard on `ProximityLevel`** | `ProximityLevel.kt` | `ProximityLevel` declared `NEAR` at ordinal `0` and `FAR` at ordinal `2`, with no explicit numeric severity rank field. |
| **Unfinished Phase 2R USB cleanup (Baseline Task 0)** | `app/src/debug/.../AndroidUvcPreviewBackend.kt`, `camera/uvc/DirectUvcContract.kt`, `camera/usb/UsbDeviceDiagnostics.kt` | Deferred USB UVC integration files remain in the current working tree. Left untouched per OD-3C constraints; any remaining USB build issues are isolated from NAVIGATE OD-3C logic. |

---

## 3. Canonical Class-Label Mapping

In `DecisionConfig.kt`:

- **`SUPPORTED_COCO_LABELS`**: Exact set of the **80 COCO labels** from `app/src/main/assets/models/coco_labels.txt` (indices `0..79`).
- **Removed non-model classes**: Removed `"door"` and `"stairs"` from `DEFAULT_PRIORITY_ORDER` and `DEFAULT_CLASS_PROXIMITY_THRESHOLDS` so synthetic/unsupported classes are never promoted.
- **Deduplicated `DEFAULT_PRIORITY_ORDER`**: Removed redundant aliases (`"table"`, `"bag"`) from `DEFAULT_PRIORITY_ORDER` so each canonical COCO label appears once.
- **Compatibility `normalizeClassName()`**: Maps legacy test/fixture shorthand aliases (`"table" -> "dining table"`, `"bag" -> "backpack"`) cleanly at lookup time while preserving `AlertCandidate.className` (from `Detection.label`) so speech formatting keeps valid display strings (e.g., `"dining table, medium, ahead"`).
- **New `DecisionConfig` helpers**:
  - `canonicalClassName(className: String): String`
  - `isSupportedCocoClass(className: String): Boolean`

---

## 4. Semantic Relevance Classification

Introduced `ObstacleSemanticCategory` in `app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt` and centralized `DEFAULT_SEMANTIC_CATEGORIES` across all 80 COCO classes in `DecisionConfig.kt`:

| `ObstacleSemanticCategory` (`tierRank`) | Covered COCO Classes (80-label aligned) | Baseline `AlertPriority` |
| :--- | :--- | :--- |
| **`PEOPLE` (5)** | `person` | `URGENT` |
| **`VEHICLES` (4)** | Ground: `car`, `bus`, `truck`, `train`, `motorcycle`, `bicycle` (`HIGH`); Other: `boat`, `airplane` (`MEDIUM`) | `HIGH` / `MEDIUM` |
| **`PHYSICAL_OBSTRUCTIONS` (3)** | `bench`, `fire hydrant`, `stop sign`, `parking meter`, `potted plant`, `suitcase`, `backpack`, `handbag`, `umbrella`, `skis`, `snowboard`, `skateboard`, `surfboard` | `MEDIUM` |
| **`ANIMALS` (3)** | `dog`, `cat`, `horse`, `sheep`, `cow`, `elephant`, `bear`, `zebra`, `giraffe` (`MEDIUM`); `bird` (`LOW`) | `MEDIUM` / `LOW` |
| **`FURNITURE_AND_FIXTURES` (2)** | `dining table`, `chair`, `couch`, `bed`, `refrigerator`, `toilet`, `sink`, `oven`, `microwave`, `tv` | `MEDIUM` |
| **`GENERAL_OBJECTS` (1)** | Remaining 39 small/tabletop/food/personal COCO items (`cup`, `bottle`, `book`, `cell phone`, `laptop`, `fork`, `spoon`, `toothbrush`, `traffic light`, etc.) + unknown/unmapped labels | `LOW` (`defaultPriority`) |

Unknown/unmapped class strings safely default to `GENERAL_OBJECTS` (`LOW`) via `DecisionConfig.getSemanticCategory()`. Custom non-default `DecisionConfig(priorityOrder = ...)` configurations continue to honor custom list indexing for backward compatibility.

---

## 5. Spatial Relevance Policy

`DefaultDecisionEngine.process()` (`DecisionEngine.kt`, Step 4) integrates OD-3B `SpatialAssessment` alongside semantic classification without treating size or class alone as danger or collision probability:

1. **Central relevance flag**:
   `isCenterRelevant = (track.lastPosition == HorizontalPosition.CENTER) || (centerOverlapFraction >= config.relevantCenterOverlapThreshold)` (default `0.15f`).
   Objects whose centroids are slightly outside the center sector still receive central consideration when `>= 15%` of their width overlaps `[leftZoneBoundary, rightZoneBoundary]`.
2. **Spatial context priority promotion (physical categories only)**:
   When `proximity == ProximityLevel.NEAR && isCenterRelevant`:
   - `VEHICLES` -> elevated to `AlertPriority.URGENT`.
   - `PHYSICAL_OBSTRUCTIONS`, `ANIMALS`, `FURNITURE_AND_FIXTURES` -> elevated from `MEDIUM` to `AlertPriority.HIGH`.
   - `GENERAL_OBJECTS` are **not** escalated above `LOW`, ensuring close tabletop clutter (e.g., a close `cup`) never displaces real physical obstacles (`person`, `chair`, `car`).
3. **General-object clutter suppression (`evaluateGeneralObjectSuppressionReason`)**:
   - Peripheral `FAR` `GENERAL_OBJECTS` (`proximity == FAR && !isCenterRelevant`) -> gated as `CandidateRelevanceState.SUPPRESSED_IRRELEVANT`.
   - Low-confidence off-center `GENERAL_OBJECTS` (`confidence < config.minGeneralObjectConfidence && !isCenterRelevant && proximity != NEAR`, default `0.50f`) -> gated as `CandidateRelevanceState.SUPPRESSED_IRRELEVANT`.
   - Central or closer `GENERAL_OBJECTS` (`CENTER`, overlapping center, `NEAR`, or `MEDIUM` with sufficient confidence) remain eligible so relevant close/central objects are not silently dropped solely by class.
4. **Uncertainty preservation**: High spatial uncertainty (`SpatialUncertainty.HIGH`) does not suppress relevant candidates and continues to use `AlertMessageFormatter.formatWithUncertainty()` (`"possible ..."`).

---

## 6. Final Candidate Ranking Algorithm

`DefaultDecisionEngine.process()` (Step 5 comparator) ranks active, confirmed, non-gated candidates deterministically in strict order:

1. **Observation validity & freshness**: Current-cycle observed tracks (`lastObservationAgeMs == 0L`) and smaller `lastObservationAgeMs` rank first.
2. **Effective `AlertPriority` tier**: `priority.rank` descending (`URGENT(40) > HIGH(30) > MEDIUM(20) > LOW(10)`).
3. **Relative proximity (`ProximityLevel.rank`)**: `NEAR(3) > MEDIUM(2) > FAR(1)` — **fixes the OD-1/OD-3C defect where `ProximityLevel` was ignored during sorting**.
4. **Center-zone relevance**: `isCenterRelevant` (`1 > 0`), then `centerOverlapFraction` descending.
5. **Semantic relevance & canonical class order**: `semanticCategory.tierRank` descending (`PEOPLE > VEHICLES > PHYSICAL_OBSTRUCTIONS/ANIMALS > FURNITURE_AND_FIXTURES > GENERAL_OBJECTS`), then canonical `priorityRank` descending.
6. **Track & detection stability**: Confirmed stability (`observationCount >= minimumStableObservations`), `observationCount` descending, `confidence` descending, `apparentArea` descending.
7. **Deterministic tie-breaking**: `position.ordinal` ascending (`LEFT`, `CENTER`, `RIGHT`), `canonicalClassName` ascending, `trackId` ascending.

Missing (`TEMPORARILY_MISSING`) and expired (`EXPIRED`) tracks are excluded before Step 4 and cannot produce candidates or stale rankings.

---

## 7. Selection and Suppression Rules

Introduced `CandidateRelevanceState` (`AlertCandidate.kt`) to preserve separation between visual relevance and speech scheduling:

- `SUPPRESSED_TRANSIENT`: Stabilizing tracks (`< minimumStableObservations`). Recorded in `candidateDiagnostics`, excluded from `relevantObstacles` and `selectedAlerts`.
- `SUPPRESSED_IRRELEVANT`: Gated `GENERAL_OBJECTS` (peripheral `FAR` / low-confidence off-center). Recorded in `candidateDiagnostics`, counted in `suppressedCount`, excluded from `relevantObstacles` and `selectedAlerts`.
- Ranked candidates (`rankedRelevantObstacles` -> `DecisionResult.relevantObstacles`, 1-based `rankingPosition`):
  - `SUPPRESSED_COOLDOWN`: Duplicate `deduplicationKey` in same cycle or within `cooldownPeriodMs`; retained in `relevantObstacles` for HUD visibility without flicker.
  - `ELIGIBLE`: Added to `selectedAlerts` (up to `maxSelectedAlerts`, default `2`).
  - `SUPPRESSED_CAPACITY`: Ranked beyond `maxSelectedAlerts`.
- Step 7 (`newAlertEvents`) still enforces per-track position/proximity escalation filtering before dispatching to `SpeechEventArbitrator`, tracked separately in `speechEligibleCount`.
- Mode exit, camera unavailability, and `resetTracking()` continue to clear `trackedObjects`, `lastAlertTimestamps`, and `lastSpokenPositions`.

---

## 8. Configuration Changes

Added to `DecisionConfig` (`app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionConfig.kt`):

| Parameter | Default | Purpose |
| :--- | :--- | :--- |
| `relevantCenterOverlapThreshold` | `0.15f` | Minimum horizontal overlap with `[leftZoneBoundary, rightZoneBoundary]` for an off-center box to count as center-relevant. |
| `minGeneralObjectConfidence` | `0.50f` | Minimum confidence required for non-central, non-`NEAR` `GENERAL_OBJECTS`. |
| `semanticCategories` | `DEFAULT_SEMANTIC_CATEGORIES` | Injects centralized 80-COCO-class semantic map (with `init` validation of `[0.0, 1.0]` bounds). |

Updated `DEFAULT_CLASS_PROXIMITY_THRESHOLDS` to include model-supported ground/indoor classes (`bench`, `couch`, `fire hydrant`, `stop sign`, `parking meter`, `potted plant`, `dog`, `toilet`, `sink`, `oven`, `tv`, `suitcase`, `backpack`, `handbag`, `umbrella`, etc.) while keeping existing `DEFAULT_TALL_THRESHOLDS`, `DEFAULT_MEDIUM_THRESHOLDS`, and `DEFAULT_SMALL_THRESHOLDS`.

---

## 9. Example Scenarios and Expected Behavior

*(Code-traced expectations; not yet runtime-executed.)*

1. **`chair` (`NEAR`, `CENTER`) vs `dining table` (`FAR`, `RIGHT`)**: Both are `FURNITURE_AND_FIXTURES` (`MEDIUM` baseline); spatial escalation promotes `chair` to `HIGH`, and even within the same tier `ProximityLevel.NEAR (3) > FAR (1)` and center relevance place `chair` at rank `#1`.
2. **`bench` (`NEAR`, `CENTER`) vs `car` (`FAR`, `RIGHT`, `0%` center overlap)**: `bench` promotes to `HIGH` (`NEAR` + center-relevant) alongside `car` (`HIGH`); `ProximityLevel` (`NEAR > FAR`) and center relevance rank `bench` ahead of peripheral `FAR` `car`.
3. **`cup` (`FAR`, `RIGHT`, `0%` overlap) alongside `person` (`MEDIUM`, `CENTER`)**: `cup` is gated as `SUPPRESSED_IRRELEVANT` (`GENERAL_OBJECTS`, peripheral `FAR`) before ranking and never enters `relevantObstacles` or `selectedAlerts`.
4. **`person` (`MEDIUM`, `CENTER`), `chair` (`FAR`, `LEFT`), `cup` (`NEAR`, `RIGHT`)**: Matches `ProximityEstimationTest.testJ` — `person` (`URGENT`) ranks `#1`, `chair` (`MEDIUM`) ranks `#2`, and `cup` (`LOW`) ranks `#3` (`SUPPRESSED_CAPACITY`), preventing small close general objects from displacing physical obstacles.
5. **Two `chair`s (`CENTER` vs `LEFT`) in speech cooldown**: Selected candidate in cooldown transitions to `SUPPRESSED_COOLDOWN` in diagnostics while remaining in `relevantObstacles` for HUD rendering.

---

## 10. Diagnostic Additions

- **`CandidateDiagnosticSnapshot`** (`DecisionEngine.kt`): Exposes `trackId`, `canonicalClassName`, `semanticCategory`, `proximity`, `centerOverlapPercent`, `stabilizedDirection`, `uncertainty`, `priority`, `relevanceState`, `rankingPosition`, and `reason`.
- **`TrackingDiagnostics`** (`DecisionEngine.kt`): Added `rankedCandidateCount`, `relevantObstacleCount`, `speechEligibleCount`, `selectedAlertCount`, `suppressedCandidateCount`, and bounded `candidateDiagnostics`.
- **`YoloFrameAnalyzer.kt`**: Passes `decisionResult.trackingDiagnostics.speechEligibleCount` explicitly into `YoloDebugState.eligibleSpeechCandidateCount`.
- **`CameraManager.buildDiagnosticReport()`**: Appends `relevance:` summary counts and per-candidate `cand#id:` trace lines; no per-frame Logcat spam added.
- **`CameraTestScreen.kt`**: Displays `Relevance (rel/sel/sup)` and `Top candidate #...` lines in the diagnostic panel; `CameraAssistanceScreen.kt` kept uncluttered.

---

## 11. Modified Files

| File | Summary of OD-3C Changes |
| :--- | :--- |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityLevel.kt` | Added explicit `val rank: Int` (`NEAR=3, MEDIUM=2, FAR=1`). |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt` | Added `ObstacleSemanticCategory`, `CandidateRelevanceState`, and canonical/relevance fields to `AlertCandidate`. |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionConfig.kt` | Normalized 80 COCO labels, removed non-COCO `"door"`/`"stairs"` & duplicate aliases from `DEFAULT_PRIORITY_ORDER`, added semantic category mapping & relevance config fields. |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt` | Added `CandidateDiagnosticSnapshot`, extended `TrackingDiagnostics`, implemented OD-3C gating/escalation, deterministic comparator, and selection-state separation. |
| `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` | Wired `speechEligibleCount` to `YoloDebugState.eligibleSpeechCandidateCount`. |
| `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | Extended `buildDiagnosticReport()` with OD-3C summary and candidate diagnostics. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | Added concise relevance metrics to the Camera Test diagnostics card. |

---

## 12. Threading and Lifecycle Considerations

- All classification, spatial relevance evaluation, sorting, and snapshot creation execute inside `DefaultDecisionEngine.process()` under `synchronized(lock)` on the existing throttled `YoloFrameAnalyzer` executor thread (~5 FPS cap); zero UI-thread work and zero extra Bitmap/interpreter work were added.
- Candidate storage is bounded by `DecisionConfig.maxActiveTracks` (`32`) and `DetectorConfig.maxDetections` (`20`).
- `resetTracking()` / session invalidation clears all active tracks, cooldown maps, and spoken-position history cleanly.
- Shared `SpeechEventArbitrator`, `SpeechController`, `READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, and `SOS` logic were not altered.

---

## 13. Safety Limitations

- Semantic classification and spatial ranking remain **heuristic assistive aids** limited to the 80 COCO classes in `yolov8n.tflite`.
- Unsupported hazards (`door`, `stairs`, steps, drop-offs, potholes, low-hanging branches, transparent glass) are **not detected** and must not be inferred as safe.
- Camera-relative horizontal zones (`LEFT`/`CENTER`/`RIGHT`) do not verify true pedestrian walking direction or clear side paths.
- Bounding-box heuristics and monocular proximity cannot measure physical distance in meters/centimeters or collision probability.
- VisionEye must always be presented strictly as a secondary complement to a white cane or guide dog.

---

## 14. Remaining Uncertainties

- **Unverified compilation & unit tests**: No Gradle build or JVM/Android test suite execution was run. Static constructor/caller review matched all existing call sites in `app/src/main`, `app/src/test`, and `app/src/androidTest` (`DecisionEngineTest`, `NavigationAlertEngineTest`, `NavigationSpeechSynchronizationTest`, `ProximityEstimationTest`, `SpeechEventArbitratorTest`, `NavigationWorkflowsUiTest`), but Android Studio compilation must verify this.
- **Threshold calibration**: `relevantCenterOverlapThreshold = 0.15f` and `minGeneralObjectConfidence = 0.50f` are initial engineering values requiring physical corridor/outdoor validation on the POCO F5.
- **Unresolved deferred USB tree state**: Pre-existing modified UVC files (`AndroidUvcPreviewBackend.kt`, `DirectUvcContract.kt`, `UsbDeviceDiagnostics.kt`) remain in the working tree from before OD-3C.
- **Announcement sequencing (OD-3D)**: Multi-object spoken queue phrasing and cadence optimization remain intentionally deferred to OD-3D.

---

## 15. Manual Android Studio Validation Plan

Execute manually in Android Studio using the **POCO F5**:

1. **Gradle Sync & Build**: Open `VisionEye` in Android Studio (Java 21 JBR at `D:\UserData\AndriodStudio\jbr`), run **Build -> Make Project** (`debug` variant), and resolve any pre-existing UVC issues separately if needed.
2. **Unit Tests**: Right-click `app/src/test/java/com/bibin/visioneye/fusion/decision/` and `.../speech/` in Android Studio and run:
   - `DecisionEngineTest`
   - `NavigationAlertEngineTest`
   - `NavigationSpeechSynchronizationTest`
   - `ProximityEstimationTest`
   - `SpeechEventArbitratorTest`
   Verify all existing assertions pass without relaxed checks.
3. **Physical POCO F5 Checks (`CameraTestScreen` & `CameraAssistanceScreen` in `NAVIGATE` mode)**:
   - **Peripheral small clutter**: Place a `cup` or `book` on the far left/right at >2–3 m (`FAR`); verify `CameraTestScreen` shows `SUPPRESSED_IRRELEVANT` and TTS remains silent.
   - **Central obstruction priority**: Place a `chair` or `bench` close in the center while a `person` or `car` is `FAR` in the periphery; verify `chair`/`bench` (`NEAR`) ranks ahead of peripheral `FAR` furniture/vehicles in `Relevant` diagnostics.
   - **Small close `cup` vs real `chair`/`person`**: Hold a `cup` close to the camera alongside a `person` or `chair` in view; verify `person`/`chair` still outranks `cup` in `selectedAlerts`.
   - **HUD stability during cooldown**: Keep a `chair` stationary across >3 seconds; verify bounding-box overlay remains visible (`relevantObstacles`) even while speech is in cooldown (`SUPPRESSED_COOLDOWN`).
   - **Cross-mode check**: Switch rapidly `NAVIGATE -> READ -> CURRENCY -> PEOPLE -> NAVIGATE` and confirm no `NAVIGATE` alerts leak into other modes and tracking resets cleanly.

---

## 16. Git Diff Summary

Working tree status (`git status --short` / `git diff --stat`) at completion of OD-3C covers 47 tracked modified/deleted entries plus untracked `camera/frame/` and `docs/`, totaling `+3841 / -670` lines across cumulative OD-2, OD-3A, OD-3B, and OD-3C work plus pre-existing workspace changes.

Specifically modified during **OD-3C**:
- `app/src/main/java/com/bibin/visioneye/fusion/decision/ProximityLevel.kt`
- `app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt`
- `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionConfig.kt`
- `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt`
- `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt`
- `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt`
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt`
- `docs/modes/OD_3C_OBSTACLE_RELEVANCE_REPORT.md` (created)
