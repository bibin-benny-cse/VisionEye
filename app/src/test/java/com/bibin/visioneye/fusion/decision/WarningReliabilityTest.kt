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
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.DefaultSpeechController
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEngine
import com.bibin.visioneye.speech.SpeechEngineListener
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionResult
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import com.bibin.visioneye.speech.SpeechUtteranceListener
import com.bibin.visioneye.speech.toSpeechPriority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class WarningReliabilityTest {

    private fun det(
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
        boundingBox = BoundingBox(left, top, right, bottom),
        position = HorizontalPosition.fromNormalizedX((left + right) / 2f),
        timestampMs = 1000L
    )

    private class HarnessSpeechController : SpeechController {
        private val listeners = CopyOnWriteArrayList<SpeechUtteranceListener>()
        val submitted = mutableListOf<SpeechEvent>()
        val cancelledIds = mutableListOf<String>()
        var rejectSubmissions: Boolean = false

        override fun submit(event: SpeechEvent): SpeechSubmissionResult {
            submitted.add(event)
            if (rejectSubmissions) {
                return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.REJECTED_UNAVAILABLE, false)
            }
            listeners.forEach { it.onUtteranceStarted(event.id) }
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, true)
        }

        override fun speak(utterance: String, priority: SpeechPriority) {}
        override fun stop() {}

        override fun cancelUtterance(utteranceId: String): Boolean {
            cancelledIds.add(utteranceId)
            listeners.forEach { it.onUtteranceCancelled(utteranceId) }
            return true
        }

        override fun addUtteranceListener(listener: SpeechUtteranceListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeUtteranceListener(listener: SpeechUtteranceListener) {
            listeners.remove(listener)
        }

        fun fireCompleted(id: String) {
            listeners.forEach { it.onUtteranceCompleted(id) }
        }

        fun fireError(id: String) {
            listeners.forEach { it.onUtteranceError(id, -1) }
        }

        fun fireCancelled(id: String) {
            listeners.forEach { it.onUtteranceCancelled(id) }
        }

        fun fireInterrupted(id: String) {
            listeners.forEach { it.onUtteranceInterrupted(id) }
        }
    }

    @Test
    fun hazardLevelSupersedesNumericScoreInDecisionRanking() {
        val engine = DefaultDecisionEngine(
            DecisionConfig(minimumStableObservations = 1, maxSelectedAlerts = 2)
        )

        // Near central bag -> URGENT; huge car slightly offset but lower/near HIGH vs URGENT check:
        // Use a small high-reliability NEAR central chair -> URGENT (~78) vs near side person -> HIGH (up to 78+)
        val sidePersonHigh = det("person", 0.01f, 0.15f, 0.25f, 0.96f, confidence = 0.99f, classId = 0)
        val centralUrgentChair = det("chair", 0.36f, 0.42f, 0.64f, 0.92f, confidence = 0.85f, classId = 56)

        val result = engine.process(listOf(sidePersonHigh, centralUrgentChair), timestampMs = 1000L, elapsedNowMs = 1000L)
        assertTrue(result.selectedAlerts.size == 2)
        assertEquals("chair", result.selectedAlerts[0].className)
        assertEquals(HazardLevel.URGENT, result.selectedAlerts[0].hazardLevel)
        assertTrue(result.selectedAlerts[1].hazardLevel.rank < HazardLevel.URGENT.rank)
    }

    @Test
    fun urgentObstaclePreemptsHighObstacleWhileSosRemainsUninterruptible() {
        val spokenIds = mutableListOf<String>()
        val stoppedCalls = mutableListOf<String>()
        val engine = object : SpeechEngine {
            private var listener: SpeechEngineListener? = null
            override fun initialize(listener: SpeechEngineListener) {
                this.listener = listener
            }
            override fun speak(text: String, queueMode: Int, utteranceId: String): Boolean {
                spokenIds.add(utteranceId)
                listener?.onUtteranceStarted(utteranceId)
                return true
            }
            override fun stop(): Boolean {
                stoppedCalls.add("stop")
                return true
            }
            override fun setSpeechRate(rate: Float) {}
            override fun setPitch(pitch: Float) {}
            override fun shutdown() {}
        }

        val controller = DefaultSpeechController(engine, clock = { 1000L })
        controller.onEngineReady()

        // 1. HIGH obstacle speaks first
        val highAlert = SpeechEvent(
            id = "obs_high_1",
            message = "Chair on your left.",
            source = SpeechSource.OBSTACLE,
            priority = AlertPriority.HIGH.toSpeechPriority(),
            mode = VisionMode.NAVIGATE
        )
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, controller.submit(highAlert).status)

        // 2. URGENT obstacle arrives -> must preempt HIGH obstacle
        val urgentAlert = SpeechEvent(
            id = "obs_urgent_2",
            message = "Caution, car ahead.",
            source = SpeechSource.OBSTACLE,
            priority = AlertPriority.IMMEDIATE_OBSTACLE.toSpeechPriority(),
            mode = VisionMode.NAVIGATE
        )
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, controller.submit(urgentAlert).status)
        assertEquals(SpeechPriority.URGENT_OBSTACLE, urgentAlert.priority)

        // 3. Emergency SOS arrives -> takes over, and subsequent URGENT obstacle CANNOT preempt SOS
        val sosEvent = SpeechEvent(
            id = "sos_1",
            message = "Emergency SOS activated.",
            source = SpeechSource.SOS,
            priority = SpeechPriority.IMMEDIATE_SAFETY,
            mode = VisionMode.SOS
        )
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, controller.submit(sosEvent).status)

        val urgentDuringSos = SpeechEvent(
            id = "obs_urgent_3",
            message = "Caution, person ahead.",
            source = SpeechSource.OBSTACLE,
            priority = SpeechPriority.URGENT_OBSTACLE,
            mode = VisionMode.NAVIGATE
        )
        val resDuringSos = controller.submit(urgentDuringSos)
        assertFalse(
            "URGENT_OBSTACLE must never preempt active IMMEDIATE_SAFETY SOS",
            resDuringSos.status == SpeechSubmissionStatus.SPOKEN_IMMEDIATELY
        )
    }

    @Test
    fun expiredTracksClearQueuedAndActiveUtteranceWithoutDisturbingUnrelatedOrSos() {
        var nowMs = 1000L
        val speech = HarnessSpeechController()
        val arbitrator = DefaultSpeechEventArbitrator(speech, clock = { nowMs })

        val track1 = AlertCandidate(
            className = "chair",
            confidence = 0.85f,
            position = HorizontalPosition.LEFT,
            priority = AlertPriority.HIGH,
            message = "Chair on your left.",
            trackId = 1,
            hazardLevel = HazardLevel.HIGH
        )
        val track2 = AlertCandidate(
            className = "person",
            confidence = 0.90f,
            position = HorizontalPosition.CENTER,
            priority = AlertPriority.HIGH,
            message = "Person ahead.",
            trackId = 2,
            hazardLevel = HazardLevel.HIGH
        )
        val track3 = AlertCandidate(
            className = "bicycle",
            confidence = 0.88f,
            position = HorizontalPosition.RIGHT,
            priority = AlertPriority.HIGH,
            message = "Bicycle on your right.",
            trackId = 3,
            hazardLevel = HazardLevel.HIGH
        )

        arbitrator.submitForGeneration(listOf(track1, track2, track3), generation = 1L)
        assertEquals(1, speech.submitted.size)
        val track1UtteranceId = speech.submitted[0].id
        assertEquals(2, arbitrator.queuedCount)

        // Track 1 (currently speaking) and Track 2 (queued) expire; Track 3 remains valid!
        arbitrator.onTracksExpired(
            listOf(
                ExpiredTrackInfo(trackId = 1, className = "chair"),
                ExpiredTrackInfo(trackId = 2, className = "person")
            )
        )

        assertTrue("Expired active track utterance must be cancelled", track1UtteranceId in speech.cancelledIds)
        assertEquals("Expired track 2 removed; track 3 now active so queue is 0", 0, arbitrator.queuedCount)
        assertEquals(2, speech.submitted.size)
        assertEquals("Bicycle on your right.", speech.submitted[1].message)
    }

    @Test
    fun deliveryFailureAllowsBoundedRetryWhileCancellationDoesNotSpamOrMarkSpoken() {
        var nowMs = 1000L
        val speech = HarnessSpeechController()
        val detector = object : ObjectDetector {
            private val _s = MutableStateFlow<DetectorState>(DetectorState.Ready)
            override val state: StateFlow<DetectorState> = _s.asStateFlow()
            override val config = DetectorConfig()
            override val labels = listOf("chair")
            override fun initialize(): Boolean = true
            override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
                listOf(det("chair", 0.36f, 0.42f, 0.64f, 0.88f, confidence = 0.86f, classId = 56))
            override fun close() {}
        }

        val engine = DefaultDecisionEngine(
            DecisionConfig(
                minimumStableObservations = 1,
                maxWarningRetries = 2,
                warningRetryBackoffMs = 500L
            )
        )
        val arbitrator = DefaultSpeechEventArbitrator(speech, clock = { nowMs })
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            decisionEngine = engine,
            speechController = speech,
            speechEventArbitrator = arbitrator,
            elapsedTimeProvider = { nowMs },
            wallTimeProvider = { nowMs }
        )

        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val bmp = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(field.get(null), Bitmap::class.java) as Bitmap

        fun frame(): CameraFrame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 0,
                arrivalElapsedMs = nowMs,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() {}
        }

        // Frame 1 emits chair alert -> fails TTS with error (retryable)
        analyzer.analyzeFrame(frame())
        assertEquals(1, speech.submitted.size)
        val id1 = speech.submitted[0].id
        speech.fireError(id1)

        // Before retry backoff elapses (1200ms < 1000+500ms) -> must NOT retry yet
        nowMs = 1200L
        analyzer.analyzeFrame(frame())
        assertEquals(1, speech.submitted.size)

        // After retry backoff elapses (1600ms >= 1500ms) -> retries cleanly because not prematurely marked spoken
        nowMs = 1600L
        analyzer.analyzeFrame(frame())
        assertEquals(2, speech.submitted.size)
        val id2 = speech.submitted[1].id

        // If cancelled/interrupted -> must NOT retry-spam on subsequent unchanged frames
        speech.fireCancelled(id2)
        nowMs = 5000L
        analyzer.analyzeFrame(frame())
        assertEquals(2, speech.submitted.size)
    }

    @Test
    fun clearObsoleteHazardsRejectsInFlightFramesAndPreservesStaleTimestamp() {
        var nowMs = 1000L
        val speech = HarnessSpeechController()
        val detector = object : ObjectDetector {
            private val _s = MutableStateFlow<DetectorState>(DetectorState.Ready)
            override val state: StateFlow<DetectorState> = _s.asStateFlow()
            override val config = DetectorConfig()
            override val labels = listOf("person")
            override fun initialize(): Boolean = true
            override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
                listOf(det("person", 0.35f, 0.25f, 0.65f, 0.92f, confidence = 0.90f))
            override fun close() {}
        }
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            decisionEngine = DefaultDecisionEngine(DecisionConfig(minimumStableObservations = 1)),
            speechController = speech,
            elapsedTimeProvider = { nowMs },
            wallTimeProvider = { nowMs }
        )

        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val bmp = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(field.get(null), Bitmap::class.java) as Bitmap

        val frame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 0,
                arrivalElapsedMs = nowMs,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() {}
        }

        analyzer.analyzeFrame(frame)
        val lastValidBeforeStale = analyzer.yoloState.value.lastValidInferenceElapsedMs
        val oldGen = analyzer.currentGeneration()
        assertEquals(1000L, lastValidBeforeStale)
        assertTrue(analyzer.yoloState.value.activeHazards.isNotEmpty())

        // Stale transition clears hazards & advances generation without resetting lastValidInferenceElapsedMs
        val newGen = analyzer.clearObsoleteHazards("Perception stale")
        assertTrue(newGen > oldGen)
        assertEquals(1000L, analyzer.yoloState.value.lastValidInferenceElapsedMs)
        assertTrue(analyzer.yoloState.value.activeHazards.isEmpty())

        // In-flight frame carrying oldGen must be rejected cleanly
        nowMs = 3000L
        val staleCommit = analyzer.analyzeFrameWithGeneration(frame, oldGen)
        assertFalse(staleCommit.published)
        assertTrue(analyzer.yoloState.value.activeHazards.isEmpty())

        // New healthy frame recovers on newGen
        val freshCommit = analyzer.analyzeFrameWithGeneration(frame, newGen)
        assertTrue(freshCommit.published)
        assertTrue(analyzer.yoloState.value.activeHazards.isNotEmpty())
    }
}
