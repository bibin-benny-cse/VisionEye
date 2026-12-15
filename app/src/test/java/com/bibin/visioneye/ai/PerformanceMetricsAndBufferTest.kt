package com.bibin.visioneye.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PerformanceMetricsAndBufferTest {

    @Test
    fun rollingPerformanceTracker_respectsWindowCapacityAndAggregates() {
        val tracker = RollingPerformanceTracker(
            windowCapacity = 5,
            statsRefreshIntervalFrames = 1
        )
        var latest = tracker.snapshot()
        for (i in 1..12) {
            latest = tracker.recordFrame(
                admissionUptimeMs = i * 200L,
                frameConversionMs = 1.0,
                preprocessingMs = 2.0,
                tensorPreparationMs = 1.0,
                inferenceMs = i.toDouble(),
                postprocessingMs = 0.5,
                trackingAndSpatialMs = 0.3,
                relevanceAndRankingMs = 0.2,
                totalAnalysisMs = (i * 2).toDouble(),
                frameAgeAtPublishMs = (i * 10).toLong(),
                frameAgeSourceLabel = "Sensor+Pipeline",
                inferenceSucceeded = true,
                cameraArrivalFps = 30.0,
                analyzedFps = 5.0,
                schedulerDroppedCount = i.toLong() * 4L,
                bufferStats = DetectorBufferStats(
                    inputBufferAllocations = 1L,
                    outputBufferAllocations = 1L,
                    inputBufferReuses = (i - 1).toLong(),
                    outputBufferReuses = (i - 1).toLong()
                )
            )
        }

        assertEquals(5, latest.sampleCount)
        assertEquals(5, latest.windowCapacity)
        assertEquals(12L, latest.analyzedFrameCount)
        assertEquals(12L, latest.successfulInferenceCount)
        assertEquals(0L, latest.failedInferenceCount)
        // Rolling inference samples should be [8, 9, 10, 11, 12] -> avg = 10.0, median = 10.0, p95 = 12.0
        assertEquals(10.0, latest.avgInferenceMs, 0.001)
        assertEquals(10.0, latest.medianInferenceMs, 0.001)
        assertEquals(12.0, latest.p95InferenceMs, 0.001)
        // Rolling total analysis samples are [16, 18, 20, 22, 24] -> avg = 20.0, max = 24.0
        assertEquals(20.0, latest.avgAnalysisMs, 0.001)
        assertEquals(24.0, latest.maxObservedAnalysisMs, 0.001)
        assertEquals(11L, latest.bufferStats.inputBufferReuses)
        assertEquals(11L, latest.bufferStats.outputBufferReuses)
    }

    @Test
    fun rollingPerformanceTracker_nearestRankPercentilesAndThrottling() {
        val immediateTracker = RollingPerformanceTracker(
            windowCapacity = 20,
            statsRefreshIntervalFrames = 1
        )
        var snapshot = immediateTracker.snapshot()
        // Feed in descending order to verify sorting scratch buffer
        for (i in 20 downTo 1) {
            snapshot = immediateTracker.recordFrame(
                admissionUptimeMs = (21 - i) * 200L,
                frameConversionMs = 0.5,
                preprocessingMs = 1.0,
                tensorPreparationMs = 0.5,
                inferenceMs = i.toDouble(),
                postprocessingMs = 0.5,
                trackingAndSpatialMs = 0.2,
                relevanceAndRankingMs = 0.1,
                totalAnalysisMs = i.toDouble() + 2.8,
                frameAgeAtPublishMs = null,
                frameAgeSourceLabel = "PipelineOnly",
                inferenceSucceeded = true,
                cameraArrivalFps = 30.0,
                analyzedFps = 5.0,
                schedulerDroppedCount = 0L,
                bufferStats = DetectorBufferStats()
            )
        }

        // For 20 ordered values 1..20: ceil(0.50*20)=10 -> 10.0; ceil(0.95*20)=19 -> 19.0
        assertEquals(10.0, snapshot.medianInferenceMs, 0.001)
        assertEquals(19.0, snapshot.p95InferenceMs, 0.001)
        assertEquals(0, snapshot.frameAgeSampleCount)

        // Verify throttled aggregate refresh (updates at <=2 and every 5th success)
        val throttled = RollingPerformanceTracker(
            windowCapacity = 10,
            statsRefreshIntervalFrames = 5
        )
        var s = throttled.snapshot()
        for (step in 1..4) {
            s = throttled.recordFrame(
                admissionUptimeMs = step * 200L,
                frameConversionMs = 0.0,
                preprocessingMs = 0.0,
                tensorPreparationMs = 0.0,
                inferenceMs = step * 10.0,
                postprocessingMs = 0.0,
                trackingAndSpatialMs = 0.0,
                relevanceAndRankingMs = 0.0,
                totalAnalysisMs = step * 10.0,
                frameAgeAtPublishMs = 15L,
                frameAgeSourceLabel = "Sensor+Pipeline",
                inferenceSucceeded = true,
                cameraArrivalFps = 30.0,
                analyzedFps = 5.0,
                schedulerDroppedCount = 0L,
                bufferStats = DetectorBufferStats()
            )
        }
        // Sample 2 had values [10, 20] -> avg 15.0; samples 3 & 4 deferred until sample 5
        assertEquals(4, s.sampleCount)
        assertEquals(15.0, s.avgInferenceMs, 0.001)

        s = throttled.recordFrame(
            admissionUptimeMs = 1000L,
            frameConversionMs = 0.0,
            preprocessingMs = 0.0,
            tensorPreparationMs = 0.0,
            inferenceMs = 50.0,
            postprocessingMs = 0.0,
            trackingAndSpatialMs = 0.0,
            relevanceAndRankingMs = 0.0,
            totalAnalysisMs = 50.0,
            frameAgeAtPublishMs = 15L,
            frameAgeSourceLabel = "Sensor+Pipeline",
            inferenceSucceeded = true,
            cameraArrivalFps = 30.0,
            analyzedFps = 5.0,
            schedulerDroppedCount = 0L,
            bufferStats = DetectorBufferStats()
        )
        assertEquals(5, s.sampleCount)
        assertEquals(30.0, s.avgInferenceMs, 0.001)
    }

    @Test
    fun rollingPerformanceTracker_failureAndResetSemantics() {
        val tracker = RollingPerformanceTracker(windowCapacity = 5, statsRefreshIntervalFrames = 1)
        tracker.recordFrame(
            admissionUptimeMs = 200L,
            frameConversionMs = 1.0,
            preprocessingMs = 2.0,
            tensorPreparationMs = 1.0,
            inferenceMs = 25.0,
            postprocessingMs = 1.0,
            trackingAndSpatialMs = 0.5,
            relevanceAndRankingMs = 0.5,
            totalAnalysisMs = 31.0,
            frameAgeAtPublishMs = 40L,
            frameAgeSourceLabel = "Sensor+Pipeline",
            inferenceSucceeded = true,
            cameraArrivalFps = 30.0,
            analyzedFps = 5.0,
            schedulerDroppedCount = 2L,
            bufferStats = DetectorBufferStats(inputBufferAllocations = 1L, outputBufferAllocations = 1L)
        )

        val afterFailure = tracker.recordFrame(
            admissionUptimeMs = 400L,
            frameConversionMs = 1.0,
            preprocessingMs = 0.0,
            tensorPreparationMs = 0.0,
            inferenceMs = 0.0,
            postprocessingMs = 0.0,
            trackingAndSpatialMs = 0.0,
            relevanceAndRankingMs = 0.0,
            totalAnalysisMs = 5.0,
            frameAgeAtPublishMs = 10L,
            frameAgeSourceLabel = "PipelineOnly",
            inferenceSucceeded = false,
            cameraArrivalFps = 30.0,
            analyzedFps = 5.0,
            schedulerDroppedCount = 3L,
            bufferStats = DetectorBufferStats(inputBufferAllocations = 1L, outputBufferAllocations = 1L)
        )

        assertEquals(1, afterFailure.sampleCount)
        assertEquals(2L, afterFailure.analyzedFrameCount)
        assertEquals(1L, afterFailure.successfulInferenceCount)
        assertEquals(1L, afterFailure.failedInferenceCount)
        // Failed inference latency must not dilute valid rolling latency window
        assertEquals(25.0, afterFailure.avgInferenceMs, 0.001)

        tracker.reset()
        val afterReset = tracker.snapshot()
        assertEquals(0, afterReset.sampleCount)
        assertEquals(0L, afterReset.analyzedFrameCount)
        assertEquals(0L, afterReset.successfulInferenceCount)
        assertEquals(0L, afterReset.failedInferenceCount)
        assertEquals(0.0, afterReset.maxObservedAnalysisMs, 0.001)
    }

    @Test
    fun imagePreprocessor_reusesDirectInputBufferAndOverwritesStaleValues() {
        val width = 2
        val height = 2
        val requiredBytes = 1 * 3 * width * height * 4
        val reusable = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())

        // Pre-fill entire buffer with a non-zero sentinel value and an offset position
        for (i in 0 until 12) {
            reusable.putFloat(999.0f)
        }
        reusable.position(8)
        reusable.limit(16)

        val blackPixels = IntArray(4) { 0xFF000000.toInt() }
        val firstOut = ImagePreprocessor.packPixelsToFloatBuffer(
            pixels = blackPixels,
            width = width,
            height = height,
            layout = TensorLayout.NCHW,
            targetBuffer = reusable
        )
        assertSame(reusable, firstOut)
        assertEquals(0, firstOut.position())
        assertEquals(requiredBytes, firstOut.limit())

        val firstFloats = FloatArray(12)
        firstOut.asFloatBuffer().get(firstFloats)
        assertTrue(firstFloats.all { it == 0.0f })

        // Reuse same ByteBuffer for white pixels and confirm complete overwrite
        firstOut.position(requiredBytes) // simulate TFLite reading to the end
        val whitePixels = IntArray(4) { 0xFFFFFFFF.toInt() }
        val secondOut = ImagePreprocessor.packPixelsToFloatBuffer(
            pixels = whitePixels,
            width = width,
            height = height,
            layout = TensorLayout.NCHW,
            targetBuffer = firstOut
        )
        assertSame(reusable, secondOut)
        assertEquals(0, secondOut.position())
        assertEquals(requiredBytes, secondOut.limit())

        val secondFloats = FloatArray(12)
        secondOut.asFloatBuffer().get(secondFloats)
        assertTrue(secondFloats.all { kotlin.math.abs(it - 1.0f) < 0.0001f })
    }
}
