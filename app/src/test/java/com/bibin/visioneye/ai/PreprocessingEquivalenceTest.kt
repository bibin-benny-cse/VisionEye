package com.bibin.visioneye.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JVM tests verifying normalization LUT equivalence, NCHW buffer/scratch reuse,
 * rotation + letterbox coordinate geometry across non-square resolutions, invalid box guards,
 * source-conversion telemetry tracking, and mutable result collection isolation.
 */
class PreprocessingEquivalenceTest {

    @Test
    fun normalizationLut_isBitExactWithDivisionAcrossAllByteValues() {
        for (channel in 0..255) {
            val expected = channel / 255.0f
            val actual = ImagePreprocessor.BYTE_TO_NORM_FLOAT[channel]
            assertEquals(expected.toBits(), actual.toBits())
        }
    }

    @Test
    fun packPixelsToFloatBuffer_asymmetricNonSquareNchwOrderingAndCompleteOverwrite() {
        val width = 3
        val height = 2
        val requiredBytes = 1 * 3 * width * height * 4
        val reusable = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())

        // Simulate stale data with non-zero position and partial limit
        for (i in 0 until (width * height * 3)) {
            reusable.putFloat(123.0f)
        }
        reusable.position(12)
        reusable.limit(32)

        // Frame 1: distinct per-pixel RGB channels
        val pixelsFrame1 = intArrayOf(
            rgb(255, 0, 0),
            rgb(0, 128, 0),
            rgb(0, 0, 255),
            rgb(64, 32, 16),
            rgb(10, 20, 30),
            rgb(200, 150, 100)
        )
        val out1 = ImagePreprocessor.packPixelsToFloatBuffer(
            pixels = pixelsFrame1,
            width = width,
            height = height,
            layout = TensorLayout.NCHW,
            targetBuffer = reusable
        )
        assertSame(reusable, out1)
        assertEquals(0, out1.position())
        assertEquals(requiredBytes, out1.limit())

        val f1 = FloatArray(18)
        out1.asFloatBuffer().get(f1)
        // Red plane: 0..5
        assertEquals(1.0f, f1[0], 0.0001f)
        assertEquals(0.0f, f1[1], 0.0001f)
        assertEquals(0.0f, f1[2], 0.0001f)
        assertEquals(64 / 255f, f1[3], 0.0001f)
        assertEquals(10 / 255f, f1[4], 0.0001f)
        assertEquals(200 / 255f, f1[5], 0.0001f)
        // Green plane: 6..11
        assertEquals(0.0f, f1[6], 0.0001f)
        assertEquals(128 / 255f, f1[7], 0.0001f)
        assertEquals(150 / 255f, f1[11], 0.0001f)
        // Blue plane: 12..17
        assertEquals(1.0f, f1[14], 0.0001f)
        assertEquals(100 / 255f, f1[17], 0.0001f)

        // Frame 2: completely overwrite same buffer with uniform mid-gray
        out1.position(requiredBytes)
        val pixelsFrame2 = IntArray(width * height) { rgb(51, 102, 153) }
        val out2 = ImagePreprocessor.packPixelsToFloatBuffer(
            pixels = pixelsFrame2,
            width = width,
            height = height,
            layout = TensorLayout.NCHW,
            targetBuffer = out1
        )
        assertSame(reusable, out2)
        assertEquals(0, out2.position())
        assertEquals(requiredBytes, out2.limit())

        val f2 = FloatArray(18)
        out2.asFloatBuffer().get(f2)
        for (p in 0 until 6) {
            assertEquals(51 / 255f, f2[p], 0.0001f)
            assertEquals(102 / 255f, f2[6 + p], 0.0001f)
            assertEquals(153 / 255f, f2[12 + p], 0.0001f)
        }
    }

    @Test
    fun rotateAndLetterboxGeometry_supportsAllRotationsAndNonSquareResolutions() {
        // Landscape sensor 640x480 rotated 90 deg -> upright 480x640 -> letterboxed into 640x640
        val portrait90 = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 640,
            sourceHeight = 480,
            orientationDegrees = 90,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(480, portrait90.originalWidth)
        assertEquals(640, portrait90.originalHeight)
        assertEquals(1.0f, portrait90.scale, 0.0001f)
        assertEquals(80.0f, portrait90.padX, 0.001f)
        assertEquals(0.0f, portrait90.padY, 0.001f)

        // Same upright height ratio check at 270 deg
        val portrait270 = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 640,
            sourceHeight = 480,
            orientationDegrees = 270,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(portrait90, portrait270)

        // 0 deg keeps landscape 640x480 -> padY = 80
        val landscape0 = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 640,
            sourceHeight = 480,
            orientationDegrees = 0,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(640, landscape0.originalWidth)
        assertEquals(480, landscape0.originalHeight)
        assertEquals(1.0f, landscape0.scale, 0.0001f)
        assertEquals(0.0f, landscape0.padX, 0.001f)
        assertEquals(80.0f, landscape0.padY, 0.001f)

        // 180 deg preserves 0 deg dimensions & padding
        val landscape180 = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 640,
            sourceHeight = 480,
            orientationDegrees = 180,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(landscape0, landscape180)

        // High-res non-square 1920x1080 rotated 90 deg -> upright 1080x1920 -> scale = 1/3, padX = 140
        val hd90 = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 1920,
            sourceHeight = 1080,
            orientationDegrees = 90,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(1080, hd90.originalWidth)
        assertEquals(1920, hd90.originalHeight)
        assertEquals(640f / 1920f, hd90.scale, 0.0001f)
        assertEquals(140f, hd90.padX, 0.05f)
        assertEquals(0f, hd90.padY, 0.001f)

        // Inverse mapping: center box in 640x640 model space back to normalized upright coords
        // Model box center=(320, 320), w=180, h=320 -> upright X range [140..500] has width 360 -> 0.25..0.75
        val mapped = hd90.mapBoxToNormalized(cx = 320f, cy = 320f, width = 180f, height = 320f)
        assertEquals(0.25f, mapped.left, 0.005f)
        assertEquals(0.75f, mapped.right, 0.005f)
        assertEquals(0.25f, mapped.top, 0.005f)
        assertEquals(0.75f, mapped.bottom, 0.005f)
    }

    @Test
    fun letterboxTransform_rejectsInvalidDimensionsAndNonFiniteBoxes() {
        val invalidTransform = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 0,
            sourceHeight = 480,
            orientationDegrees = 90,
            targetWidth = 640,
            targetHeight = 640
        )
        assertEquals(0f, invalidTransform.scale, 0.0001f)
        val zeroBox = invalidTransform.mapBoxToNormalized(320f, 320f, 100f, 100f)
        assertEquals(0f, zeroBox.width, 0.0001f)

        val valid = ImagePreprocessor.computeRotateAndLetterboxTransform(
            sourceWidth = 640,
            sourceHeight = 480,
            orientationDegrees = 90,
            targetWidth = 640,
            targetHeight = 640
        )
        val nanBox = valid.mapBoxToNormalized(Float.NaN, 320f, 50f, 50f)
        assertEquals(0f, nanBox.width, 0.0001f)
        assertEquals(0f, nanBox.height, 0.0001f)

        val infBox = valid.mapBoxToNormalized(320f, 320f, Float.POSITIVE_INFINITY, 50f)
        assertEquals(0f, infBox.width, 0.0001f)
    }

    @Test
    fun rollingPerformanceTracker_tracksSourceConversionAndRotationTelemetry() {
        val tracker = RollingPerformanceTracker(windowCapacity = 5, statsRefreshIntervalFrames = 1)
        val bufferStats = DetectorBufferStats(
            inputBufferAllocations = 1L,
            outputBufferAllocations = 1L,
            inputBufferReuses = 2L,
            outputBufferReuses = 2L,
            reusableLetterboxBitmapAllocations = 1L,
            letterboxBitmapReuses = 2L,
            intermediateRotationBitmapAllocations = 0L,
            pixelScratchArrayAllocations = 1L,
            pixelScratchArrayReuses = 2L,
            lastBufferReallocationReason = "Interpreter initialized (640x640)"
        )
        tracker.recordFrame(
            admissionUptimeMs = 200L,
            frameConversionMs = 2.5,
            preprocessingMs = 1.2,
            tensorPreparationMs = 3.1,
            inferenceMs = 24.0,
            postprocessingMs = 0.8,
            trackingAndSpatialMs = 0.2,
            relevanceAndRankingMs = 0.1,
            totalAnalysisMs = 31.9,
            frameAgeAtPublishMs = 38L,
            frameAgeSourceLabel = "Sensor+Pipeline",
            inferenceSucceeded = true,
            cameraArrivalFps = 30.0,
            analyzedFps = 5.0,
            schedulerDroppedCount = 5L,
            bufferStats = bufferStats,
            sourceWidth = 640,
            sourceHeight = 480,
            frameRotationDegrees = 90,
            sourceConversionReused = false
        )
        val second = tracker.recordFrame(
            admissionUptimeMs = 400L,
            frameConversionMs = 0.8,
            preprocessingMs = 1.0,
            tensorPreparationMs = 2.9,
            inferenceMs = 22.0,
            postprocessingMs = 0.7,
            trackingAndSpatialMs = 0.2,
            relevanceAndRankingMs = 0.1,
            totalAnalysisMs = 27.7,
            frameAgeAtPublishMs = 32L,
            frameAgeSourceLabel = "Sensor+Pipeline",
            inferenceSucceeded = true,
            cameraArrivalFps = 30.0,
            analyzedFps = 5.0,
            schedulerDroppedCount = 10L,
            bufferStats = bufferStats,
            sourceWidth = 1280,
            sourceHeight = 720,
            frameRotationDegrees = 0,
            sourceConversionReused = true
        )

        assertEquals(1L, second.sourceConversionBitmapAllocations)
        assertEquals(1L, second.sourceConversionBitmapReuses)
        assertEquals(1280, second.lastSourceWidth)
        assertEquals(720, second.lastSourceHeight)
        assertEquals(0, second.lastFrameRotationDegrees)
        assertEquals(0L, second.bufferStats.intermediateRotationBitmapAllocations)
        assertEquals(1L, second.bufferStats.pixelScratchArrayAllocations)
        assertEquals(2L, second.bufferStats.pixelScratchArrayReuses)
        assertEquals("Interpreter initialized (640x640)", second.bufferStats.lastBufferReallocationReason)
    }

    @Test
    fun publishedYoloDebugStateSnapshots_remainIsolatedAcrossSuccessiveDecisions() {
        val engine = com.bibin.visioneye.fusion.decision.DefaultDecisionEngine()
        val det1 = Detection(
            classId = 0,
            label = "person",
            confidence = 0.85f,
            boundingBox = BoundingBox(0.35f, 0.20f, 0.65f, 0.85f),
            position = HorizontalPosition.CENTER,
            timestampMs = 100L
        )
        engine.process(listOf(det1), timestampMs = 100L)
        val res1 = engine.process(listOf(det1), timestampMs = 300L)
        val publishedList1 = res1.relevantObstacles
        val publishedTrackIds1 = res1.trackingDiagnostics.activeTrackIds

        // Next cycle removes all detections & expires tracks
        val res2 = engine.process(emptyList(), timestampMs = 2000L)
        val publishedList2 = res2.relevantObstacles

        assertNotSame(publishedList1, publishedList2)
        assertTrue(publishedList1.isNotEmpty())
        assertTrue(publishedTrackIds1.isNotEmpty())
        assertTrue(publishedList2.isEmpty())
    }

    private fun rgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }
}
