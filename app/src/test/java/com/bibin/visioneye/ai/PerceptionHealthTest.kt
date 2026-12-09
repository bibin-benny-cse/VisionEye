package com.bibin.visioneye.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic unit tests for [PerceptionHealthEvaluator] covering all health states
 * and monotonic freshness guarantees.
 */
class PerceptionHealthTest {

    private val defaultConfig = PerceptionHealthConfig(
        waitingFrameTimeoutMs = 3_000L,
        staleFrameTimeoutMs = 2_000L,
        staleInferenceTimeoutMs = 2_500L,
        degradedInferenceDurationMs = 600L,
        degradedInferenceAgeMs = 1_500L,
        persistentErrorThreshold = 3
    )

    private fun baseInput(
        nowElapsedMs: Long = 10_000L
    ) = PerceptionHealthInput(
        isPipelineEnabled = true,
        isCameraInitializing = false,
        isCameraAvailable = true,
        detectorState = DetectorState.Ready,
        analysisGeneration = 4L,
        sessionActivatedElapsedMs = 9_500L,
        lastFrameElapsedMs = 9_900L,
        lastValidInferenceElapsedMs = 9_920L,
        lastInferenceDurationMs = 270L,
        consecutiveInferenceErrors = 0,
        lastDetectionCount = 0,
        nowElapsedMs = nowElapsedMs
    )

    @Test
    fun disabledPipeline_returnsInactive() {
        val snapshot = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(isPipelineEnabled = false),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.INACTIVE, snapshot.state)
    }

    @Test
    fun initializingCameraOrUninitializedModel_returnsInitializing() {
        val camInit = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(isCameraInitializing = true),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.INITIALIZING, camInit.state)

        val detInit = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(detectorState = DetectorState.Uninitialized),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.INITIALIZING, detInit.state)
    }

    @Test
    fun unavailableCameraOrMissingModel_returnsUnavailable() {
        val noCamera = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(isCameraAvailable = false, cameraUnavailableReason = "USB detached"),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.UNAVAILABLE, noCamera.state)
        assertTrue(noCamera.reason.contains("USB detached"))

        val noModel = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(detectorState = DetectorState.ModelMissing("Missing yolov8n.tflite")),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.UNAVAILABLE, noModel.state)
    }

    @Test
    fun freshFramesAndZeroDetections_returnsOperationalWhileStaleFramesReturnStale() {
        val emptySceneOperational = PerceptionHealthEvaluator.evaluate(
            baseInput(nowElapsedMs = 10_000L).copy(lastDetectionCount = 0),
            defaultConfig
        )
        assertEquals(
            "Valid fresh inference with 0 detections is OPERATIONAL (never requires fake detections)",
            PerceptionHealthState.OPERATIONAL,
            emptySceneOperational.state
        )

        val waiting = PerceptionHealthEvaluator.evaluate(
            baseInput(nowElapsedMs = 10_500L).copy(
                sessionActivatedElapsedMs = 9_500L,
                lastFrameElapsedMs = null,
                lastValidInferenceElapsedMs = null
            ),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.WAITING_FOR_FRAMES, waiting.state)

        val waitExpired = PerceptionHealthEvaluator.evaluate(
            baseInput(nowElapsedMs = 13_000L).copy(
                sessionActivatedElapsedMs = 9_500L,
                lastFrameElapsedMs = null,
                lastValidInferenceElapsedMs = null
            ),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.STALE, waitExpired.state)

        val staleFrames = PerceptionHealthEvaluator.evaluate(
            baseInput(nowElapsedMs = 13_000L).copy(
                lastFrameElapsedMs = 10_000L,
                lastValidInferenceElapsedMs = 12_500L,
                lastDetectionCount = 2
            ),
            defaultConfig
        )
        assertEquals(
            "Old frames must become STALE even if old detection list was non-empty",
            PerceptionHealthState.STALE,
            staleFrames.state
        )
    }

    @Test
    fun slowInferenceOrSingleError_returnsDegraded_andPersistentErrorsReturnError() {
        val slow = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(lastInferenceDurationMs = 750L),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.DEGRADED, slow.state)

        val singleError = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(consecutiveInferenceErrors = 1, latestInferenceError = "Transient frame skip"),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.DEGRADED, singleError.state)

        val persistentError = PerceptionHealthEvaluator.evaluate(
            baseInput().copy(consecutiveInferenceErrors = 3, latestInferenceError = "Interpreter crashed"),
            defaultConfig
        )
        assertEquals(PerceptionHealthState.ERROR, persistentError.state)
        assertTrue(persistentError.reason.contains("Interpreter crashed"))
    }
}
