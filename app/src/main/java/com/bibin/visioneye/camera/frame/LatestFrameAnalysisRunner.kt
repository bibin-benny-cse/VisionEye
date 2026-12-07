package com.bibin.visioneye.camera.frame

import android.os.SystemClock
import com.bibin.visioneye.camera.FrameScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Execution durations captured during a single background [CameraFrame] analysis pass.
 */
data class FrameProcessingTimings(
    val published: Boolean = false,
    val conversionDurationMs: Long = 0L,
    val inferenceDurationMs: Long = 0L,
    val totalProcessingDurationMs: Long = 0L,
    val errorMessage: String? = null
)

/**
 * Snapshot of scheduling, backpressure, conversion, and inference metrics for [LatestFrameAnalysisRunner].
 */
data class BoundedPipelineMetrics(
    val activeSessionId: Long = 0L,
    val isEnabled: Boolean = false,
    val admittedAnalysisCount: Long = 0L,
    val completedInferenceCount: Long = 0L,
    val droppedOrSkippedCount: Long = 0L,
    val admittedAnalysisFps: Double = 0.0,
    val completedInferenceFps: Double = 0.0,
    val lastConversionDurationMs: Long = 0L,
    val lastInferenceDurationMs: Long = 0L,
    val lastTotalProcessingDurationMs: Long = 0L,
    val lastProcessedFrameAgeMs: Long? = null,
    val lastError: String? = null
)

/**
 * Bounded latest-frame inference coordinator for push-based camera streams (such as Direct UVC).
 *
 * Guarantees:
 * - At most one frame executing on [executor] at any time.
 * - At most one pending latest frame waiting when [executor] is busy.
 * - Outdated pending frames are replaced and immediately released (`frame.release()`).
 * - Preserves ~5 FPS target via [FrameScheduler] without assuming the device can always sustain it.
 * - Rejects stale frames and suppresses stale results across session ID changes or disablement.
 */
class LatestFrameAnalysisRunner(
    private val executor: Executor,
    private val scheduler: FrameScheduler = FrameScheduler(targetFps = 5.0),
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val onSessionReset: () -> Unit = {},
    private val onAnalyzeFrame: (frame: CameraFrame, shouldPublishResult: () -> Boolean) -> FrameProcessingTimings
) {
    private val lock = Any()
    private val _metrics = MutableStateFlow(BoundedPipelineMetrics())
    val metrics: StateFlow<BoundedPipelineMetrics> = _metrics.asStateFlow()

    private var currentSessionId: Long = 0L
    private var enabled: Boolean = false
    private var isWorkerRunning: Boolean = false
    private var pendingFrame: CameraFrame? = null

    private var admittedCount: Long = 0L
    private var completedCount: Long = 0L
    private var droppedCount: Long = 0L
    private var lastAdmittedAtMs: Long = 0L
    private var lastCompletedAtMs: Long = 0L
    private var admittedFps: Double = 0.0
    private var completedFps: Double = 0.0
    private var lastConversionMs: Long = 0L
    private var lastInferenceMs: Long = 0L
    private var lastTotalMs: Long = 0L
    private var lastFrameAgeMs: Long? = null
    private var lastErrorMsg: String? = null

    /**
     * Activates or stops inference admission for [sessionId]. Changing session or disabling
     * immediately releases any queued frame and resets scheduler/metric state.
     */
    fun configure(sessionId: Long, isEnabled: Boolean, resetDetectionsOnStop: Boolean = true) {
        val frameToRelease: CameraFrame?
        val shouldCallReset: Boolean
        synchronized(lock) {
            val sessionChanged = sessionId != currentSessionId
            val stateChanged = isEnabled != enabled
            if (!sessionChanged && !stateChanged) return

            currentSessionId = sessionId
            enabled = isEnabled
            frameToRelease = pendingFrame
            pendingFrame = null
            if (sessionChanged || !isEnabled) {
                scheduler.reset()
                admittedCount = 0L
                completedCount = 0L
                droppedCount = 0L
                lastAdmittedAtMs = 0L
                lastCompletedAtMs = 0L
                admittedFps = 0.0
                completedFps = 0.0
                lastConversionMs = 0L
                lastInferenceMs = 0L
                lastTotalMs = 0L
                lastFrameAgeMs = null
                lastErrorMsg = null
            }
            shouldCallReset = resetDetectionsOnStop && (!isEnabled || sessionChanged)
            emitMetricsLocked()
        }
        frameToRelease?.release()
        if (shouldCallReset) {
            onSessionReset()
        }
    }

    /**
     * Non-blocking O(1) submission from the camera callback thread.
     * Ownership of [frame] transfers cleanly to this runner, which guarantees [CameraFrame.release].
     */
    fun submit(frame: CameraFrame) {
        var frameToReleaseNow: CameraFrame? = null
        var frameToDispatch: CameraFrame? = null
        var dispatchSessionId = 0L

        synchronized(lock) {
            if (!enabled || frame.metadata.sessionId != currentSessionId) {
                frameToReleaseNow = frame
            } else if (isWorkerRunning) {
                frameToReleaseNow = pendingFrame
                if (frameToReleaseNow != null) {
                    droppedCount += 1L
                }
                pendingFrame = frame
                emitMetricsLocked()
            } else {
                val now = clockMs()
                if (scheduler.shouldProcess(now)) {
                    recordAdmittedLocked(now)
                    isWorkerRunning = true
                    frameToDispatch = frame
                    dispatchSessionId = currentSessionId
                    emitMetricsLocked()
                } else {
                    droppedCount += 1L
                    frameToReleaseNow = frame
                    emitMetricsLocked()
                }
            }
        }

        frameToReleaseNow?.release()
        val dispatch = frameToDispatch ?: return
        dispatchOnExecutor(dispatch, dispatchSessionId)
    }

    private fun dispatchOnExecutor(frame: CameraFrame, expectedSessionId: Long) {
        try {
            executor.execute {
                executeWorker(frame, expectedSessionId)
            }
        } catch (t: Throwable) {
            frame.release()
            synchronized(lock) {
                scheduler.onAnalysisComplete()
                isWorkerRunning = false
                lastErrorMsg = t.localizedMessage ?: t.javaClass.simpleName
                emitMetricsLocked()
            }
        }
    }

    private fun executeWorker(initialFrame: CameraFrame, initialSessionId: Long) {
        var currentFrame: CameraFrame? = initialFrame
        var expectedSessionId = initialSessionId

        while (currentFrame != null) {
            val frame = currentFrame
            try {
                val stillValid = synchronized(lock) {
                    enabled && frame.metadata.sessionId == currentSessionId && expectedSessionId == currentSessionId
                }
                if (stillValid) {
                    val timings = onAnalyzeFrame(frame) {
                        synchronized(lock) {
                            enabled && frame.metadata.sessionId == currentSessionId && expectedSessionId == currentSessionId
                        }
                    }
                    val completionMs = clockMs()
                    val frameAge = (completionMs - frame.metadata.arrivalElapsedMs).coerceAtLeast(0L)
                    synchronized(lock) {
                        if (enabled && frame.metadata.sessionId == currentSessionId) {
                            if (timings.published) {
                                recordCompletedLocked(completionMs)
                                lastConversionMs = timings.conversionDurationMs
                                lastInferenceMs = timings.inferenceDurationMs
                                lastTotalMs = timings.totalProcessingDurationMs
                                lastFrameAgeMs = frameAge
                                lastErrorMsg = timings.errorMessage
                            } else if (timings.errorMessage != null) {
                                lastErrorMsg = timings.errorMessage
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                synchronized(lock) {
                    lastErrorMsg = t.localizedMessage ?: t.javaClass.simpleName
                }
            } finally {
                frame.release()
            }

            var nextFrameToRelease: CameraFrame? = null
            var nextFrameToRun: CameraFrame? = null
            synchronized(lock) {
                scheduler.onAnalysisComplete()
                val queued = pendingFrame
                pendingFrame = null
                if (queued != null) {
                    val now = clockMs()
                    if (enabled && queued.metadata.sessionId == currentSessionId && scheduler.shouldProcess(now)) {
                        recordAdmittedLocked(now)
                        nextFrameToRun = queued
                        expectedSessionId = currentSessionId
                    } else {
                        droppedCount += 1L
                        nextFrameToRelease = queued
                        isWorkerRunning = false
                    }
                } else {
                    isWorkerRunning = false
                }
                emitMetricsLocked()
            }
            nextFrameToRelease?.release()
            currentFrame = nextFrameToRun
        }
    }

    private fun recordAdmittedLocked(nowMs: Long) {
        admittedCount += 1L
        if (lastAdmittedAtMs > 0L) {
            val dtSec = (nowMs - lastAdmittedAtMs) / 1000.0
            if (dtSec > 0.0) {
                val instant = 1.0 / dtSec
                admittedFps = if (admittedFps == 0.0) instant else 0.25 * instant + 0.75 * admittedFps
            }
        }
        lastAdmittedAtMs = nowMs
    }

    private fun recordCompletedLocked(nowMs: Long) {
        completedCount += 1L
        if (lastCompletedAtMs > 0L) {
            val dtSec = (nowMs - lastCompletedAtMs) / 1000.0
            if (dtSec > 0.0) {
                val instant = 1.0 / dtSec
                completedFps = if (completedFps == 0.0) instant else 0.25 * instant + 0.75 * completedFps
            }
        }
        lastCompletedAtMs = nowMs
    }

    private fun emitMetricsLocked() {
        _metrics.value = BoundedPipelineMetrics(
            activeSessionId = currentSessionId,
            isEnabled = enabled,
            admittedAnalysisCount = admittedCount,
            completedInferenceCount = completedCount,
            droppedOrSkippedCount = droppedCount,
            admittedAnalysisFps = admittedFps,
            completedInferenceFps = completedFps,
            lastConversionDurationMs = lastConversionMs,
            lastInferenceDurationMs = lastInferenceMs,
            lastTotalProcessingDurationMs = lastTotalMs,
            lastProcessedFrameAgeMs = lastFrameAgeMs,
            lastError = lastErrorMsg
        )
    }
}
