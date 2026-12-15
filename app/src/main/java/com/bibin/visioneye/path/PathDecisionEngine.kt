package com.bibin.visioneye.path

/**
 * Outcome produced by [PathDecisionEngine] for one segmentation cycle.
 */
data class PathDecisionResult(
    val confirmedSurface: PathSurfaceType,
    val surfaceDescription: String,
    val spokenAnnouncement: String?
)

/**
 * Classifies lower-image sidewalk/road ratios into stable, conservative spoken cues.
 *
 * Rules:
 * - Sidewalk coverage must exceed [PathConfig.minConfirmedSidewalkRatio] to be confirmed.
 * - Borderline ambiguous detections ([PathSurfaceType.UNCERTAIN]) suppress speech cleanly.
 * - Road pixels are reported strictly as [PathSurfaceType.ROAD_AHEAD], never as pedestrian-safe.
 * - Brief consecutive-frame persistence avoids announcement flicker; unchanged states do not repeat.
 */
class PathDecisionEngine(
    val config: PathConfig = PathConfig()
) {
    private val lock = Any()
    private var pendingSurface: PathSurfaceType? = null
    private var pendingStreak: Int = 0
    private var confirmedSurface: PathSurfaceType = PathSurfaceType.UNCERTAIN
    private var lastAnnouncedSurface: PathSurfaceType? = null
    private var lastAnnouncementTimestampMs: Long = Long.MIN_VALUE

    fun process(
        output: PathSegmentationOutput,
        timestampMs: Long
    ): PathDecisionResult = synchronized(lock) {
        val rawSurface = classifyRawSurface(output)

        if (rawSurface == pendingSurface) {
            pendingStreak++
        } else {
            pendingSurface = rawSurface
            pendingStreak = 1
        }

        if (pendingStreak >= config.stabilityFramesRequired && rawSurface != confirmedSurface) {
            confirmedSurface = rawSurface
        }

        val candidatePhrase = confirmedSurface.spokenPhrase
        val cooldownElapsed = lastAnnouncementTimestampMs == Long.MIN_VALUE ||
            (timestampMs - lastAnnouncementTimestampMs) >= config.announcementCooldownMs

        val shouldSpeak = candidatePhrase != null &&
            confirmedSurface != PathSurfaceType.UNCERTAIN &&
            confirmedSurface != lastAnnouncedSurface &&
            (lastAnnouncementTimestampMs == Long.MIN_VALUE || cooldownElapsed)

        val spoken = if (shouldSpeak) {
            lastAnnouncedSurface = confirmedSurface
            lastAnnouncementTimestampMs = timestampMs
            candidatePhrase
        } else {
            null
        }

        PathDecisionResult(
            confirmedSurface = confirmedSurface,
            surfaceDescription = confirmedSurface.displayLabel,
            spokenAnnouncement = spoken
        )
    }

    fun classifyRawSurface(output: PathSegmentationOutput): PathSurfaceType {
        val left = output.left
        val center = output.center
        val right = output.right

        val minSidewalk = config.minConfirmedSidewalkRatio
        val uncertainSidewalkFloor = (minSidewalk - config.uncertainSidewalkMargin).coerceAtLeast(0f)

        val centerSidewalk = center.sidewalkRatio
        val leftSidewalk = left.sidewalkRatio
        val rightSidewalk = right.sidewalkRatio
        val maxSidewalk = maxOf(centerSidewalk, leftSidewalk, rightSidewalk)

        if (centerSidewalk >= minSidewalk &&
            centerSidewalk >= leftSidewalk - config.sidewalkCenterDominanceTolerance &&
            centerSidewalk >= rightSidewalk - config.sidewalkCenterDominanceTolerance
        ) {
            return PathSurfaceType.SIDEWALK_AHEAD
        }
        if (leftSidewalk >= minSidewalk && leftSidewalk >= rightSidewalk) {
            return PathSurfaceType.SIDEWALK_LEFT
        }
        if (rightSidewalk >= minSidewalk) {
            return PathSurfaceType.SIDEWALK_RIGHT
        }

        val minRoad = config.minConfirmedRoadRatio
        val uncertainRoadFloor = (minRoad - config.uncertainRoadMargin).coerceAtLeast(0f)
        if (center.roadRatio >= minRoad) {
            return PathSurfaceType.ROAD_AHEAD
        }

        // Borderline sidewalk or road evidence is suppressed as uncertain rather than presented as confirmed
        if (maxSidewalk >= uncertainSidewalkFloor || center.roadRatio >= uncertainRoadFloor) {
            return PathSurfaceType.UNCERTAIN
        }

        return PathSurfaceType.NO_SIDEWALK
    }

    fun reset() = synchronized(lock) {
        pendingSurface = null
        pendingStreak = 0
        confirmedSurface = PathSurfaceType.UNCERTAIN
        lastAnnouncedSurface = null
        lastAnnouncementTimestampMs = Long.MIN_VALUE
    }
}
