package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import android.util.Log
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.ObstacleModelVariant
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.camera.CapturedInMemoryFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Focused developer helper comparing the production 640x640 YOLOv8n model against the
 * 512x512 Float32 candidate across controlled fixture, single captured camera frame,
 * and live CameraX pipeline runs, always restoring the 640 production model afterward.
 */
internal class ModelComparisonRunner(
    private val host: InferenceBenchmarkCoordinator.HostBridge
) {
    fun runControlledComparison(
        warmupIterations: Int,
        measuredIterations: Int,
        repeatsPerVariant: Int
    ) {
        val prodConfig = host.objectDetector.config
        val prodThreads = prodConfig.numThreads
        var fixtureBitmap: Bitmap? = null
        val startThermal = host.captureThermal()
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Controlled 640 vs 512 comparison did not complete"
        var statusMessage = "Controlled 640 vs 512 comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false
        var modelSwitched = false

        try {
            if (!host.objectDetector.initialize() && host.objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Production 640 model failed to initialize (${host.objectDetector.state.value.userStatusMessage})."
                return
            }
            if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out draining live inference before controlled 640 vs 512 comparison."
                return
            }
            exclusiveGateAcquired = true

            fixtureBitmap = host.createFixtureBitmap()
            val executionOrder = if (repeatsPerVariant >= 2) {
                listOf(
                    ObstacleModelVariant.YOLOV8N_640_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32,
                    ObstacleModelVariant.YOLOV8N_640_FP32
                )
            } else {
                listOf(
                    ObstacleModelVariant.YOLOV8N_640_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32
                )
            }

            val totalStepsPerLeg = warmupIterations + measuredIterations
            val grandTotalSteps = (executionOrder.size * totalStepsPerLeg).coerceAtLeast(1)
            var completedSteps = 0
            val legs = mutableListOf<ControlledModelLegResult>()
            var last640Detections: List<Detection>? = null
            var last512Detections: List<Detection>? = null

            for ((idx, variant) in executionOrder.withIndex()) {
                if (host.isCancelled()) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Controlled 640 vs 512 comparison cancelled; 640 production model restored."
                    progressLabel = "Cancelled"
                    return
                }

                val legNum = idx + 1
                val targetCfg = variant.toDetectorConfig(prodConfig)
                if (variant != ObstacleModelVariant.YOLOV8N_640_FP32) {
                    modelSwitched = true
                }
                host.updateProgress(
                    state = BenchmarkLifecycleState.PREPARING,
                    kind = BenchmarkKind.CONTROLLED_MODEL_COMPARISON,
                    fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                    label = "Leg $legNum/${executionOrder.size} · Loading ${variant.inputWidth}px model...",
                    message = "Validating & loading ${targetCfg.modelPath} ($prodThreads CPU threads)",
                    startThermal = startThermal
                )

                val configured = host.objectDetector.reconfigureModel(targetCfg)
                val meta = host.objectDetector.runtimeMetadata()
                if (!configured || host.objectDetector.state.value !is DetectorState.Ready) {
                    val failDetail = host.objectDetector.state.value.diagnosticDetails
                        ?: host.objectDetector.state.value.userStatusMessage
                    completedSteps += totalStepsPerLeg
                    legs += ControlledModelLegResult(
                        legIndex = legNum,
                        variant = variant,
                        assetPath = targetCfg.modelPath,
                        modelAssetSizeBytes = meta.modelAssetSizeBytes,
                        inputShape = meta.modelInputShape,
                        inputLayout = meta.modelInputLayout,
                        outputShape = meta.modelOutputShape,
                        cpuThreadCount = prodThreads,
                        warmupIterations = warmupIterations,
                        measuredIterations = measuredIterations,
                        successfulIterations = 0,
                        failedIterations = 0,
                        initializationDurationMs = meta.initializationDurationMs,
                        errorMessage = failDetail
                    )
                    continue
                }

                val loopRes = runControlledLoop(
                    legNum = legNum,
                    variant = variant,
                    bitmap = fixtureBitmap,
                    warmupIterations = warmupIterations,
                    measuredIterations = measuredIterations,
                    completedStepsStart = completedSteps,
                    grandTotalSteps = grandTotalSteps
                )
                completedSteps = loopRes.completedStepsEnd
                if (loopRes.cancelled) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Controlled 640 vs 512 comparison cancelled; 640 production model restored."
                    progressLabel = "Cancelled"
                    return
                }
                if (variant == ObstacleModelVariant.YOLOV8N_640_FP32) {
                    last640Detections = loopRes.sampleDetections
                } else if (loopRes.successfulCount > 0) {
                    last512Detections = loopRes.sampleDetections
                }

                legs += ControlledModelLegResult(
                    legIndex = legNum,
                    variant = variant,
                    assetPath = targetCfg.modelPath,
                    modelAssetSizeBytes = meta.modelAssetSizeBytes,
                    inputShape = meta.modelInputShape,
                    inputLayout = meta.modelInputLayout,
                    outputShape = meta.modelOutputShape,
                    cpuThreadCount = prodThreads,
                    warmupIterations = warmupIterations,
                    measuredIterations = measuredIterations,
                    successfulIterations = loopRes.successfulCount,
                    failedIterations = loopRes.failedCount,
                    initializationDurationMs = meta.initializationDurationMs,
                    stageLatencies = loopRes.stageLatencies,
                    scratchMemoryBytes = host.objectDetector.estimatedScratchMemoryBytes(),
                    sampleDetections = loopRes.sampleDetections,
                    errorMessage = loopRes.errorMessage
                )
            }

            val legs640 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_640_FP32 && it.successfulIterations > 0 }
            val legs512 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_512_FP32 && it.successfulIterations > 0 }
            val fails512 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_512_FP32 }.sumOf {
                it.failedIterations + if (it.successfulIterations == 0 && it.errorMessage != null) 1 else 0
            }
            val detComparison = if (last640Detections != null && last512Detections != null) {
                ModelComparisonHelper.compareNormalizedDetections(last640Detections, last512Detections)
            } else {
                null
            }
            val endThermal = host.captureThermal()

            val note = when {
                legs512.isEmpty() ->
                    "512x512 candidate missing or failed validation; 640x640 production model remains active."
                detComparison != null && !detComparison.hasNonEmptyDetections ->
                    "Controlled synthetic fixture produced 0 detections; run Same-Frame 640 vs 512 Comparison on real objects."
                else ->
                    "Controlled comparison used identical CPU runtime (4T), fixture, thresholds, and decoder."
            }

            val summary = ControlledModelComparisonSummary(
                sourceLabel = "Controlled Synthetic Fixture",
                frameWidth = fixtureBitmap.width,
                frameHeight = fixtureBitmap.height,
                repeatsPerVariant = repeatsPerVariant,
                executionOrder = executionOrder,
                legs = legs,
                ref640InterpreterMeanMs = legs640.map { it.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                ref640DetectorMeanMs = legs640.map { it.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                cand512InterpreterMeanMs = legs512.map { it.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() },
                cand512DetectorMeanMs = legs512.map { it.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() },
                cand512FailedCount = fails512,
                startThermal = startThermal,
                endThermal = endThermal,
                detectionComparison = detComparison,
                comparisonNote = note
            )

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = if (legs512.isNotEmpty()) "640 vs 512 controlled complete" else "Controlled complete (512 unavailable)"
            statusMessage = "Controlled 640 vs 512 comparison complete; production 640 model restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    controlledModelComparison = summary
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Controlled 640 vs 512 comparison failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Controlled 640 vs 512 comparison failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.CONTROLLED_MODEL_COMPARISON,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreModel = modelSwitched || host.objectDetector.activeConfig() != prodConfig || host.objectDetector.state.value !is DetectorState.Ready,
                restoreThreads = host.objectDetector.activeThreadCount() != prodThreads,
                productionThreads = prodThreads,
                restoreScheduler = false,
                originalTargetFps = host.frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                ownedBitmap = fixtureBitmap
            )
        }
    }

    fun runSameFrameComparison() {
        val prodConfig = host.objectDetector.config
        val prodThreads = prodConfig.numThreads
        var capturedBitmap: Bitmap? = null
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Same-frame 640 vs 512 comparison did not complete"
        var statusMessage = "Same-frame 640 vs 512 comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false
        var modelSwitched = false

        try {
            if (!host.isLiveCameraReady()) {
                errorMessage = "Start live Phone Camera preview before comparing 640 vs 512 on one camera frame."
                return
            }
            if (!host.objectDetector.initialize() && host.objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Production 640 model failed to initialize (${host.objectDetector.state.value.userStatusMessage})."
                return
            }

            val latch = CountDownLatch(1)
            val captureResultRef = AtomicReference<Result<CapturedInMemoryFrame>?>(null)
            host.requestSingleFrame { res ->
                captureResultRef.set(res)
                latch.countDown()
            }

            val waitStart = host.elapsedMs()
            while (latch.count > 0L) {
                if (host.isCancelled()) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Same-frame 640 vs 512 comparison cancelled."
                    progressLabel = "Cancelled"
                    return
                }
                if ((host.elapsedMs() - waitStart) >= 5_000L) {
                    errorMessage = "Timed out waiting for a live camera frame."
                    return
                }
                latch.await(100L, TimeUnit.MILLISECONDS)
            }

            val captureResult = captureResultRef.get()
            if (captureResult == null || captureResult.isFailure) {
                errorMessage = "Failed to capture live frame: ${captureResult?.exceptionOrNull()?.localizedMessage ?: "unknown"}"
                return
            }
            val capturedFrame = captureResult.getOrThrow()
            capturedBitmap = capturedFrame.bitmap

            if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out draining active live inference before same-frame 640 vs 512 comparison."
                return
            }
            exclusiveGateAcquired = true

            if (host.objectDetector.activeConfig() != prodConfig || host.objectDetector.activeThreadCount() != prodThreads) {
                if (!host.objectDetector.reconfigureModel(prodConfig)) {
                    errorMessage = "Failed to align 640 reference model before same-frame comparison."
                    return
                }
            }

            host.updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.SAME_FRAME_MODEL_COMPARISON,
                fraction = 0.35f,
                label = "Running 640 reference on captured frame...",
                message = "Executing 640x640 reference on ${capturedFrame.width}x${capturedFrame.height} frame"
            )
            val meta640 = host.objectDetector.runtimeMetadata()
            val res640 = host.yoloAnalyzer.runControlledInferenceIteration(
                bitmap = capturedBitmap,
                orientationDegrees = capturedFrame.rotationDegrees,
                strategy = TensorPackingStrategy.OPTIMIZED_BULK
            )

            host.updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.SAME_FRAME_MODEL_COMPARISON,
                fraction = 0.7f,
                label = "Loading & running 512 candidate on same frame...",
                message = "Switching to 512x512 candidate for same-frame normalized comparison"
            )
            modelSwitched = true
            val cfg512 = ObstacleModelVariant.YOLOV8N_512_FP32.toDetectorConfig(prodConfig)
            val loaded512 = host.objectDetector.reconfigureModel(cfg512)
            val meta512 = host.objectDetector.runtimeMetadata()

            val result: SameFrameModelComparisonResult
            if (!loaded512 || host.objectDetector.state.value !is DetectorState.Ready) {
                val err512 = host.objectDetector.state.value.diagnosticDetails
                    ?: host.objectDetector.state.value.userStatusMessage
                result = SameFrameModelComparisonResult(
                    frameSourceLabel = host.liveCameraSourceLabel(),
                    frameWidth = capturedFrame.width,
                    frameHeight = capturedFrame.height,
                    rotationDegrees = capturedFrame.rotationDegrees,
                    ref640Metadata = meta640,
                    cand512Metadata = null,
                    ref640Result = res640,
                    cand512Result = null,
                    cand512ErrorMessage = err512,
                    detectionComparison = null,
                    verificationNote = "512x512 candidate failed to load ($err512). Production 640 model restored."
                )
            } else {
                val res512 = host.yoloAnalyzer.runControlledInferenceIteration(
                    bitmap = capturedBitmap,
                    orientationDegrees = capturedFrame.rotationDegrees,
                    strategy = TensorPackingStrategy.OPTIMIZED_BULK
                )
                val infError = (host.objectDetector.state.value as? DetectorState.InferenceError)?.diagnosticDetails
                if (infError != null) {
                    result = SameFrameModelComparisonResult(
                        frameSourceLabel = host.liveCameraSourceLabel(),
                        frameWidth = capturedFrame.width,
                        frameHeight = capturedFrame.height,
                        rotationDegrees = capturedFrame.rotationDegrees,
                        ref640Metadata = meta640,
                        cand512Metadata = meta512,
                        ref640Result = res640,
                        cand512Result = null,
                        cand512ErrorMessage = infError,
                        detectionComparison = null,
                        verificationNote = "512x512 candidate inference failed ($infError). Failed output NOT treated as empty detections."
                    )
                } else {
                    val comp = ModelComparisonHelper.compareNormalizedDetections(
                        reference = res640.detections,
                        candidate = res512.detections
                    )
                    val note = if (!comp.hasNonEmptyDetections) {
                        "Both 640 and 512 returned 0 detections on this frame; capture a frame containing recognizable obstacles."
                    } else {
                        "Compared decoded detections in normalized [0, 1] coordinates on the identical camera frame (never saved/uploaded). Agreement with 640 != ground-truth accuracy."
                    }
                    result = SameFrameModelComparisonResult(
                        frameSourceLabel = host.liveCameraSourceLabel(),
                        frameWidth = capturedFrame.width,
                        frameHeight = capturedFrame.height,
                        rotationDegrees = capturedFrame.rotationDegrees,
                        ref640Metadata = meta640,
                        cand512Metadata = meta512,
                        ref640Result = res640,
                        cand512Result = res512,
                        detectionComparison = comp,
                        verificationNote = note
                    )
                }
            }

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = result.detectionComparison?.let {
                "Same-frame 640=${it.referenceCount} vs 512=${it.candidateCount} dets"
            } ?: "Same-frame comparison complete (512 unavailable)"
            statusMessage = "Same-frame 640 vs 512 comparison complete; frame released & 640 restored."
            stateMutator = { it.copy(sameFrameModelComparison = result) }
        } catch (t: Throwable) {
            Log.e(TAG, "Same-frame 640 vs 512 comparison failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Same-frame 640 vs 512 comparison failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.SAME_FRAME_MODEL_COMPARISON,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreModel = modelSwitched || host.objectDetector.activeConfig() != prodConfig || host.objectDetector.state.value !is DetectorState.Ready,
                restoreThreads = host.objectDetector.activeThreadCount() != prodThreads,
                productionThreads = prodThreads,
                restoreScheduler = false,
                originalTargetFps = host.frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                ownedBitmap = capturedBitmap
            )
        }
    }

    fun runLiveComparison(
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode,
        repeatsPerVariant: Int
    ) {
        val originalTargetFps = host.frameDispatcher.scheduler.targetFps
        val prodConfig = host.objectDetector.config
        val prodThreads = prodConfig.numThreads
        val startThermal = host.captureThermal()
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Live 640 vs 512 comparison did not complete"
        var statusMessage = "Live 640 vs 512 comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var schedulerModified = false
        var modelSwitched = false

        try {
            if (!host.isLiveCameraReady() || !host.yoloAnalyzer.isGenerationActive()) {
                errorMessage = "Start live Phone Camera preview and enable Object Detection before running live 640 vs 512 comparison."
                return
            }

            val executionOrder = if (repeatsPerVariant >= 2) {
                listOf(
                    ObstacleModelVariant.YOLOV8N_640_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32,
                    ObstacleModelVariant.YOLOV8N_640_FP32
                )
            } else {
                listOf(
                    ObstacleModelVariant.YOLOV8N_640_FP32,
                    ObstacleModelVariant.YOLOV8N_512_FP32
                )
            }

            schedulerModified = true
            host.frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            val legs = mutableListOf<LiveModelLegSummary>()
            val totalLegs = executionOrder.size.coerceAtLeast(1)

            for ((idx, variant) in executionOrder.withIndex()) {
                if (host.isCancelled()) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Live 640 vs 512 comparison cancelled; 640 restored."
                    progressLabel = "Cancelled"
                    return
                }

                val legNum = idx + 1
                val targetCfg = variant.toDetectorConfig(prodConfig)
                if (variant != ObstacleModelVariant.YOLOV8N_640_FP32) {
                    modelSwitched = true
                }

                // Safe model transition: stop admitting frames, drain in-flight pass, switch & validate, then resume
                if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                    errorMessage = "Timed out draining live inference before switching to ${variant.id}."
                    return
                }
                val switchedOk: Boolean
                val switchErr: String?
                val legMeta: DetectorRuntimeMetadata
                try {
                    host.yoloAnalyzer.invalidateGeneration(
                        reEnable = true,
                        reason = "Switching live benchmark model to ${variant.id}"
                    )
                    switchedOk = host.objectDetector.reconfigureModel(targetCfg) &&
                        host.objectDetector.state.value is DetectorState.Ready
                    legMeta = host.objectDetector.runtimeMetadata()
                    switchErr = if (!switchedOk) {
                        host.objectDetector.state.value.diagnosticDetails
                            ?: host.objectDetector.state.value.userStatusMessage
                    } else {
                        null
                    }
                } finally {
                    host.yoloAnalyzer.endExclusiveDetectorBenchmark()
                }

                if (!switchedOk) {
                    legs += LiveModelLegSummary(
                        legIndex = legNum,
                        variant = variant,
                        modelAssetSizeBytes = legMeta.modelAssetSizeBytes,
                        inputLayout = legMeta.modelInputLayout,
                        outputShape = legMeta.modelOutputShape,
                        initializationDurationMs = legMeta.initializationDurationMs,
                        errorMessage = switchErr,
                        summary = emptyLiveSummary(schedulerMode, host.liveCameraSourceLabel())
                    )
                    continue
                }

                val legResult = host.executeLiveWindow(
                    kind = BenchmarkKind.LIVE_MODEL_COMPARISON,
                    warmupSeconds = warmupSeconds,
                    measuredSeconds = measuredSeconds,
                    schedulerMode = schedulerMode,
                    startThermal = startThermal,
                    progressOffset = idx.toFloat() / totalLegs.toFloat(),
                    progressScale = 1f / totalLegs.toFloat(),
                    labelPrefix = "Leg $legNum/$totalLegs (${variant.inputWidth}px)"
                )
                if (legResult.cancelled) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Live 640 vs 512 comparison cancelled; 640 restored."
                    progressLabel = "Cancelled"
                    return
                }
                legs += LiveModelLegSummary(
                    legIndex = legNum,
                    variant = variant,
                    modelAssetSizeBytes = legMeta.modelAssetSizeBytes,
                    inputLayout = legMeta.modelInputLayout,
                    outputShape = legMeta.modelOutputShape,
                    initializationDurationMs = legMeta.initializationDurationMs,
                    summary = legResult.liveSummary
                )
            }

            val legs640 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_640_FP32 && it.summary.completedFrames > 0L }
            val legs512 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_512_FP32 && it.summary.completedFrames > 0L }
            val fails512 = legs.filter { it.variant == ObstacleModelVariant.YOLOV8N_512_FP32 }.sumOf {
                it.summary.failedFrames + if (it.summary.completedFrames == 0L && it.errorMessage != null) 1L else 0L
            }

            val comparison = LiveModelComparisonSummary(
                repeatsPerVariant = repeatsPerVariant,
                executionOrder = executionOrder,
                schedulerTargetFpsConfigured = schedulerMode.targetFps,
                legs = legs,
                ref640DetectorMeanMs = legs640.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                ref640InterpreterMeanMs = legs640.map { it.summary.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                ref640CompletedFps = legs640.map { it.summary.completedFps }.average().takeIf { !it.isNaN() } ?: 0.0,
                cand512DetectorMeanMs = legs512.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() },
                cand512InterpreterMeanMs = legs512.map { it.summary.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() },
                cand512CompletedFps = legs512.map { it.summary.completedFps }.average().takeIf { !it.isNaN() },
                cand512FailedFrames = fails512,
                comparisonNote = if (legs512.isEmpty()) {
                    "512x512 candidate missing or failed during live comparison; 640 reference preserved."
                } else {
                    "Retains M1.3B CameraX semantics (analyzerDelivered != physical camera FPS; arrivalToPublication != sensor-to-audio)."
                }
            )

            val endThermal = host.captureThermal()
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Live 640 vs 512 complete (${legs.size} legs)"
            statusMessage = "Live 640 vs 512 comparison complete; 640 production model & ${originalTargetFps} FPS restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    liveModelComparison = comparison
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Live 640 vs 512 comparison failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Live 640 vs 512 comparison failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.LIVE_MODEL_COMPARISON,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreModel = modelSwitched || host.objectDetector.activeConfig() != prodConfig || host.objectDetector.state.value !is DetectorState.Ready,
                restoreThreads = host.objectDetector.activeThreadCount() != prodThreads,
                productionThreads = prodThreads,
                restoreScheduler = schedulerModified,
                originalTargetFps = originalTargetFps,
                releaseExclusiveGate = false,
                ownedBitmap = null
            )
        }
    }

    private data class LoopOutcome(
        val stageLatencies: StageLatencyReport,
        val sampleDetections: List<Detection>,
        val successfulCount: Int,
        val failedCount: Int,
        val completedStepsEnd: Int,
        val cancelled: Boolean = false,
        val errorMessage: String? = null
    )

    private fun runControlledLoop(
        legNum: Int,
        variant: ObstacleModelVariant,
        bitmap: Bitmap,
        warmupIterations: Int,
        measuredIterations: Int,
        completedStepsStart: Int,
        grandTotalSteps: Int
    ): LoopOutcome {
        var steps = completedStepsStart
        var sampleDetections: List<Detection> = emptyList()

        for (w in 1..warmupIterations) {
            if (host.isCancelled()) {
                return LoopOutcome(StageLatencyReport(), sampleDetections, 0, 0, steps, cancelled = true)
            }
            val res = host.yoloAnalyzer.runControlledInferenceIteration(bitmap, 0, TensorPackingStrategy.OPTIMIZED_BULK)
            if (w == 1) sampleDetections = res.detections
            steps++
            host.updateProgress(
                state = BenchmarkLifecycleState.WARMING_UP,
                kind = BenchmarkKind.CONTROLLED_MODEL_COMPARISON,
                fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                label = "Leg $legNum (${variant.inputWidth}px) · warm-up $w/$warmupIterations",
                message = "Warming up ${variant.inputWidth}px model (excluded from stats)"
            )
        }

        val acc = StageBenchmarkAccumulator()
        var okCount = 0
        var failCount = 0
        var failMsg: String? = null
        for (m in 1..measuredIterations) {
            if (host.isCancelled()) {
                return LoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, failCount, steps, cancelled = true)
            }
            val timed = host.yoloAnalyzer.runControlledInferenceIteration(bitmap, 0, TensorPackingStrategy.OPTIMIZED_BULK)
            if (host.objectDetector.state.value is DetectorState.InferenceError) {
                failCount++
                failMsg = host.objectDetector.state.value.diagnosticDetails ?: "Inference error on ${variant.id}"
                steps++
                continue
            }
            okCount++
            if (okCount == 1) sampleDetections = timed.detections
            acc.recordStages(
                InferenceStageTimings(
                    rotationPreprocessNs = timed.rotationPreprocessNs,
                    tensorPrepNs = timed.tensorPrepNs,
                    pixelExtractionNs = timed.pixelExtractionNs,
                    rgbNormalizeAndPackNs = timed.rgbNormalizeAndPackNs,
                    bulkBufferTransferNs = timed.bulkBufferTransferNs,
                    outputBufferPrepNs = timed.outputBufferPrepNs,
                    interpreterNs = timed.interpreterNs,
                    decodeNs = timed.decodeNs,
                    nmsNs = timed.nmsNs,
                    detectorTotalNs = timed.detectorTotalNs
                )
            )
            steps++
            if (m == 1 || m % 5 == 0 || m == measuredIterations) {
                host.updateProgress(
                    state = BenchmarkLifecycleState.MEASURING,
                    kind = BenchmarkKind.CONTROLLED_MODEL_COMPARISON,
                    fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                    label = "Leg $legNum (${variant.inputWidth}px) · measured $m/$measuredIterations",
                    message = "Measuring steady-state ${variant.inputWidth}px CPU inference"
                )
            }
        }
        return LoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, failCount, steps, errorMessage = failMsg)
    }

    private fun emptyLiveSummary(
        schedulerMode: SchedulerBenchmarkMode,
        sourceLabel: String
    ): LiveWindowBenchmarkSummary = LiveWindowBenchmarkSummary(
        durationSeconds = 0.0,
        warmupSeconds = 0.0,
        cameraSourceLabel = sourceLabel,
        resolutionLabel = "Unavailable",
        schedulerTargetFpsConfigured = schedulerMode.targetFps,
        bottleneckClassification = "MODEL_UNAVAILABLE_OR_FAILED",
        receivedFrames = 0L,
        admittedFrames = 0L,
        completedFrames = 0L,
        droppedFrames = 0L,
        failedFrames = 0L,
        receivedFps = 0.0,
        admittedFps = 0.0,
        completedFps = 0.0,
        warmupExcludedSamples = 0,
        stageLatencies = StageLatencyReport(),
        freshnessLatencies = FreshnessLatencyReport(),
        sensorFrameAgeSummary = LatencyDistributionSnapshot()
    )

    companion object {
        private const val TAG = "ModelComparisonRunner"
    }
}
