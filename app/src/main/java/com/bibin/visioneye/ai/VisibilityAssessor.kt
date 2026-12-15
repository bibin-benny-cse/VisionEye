package com.bibin.visioneye.ai

import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.frame.VisionFrameData
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Coarse scene luminance assessment derived from bounded Y-plane frame samples.
 *
 * Provisional until calibrated under POCO F5 indoor/outdoor lighting tests.
 * Never implies detection accuracy or walking-path safety.
 */
enum class VisibilityStatus(val displayLabel: String) {
    UNKNOWN("Checking lighting"),
    ADEQUATE("Normal lighting"),
    LIMITED("Limited visibility")
}

/**
 * Centralized configuration for [VisibilityAssessor].
 * Thresholds are provisional engineering baselines pending physical POCO F5 validation.
 */
data class VisibilityConfig(
    val sampleGridSize: Int = 16,
    val lowLuminanceEnterThreshold: Float = 38f,
    val lowLuminanceExitThreshold: Float = 52f,
    val lowContrastStdDevThreshold: Float = 14f,
    val enterPersistenceFrames: Int = 5,
    val exitPersistenceFrames: Int = 4,
    val warningCooldownMs: Long = 20_000L
) {
    init {
        require(sampleGridSize in 4..64) { "sampleGridSize must be in 4..64" }
        require(lowLuminanceEnterThreshold < lowLuminanceExitThreshold) {
            "Hysteresis requires enter ($lowLuminanceEnterThreshold) < exit ($lowLuminanceExitThreshold)"
        }
        require(enterPersistenceFrames >= 1 && exitPersistenceFrames >= 1) {
            "Persistence frame counts must be >= 1"
        }
    }
}

/**
 * Observable image-quality / visibility diagnostics without retaining camera buffers or images.
 */
data class VisibilityDiagnostics(
    val status: VisibilityStatus = VisibilityStatus.UNKNOWN,
    val meanLuma: Float? = null,
    val lumaStdDev: Float? = null,
    val warningActive: Boolean = false,
    val latestWarningMessage: String? = null,
    val lastSampleTimestampMs: Long = 0L,
    val lastSampleAgeMs: Long? = null,
    val sampleCount: Int = 0
)

/**
 * Result of updating [VisibilityAssessor] with one sampled frame.
 */
data class VisibilityEvaluation(
    val diagnostics: VisibilityDiagnostics,
    val shouldSpeakLimitedWarning: Boolean,
    val warningMessage: String? = null
)

/**
 * Lightweight, zero-Bitmap Y-plane luminance sampler with temporal hysteresis and warning cooldown.
 *
 * Designed for background execution inside [YoloFrameAnalyzer]. Never retains [VisionFrame] references.
 */
class VisibilityAssessor(
    val config: VisibilityConfig = VisibilityConfig()
) {
    private var currentStatus: VisibilityStatus = VisibilityStatus.UNKNOWN
    private var consecutiveLowFrames: Int = 0
    private var consecutiveAdequateFrames: Int = 0
    private var lastWarningSpokenAtMs: Long = Long.MIN_VALUE
    private var latestWarningMessage: String? = null

    fun assessFrame(frame: VisionFrame, timestampMs: Long): VisibilityEvaluation {
        if (frame.isReleased || frame.width <= 0 || frame.height <= 0) {
            return VisibilityEvaluation(
                diagnostics = currentDiagnostics(null, null, 0, timestampMs),
                shouldSpeakLimitedWarning = false
            )
        }
        val stats = extractLumaStats(frame) ?: return VisibilityEvaluation(
            diagnostics = currentDiagnostics(null, null, 0, timestampMs),
            shouldSpeakLimitedWarning = false
        )
        return assessStats(
            meanLuma = stats.meanLuma,
            stdDev = stats.stdDev,
            sampleCount = stats.sampleCount,
            timestampMs = timestampMs
        )
    }

    /**
     * Pure deterministic state-machine entry point for unit testing without Android buffers.
     */
    fun assessStats(
        meanLuma: Float,
        stdDev: Float,
        sampleCount: Int,
        timestampMs: Long
    ): VisibilityEvaluation {
        val isDarkSample = meanLuma <= config.lowLuminanceEnterThreshold ||
            (meanLuma <= config.lowLuminanceExitThreshold && stdDev <= config.lowContrastStdDevThreshold)

        val isBrightSample = meanLuma >= config.lowLuminanceExitThreshold &&
            stdDev > config.lowContrastStdDevThreshold * 0.75f

        var transitionedToLimited = false

        when (currentStatus) {
            VisibilityStatus.UNKNOWN, VisibilityStatus.ADEQUATE -> {
                if (isDarkSample) {
                    consecutiveLowFrames++
                    consecutiveAdequateFrames = 0
                    if (consecutiveLowFrames >= config.enterPersistenceFrames) {
                        currentStatus = VisibilityStatus.LIMITED
                        transitionedToLimited = true
                    }
                } else {
                    consecutiveLowFrames = 0
                    consecutiveAdequateFrames++
                    if (currentStatus == VisibilityStatus.UNKNOWN &&
                        consecutiveAdequateFrames >= 2
                    ) {
                        currentStatus = VisibilityStatus.ADEQUATE
                    }
                }
            }
            VisibilityStatus.LIMITED -> {
                if (isBrightSample) {
                    consecutiveAdequateFrames++
                    consecutiveLowFrames = 0
                    if (consecutiveAdequateFrames >= config.exitPersistenceFrames) {
                        currentStatus = VisibilityStatus.ADEQUATE
                        latestWarningMessage = null
                    }
                } else {
                    consecutiveAdequateFrames = 0
                }
            }
        }

        val cooldownElapsed = lastWarningSpokenAtMs == Long.MIN_VALUE ||
            (timestampMs - lastWarningSpokenAtMs) >= config.warningCooldownMs

        val shouldSpeak = transitionedToLimited && cooldownElapsed
        if (shouldSpeak) {
            lastWarningSpokenAtMs = timestampMs
            latestWarningMessage = LIMITED_VISIBILITY_WARNING
        }

        return VisibilityEvaluation(
            diagnostics = currentDiagnostics(meanLuma, stdDev, sampleCount, timestampMs),
            shouldSpeakLimitedWarning = shouldSpeak,
            warningMessage = if (shouldSpeak) LIMITED_VISIBILITY_WARNING else null
        )
    }

    fun reset() {
        currentStatus = VisibilityStatus.UNKNOWN
        consecutiveLowFrames = 0
        consecutiveAdequateFrames = 0
        lastWarningSpokenAtMs = Long.MIN_VALUE
        latestWarningMessage = null
    }

    private fun currentDiagnostics(
        meanLuma: Float?,
        stdDev: Float?,
        sampleCount: Int,
        timestampMs: Long
    ): VisibilityDiagnostics {
        return VisibilityDiagnostics(
            status = currentStatus,
            meanLuma = meanLuma,
            lumaStdDev = stdDev,
            warningActive = currentStatus == VisibilityStatus.LIMITED,
            latestWarningMessage = if (currentStatus == VisibilityStatus.LIMITED) {
                latestWarningMessage ?: LIMITED_VISIBILITY_WARNING
            } else {
                null
            },
            lastSampleTimestampMs = if (sampleCount > 0) timestampMs else 0L,
            lastSampleAgeMs = if (sampleCount > 0) 0L else null,
            sampleCount = sampleCount
        )
    }

    private data class LumaStats(
        val meanLuma: Float,
        val stdDev: Float,
        val sampleCount: Int
    )

    private fun extractLumaStats(frame: VisionFrame): LumaStats? {
        return try {
            val data = frame.readData()
            val w = frame.width
            val h = frame.height
            val grid = config.sampleGridSize
            val stepX = max(1, w / grid)
            val stepY = max(1, h / grid)

            var count = 0
            var sum = 0.0
            var sumSq = 0.0

            when (data) {
                is VisionFrameData.Yuv420_888 -> {
                    val yBuf = data.yPlane.buffer
                    val rowStride = data.yPlane.rowStride
                    val pixelStride = data.yPlane.pixelStride
                    val limit = yBuf.limit()
                    var y = stepY / 2
                    while (y < h && count < grid * grid) {
                        val rowBase = y * rowStride
                        var x = stepX / 2
                        while (x < w && count < grid * grid) {
                            val idx = rowBase + x * pixelStride
                            if (idx in 0 until limit) {
                                val luma = (yBuf.get(idx).toInt() and 0xFF).toDouble()
                                sum += luma
                                sumSq += luma * luma
                                count++
                            }
                            x += stepX
                        }
                        y += stepY
                    }
                }
                is VisionFrameData.Nv21 -> {
                    val bytes = data.bytes
                    val rowStride = data.rowStride
                    var y = stepY / 2
                    while (y < h && count < grid * grid) {
                        val rowBase = y * rowStride
                        var x = stepX / 2
                        while (x < w && count < grid * grid) {
                            val idx = rowBase + x
                            if (idx in bytes.indices) {
                                val luma = (bytes[idx].toInt() and 0xFF).toDouble()
                                sum += luma
                                sumSq += luma * luma
                                count++
                            }
                            x += stepX
                        }
                        y += stepY
                    }
                }
                is VisionFrameData.Rgba8888 -> return null
            }

            if (count == 0) return null
            val mean = sum / count
            val variance = max(0.0, (sumSq / count) - (mean * mean))
            LumaStats(
                meanLuma = mean.toFloat(),
                stdDev = sqrt(variance).toFloat(),
                sampleCount = count
            )
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val LIMITED_VISIBILITY_WARNING = "Visibility may be limited. Try better lighting."
    }
}
