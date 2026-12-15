package com.bibin.visioneye.path

import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceActionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathDecisionAndVoiceTest {

    @Test
    fun decisionEngine_classifiesSidewalkAheadLeftRightRoadAndNoSidewalk() {
        val engine = PathDecisionEngine()

        // Sidewalk ahead requires 2 consecutive observations
        val ahead = output(leftSw = 0.05f, centerSw = 0.35f, rightSw = 0.05f)
        assertEquals(PathSurfaceType.UNCERTAIN, engine.process(ahead, 100L).confirmedSurface)
        val aheadConfirmed = engine.process(ahead, 600L)
        assertEquals(PathSurfaceType.SIDEWALK_AHEAD, aheadConfirmed.confirmedSurface)
        assertEquals("Sidewalk ahead.", aheadConfirmed.spokenAnnouncement)

        // Repeat unchanged observation must not continuously re-speak
        val aheadRepeat = engine.process(ahead, 6000L)
        assertNull(aheadRepeat.spokenAnnouncement)

        // Shift sidewalk to left after cooldown
        val left = output(leftSw = 0.40f, centerSw = 0.05f, rightSw = 0.05f)
        engine.process(left, 6500L)
        val leftConfirmed = engine.process(left, 7000L)
        assertEquals(PathSurfaceType.SIDEWALK_LEFT, leftConfirmed.confirmedSurface)
        assertEquals("Sidewalk on the left.", leftConfirmed.spokenAnnouncement)

        // Road ahead without sidewalk
        val road = output(centerRoad = 0.42f)
        engine.process(road, 12000L)
        val roadConfirmed = engine.process(road, 12500L)
        assertEquals(PathSurfaceType.ROAD_AHEAD, roadConfirmed.confirmedSurface)
        assertEquals("Road ahead.", roadConfirmed.spokenAnnouncement)

        // Neither sidewalk nor road
        val none = output()
        engine.process(none, 18000L)
        val noneConfirmed = engine.process(none, 18500L)
        assertEquals(PathSurfaceType.NO_SIDEWALK, noneConfirmed.confirmedSurface)
        assertEquals("No sidewalk detected.", noneConfirmed.spokenAnnouncement)
    }

    @Test
    fun decisionEngine_suppressesUncertainBorderlineIdentificationsAndNeverClaimsSafePath() {
        val engine = PathDecisionEngine()

        // Borderline sidewalk [0.16..0.22) is suppressed as UNCERTAIN
        val borderline = output(centerSw = 0.19f)
        engine.process(borderline, 100L)
        val second = engine.process(borderline, 600L)
        assertEquals(PathSurfaceType.UNCERTAIN, second.confirmedSurface)
        assertNull(second.spokenAnnouncement)
        assertFalse(second.surfaceDescription.contains("Possible", ignoreCase = true))
        assertFalse(second.surfaceDescription.contains("clear", ignoreCase = true))
        assertFalse(second.surfaceDescription.contains("safe", ignoreCase = true))
    }

    @Test
    fun screenVoiceActions_supportsPathAssistanceStartStatusRepeatStopSpeakingAndHome() {
        var startedPath = false
        val mainActions = ScreenVoiceActions.createMainScreenActions(
            onStartCamera = {},
            onStartPathAssistance = { startedPath = true },
            onStartReadMode = {},
            onStartCurrencyMode = {},
            onStartPeopleMode = {},
            onSavePerson = {},
            onManagePeople = {},
            onStartNavigation = {},
            onOpenSos = {}
        )
        val pathMainAction = mainActions.first { it.id == "main_path_assistance" }
        assertTrue(pathMainAction.aliases.any { it.equals("Walkable path mode", ignoreCase = true) })
        assertTrue(pathMainAction.aliases.any { it.equals("Path assistance", ignoreCase = true) })
        pathMainAction.onExecute()
        assertTrue(startedPath)

        var stopped = false
        var stoppedSpeech = false
        val fakeCamera = FakePathCameraController()
        val camActions = ScreenVoiceActions.createCameraAssistanceActions(
            currentMode = VisionMode.PATH_ASSISTANCE,
            cameraController = fakeCamera,
            onStopCamera = { stopped = true },
            getShowDebugOverlay = { true },
            onToggleOverlay = {},
            onStopSpeaking = { stoppedSpeech = true },
            monotonicClock = { 10_000L }
        )

        val statusRes = camActions.first { it.id == "camera_path_status" }.onExecute() as VoiceActionResult.Success
        assertEquals("Sidewalk ahead.", statusRes.spokenFeedback)

        val repeatRes = camActions.first { it.id == "camera_path_repeat" }.onExecute() as VoiceActionResult.Success
        assertEquals("Sidewalk ahead.", repeatRes.spokenFeedback)

        val stopSpeechRes = camActions.first { it.id == "camera_stop_speaking" }.onExecute()
        assertTrue(stopSpeechRes is VoiceActionResult.HandledSilently)
        assertTrue(stoppedSpeech)

        val homeAction = camActions.first { it.id == "camera_stop" }
        assertTrue(homeAction.aliases.any { it.equals("Go home", ignoreCase = true) })
        homeAction.onExecute()
        assertTrue(stopped)
    }

    @Test
    fun pathConfig_matchesVerifiedPintoBiSeNetV2CityscapesContract() {
        val cfg = PathConfig()
        assertEquals("models/bisenetv2_cityscapes.tflite", cfg.modelPath)
        assertEquals("models/cityscapes_labels.txt", cfg.labelPath)
        assertEquals(0, cfg.roadClassId)
        assertEquals(1, cfg.sidewalkClassId)
        assertEquals(0.5f, cfg.channelMeanR, 1e-6f)
        assertEquals(0.5f, cfg.channelMeanG, 1e-6f)
        assertEquals(0.5f, cfg.channelMeanB, 1e-6f)
        assertEquals(0.5f, cfg.channelStdR, 1e-6f)
        assertEquals(0.5f, cfg.channelStdG, 1e-6f)
        assertEquals(0.5f, cfg.channelStdB, 1e-6f)

        val lut = BiSeNetV2PathSegmenter.buildNormalizationLut(cfg.channelMeanR, cfg.channelStdR)
        assertEquals(-1.0f, lut[0], 1e-6f)
        assertEquals((128f / 127.5f) - 1.0f, lut[128], 1e-6f)
        assertEquals(1.0f, lut[255], 1e-6f)
    }

    @Test
    fun decisionEngine_doesNotSuppressConfirmedRoadAheadWhenEdgeSidewalkIsBelowConfirmation() {
        val engine = PathDecisionEngine()
        val roadWithEdgeNoise = output(leftSw = 0.17f, centerRoad = 0.36f)
        engine.process(roadWithEdgeNoise, 100L)
        val confirmed = engine.process(roadWithEdgeNoise, 600L)
        assertEquals(PathSurfaceType.ROAD_AHEAD, confirmed.confirmedSurface)
        assertEquals("Road ahead.", confirmed.spokenAnnouncement)
    }

    private fun output(
        leftSw: Float = 0f,
        centerSw: Float = 0f,
        rightSw: Float = 0f,
        centerRoad: Float = 0f
    ): PathSegmentationOutput {
        return PathSegmentationOutput(
            left = PathRegionStats(sidewalkRatio = leftSw, roadRatio = 0f, sampleCount = 100),
            center = PathRegionStats(sidewalkRatio = centerSw, roadRatio = centerRoad, sampleCount = 100),
            right = PathRegionStats(sidewalkRatio = rightSw, roadRatio = 0f, sampleCount = 100),
            mask = null,
            inferenceTimeMs = 15L
        )
    }

    private class FakePathCameraController : CameraController {
        override val state: StateFlow<CameraState> = MutableStateFlow(CameraState.Streaming)
        override val diagnostics: StateFlow<FrameAnalysisDiagnostics> = MutableStateFlow(FrameAnalysisDiagnostics())
        override val yoloState = MutableStateFlow(com.bibin.visioneye.ai.YoloDebugState())
        override val pathState: StateFlow<PathAssistanceState> = MutableStateFlow(
            PathAssistanceState(
                isReady = true,
                statusCode = DetectorStatusCode.MODEL_READY,
                statusMessage = "READY",
                surfaceType = PathSurfaceType.SIDEWALK_AHEAD,
                surfaceDescription = "Sidewalk ahead",
                lastSpokenAnnouncement = "Sidewalk ahead.",
                lastSpokenTimestampMs = 9_000L,
                lastValidFrameTimestampMs = 9_500L
            )
        )
        override val hasPermission: Boolean = true
        override fun checkCameraPermission(): Boolean = true
        override fun bindCamera(lifecycleOwner: androidx.lifecycle.LifecycleOwner, surfaceProvider: androidx.camera.core.Preview.SurfaceProvider?) {}
        override fun unbindCamera() {}
        override fun startCamera() {}
        override fun pauseCamera() {}
        override fun stopCamera() {}
        override fun setFrameAnalyzer(analyzer: FrameAnalyzer) {}
        override fun clearFrameAnalyzer() {}
        override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {}
    }
}
