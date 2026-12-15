package com.bibin.visioneye.camera

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.camera.frame.CameraXFrameAdapter
import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.frame.VisionFrameAnalyzer
import com.bibin.visioneye.camera.frame.VisionFrameSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Diagnostic metrics captured for the camera frame pipeline.
 *
 * Separates camera frame delivery rate ([receivedFps], [receivedFrameCount]) from
 * downstream throttled inference execution ([processedInferenceFps], [analyzedFrameCount]).
 */
data class FrameAnalysisDiagnostics(
    val timestampMs: Long = 0L,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val analyzedFrameCount: Long = 0L,
    val approximateFps: Double = 0.0,
    val receivedFrameCount: Long = 0L,
    val droppedOrSkippedFrameCount: Long = 0L,
    val receivedFps: Double = 0.0,
    val processedInferenceFps: Double = approximateFps,
    val lastProcessingDurationMs: Long = 0L,
    val frameAgeMs: Long? = null,
    val source: VisionFrameSource? = null,
    val sourceId: String? = null,
    val lastValidFrameTimestampMs: Long = 0L
)

/**
 * Legacy CameraX-coupled interface for consuming raw camera frames.
 *
 * Retained temporarily for unmigrated coordinators (`ReadCoordinator`, `CurrencyCoordinator`,
 * `PeopleCoordinator`, `EnrollmentCoordinator`). New consumers should implement [VisionFrameAnalyzer].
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
 * Central frame dispatcher supporting both source-independent [VisionFrameAnalyzer]s and
 * legacy CameraX [FrameAnalyzer]s.
 *
 * Measures incoming frame delivery, throttles downstream inference via [FrameScheduler],
 * adapts CameraX [ImageProxy] via [CameraXFrameAdapter] only when a frame is admitted for
 * a [VisionFrameAnalyzer], and guarantees each underlying frame/ImageProxy is released once.
 */
class FrameAnalysisDispatcher(
    val scheduler: FrameScheduler = FrameScheduler(targetFps = 5.0)
) : ImageAnalysis.Analyzer {

    private val visionAnalyzers = CopyOnWriteArrayList<VisionFrameAnalyzer>()
    private val analyzers = CopyOnWriteArrayList<FrameAnalyzer>()

    private val _diagnostics = MutableStateFlow(FrameAnalysisDiagnostics())
    val diagnostics: StateFlow<FrameAnalysisDiagnostics> = _diagnostics.asStateFlow()

    private val frameCount = AtomicLong(0L)
    private val receivedCount = AtomicLong(0L)
    @Volatile
    private var currentSource: VisionFrameSource = VisionFrameSource.CAMERAX_BACK
    @Volatile
    private var currentSourceId: String? = null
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

    fun setActiveSource(source: VisionFrameSource, sourceId: String? = null) {
        currentSource = source
        currentSourceId = sourceId
    }

    fun addVisionAnalyzer(analyzer: VisionFrameAnalyzer) {
        visionAnalyzers.addIfAbsent(analyzer)
    }

    fun removeVisionAnalyzer(analyzer: VisionFrameAnalyzer) {
        visionAnalyzers.remove(analyzer)
    }

    fun addAnalyzer(analyzer: FrameAnalyzer) {
        analyzers.addIfAbsent(analyzer)
    }

    fun removeAnalyzer(analyzer: FrameAnalyzer) {
        analyzers.remove(analyzer)
    }

    fun clearAnalyzers() {
        visionAnalyzers.clear()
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

    /**
     * Source-independent entry point for dispatching a [VisionFrame] (e.g. future UVC streams).
     * Always releases [frame] before returning.
     */
    fun dispatchFrame(frame: VisionFrame) {
        try {
            if (frame.isReleased) {
                Log.w(TAG, "Ignoring already-released VisionFrame in dispatchFrame")
                return
            }
            setActiveSource(frame.source, frame.sourceId)
            dispatchWithScheduler(
                width = frame.width,
                height = frame.height,
                frameTimestampNs = frame.timestampNs
            ) {
                for (analyzer in visionAnalyzers) {
                    try {
                        analyzer.analyze(frame)
                    } catch (t: Throwable) {
                        Log.e(TAG, "VisionFrame analyzer threw an exception during processing", t)
                    }
                }
            }
        } finally {
            frame.close()
        }
    }

    override fun analyze(imageProxy: ImageProxy) {
        var imageProxyClosedByFrame = false
        try {
            dispatchWithScheduler(
                width = imageProxy.width,
                height = imageProxy.height,
                frameTimestampNs = imageProxy.imageInfo.timestamp
            ) {
                val hasVision = visionAnalyzers.isNotEmpty()
                val hasLegacy = analyzers.isNotEmpty()

                if (hasVision) {
                    // Only let CameraXVisionFrame close ImageProxy when no legacy ImageProxy analyzer follows.
                    val frameOwnsProxy = !hasLegacy
                    val visionFrame = CameraXFrameAdapter.adapt(
                        imageProxy = imageProxy,
                        source = currentSource,
                        sourceId = currentSourceId,
                        closeImageProxyOnRelease = frameOwnsProxy
                    )
                    try {
                        for (analyzer in visionAnalyzers) {
                            try {
                                analyzer.analyze(visionFrame)
                            } catch (t: Throwable) {
                                Log.e(TAG, "VisionFrame analyzer threw an exception during processing", t)
                            }
                        }
                    } finally {
                        visionFrame.close()
                        if (frameOwnsProxy) {
                            imageProxyClosedByFrame = true
                        }
                    }
                }

                if (hasLegacy) {
                    for (analyzer in analyzers) {
                        try {
                            analyzer.analyze(imageProxy)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Frame analyzer threw an exception during processing", t)
                        }
                    }
                }
            }
        } finally {
            // CRITICAL: Guaranteed single closure on ALL execution paths (skipped, legacy, or failed).
            if (!imageProxyClosedByFrame) {
                imageProxy.close()
            }
        }
    }

    private inline fun dispatchWithScheduler(
        width: Int,
        height: Int,
        frameTimestampNs: Long,
        onAdmitted: () -> Unit
    ) {
        val now = SystemClock.uptimeMillis()
        val totalReceived = receivedCount.incrementAndGet()
        updateReceivedFps(now)
        val frameAge = computeReliableFrameAgeMs(frameTimestampNs)

        if (totalReceived == 1L) {
            try {
                onFirstFrameReceivedListener?.invoke()
            } catch (t: Throwable) {
                Log.w(TAG, "onFirstFrameReceivedListener failed", t)
            }
        }

        if (scheduler.shouldProcess(now)) {
            val processingStart = SystemClock.uptimeMillis()
            try {
                onAdmitted()
                lastDurationMs = (SystemClock.uptimeMillis() - processingStart).coerceAtLeast(0L)
                recordProcessedDiagnostics(width, height, now, totalReceived, frameAge)
            } finally {
                scheduler.onAnalysisComplete()
            }
        } else {
            publishSkippedDiagnostics(width, height, now, totalReceived, frameAge)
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
            imageWidth = width,
            imageHeight = height,
            analyzedFrameCount = totalAnalyzed,
            approximateFps = currentEstimatedFps,
            receivedFrameCount = totalReceived,
            droppedOrSkippedFrameCount = dropped,
            receivedFps = currentReceivedFps,
            processedInferenceFps = currentEstimatedFps,
            lastProcessingDurationMs = lastDurationMs,
            frameAgeMs = frameAgeMs,
            source = currentSource,
            sourceId = currentSourceId,
            lastValidFrameTimestampMs = if (width > 0 && height > 0) currentTimeMs else _diagnostics.value.lastValidFrameTimestampMs
        )
    }

    private fun publishSkippedDiagnostics(
        width: Int,
        height: Int,
        currentTimeMs: Long,
        totalReceived: Long,
        frameAgeMs: Long?
    ) {
        val totalAnalyzed = frameCount.get()
        val dropped = (totalReceived - totalAnalyzed).coerceAtLeast(0L)
        _diagnostics.value = _diagnostics.value.copy(
            timestampMs = currentTimeMs,
            imageWidth = width,
            imageHeight = height,
            receivedFrameCount = totalReceived,
            droppedOrSkippedFrameCount = dropped,
            receivedFps = currentReceivedFps,
            frameAgeMs = frameAgeMs,
            source = currentSource,
            sourceId = currentSourceId,
            lastValidFrameTimestampMs = if (width > 0 && height > 0) currentTimeMs else _diagnostics.value.lastValidFrameTimestampMs
        )
    }

    companion object {
        private const val TAG = "FrameDispatcher"
    }
}
