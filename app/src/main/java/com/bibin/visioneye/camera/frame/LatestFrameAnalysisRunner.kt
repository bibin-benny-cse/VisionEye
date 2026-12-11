package com.bibin.visioneye.camera.frame

import android.os.SystemClock
import com.bibin.visioneye.ai.benchmark.FrameFreshnessMetrics
import com.bibin.visioneye.ai.benchmark.InferenceStageTimings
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
    val errorMessage: String? = null,
    val stageTimings: InferenceStageTimings? = null,
    val freshnessMetrics: FrameFreshnessMetrics? = null
)

/**
 * Snapshot of scheduling, backpressure, conversion, and inference metrics for [LatestFrameAnalysisRunner].
 */
data class BoundedPipelineMetrics(
    val activeSessionId: Long = 0L,
    val analysisGeneration: Long = 0L,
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
 * - Separate monotonically increasing [analysisGeneration] invalidates in-flight results even on
 *   rapid disable -> re-enable toggles inside the same camera [sessionId].
 * - At most one frame executing on [executor] at any time.
 * - At most one pending latest frame waiting when [executor] is busy.
 * - Outdated pending frames are replaced and immediately released (`frame.release()`).
 * - Executor rejection cleans up both the rejected frame and any orphaned pending frame.
 * - `LatestFrameAnalysisRunner.lock` is NEVER held while running conversion, TFLite inference, or
 *   external callbacks.
 */
class LatestFrameAnalysisRunner(
    private val executor: Executor,
    private val scheduler: FrameScheduler = FrameScheduler(targetFps = 5.0),
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val onSessionReset: (newAnalysisGeneration: Long) -> Unit = {},
    private val onAnalyzeFrame: (
        frame: CameraFrame,
        analysisGeneration: Long,
        isGenerationCurrent: () -> Boolean
    ) -> FrameProcessingTimings
) {
    private val lock = Any()
    private val _metrics = MutableStateFlow(BoundedPipelineMetrics())
    val metrics: StateFlow<BoundedPipelineMetrics> = _metrics.asStateFlow()

    private var currentSessionId: Long = 0L
    private var currentAnalysisGeneration: Long = 1L
    private var enabled: Boolean = false
    private var isShutdown: Boolean = false
    private var isWorkerRunning: Boolean = false
    private var pendingFrame: CameraFrame? = null
    private var pendingFrameGeneration: Long = 0L
    private var activeWorkerGeneration: Long = 0L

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

    fun currentAnalysisGeneration(): Long = synchronized(lock) {
        currentAnalysisGeneration
    }

    /**
     * Activates, re-arms, or stops inference admission for [sessionId].
     *
     * Every change in activation state or camera session increments [currentAnalysisGeneration]
     * so stale queued frames, in-flight detections, errors, and old metrics are strictly rejected.
     * Passing explicit [explicitAnalysisGeneration] lets a parent coordinator share one unified
     * generation counter across CameraX and Direct UVC.
     */
    fun configure(
        sessionId: Long,
        isEnabled: Boolean,
        resetDetectionsOnStop: Boolean = true,
        explicitAnalysisGeneration: Long? = null
    ): Long {
        val frameToRelease: CameraFrame?
        val newGeneration: Long
        val shouldCallReset: Boolean
        synchronized(lock) {
            val effectiveEnabled = isEnabled && !isShutdown
            val sessionChanged = sessionId != currentSessionId
            val stateChanged = effectiveEnabled != enabled
            val explicitGenChanged = explicitAnalysisGeneration != null &&
                explicitAnalysisGeneration != currentAnalysisGeneration
            if (!sessionChanged && !stateChanged && !explicitGenChanged) {
                return currentAnalysisGeneration
            }

            newGeneration = explicitAnalysisGeneration ?: (currentAnalysisGeneration + 1L)
            currentAnalysisGeneration = newGeneration
            currentSessionId = sessionId
            enabled = effectiveEnabled

            frameToRelease = pendingFrame
            pendingFrame = null
            pendingFrameGeneration = 0L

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
            if (!isWorkerRunning) {
                scheduler.onAnalysisComplete()
            }

            shouldCallReset = resetDetectionsOnStop && (!effectiveEnabled || sessionChanged || stateChanged)
            emitMetricsLocked()
        }
        frameToRelease?.release()
        if (shouldCallReset) {
            onSessionReset(newGeneration)
        }
        return newGeneration
    }

    /**
     * Advances the runner's [currentAnalysisGeneration] without resetting pipeline health/FPS
     * counters (used when clearing obsolete hazards during live recovery).
     */
    fun updateAnalysisGeneration(newGeneration: Long) {
        val frameToRelease: CameraFrame?
        synchronized(lock) {
            currentAnalysisGeneration = newGeneration
            frameToRelease = pendingFrame
            pendingFrame = null
            pendingFrameGeneration = 0L
            emitMetricsLocked()
        }
        frameToRelease?.release()
    }

    /**
     * Shuts down frame admission permanently, releasing any pending frame.
     */
    fun shutdown() {
        val frameToRelease: CameraFrame?
        val gen: Long
        synchronized(lock) {
            isShutdown = true
            enabled = false
            currentAnalysisGeneration += 1L
            gen = currentAnalysisGeneration
            frameToRelease = pendingFrame
            pendingFrame = null
            pendingFrameGeneration = 0L
            scheduler.reset()
            emitMetricsLocked()
        }
        frameToRelease?.release()
        onSessionReset(gen)
    }

    /**
     * Non-blocking O(1) submission from the camera callback thread.
     * Transfers sole ownership of [frame] to this runner, guaranteeing [CameraFrame.release].
     */
    fun submit(frame: CameraFrame) {
        var frameToReleaseNow: CameraFrame? = null
        var frameToDispatch: CameraFrame? = null
        var dispatchSessionId = 0L
        var dispatchAnalysisGen = 0L

        synchronized(lock) {
            if (isShutdown || !enabled || frame.metadata.sessionId != currentSessionId) {
                frameToReleaseNow = frame
            } else if (isWorkerRunning) {
                frameToReleaseNow = pendingFrame
                if (frameToReleaseNow != null) {
                    droppedCount += 1L
                }
                pendingFrame = frame
                pendingFrameGeneration = currentAnalysisGeneration
                emitMetricsLocked()
            } else {
                val now = clockMs()
                if (scheduler.shouldProcess(now)) {
                    recordAdmittedLocked(now)
                    isWorkerRunning = true
                    frameToDispatch = frame
                    dispatchSessionId = currentSessionId
                    dispatchAnalysisGen = currentAnalysisGeneration
                    activeWorkerGeneration = dispatchAnalysisGen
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
        dispatchOnExecutor(dispatch, dispatchSessionId, dispatchAnalysisGen)
    }

    private fun dispatchOnExecutor(
        frame: CameraFrame,
        expectedSessionId: Long,
        expectedAnalysisGen: Long
    ) {
        try {
            executor.execute {
                executeWorker(frame, expectedSessionId, expectedAnalysisGen)
            }
        } catch (t: Throwable) {
            frame.release()
            val orphanedPending: CameraFrame?
            synchronized(lock) {
                orphanedPending = pendingFrame
                pendingFrame = null
                pendingFrameGeneration = 0L
                if (orphanedPending != null) {
                    droppedCount += 1L
                }
                if (expectedAnalysisGen == currentAnalysisGeneration) {
                    scheduler.onAnalysisComplete()
                    lastErrorMsg = t.localizedMessage ?: t.javaClass.simpleName
                }
                isWorkerRunning = false
                activeWorkerGeneration = 0L
                emitMetricsLocked()
            }
            orphanedPending?.release()
        }
    }

    private fun executeWorker(
        initialFrame: CameraFrame,
        initialSessionId: Long,
        initialAnalysisGen: Long
    ) {
        var currentFrame: CameraFrame? = initialFrame
        var expectedSessionId = initialSessionId
        var expectedAnalysisGen = initialAnalysisGen

        while (currentFrame != null) {
            val frame = currentFrame
            try {
                val stillValid = synchronized(lock) {
                    !isShutdown &&
                        enabled &&
                        frame.metadata.sessionId == currentSessionId &&
                        expectedSessionId == currentSessionId &&
                        expectedAnalysisGen == currentAnalysisGeneration
                }
                if (stillValid) {
                    val timings = onAnalyzeFrame(frame, expectedAnalysisGen) {
                        synchronized(lock) {
                            !isShutdown &&
                                enabled &&
                                frame.metadata.sessionId == currentSessionId &&
                                expectedSessionId == currentSessionId &&
                                expectedAnalysisGen == currentAnalysisGeneration
                        }
                    }
                    val completionMs = clockMs()
                    val frameAge = (completionMs - frame.metadata.arrivalElapsedMs).coerceAtLeast(0L)
                    synchronized(lock) {
                        // Reject stale completion metrics and errors if generation changed mid-flight
                        if (!isShutdown &&
                            enabled &&
                            frame.metadata.sessionId == currentSessionId &&
                            expectedAnalysisGen == currentAnalysisGeneration
                        ) {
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
                    if (!isShutdown &&
                        enabled &&
                        expectedAnalysisGen == currentAnalysisGeneration
                    ) {
                        lastErrorMsg = t.localizedMessage ?: t.javaClass.simpleName
                    }
                }
            } finally {
                frame.release()
            }

            var nextFrameToRelease: CameraFrame? = null
            var nextFrameToRun: CameraFrame? = null
            synchronized(lock) {
                scheduler.onAnalysisComplete()
                val queued = pendingFrame
                val queuedGen = pendingFrameGeneration
                pendingFrame = null
                pendingFrameGeneration = 0L
                if (queued != null) {
                    val now = clockMs()
                    if (!isShutdown &&
                        enabled &&
                        queued.metadata.sessionId == currentSessionId &&
                        queuedGen == currentAnalysisGeneration &&
                        scheduler.shouldProcess(now)
                    ) {
                        recordAdmittedLocked(now)
                        nextFrameToRun = queued
                        expectedSessionId = currentSessionId
                        expectedAnalysisGen = queuedGen
                        activeWorkerGeneration = queuedGen
                    } else {
                        droppedCount += 1L
                        nextFrameToRelease = queued
                        isWorkerRunning = false
                        activeWorkerGeneration = 0L
                    }
                } else {
                    isWorkerRunning = false
                    activeWorkerGeneration = 0L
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
            analysisGeneration = currentAnalysisGeneration,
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
