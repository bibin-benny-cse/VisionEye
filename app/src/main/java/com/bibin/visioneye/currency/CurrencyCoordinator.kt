package com.bibin.visioneye.currency

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Central coordinator for VisionEye Currency Mode.
 *
 * Implements the on-device Indian banknote recognition pipeline:
 * [Camera Frame] -> [Preprocessing 640x640 NCHW] -> [YOLO11n TFLite Inference] -> [Class-Agnostic NMS]
 * -> [Temporal Confirmation across 2 qualifying frames] -> [Vocalized Utterance via SpeechController].
 *
 * @param detector Dedicated on-device currency detector.
 * @param decisionEngine Temporal arbitrator and speech deduplication engine.
 * @param speechController Audio feedback synthesizer.
 */
class CurrencyCoordinator(
    val detector: CurrencyBanknoteDetector,
    val decisionEngine: CurrencyDecisionEngine = DefaultCurrencyDecisionEngine(),
    private val speechController: SpeechController? = null,
    initExecutor: Executor? = null,
    private val monotonicClock: () -> Long = { safeMonotonicMs() }
) {
    private val ownedInitExecutor: ExecutorService? = if (initExecutor == null) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "VisionEye-CurrencyInit").apply {
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    } else {
        null
    }
    private val executor: Executor = initExecutor ?: ownedInitExecutor!!

    constructor(
        context: Context,
        speechController: SpeechController? = null,
        decisionEngine: CurrencyDecisionEngine = DefaultCurrencyDecisionEngine(),
        initExecutor: Executor? = null,
        monotonicClock: () -> Long = { safeMonotonicMs() }
    ) : this(
        detector = CurrencyDetector(context),
        decisionEngine = decisionEngine,
        speechController = speechController,
        initExecutor = initExecutor,
        monotonicClock = monotonicClock
    )

    private val _currencyState = MutableStateFlow(CurrencyState())
    val currencyState: StateFlow<CurrencyState> = _currencyState.asStateFlow()

    @Volatile
    private var isCoordinatorActive = false
    private val sessionGeneration = AtomicLong(0L)
    private val initInFlight = AtomicBoolean(false)
    @Volatile
    private var hasAnnouncedModeReady = false
    @Volatile
    private var hasAnnouncedUnavailable = false
    private val lock = Any()

    /**
     * Frame analyzer registered with CameraX [com.bibin.visioneye.camera.FrameAnalysisDispatcher]
     * active only while in [com.bibin.visioneye.core.mode.VisionMode.CURRENCY].
     */
    val frameAnalyzer = FrameAnalyzer { imageProxy ->
        val activeGen: Long
        synchronized(lock) {
            if (!isCoordinatorActive) return@FrameAnalyzer
            activeGen = sessionGeneration.get()
        }

        val detectorState = detector.state.value
        if (detectorState !is DetectorState.Ready) {
            decisionEngine.reset()
            if (isCoordinatorActive && sessionGeneration.get() == activeGen) {
                updateStatusFromDetector()
            }
            return@FrameAnalyzer
        }

        val startTime = monotonicClock()
        var bitmap: Bitmap? = null
        try {
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            bitmap = imageProxy.toBitmap()

            // 1. Detect banknotes in frame
            val detections = detector.detectCurrency(bitmap, rotationDegrees)
            val endTime = monotonicClock()
            val elapsedMs = (endTime - startTime).coerceAtLeast(0L)

            // Guard against stale inference completing after mode exit, reset, or detector error
            if (!isCoordinatorActive || sessionGeneration.get() != activeGen) {
                return@FrameAnalyzer
            }
            if (detector.state.value !is DetectorState.Ready) {
                decisionEngine.reset()
                updateStatusFromDetector()
                return@FrameAnalyzer
            }

            // 2. Evaluate temporal confirmation and absence reset using monotonic timestamps
            val decisionResult = decisionEngine.process(detections, endTime)

            // 3. Trigger voice announcement when a new confirmed state is reached
            decisionResult.spokenAlert?.let { alertText ->
                if (!isCoordinatorActive || sessionGeneration.get() != activeGen) return@let
                Log.i(TAG, "Vocalizing confirmed currency announcement: '$alertText'")
                speechController?.submit(
                    SpeechEvent(
                        message = alertText,
                        source = SpeechSource.CURRENCY,
                        priority = SpeechPriority.NORMAL,
                        mode = VisionMode.CURRENCY,
                        sessionId = speechController.currentSessionId(VisionMode.CURRENCY)
                    )
                )
            }

            // 4. Update observable UI state cleanly within active generation
            if (!isCoordinatorActive || sessionGeneration.get() != activeGen) return@FrameAnalyzer
            _currencyState.value = CurrencyState(
                isReady = true,
                statusCode = DetectorStatusCode.MODEL_READY,
                statusMessage = decisionResult.statusMessage,
                diagnosticDetails = null,
                detections = detections,
                confirmedDenominations = decisionResult.confirmedDenominations,
                isConfirmed = decisionResult.isConfirmed,
                lastSpokenAnnouncement = decisionResult.spokenAlert
                    ?: if (decisionResult.isConfirmed) _currencyState.value.lastSpokenAnnouncement else null,
                inferenceTimeMs = elapsedMs,
                lastInferenceTimestamp = endTime
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing currency frame analysis", t)
            decisionEngine.reset()
            if (isCoordinatorActive && sessionGeneration.get() == activeGen) {
                _currencyState.value = CurrencyState(
                    isReady = false,
                    statusCode = DetectorStatusCode.INFERENCE_ERROR,
                    statusMessage = "INFERENCE ERROR",
                    diagnosticDetails = t.localizedMessage ?: "Unknown currency analysis failure",
                    detections = emptyList(),
                    confirmedDenominations = emptyList(),
                    isConfirmed = false,
                    lastSpokenAnnouncement = null
                )
            }
        } finally {
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * Activates currency scanning when user transitions into Currency Mode without blocking caller thread.
     */
    fun activate() {
        val targetGen: Long
        synchronized(lock) {
            targetGen = sessionGeneration.incrementAndGet()
            isCoordinatorActive = true
            hasAnnouncedModeReady = false
            hasAnnouncedUnavailable = false
            decisionEngine.reset()
        }

        val currentState = detector.state.value
        if (currentState is DetectorState.Ready) {
            updateStatusFromDetector()
            announceReadyOnce(targetGen)
            Log.d(TAG, "CurrencyCoordinator activated (detector already ready).")
            return
        }

        if (isTerminalFailure(currentState)) {
            updateStatusFromDetector()
            announceUnavailableOnce(targetGen)
            Log.d(TAG, "CurrencyCoordinator activated (terminal detector failure: ${currentState.statusCode}).")
            return
        }

        _currencyState.value = CurrencyState(
            isReady = false,
            statusCode = DetectorStatusCode.INITIALIZING,
            statusMessage = "Loading currency model"
        )

        if (!initInFlight.compareAndSet(false, true)) {
            return
        }

        executor.execute {
            try {
                val initSuccess = detector.initialize()
                if (!isCoordinatorActive || sessionGeneration.get() != targetGen) {
                    return@execute
                }
                updateStatusFromDetector()
                if (initSuccess) {
                    announceReadyOnce(targetGen)
                } else {
                    announceUnavailableOnce(targetGen)
                }
                Log.d(TAG, "CurrencyCoordinator async initialization complete (ready=$initSuccess).")
            } catch (t: Throwable) {
                Log.e(TAG, "Background currency model initialization failed", t)
                if (isCoordinatorActive && sessionGeneration.get() == targetGen) {
                    _currencyState.value = CurrencyState(
                        isReady = false,
                        statusCode = DetectorStatusCode.MODEL_LOAD_ERROR,
                        statusMessage = "MODEL LOAD ERROR",
                        diagnosticDetails = t.localizedMessage
                    )
                    announceUnavailableOnce(targetGen)
                }
            } finally {
                initInFlight.set(false)
            }
        }
    }

    /**
     * Deactivates currency scanning, cancels active speech, and clears stale detections.
     */
    fun deactivate() {
        synchronized(lock) {
            sessionGeneration.incrementAndGet()
            isCoordinatorActive = false
            hasAnnouncedModeReady = false
            hasAnnouncedUnavailable = false
            decisionEngine.reset()
            speechController?.stopForSource(SpeechSource.CURRENCY)
            _currencyState.value = CurrencyState(
                isReady = false,
                statusCode = DetectorStatusCode.INITIALIZING,
                statusMessage = "IDLE",
                diagnosticDetails = null
            )
            Log.d(TAG, "CurrencyCoordinator deactivated.")
        }
    }

    /**
     * Resets temporal confirmation and speech history without tearing down model.
     */
    fun reset() {
        synchronized(lock) {
            sessionGeneration.incrementAndGet()
            decisionEngine.reset()
            speechController?.stopForSource(SpeechSource.CURRENCY)
            updateStatusFromDetector()
        }
    }

    /**
     * Completely releases native detector resources upon app shutdown.
     */
    fun release() {
        deactivate()
        detector.close()
        ownedInitExecutor?.shutdownNow()
    }

    private fun announceReadyOnce(expectedGen: Long) {
        if (!isCoordinatorActive || sessionGeneration.get() != expectedGen || hasAnnouncedModeReady) return
        hasAnnouncedModeReady = true
        speechController?.announceMode(VisionMode.CURRENCY)
    }

    private fun announceUnavailableOnce(expectedGen: Long) {
        if (!isCoordinatorActive || sessionGeneration.get() != expectedGen || hasAnnouncedUnavailable) return
        hasAnnouncedUnavailable = true
        speechController?.submit(
            SpeechEvent(
                message = "Currency model unavailable.",
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.CURRENCY,
                sessionId = speechController.currentSessionId(VisionMode.CURRENCY)
            )
        )
    }

    private fun isTerminalFailure(state: DetectorState): Boolean =
        state is DetectorState.ModelMissing ||
            state is DetectorState.ModelLoadError ||
            state is DetectorState.ModelSchemaMismatch ||
            state is DetectorState.Closed ||
            state is DetectorState.ModelNotFound ||
            state is DetectorState.Error

    private fun updateStatusFromDetector() {
        val state = detector.state.value
        _currencyState.value = CurrencyState(
            isReady = state is DetectorState.Ready,
            statusCode = state.statusCode,
            statusMessage = if (state is DetectorState.Ready) "SCANNING FOR BANKNOTE..." else state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails,
            detections = emptyList(),
            confirmedDenominations = emptyList(),
            isConfirmed = false,
            lastSpokenAnnouncement = null
        )
    }

    companion object {
        private const val TAG = "CurrencyCoordinator"

        private fun safeMonotonicMs(): Long = try {
            SystemClock.uptimeMillis()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
    }
}
