package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.ai.BackendExecutionStatus
import com.bibin.visioneye.ai.BackendInitializationState
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.ExperimentalGpuDetectorSession
import com.bibin.visioneye.ai.InferenceBackend
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.TensorEquivalenceResult
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.CapturedInMemoryFrame
import com.bibin.visioneye.camera.FrameAnalysisDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

enum class BenchmarkLifecycleState {
    IDLE,
    PREPARING,
    WARMING_UP,
    MEASURING,
    RESTORING,
    COMPLETED,
    CANCELLED,
    ERROR
}

enum class BenchmarkKind(val displayName: String) {
    CONTROLLED_DETECTOR("Controlled Detector Benchmark"),
    AB_TENSOR_PACKING("A/B Tensor Preparation Benchmark"),
    SAME_FRAME_AB_VERIFICATION("Same-Frame Live A/B Verification"),
    LIVE_CAMERA("Live Camera Benchmark"),
    LIVE_THREAD_COMPARISON("Live 2T vs 4T Comparison"),
    SUSTAINED_THERMAL("Sustained Thermal Benchmark"),
    GPU_COMPATIBILITY_CHECK("GPU Compatibility Check"),
    CONTROLLED_CPU_VS_GPU("Controlled CPU vs GPU Comparison"),
    SAME_FRAME_CPU_VS_GPU("Same-Frame CPU vs GPU Verification"),
    LIVE_CPU_VS_GPU("Live Phone-Camera CPU vs GPU Comparison"),
    SUSTAINED_GPU_THERMAL("Sustained Experimental GPU Benchmark")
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
    val physicalCameraCaptureFps: Double? = null,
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

data class AbStrategyBenchmarkResult(
    val strategy: TensorPackingStrategy,
    val warmupIterations: Int,
    val measuredIterations: Int,
    val stageLatencies: StageLatencyReport,
    val detectionCountObserved: Int
)

data class AbTensorBenchmarkSummary(
    val sourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val threadCount: Int,
    val referenceResult: AbStrategyBenchmarkResult,
    val optimizedResult: AbStrategyBenchmarkResult,
    val tensorEquivalence: TensorEquivalenceResult?,
    val outputConsistency: OutputConsistencySummary?,
    val scratchMemoryBytes: Long,
    val sameFrameComparisonNote: String
)

data class SameFrameAbVerificationResult(
    val frameSourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val rotationDegrees: Int,
    val tensorEquivalence: TensorEquivalenceResult?,
    val referenceResult: DetectorTimedResult,
    val optimizedResult: DetectorTimedResult,
    val outputConsistency: OutputConsistencySummary,
    val verificationNote: String
)

data class LiveThreadLegSummary(
    val legIndex: Int,
    val threadCount: Int,
    val summary: LiveWindowBenchmarkSummary
)

data class LiveThreadComparisonSummary(
    val repeatsPerConfig: Int,
    val executionOrder: List<Int>,
    val schedulerTargetFpsConfigured: Double,
    val legs: List<LiveThreadLegSummary>,
    val twoThreadDetectorMeanMs: Double,
    val twoThreadCompletedFps: Double,
    val fourThreadDetectorMeanMs: Double,
    val fourThreadCompletedFps: Double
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
    val selectedLiveThreadCount: Int = 4,
    val liveComparisonRepeats: Int = 2,
    val schedulerMode: SchedulerBenchmarkMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS,
    val sustainedDurationSeconds: Int = 300,
    val startThermalSnapshot: DeviceThermalSnapshot? = null,
    val latestThermalSnapshot: DeviceThermalSnapshot? = null,
    val controlledResults: List<ThreadBenchmarkResult> = emptyList(),
    val abBenchmarkSummary: AbTensorBenchmarkSummary? = null,
    val sameFrameAbResult: SameFrameAbVerificationResult? = null,
    val liveSummary: LiveWindowBenchmarkSummary? = null,
    val liveThreadComparison: LiveThreadComparisonSummary? = null,
    val sustainedEarlyWindow: SustainedWindowSummary? = null,
    val sustainedLateWindow: SustainedWindowSummary? = null,
    val backendStatus: BackendExecutionStatus = BackendExecutionStatus(),
    val backendComparisonRepeats: Int = 1,
    val controlledBackendComparison: ControlledBackendComparisonSummary? = null,
    val sameFrameBackendVerification: SameFrameBackendVerificationResult? = null,
    val liveBackendComparison: LiveBackendComparisonSummary? = null,
    val sustainedGpuSummary: SustainedGpuBenchmarkSummary? = null,
    val lastCompletedReportText: String? = null
) {
    val isRunning: Boolean
        get() = lifecycleState == BenchmarkLifecycleState.PREPARING ||
            lifecycleState == BenchmarkLifecycleState.WARMING_UP ||
            lifecycleState == BenchmarkLifecycleState.MEASURING ||
            lifecycleState == BenchmarkLifecycleState.RESTORING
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
    private val singleFrameCapturer: (((Result<CapturedInMemoryFrame>) -> Unit) -> Unit)? = null,
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val availableProcessorsProvider: () -> Int = { Runtime.getRuntime().availableProcessors() },
    private val benchmarkExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionEye-BenchmarkRunner").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    },
    private val gpuSessionFactory: (() -> ExperimentalGpuDetectorSession)? = null
) {
    private val lock = Any()
    private val cancelRequested = AtomicBoolean(false)
    private val isBenchmarkRunning = AtomicBoolean(false)
    private val activeSampleListener = AtomicReference<((LiveInferenceSample) -> Unit)?>(null)
    private val gpuSessionRef = AtomicReference<ExperimentalGpuDetectorSession?>(null)

    private val defaultThreadOptions = computeAvailableThreadOptions(availableProcessorsProvider())
    private val _state = MutableStateFlow(
        BenchmarkUiState(
            detectorMetadata = objectDetector.runtimeMetadata(),
            availableThreadOptions = defaultThreadOptions,
            selectedCandidateThreads = defaultThreadOptions.toSet(),
            backendStatus = BackendExecutionStatus(
                requestedBackend = InferenceBackend.CPU,
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.READY,
                cpuThreadCount = objectDetector.config.numThreads
            )
        )
    )
    val state: StateFlow<BenchmarkUiState> = _state.asStateFlow()

    internal interface HostBridge {
        val objectDetector: ObjectDetector
        val yoloAnalyzer: YoloFrameAnalyzer
        val frameDispatcher: FrameAnalysisDispatcher
        fun obtainGpuSession(): ExperimentalGpuDetectorSession?
        fun isLiveCameraReady(): Boolean
        fun liveCameraSourceLabel(): String
        fun elapsedMs(): Long
        fun isCancelled(): Boolean
        fun captureThermal(): DeviceThermalSnapshot?
        fun createFixtureBitmap(): Bitmap
        fun requestSingleFrame(callback: (Result<CapturedInMemoryFrame>) -> Unit)
        fun updateProgress(
            state: BenchmarkLifecycleState,
            kind: BenchmarkKind,
            fraction: Float,
            label: String,
            message: String,
            startThermal: DeviceThermalSnapshot? = null
        )
        fun executeLiveWindow(
            kind: BenchmarkKind,
            warmupSeconds: Int,
            measuredSeconds: Int,
            schedulerMode: SchedulerBenchmarkMode,
            startThermal: DeviceThermalSnapshot?,
            progressOffset: Float,
            progressScale: Float,
            labelPrefix: String,
            earlyStopReasonProvider: ((Long, DeviceThermalSnapshot?) -> String?)? = null
        ): LiveWindowResult
        fun finalizeRun(
            kind: BenchmarkKind,
            outcome: TerminalOutcome,
            errorMessage: String?,
            statusMessage: String,
            progressLabel: String,
            progressFraction: Float,
            stateMutator: (BenchmarkUiState) -> BenchmarkUiState,
            restoreThreads: Boolean,
            productionThreads: Int,
            restoreScheduler: Boolean,
            originalTargetFps: Double,
            releaseExclusiveGate: Boolean,
            closeGpuSession: Boolean,
            ownedBitmap: Bitmap?
        )
    }

    private val gpuRunner by lazy {
        GpuBackendBenchmarkRunner(
            object : HostBridge {
                override val objectDetector: ObjectDetector get() = this@InferenceBenchmarkCoordinator.objectDetector
                override val yoloAnalyzer: YoloFrameAnalyzer get() = this@InferenceBenchmarkCoordinator.yoloAnalyzer
                override val frameDispatcher: FrameAnalysisDispatcher get() = this@InferenceBenchmarkCoordinator.frameDispatcher
                override fun obtainGpuSession(): ExperimentalGpuDetectorSession? {
                    val existing = gpuSessionRef.get()
                    if (existing != null) return existing
                    val created = gpuSessionFactory?.invoke() ?: return null
                    return if (gpuSessionRef.compareAndSet(null, created)) {
                        created
                    } else {
                        created.shutdown()
                        gpuSessionRef.get()
                    }
                }
                override fun isLiveCameraReady(): Boolean = this@InferenceBenchmarkCoordinator.isLiveCameraReady()
                override fun liveCameraSourceLabel(): String = liveCameraSourceLabelProvider()
                override fun elapsedMs(): Long = elapsedTimeProvider()
                override fun isCancelled(): Boolean = cancelRequested.get()
                override fun captureThermal(): DeviceThermalSnapshot? =
                    runCatching { thermalProvider.captureSnapshot() }.getOrNull()
                override fun createFixtureBitmap(): Bitmap = bitmapFactory()
                override fun requestSingleFrame(callback: (Result<CapturedInMemoryFrame>) -> Unit) {
                    val capturer = singleFrameCapturer ?: { cb -> frameDispatcher.requestSingleFrameCapture(cb) }
                    capturer(callback)
                }
                override fun updateProgress(
                    state: BenchmarkLifecycleState,
                    kind: BenchmarkKind,
                    fraction: Float,
                    label: String,
                    message: String,
                    startThermal: DeviceThermalSnapshot?
                ) {
                    this@InferenceBenchmarkCoordinator.updateProgress(state, kind, fraction, label, message, startThermal)
                }
                override fun executeLiveWindow(
                    kind: BenchmarkKind,
                    warmupSeconds: Int,
                    measuredSeconds: Int,
                    schedulerMode: SchedulerBenchmarkMode,
                    startThermal: DeviceThermalSnapshot?,
                    progressOffset: Float,
                    progressScale: Float,
                    labelPrefix: String,
                    earlyStopReasonProvider: ((Long, DeviceThermalSnapshot?) -> String?)?
                ): LiveWindowResult = executeLiveWindowMeasurement(
                    kind = kind,
                    warmupSeconds = warmupSeconds,
                    measuredSeconds = measuredSeconds,
                    schedulerMode = schedulerMode,
                    startThermal = startThermal,
                    progressOffset = progressOffset,
                    progressScale = progressScale,
                    labelPrefix = labelPrefix,
                    earlyStopReasonProvider = earlyStopReasonProvider
                )
                override fun finalizeRun(
                    kind: BenchmarkKind,
                    outcome: TerminalOutcome,
                    errorMessage: String?,
                    statusMessage: String,
                    progressLabel: String,
                    progressFraction: Float,
                    stateMutator: (BenchmarkUiState) -> BenchmarkUiState,
                    restoreThreads: Boolean,
                    productionThreads: Int,
                    restoreScheduler: Boolean,
                    originalTargetFps: Double,
                    releaseExclusiveGate: Boolean,
                    closeGpuSession: Boolean,
                    ownedBitmap: Bitmap?
                ) {
                    finalizeBenchmarkRun(
                        kind = kind,
                        outcome = outcome,
                        errorMessage = errorMessage,
                        statusMessage = statusMessage,
                        progressLabel = progressLabel,
                        progressFraction = progressFraction,
                        stateMutator = stateMutator,
                        restoreThreads = restoreThreads,
                        productionThreads = productionThreads,
                        restoreScheduler = restoreScheduler,
                        originalTargetFps = originalTargetFps,
                        releaseExclusiveGate = releaseExclusiveGate,
                        closeGpuSession = closeGpuSession,
                        ownedBitmap = ownedBitmap
                    )
                }
            }
        )
    }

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

    fun setLiveThreadCount(threadCount: Int) {
        val normalized = if (threadCount == 2) 2 else 4
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning) return
            _state.value = current.copy(selectedLiveThreadCount = normalized)
        }
    }

    fun setLiveComparisonRepeats(repeats: Int) {
        val normalized = repeats.coerceIn(1, 2)
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning) return
            _state.value = current.copy(liveComparisonRepeats = normalized)
        }
    }

    fun setBackendComparisonRepeats(repeats: Int) {
        val normalized = repeats.coerceIn(1, 2)
        synchronized(lock) {
            val current = _state.value
            if (current.isRunning) return
            _state.value = current.copy(backendComparisonRepeats = normalized)
        }
    }

    private fun tryBeginBenchmark(mutateState: (BenchmarkUiState) -> BenchmarkUiState): Boolean {
        synchronized(lock) {
            if (_state.value.isRunning || !isBenchmarkRunning.compareAndSet(false, true)) {
                return false
            }
            cancelRequested.set(false)
            _state.value = mutateState(_state.value)
            return true
        }
    }

    fun startControlledBenchmark(
        warmupIterations: Int = DEFAULT_CONTROLLED_WARMUP,
        measuredIterations: Int = DEFAULT_CONTROLLED_MEASURED,
        candidateThreads: List<Int>? = null
    ): Boolean {
        var threadsToRun: List<Int> = emptyList()
        val started = tryBeginBenchmark { current ->
            val prodThreads = objectDetector.config.numThreads
            val requested = (candidateThreads ?: current.selectedCandidateThreads.sorted())
                .filter { it in current.availableThreadOptions }
                .distinct()
                .ifEmpty { listOf(prodThreads) }
            threadsToRun = buildList {
                if (prodThreads in requested) add(prodThreads)
                for (t in requested) {
                    if (t != prodThreads) add(t)
                }
            }
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.CONTROLLED_DETECTOR,
                progressFraction = 0f,
                progressLabel = "Preparing controlled fixture...",
                statusMessage = "Initializing controlled benchmark (${threadsToRun.joinToString(", ")} threads)",
                errorMessage = null,
                controlledResults = emptyList()
            )
        }
        if (!started) return false

        benchmarkExecutor.execute {
            runControlledInternal(warmupIterations, measuredIterations, threadsToRun)
        }
        return true
    }

    fun startAbTensorBenchmark(
        warmupIterations: Int = DEFAULT_CONTROLLED_WARMUP,
        measuredIterations: Int = DEFAULT_CONTROLLED_MEASURED
    ): Boolean {
        val started = tryBeginBenchmark { current ->
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.AB_TENSOR_PACKING,
                progressFraction = 0f,
                progressLabel = "Preparing A/B tensor benchmark...",
                statusMessage = "Comparing original scalar vs optimized tensor preparation",
                errorMessage = null,
                abBenchmarkSummary = null
            )
        }
        if (!started) return false

        benchmarkExecutor.execute {
            runAbTensorInternal(
                warmupIterations = warmupIterations.coerceAtLeast(0),
                measuredIterations = measuredIterations.coerceAtLeast(1)
            )
        }
        return true
    }

    fun startSameFrameCameraAbComparison(): Boolean {
        val started = tryBeginBenchmark { current ->
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.SAME_FRAME_AB_VERIFICATION,
                progressFraction = 0f,
                progressLabel = "Waiting for 1 live camera frame...",
                statusMessage = "Capturing single in-memory frame for same-frame A/B verification",
                errorMessage = null,
                sameFrameAbResult = null
            )
        }
        if (!started) return false

        benchmarkExecutor.execute {
            runSameFrameAbInternal()
        }
        return true
    }

    fun startLiveBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int = DEFAULT_LIVE_MEASURED_SECONDS,
        threadCount: Int? = null
    ): Boolean {
        var schedMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS
        var targetThreads = objectDetector.config.numThreads
        val started = tryBeginBenchmark { current ->
            schedMode = current.schedulerMode
            targetThreads = threadCount ?: current.selectedLiveThreadCount
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.LIVE_CAMERA,
                progressFraction = 0f,
                progressLabel = "Checking live camera pipeline...",
                statusMessage = "Preparing live benchmark (${targetThreads}T, ${schedMode.displayName})",
                errorMessage = null,
                liveSummary = null
            )
        }
        if (!started) return false

        benchmarkExecutor.execute {
            runTimedPipelineBenchmark(
                kind = BenchmarkKind.LIVE_CAMERA,
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = measuredSeconds.coerceAtLeast(1),
                schedulerMode = schedMode,
                liveThreadCount = targetThreads
            )
        }
        return true
    }

    fun startLiveThreadComparisonBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int = 30,
        repeatsPerConfig: Int? = null
    ): Boolean {
        var schedMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS
        var repeats = 2
        val started = tryBeginBenchmark { current ->
            schedMode = current.schedulerMode
            repeats = (repeatsPerConfig ?: current.liveComparisonRepeats).coerceIn(1, 2)
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.LIVE_THREAD_COMPARISON,
                progressFraction = 0f,
                progressLabel = "Preparing 2T vs 4T live comparison...",
                statusMessage = "Preparing paired 2T/4T live comparison (${repeats}x, ${schedMode.displayName})",
                errorMessage = null,
                liveThreadComparison = null
            )
        }
        if (!started) return false

        benchmarkExecutor.execute {
            runLiveThreadComparisonInternal(
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = measuredSeconds.coerceAtLeast(1),
                schedulerMode = schedMode,
                repeatsPerConfig = repeats
            )
        }
        return true
    }

    fun startSustainedThermalBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int? = null
    ): Boolean {
        var schedMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS
        var durationSec = 300
        val started = tryBeginBenchmark { current ->
            schedMode = current.schedulerMode
            durationSec = (measuredSeconds ?: current.sustainedDurationSeconds).coerceAtLeast(2)
            current.copy(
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
        if (!started) return false

        benchmarkExecutor.execute {
            runTimedPipelineBenchmark(
                kind = BenchmarkKind.SUSTAINED_THERMAL,
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = durationSec,
                schedulerMode = schedMode,
                liveThreadCount = objectDetector.config.numThreads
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

    fun checkGpuCompatibility(): Boolean {
        val started = tryBeginBenchmark { current ->
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.GPU_COMPATIBILITY_CHECK,
                progressFraction = 0f,
                progressLabel = "Checking GPU compatibility...",
                statusMessage = "Querying TFLite GPU CompatibilityList",
                errorMessage = null
            )
        }
        if (!started) return false
        benchmarkExecutor.execute { gpuRunner.runCompatibilityCheck() }
        return true
    }

    fun startControlledBackendComparison(
        warmupIterations: Int = DEFAULT_CONTROLLED_WARMUP,
        measuredIterations: Int = DEFAULT_CONTROLLED_MEASURED,
        repeatsPerBackend: Int? = null
    ): Boolean {
        var repeats = 1
        val started = tryBeginBenchmark { current ->
            repeats = (repeatsPerBackend ?: current.backendComparisonRepeats).coerceIn(1, 2)
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.CONTROLLED_CPU_VS_GPU,
                progressFraction = 0f,
                progressLabel = "Preparing controlled CPU vs GPU...",
                statusMessage = "Initializing CPU 4T vs experimental GPU (${repeats}x)",
                errorMessage = null,
                controlledBackendComparison = null
            )
        }
        if (!started) return false
        benchmarkExecutor.execute {
            gpuRunner.runControlledComparison(
                warmupIterations = warmupIterations.coerceAtLeast(0),
                measuredIterations = measuredIterations.coerceAtLeast(1),
                repeatsPerBackend = repeats
            )
        }
        return true
    }

    fun startSameFrameBackendVerification(): Boolean {
        val started = tryBeginBenchmark { current ->
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.SAME_FRAME_CPU_VS_GPU,
                progressFraction = 0f,
                progressLabel = "Waiting for 1 live camera frame...",
                statusMessage = "Capturing single in-memory frame for CPU vs GPU verification",
                errorMessage = null,
                sameFrameBackendVerification = null
            )
        }
        if (!started) return false
        benchmarkExecutor.execute { gpuRunner.runSameFrameVerification() }
        return true
    }

    fun startLiveBackendComparison(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int = DEFAULT_LIVE_MEASURED_SECONDS,
        repeatsPerBackend: Int? = null
    ): Boolean {
        var schedMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS
        var repeats = 1
        val started = tryBeginBenchmark { current ->
            schedMode = current.schedulerMode
            repeats = (repeatsPerBackend ?: current.backendComparisonRepeats).coerceIn(1, 2)
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.LIVE_CPU_VS_GPU,
                progressFraction = 0f,
                progressLabel = "Preparing live CPU vs GPU comparison...",
                statusMessage = "Preparing live CPU 4T vs experimental GPU (${repeats}x, ${schedMode.displayName})",
                errorMessage = null,
                liveBackendComparison = null
            )
        }
        if (!started) return false
        benchmarkExecutor.execute {
            gpuRunner.runLiveComparison(
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = measuredSeconds.coerceAtLeast(1),
                schedulerMode = schedMode,
                repeatsPerBackend = repeats
            )
        }
        return true
    }

    fun startSustainedGpuBenchmark(
        warmupSeconds: Int = DEFAULT_LIVE_WARMUP_SECONDS,
        measuredSeconds: Int? = null
    ): Boolean {
        var schedMode = SchedulerBenchmarkMode.PRODUCTION_5_FPS
        var durationSec = 300
        val started = tryBeginBenchmark { current ->
            schedMode = current.schedulerMode
            durationSec = (measuredSeconds ?: current.sustainedDurationSeconds).coerceAtLeast(2)
            current.copy(
                lifecycleState = BenchmarkLifecycleState.PREPARING,
                activeKind = BenchmarkKind.SUSTAINED_GPU_THERMAL,
                progressFraction = 0f,
                progressLabel = "Preparing sustained GPU benchmark...",
                statusMessage = "Preparing sustained ${durationSec}s experimental GPU run (${schedMode.displayName})",
                errorMessage = null,
                sustainedGpuSummary = null
            )
        }
        if (!started) return false
        benchmarkExecutor.execute {
            gpuRunner.runSustainedGpu(
                warmupSeconds = warmupSeconds.coerceAtLeast(0),
                measuredSeconds = durationSec,
                schedulerMode = schedMode
            )
        }
        return true
    }

    fun shutdown() {
        cancelBenchmark("Benchmark coordinator shutting down")
        gpuSessionRef.getAndSet(null)?.shutdown()
        if (!benchmarkExecutor.isShutdown) {
            benchmarkExecutor.shutdownNow()
        }
    }

    internal enum class TerminalOutcome {
        COMPLETED,
        CANCELLED,
        ERROR
    }

    private fun runControlledInternal(
        warmupIterations: Int,
        measuredIterations: Int,
        threadsToRun: List<Int>
    ) {
        val productionThreads = objectDetector.config.numThreads
        var fixtureBitmap: Bitmap? = null
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
        var outcome = TerminalOutcome.ERROR
        var errorMessage: String? = "Benchmark did not complete"
        var statusMessage = "Controlled benchmark failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var threadsModified = false
        var exclusiveGateAcquired = false

        try {
            if (!objectDetector.initialize() && objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Object detector failed to initialize (${objectDetector.state.value.userStatusMessage})."
                return
            }

            if (!yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out waiting for active live inference to drain before controlled benchmark."
                return
            }
            exclusiveGateAcquired = true

            fixtureBitmap = bitmapFactory()
            val results = mutableListOf<ThreadBenchmarkResult>()
            var baselineDetections: List<Detection>? = null
            val totalStepsPerConfig = warmupIterations + measuredIterations
            val grandTotalSteps = (threadsToRun.size * totalStepsPerConfig).coerceAtLeast(1)
            var completedSteps = 0

            for (threads in threadsToRun) {
                if (cancelRequested.get()) {
                    outcome = TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "${BenchmarkKind.CONTROLLED_DETECTOR.displayName} cancelled; production configuration restored."
                    progressLabel = "Cancelled"
                    val partial = results.toList()
                    stateMutator = { it.copy(controlledResults = partial) }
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

                if (threads != objectDetector.activeThreadCount()) {
                    threadsModified = true
                }
                val configured = objectDetector.reconfigureThreadCount(threads)
                if (!configured || objectDetector.state.value !is DetectorState.Ready) {
                    errorMessage = "Failed to configure interpreter for $threads thread(s)."
                    return
                }
                val runtimeMeta = objectDetector.runtimeMetadata()
                val loopOutcome = executeControlledLoop(
                    kind = BenchmarkKind.CONTROLLED_DETECTOR,
                    bitmap = fixtureBitmap,
                    orientationDegrees = 0,
                    strategy = TensorPackingStrategy.OPTIMIZED_BULK,
                    warmupIterations = warmupIterations,
                    measuredIterations = measuredIterations,
                    labelPrefix = "$threads threads",
                    messagePrefix = "$threads thread(s)",
                    completedStepsStart = completedSteps,
                    grandTotalSteps = grandTotalSteps
                )
                completedSteps = loopOutcome.completedStepsEnd
                if (loopOutcome.cancelled) {
                    outcome = TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "${BenchmarkKind.CONTROLLED_DETECTOR.displayName} cancelled; production configuration restored."
                    progressLabel = "Cancelled"
                    val partial = results.toList()
                    stateMutator = { it.copy(controlledResults = partial) }
                    return
                }
                if (loopOutcome.errorMessage != null) {
                    errorMessage = loopOutcome.errorMessage
                    return
                }

                val sampleDetections = loopOutcome.sampleDetections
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
                        stageLatencies = loopOutcome.stageLatencies,
                        detectionCountObserved = sampleDetections.size,
                        consistencyAgainstBaseline = consistency
                    )
                )
            }

            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
            val sortedResults = results.sortedBy { it.threadCount }
            outcome = TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Completed (${sortedResults.size} thread configs)"
            statusMessage = "Controlled benchmark complete; production $productionThreads threads restored."
            stateMutator = { cur ->
                cur.copy(
                    controlledResults = sortedResults,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Controlled benchmark failed", t)
            outcome = TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Benchmark failed"
        } finally {
            finalizeBenchmarkRun(
                kind = BenchmarkKind.CONTROLLED_DETECTOR,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == TerminalOutcome.COMPLETED) 1f else _state.value.progressFraction,
                stateMutator = stateMutator,
                restoreThreads = threadsModified || (exclusiveGateAcquired && objectDetector.activeThreadCount() != productionThreads),
                productionThreads = productionThreads,
                restoreScheduler = false,
                originalTargetFps = frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                ownedBitmap = fixtureBitmap
            )
        }
    }

    private fun runAbTensorInternal(
        warmupIterations: Int,
        measuredIterations: Int
    ) {
        val productionThreads = objectDetector.config.numThreads
        var fixtureBitmap: Bitmap? = null
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
        var outcome = TerminalOutcome.ERROR
        var errorMessage: String? = "A/B tensor benchmark did not complete"
        var statusMessage = "A/B tensor benchmark failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false

        try {
            if (!objectDetector.initialize() && objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Object detector failed to initialize (${objectDetector.state.value.userStatusMessage})."
                return
            }
            if (!yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out waiting for active live inference to drain before A/B benchmark."
                return
            }
            exclusiveGateAcquired = true

            if (objectDetector.activeThreadCount() != productionThreads) {
                if (!objectDetector.reconfigureThreadCount(productionThreads)) {
                    errorMessage = "Failed to align detector to production $productionThreads threads for A/B benchmark."
                    return
                }
            }

            fixtureBitmap = bitmapFactory()
            val tensorEquivalence = yoloAnalyzer.compareTensorPreparation(fixtureBitmap, 0)
            val totalStepsPerStrategy = warmupIterations + measuredIterations
            val grandTotalSteps = (2 * totalStepsPerStrategy).coerceAtLeast(1)

            // Candidate A: Original scalar ByteBuffer.putFloat
            val refLoop = executeControlledLoop(
                kind = BenchmarkKind.AB_TENSOR_PACKING,
                bitmap = fixtureBitmap,
                orientationDegrees = 0,
                strategy = TensorPackingStrategy.REFERENCE_SCALAR,
                warmupIterations = warmupIterations,
                measuredIterations = measuredIterations,
                labelPrefix = "A (Original scalar)",
                messagePrefix = "Original scalar tensor prep ($productionThreads threads)",
                completedStepsStart = 0,
                grandTotalSteps = grandTotalSteps
            )
            if (refLoop.cancelled) {
                outcome = TerminalOutcome.CANCELLED
                errorMessage = null
                statusMessage = "${BenchmarkKind.AB_TENSOR_PACKING.displayName} cancelled."
                progressLabel = "Cancelled"
                return
            }
            if (refLoop.errorMessage != null) {
                errorMessage = refLoop.errorMessage
                return
            }

            // Candidate B: Optimized 1-pass LUT + FloatArray + bulk FloatBuffer
            val optLoop = executeControlledLoop(
                kind = BenchmarkKind.AB_TENSOR_PACKING,
                bitmap = fixtureBitmap,
                orientationDegrees = 0,
                strategy = TensorPackingStrategy.OPTIMIZED_BULK,
                warmupIterations = warmupIterations,
                measuredIterations = measuredIterations,
                labelPrefix = "B (Optimized bulk)",
                messagePrefix = "Optimized bulk tensor prep ($productionThreads threads)",
                completedStepsStart = refLoop.completedStepsEnd,
                grandTotalSteps = grandTotalSteps
            )
            if (optLoop.cancelled) {
                outcome = TerminalOutcome.CANCELLED
                errorMessage = null
                statusMessage = "${BenchmarkKind.AB_TENSOR_PACKING.displayName} cancelled."
                progressLabel = "Cancelled"
                return
            }
            if (optLoop.errorMessage != null) {
                errorMessage = optLoop.errorMessage
                return
            }

            val consistency = OutputConsistencyComparator.compare(
                baseline = refLoop.sampleDetections,
                candidate = optLoop.sampleDetections
            )
            val note = if (!consistency.hasNonEmptyDetections) {
                "Synthetic fixture produced 0 detections; tensor equivalence is verified bit-for-bit, " +
                    "but zero-detection output comparison is insufficient evidence of detection correctness. " +
                    "Use Same-Frame Live A/B Verification on a recognizable object."
            } else {
                "Controlled A/B compared identical frame, model, dimensions, and $productionThreads threads " +
                    "(single-fixture consistency only; does not validate overall model accuracy)."
            }

            val summary = AbTensorBenchmarkSummary(
                sourceLabel = "Controlled Synthetic Fixture",
                frameWidth = fixtureBitmap.width,
                frameHeight = fixtureBitmap.height,
                threadCount = productionThreads,
                referenceResult = AbStrategyBenchmarkResult(
                    strategy = TensorPackingStrategy.REFERENCE_SCALAR,
                    warmupIterations = warmupIterations,
                    measuredIterations = measuredIterations,
                    stageLatencies = refLoop.stageLatencies,
                    detectionCountObserved = refLoop.sampleDetections.size
                ),
                optimizedResult = AbStrategyBenchmarkResult(
                    strategy = TensorPackingStrategy.OPTIMIZED_BULK,
                    warmupIterations = warmupIterations,
                    measuredIterations = measuredIterations,
                    stageLatencies = optLoop.stageLatencies,
                    detectionCountObserved = optLoop.sampleDetections.size
                ),
                tensorEquivalence = tensorEquivalence,
                outputConsistency = consistency,
                scratchMemoryBytes = objectDetector.estimatedScratchMemoryBytes(),
                sameFrameComparisonNote = note
            )

            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
            outcome = TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "A/B comparison complete"
            statusMessage = "A/B tensor benchmark complete (${productionThreads}T)."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    abBenchmarkSummary = summary
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "A/B tensor benchmark failed", t)
            outcome = TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "A/B tensor benchmark failed"
        } finally {
            finalizeBenchmarkRun(
                kind = BenchmarkKind.AB_TENSOR_PACKING,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == TerminalOutcome.COMPLETED) 1f else _state.value.progressFraction,
                stateMutator = stateMutator,
                restoreThreads = objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = false,
                originalTargetFps = frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                ownedBitmap = fixtureBitmap
            )
        }
    }

    private fun runSameFrameAbInternal() {
        val productionThreads = objectDetector.config.numThreads
        var capturedBitmap: Bitmap? = null
        var outcome = TerminalOutcome.ERROR
        var errorMessage: String? = "Same-frame A/B verification did not complete"
        var statusMessage = "Same-frame A/B verification failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var exclusiveGateAcquired = false

        try {
            if (!isLiveCameraReady()) {
                errorMessage = "Start live Phone Camera preview before running same-frame A/B verification."
                return
            }
            if (!objectDetector.initialize() && objectDetector.state.value !is DetectorState.Ready) {
                errorMessage = "Object detector failed to initialize (${objectDetector.state.value.userStatusMessage})."
                return
            }

            val latch = CountDownLatch(1)
            val captureResultRef = AtomicReference<Result<CapturedInMemoryFrame>?>(null)
            val capturer = singleFrameCapturer ?: { cb -> frameDispatcher.requestSingleFrameCapture(cb) }
            capturer { res ->
                captureResultRef.set(res)
                latch.countDown()
            }

            val waitStart = elapsedTimeProvider()
            while (latch.count > 0L) {
                if (cancelRequested.get()) {
                    outcome = TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "Same-frame A/B verification cancelled."
                    progressLabel = "Cancelled"
                    return
                }
                if ((elapsedTimeProvider() - waitStart) >= SAME_FRAME_CAPTURE_TIMEOUT_MS) {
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

            if (!yoloAnalyzer.beginExclusiveDetectorBenchmark()) {
                errorMessage = "Timed out waiting for active live inference before same-frame A/B comparison."
                return
            }
            exclusiveGateAcquired = true

            updateProgress(
                state = BenchmarkLifecycleState.MEASURING,
                kind = BenchmarkKind.SAME_FRAME_AB_VERIFICATION,
                fraction = 0.5f,
                label = "Comparing reference vs optimized on captured frame...",
                message = "Running both tensor strategies on exact same ${capturedFrame.width}x${capturedFrame.height} frame"
            )

            val tensorEquiv = yoloAnalyzer.compareTensorPreparation(capturedBitmap, capturedFrame.rotationDegrees)
            val refRes = yoloAnalyzer.runControlledInferenceIteration(
                bitmap = capturedBitmap,
                orientationDegrees = capturedFrame.rotationDegrees,
                strategy = TensorPackingStrategy.REFERENCE_SCALAR
            )
            val optRes = yoloAnalyzer.runControlledInferenceIteration(
                bitmap = capturedBitmap,
                orientationDegrees = capturedFrame.rotationDegrees,
                strategy = TensorPackingStrategy.OPTIMIZED_BULK
            )
            val consistency = OutputConsistencyComparator.compare(
                baseline = refRes.detections,
                candidate = optRes.detections
            )
            val note = if (!consistency.hasNonEmptyDetections) {
                "Captured live frame yielded 0 detections for both strategies; point camera at a recognizable object (e.g. chair, bottle, person) to verify non-empty detection consistency."
            } else {
                "Verified on one exact in-memory camera frame (never saved or uploaded). Confirms single-frame numeric & detection consistency; does not validate overall real-world model accuracy."
            }

            val result = SameFrameAbVerificationResult(
                frameSourceLabel = liveCameraSourceLabelProvider(),
                frameWidth = capturedFrame.width,
                frameHeight = capturedFrame.height,
                rotationDegrees = capturedFrame.rotationDegrees,
                tensorEquivalence = tensorEquiv,
                referenceResult = refRes,
                optimizedResult = optRes,
                outputConsistency = consistency,
                verificationNote = note
            )

            outcome = TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Same-frame A/B verified (${consistency.baselineCount} vs ${consistency.candidateCount} dets)"
            statusMessage = "Same-frame A/B verification complete; in-memory frame released."
            stateMutator = { it.copy(sameFrameAbResult = result) }
        } catch (t: Throwable) {
            Log.e(TAG, "Same-frame A/B verification failed", t)
            outcome = TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Same-frame A/B verification failed"
        } finally {
            finalizeBenchmarkRun(
                kind = BenchmarkKind.SAME_FRAME_AB_VERIFICATION,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == TerminalOutcome.COMPLETED) 1f else _state.value.progressFraction,
                stateMutator = stateMutator,
                restoreThreads = objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = false,
                originalTargetFps = frameDispatcher.scheduler.targetFps,
                releaseExclusiveGate = exclusiveGateAcquired,
                ownedBitmap = capturedBitmap
            )
        }
    }

    private data class ControlledLoopOutcome(
        val stageLatencies: StageLatencyReport,
        val sampleDetections: List<Detection>,
        val completedStepsEnd: Int,
        val cancelled: Boolean = false,
        val errorMessage: String? = null
    )

    private fun executeControlledLoop(
        kind: BenchmarkKind,
        bitmap: Bitmap,
        orientationDegrees: Int,
        strategy: TensorPackingStrategy,
        warmupIterations: Int,
        measuredIterations: Int,
        labelPrefix: String,
        messagePrefix: String,
        completedStepsStart: Int,
        grandTotalSteps: Int
    ): ControlledLoopOutcome {
        var completedSteps = completedStepsStart
        var sampleDetections: List<Detection> = emptyList()

        for (w in 1..warmupIterations) {
            if (cancelRequested.get()) {
                return ControlledLoopOutcome(StageLatencyReport(), sampleDetections, completedSteps, cancelled = true)
            }
            val res = yoloAnalyzer.runControlledInferenceIteration(bitmap, orientationDegrees, strategy)
            if (w == 1) sampleDetections = res.detections
            completedSteps++
            updateProgress(
                state = BenchmarkLifecycleState.WARMING_UP,
                kind = kind,
                fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                label = "$labelPrefix · warm-up $w/$warmupIterations",
                message = "Warming up $messagePrefix (excluded from stats)"
            )
        }

        val accumulator = StageBenchmarkAccumulator()
        for (m in 1..measuredIterations) {
            if (cancelRequested.get()) {
                return ControlledLoopOutcome(accumulator.toStageSnapshots(), sampleDetections, completedSteps, cancelled = true)
            }
            val timed = yoloAnalyzer.runControlledInferenceIteration(bitmap, orientationDegrees, strategy)
            if (m == 1) sampleDetections = timed.detections
            if (objectDetector.state.value is DetectorState.InferenceError) {
                return ControlledLoopOutcome(
                    stageLatencies = accumulator.toStageSnapshots(),
                    sampleDetections = sampleDetections,
                    completedStepsEnd = completedSteps,
                    errorMessage = "Detector entered InferenceError during $labelPrefix run."
                )
            }
            accumulator.recordStages(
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
            completedSteps++
            if (m == 1 || m % 5 == 0 || m == measuredIterations) {
                updateProgress(
                    state = BenchmarkLifecycleState.MEASURING,
                    kind = kind,
                    fraction = completedSteps.toFloat() / grandTotalSteps.toFloat(),
                    label = "$labelPrefix · measured $m/$measuredIterations",
                    message = "Measuring steady-state $messagePrefix"
                )
            }
        }

        return ControlledLoopOutcome(
            stageLatencies = accumulator.toStageSnapshots(),
            sampleDetections = sampleDetections,
            completedStepsEnd = completedSteps
        )
    }

    private fun runTimedPipelineBenchmark(
        kind: BenchmarkKind,
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode,
        liveThreadCount: Int
    ) {
        val originalTargetFps = frameDispatcher.scheduler.targetFps
        val productionThreads = objectDetector.config.numThreads
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
        var outcome = TerminalOutcome.ERROR
        var errorMessage: String? = "${kind.displayName} did not complete"
        var statusMessage = "${kind.displayName} failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var threadsModified = false
        var schedulerModified = false

        try {
            if (!isLiveCameraReady() || !yoloAnalyzer.isGenerationActive()) {
                errorMessage = "Start live Phone Camera preview and enable Object Detection before running ${kind.displayName}."
                return
            }

            if (liveThreadCount != objectDetector.activeThreadCount()) {
                threadsModified = true
                if (!objectDetector.reconfigureThreadCount(liveThreadCount) ||
                    objectDetector.state.value !is DetectorState.Ready
                ) {
                    errorMessage = "Failed to configure live detector for $liveThreadCount thread(s)."
                    return
                }
            }

            schedulerModified = true
            frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            val windowResult = executeLiveWindowMeasurement(
                kind = kind,
                warmupSeconds = warmupSeconds,
                measuredSeconds = measuredSeconds,
                schedulerMode = schedulerMode,
                startThermal = startThermal,
                progressOffset = 0f,
                progressScale = 1f,
                labelPrefix = "${liveThreadCount}T"
            )
            if (windowResult.cancelled) {
                outcome = TerminalOutcome.CANCELLED
                errorMessage = null
                statusMessage = "${kind.displayName} cancelled; production configuration restored."
                progressLabel = "Cancelled"
                return
            }

            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
            outcome = TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Completed (${windowResult.liveSummary.completedFrames} frames measured)"
            statusMessage = "${kind.displayName} complete; production ${originalTargetFps} FPS / ${productionThreads}T restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    liveSummary = windowResult.liveSummary,
                    sustainedEarlyWindow = windowResult.earlySummary ?: cur.sustainedEarlyWindow,
                    sustainedLateWindow = windowResult.lateSummary ?: cur.sustainedLateWindow
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "${kind.displayName} failed", t)
            outcome = TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "${kind.displayName} failed"
        } finally {
            finalizeBenchmarkRun(
                kind = kind,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == TerminalOutcome.COMPLETED) 1f else _state.value.progressFraction,
                stateMutator = stateMutator,
                restoreThreads = threadsModified || objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = schedulerModified,
                originalTargetFps = originalTargetFps,
                releaseExclusiveGate = false,
                ownedBitmap = null
            )
        }
    }

    private fun runLiveThreadComparisonInternal(
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode,
        repeatsPerConfig: Int
    ) {
        val originalTargetFps = frameDispatcher.scheduler.targetFps
        val productionThreads = objectDetector.config.numThreads
        val startThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
        var outcome = TerminalOutcome.ERROR
        var errorMessage: String? = "Live 2T vs 4T comparison did not complete"
        var statusMessage = "Live 2T vs 4T comparison failed."
        var progressLabel = "Error"
        var stateMutator: (BenchmarkUiState) -> BenchmarkUiState = { it }
        var threadsModified = false
        var schedulerModified = false

        try {
            if (!isLiveCameraReady() || !yoloAnalyzer.isGenerationActive()) {
                errorMessage = "Start live Phone Camera preview and enable Object Detection before running live 2T vs 4T comparison."
                return
            }

            // Balanced alternating order (AB or ABBA) to reduce ordering and CPU frequency drift bias
            val executionOrder = if (repeatsPerConfig >= 2) {
                listOf(4, 2, 2, 4)
            } else {
                listOf(4, 2)
            }

            schedulerModified = true
            frameDispatcher.scheduler.targetFps = schedulerMode.targetFps

            val legs = mutableListOf<LiveThreadLegSummary>()
            val totalLegs = executionOrder.size.coerceAtLeast(1)

            for ((idx, threads) in executionOrder.withIndex()) {
                if (cancelRequested.get()) {
                    outcome = TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "${BenchmarkKind.LIVE_THREAD_COMPARISON.displayName} cancelled."
                    progressLabel = "Cancelled"
                    return
                }

                if (threads != objectDetector.activeThreadCount()) {
                    threadsModified = true
                }
                if (!objectDetector.reconfigureThreadCount(threads) ||
                    objectDetector.state.value !is DetectorState.Ready
                ) {
                    errorMessage = "Failed to configure live detector for $threads thread(s) on leg ${idx + 1}."
                    return
                }

                val legResult = executeLiveWindowMeasurement(
                    kind = BenchmarkKind.LIVE_THREAD_COMPARISON,
                    warmupSeconds = warmupSeconds,
                    measuredSeconds = measuredSeconds,
                    schedulerMode = schedulerMode,
                    startThermal = startThermal,
                    progressOffset = idx.toFloat() / totalLegs.toFloat(),
                    progressScale = 1f / totalLegs.toFloat(),
                    labelPrefix = "Leg ${idx + 1}/$totalLegs (${threads}T)"
                )
                if (legResult.cancelled) {
                    outcome = TerminalOutcome.CANCELLED
                    errorMessage = null
                    statusMessage = "${BenchmarkKind.LIVE_THREAD_COMPARISON.displayName} cancelled."
                    progressLabel = "Cancelled"
                    return
                }
                legs.add(
                    LiveThreadLegSummary(
                        legIndex = idx + 1,
                        threadCount = threads,
                        summary = legResult.liveSummary
                    )
                )
            }

            val twoLegs = legs.filter { it.threadCount == 2 }
            val fourLegs = legs.filter { it.threadCount == 4 }
            val comparison = LiveThreadComparisonSummary(
                repeatsPerConfig = repeatsPerConfig,
                executionOrder = executionOrder,
                schedulerTargetFpsConfigured = schedulerMode.targetFps,
                legs = legs,
                twoThreadDetectorMeanMs = twoLegs.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                twoThreadCompletedFps = twoLegs.map { it.summary.completedFps }.average().takeIf { !it.isNaN() } ?: 0.0,
                fourThreadDetectorMeanMs = fourLegs.map { it.summary.stageLatencies.detectorTotal.meanMs }.average().takeIf { !it.isNaN() } ?: 0.0,
                fourThreadCompletedFps = fourLegs.map { it.summary.completedFps }.average().takeIf { !it.isNaN() } ?: 0.0
            )

            val endThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
            outcome = TerminalOutcome.COMPLETED
            errorMessage = null
            progressLabel = "Completed (${legs.size} live legs)"
            statusMessage = "Live 2T vs 4T comparison complete; production ${originalTargetFps} FPS / ${productionThreads}T restored."
            stateMutator = { cur ->
                cur.copy(
                    startThermalSnapshot = startThermal,
                    latestThermalSnapshot = endThermal ?: cur.latestThermalSnapshot,
                    liveThreadComparison = comparison
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Live 2T vs 4T comparison failed", t)
            outcome = TerminalOutcome.ERROR
            errorMessage = t.localizedMessage ?: "Live 2T vs 4T comparison failed"
        } finally {
            finalizeBenchmarkRun(
                kind = BenchmarkKind.LIVE_THREAD_COMPARISON,
                outcome = outcome,
                errorMessage = errorMessage,
                statusMessage = statusMessage,
                progressLabel = progressLabel,
                progressFraction = if (outcome == TerminalOutcome.COMPLETED) 1f else _state.value.progressFraction,
                stateMutator = stateMutator,
                restoreThreads = threadsModified || objectDetector.activeThreadCount() != productionThreads,
                productionThreads = productionThreads,
                restoreScheduler = schedulerModified,
                originalTargetFps = originalTargetFps,
                releaseExclusiveGate = false,
                ownedBitmap = null
            )
        }
    }

    internal data class LiveWindowResult(
        val liveSummary: LiveWindowBenchmarkSummary,
        val earlySummary: SustainedWindowSummary? = null,
        val lateSummary: SustainedWindowSummary? = null,
        val cancelled: Boolean = false,
        val stoppedEarlyReason: String? = null
    )

    private fun executeLiveWindowMeasurement(
        kind: BenchmarkKind,
        warmupSeconds: Int,
        measuredSeconds: Int,
        schedulerMode: SchedulerBenchmarkMode,
        startThermal: DeviceThermalSnapshot?,
        progressOffset: Float,
        progressScale: Float,
        labelPrefix: String,
        earlyStopReasonProvider: ((Long, DeviceThermalSnapshot?) -> String?)? = null
    ): LiveWindowResult {
        val warmupMs = warmupSeconds * 1000L
        val measureMs = measuredSeconds * 1000L
        val isSustainedKind = kind == BenchmarkKind.SUSTAINED_THERMAL || kind == BenchmarkKind.SUSTAINED_GPU_THERMAL
        val earlyWindowDurationMs = if (isSustainedKind) {
            minOf(60_000L, measureMs / 2L).coerceAtLeast(1_000L)
        } else {
            0L
        }
        val lateWindowStartOffsetMs = if (isSustainedKind) {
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
                        if (isSustainedKind) {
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
        var stoppedEarlyReason: String? = null
        var measureStartDiag = if (!isWarmup) frameDispatcher.diagnostics.value else null
        if (!isWarmup) {
            measureStartElapsed = startElapsed
        }

        try {
            while (true) {
                if (cancelRequested.get()) {
                    synchronized(windowLock) { isMeasuring = false }
                    return LiveWindowResult(
                        liveSummary = LiveWindowBenchmarkSummary(
                            durationSeconds = 0.0,
                            warmupSeconds = warmupSeconds.toDouble(),
                            cameraSourceLabel = liveCameraSourceLabelProvider(),
                            resolutionLabel = "Cancelled",
                            schedulerTargetFpsConfigured = schedulerMode.targetFps,
                            bottleneckClassification = "CANCELLED",
                            receivedFrames = 0L,
                            admittedFrames = 0L,
                            completedFrames = 0L,
                            droppedFrames = 0L,
                            failedFrames = 0L,
                            receivedFps = 0.0,
                            admittedFps = 0.0,
                            completedFps = 0.0,
                            warmupExcludedSamples = warmupDiscarded,
                            stageLatencies = StageLatencyReport(),
                            freshnessLatencies = FreshnessLatencyReport(),
                            sensorFrameAgeSummary = LatencyDistributionSnapshot()
                        ),
                        cancelled = true
                    )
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

                if (earlyStopReasonProvider != null && !isWarmup) {
                    val currentFails = synchronized(windowLock) { failedCount }
                    val latestThermal = synchronized(lock) { _state.value.latestThermalSnapshot }
                    val earlyReason = earlyStopReasonProvider(currentFails, latestThermal)
                    if (earlyReason != null) {
                        stoppedEarlyReason = earlyReason
                        break
                    }
                }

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

                if (isSustainedKind &&
                    !isWarmup &&
                    earlyEndThermal == null &&
                    (now - measureStartElapsed) >= earlyWindowDurationMs
                ) {
                    earlyEndThermal = runCatching { thermalProvider.captureSnapshot() }.getOrNull()
                }

                val inWarmupNow = synchronized(windowLock) { isWarmup }
                val localProgress = if (totalMs > 0L) (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 1f
                val overallProgress = (progressOffset + localProgress * progressScale).coerceIn(0f, 1f)
                if (inWarmupNow) {
                    val remSec = ((warmupMs - elapsed) / 1000L).coerceAtLeast(0L)
                    updateProgress(
                        state = BenchmarkLifecycleState.WARMING_UP,
                        kind = kind,
                        fraction = overallProgress,
                        label = "$labelPrefix · warm-up (${remSec}s left, excluded)",
                        message = "Stabilizing live camera & detector before measurement",
                        startThermal = startThermal
                    )
                } else {
                    val remSec = ((totalMs - elapsed) / 1000L).coerceAtLeast(0L)
                    val curCompleted = synchronized(windowLock) { completedCount }
                    updateProgress(
                        state = BenchmarkLifecycleState.MEASURING,
                        kind = kind,
                        fraction = overallProgress,
                        label = "$labelPrefix · measuring (${remSec}s left) · $curCompleted frames",
                        message = "Recording live inference latencies & throughput",
                        startThermal = startThermal
                    )
                }

                sleepFn(POLL_STEP_MS)
            }
        } finally {
            yoloAnalyzer.onBenchmarkSample = null
            activeSampleListener.set(null)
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
        val analyzerDeliveredFrames = (measureEndDiag.receivedFrameCount - startDiag.receivedFrameCount).coerceAtLeast(0L)
        val analyzedFrames = (measureEndDiag.analyzedFrameCount - startDiag.analyzedFrameCount).coerceAtLeast(0L)
        val appSkippedFrames = (measureEndDiag.droppedOrSkippedFrameCount - startDiag.droppedOrSkippedFrameCount).coerceAtLeast(0L)
        val admittedFrames = maxOf(analyzedFrames, snapCompleted + snapFailed)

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
            physicalCameraCaptureFps = null,
            receivedFrames = analyzerDeliveredFrames,
            admittedFrames = admittedFrames,
            completedFrames = snapCompleted,
            droppedFrames = appSkippedFrames,
            failedFrames = snapFailed,
            receivedFps = analyzerDeliveredFrames.toDouble() / actualMeasureSec,
            admittedFps = admittedFrames.toDouble() / actualMeasureSec,
            completedFps = snapCompleted.toDouble() / actualMeasureSec,
            warmupExcludedSamples = snapWarmupDiscarded,
            stageLatencies = stages,
            freshnessLatencies = freshness,
            sensorFrameAgeSummary = sensorAgeRecorder.snapshot()
        )

        var earlySummary: SustainedWindowSummary? = null
        var lateSummary: SustainedWindowSummary? = null
        if (isSustainedKind) {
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

        return LiveWindowResult(
            liveSummary = liveSummary,
            earlySummary = earlySummary,
            lateSummary = lateSummary,
            stoppedEarlyReason = stoppedEarlyReason
        )
    }

    private fun finalizeBenchmarkRun(
        kind: BenchmarkKind,
        outcome: TerminalOutcome,
        errorMessage: String?,
        statusMessage: String,
        progressLabel: String,
        progressFraction: Float,
        stateMutator: (BenchmarkUiState) -> BenchmarkUiState,
        restoreThreads: Boolean,
        productionThreads: Int,
        restoreScheduler: Boolean,
        originalTargetFps: Double,
        releaseExclusiveGate: Boolean,
        closeGpuSession: Boolean = false,
        ownedBitmap: Bitmap?
    ) {
        synchronized(lock) {
            _state.value = _state.value.copy(
                lifecycleState = BenchmarkLifecycleState.RESTORING,
                activeKind = kind,
                progressLabel = "Restoring production configuration...",
                statusMessage = "Cleaning up and verifying production settings..."
            )
        }

        yoloAnalyzer.onBenchmarkSample = null
        activeSampleListener.set(null)
        frameDispatcher.cancelSingleFrameCapture()

        val restorationFailures = mutableListOf<String>()

        if (closeGpuSession) {
            val needGate = !releaseExclusiveGate && yoloAnalyzer.activeExperimentalBackend() != null
            var gateHeld = false
            if (needGate) {
                gateHeld = yoloAnalyzer.beginExclusiveDetectorBenchmark()
                if (!gateHeld) {
                    restorationFailures += "Timed out draining live GPU pass before restoration"
                }
            }
            yoloAnalyzer.setExperimentalBackendSession(null)
            val session = gpuSessionRef.get()
            if (session != null) {
                val closeResult = runCatching { session.closeSession() }
                if (closeResult.isFailure || closeResult.getOrNull() != true) {
                    restorationFailures += "Experimental GPU session close failed or timed out"
                }
            }
            if (gateHeld) {
                runCatching { yoloAnalyzer.endExclusiveDetectorBenchmark() }
            }
        }

        if (restoreScheduler) {
            val schedAttempt = runCatching {
                frameDispatcher.scheduler.targetFps = originalTargetFps
            }
            if (schedAttempt.isFailure) {
                restorationFailures += "Scheduler targetFps restoration threw: ${schedAttempt.exceptionOrNull()?.localizedMessage ?: "error"}"
            } else if (abs(frameDispatcher.scheduler.targetFps - originalTargetFps) > 1e-6) {
                restorationFailures += "Scheduler targetFps verification failed (expected=$originalTargetFps, actual=${frameDispatcher.scheduler.targetFps})"
            }
        }

        if (restoreThreads || (closeGpuSession && objectDetector.state.value !is DetectorState.Ready)) {
            if (objectDetector.state.value is DetectorState.InferenceError) {
                runCatching { objectDetector.recoverFromTransientError() }
            }
            val threadAttempt = runCatching {
                if (objectDetector.activeThreadCount() != productionThreads ||
                    objectDetector.state.value !is DetectorState.Ready
                ) {
                    objectDetector.reconfigureThreadCount(productionThreads)
                } else {
                    true
                }
            }
            if (threadAttempt.isFailure) {
                restorationFailures += "Interpreter thread restoration threw: ${threadAttempt.exceptionOrNull()?.localizedMessage ?: "error"}"
            } else if (threadAttempt.getOrNull() != true) {
                restorationFailures += "Interpreter thread restoration returned false for $productionThreads threads"
            } else if (objectDetector.activeThreadCount() != productionThreads) {
                restorationFailures += "Interpreter thread verification failed (expected=$productionThreads, actual=${objectDetector.activeThreadCount()})"
            } else if (objectDetector.state.value !is DetectorState.Ready) {
                restorationFailures += "Detector not Ready after thread restoration (state=${objectDetector.state.value.userStatusMessage})"
            }
        }

        if (releaseExclusiveGate) {
            runCatching { yoloAnalyzer.endExclusiveDetectorBenchmark() }
        }
        if (ownedBitmap != null) {
            runCatching {
                if (!ownedBitmap.isRecycled) {
                    ownedBitmap.recycle()
                }
            }
        }

        val restoredMeta = runCatching { objectDetector.runtimeMetadata() }.getOrNull()

        synchronized(lock) {
            val base0 = stateMutator(_state.value)
            val ensuredBackendStatus = if (closeGpuSession) {
                base0.backendStatus.copy(
                    requestedBackend = InferenceBackend.CPU,
                    activeBackend = InferenceBackend.CPU,
                    initState = if (restorationFailures.isEmpty()) BackendInitializationState.READY else BackendInitializationState.FAILED,
                    cpuThreadCount = objectDetector.activeThreadCount()
                )
            } else {
                base0.backendStatus
            }
            val base = base0.copy(
                activeKind = kind,
                detectorMetadata = restoredMeta ?: _state.value.detectorMetadata,
                backendStatus = ensuredBackendStatus
            )
            val finalState = if (restorationFailures.isNotEmpty()) {
                val combinedErr = listOfNotNull(
                    errorMessage,
                    "Configuration restoration failed: ${restorationFailures.joinToString("; ")}"
                ).joinToString(" | ")
                base.copy(
                    lifecycleState = BenchmarkLifecycleState.ERROR,
                    progressLabel = "Restoration failed",
                    statusMessage = "${kind.displayName} restoration failed.",
                    errorMessage = combinedErr
                )
            } else {
                when (outcome) {
                    TerminalOutcome.COMPLETED -> base.copy(
                        lifecycleState = BenchmarkLifecycleState.COMPLETED,
                        progressFraction = progressFraction.coerceIn(0f, 1f),
                        progressLabel = progressLabel,
                        statusMessage = statusMessage,
                        errorMessage = null
                    )
                    TerminalOutcome.CANCELLED -> base.copy(
                        lifecycleState = BenchmarkLifecycleState.CANCELLED,
                        progressLabel = progressLabel,
                        statusMessage = statusMessage
                    )
                    TerminalOutcome.ERROR -> base.copy(
                        lifecycleState = BenchmarkLifecycleState.ERROR,
                        progressLabel = progressLabel,
                        statusMessage = statusMessage,
                        errorMessage = errorMessage
                    )
                }
            }
            val report = buildStructuredReport(finalState)
            _state.value = finalState.copy(lastCompletedReportText = report)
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

    fun buildStructuredReport(snapshot: BenchmarkUiState = _state.value): String = buildString {
        val meta = snapshot.detectorMetadata ?: objectDetector.runtimeMetadata()
        val thermal = snapshot.latestThermalSnapshot ?: snapshot.startThermalSnapshot
        appendLine("=== VisionEye M1.3B Performance Benchmark Report ===")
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
        appendLine("Tensor Packing Strategy: ${meta.tensorPackingStrategy}")
        appendLine("Detector Scratch Memory: ${meta.scratchMemoryBytes} bytes (${fmt(meta.scratchMemoryBytes / (1024.0 * 1024.0))} MiB)")
        appendLine("Thresholds: confidence=${meta.confidenceThreshold}, nmsIoU=${meta.iouThreshold}, maxDetections=${meta.maxDetections}")
        appendLine("Active Production Thread Count: ${objectDetector.config.numThreads} (current=${meta.activeThreadCount})")
        appendLine("Runtime Execution Note: ${meta.runtimeExecutionNote}")
        appendLine("Last Init Duration: ${meta.initializationDurationMs?.let { "${fmt(it)} ms" } ?: "Unavailable"}")
        appendLine()

        appendLine("[A/B Tensor Preparation Benchmark]")
        val ab = snapshot.abBenchmarkSummary
        if (ab == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${ab.sourceLabel} (${ab.frameWidth}x${ab.frameHeight}) | Threads=${ab.threadCount}")
            appendLine("Scratch Memory Requirement: ${ab.scratchMemoryBytes} bytes (${fmt(ab.scratchMemoryBytes / (1024.0 * 1024.0))} MiB total detector scratch)")
            ab.tensorEquivalence?.let { eq ->
                appendLine(
                    "Raw Tensor Equivalence: elements=${eq.elementCount}, bitwiseEqual=${eq.isBitwiseEqual}, " +
                        "maxAbsDiff=${eq.maxAbsDiff}, mismatched=${eq.mismatchedElements}"
                )
            }
            appendLine("- Candidate A (${ab.referenceResult.strategy.name}): warmup=${ab.referenceResult.warmupIterations}, measured=${ab.referenceResult.measuredIterations}")
            appendLine("  tensorPrep: ${formatDist(ab.referenceResult.stageLatencies.tensorPrep)}")
            appendLine("  detectorTotal: ${formatDist(ab.referenceResult.stageLatencies.detectorTotal)}")
            appendLine("- Candidate B (${ab.optimizedResult.strategy.name}): warmup=${ab.optimizedResult.warmupIterations}, measured=${ab.optimizedResult.measuredIterations}")
            appendLine("  tensorPrep: ${formatDist(ab.optimizedResult.stageLatencies.tensorPrep)}")
            appendLine("    pixelExtraction: ${formatDist(ab.optimizedResult.stageLatencies.pixelExtraction)}")
            appendLine("    rgbNormalizeAndPack: ${formatDist(ab.optimizedResult.stageLatencies.rgbNormalizeAndPack)}")
            appendLine("    bulkBufferTransfer: ${formatDist(ab.optimizedResult.stageLatencies.bulkBufferTransfer)}")
            appendLine("    outputBufferPrep: ${formatDist(ab.optimizedResult.stageLatencies.outputBufferPrep)}")
            appendLine("  detectorTotal: ${formatDist(ab.optimizedResult.stageLatencies.detectorTotal)}")
            ab.outputConsistency?.let { cons ->
                appendLine(
                    "Detection Consistency: baseCount=${cons.baselineCount}, candCount=${cons.candidateCount}, " +
                        "classOverlap=${fmt(cons.classOverlapRatio * 100)}%, meanIoU=${fmt(cons.meanMatchedIoU)}, " +
                        "maxConfDiff=${fmt(cons.maxConfidenceDiff.toDouble())}, withinTol=${cons.withinTolerance}"
                )
                appendLine("Consistency Note: ${cons.evidenceNote}")
            }
            appendLine("Note: ${ab.sameFrameComparisonNote}")
        }
        appendLine()

        appendLine("[Same-Frame Live Camera A/B Verification]")
        val sameFrame = snapshot.sameFrameAbResult
        if (sameFrame == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${sameFrame.frameSourceLabel} (${sameFrame.frameWidth}x${sameFrame.frameHeight}, rot=${sameFrame.rotationDegrees})")
            sameFrame.tensorEquivalence?.let { eq ->
                appendLine(
                    "Raw Input Tensor: elements=${eq.elementCount}, bitwiseEqual=${eq.isBitwiseEqual}, " +
                        "maxAbsDiff=${eq.maxAbsDiff}, mismatched=${eq.mismatchedElements}"
                )
            }
            appendLine(
                "Detection Outputs: refCount=${sameFrame.outputConsistency.baselineCount} (classes=${sameFrame.outputConsistency.baselineClassIds}), " +
                    "optCount=${sameFrame.outputConsistency.candidateCount} (classes=${sameFrame.outputConsistency.candidateClassIds})"
            )
            appendLine(
                "Consistency: classOverlap=${fmt(sameFrame.outputConsistency.classOverlapRatio * 100)}%, " +
                    "meanIoU=${fmt(sameFrame.outputConsistency.meanMatchedIoU)}, " +
                    "maxConfDiff=${fmt(sameFrame.outputConsistency.maxConfidenceDiff.toDouble())}, " +
                    "withinTol=${sameFrame.outputConsistency.withinTolerance}"
            )
            appendLine("Reference tensorPrep=${fmt(sameFrame.referenceResult.tensorPrepNs / 1_000_000.0)}ms | Optimized tensorPrep=${fmt(sameFrame.optimizedResult.tensorPrepNs / 1_000_000.0)}ms")
            appendLine("Note: ${sameFrame.verificationNote}")
        }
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
                    if (!cons.hasNonEmptyDetections) {
                        appendLine("  consistencyWarning: ${cons.evidenceNote}")
                    }
                }
            }
        }
        appendLine()

        appendLine("[Live Phone-Camera Benchmark]")
        val live = snapshot.liveSummary
        if (live == null) {
            appendLine("Not run.")
        } else {
            appendLiveSummaryLines(live)
        }
        appendLine()

        appendLine("[Live 2T vs 4T Thread Comparison]")
        val liveCmp = snapshot.liveThreadComparison
        if (liveCmp == null) {
            appendLine("Not run.")
        } else {
            appendLine("Order: ${liveCmp.executionOrder.joinToString(" -> ")} (repeats=${liveCmp.repeatsPerConfig}, scheduler=${if (liveCmp.schedulerTargetFpsConfigured > 0.0) "${liveCmp.schedulerTargetFpsConfigured} FPS" else "Unthrottled"})")
            appendLine("Summary: 2T meanDetector=${fmt(liveCmp.twoThreadDetectorMeanMs)}ms (${fmt1(liveCmp.twoThreadCompletedFps)} FPS) | 4T meanDetector=${fmt(liveCmp.fourThreadDetectorMeanMs)}ms (${fmt1(liveCmp.fourThreadCompletedFps)} FPS)")
            for (leg in liveCmp.legs) {
                appendLine("- Leg #${leg.legIndex} (${leg.threadCount}T): completed=${leg.summary.completedFrames} (${fmt1(leg.summary.completedFps)} FPS), detectorTotal=${formatDist(leg.summary.stageLatencies.detectorTotal)}, interpreter=${formatDist(leg.summary.stageLatencies.interpreter)}")
            }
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
        appendLine()
        append(BackendComparisonHelper.formatBackendReportSection(snapshot))
    }

    private fun StringBuilder.appendLiveSummaryLines(live: LiveWindowBenchmarkSummary) {
        appendLine("Source: ${live.cameraSourceLabel} | Resolution: ${live.resolutionLabel}")
        appendLine("Warm-up: ${fmt1(live.warmupSeconds)}s (${live.warmupExcludedSamples} samples excluded) | Measured: ${fmt1(live.durationSeconds)}s")
        appendLine("Scheduler Target: ${if (live.schedulerTargetFpsConfigured > 0.0) "${live.schedulerTargetFpsConfigured} FPS" else "Unthrottled"}")
        appendLine("Regime: ${live.bottleneckClassification}")
        appendLine("Physical-camera capture FPS: Unavailable (CameraX STRATEGY_KEEP_ONLY_LATEST delivers only 1 latest frame per completed analyzer pass)")
        appendLine(
            "Counts: analyzerDelivered=${live.receivedFrames}, schedulerAdmitted=${live.admittedFrames}, " +
                "completedInference=${live.completedFrames}, appSkipped=${live.droppedFrames}, failed=${live.failedFrames}"
        )
        appendLine(
            "Rates: analyzerDeliveredFps=${fmt1(live.receivedFps)}, schedulerAdmittedFps=${fmt1(live.admittedFps)}, " +
                "completedInferenceFps=${fmt1(live.completedFps)}"
        )
        appendLine("Note: appSkipped excludes frames overwritten upstream by CameraX STRATEGY_KEEP_ONLY_LATEST.")
        appendLine("Stage Latencies (ms; p50/p90/p95 computed over bounded rolling window):")
        appendLine("  imageConversion: ${formatDist(live.stageLatencies.conversion)}")
        appendLine("  rotationPreprocess: ${formatDist(live.stageLatencies.rotationPreprocess)}")
        appendLine("  tensorPrep: ${formatDist(live.stageLatencies.tensorPrep)}")
        if (live.stageLatencies.pixelExtraction.sampleCount > 0) {
            appendLine("    pixelExtraction: ${formatDist(live.stageLatencies.pixelExtraction)}")
            appendLine("    rgbNormalizeAndPack: ${formatDist(live.stageLatencies.rgbNormalizeAndPack)}")
            appendLine("    bulkBufferTransfer: ${formatDist(live.stageLatencies.bulkBufferTransfer)}")
            appendLine("    outputBufferPrep: ${formatDist(live.stageLatencies.outputBufferPrep)}")
        }
        appendLine("  interpreter: ${formatDist(live.stageLatencies.interpreter)}")
        appendLine("  decode: ${formatDist(live.stageLatencies.decode)}")
        appendLine("  nms: ${formatDist(live.stageLatencies.nms)}")
        appendLine("  detectorTotal: ${formatDist(live.stageLatencies.detectorTotal)}")
        appendLine("  decisionEngine: ${formatDist(live.stageLatencies.decisionEngine)}")
        appendLine("  speechSubmission (queue/arbitrator overhead only; excludes TTS audio playback): ${formatDist(live.stageLatencies.speechSubmission)}")
        appendLine("  totalFrameProcessing: ${formatDist(live.stageLatencies.totalFrameProcessing)}")
        appendLine("Host-Monotonic Freshness (ms, from analyzer arrival; distinct from sensor acquisition age and TTS playback):")
        appendLine("  arrivalToAdmission: ${formatDist(live.freshnessLatencies.arrivalToAdmissionMs)}")
        appendLine("  analysisStartToCompletion: ${formatDist(live.freshnessLatencies.analysisStartToCompletionMs)}")
        appendLine("  arrivalToInferenceCompletion: ${formatDist(live.freshnessLatencies.arrivalToInferenceCompletionMs)}")
        appendLine("  arrivalToPublication: ${formatDist(live.freshnessLatencies.arrivalToPublicationMs)}")
        appendLine(
            "  sensorFrameAge: ${if (live.sensorFrameAgeSummary.sampleCount > 0) formatDist(live.sensorFrameAgeSummary) else "Unavailable"}"
        )
    }

    private fun formatDist(dist: LatencyDistributionSnapshot): String {
        if (dist.sampleCount == 0) return "Unavailable (n=0)"
        return "n=${dist.sampleCount} (rollingWindow=${dist.windowSampleCount}) min=${fmt(dist.minMs)} mean=${fmt(dist.meanMs)} " +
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
        private const val SAME_FRAME_CAPTURE_TIMEOUT_MS = 5_000L

        fun computeAvailableThreadOptions(availableProcessors: Int): List<Int> {
            val maxCores = availableProcessors.coerceAtLeast(1)
            val candidates = listOf(1, 2, 4, 6, 8).filter { it <= maxCores }
            return candidates.ifEmpty { listOf(1) }
        }
    }
}
