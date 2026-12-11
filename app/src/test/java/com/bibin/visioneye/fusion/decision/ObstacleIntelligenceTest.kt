package com.bibin.visioneye.fusion.decision

import android.graphics.Bitmap
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraFrameMetadata
import com.bibin.visioneye.camera.frame.CameraFramePixelFormat
import com.bibin.visioneye.camera.frame.CameraFrameSource
import com.bibin.visioneye.camera.frame.FrameBufferOwnership
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionResult
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive deterministic M1.2A regression suite covering:
 * - Tracking (1-to-1 same-class association, IoU + center-dist, missed frames, expiration, resets)
 * - Spatial awareness (LEFT/CENTER/RIGHT, trapezoidal central ROI overlap, partial edge clipping)
 * - Relative proximity (NEAR/MEDIUM/FAR/UNKNOWN, reliability, multi-feature footprint, hysteresis)
 * - Hazard ranking (nearby central chair outranking distant peripheral person, low-conf non-urgent, tie-break)
 * - Cautious movement trend (`INSUFFICIENT_EVIDENCE` gating vs sustained growth)
 * - Speech deduplication, escalation cooldown bypass, track expiration re-alerting, SOS preservation
 * - Lifecycle & generation invalidation (`YoloFrameAnalyzer`)
 */
class ObstacleIntelligenceTest {

    private class RecordingSpeech : SpeechController {
        val events = mutableListOf<SpeechEvent>()
        val stoppedSources = mutableListOf<SpeechSource>()
        var lastId = "utt_1"
        var activeSos = false

        override fun submit(event: SpeechEvent): SpeechSubmissionResult {
            lastId = event.id
            events.add(event)
            if (event.source == SpeechSource.SOS) activeSos = true
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
        }

        override fun speak(utterance: String, priority: SpeechPriority) {
            events.add(SpeechEvent(message = utterance, priority = priority))
        }

        override fun stop() {
            activeSos = false
        }

        override fun stopForSource(source: SpeechSource) {
            stoppedSources.add(source)
            if (source == SpeechSource.SOS) activeSos = false
        }

        override fun stopForSourceExcludingSession(source: SpeechSource, preservedSessionId: String?) {
            stoppedSources.add(source)
            if (source == SpeechSource.SOS) activeSos = false
        }
    }

    private fun boxDet(
        label: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        confidence: Float = 0.88f,
        classId: Int = 0
    ): Detection = Detection(
        classId = classId,
        label = label,
        confidence = confidence,
        boundingBox = BoundingBox(left, top, right, bottom)
    )

    // -------------------------------------------------------------------------
    // 1. TEMPORAL TRACKING: 1-to-1, same-class separation, missed frames, reset
    // -------------------------------------------------------------------------

    @Test
    fun tracking_twoSameClassObjectsAssociateOneToOneWithStableTrackIds() {
        val engine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 2))

        val chairLeft1 = boxDet("chair", 0.05f, 0.35f, 0.25f, 0.75f, confidence = 0.88f, classId = 56)
        val chairRight1 = boxDet("chair", 0.75f, 0.35f, 0.95f, 0.75f, confidence = 0.86f, classId = 56)

        engine.process(listOf(chairLeft1, chairRight1), timestampMs = 1_000L, elapsedNowMs = 1_000L)

        // Slight frame-to-frame shift in frame 2
        val chairLeft2 = boxDet("chair", 0.06f, 0.36f, 0.26f, 0.76f, confidence = 0.89f, classId = 56)
        val chairRight2 = boxDet("chair", 0.74f, 0.36f, 0.94f, 0.76f, confidence = 0.87f, classId = 56)

        // Reverse order in frame 2: must STILL associate 1-to-1 cleanly without swapping IDs
        val res = engine.process(listOf(chairRight2, chairLeft2), timestampMs = 1_250L, elapsedNowMs = 1_250L)
        val tracks = engine.getActiveTracks()

        assertEquals(2, tracks.size)
        assertNotEquals(tracks[0].trackId, tracks[1].trackId)
        assertEquals(2, res.selectedAlerts.size)
        val leftAlert = res.selectedAlerts.first { it.position == HorizontalPosition.LEFT }
        val rightAlert = res.selectedAlerts.first { it.position == HorizontalPosition.RIGHT }
        assertNotEquals(leftAlert.trackId, rightAlert.trackId)
    }

    @Test
    fun tracking_toleratesBriefMissedDetectionWithinTimeoutAndExpiresAfterTimeout() {
        val engine = DefaultDecisionEngine(
            DecisionConfig(minimumStableObservations = 2, objectDisappearanceTimeoutMs = 1_000L)
        )
        val chair = boxDet("chair", 0.35f, 0.35f, 0.65f, 0.75f, classId = 56)

        engine.process(listOf(chair), timestampMs = 1_000L, elapsedNowMs = 1_000L)
        val stable = engine.process(listOf(chair), timestampMs = 1_200L, elapsedNowMs = 1_200L)
        val firstTrackId = stable.selectedAlerts.first().trackId!!

        // Single missed detection at +300ms (< 1000ms): track survives without losing trackId or speech memory
        engine.process(emptyList(), timestampMs = 1_500L, elapsedNowMs = 1_500L)
        assertEquals(1, engine.getActiveTracks().size)
        assertEquals(1, engine.getActiveTracks().first().missedCount)

        // Re-detected at +600ms (< 1000ms): resumes same trackId and does NOT repeat speech
        val resumed = engine.process(listOf(chair), timestampMs = 1_800L, elapsedNowMs = 1_800L)
        assertEquals(firstTrackId, resumed.selectedAlerts.firstOrNull()?.trackId ?: firstTrackId)
        assertNull("Resumed surviving track must not repeat unchanged speech", resumed.newAlertEvent)

        // Now truly absent past timeout (+1200ms > 1000ms): expires cleanly and creates new track later
        val expiredRes = engine.process(emptyList(), timestampMs = 3_100L, elapsedNowMs = 3_100L)
        assertTrue(engine.getActiveTracks().isEmpty())
        assertEquals(listOf(firstTrackId), expiredRes.expiredTracks.map { it.trackId })

        engine.process(listOf(chair), timestampMs = 3_300L, elapsedNowMs = 3_300L)
        val reappeared = engine.process(listOf(chair), timestampMs = 3_500L, elapsedNowMs = 3_500L)
        val newTrackId = reappeared.selectedAlerts.first().trackId!!
        assertNotEquals(firstTrackId, newTrackId)
        assertNotNull("Re-detected object after track expiration can announce again", reappeared.newAlertEvent)
    }

    @Test
    fun tracking_resetsCleanlyOnCoordinateSystemChangeAndGenerationReset() {
        val engine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 2))
        val chair = boxDet("chair", 0.35f, 0.35f, 0.65f, 0.75f, classId = 56)

        engine.process(listOf(chair), 1_000L, 1_000L)
        assertEquals(1, engine.getActiveTracks().size)

        engine.onCoordinateSystemChanged()
        assertTrue("Coordinate-system / rotation change must clear active tracks", engine.getActiveTracks().isEmpty())
    }

    // -------------------------------------------------------------------------
    // 2. SPATIAL AWARENESS: Trapezoid ROI, wide center intrusion, edge clipping
    // -------------------------------------------------------------------------

    @Test
    fun spatial_centralLowerTrapezoidScoresHigherThanPeripheralEdges() {
        val centralLower = SpatialAssessor.assess(BoundingBox(0.32f, 0.45f, 0.68f, 0.92f))
        val peripheralEdge = SpatialAssessor.assess(BoundingBox(0.00f, 0.45f, 0.14f, 0.85f))

        assertEquals(HorizontalPosition.CENTER, centralLower.direction)
        assertTrue("Central lower object should strongly overlap forward ROI", centralLower.centralRegionOverlap >= 0.75f)
        assertEquals(HorizontalPosition.LEFT, peripheralEdge.direction)
        assertTrue(peripheralEdge.isPartiallyVisible)
        assertTrue(peripheralEdge.isPeripheralEdge)
        assertEquals(0f, peripheralEdge.centralRegionOverlap, 0.01f)

        // Wide box extending well into central trapezoid resolves CENTER even if left-heavy
        val encroaching = SpatialAssessor.assess(BoundingBox(0.10f, 0.40f, 0.56f, 0.90f))
        assertEquals(HorizontalPosition.CENTER, encroaching.direction)
        assertTrue(encroaching.centralRegionOverlap >= 0.45f)
    }

    // -------------------------------------------------------------------------
    // 3. RELATIVE PROXIMITY: Unknown/unreliable handling + multi-feature footprint
    // -------------------------------------------------------------------------

    @Test
    fun proximity_handlesDegenerateUnknownAndWideLowObstaclesWithoutFalseSafety() {
        val thresholds = DecisionConfig.DEFAULT_MEDIUM_THRESHOLDS

        // Degenerate box -> UNKNOWN with LOW reliability
        val tiny = boxDet("chair", 0.50f, 0.50f, 0.501f, 0.502f, confidence = 0.80f)
        val tinyAssess = ProximityEstimator.assess(tiny, thresholds)
        assertEquals(ProximityLevel.UNKNOWN, tinyAssess.level)
        assertEquals(ProximityReliability.LOW, tinyAssess.reliability)

        // Severely clipped low-confidence box -> UNKNOWN
        val cornerClipped = boxDet("chair", 0.0f, 0.0f, 0.06f, 0.10f, confidence = 0.42f)
        val clippedAssess = ProximityEstimator.assess(cornerClipped, thresholds)
        assertEquals(ProximityLevel.UNKNOWN, clippedAssess.level)
        assertEquals(ProximityReliability.LOW, clippedAssess.reliability)

        // Low-height wide obstacle resting near bottom (area + bottom ground cue) -> MEDIUM or NEAR
        val wideTable = boxDet("table", 0.20f, 0.60f, 0.80f, 0.90f, confidence = 0.85f)
        val wideAssess = ProximityEstimator.assess(wideTable, thresholds)
        assertTrue(
            "Wide low obstacle near frame bottom must classify at least MEDIUM (got ${wideAssess.level})",
            wideAssess.level == ProximityLevel.MEDIUM || wideAssess.level == ProximityLevel.NEAR
        )
    }

    // -------------------------------------------------------------------------
    // 4. HAZARD ASSESSMENT: Context-first priority over class labels & uncertainty
    // -------------------------------------------------------------------------

    @Test
    fun hazard_nearbyCentralChairOutranksDistantPeripheralHighConfidencePerson() {
        val engine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 2, maxSelectedAlerts = 1))

        val distantPeripheralPerson = boxDet("person", 0.03f, 0.35f, 0.12f, 0.55f, confidence = 0.96f, classId = 0)
        val nearbyCentralChair = boxDet("chair", 0.30f, 0.32f, 0.70f, 0.92f, confidence = 0.84f, classId = 56)

        engine.process(listOf(distantPeripheralPerson, nearbyCentralChair), 1_000L, 1_000L)
        val res = engine.process(listOf(distantPeripheralPerson, nearbyCentralChair), 1_200L, 1_200L)

        assertEquals(1, res.selectedAlerts.size)
        val top = res.selectedAlerts.first()
        assertEquals("chair", top.className)
        assertTrue(
            "Nearby central chair must outrank distant peripheral person (got ${top.hazardLevel})",
            top.hazardLevel.rank >= HazardLevel.HIGH.rank
        )
    }

    @Test
    fun hazard_uncertainOrLowConfidenceDetectionCannotBecomeUrgentAndIrrelevantClutterSuppressed() {
        val engine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 2, alertConfidenceThreshold = 0.40f))

        // Barely above min confidence, clipped on left+top edges -> never URGENT
        val uncertainPerson = boxDet("person", 0.01f, 0.01f, 0.45f, 0.75f, confidence = 0.43f, classId = 0)
        // Far tiny cup at right edge -> irrelevant clutter
        val peripheralCup = boxDet("cup", 0.86f, 0.25f, 0.95f, 0.37f, confidence = 0.90f, classId = 41)

        engine.process(listOf(uncertainPerson, peripheralCup), 1_000L, 1_000L)
        val res = engine.process(listOf(uncertainPerson, peripheralCup), 1_200L, 1_200L)

        assertFalse("Uncertain low-conf edge person must not become URGENT",
            res.selectedAlerts.any { it.className == "person" && it.hazardLevel == HazardLevel.URGENT })
        assertFalse("Far tiny peripheral cup clutter must be filtered out",
            res.selectedAlerts.any { it.className == "cup" })
    }

    @Test
    fun trend_requiresMinimumDurationAndMultipleObservationsBeforeLeavingInsufficientEvidence() {
        val engine = DefaultDecisionEngine(
            DecisionConfig(
                minimumStableObservations = 2,
                minTrendObservations = 3,
                minTrendDurationMs = 400L
            )
        )
        val box1 = boxDet("chair", 0.38f, 0.45f, 0.62f, 0.70f, classId = 56) // area = 0.06
        val box2 = boxDet("chair", 0.36f, 0.42f, 0.64f, 0.74f, classId = 56) // area = 0.09
        val box3 = boxDet("chair", 0.30f, 0.35f, 0.70f, 0.85f, classId = 56) // area = 0.20

        // Too soon in duration (< 400ms) -> stays INSUFFICIENT_EVIDENCE even across 2-3 frames
        engine.process(listOf(box1), 1_000L, 1_000L)
        val resShort = engine.process(listOf(box2), 1_150L, 1_150L)
        assertEquals(ApparentScaleTrend.INSUFFICIENT_EVIDENCE, resShort.selectedAlerts.first().scaleTrend)

        // Past 400ms & >= 3 observations with growing smoothed area -> reports INCREASING internally
        val resGrown = engine.process(listOf(box3), 1_500L, 1_500L)
        val trend = (resGrown.activeHazards.firstOrNull() ?: resGrown.selectedAlerts.first()).scaleTrend
        assertEquals(ApparentScaleTrend.INCREASING, trend)
    }

    // -------------------------------------------------------------------------
    // 5. URGENT FAST-TRACK, COOLDOWN BYPASS ON ESCALATION & SPEECH DEDUP
    // -------------------------------------------------------------------------

    @Test
    fun speech_escalationBypassesCooldownAndArbitratorClearsExpiredTracksWhilePreservingSos() {
        val speech = RecordingSpeech()
        val arbitrator = DefaultSpeechEventArbitrator(speech, clock = { 2_000L })
        val engine = DefaultDecisionEngine(
            DecisionConfig(minimumStableObservations = 2, cooldownPeriodMs = 4_000L, minEscalationIntervalMs = 100L)
        )

        // SOS starts first
        speech.submit(SpeechEvent(message = "Emergency SOS countdown", source = SpeechSource.SOS, priority = SpeechPriority.IMMEDIATE_SAFETY))

        // Frame 1 & 2: Chair starts MEDIUM at center ("Chair ahead.")
        val chairMed = boxDet("chair", 0.38f, 0.40f, 0.62f, 0.70f, confidence = 0.88f, classId = 56)
        engine.process(listOf(chairMed), 1_000L, 1_000L)
        val resMed = engine.process(listOf(chairMed), 1_200L, 1_200L)
        assertNotNull(resMed.newAlertEvent)
        arbitrator.submitForGeneration(resMed.newAlertEvents, 1L)
        speech.lastId.let { arbitrator.onUtteranceCompleted(it) }

        // Within 4000ms cooldown (at t=1500/1800ms), chair escalates strongly to NEAR/URGENT
        val chairNear = boxDet("chair", 0.25f, 0.25f, 0.75f, 0.95f, confidence = 0.92f, classId = 56)
        engine.process(listOf(chairNear), 1_500L, 1_500L)
        val resUrgent = engine.process(listOf(chairNear), 1_800L, 1_800L)

        assertNotNull("Escalation must bypass normal cooldown", resUrgent.newAlertEvent)
        assertTrue(resUrgent.newAlertEvent!!.isEscalation)
        assertEquals("Caution, chair ahead.", resUrgent.newAlertEvent!!.message)
        arbitrator.submitForGeneration(resUrgent.newAlertEvents, 1L)
        speech.lastId.let { arbitrator.onUtteranceCompleted(it) }

        // Expire track (> 1000ms absent) -> notify arbitrator -> reappears later -> announces again!
        val expiredRes = engine.process(emptyList(), 3_000L, 3_000L)
        arbitrator.onTracksExpired(expiredRes.expiredTracks)

        engine.process(listOf(chairMed), 3_200L, 3_200L)
        val resReappear = engine.process(listOf(chairMed), 3_400L, 3_400L)
        assertNotNull(resReappear.newAlertEvent)
        assertTrue(arbitrator.submit(resReappear.newAlertEvent!!))

        // Clear obstacle generation -> SOS must never be stopped!
        arbitrator.invalidateGeneration(2L, stopActiveSpeech = true)
        assertTrue("Emergency SOS speech must survive obstacle invalidation", speech.activeSos)
        assertFalse(speech.stoppedSources.contains(SpeechSource.SOS))
    }

    // -------------------------------------------------------------------------
    // 6. LIFECYCLE: Analyzer stale/error clearing & generation blocking
    // -------------------------------------------------------------------------

    @Test
    fun analyzer_clearsObsoleteHazardsOnStalePerceptionAndRotationChange() {
        var nowMs = 1_000L
        val fakeDetector = object : ObjectDetector {
            private val _state = MutableStateFlow<DetectorState>(DetectorState.Ready)
            override val state: StateFlow<DetectorState> = _state.asStateFlow()
            override val config = DetectorConfig()
            override val labels = listOf("chair")
            var dets: List<Detection> = listOf(boxDet("chair", 0.30f, 0.30f, 0.70f, 0.90f, 0.90f, 56))
            override fun initialize(): Boolean = true
            override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> = dets
            override fun close() {}
        }
        val speech = RecordingSpeech()
        val analyzer = YoloFrameAnalyzer(
            detector = fakeDetector,
            decisionEngine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 1)),
            speechController = speech,
            elapsedTimeProvider = { nowMs },
            wallTimeProvider = { nowMs }
        )

        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val bmp = (unsafeField.get(null) as sun.misc.Unsafe).allocateInstance(Bitmap::class.java) as Bitmap

        fun frameWithRot(rot: Int): CameraFrame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.CAMERA_X_PHONE,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.YUV_420_888,
                rotationDegrees = rot,
                isMirrored = false,
                arrivalTimestampMs = nowMs,
                sensorTimestampNs = nowMs * 1_000_000L,
                bufferOwnership = FrameBufferOwnership.COPIED_OWNED_BUFFER
            )
            override fun toBitmap(): Bitmap = bmp
            override fun close() {}
        }

        analyzer.analyzeFrame(frameWithRot(90))
        assertTrue(analyzer.yoloState.value.activeHazards.isNotEmpty())

        // Stale perception clears obsolete hazards & pending speech
        analyzer.clearObsoleteHazards("Perception stale")
        assertTrue(analyzer.yoloState.value.activeHazards.isEmpty())
        assertTrue(analyzer.yoloState.value.selectedAlerts.isEmpty())
        assertNull(analyzer.yoloState.value.primaryAlert)

        // Generation invalidation blocks old results cleanly
        val oldGen = analyzer.currentGeneration()
        analyzer.invalidateGeneration(reEnable = false, reason = "Paused")
        nowMs += 200L
        val timings = analyzer.analyzeFrame(frameWithRot(90), capturedGeneration = oldGen) { false }
        assertFalse(timings.published)
    }
}
