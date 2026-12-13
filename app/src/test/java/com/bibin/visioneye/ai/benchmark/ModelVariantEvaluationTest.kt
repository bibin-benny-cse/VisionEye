package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.ai.ImagePreprocessor
import com.bibin.visioneye.ai.LetterboxTransform
import com.bibin.visioneye.ai.ModelValidator
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.ObstacleModelVariant
import com.bibin.visioneye.ai.OutputCoordinateConvention
import com.bibin.visioneye.ai.TensorLayout
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.ai.TensorPreparationScratchBuffers
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.ai.YoloOutputDecoder
import com.bibin.visioneye.ai.YoloV8Detector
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tensorflow.lite.DataType
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ModelVariantEvaluationTest {

    private fun allocateTestBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Bitmap::class.java) as Bitmap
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

    private class FakeVariantObjectDetector(
        override val config: DetectorConfig = ObstacleModelVariant.YOLOV8N_640_FP32.toDetectorConfig(),
        var fail512Init: Boolean = false,
        var failRestoreTo640: Boolean = false,
        var sleepPerDetectMs: Long = 0L
    ) : ObjectDetector {
        private val _state = MutableStateFlow<DetectorState>(DetectorState.Ready)
        override val state: StateFlow<DetectorState> = _state.asStateFlow()
        override val labels: List<String> = YoloV8Detector.DEFAULT_COCO_LABELS

        @Volatile
        private var currentCfg: DetectorConfig = config
        @Volatile
        var currentThreads: Int = config.numThreads
        val reconfiguredConfigs = mutableListOf<DetectorConfig>()
        val detectCount = AtomicInteger(0)

        var detectionsForVariant: (ObstacleModelVariant) -> List<Detection> = { variant ->
            if (variant == ObstacleModelVariant.YOLOV8N_640_FP32) {
                listOf(
                    Detection(56, "chair", 0.87f, BoundingBox(0.35f, 0.30f, 0.65f, 0.70f), HorizontalPosition.CENTER, 1L)
                )
            } else {
                listOf(
                    Detection(56, "chair", 0.85f, BoundingBox(0.36f, 0.31f, 0.64f, 0.69f), HorizontalPosition.CENTER, 1L)
                )
            }
        }

        override fun activeConfig(): DetectorConfig = currentCfg
        override fun activeThreadCount(): Int = currentThreads

        override fun initialize(): Boolean {
            _state.value = DetectorState.Ready
            return true
        }

        override fun reconfigureThreadCount(numThreads: Int): Boolean {
            currentThreads = numThreads
            currentCfg = currentCfg.copy(numThreads = numThreads)
            _state.value = DetectorState.Ready
            return true
        }

        override fun reconfigureModel(newConfig: DetectorConfig): Boolean {
            reconfiguredConfigs.add(newConfig)
            if (newConfig.modelVariant == ObstacleModelVariant.YOLOV8N_512_FP32 && fail512Init) {
                _state.value = DetectorState.ModelMissing(newConfig.modelPath, "Candidate not exported yet")
                return false
            }
            if (newConfig.modelVariant == ObstacleModelVariant.YOLOV8N_640_FP32 &&
                failRestoreTo640 &&
                reconfiguredConfigs.any { it.modelVariant == ObstacleModelVariant.YOLOV8N_512_FP32 }
            ) {
                _state.value = DetectorState.ModelLoadError("Simulated 640 restoration failure")
                return false
            }
            currentCfg = newConfig
            currentThreads = newConfig.numThreads
            _state.value = DetectorState.Ready
            return true
        }

        override fun estimatedScratchMemoryBytes(): Long =
            currentCfg.inputByteCount.toLong() * 2L +
                (currentCfg.expectedOutputFeatures * (currentCfg.expectedOutputPredictions ?: 8400) * 4L)

        override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
            detectWithTimings(bitmap, orientationDegrees).detections

        override fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int): DetectorTimedResult {
            detectCount.incrementAndGet()
            if (sleepPerDetectMs > 0L) Thread.sleep(sleepPerDetectMs)
            val is512 = currentCfg.modelVariant == ObstacleModelVariant.YOLOV8N_512_FP32
            val interpNs = if (is512) 155_000_000L else 272_000_000L
            val tensorNs = if (is512) 1_900_000L else 2_850_000L
            return DetectorTimedResult(
                detections = detectionsForVariant(currentCfg.modelVariant),
                rotationPreprocessNs = 1_000_000L,
                tensorPrepNs = tensorNs,
                interpreterNs = interpNs,
                decodeNs = if (is512) 1_100_000L else 1_600_000L,
                nmsNs = 200_000L,
                detectorTotalNs = 1_000_000L + tensorNs + interpNs + 1_300_000L
            )
        }

        override fun runtimeMetadata(): DetectorRuntimeMetadata {
            val preds = currentCfg.expectedOutputPredictions ?: 8400
            val inShape = if (currentCfg.inputLayout == TensorLayout.NHWC) {
                listOf(1, currentCfg.inputHeight, currentCfg.inputWidth, 3)
            } else {
                listOf(1, 3, currentCfg.inputHeight, currentCfg.inputWidth)
            }
            return DetectorRuntimeMetadata(
                modelPath = currentCfg.modelPath,
                modelAssetSizeBytes = if (currentCfg.modelVariant == ObstacleModelVariant.YOLOV8N_512_FP32) 12_600_000L else 12_841_243L,
                modelInputLayout = currentCfg.inputLayout.name,
                modelInputShape = inShape,
                modelOutputShape = listOf(1, 84, preds),
                inputDataType = "FLOAT32",
                outputDataType = "FLOAT32",
                confidenceThreshold = currentCfg.confidenceThreshold,
                iouThreshold = currentCfg.iouThreshold,
                maxDetections = currentCfg.maxDetections,
                activeThreadCount = currentThreads,
                availableProcessors = 8,
                initializationDurationMs = 14.0,
                runtimeExecutionNote = "Fake CPU (${currentCfg.modelVariant.id})",
                modelVariantId = currentCfg.modelVariant.id,
                coordinateConvention = currentCfg.coordinateConvention.name
            )
        }

        override fun close() {
            _state.value = DetectorState.Closed
        }
    }

    @Test
    fun modelVariantConfigurationsAndBufferSizingAcross640And512() {
        val cfg640 = ObstacleModelVariant.YOLOV8N_640_FP32.toDetectorConfig()
        val cfg512 = ObstacleModelVariant.YOLOV8N_512_FP32.toDetectorConfig()

        assertEquals("models/yolov8n.tflite", cfg640.modelPath)
        assertEquals(640, cfg640.inputWidth)
        assertEquals(8400, cfg640.expectedOutputPredictions)
        assertEquals(setOf(TensorLayout.NCHW), cfg640.acceptedInputLayouts)

        assertEquals("models/yolov8n_512_fp32.tflite", cfg512.modelPath)
        assertEquals(512, cfg512.inputWidth)
        assertEquals(512, cfg512.inputHeight)
        assertEquals(5376, cfg512.expectedOutputPredictions)
        assertEquals(setOf(TensorLayout.NCHW, TensorLayout.NHWC), cfg512.acceptedInputLayouts)
        assertEquals(1 * 3 * 512 * 512 * 4, cfg512.inputByteCount)

        // Reusable scratch buffers transitioning 640 -> 512 -> 640 must keep exact bounds and zero stale bytes
        val scratch = TensorPreparationScratchBuffers()
        val px640 = IntArray(10 * 10) { 0xFFFFFFFF.toInt() } // representative larger frame
        val bufLarge = ImagePreprocessor.packPixelsToFloatBuffer(px640, 10, 10, TensorLayout.NCHW, scratchBuffers = scratch)
        assertEquals(10 * 10 * 3 * 4, bufLarge.limit())

        val px512 = IntArray(8 * 8) { 0xFF000000.toInt() } // smaller frame after larger frame
        val bufSmall = ImagePreprocessor.packPixelsToFloatBuffer(px512, 8, 8, TensorLayout.NHWC, scratchBuffers = scratch)
        assertEquals(0, bufSmall.position())
        assertEquals(8 * 8 * 3 * 4, bufSmall.limit())
        assertEquals(ByteOrder.nativeOrder(), bufSmall.order())
        val floats = FloatArray(8 * 8 * 3)
        bufSmall.duplicate().order(bufSmall.order()).asFloatBuffer().get(floats)
        for (v in floats) {
            assertEquals(0f, v, 0f)
        }
    }

    @Test
    fun modelValidatorSupports512NchwNhwcAndTransposedOutputsAndRejectsMismatches() {
        val cfg512 = ObstacleModelVariant.YOLOV8N_512_FP32.toDetectorConfig()

        // Valid NCHW [1, 3, 512, 512] -> [1, 84, 5376]
        val nchw512 = ModelValidator.validateTensorSchema(
            inputShapes = listOf(intArrayOf(1, 3, 512, 512)),
            inputTypes = listOf(DataType.FLOAT32),
            outputShapes = listOf(intArrayOf(1, 84, 5376)),
            outputTypes = listOf(DataType.FLOAT32),
            config = cfg512
        )
        assertTrue(nchw512.isValid)
        assertEquals(TensorLayout.NCHW, nchw512.resolvedInputLayout)
        assertEquals(true, nchw512.isOutputChannelsFirst)
        assertEquals(5376, nchw512.outputNumPredictions)

        // Valid NHWC [1, 512, 512, 3] -> transposed [1, 5376, 84]
        val nhwcTransposed = ModelValidator.validateTensorSchema(
            inputShapes = listOf(intArrayOf(1, 512, 512, 3)),
            inputTypes = listOf(DataType.FLOAT32),
            outputShapes = listOf(intArrayOf(1, 5376, 84)),
            outputTypes = listOf(DataType.FLOAT32),
            config = cfg512
        )
        assertTrue(nhwcTransposed.isValid)
        assertEquals(TensorLayout.NHWC, nhwcTransposed.resolvedInputLayout)
        assertEquals(false, nhwcTransposed.isOutputChannelsFirst)
        assertEquals(5376, nhwcTransposed.outputNumPredictions)

        // Wrong anchor count (8400 when 512 config expects 5376) rejected
        val wrongAnchors = ModelValidator.validateTensorSchema(
            inputShapes = listOf(intArrayOf(1, 3, 512, 512)),
            inputTypes = listOf(DataType.FLOAT32),
            outputShapes = listOf(intArrayOf(1, 84, 8400)),
            outputTypes = listOf(DataType.FLOAT32),
            config = cfg512
        )
        assertFalse(wrongAnchors.isValid)
        assertEquals(DetectorStatusCode.MODEL_SCHEMA_MISMATCH, wrongAnchors.statusCode)
    }

    @Test
    fun yoloOutputDecoderHandles5376TransposedNormalizedAndPixelCoordsWithCocoOrdering() {
        val cfg512 = ObstacleModelVariant.YOLOV8N_512_FP32.toDetectorConfig()
        val transform = LetterboxTransform(
            scale = 1f,
            padX = 0f,
            padY = 0f,
            originalWidth = 512,
            originalHeight = 512,
            targetWidth = 512,
            targetHeight = 512
        )

        // 1. Transposed [5376, 84] with normalized [0, 1] coords (class 64 = mouse)
        val transposedOut = Array(5376) { FloatArray(84) }
        transposedOut[42][0] = 0.50f
        transposedOut[42][1] = 0.50f
        transposedOut[42][2] = 0.25f
        transposedOut[42][3] = 0.25f
        transposedOut[42][4 + 64] = 0.87f

        val cands1 = YoloOutputDecoder.decodeYoloOutput(
            output = transposedOut,
            isChannelsFirst = false,
            outputDim1 = 5376,
            outputDim2 = 84,
            transform = transform,
            config = cfg512
        )
        val dets1 = YoloOutputDecoder.applyNms(cands1, YoloV8Detector.DEFAULT_COCO_LABELS, cfg512, timestampMs = 1L)
        assertEquals(1, dets1.size)
        assertEquals(64, dets1[0].classId)
        assertEquals("mouse", dets1[0].label)
        assertEquals(0.87f, dets1[0].confidence, 0.001f)
        assertEquals(0.50f, dets1[0].boundingBox.centerX, 0.001f)

        // 2. Channels-first [84, 5376] with pixel coordinates (cx=256, cy=256, w=128, h=128)
        val channelsFirstOut = Array(84) { FloatArray(5376) }
        channelsFirstOut[0][100] = 256f
        channelsFirstOut[1][100] = 256f
        channelsFirstOut[2][100] = 128f
        channelsFirstOut[3][100] = 128f
        channelsFirstOut[4 + 0][100] = 0.91f // class 0 = person

        val cands2 = YoloOutputDecoder.decodeYoloOutput(
            output = channelsFirstOut,
            isChannelsFirst = true,
            outputDim1 = 84,
            outputDim2 = 5376,
            transform = transform,
            config = cfg512.copy(coordinateConvention = OutputCoordinateConvention.AUTO)
        )
        val dets2 = YoloOutputDecoder.applyNms(cands2, YoloV8Detector.DEFAULT_COCO_LABELS, cfg512, timestampMs = 1L)
        assertEquals(1, dets2.size)
        assertEquals(0, dets2[0].classId)
        assertEquals("person", dets2[0].label)
        assertEquals(0.375f, dets2[0].boundingBox.left, 0.001f)
        assertEquals(0.625f, dets2[0].boundingBox.right, 0.001f)
    }

    @Test
    fun controlledAndLiveModelComparisonSwitchCleanlyAndRestore640() {
        val detector = FakeVariantObjectDetector()
        val analyzer = YoloFrameAnalyzer(detector)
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
            bitmapFactory = { allocateTestBitmap() },
            sleepFn = {
                val t = elapsedClock.addAndGet(500L)
                val is512 = detector.activeConfig().modelVariant == ObstacleModelVariant.YOLOV8N_512_FP32
                analyzer.onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = t,
                        published = true,
                        failed = false,
                        stageTimings = InferenceStageTimings(
                            tensorPrepNs = if (is512) 1_900_000L else 2_850_000L,
                            interpreterNs = if (is512) 155_000_000L else 272_000_000L,
                            detectorTotalNs = if (is512) 159_000_000L else 278_000_000L,
                            totalFrameProcessingNs = if (is512) 161_000_000L else 281_000_000L
                        )
                    )
                )
            },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )

        // 1. Controlled 640 vs 512
        assertTrue(coordinator.startControlledModelComparison(warmupIterations = 2, measuredIterations = 5, repeatsPerVariant = 1))
        val d1 = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < d1) Thread.sleep(10)

        assertEquals(BenchmarkLifecycleState.COMPLETED, coordinator.state.value.lifecycleState)
        assertEquals(ObstacleModelVariant.YOLOV8N_640_FP32, detector.activeConfig().modelVariant)
        val ctrl = coordinator.state.value.controlledModelComparison!!
        assertEquals(2, ctrl.legs.size)
        assertTrue(ctrl.cand512InterpreterMeanMs!! < ctrl.ref640InterpreterMeanMs)

        // 2. Live 640 vs 512 (2x alternating)
        assertTrue(coordinator.startLiveModelComparison(warmupSeconds = 1, measuredSeconds = 2, repeatsPerVariant = 2))
        val d2 = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < d2) Thread.sleep(10)

        assertEquals(BenchmarkLifecycleState.COMPLETED, coordinator.state.value.lifecycleState)
        assertEquals(ObstacleModelVariant.YOLOV8N_640_FP32, detector.activeConfig().modelVariant)
        assertEquals(5.0, scheduler.targetFps, 0.001)
        val live = coordinator.state.value.liveModelComparison!!
        assertEquals(4, live.legs.size)
        assertTrue(coordinator.state.value.lastCompletedReportText!!.contains("[Live Phone-Camera 640 vs 512 Comparison]"))
        coordinator.shutdown()
    }

    @Test
    fun missingCandidateCancellationAndRestorationFailureHandledExplicitly() {
        // 1. Missing 512 model restores 640 cleanly without crashing
        val missing512Detector = FakeVariantObjectDetector(fail512Init = true)
        val coordMissing = InferenceBenchmarkCoordinator(
            objectDetector = missing512Detector,
            yoloAnalyzer = YoloFrameAnalyzer(missing512Detector),
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )
        assertTrue(coordMissing.startControlledModelComparison(warmupIterations = 1, measuredIterations = 2, repeatsPerVariant = 1))
        val d1 = System.currentTimeMillis() + 5_000L
        while (coordMissing.state.value.isRunning && System.currentTimeMillis() < d1) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.COMPLETED, coordMissing.state.value.lifecycleState)
        assertEquals(ObstacleModelVariant.YOLOV8N_640_FP32, missing512Detector.activeConfig().modelVariant)
        assertEquals(DetectorState.Ready, missing512Detector.state.value)
        assertNotNull(coordMissing.state.value.controlledModelComparison!!.legs[1].errorMessage)
        coordMissing.shutdown()

        // 2. Restoration failure publishes ERROR
        val brokenRestoreDetector = FakeVariantObjectDetector(failRestoreTo640 = true)
        val coordBroken = InferenceBenchmarkCoordinator(
            objectDetector = brokenRestoreDetector,
            yoloAnalyzer = YoloFrameAnalyzer(brokenRestoreDetector),
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )
        assertTrue(coordBroken.startControlledModelComparison(warmupIterations = 1, measuredIterations = 2, repeatsPerVariant = 1))
        val d2 = System.currentTimeMillis() + 5_000L
        while (coordBroken.state.value.isRunning && System.currentTimeMillis() < d2) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.ERROR, coordBroken.state.value.lifecycleState)
        assertTrue(coordBroken.state.value.errorMessage!!.contains("restoration", ignoreCase = true))
        coordBroken.shutdown()

        // 3. Cancellation restores 640 model cleanly
        val slowDetector = FakeVariantObjectDetector(sleepPerDetectMs = 20L)
        val coordCancel = InferenceBenchmarkCoordinator(
            objectDetector = slowDetector,
            yoloAnalyzer = YoloFrameAnalyzer(slowDetector),
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor()
        )
        assertTrue(coordCancel.startControlledModelComparison(warmupIterations = 5, measuredIterations = 20, repeatsPerVariant = 1))
        Thread.sleep(45)
        coordCancel.cancelBenchmark("Cancelled model test")
        val d3 = System.currentTimeMillis() + 5_000L
        while (coordCancel.state.value.isRunning && System.currentTimeMillis() < d3) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.CANCELLED, coordCancel.state.value.lifecycleState)
        assertEquals(ObstacleModelVariant.YOLOV8N_640_FP32, slowDetector.activeConfig().modelVariant)
        coordCancel.shutdown()
    }

    @Test
    fun sameFrameModelComparisonAndStaleGenerationRejectionWorkCorrectly() {
        val detector = FakeVariantObjectDetector()
        val analyzer = YoloFrameAnalyzer(detector)
        val capturedBmp = allocateTestBitmap()

        // Verify stale generation rejection before same-frame comparison
        val oldGen = analyzer.currentGeneration()
        val newGen = analyzer.invalidateGeneration(reEnable = true, reason = "Model switch")
        assertTrue(newGen > oldGen)
        val staleFrame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = oldGen,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 0,
                arrivalElapsedMs = 100L,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = capturedBmp
            override fun release() {}
        }
        val staleTimings = analyzer.analyzeFrameWithGeneration(staleFrame, oldGen)
        assertFalse(staleTimings.published)

        // Same-frame 640 vs 512 comparison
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
                            bitmap = capturedBmp,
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
        assertTrue(coordinator.startSameFrameModelComparison())
        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) Thread.sleep(10)

        assertEquals(BenchmarkLifecycleState.COMPLETED, coordinator.state.value.lifecycleState)
        assertEquals(ObstacleModelVariant.YOLOV8N_640_FP32, detector.activeConfig().modelVariant)
        val sf = coordinator.state.value.sameFrameModelComparison!!
        assertEquals(1, sf.detectionComparison!!.matchedPairs.size)
        assertTrue(sf.detectionComparison!!.meanMatchedIoU > 0.85)
        assertTrue(sf.detectionComparison!!.missingHighConfidenceCentralObstacles.isEmpty())

        // Verify class-aware comparison flags missing central obstacle and zero-detection runs
        val emptyComp = ModelComparisonHelper.compareNormalizedDetections(emptyList(), emptyList())
        assertFalse(emptyComp.hasNonEmptyDetections)
        assertTrue(emptyComp.agreementNote.contains("ZERO_DETECTIONS"))

        val centralPerson = Detection(0, "person", 0.88f, BoundingBox(0.40f, 0.20f, 0.60f, 0.80f), HorizontalPosition.CENTER, 1L)
        val missed = ModelComparisonHelper.compareNormalizedDetections(listOf(centralPerson), emptyList())
        assertEquals(1, missed.unmatchedReference.size)
        assertEquals(1, missed.missingHighConfidenceCentralObstacles.size)
        coordinator.shutdown()
    }
}
