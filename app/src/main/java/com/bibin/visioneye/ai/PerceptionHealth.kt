package com.bibin.visioneye.ai

/**
 * Live availability and freshness of VisionEye's mobility perception pipeline.
 *
 * Distinct from model readiness ([DetectorState]) and camera binding ([CameraState]):
 * perception is [OPERATIONAL] only when both camera frame delivery and valid detector
 * inference have succeeded recently in the active analysis generation.
 */
enum class PerceptionHealthState(val label: String) {
    INACTIVE("Inactive"),
    INITIALIZING("Initializing"),
    WAITING_FOR_FRAMES("Waiting for frames"),
    OPERATIONAL("Operational"),
    DEGRADED("Degraded"),
    STALE("Stale"),
    UNAVAILABLE("Unavailable"),
    ERROR("Error")
}

/**
 * Configurable provisional thresholds governing [PerceptionHealthEvaluator].
 * Values represent initial engineering limits for M1.1 and will be refined with benchmark data in M1.3.
 */
data class PerceptionHealthConfig(
    val waitingFrameTimeoutMs: Long = 3_000L,
    val staleFrameTimeoutMs: Long = 2_000L,
    val staleInferenceTimeoutMs: Long = 2_500L,
    val degradedInferenceDurationMs: Long = 600L,
    val degradedInferenceAgeMs: Long = 1_500L,
    val persistentErrorThreshold: Int = 3
)

/**
 * Monotonic-time snapshot of live mobility perception availability.
 */
data class PerceptionHealthSnapshot(
    val state: PerceptionHealthState = PerceptionHealthState.INACTIVE,
    val reason: String = "Mobility perception inactive",
    val analysisGeneration: Long = 0L,
    val lastFrameElapsedMs: Long? = null,
    val lastValidInferenceElapsedMs: Long? = null,
    val frameAgeMs: Long? = null,
    val inferenceAgeMs: Long? = null,
    val consecutiveInferenceErrors: Int = 0
)

/**
 * Inputs evaluated deterministically by [PerceptionHealthEvaluator].
 */
data class PerceptionHealthInput(
    val isPipelineEnabled: Boolean,
    val isCameraInitializing: Boolean,
    val isCameraAvailable: Boolean,
    val cameraUnavailableReason: String? = null,
    val detectorState: DetectorState,
    val analysisGeneration: Long,
    val sessionActivatedElapsedMs: Long,
    val lastFrameElapsedMs: Long?,
    val lastValidInferenceElapsedMs: Long?,
    val lastInferenceDurationMs: Long,
    val consecutiveInferenceErrors: Int,
    val latestInferenceError: String? = null,
    val lastDetectionCount: Int = 0,
    val nowElapsedMs: Long
)

/**
 * Deterministic monotonic-clock evaluator for [PerceptionHealthSnapshot].
 *
 * Never marks perception [PerceptionHealthState.OPERATIONAL] merely because a model is loaded,
 * a camera opened, an old frame exists, or zero objects were detected when frames are absent/stale.
 */
object PerceptionHealthEvaluator {

    fun evaluate(
        input: PerceptionHealthInput,
        config: PerceptionHealthConfig = PerceptionHealthConfig()
    ): PerceptionHealthSnapshot {
        if (!input.isPipelineEnabled) {
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.INACTIVE,
                reason = "Obstacle perception is off or inactive for the current mode.",
                analysisGeneration = input.analysisGeneration,
                consecutiveInferenceErrors = 0
            )
        }

        if (input.isCameraInitializing || input.detectorState is DetectorState.Uninitialized) {
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.INITIALIZING,
                reason = "Initializing camera stream and obstacle detector.",
                analysisGeneration = input.analysisGeneration,
                consecutiveInferenceErrors = input.consecutiveInferenceErrors
            )
        }

        if (!input.isCameraAvailable) {
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.UNAVAILABLE,
                reason = input.cameraUnavailableReason ?: "Camera source is unavailable or disconnected.",
                analysisGeneration = input.analysisGeneration,
                consecutiveInferenceErrors = input.consecutiveInferenceErrors
            )
        }

        when (val detState = input.detectorState) {
            is DetectorState.ModelMissing,
            is DetectorState.ModelNotFound,
            DetectorState.Closed -> {
                return PerceptionHealthSnapshot(
                    state = PerceptionHealthState.UNAVAILABLE,
                    reason = detState.diagnosticDetails ?: detState.userStatusMessage,
                    analysisGeneration = input.analysisGeneration,
                    consecutiveInferenceErrors = input.consecutiveInferenceErrors
                )
            }
            is DetectorState.ModelLoadError,
            is DetectorState.ModelSchemaMismatch,
            is DetectorState.Error -> {
                return PerceptionHealthSnapshot(
                    state = PerceptionHealthState.ERROR,
                    reason = detState.diagnosticDetails ?: detState.userStatusMessage,
                    analysisGeneration = input.analysisGeneration,
                    consecutiveInferenceErrors = input.consecutiveInferenceErrors
                )
            }
            is DetectorState.InferenceError -> {
                if (input.consecutiveInferenceErrors >= config.persistentErrorThreshold) {
                    return PerceptionHealthSnapshot(
                        state = PerceptionHealthState.ERROR,
                        reason = detState.diagnosticDetails ?: detState.message,
                        analysisGeneration = input.analysisGeneration,
                        consecutiveInferenceErrors = input.consecutiveInferenceErrors
                    )
                }
            }
            DetectorState.Ready,
            DetectorState.Uninitialized -> Unit
        }

        if (input.consecutiveInferenceErrors >= config.persistentErrorThreshold) {
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.ERROR,
                reason = input.latestInferenceError
                    ?: "Persistent detector failures (${input.consecutiveInferenceErrors} consecutive errors).",
                analysisGeneration = input.analysisGeneration,
                consecutiveInferenceErrors = input.consecutiveInferenceErrors
            )
        }

        val frameAge = input.lastFrameElapsedMs?.let { (input.nowElapsedMs - it).coerceAtLeast(0L) }
        val inferenceAge = input.lastValidInferenceElapsedMs?.let { (input.nowElapsedMs - it).coerceAtLeast(0L) }

        if (input.lastFrameElapsedMs == null || input.lastValidInferenceElapsedMs == null) {
            val waitDuration = (input.nowElapsedMs - input.sessionActivatedElapsedMs).coerceAtLeast(0L)
            return if (waitDuration >= config.waitingFrameTimeoutMs) {
                PerceptionHealthSnapshot(
                    state = PerceptionHealthState.STALE,
                    reason = "No fresh inference completed within ${config.waitingFrameTimeoutMs}ms of activation.",
                    analysisGeneration = input.analysisGeneration,
                    lastFrameElapsedMs = input.lastFrameElapsedMs,
                    lastValidInferenceElapsedMs = input.lastValidInferenceElapsedMs,
                    frameAgeMs = frameAge,
                    inferenceAgeMs = inferenceAge,
                    consecutiveInferenceErrors = input.consecutiveInferenceErrors
                )
            } else {
                PerceptionHealthSnapshot(
                    state = PerceptionHealthState.WAITING_FOR_FRAMES,
                    reason = if (input.lastFrameElapsedMs == null) {
                        "Waiting for fresh camera frames."
                    } else {
                        "Camera frames arriving; waiting for first valid detector result."
                    },
                    analysisGeneration = input.analysisGeneration,
                    lastFrameElapsedMs = input.lastFrameElapsedMs,
                    lastValidInferenceElapsedMs = input.lastValidInferenceElapsedMs,
                    frameAgeMs = frameAge,
                    inferenceAgeMs = inferenceAge,
                    consecutiveInferenceErrors = input.consecutiveInferenceErrors
                )
            }
        }

        if ((frameAge != null && frameAge >= config.staleFrameTimeoutMs) ||
            (inferenceAge != null && inferenceAge >= config.staleInferenceTimeoutMs)
        ) {
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.STALE,
                reason = "Perception output stale (frameAge=${frameAge}ms, inferenceAge=${inferenceAge}ms).",
                analysisGeneration = input.analysisGeneration,
                lastFrameElapsedMs = input.lastFrameElapsedMs,
                lastValidInferenceElapsedMs = input.lastValidInferenceElapsedMs,
                frameAgeMs = frameAge,
                inferenceAgeMs = inferenceAge,
                consecutiveInferenceErrors = input.consecutiveInferenceErrors
            )
        }

        if (input.consecutiveInferenceErrors > 0 ||
            input.lastInferenceDurationMs >= config.degradedInferenceDurationMs ||
            (inferenceAge != null && inferenceAge >= config.degradedInferenceAgeMs)
        ) {
            val reason = when {
                input.consecutiveInferenceErrors > 0 ->
                    "Transient inference error recovery (${input.consecutiveInferenceErrors}/${config.persistentErrorThreshold})."
                input.lastInferenceDurationMs >= config.degradedInferenceDurationMs ->
                    "Detector latency elevated (${input.lastInferenceDurationMs}ms >= ${config.degradedInferenceDurationMs}ms)."
                else ->
                    "Inference cadence delayed (last valid result ${inferenceAge}ms ago)."
            }
            return PerceptionHealthSnapshot(
                state = PerceptionHealthState.DEGRADED,
                reason = reason,
                analysisGeneration = input.analysisGeneration,
                lastFrameElapsedMs = input.lastFrameElapsedMs,
                lastValidInferenceElapsedMs = input.lastValidInferenceElapsedMs,
                frameAgeMs = frameAge,
                inferenceAgeMs = inferenceAge,
                consecutiveInferenceErrors = input.consecutiveInferenceErrors
            )
        }

        return PerceptionHealthSnapshot(
            state = PerceptionHealthState.OPERATIONAL,
            reason = "Operational (${input.lastDetectionCount} object(s); secondary assistive signal only).",
            analysisGeneration = input.analysisGeneration,
            lastFrameElapsedMs = input.lastFrameElapsedMs,
            lastValidInferenceElapsedMs = input.lastValidInferenceElapsedMs,
            frameAgeMs = frameAge,
            inferenceAgeMs = inferenceAge,
            consecutiveInferenceErrors = 0
        )
    }
}
