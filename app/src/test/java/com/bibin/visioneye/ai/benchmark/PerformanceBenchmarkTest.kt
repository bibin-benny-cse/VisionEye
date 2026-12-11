package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.TensorEquivalenceResult
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.CapturedInMemoryFrame
import com.bibin.visioneye.camera.FrameAnalysisDispatcher
import com.bibin.visioneye.camera.FrameScheduler
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraFrameMetadata
import com.bibin.visioneye.camera.frame.CameraFramePixelFormat
import com.bibin.visioneye.camera.frame.CameraFrameSource
import com.bibin.visioneye.camera.frame.FrameBufferOwnership
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PerformanceBenchmarkTest {

    private fun allocateTestBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private class FakeBenchmarkDetector(
        override val config: DetectorConfig = DetectorConfig(numThreads = 4),
        private val sleepPerDetectMs: Long = 0L,
        private val detectorFailAfterCalls: Int? = null
    ) : ObjectDetector {
        private val _state = MutableStateFlow<DetectorState>(DetectorState.Uninitialized)
        override val state: StateFlow<DetectorState> = _state.asStateFlow()
        override val labels: List<String> = listOf("person", "chair")

        @Volatile
        var currentThreads: Int = config.numThreads
        val reconfiguredHistory = mutableListOf<Int>()
        val strategiesObserved = mutableListOf<TensorPackingStrategy>()
        val detectCallCount = AtomicInteger(0)
        var onReconfigureThreadCount: ((Int) -> Boolean)? = null
        var nextDetections: (Int) -> List<Detection> = { threads ->
            listOf(
                Detection(
                    classId = 56,
                    label = "chair",
                    confidence = if (threads == 1) 0.86f else 0.87f,
                    boundingBox = BoundingBox(0.35f, 0.40f, 0.65f, 0.85f),
                    position = HorizontalPosition.CENTER,
                    timestampMs = 1000L
                )
            )
        }

        override fun initialize(): Boolean {
            _state.value = DetectorState.Ready
            return true
        }

        override fun activeThreadCount(): Int = currentThreads

        override fun reconfigureThreadCount(numThreads: Int): Boolean {
            val overrideResult = onReconfigureThreadCount?.invoke(numThreads)
            if (overrideResult != null && !overrideResult) {
                return false
            }
            currentThreads = numThreads
            reconfiguredHistory.add(numThreads)
            _state.value = DetectorState.Ready
            return true
        }

        override fun estimatedScratchMemoryBytes(): Long = 4_915_200L

        override fun compareTensorPreparationStrategies(
            bitmap: Bitmap,
            orientationDegrees: Int
        ): TensorEquivalenceResult = TensorEquivalenceResult(
            elementCount = 1_228_800,
            byteCountA = 4_915_200,
            byteCountB = 4_915_200,
            isBitwiseEqual = true,
            maxAbsDiff = 0f,
            mismatchedElements = 0
        )

        override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
            detectWithTimings(bitmap, orientationDegrees).detections

        override fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int): DetectorTimedResult =
            detectWithTensorStrategy(bitmap, orientationDegrees, TensorPackingStrategy.OPTIMIZED_BULK)

        override fun detectWithTensorStrategy(
            bitmap: Bitmap,
            orientationDegrees: Int,
            strategy: TensorPackingStrategy
        ): DetectorTimedResult {
            strategiesObserved.add(strategy)
            val count = detectCallCount.incrementAndGet()
            if (sleepPerDetectMs > 0L) Thread.sleep(sleepPerDetectMs)
            if (detectorFailAfterCalls != null && count >= detectorFailAfterCalls) {
                _state.value = DetectorState.InferenceError("Simulated TFLite error")
                return DetectorTimedResult(detections = emptyList(), detectorTotalNs = 1_000_000L)
            }
            val dets = nextDetections(currentThreads)
            val interpNs = when (currentThreads) {
                1 -> 24_000_000L
                2 -> 14_000_000L
                else -> 8_000_000L
            }
            val isRef = strategy == TensorPackingStrategy.REFERENCE_SCALAR
            val pixelExtractionNs = 800_000L
            val rgbPackNs = if (isRef) 180_000_000L else 6_000_000L
            val bulkTransferNs = if (isRef) 0L else 1_200_000L
            val outputPrepNs = 200_000L
            val tensorPrepNs = pixelExtractionNs + rgbPackNs + bulkTransferNs + outputPrepNs
            val rotNs = 1_500_000L
            val decodeNs = 1_100_000L
            val nmsNs = 300_000L
            return DetectorTimedResult(
                detections = dets,
                rotationPreprocessNs = rotNs,
                tensorPrepNs = tensorPrepNs,
                pixelExtractionNs = pixelExtractionNs,
                rgbNormalizeAndPackNs = rgbPackNs,
                bulkBufferTransferNs = bulkTransferNs,
                outputBufferPrepNs = outputPrepNs,
                interpreterNs = interpNs,
                decodeNs = decodeNs,
                nmsNs = nmsNs,
                detectorTotalNs = rotNs + tensorPrepNs + interpNs + decodeNs + nmsNs
            )
        }

        override fun runtimeMetadata(): DetectorRuntimeMetadata = DetectorRuntimeMetadata(
            modelPath = config.modelPath,
            modelAssetSizeBytes = 12_841_243L,
            modelInputLayout = config.inputLayout.name,
            modelInputShape = listOf(1, 3, 640, 640),
            modelOutputShape = listOf(1, 84, 8400),
            inputDataType = "FLOAT32",
            outputDataType = "FLOAT32",
            confidenceThreshold = config.confidenceThreshold,
            iouThreshold = config.iouThreshold,
            maxDetections = config.maxDetections,
            activeThreadCount = currentThreads,
            availableProcessors = 8,
            initializationDurationMs = 15.0,
            runtimeExecutionNote = "Fake TFLite CPU ($currentThreads threads)"
        )

        override fun close() {
            _state.value = DetectorState.Closed
        }
    }

    @Test
    fun boundedLatencyRecorderHandlesEmptySingleKnownAndOverflowDatasets() {
        val recorder = BoundedLatencyRecorder(maxSamples = 512)

        // Empty dataset
        val empty = recorder.snapshot()
        assertEquals(0, empty.sampleCount)
        assertEquals(0.0, empty.minMs, 0.001)
        assertEquals(0.0, empty.p95Ms, 0.001)

        // Single value
        recorder.recordNs(42_500_000L)
        val single = recorder.snapshot()
        assertEquals(1, single.sampleCount)
        assertEquals(42.5, single.minMs, 0.001)
        assertEquals(42.5, single.maxMs, 0.001)
        assertEquals(42.5, single.meanMs, 0.001)
        assertEquals(42.5, single.p50Ms, 0.001)
        assertEquals(42.5, single.p90Ms, 0.001)
        assertEquals(42.5, single.p95Ms, 0.001)

        // Reset + known 1..100ms series
        recorder.reset()
        for (i in 1..100) {
            recorder.recordNs(i * 1_000_000L)
        }
        val known = recorder.snapshot()
        assertEquals(100, known.sampleCount)
        assertEquals(100, known.windowSampleCount)
        assertEquals(1.0, known.minMs, 0.001)
        assertEquals(100.0, known.maxMs, 0.001)
        assertEquals(50.5, known.meanMs, 0.001)
        assertEquals(50.0, known.p50Ms, 0.001)
        assertEquals(90.0, known.p90Ms, 0.001)
        assertEquals(95.0, known.p95Ms, 0.001)

        // Bounded ring capacity verification across 1,500 records
        recorder.reset()
        for (i in 1..1500) {
            recorder.recordNs(i * 1_000_000L)
        }
        val overflow = recorder.snapshot()
        assertEquals(1500, overflow.sampleCount)
        assertEquals("Ring window must remain bounded at maxSamples", 512, overflow.windowSampleCount)
        assertEquals(1.0, overflow.minMs, 0.001)
        assertEquals(1500.0, overflow.maxMs, 0.001)
        assertEquals(750.5, overflow.meanMs, 0.001)
    }

    @Test
    fun stageTimingAndMonotonicFreshnessCapturedAccurately() {
        val detector = FakeBenchmarkDetector()
        var wallMs = 5_000L
        var elapsedMs = 2_000L
        var nano = 1_000_000_000L

        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = {
                elapsedMs += 3L
                elapsedMs
            },
            wallTimeProvider = { wallMs },
            nanoTimeProvider = {
                nano += 500_000L // +0.5ms per nano read
                nano
            }
        )

        var capturedSample: LiveInferenceSample? = null
        analyzer.onBenchmarkSample = { capturedSample = it }

        val bmp = allocateTestBitmap()
        val arrivalMs = 1_990L
        val frame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 90,
                arrivalElapsedMs = arrivalMs,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() {}
        }

        val timings = analyzer.analyzeFrameWithGeneration(frame, analyzer.currentGeneration())
        assertTrue(timings.published)
        val stage = timings.stageTimings
        assertNotNull(stage)
        assertTrue(stage!!.conversionNs >= 0L)
        assertEquals(1_500_000L, stage.rotationPreprocessNs)
        assertEquals(8_200_000L, stage.tensorPrepNs)
        assertEquals(800_000L, stage.pixelExtractionNs)
        assertEquals(6_000_000L, stage.rgbNormalizeAndPackNs)
        assertEquals(1_200_000L, stage.bulkBufferTransferNs)
        assertEquals(200_000L, stage.outputBufferPrepNs)
        assertEquals(
            stage.tensorPrepNs,
            stage.pixelExtractionNs + stage.rgbNormalizeAndPackNs + stage.bulkBufferTransferNs + stage.outputBufferPrepNs
        )
        assertEquals(8_000_000L, stage.interpreterNs)
        assertEquals(1_100_000L, stage.decodeNs)
        assertEquals(300_000L, stage.nmsNs)
        assertEquals(19_100_000L, stage.detectorTotalNs)
        assertTrue(stage.decisionEngineNs > 0L)
        assertTrue(stage.totalFrameProcessingNs > 0L)

        val fresh = timings.freshnessMetrics
        assertNotNull(fresh)
        assertTrue(fresh!!.arrivalToAdmissionMs!! > 0L)
        assertTrue(fresh.analysisStartToCompletionMs >= 0L)
        assertTrue(fresh.arrivalToInferenceCompletionMs!! >= fresh.arrivalToAdmissionMs!!)
        assertTrue(fresh.arrivalToPublicationMs!! >= fresh.arrivalToInferenceCompletionMs!!)
        assertNull(fresh.sensorFrameAgeMs)
        assertNotNull(capturedSample)
    }

    @Test
    fun outputConsistencyComparatorToleratesMinorFloatDriftAndFlagsLargeDiffs() {
        val base = listOf(
            Detection(56, "chair", 0.85f, BoundingBox(0.30f, 0.40f, 0.60f, 0.80f), HorizontalPosition.CENTER, 1L)
        )
        val slightShift = listOf(
            Detection(56, "chair", 0.858f, BoundingBox(0.305f, 0.402f, 0.602f, 0.801f), HorizontalPosition.CENTER, 1L)
        )
        val mismatch = listOf(
            Detection(0, "person", 0.90f, BoundingBox(0.75f, 0.10f, 0.95f, 0.50f), HorizontalPosition.RIGHT, 1L)
        )

        val closeSummary = OutputConsistencyComparator.compare(base, slightShift)
        assertTrue(closeSummary.withinTolerance)
        assertEquals(1.0, closeSummary.classOverlapRatio, 0.001)
        assertTrue(closeSummary.meanMatchedIoU > 0.95)

        val diffSummary = OutputConsistencyComparator.compare(base, mismatch)
        assertFalse(diffSummary.withinTolerance)
        assertEquals(0.0, diffSummary.classOverlapRatio, 0.001)
    }

    @Test
    fun controlledBenchmarkExcludesWarmupComparesThreadsAndRestoresProductionConfig() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val dispatcher = FrameAnalysisDispatcher(FrameScheduler(targetFps = 5.0))
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = dispatcher,
            thermalProvider = {
                DeviceThermalSnapshot(
                    capturedAtElapsedMs = 100L,
                    thermalStatusCode = 0,
                    thermalStatusLabel = "NONE",
                    batteryLevelPercent = 82,
                    isCharging = false,
                    batteryStatusLabel = "DISCHARGING",
                    batteryTempCelsius = 31.4f,
                    deviceModel = "Test POCO F5",
                    androidRelease = "14",
                    sdkInt = 34,
                    supportedAbis = listOf("arm64-v8a")
                )
            },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 4 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        val started = coordinator.startControlledBenchmark(
            warmupIterations = 4,
            measuredIterations = 10,
            candidateThreads = listOf(1, 2, 4)
        )
        assertTrue(started)
        // Concurrent second run must be rejected
        assertFalse(coordinator.startControlledBenchmark(1, 2))

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        assertEquals(3, state.controlledResults.size)
        // Warmup (4) excluded -> only 10 measured per thread config
        for (res in state.controlledResults) {
            assertEquals(10, res.stageLatencies.detectorTotal.sampleCount)
            assertEquals(4, res.warmupIterations)
        }
        // Production thread count restored cleanly
        assertEquals(4, detector.currentThreads)
        assertNotNull(state.lastCompletedReportText)
        assertTrue(state.lastCompletedReportText!!.contains("Controlled Synthetic-Fixture Thread Comparison"))
        assertTrue(state.lastCompletedReportText!!.contains("Not run."))
        coordinator.shutdown()
    }

    @Test
    fun controlledBenchmarkCancellationStopsCleanlyAndRestoresProductionThreads() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4), sleepPerDetectMs = 25L)
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = {
                DeviceThermalSnapshot(0L, 0, "NONE", 80, false, "DISCHARGING", 30f, "Test", "14", 34, listOf("arm64-v8a"))
            },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 4 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        assertTrue(coordinator.startControlledBenchmark(warmupIterations = 10, measuredIterations = 40, candidateThreads = listOf(1, 4)))
        Thread.sleep(60)
        coordinator.cancelBenchmark()

        val deadline = System.currentTimeMillis() + 3_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        assertEquals(BenchmarkLifecycleState.CANCELLED, coordinator.state.value.lifecycleState)
        assertEquals(4, detector.currentThreads)
        coordinator.shutdown()
    }

    @Test
    fun liveBenchmarkRefusesWithoutCameraAndRestoresSchedulerOnSustainedRun() {
        val detector = FakeBenchmarkDetector()
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val scheduler = FrameScheduler(targetFps = 5.0)
        val dispatcher = FrameAnalysisDispatcher(scheduler)
        val elapsedClock = AtomicLong(1_000L)
        val liveReady = AtomicBoolean(false)

        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = dispatcher,
            thermalProvider = {
                DeviceThermalSnapshot(
                    capturedAtElapsedMs = elapsedClock.get(),
                    thermalStatusCode = 1,
                    thermalStatusLabel = "LIGHT",
                    batteryLevelPercent = 75,
                    isCharging = false,
                    batteryStatusLabel = "DISCHARGING",
                    batteryTempCelsius = 34.2f,
                    deviceModel = "Test Phone",
                    androidRelease = "14",
                    sdkInt = 34,
                    supportedAbis = listOf("arm64-v8a")
                )
            },
            isLiveCameraReady = { liveReady.get() },
            elapsedTimeProvider = { elapsedClock.get() },
            sleepFn = { stepMs ->
                val t = elapsedClock.addAndGet(500L)
                // Inject simulated live samples during measuring & warmup windows
                analyzer.onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = t,
                        published = true,
                        failed = false,
                        stageTimings = InferenceStageTimings(
                            conversionNs = 2_000_000L,
                            rotationPreprocessNs = 1_500_000L,
                            tensorPrepNs = 2_000_000L,
                            interpreterNs = if (t < 8_000L) 10_000_000L else 18_000_000L,
                            decodeNs = 1_000_000L,
                            nmsNs = 300_000L,
                            detectorTotalNs = if (t < 8_000L) 14_800_000L else 22_800_000L,
                            decisionEngineNs = 400_000L,
                            speechSubmissionNs = 100_000L,
                            totalFrameProcessingNs = if (t < 8_000L) 17_300_000L else 25_300_000L
                        ),
                        freshnessMetrics = FrameFreshnessMetrics(
                            frameSource = CameraFrameSource.PHONE_CAMERA_X,
                            cameraWidth = 640,
                            cameraHeight = 480,
                            arrivalToAdmissionMs = 3L,
                            analysisStartToCompletionMs = 17L,
                            arrivalToInferenceCompletionMs = 20L,
                            arrivalToPublicationMs = 21L
                        )
                    )
                )
            },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        // 1. Live benchmark without camera must transition cleanly to ERROR
        assertTrue(coordinator.startLiveBenchmark(warmupSeconds = 1, measuredSeconds = 2))
        val deadline1 = System.currentTimeMillis() + 3_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline1) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.ERROR, coordinator.state.value.lifecycleState)
        assertEquals(5.0, scheduler.targetFps, 0.001)

        // 2. Sustained run with unthrottled scheduler restores 5.0 FPS afterward & computes early/late windows
        liveReady.set(true)
        coordinator.setSchedulerMode(SchedulerBenchmarkMode.UNTHROTTLED)
        assertTrue(coordinator.startSustainedThermalBenchmark(warmupSeconds = 2, measuredSeconds = 10))
        val deadline2 = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline2) Thread.sleep(10)

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        // Production 5.0 FPS scheduler MUST be restored cleanly after UNTHROTTLED run
        assertEquals(5.0, scheduler.targetFps, 0.001)
        assertNotNull(state.liveSummary)
        assertEquals(4, state.liveSummary!!.warmupExcludedSamples) // 2s / 500ms step = 4 excluded
        assertTrue(state.liveSummary!!.completedFrames >= 19L)
        assertNotNull(state.sustainedEarlyWindow)
        assertNotNull(state.sustainedLateWindow)
        assertTrue(
            "Late window mean interpreter latency should reflect simulated increase",
            state.sustainedLateWindow!!.interpreter.meanMs > state.sustainedEarlyWindow!!.interpreter.meanMs
        )
        assertTrue(state.lastCompletedReportText!!.contains("Battery Sensor Temperature (C): 34.2"))
        coordinator.shutdown()
    }

    private fun testThermalSnapshot(elapsedMs: Long = 100L) = DeviceThermalSnapshot(
        capturedAtElapsedMs = elapsedMs,
        thermalStatusCode = 0,
        thermalStatusLabel = "NONE",
        batteryLevelPercent = 82,
        isCharging = false,
        batteryStatusLabel = "DISCHARGING",
        batteryTempCelsius = 31.4f,
        deviceModel = "Test POCO F5",
        androidRelease = "15",
        sdkInt = 35,
        supportedAbis = listOf("arm64-v8a")
    )

    @Test
    fun zeroDetectionOutputConsistencyIsExplicitlyLabeledInsufficientEvidence() {
        val emptySummary = OutputConsistencyComparator.compare(emptyList(), emptyList())
        assertTrue(emptySummary.withinTolerance)
        assertFalse(emptySummary.hasNonEmptyDetections)
        assertTrue(emptySummary.evidenceNote.contains("ZERO_DETECTIONS"))
        assertTrue(emptySummary.evidenceNote.contains("insufficient evidence"))
    }

    @Test
    fun abTensorBenchmarkRunsBothStrategiesComparesTensorsAndFlagsZeroDetections() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4)).apply {
            nextDetections = { emptyList() }
        }
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        assertTrue(coordinator.startAbTensorBenchmark(warmupIterations = 2, measuredIterations = 6))
        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        val ab = state.abBenchmarkSummary
        assertNotNull(ab)
        assertEquals(TensorPackingStrategy.REFERENCE_SCALAR, ab!!.referenceResult.strategy)
        assertEquals(TensorPackingStrategy.OPTIMIZED_BULK, ab.optimizedResult.strategy)
        assertEquals(6, ab.referenceResult.measuredIterations)
        assertEquals(6, ab.optimizedResult.measuredIterations)
        assertTrue(
            "Optimized tensorPrep mean should be lower than scalar reference",
            ab.optimizedResult.stageLatencies.tensorPrep.meanMs < ab.referenceResult.stageLatencies.tensorPrep.meanMs
        )
        assertTrue(ab.tensorEquivalence!!.isBitwiseEqual)
        assertEquals(4_915_200L, ab.scratchMemoryBytes)
        assertFalse(ab.outputConsistency!!.hasNonEmptyDetections)
        assertTrue(ab.sameFrameComparisonNote.contains("insufficient evidence"))
        assertTrue(state.lastCompletedReportText!!.contains("[A/B Tensor Preparation Benchmark]"))
        coordinator.shutdown()
    }

    @Test
    fun sameFrameCameraAbVerificationRunsBothStrategiesOnExactSameCapturedFrame() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val capturedBitmap = allocateTestBitmap()
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { true },
            singleFrameCapturer = { cb ->
                cb(
                    Result.success(
                        CapturedInMemoryFrame(
                            bitmap = capturedBitmap,
                            rotationDegrees = 90,
                            width = 640,
                            height = 480,
                            capturedAtElapsedMs = 1000L
                        )
                    )
                )
            },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        assertTrue(coordinator.startSameFrameCameraAbComparison())
        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        val sf = state.sameFrameAbResult
        assertNotNull(sf)
        assertEquals(90, sf!!.rotationDegrees)
        assertTrue(sf.tensorEquivalence!!.isBitwiseEqual)
        assertEquals(listOf(56), sf.outputConsistency.baselineClassIds)
        assertEquals(listOf(56), sf.outputConsistency.candidateClassIds)
        assertTrue(sf.outputConsistency.hasNonEmptyDetections)
        assertTrue(detector.strategiesObserved.contains(TensorPackingStrategy.REFERENCE_SCALAR))
        assertTrue(detector.strategiesObserved.contains(TensorPackingStrategy.OPTIMIZED_BULK))
        coordinator.shutdown()
    }

    @Test
    fun benchmarkLifecycleDoesNotPublishCompletedUntilRestorationFinishesAndRejectsStartDuringRestoring() {
        val enteredRestoreLatch = CountDownLatch(1)
        val allowRestoreFinishLatch = CountDownLatch(1)
        val sawCompletedWhileRestoring = AtomicBoolean(false)
        val startRejectedDuringRestoring = AtomicBoolean(false)

        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        lateinit var coordinator: InferenceBenchmarkCoordinator
        detector.onReconfigureThreadCount = { requested ->
            if (requested == 4 && detector.reconfiguredHistory.contains(1)) {
                enteredRestoreLatch.countDown()
                allowRestoreFinishLatch.await(3, TimeUnit.SECONDS)
                if (coordinator.state.value.lifecycleState == BenchmarkLifecycleState.COMPLETED) {
                    sawCompletedWhileRestoring.set(true)
                }
                if (!coordinator.startControlledBenchmark(1, 1)) {
                    startRejectedDuringRestoring.set(true)
                }
            }
            true
        }

        coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 4 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        assertTrue(coordinator.startControlledBenchmark(warmupIterations = 1, measuredIterations = 2, candidateThreads = listOf(1)))
        assertTrue("Expected restoration phase to execute", enteredRestoreLatch.await(3, TimeUnit.SECONDS))
        assertEquals(BenchmarkLifecycleState.RESTORING, coordinator.state.value.lifecycleState)
        assertTrue(coordinator.state.value.isRunning)
        allowRestoreFinishLatch.countDown()

        val deadline = System.currentTimeMillis() + 3_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        assertFalse("COMPLETED must not be published before restoration finishes", sawCompletedWhileRestoring.get())
        assertTrue("New benchmark must be rejected during RESTORING", startRejectedDuringRestoring.get())
        assertEquals(BenchmarkLifecycleState.COMPLETED, coordinator.state.value.lifecycleState)
        assertEquals(4, detector.currentThreads)
        coordinator.shutdown()
    }

    @Test
    fun benchmarkLifecycleReportsRestorationFailureExplicitly() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        detector.onReconfigureThreadCount = { requested ->
            // Fail only when restoring back to 4 threads after running 1 thread
            !(requested == 4 && detector.reconfiguredHistory.contains(1))
        }
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 4 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        assertTrue(coordinator.startControlledBenchmark(warmupIterations = 1, measuredIterations = 2, candidateThreads = listOf(1)))
        val deadline = System.currentTimeMillis() + 3_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.ERROR, state.lifecycleState)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("restoration", ignoreCase = true))
        assertFalse(state.isRunning)
        coordinator.shutdown()
    }

    @Test
    fun controlledBenchmarkPreventsSilentInterleavingWithLiveAnalyzer() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val bmp = allocateTestBitmap()
        val liveFrame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 0,
                arrivalElapsedMs = 990L,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() {}
        }

        assertTrue(analyzer.beginExclusiveDetectorBenchmark())
        val callsBefore = detector.detectCallCount.get()
        val suppressedTimings = analyzer.analyzeFrameWithGeneration(liveFrame, analyzer.currentGeneration())
        assertFalse(suppressedTimings.published)
        assertEquals("Live frame must not invoke detector during exclusive benchmark", callsBefore, detector.detectCallCount.get())
        analyzer.endExclusiveDetectorBenchmark()

        val resumedTimings = analyzer.analyzeFrameWithGeneration(liveFrame, analyzer.currentGeneration())
        assertTrue(resumedTimings.published)
        assertEquals(callsBefore + 1, detector.detectCallCount.get())
    }

    @Test
    fun liveThreadComparisonBenchmarkRuns2TAnd4TAndRestoresProductionConfig() {
        val detector = FakeBenchmarkDetector(DetectorConfig(numThreads = 4))
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            elapsedTimeProvider = { 1000L },
            wallTimeProvider = { 1000L }
        )
        val scheduler = FrameScheduler(targetFps = 5.0)
        val dispatcher = FrameAnalysisDispatcher(scheduler)
        val elapsedClock = AtomicLong(1_000L)

        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            frameDispatcher = dispatcher,
            thermalProvider = { testThermalSnapshot(elapsedClock.get()) },
            isLiveCameraReady = { true },
            elapsedTimeProvider = { elapsedClock.get() },
            sleepFn = {
                val t = elapsedClock.addAndGet(500L)
                val threads = detector.activeThreadCount()
                val interpNs = if (threads == 2) 14_000_000L else 8_000_000L
                analyzer.onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = t,
                        published = true,
                        failed = false,
                        stageTimings = InferenceStageTimings(
                            conversionNs = 1_000_000L,
                            rotationPreprocessNs = 1_500_000L,
                            tensorPrepNs = 7_000_000L,
                            pixelExtractionNs = 800_000L,
                            rgbNormalizeAndPackNs = 5_000_000L,
                            bulkBufferTransferNs = 1_000_000L,
                            outputBufferPrepNs = 200_000L,
                            interpreterNs = interpNs,
                            decodeNs = 1_000_000L,
                            nmsNs = 200_000L,
                            detectorTotalNs = 9_700_000L + interpNs,
                            decisionEngineNs = 300_000L,
                            speechSubmissionNs = 100_000L,
                            totalFrameProcessingNs = 11_100_000L + interpNs
                        )
                    )
                )
            },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        coordinator.setSchedulerMode(SchedulerBenchmarkMode.UNTHROTTLED)
        assertTrue(coordinator.startLiveThreadComparisonBenchmark(warmupSeconds = 1, measuredSeconds = 2, repeatsPerConfig = 2))

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        assertEquals(4, detector.currentThreads)
        assertEquals(5.0, scheduler.targetFps, 0.001)
        val cmp = state.liveThreadComparison
        assertNotNull(cmp)
        assertEquals(listOf(4, 2, 2, 4), cmp!!.executionOrder)
        assertEquals(4, cmp.legs.size)
        assertTrue(cmp.twoThreadDetectorMeanMs > cmp.fourThreadDetectorMeanMs)
        val report = state.lastCompletedReportText!!
        assertTrue(report.contains("Physical-camera capture FPS: Unavailable"))
        assertTrue(report.contains("analyzerDelivered="))
        assertTrue(report.contains("rollingWindow="))
        coordinator.shutdown()
    }
}
