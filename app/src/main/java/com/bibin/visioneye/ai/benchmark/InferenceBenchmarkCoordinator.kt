package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.FrameAnalysisDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class BenchmarkLifecycleState {
    IDLE,
    PREPARING,
    WARMING_UP,
    MEASURING,
    COMPLETED,
    CANCELLED,
    ERROR
}

enum class BenchmarkKind(val displayName: String) {
    CONTROLLED_DETECTOR("Controlled Detector Benchmark"),
    LIVE_CAMERA("Live Camera Benchmark"),
    SUSTAINED_THERMAL("Sustained Thermal Benchmark")
}

enum class SchedulerBenchmarkMode(
    val displayName: String,
    val targetFps: Double
) {
    PRODUCTION_5_FPS("Production cap (5.0 FPS)", 5.0),
    UNTHROTTLED("Unthrottled inference capacity", 0.0)
}

data class ThreadBenchmarkResult(
    val threadCount: Int,
    val warmupIterations: Int,
    val measuredIterations: Int,
    val initializationDurationMs: Double?,
    val stageLatencies: StageLatencyReport,
    val detectionCountObserved: Int,
    val consistencyAgainstBaseline: OutputConsistencySummary?
)

data class LiveWindowBenchmarkSummary(
    val durationSeconds: Double,
    val warmupSeconds: Double,
    val cameraSourceLabel: String,
    val resolutionLabel: String,
    val schedulerTargetFpsConfigured: Double,
    val bottleneckClassification: String,
    val receivedFrames: Long,
    val admittedFrames: Long,
    val completedFrames: Long,
    val droppedFrames: Long,
    val failedFrames: Long,
    val receivedFps: Double,
    val admittedFps: Double,
    val completedFps: Double,
    val warmupExcludedSamples: Int,
    val stageLatencies: StageLatencyReport,
    val freshnessLatencies: FreshnessLatencyReport,
    val sensorFrameAgeSummary: LatencyDistributionSnapshot
)

data class SustainedWindowSummary(
    val windowLabel: String,
    val durationSeconds: Double,
    val sampleCount: Int,
    val completedFps: Double,
    val detectorTotal: LatencyDistributionSnapshot,
    val interpreter: LatencyDistributionSnapshot,
    val thermalSnapshot: DeviceThermalSnapshot?
)

data class BenchmarkUiState(
    val lifecycleState: BenchmarkLifecycleState = BenchmarkLifecycleState.IDLE,
    val activeKind: BenchmarkKind? = null,
    val progressFraction: Float = 0f,
    val progressLabel: String = "Idle",
    val statusMessage: String = "Ready for developer benchmarking.",
    val errorMessage: String? = null,
    val detectorMetadata: DetectorRuntimeMetadata? = null,
    val availableThreadOptions: List<Int> = listOf(1, 2, 4),
    val selectedCandidateThreads: Set<Int> = setOf(1, 2, 4),
    val schedulerMode: SchedulerBenchmarkMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS,
    val sustainedDurationSeconds: Int = 300,
    val startThermalSnapshot: DeviceThermalSnapshot? = null,
    val latestThermalSnapshot: DeviceThermalSnapshot? = null,
    val controlledResults: List<ThreadBenchmarkResult> = emptyList(),
    val liveSummary: LiveWindowBenchmarkSummary? = null,
    val sustainedEarlyWindow: SustainedWindowSummary? = null,
    val sustainedLateWindow: SustainedWindowSummary? = null,
    val lastCompletedReportText: String? = null
) {
    val isRunning: Boolean
        get() = lifecycleState == BenchmarkLifecycleState.PREPARING ||
            lifecycleState == BenchmarkLifecycleState.WARMING_UP ||
            lifecycleState == BenchmarkLifecycleState.MEASURING
}

/**
 * Coordinates repeatable developer-only object detection benchmarks on-device:
 * 1. Controlled synthetic-fixture detector latency & thread scaling benchmark.
 * 2. Live phone-camera pipeline benchmark (5 FPS capped vs unthrottled).
 * 3. Sustained thermal stability benchmark comparing early vs late windows + public Android thermal state.
 *
 * Guarantees single-flight execution, warm-up exclusion, clean cancellation, and unconditional
 * restoration of production detector thread count and scheduler target FPS.
 */
class InferenceBenchmarkCoordinator(
    private val objectDetector: ObjectDetector,
    private val yoloAnalyzer: YoloFrameAnalyzer,
    private val frameDispatcher: FrameAnalysisDispatcher,
    private val thermalProvider: ThermalTelemetryProvider,
    private val isLiveCameraReady: () -> Boolean,
    private val liveCameraSourceLabelProvider: () -> String = { "Phone Camera (CameraX)" },
    private val elapsedTimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val bitmapFactory: () -> Bitmap = { ControlledBenchmarkFixture.createSyntheticBitmap() },
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val availableProcessorsProvider: () -> Int = { Runtime.getRuntime().availableProcessors() },
    private val benchmarkExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionEye-BenchmarkRunner").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
) {
    private val lock = Any()
    private val cancelRequested = AtomicBoolean(false)
    private val isBenchmarkRunning = AtomicBoolean(false)
    private val activeSampleListener = AtomicReference<((LiveInferenceSample) -> Unit)?>(null)

    private val defaultThreadOptions = computeAvailableThreadOptions(availableProcessorsProvider())
    private val _state = MutableStateFlow(
        BenchmarkUiState(
            detectorMetadata = objectDetector.runtimeMetadata(),
            availableThreadOptions = defaultThreadOptions,
            selectedCandidateThreads = defaultThreadOptions.toSet()
        )
    )
    val state: StateFlow<BenchmarkUiState> = _state.asStateFlow()

    fun refreshMetadataAndTelemetry() {
        val thermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
        val metadata = runCatching { objectDetector.runtimeMetadata() }.getOrNull()
        val options = computeAvailableThreadOptions(availableProcessorsProvider())
        synchronized(lock) {
            val current = _state.value
            val validSelected = current.selectedCandidateThreads.filter { it in options }.toSet()
                .ifEmpty { options.toSet() }
            _state.value = current.copy(
                detectorMetadata = metadata ?: current.detectorMetadata,
                availableThreadOptions = options,
                selectedCandidateThreads = validSelected,
                latestThermalSnapshot = thermal ?: current.latestThermalSnapshot
            )
        }
    }

    fun toggleCandidateThread(threadCount: Int) {
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning || threadCount !in current.availableThreadOptions) return
            val nextSet = current.selectedCandidateThreads.toMutableSet()
            if (nextSet.contains(threadCount)) {
                if (nextSet.size > 1) nextSet.remove(threadCount)
            } else {
                nextSet.add(threadCount)
            }
            _state.value = current.copy(selectedCandidateThreads = nextSet)
        }
    }

    fun setSchedulerMode(mode: SchedulerBenchmarkMode) {
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning) return
            _state.value = current.copy(schedulerMode = mode)
        }
    }

    fun setSustainedDurationSeconds(seconds: Int) {
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning) return
            _state.value = current.copy(sustainedDurationSeconds = seconds.coerceIn(20, 600))
        }
    }

    fun startControlledBenchmark(
        warmupIterations: Int = DEFAULT_CONTROLLED_WARMUP,
        measuredIterations: Int = DEFAULT_CONTROLLED_MEASURED,
        candidateThreads: List<Int>? = null
    ): Boolean {
        val threadsToRun: List<Int>
        synchronized(lock) {
            if (!isBenchmarkRunning.compareAndSet(false, true)) {
                return false
            }
            cancelRequested.set(false)
            val current = _state.value
            val prodThreads = objectDetector.config.numThreads
            val requested = (candidateThreads ?: current.selectedCandidateThreads.sorted())
                .filter { it in current.availableThreadOptions }
                .distinct()
                .ifEmpty { listOf(prodThreads) }
            // Ensure production config comes first so we always have a clean baseline
            threadsToRun = buildList {
                if (prodThreads in requested) add(prodThreads)
                for (t in requested) {
                    if (t != prodThreads) add(t)
                }
            }
            _state.value = current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.CONTROLLED_DETECTOR,
                progressFraction = 0f,
                progressLabel = "Preparing controlled fixture...",
                statusMessage = "Initializing controlled benchmark (${threadsToRun.joinToString(", ")} threads)",
                errorMessage = null,
                controlledResults = emptyList()
            )
        }

        benchmarkExecutor.execute {
            runControlledInternal(warmupIterations, measuredIterations, threadsToRun)
        }
        return true
    }

    fun startLiveBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int = DEFAULT_LIVE_MEASURED_SECONDS
    ): Boolean {
        val schedMode: SchedulerBenchmarkMode
        synchronized(lock) {
            if (!isBenchmarkRunning.compareAndSet(false, true)) {
                return false
            }
            cancelRequested.set(false)
            schedMode = _state.value.schedulerMode
            _state.value = _state.value.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.LIVE_CAMERA,
                progressFraction = 0f,
                progressLabel = "Checking live camera pipeline...",
                statusMessage = "Preparing live benchmark (${schedMode.displayName})",
                errorMessage = null,
                liveSummary = null
            )
        }

        benchmarkExecutor.execute {
            runTimedPipelineBenchmark(
                kind = BenchmarkKind.LIVE_CAMERA,
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = measuredSeconds.coerceAtLeast(1),
                schedulerMode = schedMode
            )
        }
        return true
    }

    fun startSustainedThermalBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int? = null
    ): Boolean {
        val schedMode: SchedulerBenchmarkMode
        val durationSec: Int
        synchronized(lock) {
            if (!isBenchmarkRunning.compareAndSet(false, true)) {
                return false
            }
            cancelRequested.set(false)
            schedMode = _state.value.schedulerMode
            durationSec = (measuredSeconds ?: _state.value.sustainedDurationSeconds).coerceAtLeast(2)
            _state.value = _state.value.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.SUSTAINED_THERMAL,
                progressFraction = 0f,
                progressLabel = "Checking live pipeline for sustained run...",
                statusMessage = "Preparing sustained ${durationSec}s thermal benchmark (${schedMode.displayName})",
                errorMessage = null,
                sustainedEarlyWindow = null,
                sustainedLateWindow = null
            )
        }

        benchmarkExecutor.execute {
            runTimedPipelineBenchmark(
                kind = BenchmarkKind.SUSTAINED_THERMAL,
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = durationSec,
                schedulerMode = schedMode
            )
        }
        return true
    }

    fun cancelBenchmark(reason: String = "Cancelled by developer") {
        cancelRequested.set(true)
        synchronized(lock) {
            if (_state.value.isRunning) {
                _state.value = _state.value.copy(
                    statusMessage = reason,
                    progressLabel = "Cancelling..."
                )
            }
        }
    }

    fun shutdown() {
        cancelBenchmark("Benchmark coordinator shutting down")
        if (!benchmarkExecutor.isShutdown) {
            benchmarkExecutor.shutdownNow()
        }
    }

    private fun runControlledInternal(
        warmupIterations: Int,
        measuredIterations: Int,
        threadsToRun: List<Int>
    ) {
        val productionThreads = objectDetector.config.numThreads
        var fixtureBitmap: Bitmap? = null
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()

        try {
            if (!objectDetector.initialize() && objectDetector.state.value !is DetectorState.Ready) {
                publishError(
                    BenchmarkKind.CONTROLLED_DETECTOR,
                    "Object detector failed to initialize (${objectDetector.state.value.userStatusMessage})."
                )
                return
            }

            fixtureBitmap = bitmapFactory()
            val results = mutableListOf<ThreadBenchmarkResult>()
            var baselineDetections: List<Detection>? = null
            val totalStepsPerConfig = warmupIterations + measuredIterations
            val grandTotalSteps = (threadsToRun.size * totalStepsPerConfig).coerceAtLeast(1)
            var completedSteps = 0

            for (threads in threadsToRun) {
                if (cancelRequested.get()) {
                    publishCancelled(BenchmarkKind.CONTROLLED_DETECTOR, results)
                    return
                }

                updateProgress(
                    state = BenchmarkLifecycleState.PREPARING,
                    kind = BenchmarkKind.CONTROLLED_DETECTOR,
                    fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                    label = "Configuring $threads thread(s)...",
                    message = "Building TFLite interpreter for $threads CPU thread(s)",
                    startThermal = startThermal,
                    latestThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
                )

                val configured = objectDetector.reconfigureThreadCount(threads)
                if (!configured || objectDetector.state.value !is DetectorState.Ready) {
                    publishError(
                        BenchmarkKind.CONTROLLED_DETECTOR,
                        "Failed to configure interpreter for $threads thread(s)."
                    )
                    return
                }
                val runtimeMeta = objectDetector.runtimeMetadata()
                var sampleDetections: List<Detection> = emptyList()

                // Warm-up loop (excluded from measurement statistics)
                for (w in 1..warmupIterations) {
                    if (cancelRequested.get()) {
                        publishCancelled(BenchmarkKind.CONTROLLED_DETECTOR, results)
                        return
                    }
                    val res = yoloAnalyzer.runControlledInferenceIteration(fixtureBitmap, 0)
                    if (w == 1) sampleDetections = res.detections
                    completedSteps++
                    updateProgress(
                        state = BenchmarkLifecycleState.WARMING_UP,
                        kind = BenchmarkKind.CONTROLLED_DETECTOR,
                        fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                        label = "$threads threads · warm-up $w/$warmupIterations",
                        message = "Warming up $threads thread(s) (excluded from stats)"
                    )
                }

                // Measured steady-state loop
                val accumulator = StageBenchmarkAccumulator()
                for (m in 1..measuredIterations) {
                    if (cancelRequested.get()) {
                        publishCancelled(BenchmarkKind.CONTROLLED_DETECTOR, results)
                        return
                    }
                    val timed = yoloAnalyzer.runControlledInferenceIteration(fixtureBitmap, 0)
                    if (m == 1) sampleDetections = timed.detections
                    if (objectDetector.state.value is DetectorState.InferenceError) {
                        publishError(
                            BenchmarkKind.CONTROLLED_DETECTOR,
                            "Detector entered InferenceError during $threads-thread run."
                        )
                        return
                    }
                    accumulator.recordStages(
                        InferenceStageTimings(
                            rotationPreprocessNs = timed.rotationPreprocessNs,
                            tensorPrepNs = timed.tensorPrepNs,
                            interpreterNs = timed.interpreterNs,
                            decodeNs = timed.decodeNs,
                            nmsNs = timed.nmsNs,
                            detectorTotalNs = timed.detectorTotalNs
                        )
                    )
                    completedSteps++
                    if (m == 1 || m % 5 == 0 || m == measuredIterations) {
                        updateProgress(
                            state = BenchmarkLifecycleState.MEASURING,
                            kind = BenchmarkKind.CONTROLLED_DETECTOR,
                            fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                            label = "$threads threads · measured $m/$measuredIterations",
                            message = "Measuring steady-state $threads thread(s)"
                        )
                    }
                }

                if (baselineDetections == null) {
                    baselineDetections = sampleDetections
                }
                val consistency = OutputConsistencyComparator.compare(
                    baseline = baselineDetections,
                    candidate = sampleDetections
                )

                results.add(
                    ThreadBenchmarkResult(
                        threadCount = threads,
                        warmupIterations = warmupIterations,
                        measuredIterations = measuredIterations,
                        initializationDurationMs = runtimeMeta.initializationDurationMs,
                        stageLatencies = accumulator.toStageSnapshots(),
                        detectionCountObserved = sampleDetections.size,
                        consistencyAgainstBaseline = consistency
                    )
                )
            }

            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
            val sortedResults = results.sortedBy { it.threadCount }
            synchronized(lock) {
                val next = _state.value.copy(
                    lifecycleState = BenchmarkLifecycleState.COMPLETED,
                    activeKind = BenchmarkKind.CONTROLLED_DETECTOR,
                    progressFraction = 1f,
                    progressLabel = "Completed (${sortedResults.size} thread configs)",
                    statusMessage = "Controlled benchmark complete; production $productionThreads threads restored.",
                    errorMessage = null,
                    controlledResults = sortedResults,
                    latestThermalSnapshot = endThermal ?: _state.value.latestThermalSnapshot
                )
                val report = buildStructuredReport(next)
                _state.value = next.copy(lastCompletedReportText = report)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Controlled benchmark failed", t)
            publishError(BenchmarkKind.CONTROLLED_DETECTOR, t.localizedMessage ?: "Benchmark failed")
        } finally {
            runCatching {
                objectDetector.reconfigureThreadCount(productionThreads)
            }
            val restoredMeta = runCatching { objectDetector.runtimeMetadata() }.getOrNull()
            synchronized(lock) {
                if (restoredMeta != null) {
                    _state.value = _state.value.copy(detectorMetadata = restoredMeta)
                }
            }
            runCatching {
                if (fixtureBitmap != null && !fixtureBitmap.isRecycled) {
                    fixtureBitmap.recycle()
                }
            }
            isBenchmarkRunning.set(false)
        }
    }

    private fun runTimedPipelineBenchmark(
        kind: BenchmarkKind,
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode
    ) {
        val originalTargetFps = frameDispatcher.scheduler.targetFps
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()

        try {
            if (!isLiveCameraReady() || !yoloAnalyzer.isGenerationActive()) {
                publishError(
                    kind,
                    "Start live Phone Camera preview and enable Object Detection before running ${kind.displayName}."
                )
                return
            }

            val metadata = objectDetector.runtimeMetadata()
            frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            val warmupMs = warmupSeconds * 1000L
            val measureMs = measuredSeconds * 1000L
            val earlyWindowDurationMs = if (kind == BenchmarkKind.SUSTAINED_THERMAL) {
                minOf(60_000L, measureMs / 2L).coerceAtLeast(1_000L)
            } else {
                0L
            }
            val lateWindowStartOffsetMs = if (kind == BenchmarkKind.SUSTAINED_THERMAL) {
                (measureMs - earlyWindowDurationMs).coerceAtLeast(earlyWindowDurationMs)
            } else {
                measureMs
            }

            val mainAccumulator = StageBenchmarkAccumulator()
            val earlyAccumulator = StageBenchmarkAccumulator()
            val lateAccumulator = StageBenchmarkAccumulator()
            val sensorAgeRecorder = BoundedLatencyRecorder()

            val windowLock = Any()
            var isWarmup = warmupMs > 0L
            var isMeasuring = !isWarmup
            var measureStartElapsed = 0L
            var warmupDiscarded = 0
            var completedCount = 0L
            var failedCount = 0L
            var earlyCount = 0L
            var lateCount = 0L

            val listener: (LiveInferenceSample) -> Unit = { sample ->
                synchronized(windowLock) {
                    if (isWarmup) {
                        warmupDiscarded++
                    } else if (isMeasuring) {
                        if (sample.failed || !sample.published) {
                            failedCount++
                        } else {
                            completedCount++
                            mainAccumulator.recordStages(sample.stageTimings)
                            mainAccumulator.recordFreshness(sample.freshnessMetrics)
                            if (kind == BenchmarkKind.SUSTAINED_THERMAL) {
                                val offsetMs = (sample.completedElapsedMs - measureStartElapsed).coerceAtLeast(0L)
                                if (offsetMs < earlyWindowDurationMs) {
                                    earlyCount++
                                    earlyAccumulator.recordStages(sample.stageTimings)
                                }
                                if (offsetMs >= lateWindowStartOffsetMs) {
                                    lateCount++
                                    lateAccumulator.recordStages(sample.stageTimings)
                                }
                            }
                        }
                    }
                }
            }
            activeSampleListener.set(listener)
            yoloAnalyzer.onBenchmarkSample = listener

            val totalMs = warmupMs + measureMs
            val startElapsed = elapsedTimeProvider()
            var lastThermalPollElapsed = startElapsed
            var earlyEndThermal: DeviceThermalSnapshot? = null
            var measureStartDiag = if (!isWarmup) frameDispatcher.diagnostics.value else null
            if (!isWarmup) {
                measureStartElapsed = startElapsed
            }

            while (true) {
                if (cancelRequested.get()) {
                    synchronized(windowLock) { isMeasuring = false }
                    publishCancelled(kind)
                    return
                }
                val now = elapsedTimeProvider()
                val elapsed = (now - startElapsed).coerceAtLeast(0L)

                if (isWarmup && elapsed >= warmupMs) {
                    synchronized(windowLock) {
                        isWarmup = false
                        isMeasuring = true
                        measureStartElapsed = now
                    }
                    measureStartDiag = frameDispatcher.diagnostics.value
                }

                if (elapsed >= totalMs) {
                    break
                }

                // Sample sensor age & thermal telemetry periodically without spamming binder calls every frame
                if (now - lastThermalPollElapsed >= THERMAL_POLL_INTERVAL_MS) {
                    lastThermalPollElapsed = now
                    val thermalNow = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
                    synchronized(lock) {
                        _state.value = _state.value.copy(
                            latestThermalSnapshot = thermalNow ?: _state.value.latestThermalSnapshot
                        )
                    }
                    frameDispatcher.diagnostics.value.frameAgeMs?.let { age ->
                        if (!isWarmup) sensorAgeRecorder.recordMs(age)
                    }
                }

                if (kind == BenchmarkKind.SUSTAINED_THERMAL &&
                    !isWarmup &&
                    earlyEndThermal == null &&
                    (now - measureStartElapsed) >= earlyWindowDurationMs
                ) {
                    earlyEndThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
                }

                val inWarmupNow = synchronized(windowLock) { isWarmup }
                val progress = if (totalMs > 0L) (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 1f
                if (inWarmupNow) {
                    val remSec = ((warmupMs - elapsed) / 1000L).coerceAtLeast(0L)
                    updateProgress(
                        state = BenchmarkLifecycleState.WARMING_UP,
                        kind = kind,
                        fraction = progress,
                        label = "Warming up (${remSec}s left, excluded)",
                        message = "Stabilizing live camera & detector before measurement",
                        startThermal = startThermal
                    )
                } else {
                    val remSec = ((totalMs - elapsed) / 1000L).coerceAtLeast(0L)
                    val curCompleted = synchronized(windowLock) { completedCount }
                    updateProgress(
                        state = BenchmarkLifecycleState.MEASURING,
                        kind = kind,
                        fraction = progress,
                        label = "Measuring (${remSec}s left) · $curCompleted frames",
                        message = "Recording live inference latencies & throughput",
                        startThermal = startThermal
                    )
                }

                sleepFn(POLL_STEP_MS)
            }

            val measureEndDiag = frameDispatcher.diagnostics.value
            val endElapsed = elapsedTimeProvider()
            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()

            val snapCompleted: Long
            val snapFailed: Long
            val snapWarmupDiscarded: Int
            val snapEarlyCount: Long
            val snapLateCount: Long
            val actualMeasureSec: Double
            synchronized(windowLock) {
                isMeasuring = false
                snapCompleted = completedCount
                snapFailed = failedCount
                snapWarmupDiscarded = warmupDiscarded
                snapEarlyCount = earlyCount
                snapLateCount = lateCount
                actualMeasureSec = ((endElapsed - measureStartElapsed).coerceAtLeast(1L)) / 1000.0
            }

            val startDiag = measureStartDiag ?: measureEndDiag
            val receivedFrames = (measureEndDiag.receivedFrameCount - startDiag.receivedFrameCount).coerceAtLeast(0L)
            val analyzedFrames = (measureEndDiag.analyzedFrameCount - startDiag.analyzedFrameCount).coerceAtLeast(0L)
            val droppedFrames = (measureEndDiag.droppedOrSkippedFrameCount - startDiag.droppedOrSkippedFrameCount).coerceAtLeast(0L)
            val admittedFrames = maxOf(analyzedFrames, snapCompleted + snapFailed)

            val receivedFps = receivedFrames.toDouble() / actualMeasureSec
            val admittedFps = admittedFrames.toDouble() / actualMeasureSec
            val completedFps = snapCompleted.toDouble() / actualMeasureSec

            val stages = mainAccumulator.toStageSnapshots()
            val freshness = mainAccumulator.toFreshnessSnapshots()
            val bottleneck = classifyBottleneck(
                schedulerMode = schedulerMode,
                completedCount = snapCompleted,
                meanTotalMs = stages.totalFrameProcessing.meanMs
            )
            val resLabel = if (measureEndDiag.imageWidth > 0 && measureEndDiag.imageHeight > 0) {
                "${measureEndDiag.imageWidth}x${measureEndDiag.imageHeight}"
            } else {
                "Unavailable"
            }

            val liveSummary = LiveWindowBenchmarkSummary(
                durationSeconds = actualMeasureSec,
                warmupSeconds = warmupSeconds.toDouble(),
                cameraSourceLabel = liveCameraSourceLabelProvider(),
                resolutionLabel = resLabel,
                schedulerTargetFpsConfigured = schedulerMode.targetFps,
                bottleneckClassification = bottleneck,
                receivedFrames = receivedFrames,
                admittedFrames = admittedFrames,
                completedFrames = snapCompleted,
                droppedFrames = droppedFrames,
                failedFrames = snapFailed,
                receivedFps = receivedFps,
                admittedFps = admittedFps,
                completedFps = completedFps,
                warmupExcludedSamples = snapWarmupDiscarded,
                stageLatencies = stages,
                freshnessLatencies = freshness,
                sensorFrameAgeSummary = sensorAgeRecorder.snapshot()
            )

            var earlySummary: SustainedWindowSummary? = null
            var lateSummary: SustainedWindowSummary? = null
            if (kind == BenchmarkKind.SUSTAINED_THERMAL) {
                val earlySec = (earlyWindowDurationMs / 1000.0).coerceAtLeast(1.0)
                val earlyStages = earlyAccumulator.toStageSnapshots()
                val lateStages = lateAccumulator.toStageSnapshots()
                earlySummary = SustainedWindowSummary(
                    windowLabel = "Early window (first ${earlySec.toInt()}s)",
                    durationSeconds = earlySec,
                    sampleCount = snapEarlyCount.toInt(),
                    completedFps = snapEarlyCount.toDouble() / earlySec,
                    detectorTotal = earlyStages.detectorTotal,
                    interpreter = earlyStages.interpreter,
                    thermalSnapshot = earlyEndThermal ?: startThermal
                )
                lateSummary = SustainedWindowSummary(
                    windowLabel = "Late window (last ${earlySec.toInt()}s)",
                    durationSeconds = earlySec,
                    sampleCount = snapLateCount.toInt(),
                    completedFps = snapLateCount.toDouble() / earlySec,
                    detectorTotal = lateStages.detectorTotal,
                    interpreter = lateStages.interpreter,
                    thermalSnapshot = endThermal
                )
            }

            synchronized(lock) {
                val next = _state.value.copy(
                    lifecycleState = BenchmarkLifecycleState.COMPLETED,
                    activeKind = kind,
                    progressFraction = 1f,
                    progressLabel = "Completed (${snapCompleted} frames measured)",
                    statusMessage = "${kind.displayName} complete; production ${originalTargetFps} FPS scheduler restored.",
                    errorMessage = null,
                    detectorMetadata = metadata,
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: _state.value.latestThermalSnapshot,
                    liveSummary = liveSummary,
                    sustainedEarlyWindow = earlySummary ?: _state.value.sustainedEarlyWindow,
                    sustainedLateWindow = lateSummary ?: _state.value.sustainedLateWindow
                )
                val report = buildStructuredReport(next)
                _state.value = next.copy(lastCompletedReportText = report)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "${kind.displayName} failed", t)
            publishError(kind, t.localizedMessage ?: "${kind.displayName} failed")
        } finally {
            yoloAnalyzer.onBenchmarkSample = null
            activeSampleListener.set(null)
            frameDispatcher.scheduler.targetFps = originalTargetFps
            isBenchmarkRunning.set(false)
        }
    }

    private fun classifyBottleneck(
        schedulerMode: SchedulerBenchmarkMode,
        completedCount: Long,
        meanTotalMs: Double
    ): String {
        if (completedCount == 0L) return "NO_MEASURED_FRAMES"
        if (schedulerMode == SchedulerBenchmarkMode.UNTHROTTLED || schedulerMode.targetFps <= 0.0) {
            return "COMPUTE_LIMITED (unthrottled scheduler)"
        }
        val budgetMs = 1000.0 / schedulerMode.targetFps
        return if (meanTotalMs < budgetMs * 0.90) {
            "SCHEDULER_LIMITED (${schedulerMode.targetFps} FPS cap; mean ${fmt(meanTotalMs)}ms < ${fmt(budgetMs)}ms budget)"
        } else {
            "COMPUTE_LIMITED (mean ${fmt(meanTotalMs)}ms >= 90% of ${fmt(budgetMs)}ms budget)"
        }
    }

    private fun updateProgress(
        state: BenchmarkLifecycleState,
        kind: BenchmarkKind,
        fraction: Float,
        label: String,
        message: String,
        startThermal: DeviceThermalSnapshot? = null,
        latestThermal: DeviceThermalSnapshot? = null
    ) {
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                lifecycleState = state,
                activeKind = kind,
                progressFraction = fraction.coerceIn(0f, 1f),
                progressLabel = label,
                statusMessage = message,
                startThermalSnapshot = startThermal ?: cur.startThermalSnapshot,
                latestThermalSnapshot = latestThermal ?: cur.latestThermalSnapshot
            )
        }
    }

    private fun publishCancelled(
        kind: BenchmarkKind,
        partialControlled: List<ThreadBenchmarkResult>? = null
    ) {
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                lifecycleState = BenchmarkLifecycleState.CANCELLED,
                activeKind = kind,
                progressLabel = "Cancelled",
                statusMessage = "${kind.displayName} cancelled; production configuration restored.",
                controlledResults = partialControlled ?: cur.controlledResults
            )
        }
    }

    private fun publishError(kind: BenchmarkKind, error: String) {
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                lifecycleState = BenchmarkLifecycleState.ERROR,
                activeKind = kind,
                progressLabel = "Error",
                statusMessage = "${kind.displayName} failed.",
                errorMessage = error
            )
        }
    }

    fun buildStructuredReport(snapshot: BenchmarkUiState = _state.value): String = buildString {
        val meta = snapshot.detectorMetadata ?: objectDetector.runtimeMetadata()
        val thermal = snapshot.latestThermalSnapshot ?: snapshot.startThermalSnapshot
        appendLine("=== VisionEye M1.3A Performance Benchmark Report ===")
        appendLine("Status: ${snapshot.lifecycleState.name} (${snapshot.activeKind?.displayName ?: "No run yet"})")
        if (snapshot.errorMessage != null) {
            appendLine("Error: ${snapshot.errorMessage}")
        }
        appendLine()
        appendLine("[Device & Runtime]")
        appendLine("Device Model: ${thermal?.deviceModel ?: "Unknown"}")
        appendLine("Android: ${thermal?.androidRelease ?: "Unknown"} (API ${thermal?.sdkInt ?: -1})")
        appendLine("Supported ABIs: ${thermal?.supportedAbis?.joinToString(", ")?.ifBlank { "Unknown" } ?: "Unknown"}")
        appendLine("Available CPU Cores: ${meta.availableProcessors}")
        appendLine("Thermal Status (start -> latest): ${snapshot.startThermalSnapshot?.thermalStatusLabel ?: "Unavailable"} -> ${thermal?.thermalStatusLabel ?: "Unavailable"}")
        appendLine("Battery Level / Charging: ${thermal?.batteryLevelPercent?.let { "$it%" } ?: "Unavailable"} (${thermal?.batteryStatusLabel ?: "Unavailable"})")
        appendLine("Battery Sensor Temperature (C): ${thermal?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"}")
        appendLine()
        appendLine("[Model & Interpreter Configuration]")
        appendLine("Model Asset Path: ${meta.modelPath}")
        appendLine("Model Asset Size: ${meta.modelAssetSizeBytes?.let { "$it bytes" } ?: "Unavailable"}")
        appendLine("Input Layout / Shape / Type: ${meta.modelInputLayout} / ${meta.modelInputShape} / ${meta.inputDataType}")
        appendLine("Output Shape / Type: ${meta.modelOutputShape} / ${meta.outputDataType}")
        appendLine("Thresholds: confidence=${meta.confidenceThreshold}, nmsIoU=${meta.iouThreshold}, maxDetections=${meta.maxDetections}")
        appendLine("Active Production Thread Count: ${objectDetector.config.numThreads} (current=${meta.activeThreadCount})")
        appendLine("Runtime Execution Note: ${meta.runtimeExecutionNote}")
        appendLine("Last Init Duration: ${meta.initializationDurationMs?.let { "${fmt(it)} ms" } ?: "Unavailable"}")
        appendLine()

        appendLine("[Controlled Synthetic-Fixture Thread Comparison]")
        if (snapshot.controlledResults.isEmpty()) {
            appendLine("Not run.")
        } else {
            appendLine("Fixture Note: Deterministic 640x480 synthetic geometric image (latency & stability only; not real-world accuracy).")
            for (r in snapshot.controlledResults) {
                appendLine("- Threads=${r.threadCount} (warmup=${r.warmupIterations}, measured=${r.measuredIterations}, init=${r.initializationDurationMs?.let { fmt(it) } ?: "N/A"} ms)")
                appendLine("  detectorTotal: ${formatDist(r.stageLatencies.detectorTotal)}")
                appendLine("  rotationPreprocess: ${formatDist(r.stageLatencies.rotationPreprocess)}")
                appendLine("  tensorPrep: ${formatDist(r.stageLatencies.tensorPrep)}")
                appendLine("  interpreter: ${formatDist(r.stageLatencies.interpreter)}")
                appendLine("  decode: ${formatDist(r.stageLatencies.decode)}")
                appendLine("  nms: ${formatDist(r.stageLatencies.nms)}")
                val cons = r.consistencyAgainstBaseline
                if (cons != null) {
                    appendLine(
                        "  consistencyVsBaseline: baseCount=${cons.baselineCount}, candCount=${cons.candidateCount}, " +
                            "classOverlap=${fmt(cons.classOverlapRatio * 100)}%, meanIoU=${fmt(cons.meanMatchedIoU)}, " +
                            "maxConfDiff=${fmt(cons.maxConfidenceDiff.toDouble())}, withinTol=${cons.withinTolerance}"
                    )
                }
            }
        }
        appendLine()

        appendLine("[Live Phone-Camera Benchmark]")
        val live = snapshot.liveSummary
        if (live == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${live.cameraSourceLabel} | Resolution: ${live.resolutionLabel}")
            appendLine("Warm-up: ${fmt1(live.warmupSeconds)}s (${live.warmupExcludedSamples} samples excluded) | Measured: ${fmt1(live.durationSeconds)}s")
            appendLine("Scheduler Target: ${if (live.schedulerTargetFpsConfigured > 0.0) "${live.schedulerTargetFpsConfigured} FPS" else "Unthrottled"}")
            appendLine("Regime: ${live.bottleneckClassification}")
            appendLine(
                "Counts: received=${live.receivedFrames}, admitted=${live.admittedFrames}, " +
                    "completed=${live.completedFrames}, dropped=${live.droppedFrames}, failed=${live.failedFrames}"
            )
            appendLine(
                "Rates: receivedFps=${fmt1(live.receivedFps)}, admittedFps=${fmt1(live.admittedFps)}, " +
                    "completedFps=${fmt1(live.completedFps)}"
            )
            appendLine("Stage Latencies (ms):")
            appendLine("  imageConversion: ${formatDist(live.stageLatencies.conversion)}")
            appendLine("  rotationPreprocess: ${formatDist(live.stageLatencies.rotationPreprocess)}")
            appendLine("  tensorPrep: ${formatDist(live.stageLatencies.tensorPrep)}")
            appendLine("  interpreter: ${formatDist(live.stageLatencies.interpreter)}")
            appendLine("  decode: ${formatDist(live.stageLatencies.decode)}")
            appendLine("  nms: ${formatDist(live.stageLatencies.nms)}")
            appendLine("  detectorTotal: ${formatDist(live.stageLatencies.detectorTotal)}")
            appendLine("  decisionEngine: ${formatDist(live.stageLatencies.decisionEngine)}")
            appendLine("  speechSubmission: ${formatDist(live.stageLatencies.speechSubmission)}")
            appendLine("  totalFrameProcessing: ${formatDist(live.stageLatencies.totalFrameProcessing)}")
            appendLine("Host-Monotonic Freshness (ms):")
            appendLine("  arrivalToAdmission: ${formatDist(live.freshnessLatencies.arrivalToAdmissionMs)}")
            appendLine("  analysisStartToCompletion: ${formatDist(live.freshnessLatencies.analysisStartToCompletionMs)}")
            appendLine("  arrivalToInferenceCompletion: ${formatDist(live.freshnessLatencies.arrivalToInferenceCompletionMs)}")
            appendLine("  arrivalToPublication: ${formatDist(live.freshnessLatencies.arrivalToPublicationMs)}")
            appendLine(
                "  sensorFrameAge: ${if (live.sensorFrameAgeSummary.sampleCount > 0) formatDist(live.sensorFrameAgeSummary) else "Unavailable"}"
            )
        }
        appendLine()

        appendLine("[Sustained Thermal & Drift Comparison]")
        val early = snapshot.sustainedEarlyWindow
        val late = snapshot.sustainedLateWindow
        if (early == null || late == null) {
            appendLine("Not run.")
        } else {
            appendLine("Early: ${early.windowLabel} | samples=${early.sampleCount} | completedFps=${fmt1(early.completedFps)}")
            appendLine("  detectorTotal: ${formatDist(early.detectorTotal)}")
            appendLine("  interpreter: ${formatDist(early.interpreter)}")
            appendLine(
                "  telemetry: thermal=${early.thermalSnapshot?.thermalStatusLabel ?: "Unavailable"}, " +
                    "battery=${early.thermalSnapshot?.batteryLevelPercent?.let { "$it%" } ?: "Unavailable"}, " +
                    "batteryTempC=${early.thermalSnapshot?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"}"
            )
            appendLine("Late: ${late.windowLabel} | samples=${late.sampleCount} | completedFps=${fmt1(late.completedFps)}")
            appendLine("  detectorTotal: ${formatDist(late.detectorTotal)}")
            appendLine("  interpreter: ${formatDist(late.interpreter)}")
            appendLine(
                "  telemetry: thermal=${late.thermalSnapshot?.thermalStatusLabel ?: "Unavailable"}, " +
                    "battery=${late.thermalSnapshot?.batteryLevelPercent?.let { "$it%" } ?: "Unavailable"}, " +
                    "batteryTempC=${late.thermalSnapshot?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"}"
            )
        }
    }

    private fun formatDist(dist: LatencyDistributionSnapshot): String {
        if (dist.sampleCount == 0) return "Unavailable (n=0)"
        return "n=${dist.sampleCount} min=${fmt(dist.minMs)} mean=${fmt(dist.meanMs)} " +
            "p50=${fmt(dist.p50Ms)} p90=${fmt(dist.p90Ms)} p95=${fmt(dist.p95Ms)} max=${fmt(dist.maxMs)}"
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)

    companion object {
        private const val TAG = "InferenceBenchmarkCoord"
        private const val DEFAULT_CONTROLLED_WARMUP = 10
        private const val DEFAULT_CONTROLLED_MEASURED = 50
        private const val DEFAULT_LIVE_WARMUP_SECONDS = 10
        private const val DEFAULT_LIVE_MEASURED_SECONDS = 60
        private const val POLL_STEP_MS = 200L
        private const val THERMAL_POLL_INTERVAL_MS = 15_000L

        fun computeAvailableThreadOptions(availableProcessors: Int): List<Int> {
            val maxCores = availableProcessors.coerceAtLeast(1)
            val candidates = listOf(1, 2, 4, 6, 8).filter { it <= maxCores }
            return candidates.ifEmpty { listOf(1) }
        }
    }
}
