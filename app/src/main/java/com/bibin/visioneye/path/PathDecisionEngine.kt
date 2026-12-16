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

        val floorDecision = pickDirectionalSurface(
            leftRatio = left.floorRatio,
            centerRatio = center.floorRatio,
            rightRatio = right.floorRatio,
            minRatio = config.minConfirmedFloorRatio,
            centerTolerance = config.sidewalkCenterDominanceTolerance,
            aheadType = PathSurfaceType.FLOOR_AHEAD,
            leftType = PathSurfaceType.FLOOR_LEFT,
            rightType = PathSurfaceType.FLOOR_RIGHT
        )
        val sidewalkDecision = pickDirectionalSurface(
            leftRatio = left.sidewalkRatio,
            centerRatio = center.sidewalkRatio,
            rightRatio = right.sidewalkRatio,
            minRatio = config.minConfirmedSidewalkRatio,
            centerTolerance = config.sidewalkCenterDominanceTolerance,
            aheadType = PathSurfaceType.SIDEWALK_AHEAD,
            leftType = PathSurfaceType.SIDEWALK_LEFT,
            rightType = PathSurfaceType.SIDEWALK_RIGHT
        )

        if (floorDecision != null && sidewalkDecision != null) {
            val totalFloor = left.floorRatio + center.floorRatio + right.floorRatio
            val totalSidewalk = left.sidewalkRatio + center.sidewalkRatio + right.sidewalkRatio
            return if (totalFloor >= totalSidewalk) floorDecision else sidewalkDecision
        }
        if (floorDecision != null) return floorDecision
        if (sidewalkDecision != null) return sidewalkDecision

        val minRoad = config.minConfirmedRoadRatio
        val uncertainRoadFloor = (minRoad - config.uncertainRoadMargin).coerceAtLeast(0f)
        if (center.roadRatio >= minRoad) {
            return PathSurfaceType.ROAD_AHEAD
        }

        val uncertainFloorFloor = (config.minConfirmedFloorRatio - config.uncertainFloorMargin).coerceAtLeast(0f)
        val uncertainSidewalkFloor = (config.minConfirmedSidewalkRatio - config.uncertainSidewalkMargin).coerceAtLeast(0f)
        val maxFloor = maxOf(center.floorRatio, left.floorRatio, right.floorRatio)
        val maxSidewalk = maxOf(center.sidewalkRatio, left.sidewalkRatio, right.sidewalkRatio)

        // Borderline floor, sidewalk, or road evidence is suppressed as uncertain rather than confirmed
        if (maxFloor >= uncertainFloorFloor ||
            maxSidewalk >= uncertainSidewalkFloor ||
            center.roadRatio >= uncertainRoadFloor
        ) {
            return PathSurfaceType.UNCERTAIN
        }

        return PathSurfaceType.NO_PATH
    }

    private fun pickDirectionalSurface(
        leftRatio: Float,
        centerRatio: Float,
        rightRatio: Float,
        minRatio: Float,
        centerTolerance: Float,
        aheadType: PathSurfaceType,
        leftType: PathSurfaceType,
        rightType: PathSurfaceType
    ): PathSurfaceType? {
        if (centerRatio >= minRatio &&
            centerRatio >= leftRatio - centerTolerance &&
            centerRatio >= rightRatio - centerTolerance
        ) {
            return aheadType
        }
        if (leftRatio >= minRatio && leftRatio >= rightRatio) {
            return leftType
        }
        if (rightRatio >= minRatio) {
            return rightType
        }
        return null
    }

    fun reset() = synchronized(lock) {
        pendingSurface = null
        pendingStreak = 0
        confirmedSurface = PathSurfaceType.UNCERTAIN
        lastAnnouncedSurface = null
        lastAnnouncementTimestampMs = Long.MIN_VALUE
    }
}
