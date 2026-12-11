package com.bibin.visioneye.camera

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.camera.frame.CameraFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * In-memory single-frame snapshot captured on explicit developer request for same-frame A/B
 * tensor verification. Callers must recycle [bitmap] immediately after comparison and never
 * persist or upload it.
 */
data class CapturedInMemoryFrame(
    val bitmap: Bitmap,
    val rotationDegrees: Int,
    val width: Int,
    val height: Int,
    val capturedAtElapsedMs: Long
)

/**
 * Diagnostic metrics captured for the camera frame pipeline.
 *
 * Note on CameraX backpressure (`STRATEGY_KEEP_ONLY_LATEST`):
 * - [receivedFrameCount] and [receivedFps] measure **analyzer-delivered** frames reaching
 *   [FrameAnalysisDispatcher.analyze] after CameraX drops/overwrites intermediate frames while
 *   the analysis executor is busy; they do NOT measure raw physical sensor capture FPS.
 * - [droppedOrSkippedFrameCount] counts **application-observed** frames skipped by
 *   [FrameScheduler] (`receivedFrameCount - analyzedFrameCount`), not upstream CameraX drops.
 */
data class FrameAnalysisDiagnostics(
    val timestampMs: Long = 0L,
    val lastFrameElapsedMs: Long = 0L,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val analyzedFrameCount: Long = 0L,
    val approximateFps: Double = 0.0,
    val receivedFrameCount: Long = 0L,
    val droppedOrSkippedFrameCount: Long = 0L,
    val receivedFps: Double = 0.0,
    val processedInferenceFps: Double = approximateFps,
    val lastProcessingDurationMs: Long = 0L,
    val frameAgeMs: Long? = null
)

/**
 * Interface for consuming raw camera frames for AI inference.
 *
 * Frame processing runs on a dedicated background analysis executor so the UI thread is never blocked.
 */
fun interface FrameAnalyzer {
    /**
     * Called on a background executor when a scheduled camera frame is available.
     *
     * @param imageProxy The raw CameraX image buffer. Do NOT manually close
     *                   this instance; [FrameAnalysisDispatcher] automatically
     *                   closes it in a finally block to prevent buffer starvation.
     */
    fun analyze(imageProxy: ImageProxy)
}

/**
 * Source-independent interface for consuming [CameraFrame] instances (CameraX or Direct UVC)
 * on a background analysis executor.
 */
fun interface CommonFrameAnalyzer {
    fun analyzeFrame(frame: CameraFrame)
}

/**
 * Generation-aware [CommonFrameAnalyzer] used by [FrameAnalysisDispatcher] so CameraX frames
 * capture the active analysis generation at admission time and pass it through the same
 * atomic commit boundary as Direct UVC frames.
 */
interface GenerationAwareFrameAnalyzer : CommonFrameAnalyzer {
    fun analyzeFrameWithGeneration(
        frame: CameraFrame,
        capturedGeneration: Long
    ): com.bibin.visioneye.camera.frame.FrameProcessingTimings
}

/**
 * Central CameraX [ImageAnalysis.Analyzer] that measures incoming camera frame delivery,
 * throttles downstream work via [FrameScheduler], delegates admitted frames to registered
 * [FrameAnalyzer]s, and safely closes every [ImageProxy] in a finally block.
 */
class FrameAnalysisDispatcher(
    val scheduler: FrameScheduler = FrameScheduler(targetFps = 5.0),
    var activeGenerationProvider: (() -> Long)? = null
) : ImageAnalysis.Analyzer {

    private val analyzers = CopyOnWriteArrayList<FrameAnalyzer>()

    private val _diagnostics = MutableStateFlow(FrameAnalysisDiagnostics())
    val diagnostics: StateFlow<FrameAnalysisDiagnostics> = _diagnostics.asStateFlow()

    private val frameCount = AtomicLong(0L)
    private val receivedCount = AtomicLong(0L)
    @Volatile
    private var lastAnalyzedTimeMs: Long = 0L
    @Volatile
    private var lastReceivedTimeMs: Long = 0L
    @Volatile
    private var currentEstimatedFps: Double = 0.0
    @Volatile
    private var currentReceivedFps: Double = 0.0
    @Volatile
    private var lastDurationMs: Long = 0L

    @Volatile
    var onFirstFrameReceivedListener: (() -> Unit)? = null

    private val pendingSingleFrameCapture = AtomicReference<((Result<CapturedInMemoryFrame>) -> Unit)?>(null)

    /**
     * Requests an in-memory copy of the next analyzer-delivered frame for developer-only
     * same-frame A/B verification. Never saves or uploads the frame.
     */
    fun requestSingleFrameCapture(onCaptured: (Result<CapturedInMemoryFrame>) -> Unit) {
        pendingSingleFrameCapture.set(onCaptured)
    }

    fun cancelSingleFrameCapture() {
        pendingSingleFrameCapture.set(null)
    }

    fun addAnalyzer(analyzer: FrameAnalyzer) {
        analyzers.addIfAbsent(analyzer)
    }

    fun removeAnalyzer(analyzer: FrameAnalyzer) {
        analyzers.remove(analyzer)
    }

    fun clearAnalyzers() {
        analyzers.clear()
    }

    fun resetDiagnostics() {
        frameCount.set(0L)
        receivedCount.set(0L)
        lastAnalyzedTimeMs = 0L
        lastReceivedTimeMs = 0L
        currentEstimatedFps = 0.0
        currentReceivedFps = 0.0
        lastDurationMs = 0L
        _diagnostics.value = FrameAnalysisDiagnostics()
    }

    override fun analyze(imageProxy: ImageProxy) {
        val arrivalElapsedMs = SystemClock.elapsedRealtime()
        try {
            val now = SystemClock.uptimeMillis()
            val width = imageProxy.width
            val height = imageProxy.height
            val totalReceived = receivedCount.incrementAndGet()
            updateReceivedFps(now)
            val frameAge = computeReliableFrameAgeMs(imageProxy.imageInfo.timestamp)

            if (totalReceived == 1L) {
                try {
                    onFirstFrameReceivedListener?.invoke()
                } catch (t: Throwable) {
                    Log.w(TAG, "onFirstFrameReceivedListener failed", t)
                }
            }

            pendingSingleFrameCapture.getAndSet(null)?.let { captureCallback ->
                try {
                    val bitmap = imageProxy.toBitmap()
                    captureCallback(
                        Result.success(
                            CapturedInMemoryFrame(
                                bitmap = bitmap,
                                rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                                width = width,
                                height = height,
                                capturedAtElapsedMs = arrivalElapsedMs
                            )
                        )
                    )
                } catch (t: Throwable) {
                    captureCallback(Result.failure(t))
                }
            }

            if (scheduler.shouldProcess(now)) {
                val processingStart = SystemClock.uptimeMillis()
                val admittedGeneration = activeGenerationProvider?.invoke() ?: 0L
                try {
                    if (analyzers.isNotEmpty()) {
                        for (analyzer in analyzers) {
                            try {
                                if (analyzer is GenerationAwareFrameAnalyzer) {
                                    val frame = com.bibin.visioneye.camera.frame.CameraXFrameAdapter(
                                        imageProxy = imageProxy,
                                        sessionId = admittedGeneration,
                                        arrivalElapsedMs = arrivalElapsedMs,
                                        closeProxyOnRelease = false
                                    )
                                    try {
                                        analyzer.analyzeFrameWithGeneration(frame, admittedGeneration)
                                    } finally {
                                        frame.release()
                                    }
                                } else {
                                    analyzer.analyze(imageProxy)
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Frame analyzer threw an exception during processing", t)
                            }
                        }
                    }
                    lastDurationMs = (SystemClock.uptimeMillis() - processingStart).coerceAtLeast(0L)
                    recordProcessedDiagnostics(width, height, now, arrivalElapsedMs, totalReceived, frameAge)
                } finally {
                    scheduler.onAnalysisComplete()
                }
            } else {
                publishSkippedDiagnostics(width, height, now, arrivalElapsedMs, totalReceived, frameAge)
            }
        } finally {
            // CRITICAL: Guaranteed closure on ALL execution paths (scheduled, skipped, or failed)
            imageProxy.close()
        }
    }

    private fun updateReceivedFps(currentTimeMs: Long) {
        val prev = lastReceivedTimeMs
        if (prev > 0L) {
            val dtSeconds = (currentTimeMs - prev) / 1000.0
            if (dtSeconds > 0.0) {
                val instant = 1.0 / dtSeconds
                currentReceivedFps = if (currentReceivedFps == 0.0) {
                    instant
                } else {
                    0.25 * instant + 0.75 * currentReceivedFps
                }
            }
        }
        lastReceivedTimeMs = currentTimeMs
    }

    private fun computeReliableFrameAgeMs(frameTimestampNs: Long): Long? {
        if (frameTimestampNs <= 0L) return null
        val ageMs = (SystemClock.elapsedRealtimeNanos() - frameTimestampNs) / 1_000_000L
        return if (ageMs in 0L..10_000L) ageMs else null
    }

    private fun recordProcessedDiagnostics(
        width: Int,
        height: Int,
        currentTimeMs: Long,
        arrivalElapsedMs: Long,
        totalReceived: Long,
        frameAgeMs: Long?
    ) {
        val totalAnalyzed = frameCount.incrementAndGet()

        if (lastAnalyzedTimeMs > 0L) {
            val dtSeconds = (currentTimeMs - lastAnalyzedTimeMs) / 1000.0
            if (dtSeconds > 0.0) {
                val instantFps = 1.0 / dtSeconds
                currentEstimatedFps = if (currentEstimatedFps == 0.0) {
                    instantFps
                } else {
                    0.25 * instantFps + 0.75 * currentEstimatedFps
                }
            }
        }
        lastAnalyzedTimeMs = currentTimeMs

        val dropped = (totalReceived - totalAnalyzed).coerceAtLeast(0L)
        _diagnostics.value = FrameAnalysisDiagnostics(
            timestampMs = currentTimeMs,
            lastFrameElapsedMs = arrivalElapsedMs,
            imageWidth = width,
            imageHeight = height,
            analyzedFrameCount = totalAnalyzed,
            approximateFps = currentEstimatedFps,
            receivedFrameCount = totalReceived,
            droppedOrSkippedFrameCount = dropped,
            receivedFps = currentReceivedFps,
            processedInferenceFps = currentEstimatedFps,
            lastProcessingDurationMs = lastDurationMs,
            frameAgeMs = frameAgeMs
        )
    }

    private fun publishSkippedDiagnostics(
        width: Int,
        height: Int,
        currentTimeMs: Long,
        arrivalElapsedMs: Long,
        totalReceived: Long,
        frameAgeMs: Long?
    ) {
        val totalAnalyzed = frameCount.get()
        val dropped = (totalReceived - totalAnalyzed).coerceAtLeast(0L)
        _diagnostics.value = _diagnostics.value.copy(
            timestampMs = currentTimeMs,
            lastFrameElapsedMs = arrivalElapsedMs,
            imageWidth = width,
            imageHeight = height,
            receivedFrameCount = totalReceived,
            droppedOrSkippedFrameCount = dropped,
            receivedFps = currentReceivedFps,
            frameAgeMs = frameAgeMs
        )
    }

    companion object {
        private const val TAG = "FrameDispatcher"
    }
}
