package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import android.os.PowerManager
import android.util.Log
import com.bibin.visioneye.ai.BackendExecutionStatus
import com.bibin.visioneye.ai.BackendInitializationState
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.ExperimentalGpuDetectorSession
import com.bibin.visioneye.ai.GpuFailureCategory
import com.bibin.visioneye.ai.ImagePreprocessor
import com.bibin.visioneye.ai.InferenceBackend
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.camera.CapturedInMemoryFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Focused helper executing experimental GPU compatibility checks, controlled CPU vs GPU
 * benchmarks, same-frame correctness verification, live CameraX backend comparisons, and
 * sustained GPU thermal runs on behalf of [InferenceBenchmarkCoordinator].
 */
internal class GpuBackendBenchmarkRunner(
    private val host: InferenceBenchmarkCoordinator.HostBridge
) {
    fun runCompatibilityCheck() {
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "GPU compatibility check failed"
        var statusMessage = "GPU compatibility check failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }

        try {
            val session = host.obtainGpuSession()
            if (session == null) {
                val unavailableStatus = BackendExecutionStatus(
                    requestedBackend = InferenceBackend.GPU,
                    activeBackend = InferenceBackend.CPU,
                    initState = BackendInitializationState.UNSUPPORTED,
                    cpuThreadCount = host.objectDetector.activeThreadCount(),
                    delegateActivationResult = "GPU session factory unavailable in this configuration",
                    failureCategory = GpuFailureCategory.DEVICE_UNSUPPORTED,
                    failureReason = "GPU session factory unavailable"
                )
                errorMessage = unavailableStatus.failureReason
                stateMutator = { it.copy(backendStatus = unavailableStatus) }
                return
            }

            host.updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.GPU_COMPATIBILITY_CHECK,
                fraction = 0.5f,
                label = "Checking TFLite CompatibilityList...",
                message = "Querying GPU delegate compatibility on dedicated GPU owner thread"
            )
            val compat = session.checkCompatibility()
            val updatedStatus = BackendExecutionStatus(
                requestedBackend = InferenceBackend.CPU,
                activeBackend = InferenceBackend.CPU,
                initState = if (compat.isSupported) BackendInitializationState.UNINITIALIZED else BackendInitializationState.UNSUPPORTED,
                cpuThreadCount = host.objectDetector.activeThreadCount(),
                compatibilityResult = compat,
                precisionConfig = compat.precisionConfig.formatSummary(),
                delegateActivationResult = if (compat.isSupported) {
                    "Compatible per CompatibilityList (GPU delegate not activated yet)"
                } else {
                    "Unsupported per CompatibilityList"
                },
                failureCategory = if (compat.isSupported) GpuFailureCategory.NONE else GpuFailureCategory.DEVICE_UNSUPPORTED,
                failureReason = if (compat.isSupported) null else (compat.errorMessage ?: compat.details),
                ownerThreadName = compat.checkedOnThread
            )

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = if (compat.isSupported) "GPU delegate supported" else "GPU delegate unsupported"
            statusMessage = if (compat.isSupported) {
                "CompatibilityList passed on ${compat.checkedOnThread}; CPU remains active."
            } else {
                "CompatibilityList reported unsupported: ${compat.errorMessage ?: compat.details}"
            }
            stateMutator = { it.copy(backendStatus = updatedStatus) }
        } catch (t: Throwable) {
            Log.e(TAG, "GPU compatibility check failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "GPU compatibility check failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.GPU_COMPATIBILITY_CHECK,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreThreads = false,
                productionThreads = host.objectDetector.config.numThreads,
                restoreScheduler = false,
                originalTargetFps = host.frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = false,
                closeGpuSession = false,
                ownedBitmap = null
            )
        }
    }

    fun runControlledComparison(
        warmupIterations: Int,
        measuredIterations: Int,
        repeatsPerBackend: Int
    ) {
        val productionThreads = host.objectDetector.config.numThreads
        var fixtureBitmap: Bitmap? = null
        val startThermal = host.captureThermal()
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Controlled CPU vs GPU comparison did not complete"
        var statusMessage = "Controlled CPU vs GPU comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false
        var gpuSession: ExperimentalGpuDetectorSession? = null

        try {
            if (!host.objectDetector.initialize() && host.objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Production CPU detector failed to initialize (${host.objectDetector.state.value.userStatusMessage})."
                return
            }
            if (host.objectDetector.activeThreadCount() != productionThreads &&
                !host.objectDetector.reconfigureThreadCount(productionThreads)
            ) {
                errorMessage = "Failed to align CPU detector to $productionThreads threads."
                return
            }
            if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out waiting for live inference to drain before controlled CPU vs GPU run."
                return
            }
            exclusiveGateAcquired = true

            gpuSession = host.obtainGpuSession()
            if (gpuSession == null) {
                errorMessage = "Experimental GPU session factory unavailable."
                return
            }

            fixtureBitmap = host.createFixtureBitmap()
            val executionOrder = if (repeatsPerBackend >= 2) {
                listOf(InferenceBackend.CPU, InferenceBackend.GPU, InferenceBackend.GPU, InferenceBackend.CPU)
            } else {
                listOf(InferenceBackend.CPU, InferenceBackend.GPU)
            }

            val totalStepsPerLeg = warmupIterations + measuredIterations
            val grandTotalSteps = (executionOrder.size * totalStepsPerLeg).coerceAtLeast(1)
            var completedSteps = 0
            val legs = mutableListOf<ControlledBackendLegResult>()
            var lastCpuDetections: List<Detection>? = null
            var lastGpuDetections: List<Detection>? = null
            var latestBackendStatus = BackendExecutionStatus(
                requestedBackend = InferenceBackend.GPU,
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.UNINITIALIZED,
                cpuThreadCount = productionThreads
            )

            for ((idx, backend) in executionOrder.withIndex()) {
                if (host.isCancelled()) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Controlled CPU vs GPU comparison cancelled; CPU restored."
                    progressLabel = "Cancelled"
                    return
                }

                val legNum = idx + 1
                if (backend == InferenceBackend.CPU) {
                    val cpuMeta = host.objectDetector.runtimeMetadata()
                    val loopRes = runControlledCpuLeg(
                        legNum = legNum,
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
                        statusMessage = "Controlled CPU vs GPU comparison cancelled; CPU restored."
                        progressLabel = "Cancelled"
                        return
                    }
                    if (loopRes.sampleDetections.isNotEmpty() || lastCpuDetections == null) {
                        lastCpuDetections = loopRes.sampleDetections
                    }
                    legs += ControlledBackendLegResult(
                        legIndex = legNum,
                        backend = InferenceBackend.CPU,
                        cpuThreadCount = productionThreads,
                        warmupIterations = warmupIterations,
                        measuredIterations = measuredIterations,
                        successfulIterations = loopRes.successfulCount,
                        failedIterations = loopRes.failedCount,
                        initializationDurationMs = cpuMeta.initializationDurationMs,
                        activationResult = cpuMeta.runtimeExecutionNote,
                        precisionConfig = "CPU Float32 ($productionThreads threads)",
                        failureCategory = if (loopRes.failedCount > 0) GpuFailureCategory.INFERENCE_FAILED else GpuFailureCategory.NONE,
                        runtimeError = loopRes.errorMessage,
                        stageLatencies = loopRes.stageLatencies,
                        scratchMemoryBytes = host.objectDetector.estimatedScratchMemoryBytes(),
                        gpuMemoryUsageNote = "N/A (CPU backend)",
                        sampleDetections = loopRes.sampleDetections
                    )
                } else {
                    host.updateProgress(
                        state = BenchmarkLifecycleState.PREPARING,
                        kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                        fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                        label = "Leg $legNum/${executionOrder.size} · Initializing GPU delegate...",
                        message = "Initializing experimental GPU delegate & interpreter on GPU owner thread",
                        startThermal = startThermal
                    )
                    val gpuStatus = gpuSession.initializeSession()
                    latestBackendStatus = gpuStatus

                    if (gpuStatus.initState != BackendInitializationState.READY) {
                        completedSteps += totalStepsPerLeg
                        legs += ControlledBackendLegResult(
                            legIndex = legNum,
                            backend = InferenceBackend.GPU,
                            cpuThreadCount = productionThreads,
                            warmupIterations = warmupIterations,
                            measuredIterations = measuredIterations,
                            successfulIterations = 0,
                            failedIterations = 0,
                            initializationDurationMs = gpuStatus.initializationDurationMs,
                            activationResult = gpuStatus.delegateActivationResult,
                            precisionConfig = gpuStatus.precisionConfig,
                            failureCategory = gpuStatus.failureCategory,
                            runtimeError = gpuStatus.failureReason ?: "GPU initialization failed",
                            scratchMemoryBytes = 0L
                        )
                        gpuSession.closeSession()
                        continue
                    }

                    val loopRes = runControlledGpuLeg(
                        legNum = legNum,
                        gpuSession = gpuSession,
                        bitmap = fixtureBitmap,
                        warmupIterations = warmupIterations,
                        measuredIterations = measuredIterations,
                        completedStepsStart = completedSteps,
                        grandTotalSteps = grandTotalSteps
                    )
                    completedSteps = loopRes.completedStepsEnd
                    val scratchBytes = runCatching { gpuSession.scratchMemoryBytes() }.getOrDefault(0L)
                    gpuSession.closeSession()

                    if (loopRes.cancelled) {
                        outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                        errorMessage = null
                        statusMessage = "Controlled CPU vs GPU comparison cancelled; CPU restored."
                        progressLabel = "Cancelled"
                        return
                    }
                    if (loopRes.sampleDetections.isNotEmpty() || lastGpuDetections == null) {
                        lastGpuDetections = loopRes.sampleDetections
                    }
                    legs += ControlledBackendLegResult(
                        legIndex = legNum,
                        backend = InferenceBackend.GPU,
                        cpuThreadCount = productionThreads,
                        warmupIterations = warmupIterations,
                        measuredIterations = measuredIterations,
                        successfulIterations = loopRes.successfulCount,
                        failedIterations = loopRes.failedCount,
                        initializationDurationMs = gpuStatus.initializationDurationMs,
                        activationResult = gpuStatus.delegateActivationResult,
                        precisionConfig = gpuStatus.precisionConfig,
                        failureCategory = loopRes.failureCategory,
                        runtimeError = loopRes.errorMessage,
                        stageLatencies = loopRes.stageLatencies,
                        scratchMemoryBytes = scratchBytes,
                        sampleDetections = loopRes.sampleDetections
                    )
                    if (loopRes.errorMessage != null) {
                        latestBackendStatus = latestBackendStatus.copy(
                            activeBackend = InferenceBackend.CPU,
                            initState = BackendInitializationState.FAILED,
                            failureCategory = loopRes.failureCategory,
                            failureReason = loopRes.errorMessage
                        )
                    }
                }
            }

            val cpuLegs = legs.filter { it.backend == InferenceBackend.CPU && it.successfulIterations > 0 }
            val gpuSuccessLegs = legs.filter { it.backend == InferenceBackend.GPU && it.successfulIterations > 0 }
            val gpuFailCount = legs.filter { it.backend == InferenceBackend.GPU }.sumOf {
                it.failedIterations + if (it.successfulIterations == 0 && it.runtimeError != null) 1 else 0
            }

            val consistency = if (lastCpuDetections != null && lastGpuDetections != null) {
                BackendComparisonHelper.compareBackendDetections(lastCpuDetections, lastGpuDetections)
            } else {
                null
            }
            val endThermal = host.captureThermal()

            val cpuInterpMean = cpuLegs.map { it.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0
            val cpuDetMean = cpuLegs.map { it.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0
            val gpuInterpMean = gpuSuccessLegs.map { it.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() }
            val gpuDetMean = gpuSuccessLegs.map { it.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() }

            val note = when {
                gpuSuccessLegs.isEmpty() ->
                    "Experimental GPU failed or was unsupported; CPU production 4T baseline preserved without mixing fallback samples."
                consistency != null && !consistency.hasNonEmptyDetections ->
                    "Controlled synthetic fixture produced 0 detections; run Same-Frame CPU vs GPU Verification on a real object."
                else ->
                    "Controlled comparison used identical fixture, model, Float32 preprocessing, and decoder."
            }

            val summary = ControlledBackendComparisonSummary(
                sourceLabel = "Controlled Synthetic Fixture",
                frameWidth = fixtureBitmap.width,
                frameHeight = fixtureBitmap.height,
                repeatsPerBackend = repeatsPerBackend,
                executionOrder = executionOrder,
                legs = legs,
                cpuInterpreterMeanMs = cpuInterpMean,
                cpuDetectorMeanMs = cpuDetMean,
                gpuInterpreterMeanMs = gpuInterpMean,
                gpuDetectorMeanMs = gpuDetMean,
                gpuFailedCount = gpuFailCount,
                startThermal = startThermal,
                endThermal = endThermal,
                consistency = consistency,
                comparisonNote = note
            )

            val restoredStatus = latestBackendStatus.copy(
                requestedBackend = InferenceBackend.CPU,
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.READY,
                cpuThreadCount = productionThreads
            )

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = if (gpuSuccessLegs.isNotEmpty()) {
                "CPU vs GPU controlled complete"
            } else {
                "Controlled complete (GPU failed/unsupported)"
            }
            statusMessage = "Controlled CPU vs GPU comparison complete; CPU ${productionThreads}T active."
            stateMutator = { cur ->
                cur.copy(
                    backendStatus = restoredStatus,
                    controlledBackendComparison = summary,
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Controlled CPU vs GPU comparison failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Controlled CPU vs GPU comparison failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreThreads = host.objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = false,
                originalTargetFps = host.frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                closeGpuSession = true,
                ownedBitmap = fixtureBitmap
            )
        }
    }

    fun runSameFrameVerification() {
        val productionThreads = host.objectDetector.config.numThreads
        var capturedBitmap: Bitmap? = null
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Same-frame CPU vs GPU verification did not complete"
        var statusMessage = "Same-frame CPU vs GPU verification failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false

        try {
            if (!host.isLiveCameraReady()) {
                errorMessage = "Start live Phone Camera preview before running same-frame CPU vs GPU verification."
                return
            }
            if (!host.objectDetector.initialize() && host.objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "CPU detector failed to initialize (${host.objectDetector.state.value.userStatusMessage})."
                return
            }
            if (host.objectDetector.activeThreadCount() != productionThreads &&
                !host.objectDetector.reconfigureThreadCount(productionThreads)
            ) {
                errorMessage = "Failed to align CPU detector to $productionThreads threads."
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
                    statusMessage = "Same-frame CPU vs GPU verification cancelled."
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
                errorMessage = "Timed out waiting for active live inference before same-frame verification."
                return
            }
            exclusiveGateAcquired = true

            val gpuSession = host.obtainGpuSession()
            if (gpuSession == null) {
                errorMessage = "Experimental GPU session factory unavailable."
                return
            }

            host.updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.SAME_FRAME_CPU_VS_GPU,
                fraction = 0.35f,
                label = "Running CPU reference on captured frame...",
                message = "Executing CPU 4T inference on ${capturedFrame.width}x${capturedFrame.height} frame"
            )
            val cpuOutcome = host.objectDetector.detectForVerification(capturedBitmap, capturedFrame.rotationDegrees)
            if (!cpuOutcome.success) {
                errorMessage = "CPU reference inference failed: ${cpuOutcome.errorMessage}"
                return
            }

            host.updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.SAME_FRAME_CPU_VS_GPU,
                fraction = 0.7f,
                label = "Initializing GPU & running on same frame...",
                message = "Testing experimental GPU delegate on identical frame"
            )
            val gpuInitStatus = gpuSession.initializeSession()

            val result: SameFrameBackendVerificationResult
            if (gpuInitStatus.initState != BackendInitializationState.READY) {
                result = SameFrameBackendVerificationResult(
                    frameSourceLabel = host.liveCameraSourceLabel(),
                    frameWidth = capturedFrame.width,
                    frameHeight = capturedFrame.height,
                    rotationDegrees = capturedFrame.rotationDegrees,
                    backendStatus = gpuInitStatus,
                    inputTensorEquivalence = null,
                    rawOutputComparison = null,
                    cpuResult = cpuOutcome.timedResult,
                    gpuResult = null,
                    gpuFailureCategory = gpuInitStatus.failureCategory,
                    gpuErrorMessage = gpuInitStatus.failureReason,
                    detectionConsistency = null,
                    verificationNote = "GPU failed/unsupported (${gpuInitStatus.failureCategory.name}): ${gpuInitStatus.failureReason}. CPU reference preserved."
                )
            } else {
                val gpuOutcome = gpuSession.detectForVerification(capturedBitmap, capturedFrame.rotationDegrees)
                gpuSession.closeSession()

                val inputEquiv = if (cpuOutcome.inputBufferSnapshot != null && gpuOutcome.inputBufferSnapshot != null) {
                    ImagePreprocessor.compareTensorBuffers(cpuOutcome.inputBufferSnapshot, gpuOutcome.inputBufferSnapshot)
                } else {
                    null
                }
                val rawComp = if (cpuOutcome.rawOutputValues != null && gpuOutcome.rawOutputValues != null) {
                    BackendComparisonHelper.compareRawOutputs(
                        cpuOutputShape = cpuOutcome.outputShape,
                        cpuRaw = cpuOutcome.rawOutputValues,
                        cpuNonFinite = cpuOutcome.nonFiniteOutputCount,
                        gpuOutputShape = gpuOutcome.outputShape,
                        gpuRaw = gpuOutcome.rawOutputValues,
                        gpuNonFinite = gpuOutcome.nonFiniteOutputCount
                    )
                } else {
                    null
                }
                val detConsistency = if (gpuOutcome.success) {
                    BackendComparisonHelper.compareBackendDetections(
                        reference = cpuOutcome.timedResult.detections,
                        candidate = gpuOutcome.timedResult.detections
                    )
                } else {
                    null
                }
                val note = when {
                    !gpuOutcome.success ->
                        "GPU inference failed [${gpuOutcome.failureCategory.name}]: ${gpuOutcome.errorMessage}. Failed output was NOT treated as empty detections."
                    detConsistency != null && !detConsistency.hasNonEmptyDetections ->
                        "Both CPU and GPU produced 0 detections on this frame; capture a frame with a recognizable object for meaningful detection verification."
                    detConsistency != null && detConsistency.meetsEquivalenceCriteria ->
                        "Single-frame CPU vs GPU detections matched provisional thresholds (IoU>=0.90, confDiff<=0.05). Does not establish overall safety or accuracy."
                    else ->
                        "Single-frame deviations detected between CPU and GPU outputs; inspect unmatched/central detections."
                }
                result = SameFrameBackendVerificationResult(
                    frameSourceLabel = host.liveCameraSourceLabel(),
                    frameWidth = capturedFrame.width,
                    frameHeight = capturedFrame.height,
                    rotationDegrees = capturedFrame.rotationDegrees,
                    backendStatus = gpuInitStatus.copy(
                        failureCategory = gpuOutcome.failureCategory,
                        failureReason = gpuOutcome.errorMessage
                    ),
                    inputTensorEquivalence = inputEquiv,
                    rawOutputComparison = rawComp,
                    cpuResult = cpuOutcome.timedResult,
                    gpuResult = if (gpuOutcome.success) gpuOutcome.timedResult else null,
                    gpuFailureCategory = gpuOutcome.failureCategory,
                    gpuErrorMessage = gpuOutcome.errorMessage,
                    detectionConsistency = detConsistency,
                    verificationNote = note
                )
            }

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = if (result.detectionConsistency != null) {
                "Same-frame CPU=${result.detectionConsistency.cpuCount} vs GPU=${result.detectionConsistency.gpuCount}"
            } else {
                "Same-frame check complete (${result.gpuFailureCategory.name})"
            }
            statusMessage = "Same-frame CPU vs GPU verification complete; frame released & CPU active."
            stateMutator = { cur ->
                cur.copy(
                    backendStatus = cur.backendStatus.copy(
                        requestedBackend = InferenceBackend.CPU,
                        activeBackend = InferenceBackend.CPU,
                        initState = BackendInitializationState.READY,
                        cpuThreadCount = productionThreads,
                        compatibilityResult = result.backendStatus.compatibilityResult,
                        precisionConfig = result.backendStatus.precisionConfig,
                        delegateActivationResult = result.backendStatus.delegateActivationResult,
                        failureCategory = result.gpuFailureCategory,
                        failureReason = result.gpuErrorMessage
                    ),
                    sameFrameBackendVerification = result
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Same-frame CPU vs GPU verification failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Same-frame CPU vs GPU verification failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.SAME_FRAME_CPU_VS_GPU,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreThreads = host.objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = false,
                originalTargetFps = host.frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                closeGpuSession = true,
                ownedBitmap = capturedBitmap
            )
        }
    }

    fun runLiveComparison(
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode,
        repeatsPerBackend: Int
    ) {
        val originalTargetFps = host.frameDispatcher.scheduler.targetFps
        val productionThreads = host.objectDetector.config.numThreads
        val startThermal = host.captureThermal()
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Live CPU vs GPU comparison did not complete"
        var statusMessage = "Live CPU vs GPU comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var schedulerModified = false

        try {
            if (!host.isLiveCameraReady() || !host.yoloAnalyzer.isGenerationActive()) {
                errorMessage = "Start live Phone Camera preview and enable Object Detection before running live CPU vs GPU comparison."
                return
            }

            val gpuSession = host.obtainGpuSession()
            if (gpuSession == null) {
                errorMessage = "Experimental GPU session factory unavailable."
                return
            }

            val executionOrder = if (repeatsPerBackend >= 2) {
                listOf(InferenceBackend.CPU, InferenceBackend.GPU, InferenceBackend.GPU, InferenceBackend.CPU)
            } else {
                listOf(InferenceBackend.CPU, InferenceBackend.GPU)
            }
            schedulerModified = true
            host.frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            val legs = mutableListOf<LiveBackendLegSummary>()
            val totalLegs = executionOrder.size.coerceAtLeast(1)

            for ((idx, backend) in executionOrder.withIndex()) {
                if (host.isCancelled()) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Live CPU vs GPU comparison cancelled; CPU restored."
                    progressLabel = "Cancelled"
                    return
                }

                val legNum = idx + 1
                var legInitMs: Double? = null
                var legActivation = ""
                var legPrecision = ""
                var legFailureCat = GpuFailureCategory.NONE
                var legError: String? = null
                var gpuReadyForLeg = true

                // Safe backend transition: stop admitting frames, drain in-flight pass, switch, verify readiness
                if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                    errorMessage = "Timed out draining live inference before backend switch to ${backend.name}."
                    return
                }
                try {
                    host.yoloAnalyzer.invalidateGeneration(
                        reEnable = true,
                        reason = "Switching live benchmark backend to ${backend.name}"
                    )
                    if (backend == InferenceBackend.CPU) {
                        host.yoloAnalyzer.setExperimentalBackendSession(null)
                        if (host.objectDetector.activeThreadCount() != productionThreads &&
                            !host.objectDetector.reconfigureThreadCount(productionThreads)
                        ) {
                            errorMessage = "Failed to configure CPU $productionThreads threads on leg $legNum."
                            return
                        }
                        val meta = host.objectDetector.runtimeMetadata()
                        legInitMs = meta.initializationDurationMs
                        legActivation = meta.runtimeExecutionNote
                        legPrecision = "CPU Float32 ($productionThreads threads)"
                    } else {
                        val gpuStatus = gpuSession.initializeSession()
                        legInitMs = gpuStatus.initializationDurationMs
                        legActivation = gpuStatus.delegateActivationResult
                        legPrecision = gpuStatus.precisionConfig
                        if (gpuStatus.initState != BackendInitializationState.READY) {
                            gpuReadyForLeg = false
                            legFailureCat = gpuStatus.failureCategory
                            legError = gpuStatus.failureReason ?: "GPU initialization failed"
                            host.yoloAnalyzer.setExperimentalBackendSession(null)
                            gpuSession.closeSession()
                        } else {
                            host.yoloAnalyzer.setExperimentalBackendSession(gpuSession)
                        }
                    }
                } finally {
                    host.yoloAnalyzer.endExclusiveDetectorBenchmark()
                }

                if (!gpuReadyForLeg) {
                    legs += LiveBackendLegSummary(
                        legIndex = legNum,
                        backend = backend,
                        initializationDurationMs = legInitMs,
                        activationResult = legActivation,
                        precisionConfig = legPrecision,
                        failureCategory = legFailureCat,
                        runtimeError = legError,
                        summary = emptyLiveSummary(schedulerMode, host.liveCameraSourceLabel())
                    )
                    continue
                }

                val legResult = host.executeLiveWindow(
                    kind = BenchmarkKind.LIVE_CPU_VS_GPU,
                    warmupSeconds = warmupSeconds,
                    measuredSeconds = measuredSeconds,
                    schedulerMode = schedulerMode,
                    startThermal = startThermal,
                    progressOffset = idx.toFloat() / totalLegs.toFloat(),
                    progressScale = 1f / totalLegs.toFloat(),
                    labelPrefix = "Leg $legNum/$totalLegs (${backend.name})",
                    earlyStopReasonProvider = if (backend == InferenceBackend.GPU) {
                        { _, _ ->
                            if (!gpuSession.isReady()) {
                                gpuSession.statusSnapshot().failureReason ?: "Experimental GPU inference failed during live leg"
                            } else {
                                null
                            }
                        }
                    } else {
                        null
                    }
                )

                if (backend == InferenceBackend.GPU) {
                    host.yoloAnalyzer.beginExclusiveDetectorBenchmark()
                    try {
                        host.yoloAnalyzer.setExperimentalBackendSession(null)
                        val st = gpuSession.statusSnapshot()
                        if (st.failureCategory != GpuFailureCategory.NONE) {
                            legFailureCat = st.failureCategory
                            legError = st.failureReason
                        }
                        gpuSession.closeSession()
                    } finally {
                        host.yoloAnalyzer.endExclusiveDetectorBenchmark()
                    }
                }

                if (legResult.cancelled) {
                    outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Live CPU vs GPU comparison cancelled; CPU restored."
                    progressLabel = "Cancelled"
                    return
                }

                legs += LiveBackendLegSummary(
                    legIndex = legNum,
                    backend = backend,
                    initializationDurationMs = legInitMs,
                    activationResult = legActivation,
                    precisionConfig = legPrecision,
                    failureCategory = legFailureCat,
                    runtimeError = legError,
                    summary = legResult.liveSummary
                )
            }

            val cpuLegs = legs.filter { it.backend == InferenceBackend.CPU && it.summary.completedFrames > 0L }
            val gpuLegs = legs.filter { it.backend == InferenceBackend.GPU && it.summary.completedFrames > 0L }
            val gpuTotalFails = legs.filter { it.backend == InferenceBackend.GPU }.sumOf {
                it.summary.failedFrames + if (it.summary.completedFrames == 0L && it.runtimeError != null) 1L else 0L
            }

            val comparison = LiveBackendComparisonSummary(
                repeatsPerBackend = repeatsPerBackend,
                executionOrder = executionOrder,
                schedulerTargetFpsConfigured = schedulerMode.targetFps,
                legs = legs,
                cpuDetectorMeanMs = cpuLegs.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                cpuInterpreterMeanMs = cpuLegs.map { it.summary.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                cpuCompletedFps = cpuLegs.map { it.summary.completedFps }.average().takeIf { !it.isNaN() } ?: 0.0,
                gpuDetectorMeanMs = gpuLegs.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() },
                gpuInterpreterMeanMs = gpuLegs.map { it.summary.stageLatencies.interpreter.meanMs }.average().takeIf { !it.isNaN() },
                gpuCompletedFps = gpuLegs.map { it.summary.completedFps }.average().takeIf { !it.isNaN() },
                gpuTotalFailedFrames = gpuTotalFails,
                comparisonNote = if (gpuLegs.isEmpty()) {
                    "GPU failed or unsupported during live comparison; CPU reference legs preserved without mixing fallback samples."
                } else {
                    "Retains M1.3B CameraX semantics: analyzerDelivered != physical camera FPS; host arrival-to-publication != sensor-to-audio."
                }
            )

            val endThermal = host.captureThermal()
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Live CPU vs GPU complete (${legs.size} legs)"
            statusMessage = "Live CPU vs GPU comparison complete; CPU ${productionThreads}T & ${originalTargetFps} FPS restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    liveBackendComparison = comparison
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Live CPU vs GPU comparison failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Live CPU vs GPU comparison failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.LIVE_CPU_VS_GPU,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreThreads = host.objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = schedulerModified,
                originalTargetFps = originalTargetFps,
                releaseExclusiveGate = false,
                closeGpuSession = true,
                ownedBitmap = null
            )
        }
    }

    fun runSustainedGpu(
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode
    ) {
        val originalTargetFps = host.frameDispatcher.scheduler.targetFps
        val productionThreads = host.objectDetector.config.numThreads
        val startThermal = host.captureThermal()
        var outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
        var errorMessage: String? = "Sustained GPU benchmark did not complete"
        var statusMessage = "Sustained GPU benchmark failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var schedulerModified = false

        try {
            if (!host.isLiveCameraReady() || !host.yoloAnalyzer.isGenerationActive()) {
                errorMessage = "Start live Phone Camera preview and enable Object Detection before running sustained GPU benchmark."
                return
            }

            val gpuSession = host.obtainGpuSession()
            if (gpuSession == null) {
                errorMessage = "Experimental GPU session factory unavailable."
                return
            }

            if (!host.yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out draining live inference before sustained GPU benchmark."
                return
            }
            val initStatus: BackendExecutionStatus
            try {
                host.yoloAnalyzer.invalidateGeneration(
                    reEnable = true,
                    reason = "Starting sustained experimental GPU benchmark"
                )
                initStatus = gpuSession.initializeSession()
                if (initStatus.initState == BackendInitializationState.READY) {
                    host.yoloAnalyzer.setExperimentalBackendSession(gpuSession)
                } else {
                    host.yoloAnalyzer.setExperimentalBackendSession(null)
                    gpuSession.closeSession()
                }
            } finally {
                host.yoloAnalyzer.endExclusiveDetectorBenchmark()
            }

            if (initStatus.initState != BackendInitializationState.READY) {
                val failSummary = SustainedGpuBenchmarkSummary(
                    backendStatus = initStatus,
                    earlyWindow = null,
                    lateWindow = null,
                    liveSummary = null,
                    totalFailedInferences = 0L,
                    stoppedEarlyReason = initStatus.failureReason ?: "GPU initialization failed",
                    thermalProgression = "${startThermal?.thermalStatusLabel ?: "Unavailable"} -> ${startThermal?.thermalStatusLabel ?: "Unavailable"}"
                )
                errorMessage = "Experimental GPU failed to initialize [${initStatus.failureCategory.name}]: ${initStatus.failureReason}"
                stateMutator = {
                    it.copy(
                        backendStatus = initStatus,
                        sustainedGpuSummary = failSummary
                    )
                }
                return
            }

            schedulerModified = true
            host.frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            var earlyStopReason: String? = null
            val windowResult = host.executeLiveWindow(
                kind = BenchmarkKind.SUSTAINED_GPU_THERMAL,
                warmupSeconds = warmupSeconds,
                measuredSeconds = measuredSeconds,
                schedulerMode = schedulerMode,
                startThermal = startThermal,
                progressOffset = 0f,
                progressScale = 1f,
                labelPrefix = "GPU",
                earlyStopReasonProvider = { failedCount, thermalNow ->
                    val reason = when {
                        thermalNow?.thermalStatusCode != null &&
                            thermalNow.thermalStatusCode >= PowerManager.THERMAL_STATUS_SEVERE ->
                            "Stopped early due to severe thermal pressure (${thermalNow.thermalStatusLabel})"
                        !gpuSession.isReady() ->
                            gpuSession.statusSnapshot().failureReason ?: "Stopped early due to GPU inference failure"
                        failedCount >= 3L ->
                            "Stopped early due to persistent GPU inference failures ($failedCount failed)"
                        else -> null
                    }
                    if (reason != null) earlyStopReason = reason
                    reason
                }
            )

            if (windowResult.cancelled) {
                outcome = InferenceBenchmarkCoordinator.TerminalOutcome.CANCELLED
                errorMessage = null
                statusMessage = "Sustained GPU benchmark cancelled; CPU restored."
                progressLabel = "Cancelled"
                return
            }

            val endThermal = host.captureThermal()
            val finalGpuStatus = gpuSession.statusSnapshot()
            val summary = SustainedGpuBenchmarkSummary(
                backendStatus = finalGpuStatus,
                earlyWindow = windowResult.earlySummary,
                lateWindow = windowResult.lateSummary,
                liveSummary = windowResult.liveSummary,
                totalFailedInferences = windowResult.liveSummary.failedFrames,
                stoppedEarlyReason = earlyStopReason,
                thermalProgression = "${startThermal?.thermalStatusLabel ?: "Unavailable"} -> ${endThermal?.thermalStatusLabel ?: "Unavailable"}"
            )

            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = if (earlyStopReason != null) {
                "Stopped safely (${windowResult.liveSummary.completedFrames} frames)"
            } else {
                "Sustained GPU complete (${windowResult.liveSummary.completedFrames} frames)"
            }
            statusMessage = earlyStopReason
                ?: "Sustained GPU benchmark complete; CPU ${productionThreads}T & ${originalTargetFps} FPS restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    sustainedGpuSummary = summary
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Sustained GPU benchmark failed", t)
            outcome = InferenceBenchmarkCoordinator.TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Sustained GPU benchmark failed"
        } finally {
            host.finalizeRun(
                kind = BenchmarkKind.SUSTAINED_GPU_THERMAL,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == InferenceBenchmarkCoordinator.TerminalOutcome.COMPLETED) 1f else 0f,
                stateMutator = stateMutator,
                restoreThreads = host.objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = schedulerModified,
                originalTargetFps = originalTargetFps,
                releaseExclusiveGate = false,
                closeGpuSession = true,
                ownedBitmap = null
            )
        }
    }

    private data class BackendLoopOutcome(
        val stageLatencies: StageLatencyReport,
        val sampleDetections: List<Detection>,
        val successfulCount: Int,
        val failedCount: Int,
        val completedStepsEnd: Int,
        val cancelled: Boolean = false,
        val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
        val errorMessage: String? = null
    )

    private fun runControlledCpuLeg(
        legNum: Int,
        bitmap: Bitmap,
        warmupIterations: Int,
        measuredIterations: Int,
        completedStepsStart: Int,
        grandTotalSteps: Int
    ): BackendLoopOutcome {
        var steps = completedStepsStart
        var sampleDetections: List<Detection> = emptyList()

        for (w in 1..warmupIterations) {
            if (host.isCancelled()) {
                return BackendLoopOutcome(StageLatencyReport(), sampleDetections, 0, 0, steps, cancelled = true)
            }
            val res = host.yoloAnalyzer.runControlledInferenceIteration(bitmap, 0, TensorPackingStrategy.OPTIMIZED_BULK)
            if (w == 1) sampleDetections = res.detections
            steps++
            host.updateProgress(
                state = BenchmarkLifecycleState.WARMING_UP,
                kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                label = "Leg $legNum CPU · warm-up $w/$warmupIterations",
                message = "Warming up CPU reference (excluded from stats)"
            )
        }

        val acc = StageBenchmarkAccumulator()
        var okCount = 0
        var failCount = 0
        var failMsg: String? = null
        for (m in 1..measuredIterations) {
            if (host.isCancelled()) {
                return BackendLoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, failCount, steps, cancelled = true)
            }
            val timed = host.yoloAnalyzer.runControlledInferenceIteration(bitmap, 0, TensorPackingStrategy.OPTIMIZED_BULK)
            if (host.objectDetector.state.value is DetectorState.InferenceError) {
                failCount++
                failMsg = host.objectDetector.state.value.diagnosticDetails ?: "CPU inference error"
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
                    kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                    fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                    label = "Leg $legNum CPU · measured $m/$measuredIterations",
                    message = "Measuring CPU reference"
                )
            }
        }
        return BackendLoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, failCount, steps, errorMessage = failMsg)
    }

    private fun runControlledGpuLeg(
        legNum: Int,
        gpuSession: ExperimentalGpuDetectorSession,
        bitmap: Bitmap,
        warmupIterations: Int,
        measuredIterations: Int,
        completedStepsStart: Int,
        grandTotalSteps: Int
    ): BackendLoopOutcome {
        var steps = completedStepsStart
        var sampleDetections: List<Detection> = emptyList()

        for (w in 1..warmupIterations) {
            if (host.isCancelled()) {
                return BackendLoopOutcome(StageLatencyReport(), sampleDetections, 0, 0, steps, cancelled = true)
            }
            val out = gpuSession.detectWithTimings(bitmap, 0)
            if (!out.success) {
                steps += (warmupIterations - w + 1) + measuredIterations
                return BackendLoopOutcome(
                    stageLatencies = StageLatencyReport(),
                    sampleDetections = sampleDetections,
                    successfulCount = 0,
                    failedCount = 1,
                    completedStepsEnd = steps,
                    failureCategory = out.failureCategory,
                    errorMessage = out.errorMessage ?: "GPU warm-up inference failed"
                )
            }
            if (w == 1) sampleDetections = out.timedResult.detections
            steps++
            host.updateProgress(
                state = BenchmarkLifecycleState.WARMING_UP,
                kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                label = "Leg $legNum GPU · warm-up $w/$warmupIterations",
                message = "Warming up experimental GPU delegate (excluded from stats)"
            )
        }

        val acc = StageBenchmarkAccumulator()
        var okCount = 0
        for (m in 1..measuredIterations) {
            if (host.isCancelled()) {
                return BackendLoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, 0, steps, cancelled = true)
            }
            val out = gpuSession.detectWithTimings(bitmap, 0)
            if (!out.success) {
                steps += (measuredIterations - m + 1)
                return BackendLoopOutcome(
                    stageLatencies = acc.toStageSnapshots(),
                    sampleDetections = sampleDetections,
                    successfulCount = okCount,
                    failedCount = 1,
                    completedStepsEnd = steps,
                    failureCategory = out.failureCategory,
                    errorMessage = out.errorMessage ?: "GPU measured inference failed"
                )
            }
            okCount++
            if (okCount == 1) sampleDetections = out.timedResult.detections
            val timed = out.timedResult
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
                    kind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                    fraction = steps.toFloat() / grandTotalSteps.toFloat(),
                    label = "Leg $legNum GPU · measured $m/$measuredIterations",
                    message = "Measuring experimental GPU delegate"
                )
            }
        }
        return BackendLoopOutcome(acc.toStageSnapshots(), sampleDetections, okCount, 0, steps)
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
        bottleneckClassification = "GPU_UNAVAILABLE_OR_FAILED",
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
        private const val TAG = "GpuBackendBenchRunner"
    }
}
