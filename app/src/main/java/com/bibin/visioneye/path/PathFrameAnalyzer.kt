package com.bibin.visioneye.path

import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.frame.VisionFrameAnalyzer
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Mode-scoped [VisionFrameAnalyzer] driving Walkable Path Assistance (`PATH_ASSISTANCE`).
 *
 * Runs strictly while `PATH_ASSISTANCE` is active, enforces a modest configurable
 * inference interval (~2 FPS default), initializes BiSeNetV2 off the main thread,
 * and speaks short non-repetitive surface updates via [SpeechController].
 */
class PathFrameAnalyzer(
    private val segmenter: PathSurfaceSegmenter,
    val decisionEngine: PathDecisionEngine = PathDecisionEngine(segmenter.config),
    private val speechController: SpeechController? = null
) : VisionFrameAnalyzer {

    private val _pathState = MutableStateFlow(PathAssistanceState())
    val pathState: StateFlow<PathAssistanceState> = _pathState.asStateFlow()

    private val sessionGeneration = AtomicLong(0L)
    private val initInFlight = AtomicBoolean(false)

    @Volatile
    private var isSessionActive = false
    @Volatile
    private var lastProcessedUptimeMs = 0L
    @Volatile
    private var hasAnnouncedModeReady = false
    @Volatile
    private var hasAnnouncedUnavailable = false

    fun activateSession() {
        sessionGeneration.incrementAndGet()
        isSessionActive = true
        lastProcessedUptimeMs = 0L
        hasAnnouncedModeReady = false
        hasAnnouncedUnavailable = false
        decisionEngine.reset()
        updateStateFromSegmenter(segmenter.state.value is DetectorState.Ready)
    }

    fun ensureInitializedAsync(executor: Executor, announceOnReady: Boolean = true) {
        val currentState = segmenter.state.value
        if (currentState is DetectorState.Ready) {
            updateStateFromSegmenter(true)
            if (announceOnReady && isSessionActive && !hasAnnouncedModeReady) {
                hasAnnouncedModeReady = true
                speechController?.announceMode(VisionMode.PATH_ASSISTANCE)
            }
            return
        }

        if (isTerminalFailure(currentState)) {
            updateStateFromSegmenter(false)
            announceUnavailableOnce("Walkable path assistance unavailable.")
            return
        }

        if (!initInFlight.compareAndSet(false, true)) return

        val targetGen = sessionGeneration.get()
        _pathState.value = _pathState.value.copy(
            isReady = false,
            isInitializing = true,
            statusCode = DetectorStatusCode.INITIALIZING,
            statusMessage = "INITIALIZING",
            surfaceDescription = "Loading walkable path model"
        )

        executor.execute {
            try {
                val ok = segmenter.initialize()
                if (!isSessionActive || sessionGeneration.get() != targetGen) return@execute
                updateStateFromSegmenter(ok)
                if (ok) {
                    if (announceOnReady && !hasAnnouncedModeReady) {
                        hasAnnouncedModeReady = true
                        speechController?.announceMode(VisionMode.PATH_ASSISTANCE)
                    }
                } else {
                    announceUnavailableOnce("Walkable path assistance unavailable.")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Background path model init failed", t)
                if (isSessionActive && sessionGeneration.get() == targetGen) {
                    _pathState.value = _pathState.value.copy(
                        isReady = false,
                        isInitializing = false,
                        statusCode = DetectorStatusCode.MODEL_LOAD_ERROR,
                        statusMessage = "MODEL LOAD ERROR",
                        diagnosticDetails = t.localizedMessage,
                        surfaceDescription = "Walkable path unavailable"
                    )
                    announceUnavailableOnce("Walkable path assistance unavailable.")
                }
            } finally {
                initInFlight.set(false)
            }
        }
    }

    fun retryInitialization(executor: Executor) {
        if (!initInFlight.compareAndSet(false, true)) return
        val targetGen = sessionGeneration.get()
        hasAnnouncedUnavailable = false
        _pathState.value = _pathState.value.copy(
            isReady = false,
            isInitializing = true,
            statusCode = DetectorStatusCode.INITIALIZING,
            statusMessage = "INITIALIZING",
            diagnosticDetails = null,
            surfaceDescription = "Retrying walkable path model"
        )
        executor.execute {
            try {
                val ok = segmenter.retryInitialize()
                if (!isSessionActive || sessionGeneration.get() != targetGen) return@execute
                updateStateFromSegmenter(ok)
                if (ok) {
                    announceNotice("Walkable path assistance ready.")
                } else {
                    announceUnavailableOnce("Walkable path assistance unavailable.")
                }
            } finally {
                initInFlight.set(false)
            }
        }
    }

    override fun analyze(frame: VisionFrame) {
        val gen = sessionGeneration.get()
        if (!isSessionActive || frame.isReleased) return
        if (frame.width <= 0 || frame.height <= 0) return

        val nowMs = safeMonotonicMs()
        val intervalMs = segmenter.config.targetInferenceIntervalMs
        if (lastProcessedUptimeMs > 0L && (nowMs - lastProcessedUptimeMs) < intervalMs) {
            return
        }

        val segState = segmenter.state.value
        if (segState !is DetectorState.Ready) {
            updateStateFromSegmenter(false)
            if (isTerminalFailure(segState)) {
                announceUnavailableOnce("Walkable path assistance unavailable.")
            }
            return
        }

        lastProcessedUptimeMs = nowMs
        var frameBitmap: android.graphics.Bitmap? = null
        var reusedBitmap = false
        try {
            val res = frame.toBitmapResult()
            frameBitmap = res.bitmap
            reusedBitmap = res.reusedDestination

            val segOutput = segmenter.segment(frameBitmap, frame.rotationDegrees)
            if (!isSessionActive || sessionGeneration.get() != gen) return

            if (segOutput == null) {
                updateStateFromSegmenter(segmenter.state.value is DetectorState.Ready)
                return
            }

            val decision = decisionEngine.process(segOutput, nowMs)
            val spokenMsg = decision.spokenAnnouncement
            if (spokenMsg != null) {
                speechController?.submit(
                    SpeechEvent(
                        message = spokenMsg,
                        source = SpeechSource.PATH_ASSISTANCE,
                        priority = SpeechPriority.NORMAL,
                        mode = VisionMode.PATH_ASSISTANCE,
                        deduplicationKey = "path_${decision.confirmedSurface.name}",
                        sessionId = speechController.currentSessionId(VisionMode.PATH_ASSISTANCE)
                    )
                )
            }

            _pathState.value = PathAssistanceState(
                isReady = true,
                isInitializing = false,
                statusCode = DetectorStatusCode.MODEL_READY,
                statusMessage = "READY",
                diagnosticDetails = null,
                surfaceType = decision.confirmedSurface,
                surfaceDescription = decision.surfaceDescription,
                lastSpokenAnnouncement = spokenMsg ?: _pathState.value.lastSpokenAnnouncement,
                lastSpokenTimestampMs = if (spokenMsg != null) nowMs else _pathState.value.lastSpokenTimestampMs,
                lastValidFrameTimestampMs = nowMs,
                isFrameStale = false,
                leftFloorRatio = segOutput.left.floorRatio,
                centerFloorRatio = segOutput.center.floorRatio,
                rightFloorRatio = segOutput.right.floorRatio,
                leftSidewalkRatio = segOutput.left.sidewalkRatio,
                centerSidewalkRatio = segOutput.center.sidewalkRatio,
                rightSidewalkRatio = segOutput.right.sidewalkRatio,
                centerRoadRatio = segOutput.center.roadRatio,
                mask = segOutput.mask,
                inferenceTimeMs = segOutput.inferenceTimeMs
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Error analyzing path frame", t)
            _pathState.value = _pathState.value.copy(
                isReady = false,
                statusCode = DetectorStatusCode.INFERENCE_ERROR,
                statusMessage = "INFERENCE ERROR",
                diagnosticDetails = t.localizedMessage,
                surfaceDescription = "Walkable path interrupted",
                mask = null
            )
        } finally {
            if (!reusedBitmap && frameBitmap != null && !frameBitmap.isRecycled) {
                frameBitmap.recycle()
            }
        }
    }

    fun onCameraUnavailable(reason: String) {
        sessionGeneration.incrementAndGet()
        isSessionActive = false
        decisionEngine.reset()
        speechController?.stopForSource(SpeechSource.PATH_ASSISTANCE)
        val segState = segmenter.state.value
        _pathState.value = PathAssistanceState(
            isReady = segState is DetectorState.Ready,
            isInitializing = false,
            statusCode = segState.statusCode,
            statusMessage = segState.userStatusMessage,
            diagnosticDetails = reason,
            surfaceDescription = "Camera unavailable"
        )
    }

    fun reset(reason: String = "Session reset") {
        sessionGeneration.incrementAndGet()
        isSessionActive = false
        lastProcessedUptimeMs = 0L
        hasAnnouncedModeReady = false
        hasAnnouncedUnavailable = false
        decisionEngine.reset()
        speechController?.stopForSource(SpeechSource.PATH_ASSISTANCE)
        updateStateFromSegmenter(segmenter.state.value is DetectorState.Ready, diagnosticNote = reason)
    }

    private fun updateStateFromSegmenter(ready: Boolean, diagnosticNote: String? = null) {
        val st = segmenter.state.value
        val desc = when (st) {
            is DetectorState.Ready -> "Point rear camera slightly downward ahead"
            is DetectorState.Uninitialized -> "Loading walkable path model"
            is DetectorState.ModelMissing,
            is DetectorState.ModelNotFound -> "Walkable path model missing"
            is DetectorState.ModelSchemaMismatch -> "Walkable path model incompatible"
            else -> "Walkable path unavailable"
        }
        _pathState.value = PathAssistanceState(
            isReady = ready && st is DetectorState.Ready,
            isInitializing = st is DetectorState.Uninitialized,
            statusCode = st.statusCode,
            statusMessage = st.userStatusMessage,
            diagnosticDetails = st.diagnosticDetails ?: diagnosticNote,
            surfaceDescription = desc
        )
    }

    private fun announceUnavailableOnce(message: String) {
        if (!isSessionActive || hasAnnouncedUnavailable) return
        hasAnnouncedUnavailable = true
        speechController?.submit(
            SpeechEvent(
                message = message,
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.PATH_ASSISTANCE,
                deduplicationKey = "path_unavailable",
                sessionId = speechController.currentSessionId(VisionMode.PATH_ASSISTANCE)
            )
        )
    }

    private fun announceNotice(message: String) {
        speechController?.submit(
            SpeechEvent(
                message = message,
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.PATH_ASSISTANCE,
                deduplicationKey = "path_notice_${message.lowercase()}",
                sessionId = speechController.currentSessionId(VisionMode.PATH_ASSISTANCE)
            )
        )
    }

    private fun isTerminalFailure(st: DetectorState): Boolean =
        st is DetectorState.ModelMissing ||
            st is DetectorState.ModelLoadError ||
            st is DetectorState.ModelSchemaMismatch ||
            st is DetectorState.Closed ||
            st is DetectorState.ModelNotFound ||
            st is DetectorState.Error

    companion object {
        private const val TAG = "PathFrameAnalyzer"

        private fun safeMonotonicMs(): Long = try {
            SystemClock.uptimeMillis()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }
    }
}
