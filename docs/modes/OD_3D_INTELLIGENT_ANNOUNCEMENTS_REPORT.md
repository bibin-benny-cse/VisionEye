# VisionEye — OD-3D: Intelligent Obstacle Announcement Policy Report

> **Scope & Verification Notice**: This report documents **source-code modifications and static analysis** completed during **OD-3D**. Per project constraints (`AGENTS.md`, `.agents/rules/development-rules.md`), **no Gradle builds, JVM unit tests, instrumentation tests, or emulator runs were executed**, and physical validation on the **POCO F5** has not yet been performed. All compilation and runtime claims remain subject to manual verification in Android Studio.

---

## 1. Previous Announcement Lifecycle

Before OD-3D, spoken obstacle feedback moved through the following sequence:

1. **Candidate Selection (`DefaultDecisionEngine.process()` Steps 4–7)**:
   - Ranked `relevantObstacles` -> `selectedAlerts` (cooldown + `maxSelectedAlerts = 2`) -> Step 7 emitted `newAlertEvents` only when `track.lastSpokenPosition` changed or `ProximityLevel` escalated (`FAR -> MEDIUM`, `FAR/MEDIUM -> NEAR`).
   - `track.lastSpokenPosition` and `track.lastSpokenProximity` were recorded synchronously in Step 7 regardless of whether downstream TTS accepted, queued, started, or cancelled the event.
2. **Dispatch (`YoloFrameAnalyzer.analyze()`)**:
   - Submitted `decisionResult.newAlertEvents` sequentially via `speechEventArbitrator.submit(alertsToSubmit)`.
3. **Arbitration (`DefaultSpeechEventArbitrator`)**:
   - Used class+zone+proximity semantic keys (`"${alert.className}|${alert.position.name}|${alert.proximity.name}"`) without track IDs or session generations.
   - Marked `recordSpokenKeyLocked(key, now)` immediately when `speechController.submit(event).accepted` was true (before `onUtteranceStarted` / `onUtteranceCompleted`).
   - Used wall-clock `System.currentTimeMillis()` by default in `YoloFrameAnalyzer` while `DecisionEngine` used `SystemClock.uptimeMillis()`, and retained keys for `DEFAULT_SPOKEN_KEY_RETENTION_MS = 30_000L`.
   - `SpeechEvent.sessionId` was omitted (`null`).

---

## 2. Confirmed Defects

| Defect | Source Location | Root Cause & Impact |
| :--- | :--- | :--- |
| **Premature spoken suppression on queue acceptance** | `SpeechEventArbitrator.kt` (`startSpeakingLocked`), `DecisionEngine.kt` Step 7 | `recordSpokenKeyLocked()` ran immediately on `submission.accepted`, and `DecisionEngine` updated `lastSpokenPosition` before playback callbacks. An utterance cancelled, errored, or dropped before starting still left its key/track marked spoken. |
| **Semantic key collision & 30s repetition risk** | `SpeechEventArbitrator.kt` (`getSemanticKey`, `DEFAULT_SPOKEN_KEY_RETENTION_MS = 30_000L`) | Keying solely by `"class|position|proximity"` without `trackId` meant a `30_000L` TTL could unnecessarily re-announce an unchanged continuously visible track after 30s while conversely blocking newly encountered tracks of the same class/zone until expiration callbacks cleared the shared key. |
| **FIFO queue starvation & stale pending tracks** | `SpeechEventArbitrator.kt` (`pendingQueue`) | Pending items sat in a plain `ArrayDeque`; higher-priority escalating items were appended behind lower-priority pending speech, and queued alerts for tracks that vanished in subsequent frames were not evicted until dequeued for playback. |
| **Clock-domain hazard & missing `sessionId`** | `YoloFrameAnalyzer.kt`, `SpeechEventArbitrator.kt` | `DefaultSpeechEventArbitrator` defaulted to `System.currentTimeMillis()` while `DecisionEngine` used monotonic `uptimeMillis()`. Neither obstacle alerts nor availability notices populated `SpeechEvent.sessionId`. |
| **Priority escalation ignored for re-eligibility** | `DecisionEngine.kt` Steps 6 & 7 | Step 7 only checked position change and `ProximityLevel` escalation (`FAR -> MEDIUM`, `* -> NEAR`); priority escalation or off-center corridor entry could remain blocked by cooldown or unchanged-position guards. |
| **Stale derived fields in `YoloDebugState.copy()`** | `YoloFrameAnalyzer.kt` (`YoloDebugState`) | `primaryAlert`, `alertStatus`, `isInSpeechCooldown`, and `activeDetectionCount` were constructor parameters initialized via default expressions, so calling `YoloDebugState.copy(relevantObstacles = ...)` without overriding them preserved stale `primaryAlert` and `alertStatus`. |

---

## 3. Announcement Eligibility Policy

Updated `DefaultDecisionEngine.process()` (`DecisionEngine.kt`) Steps 6–7:

- An obstacle becomes eligible in `newAlertEvents` only when its track is **confirmed** and **current-cycle observed** (`TEMPORARILY_MISSING` and `EXPIRED` tracks are excluded) AND at least one of the following holds:
  1. **New confirmed track or direction change**: `track.lastSpokenPosition == null || track.lastSpokenPosition != candidate.position`.
  2. **Relative proximity escalation**: `FAR -> MEDIUM`, `FAR -> NEAR`, or `MEDIUM -> NEAR`. Downgrades (`NEAR -> MEDIUM/FAR`) remain silent.
  3. **Priority escalation**: `track.lastSpokenPriority != null && candidate.priority.rank > track.lastSpokenPriority!!.rank`. Step 6 also allows priority-escalated confirmed tracks to bypass normal cooldown repetition suppression.
  4. **Meaningful center-corridor entry**: Off-center track whose `centerOverlapFraction` rises to `>= config.relevantCenterOverlapThreshold + 0.10f` (`0.25f`) after previously being non-central (`!track.lastSpokenCenterRelevant`).
- Every emitted `AlertCandidate` in `newAlerts` receives an explicit `escalationReason` string for diagnostics.
- Implemented `onTrackAnnouncementNotSpoken(trackId)` on `DecisionEngine` / `DefaultDecisionEngine` so rejected, expired, or cancelled-before-start utterances restore that track's speech eligibility cleanly without modifying unit-test calls that invoke `engine.process()` directly without TTS callbacks.

---

## 4. Speech Formatting Rules

Preserved `AlertMessageFormatter.format()`, `formatWithUncertainty()`, and `formatCapitalized()` (`AlertCandidate.kt`) for existing test/diagnostic message compatibility, and added deterministic OD-3D speech templates populated in `AlertCandidate.spokenMessage`:

- **`AlertMessageFormatter.formatSpoken(...)`**:
  - Camera-relative phrases only: `"ahead"`, `"on the left"`, `"on the right"`.
  - Concise templates: `"Person ahead."`, `"Chair on the left."`, `"Car on the right."`, `"Car close ahead."`, `"Chair far on the left."`.
  - Uncertainty preservation (`SpatialUncertainty.HIGH`): `"Possible person close ahead."`, `"Possible chair on the left."`, or `"Possible nearby obstacle."` if label is blank.
  - Strictly excludes model confidence percentages, metric units, `"path clear"`, `"safe"`, navigation turn commands, `"approaching"`, and collision predictions.
- **`AlertMessageFormatter.formatGroupedSameClass(...)` & `pluralizeLabel(...)`**:
  - Deterministic plurals (`"person" -> "people"`, `"bus" -> "buses"`, `"bench" -> "benches"`, etc.), producing e.g. `"Two people ahead."`, `"Two chairs close on the left."`.
- **`AlertMessageFormatter.formatMultiClause(...)`**:
  - Joins at most 2 concise clauses with period boundaries (`"Person ahead. Chair on the left."`).

---

## 5. Multi-Object Grouping / Sequencing Strategy

Implemented **`DefaultSpeechEventArbitrator.submitObstacleBatch(alerts, activeTrackIds, sessionGeneration)`** (`SpeechEventArbitrator.kt`) reusing the **single-channel arbitrator queue** (no second queue created):

1. Filters stale sessions (`sessionGeneration != currentSessionGeneration`) and evicts stale queued alerts whose track IDs are missing from `activeTrackIds`.
2. Filters duplicate or cooling-down candidates while allowing explicit escalations through.
3. **Same-class grouping**: Distinct confirmed tracks (`trackId != null`, distinct `trackId`) sharing identical `(canonicalClassName, position, proximity)` collapse (up to `MAX_SAME_CLASS_GROUP = 3`) into a single spoken phrase using `formatGroupedSameClass(...)`, retaining all `groupedTrackIds` and the highest `AlertPriority` among included tracks.
4. **Bounded multi-clause combination**: Caps output at `MAX_GROUPED_CLAUSES = 2` distinct phrases per frame (`formatMultiClause(...)`), adopting the lead priority, concatenated `groupedTrackIds`, and first `escalationReason`.
5. Legacy `SpeechEventArbitrator.submit(alerts: List<AlertCandidate>)` retains 1-by-1 sequential submission so existing `SpeechEventArbitratorTest` expectations remain intact.

---

## 6. Duplicate Suppression Behavior

In `DefaultSpeechEventArbitrator`:

- **Track-scoped semantic keys (`trackId != null`)**:
  - Single tracks use `"t${trackId}|${canonicalClassName}|${position.name}|${proximity.name}"`.
  - Grouped tracks use `"g[${sortedIds}]|${canonicalClassName}|${position.name}|${proximity.name}"`.
  - Active track history retention uses `TRACK_ACTIVE_KEY_RETENTION_MS = 120_000L` while live, preventing 30-second repetition floods for a stationary visible object, and is **cleared immediately** when `DecisionEngine` reports track expiration via `onTrackDisappeared(trackId)`.
- **Short class/zone anti-chatter cooldown (`DEFAULT_CLASS_ZONE_COOLDOWN_MS = 2_500L`)**:
  - Prevents rapid micro-flicker track ID recreation from repeating `"Chair on the left."` within 2.5s while avoiding a 30s block against genuine new encounters. Bypassed on explicit escalations and `HIGH`/`URGENT` priorities.
- **Un-tracked legacy callers (`trackId == null`)**:
  - Retain `"${className}|${position.name}|${proximity.name}"` and `spokenKeyRetentionMs` (`30_000L`) plus `onAlertKeyDisappeared` / `onObjectDisappeared`.

---

## 7. Priority Escalation Behavior

- **`DecisionEngine`**: Escalates `newAlertEvents` on proximity increases, `AlertPriority` tier promotions (Bypassing Step 6 cooldown), or meaningful central-corridor entry, annotating `escalationReason`.
- **`DefaultSpeechEventArbitrator.enqueueOrReplacePendingLocked()`**:
  - Before appending a new candidate to `pendingQueue`, drops expired items (`ageMs > pendingAlertMaxAgeMs`) and stale lower-priority pending obstacle items superseded by an escalated/higher-priority candidate.
  - Inserts strictly higher `SpeechPriority` items at the front of `pendingQueue` without thrashing or interrupting active equal/higher-priority utterances on minor confidence noise.
- **`DefaultSpeechController`**: Preserves `IMMEDIATE_SAFETY` for `SOS` / `COLLISION_WARNING`, `USER_REQUESTED` for explicit user voice queries/OCR, and `HIGH`/`NORMAL`/`BACKGROUND_INFO` preemption rules across all modes without classifying monocular visual proximity as a verified `SOS` emergency.

---

## 8. Pending Announcement Expiration

- `YoloFrameAnalyzer` runs `DefaultSpeechEventArbitrator` with `safeMonotonicMs()` (`SystemClock.uptimeMillis()`).
- Inside `startSpeakingLocked()`, age is measured monotonically (`ageMs = now - enqueuedTimestampMs`) and passed to `DefaultSpeechController.submit()` with `createdAtMs = speechController.currentClockMs()` and `ttlMs = (pendingAlertMaxAgeMs - ageMs).coerceAtLeast(1L)`, eliminating monotonic vs wall-clock epoch mismatch bugs.
- Every frame (`submitObstacleBatch` / `onFrameHeartbeat`) and every queue advance checks pending item age (`<= pendingAlertMaxAgeMs = 4000L`), active utterance callback timeout (`activeUtteranceTimeoutMs = 10000L`), session generation, and whether queued `trackIds` still exist in `activeTrackIds`, evicting disappeared or expired items before playback starts.

---

## 9. Speech Acceptance vs. Actual Playback Handling

In `DefaultSpeechEventArbitrator`:

- **Proposed**: Recorded as `latestProposedMessage` on `submitSingleLocked()`.
- **Accepted**: When `speechController.submit(event).accepted == true`, updates `latestAcceptedMessage` **without** marking the semantic/track key permanently spoken.
- **Started**: On `onUtteranceStarted(utteranceId)` (correlated with both `activeUtteranceId` and `activeUtteranceSessionGen`), sets `activeUtteranceStarted = true`, updates `latestStartedMessage`, records `lastAnnouncementAgeMs`, and calls `recordSpokenMetadataLocked()`.
- **Completed**: On `onUtteranceCompleted(utteranceId)`, sets `lastCompletedMessage` and confirms spoken metadata.
- **Rejected, Expired, Cancelled Before Start, or Errored Before Start**: Removes temporary `activeOrPendingKeys` entries and invokes `rejectedOrCancelledCallback` outside `lock` so `YoloFrameAnalyzer` -> `decisionEngine.onTrackAnnouncementNotSpoken(trackId)` restores eligibility for live tracks.

---

## 10. Session Invalidation

- Added `invalidateSession(sessionId: String)` and `currentSessionId(mode: VisionMode)` to `SpeechController` / `DefaultSpeechController`.
- `YoloFrameAnalyzer.activateSession()` binds `DefaultSpeechEventArbitrator.beginSession(sessionId, gen)` to the current `VisionMode.NAVIGATE` session ID and generation.
- `YoloFrameAnalyzer.announceNavigateUnavailable()` / `announceNavigateNotice()` and `DefaultSpeechEventArbitrator.startSpeakingLocked()` attach `sessionId` to `SpeechEvent`.
- `DefaultSpeechEventArbitrator.clear()` invalidates `activeSessionId` in `DefaultSpeechController`, stopping obsolete `SpeechSource.OBSTACLE` audio and rejecting pending/callback events from prior sessions (`activeUtteranceSessionGen != currentSessionGeneration`).

---

## 11. `YoloDebugState` Consistency Review

Reviewed every constructor and `.copy(...)` call site for `YoloDebugState` across `app/src`:

- Converted derived properties in `YoloDebugState` (`YoloFrameAnalyzer.kt`) from default constructor parameters to **computed getters**:
  - `primaryAlert` (`relevantObstacles.firstOrNull() ?: selectedAlerts.firstOrNull()`)
  - `alertStatus` (`ACTIVE`, `COOLDOWN`, `STABILIZING`, `IDLE`)
  - `isInSpeechCooldown` (`relevantObstacles.isNotEmpty() && selectedAlerts.isEmpty()`)
  Calling `.copy(relevantObstacles = ...)` can no longer leave `primaryAlert` or `alertStatus` out of sync.
- Cleaned `ensureInitializedAsync()` and `retryInitialization()` `.copy(...)` calls to clear stale `detections`, `selectedAlerts`, `relevantObstacles`, `suppressedAlertCount`, and `newAlertEvent` while entering `INITIALIZING`.
- Cleaned `onFrameStalled()`, `onCameraUnavailable()`, and `reset()` to populate fresh `announcementDiagnostics = speechEventArbitrator?.state?.value ?: SpeechArbitratorState()`.
- Preserved separation of camera readiness, detector readiness, current detections, relevant obstacles, selected speech candidates, and TTS state.

---

## 12. Diagnostic Additions

Added **`SpeechArbitratorState` extensions** (`SpeechEventArbitrator.kt`) surfaced via `YoloDebugState.announcementDiagnostics`:

- Tracked lifecycle fields: `sessionId`, `sessionGeneration`, `latestProposedMessage`, `latestAcceptedMessage`, `latestStartedMessage`, `lastCompletedMessage`, `latestSuppressionReason`, `duplicateSuppressionCount`, `expiredAnnouncementCount`, `interruptedAnnouncementCount`, `lastAnnouncementAgeMs`, `associatedTrackIds`, `priorityEscalationReason`.
- Combined with OD-3C `TrackingDiagnostics` (`rankedCandidateCount`, `relevantObstacleCount`, `speechEligibleCount`, `selectedAlertCount`, `suppressedCandidateCount`).
- Exposed cleanly in `CameraManager.buildDiagnosticReport()` (`announcements:` block) and `CameraTestScreen.kt` (`Announcements (dup/exp/intr)` and `Speech state (acc/start/done)`), without adding per-frame Logcat spam or cluttering `CameraAssistanceScreen.kt`.

---

## 13. Modified Files

| File | Summary of OD-3D Changes |
| :--- | :--- |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/AlertCandidate.kt` | Added `spokenMessage`, `groupedTrackIds`, `escalationReason` to `AlertCandidate`; added `formatSpoken`, `formatGroupedSameClass`, `formatMultiClause`, `pluralizeLabel` to `AlertMessageFormatter`. |
| `app/src/main/java/com/bibin/visioneye/fusion/decision/DecisionEngine.kt` | Extended `TrackedObject` (`lastSpokenPriority`, `lastSpokenCenterRelevant`), added priority escalation cooldown bypass & center-corridor entry triggers in Steps 6–7, populated `spokenMessage` & `escalationReason`, implemented `onTrackAnnouncementNotSpoken()`. |
| `app/src/main/java/com/bibin/visioneye/speech/SpeechController.kt` | Added `currentClockMs()`, `currentSessionId()`, and `invalidateSession()` default contract methods. |
| `app/src/main/java/com/bibin/visioneye/speech/DefaultSpeechController.kt` | Implemented `currentClockMs()`, `currentSessionId()`, and `invalidateSession(sessionId)` to purge stale intra-mode sessions. |
| `app/src/main/java/com/bibin/visioneye/speech/SpeechEventArbitrator.kt` | Extended `SpeechArbitratorState` & `QueuedSpeechAlert`; added `submitObstacleBatch()`, bounded same-class/multi-clause grouping, track-scoped semantic keys + class/zone short cooldown, monotonic clock/TTL sync, disappearance/stale queue eviction, accept-vs-started playback separation, and session-generation callback fencing. |
| `app/src/main/java/com/bibin/visioneye/ai/YoloFrameAnalyzer.kt` | Converted `YoloDebugState` derived properties (`primaryAlert`, `alertStatus`, `isInSpeechCooldown`) to computed getters, added `announcementDiagnostics`, wired `submitObstacleBatch()`, `onTrackDisappeared()`, `beginSession()`, monotonic arbitrator clock, `.copy()` cleanups, and unspoken-track restoration callback. |
| `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | Added `announcements:` diagnostic summary line in `buildDiagnosticReport()`. |
| `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | Displayed concise announcement lifecycle counters and `acc/start/done` phrases in diagnostics card. |
| `docs/modes/OD_3D_INTELLIGENT_ANNOUNCEMENTS_REPORT.md` | Created this implementation report. |

---

## 14. Cross-Mode Regression Considerations

- **`READ`, `CURRENCY`, `PEOPLE`, `NAVIGATION`, `SOS`**: Unchanged. `DefaultSpeechController` continues to isolate modes via `currentActiveMode`, `onModeChanged()`, and `SpeechPriority.IMMEDIATE_SAFETY` / `USER_REQUESTED` handling.
- **Voice commands (`ScreenVoiceActions.kt`)**: NAVIGATE voice status queries, Read, Currency, People, Navigation, and SOS actions are unaffected and continue to bypass or queue appropriately through `DefaultSpeechController`.
- **Static test compatibility inspection**: Checked all constructors and `.copy()` callers of `DecisionConfig`, `AlertCandidate`, `DecisionEngine`, `DefaultSpeechEventArbitrator`, `SpeechArbitratorState`, `QueuedSpeechAlert`, and `YoloDebugState` across `app/src/test` and `app/src/androidTest` (`SpeechEventArbitratorTest`, `NavigationSpeechSynchronizationTest`, `NavigationAlertEngineTest`, `DecisionEngineTest`, `ProximityEstimationTest`, `ScreenVoiceActionsTest`). No existing tests were modified, deleted, or weakened. Wait-to-compile verification remains pending in Android Studio.

---

## 15. Safety Limitations

- Spoken obstacle phrases describe coarse, camera-relative, monocular COCO detections (`yolov8n.tflite`) only; unsupported hazards (steps, drop-offs, glass, overhangs) are never detected or implied safe.
- Grouped counts (e.g., `"Two people ahead."`) reflect stabilized active tracks within the camera frame and do not guarantee complete scene enumeration.
- Bluetooth earbud audio routing latency/reconnection and microphone coordination were intentionally deferred outside OD-3D and not tested here.
- VisionEye remains strictly an assistive prototype complementing a white cane or guide dog.

---

## 16. Manual Android Studio Validation Plan

Execute manually in Android Studio on the **POCO F5**:

1. **Sync & Build**: Open `VisionEye` in Android Studio (Java 21 JBR at `D:\UserData\AndriodStudio\jbr`) and run **Build -> Make Project** (`debug` variant). Note separately whether any pre-existing deferred UVC files (`AndroidUvcPreviewBackend.kt`, etc.) affect compilation.
2. **Unit Tests**: Run `app/src/test/java/com/bibin/visioneye/speech/SpeechEventArbitratorTest.kt`, `DefaultSpeechControllerTest.kt`, and `app/src/test/java/com/bibin/visioneye/fusion/decision/` (`DecisionEngineTest`, `NavigationAlertEngineTest`, `NavigationSpeechSynchronizationTest`, `ProximityEstimationTest`).
3. **Physical POCO F5 Verification (`NAVIGATE` mode & `CameraTestScreen`)**:
   - **Concise phrasing & uncertainty**: Confirm spoken phrases sound natural (`"Person ahead."`, `"Chair on the left."`, `"Possible bench close ahead."`) with no confidence percentages, distances, or `"path clear"`.
   - **No 30s stationary chatter**: Point the rear camera continuously at a stationary chair for >35 seconds; verify it speaks once when stabilized and remains quiet while unchanged.
   - **Track disappearance & replacement**: Remove the chair until expired (`>1s`), re-introduce a chair in the same spot after >2.5s, and verify it re-announces reliably.
   - **Same-class grouping & two-clause cap**: Place 2 people or 2 chairs in center view (`"Two people ahead."`), then 1 person + 1 chair in different zones (`"Person ahead. Chair on the left."`).
   - **Escalation & stale queue eviction**: Move an object into center `NEAR` while a lower-priority alert is queued, and move an object rapidly out of frame before its queued speech plays; verify `exp` / `dup` counters and clean state in `CameraTestScreen`.
   - **Mode switching / camera stop**: Switch `NAVIGATE -> READ -> SOS -> NAVIGATE` and stop camera mid-speech; verify pending obstacle speech stops cleanly and unrelated mode TTS works normally.

---

## 17. Git Diff Summary

Cumulative working tree contains OD-2, OD-3A, OD-3B, OD-3C, and OD-3D modifications alongside pre-existing repository files (plus deferred USB files untouched). Cumulative diff stats across the 11 main/subsystem Kotlin files touched in OD-3A..OD-3D total `+3396 / -409` lines cleanly without new external dependencies or build-file edits.
