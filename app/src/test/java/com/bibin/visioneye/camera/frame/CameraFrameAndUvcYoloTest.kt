package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.PreviewCoordinateMapper
import com.bibin.visioneye.ai.PreviewScaleMode
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.FrameScheduler
import com.bibin.visioneye.camera.uvc.UvcDecodedPixelFormat
import com.bibin.visioneye.fusion.decision.DefaultDecisionEngine
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionResult
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class CameraFrameAndUvcYoloTest {

    private class FakeCameraFrame(
        sessionId: Long,
        width: Int = 640,
        height: Int = 480,
        arrivalElapsedMs: Long = 1_000L,
        source: CameraFrameSource = CameraFrameSource.DIRECT_UVC
    ) : CameraFrame {
        override val metadata = CameraFrameMetadata(
            source = source,
            sessionId = sessionId,
            width = width,
            height = height,
            pixelFormat = CameraFramePixelFormat.NV21,
            rotationDegrees = 0,
            isMirrored = false,
            arrivalElapsedMs = arrivalElapsedMs,
            sensorTimestampNs = null,
            ownership = FrameBufferOwnership.OWNED_PER_FRAME_COPY
        )

        var releaseCount = 0
        var convertCount = 0
        override var isReleased: Boolean = false
            private set

        override fun toBitmap(): Bitmap {
            check(!isReleased) { "Converted after release" }
            convertCount++
            throw UnsupportedOperationException("JVM stub avoids Bitmap allocation")
        }

        override fun release() {
            if (!isReleased) {
                isReleased = true
                releaseCount++
            }
        }
    }

    private class QueueExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runNext(): Boolean {
            val next = tasks.removeFirstOrNull() ?: return false
            next.run()
            return true
        }

        fun drainAll(): Int {
            var ran = 0
            while (runNext()) ran++
            return ran
        }
    }

    private class FakeReadyDetector : ObjectDetector {
        override val config: DetectorConfig = DetectorConfig()
        override val state: StateFlow<DetectorState> = MutableStateFlow(DetectorState.Ready)
        override val labels: List<String> = listOf("person")

        override fun initialize(): Boolean = true
        override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> = emptyList()
        override fun close() {}
    }

    private class RecordingSpeechController : SpeechController {
        val submittedMessages = mutableListOf<String>()
        val stoppedSources = mutableListOf<SpeechSource>()

        override fun submit(event: SpeechEvent): SpeechSubmissionResult {
            submittedMessages.add(event.message)
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
        }

        override fun speak(utterance: String, priority: SpeechPriority) {
            submittedMessages.add(utterance)
        }

        override fun stop() {}

        override fun stopForSource(source: SpeechSource) {
            stoppedSources.add(source)
        }
    }

    @Test
    fun uvcCameraFrame_tracksOwnershipSeparatesTimestampsAndRejectsUseAfterRelease() {
        val rawBytes = ByteArray(640 * 480 * 3 / 2)
        val frame = UvcCameraFrame(
            data = rawBytes,
            sessionId = 7L,
            width = 640,
            height = 480,
            decodedFormat = UvcDecodedPixelFormat.NV21,
            arrivalElapsedMs = 4_500L
        )

        assertEquals(CameraFrameSource.DIRECT_UVC, frame.metadata.source)
        assertEquals(7L, frame.metadata.sessionId)
        assertEquals(640, frame.metadata.width)
        assertEquals(480, frame.metadata.height)
        assertEquals(CameraFramePixelFormat.NV21, frame.metadata.pixelFormat)
        assertEquals(0, frame.metadata.rotationDegrees)
        assertFalse(frame.metadata.isMirrored)
        assertEquals(4_500L, frame.metadata.arrivalElapsedMs)
        assertNull(frame.metadata.sensorTimestampNs)
        assertEquals(FrameBufferOwnership.OWNED_PER_FRAME_COPY, frame.metadata.ownership)
        assertFalse(frame.isReleased)

        frame.release()
        assertTrue(frame.isReleased)

        try {
            frame.toBitmap()
            fail("Expected IllegalStateException when converting released frame")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun nv21Validation_rejectsOddDimensionsAndTruncatedBuffers() {
        val oddDims = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = 641 * 480 * 3 / 2,
            width = 641,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse(oddDims.isValid)

        val truncatedRgba = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = (4 * 4 * 4) - 1,
            width = 4,
            height = 4,
            format = UvcDecodedPixelFormat.RGBA
        )
        assertFalse(truncatedRgba.isValid)

        val validRgba = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = 4 * 4 * 4,
            width = 4,
            height = 4,
            format = UvcDecodedPixelFormat.RGBA
        )
        assertTrue(validRgba.isValid)
    }

    @Test
    fun nv21Conversion_preservesChromaOrderForKnownRedGreenBlueColors() {
        fun singleColorNv21(y: Int, u: Int, v: Int): ByteArray {
            // 2x2 NV21 = 4 Y bytes + 2 UV bytes (V first, U second)
            return byteArrayOf(
                y.toByte(), y.toByte(), y.toByte(), y.toByte(),
                v.toByte(), u.toByte()
            )
        }

        val redPixels = UvcPixelConverter.nv21ToArgbPixels(singleColorNv21(76, 85, 255), 2, 2)
        val r0 = (redPixels[0] shr 16) and 0xFF
        val g0 = (redPixels[0] shr 8) and 0xFF
        val b0 = redPixels[0] and 0xFF
        assertTrue("Expected high red, got R=$r0 G=$g0 B=$b0", r0 > 240 && g0 < 15 && b0 < 15)

        val greenPixels = UvcPixelConverter.nv21ToArgbPixels(singleColorNv21(150, 44, 21), 2, 2)
        val r1 = (greenPixels[0] shr 16) and 0xFF
        val g1 = (greenPixels[0] shr 8) and 0xFF
        val b1 = greenPixels[0] and 0xFF
        assertTrue("Expected high green, got R=$r1 G=$g1 B=$b1", g1 > 240 && r1 < 15 && b1 < 15)

        val bluePixels = UvcPixelConverter.nv21ToArgbPixels(singleColorNv21(29, 255, 107), 2, 2)
        val r2 = (bluePixels[0] shr 16) and 0xFF
        val g2 = (bluePixels[0] shr 8) and 0xFF
        val b2 = bluePixels[0] and 0xFF
        assertTrue("Expected high blue, got R=$r2 G=$g2 B=$b2", b2 > 240 && r2 < 15 && g2 < 15)
    }

    @Test
    fun rgbaConversion_preservesChannelOrderAndReusesScratchBuffer() {
        val rgba = byteArrayOf(
            0xFF.toByte(), 0x10.toByte(), 0x20.toByte(), 0xFF.toByte(),
            0x00.toByte(), 0xEE.toByte(), 0x80.toByte(), 0xAA.toByte()
        )
        val reusable = IntArray(4)
        val pixels = UvcPixelConverter.rgbaToArgbPixels(rgba, 2, 1, reusable)

        assertTrue(pixels === reusable)
        assertEquals(0xFFFF1020.toInt(), pixels[0])
        assertEquals(0xAA00EE80.toInt(), pixels[1])
    }

    @Test
    fun boundedLatestFrameRunner_replacesPendingFrameReleasesDroppedAndSerializesExecution() {
        val executor = QueueExecutor()
        var clock = 1_000L
        val concurrentCount = AtomicInteger(0)
        var maxConcurrentObserved = 0
        val analyzedSessionIds = mutableListOf<Long>()
        val analyzedArrivalTimes = mutableListOf<Long>()

        val runner = LatestFrameAnalysisRunner(
            executor = executor,
            scheduler = FrameScheduler(targetFps = 5.0),
            clockMs = { clock },
            onAnalyzeFrame = { frame, _, shouldPublish ->
                val active = concurrentCount.incrementAndGet()
                if (active > maxConcurrentObserved) maxConcurrentObserved = active
                try {
                    analyzedSessionIds.add(frame.metadata.sessionId)
                    analyzedArrivalTimes.add(frame.metadata.arrivalElapsedMs)
                    val publish = shouldPublish()
                    FrameProcessingTimings(
                        published = publish,
                        conversionDurationMs = 3L,
                        inferenceDurationMs = 25L,
                        totalProcessingDurationMs = 28L
                    )
                } finally {
                    concurrentCount.decrementAndGet()
                }
            }
        )

        runner.configure(sessionId = 10L, isEnabled = true)

        val f1 = FakeCameraFrame(sessionId = 10L, arrivalElapsedMs = 1_000L)
        val f2 = FakeCameraFrame(sessionId = 10L, arrivalElapsedMs = 1_033L)
        val f3 = FakeCameraFrame(sessionId = 10L, arrivalElapsedMs = 1_066L)
        val f4 = FakeCameraFrame(sessionId = 10L, arrivalElapsedMs = 1_250L)

        // Frame 1 admitted on worker
        runner.submit(f1)
        // Frames 2, 3, 4 arrive while worker is busy -> 2 and 3 replaced & released immediately!
        runner.submit(f2)
        runner.submit(f3)
        runner.submit(f4)

        assertTrue("f2 must be released immediately when replaced by f3", f2.isReleased)
        assertTrue("f3 must be released immediately when replaced by f4", f3.isReleased)
        assertEquals(0, f2.convertCount)
        assertEquals(0, f3.convertCount)
        assertFalse("f4 should stay pending until worker finishes f1", f4.isReleased)

        // Simulate slow inference (>200ms) so f4 drains cleanly when worker completes
        clock = 1_260L
        assertEquals(1, executor.drainAll())

        assertTrue(f1.isReleased)
        assertTrue(f4.isReleased)
        assertEquals(1, maxConcurrentObserved)
        assertEquals(listOf(10L, 10L), analyzedSessionIds)
        assertEquals(listOf(1_000L, 1_250L), analyzedArrivalTimes)
        assertEquals(2L, runner.metrics.value.completedInferenceCount)
        assertEquals(2L, runner.metrics.value.droppedOrSkippedCount)
    }

    @Test
    fun staleSessionFramesAndResults_areRejectedAfterStopOrSessionSwitch() {
        val executor = QueueExecutor()
        var clock = 2_000L
        val speech = RecordingSpeechController()
        val analyzer = YoloFrameAnalyzer(
            detector = FakeReadyDetector(),
            speechController = speech
        )
        var shouldPublishSeenInsideWorker = true
        lateinit var runnerRef: LatestFrameAnalysisRunner

        runnerRef = LatestFrameAnalysisRunner(
            executor = executor,
            scheduler = FrameScheduler(targetFps = 5.0),
            clockMs = { clock },
            onSessionReset = { analyzer.reset() },
            onAnalyzeFrame = { _, _, shouldPublish ->
                // Simulate webcam disconnect happening mid-inference BEFORE result publication!
                runnerRef.configure(sessionId = 0L, isEnabled = false, resetDetectionsOnStop = true)
                shouldPublishSeenInsideWorker = shouldPublish()
                FrameProcessingTimings(published = shouldPublishSeenInsideWorker)
            }
        )

        runnerRef.configure(sessionId = 1L, isEnabled = true)

        // Frame from wrong session (99L) is rejected immediately without execution
        val wrongSessionFrame = FakeCameraFrame(sessionId = 99L, arrivalElapsedMs = 2_000L)
        runnerRef.submit(wrongSessionFrame)
        assertTrue(wrongSessionFrame.isReleased)
        assertEquals(0L, runnerRef.metrics.value.admittedAnalysisCount)

        // Admitted frame from session 1L, then worker runs while disconnect occurs mid-inference
        val activeFrame = FakeCameraFrame(sessionId = 1L, arrivalElapsedMs = 2_050L)
        runnerRef.submit(activeFrame)
        clock = 2_100L
        executor.drainAll()

        assertTrue(activeFrame.isReleased)
        assertFalse("Disconnect mid-inference must reject result publication", shouldPublishSeenInsideWorker)
        assertEquals(0L, runnerRef.metrics.value.completedInferenceCount)
        assertTrue("Disconnect must reset obstacle speech source", speech.stoppedSources.contains(SpeechSource.OBSTACLE))
        assertTrue("Disconnect must clear detections", analyzer.yoloState.value.detections.isEmpty())

        // Also verify YoloFrameAnalyzer refuses stale frames without invoking toBitmap()
        val uncalledFrame = FakeCameraFrame(sessionId = 1L, arrivalElapsedMs = 2_200L)
        val timings = analyzer.analyzeFrame(uncalledFrame) { false }
        assertFalse(timings.published)
        assertEquals(0, uncalledFrame.convertCount)
    }

    @Test
    fun previewCoordinateMapper_aligns4By3And16By9UvcWithFitCenterAndMirroring() {
        val centerBox = BoundingBox(left = 0.25f, top = 0.25f, right = 0.75f, bottom = 0.75f)

        // 4:3 (640x480) inside 1080x720 container (aspect 1.5 -> pillarboxed width 960, offsetX = 60)
        val rect4x3 = PreviewCoordinateMapper.mapBoxToView(
            box = centerBox,
            viewWidth = 1080f,
            viewHeight = 720f,
            streamWidth = 640f,
            streamHeight = 480f,
            scaleMode = PreviewScaleMode.FIT_CENTER,
            preserveSourceAspect = true
        )
        assertEquals(300f, rect4x3.left, 0.5f)   // 60 + 0.25 * 960
        assertEquals(180f, rect4x3.top, 0.5f)    // 0 + 0.25 * 720
        assertEquals(780f, rect4x3.right, 0.5f)  // 60 + 0.75 * 960
        assertEquals(540f, rect4x3.bottom, 0.5f) // 0 + 0.75 * 720

        // 16:9 (1280x720) inside 1080x720 container (letterboxed height 607.5, offsetY = 56.25)
        val rect16x9 = PreviewCoordinateMapper.mapBoxToView(
            box = centerBox,
            viewWidth = 1080f,
            viewHeight = 720f,
            streamWidth = 1280f,
            streamHeight = 720f,
            scaleMode = PreviewScaleMode.FIT_CENTER,
            preserveSourceAspect = true
        )
        assertEquals(270f, rect16x9.left, 0.5f)    // 0 + 0.25 * 1080
        assertEquals(208.125f, rect16x9.top, 0.5f) // 56.25 + 0.25 * 607.5
        assertEquals(810f, rect16x9.right, 0.5f)
        assertEquals(511.875f, rect16x9.bottom, 0.5f)

        // Asymmetric box with mirroring flips left/right cleanly
        val leftBox = BoundingBox(left = 0.1f, top = 0.2f, right = 0.3f, bottom = 0.4f)
        val mirrored = PreviewCoordinateMapper.mapBoxToView(
            box = leftBox,
            viewWidth = 1280f,
            viewHeight = 720f,
            streamWidth = 1280f,
            streamHeight = 720f,
            scaleMode = PreviewScaleMode.FIT_CENTER,
            preserveSourceAspect = true,
            isMirrored = true
        )
        assertEquals(0.7f * 1280f, mirrored.left, 0.5f)
        assertEquals(0.9f * 1280f, mirrored.right, 0.5f)
    }

    @Test
    fun nv21AndRgbaValidation_rejectsOversizedAndTruncatedAmbiguousBuffers() {
        val oversizedNv21 = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = (640 * 480 * 3 / 2) + 8,
            width = 640,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse("Oversized ambiguous NV21 buffer must be rejected", oversizedNv21.isValid)

        val oversizedRgba = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = (4 * 4 * 4) + 4,
            width = 4,
            height = 4,
            format = UvcDecodedPixelFormat.RGBA
        )
        assertFalse("Oversized ambiguous RGBA buffer must be rejected", oversizedRgba.isValid)

        val zeroHeight = UvcPixelConverter.validateLayout(
            isNullBuffer = false,
            byteCount = 0,
            width = 640,
            height = 0,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse("Zero dimensions must be rejected", zeroHeight.isValid)
    }

    @Test
    fun latestFrameRunner_rapidDisableReEnableInSameSession_rejectsStaleResultsAndResetsMetrics() {
        val executor = QueueExecutor()
        var clock = 10_000L
        lateinit var runnerRef: LatestFrameAnalysisRunner
        val seenGenerations = mutableListOf<Long>()
        var staleWorkerPublished = true

        runnerRef = LatestFrameAnalysisRunner(
            executor = executor,
            scheduler = FrameScheduler(targetFps = 5.0),
            clockMs = { clock },
            onAnalyzeFrame = { _, capturedGen, isCurrent ->
                seenGenerations.add(capturedGen)
                if (capturedGen == 2L) {
                    // Rapid toggle disable -> re-enable INSIDE the SAME sessionId = 1L!
                    runnerRef.configure(sessionId = 1L, isEnabled = false, resetDetectionsOnStop = true)
                    runnerRef.configure(sessionId = 1L, isEnabled = true, resetDetectionsOnStop = true)
                    staleWorkerPublished = isCurrent()
                    return@LatestFrameAnalysisRunner FrameProcessingTimings(published = staleWorkerPublished)
                }
                FrameProcessingTimings(
                    published = isCurrent(),
                    conversionDurationMs = 5L,
                    inferenceDurationMs = 20L,
                    totalProcessingDurationMs = 25L
                )
            }
        )

        val genA = runnerRef.configure(sessionId = 1L, isEnabled = true)
        assertEquals(2L, genA)

        val f1 = FakeCameraFrame(sessionId = 1L, arrivalElapsedMs = 10_000L)
        runnerRef.submit(f1)
        assertEquals(1, executor.drainAll())

        assertFalse("Rapid disable+re-enable in same session must invalidate in-flight worker", staleWorkerPublished)
        assertTrue(f1.isReleased)
        assertEquals(0L, runnerRef.metrics.value.completedInferenceCount)
        assertTrue(runnerRef.currentAnalysisGeneration() > genA)

        // Fresh frame after re-enable succeeds cleanly under new generation
        clock = 10_300L
        val f2 = FakeCameraFrame(sessionId = 1L, arrivalElapsedMs = 10_300L)
        runnerRef.submit(f2)
        assertEquals(1, executor.drainAll())
        assertTrue(f2.isReleased)
        assertEquals(1L, runnerRef.metrics.value.completedInferenceCount)
        assertEquals(listOf(2L, runnerRef.currentAnalysisGeneration()), seenGenerations)
    }

    @Test
    fun latestFrameRunner_executorRejectionAndShutdown_releasesPendingAndAdmittedFrames() {
        val rejectingExecutor = Executor { throw RejectedExecutionException("Executor saturated") }
        val clock = 5_000L
        val runner = LatestFrameAnalysisRunner(
            executor = rejectingExecutor,
            scheduler = FrameScheduler(targetFps = 5.0),
            clockMs = { clock },
            onAnalyzeFrame = { _, _, _ -> FrameProcessingTimings(published = true) }
        )

        runner.configure(sessionId = 4L, isEnabled = true)
        val f1 = FakeCameraFrame(sessionId = 4L, arrivalElapsedMs = 5_000L)
        runner.submit(f1)

        assertTrue("Rejected frame must be released immediately", f1.isReleased)
        assertEquals(1, f1.releaseCount)
        assertEquals(1L, runner.metrics.value.droppedOrSkippedCount)
        assertTrue(runner.metrics.value.lastError?.contains("Executor rejected") == true)

        // Verify shutdown releases queued pending frames without running worker
        val manualQueue = QueueExecutor()
        val shutdownRunner = LatestFrameAnalysisRunner(
            executor = manualQueue,
            scheduler = FrameScheduler(targetFps = 5.0),
            clockMs = { clock },
            onAnalyzeFrame = { _, _, _ ->
                fail("Shutdown runner must not execute queued work")
                FrameProcessingTimings(published = false)
            }
        )
        shutdownRunner.configure(sessionId = 5L, isEnabled = true)
        val f2 = FakeCameraFrame(sessionId = 5L, arrivalElapsedMs = 5_000L)
        shutdownRunner.submit(f2)
        shutdownRunner.shutdown()
        manualQueue.drainAll()
        assertTrue(f2.isReleased)
        assertEquals(0L, shutdownRunner.metrics.value.completedInferenceCount)
    }

    @Test
    fun yoloFrameAnalyzer_midInferenceInvalidation_blocksDetectionSpeechErrorAndTrackingLeak() {
        var fakeElapsedMs = 1_000L
        var fakeWallMs = 1_700_000_000_000L
        val speech = RecordingSpeechController()
        val decisionEngine = DefaultDecisionEngine()
        var throwErrorOnNextDetect = false
        var hookDuringDetect: () -> Unit = {}

        val detector = object : ObjectDetector {
            private val _state = MutableStateFlow<DetectorState>(DetectorState.Ready)
            override val config = DetectorConfig()
            override val state: StateFlow<DetectorState> = _state
            override val labels = listOf("person")
            override fun initialize(): Boolean = true
            override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> {
                hookDuringDetect()
                if (throwErrorOnNextDetect) {
                    throw IllegalStateException("Transient TFLite failure")
                }
                return listOf(
                    Detection(
                        label = "person",
                        confidence = 0.92f,
                        boundingBox = BoundingBox(0.35f, 0.25f, 0.65f, 0.85f)
                    )
                )
            }
            override fun close() {}
        }

        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val dummyBitmap = unsafe.allocateInstance(Bitmap::class.java) as Bitmap
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            decisionEngine = decisionEngine,
            speechController = speech,
            elapsedTimeProvider = { fakeElapsedMs },
            wallTimeProvider = { fakeWallMs }
        )

        val validFrame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.DIRECT_UVC,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.NV21,
                rotationDegrees = 0,
                isMirrored = false,
                arrivalElapsedMs = 1_000L,
                sensorTimestampNs = null,
                ownership = FrameBufferOwnership.OWNED_PER_FRAME_COPY
            )
            override var isReleased = false
            override fun toBitmap(): Bitmap = dummyBitmap
            override fun release() { isReleased = true }
        }

        // Case 1: Invalidate mid-inference during valid detection
        val capturedGen1 = analyzer.currentGeneration()
        hookDuringDetect = {
            analyzer.invalidateGeneration(reEnable = false, reason = "Detection toggled off mid-inference")
        }
        val timings1 = analyzer.analyzeFrameWithGeneration(validFrame, capturedGen1)
        assertFalse("Invalidated mid-inference result must not publish", timings1.published)
        assertTrue(analyzer.yoloState.value.detections.isEmpty())
        assertTrue(decisionEngine.getActiveTracks().isEmpty())
        assertTrue(speech.submittedMessages.isEmpty())

        // Case 2: Re-enable, invalidate mid-inference while detector throws error -> stale error discarded
        val capturedGen2 = analyzer.invalidateGeneration(reEnable = true)
        throwErrorOnNextDetect = true
        hookDuringDetect = {
            analyzer.invalidateGeneration(reEnable = true, reason = "Source switched mid-error")
        }
        val timings2 = analyzer.analyzeFrameWithGeneration(validFrame, capturedGen2)
        assertFalse(timings2.published)
        assertEquals(0, analyzer.yoloState.value.consecutiveErrors)
        assertEquals(DetectorStatusCode.MODEL_READY, analyzer.yoloState.value.statusCode)

        // Case 3: Fresh inference in current generation commits cleanly and stamps monotonic elapsed time
        throwErrorOnNextDetect = false
        hookDuringDetect = {}
        fakeElapsedMs = 1_250L
        val currentGen = analyzer.currentGeneration()
        val timings3 = analyzer.analyzeFrameWithGeneration(validFrame, currentGen)
        assertTrue(timings3.published)
        assertEquals(1, analyzer.yoloState.value.detections.size)
        assertEquals(currentGen, analyzer.yoloState.value.analysisGeneration)
        assertEquals(1_250L, analyzer.yoloState.value.lastValidInferenceElapsedMs)
    }

    @Test
    fun uvcReusableConversionBuffers_defersReleaseWhileBorrowedAndFreesOnEndBorrow() {
        val buffers = UvcReusableConversionBuffers()
        buffers.beginBorrow()
        assertTrue(buffers.hasActiveBorrow())

        // Releasing while borrowed marks retired without throwing or corrupting active worker
        buffers.release()
        assertTrue(buffers.hasActiveBorrow())

        // Ending final borrow retires deferred buffers cleanly
        buffers.endBorrow()
        assertFalse(buffers.hasActiveBorrow())
    }
}
