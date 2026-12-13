package com.bibin.visioneye.ai.benchmark

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Class-aware normalized-coordinate comparison & report formatting for YOLOv8n 640 vs 512.
 */
object ModelComparisonHelper {

    const val HIGH_CONFIDENCE_CENTRAL_THRESHOLD = 0.50f
    const val CENTRAL_LEFT_BOUNDARY = 0.33f
    const val CENTRAL_RIGHT_BOUNDARY = 0.67f
    const val CENTRAL_MATCH_MIN_IOU = 0.50f

    fun compareNormalizedDetections(
        reference: List<Detection>,
        candidate: List<Detection>
    ): ModelDetectionComparisonSummary {
        if (reference.isEmpty() && candidate.isEmpty()) {
            return ModelDetectionComparisonSummary(
                referenceCount = 0,
                candidateCount = 0,
                referenceClassIds = emptyList(),
                candidateClassIds = emptyList(),
                matchedPairs = emptyList(),
                unmatchedReference = emptyList(),
                additionalCandidate = emptyList(),
                missingHighConfidenceCentralObstacles = emptyList(),
                classOverlapRatio = 0.0,
                meanMatchedIoU = 0.0,
                minMatchedIoU = 0.0,
                maxConfidenceDiff = 0f,
                hasNonEmptyDetections = false,
                agreementNote = "ZERO_DETECTIONS: Both 640 reference and 512 candidate returned 0 detections; " +
                    "insufficient evidence of detection agreement. Point camera at recognizable obstacles."
            )
        }

        val baseCounts = mutableMapOf<Int, Int>()
        for (d in reference) {
            baseCounts[d.classId] = (baseCounts[d.classId] ?: 0) + 1
        }
        val remaining = baseCounts.toMutableMap()
        var sharedClasses = 0
        for (d in candidate) {
            val avail = remaining[d.classId] ?: 0
            if (avail > 0) {
                sharedClasses++
                remaining[d.classId] = avail - 1
            }
        }
        val maxSize = max(reference.size, candidate.size).coerceAtLeast(1)
        val classOverlap = sharedClasses.toDouble() / maxSize.toDouble()

        val usedCandidate = BooleanArray(candidate.size)
        val matched = mutableListOf<MatchedModelDetection>()
        val unmatchedRef = mutableListOf<Detection>()
        val missingCentral = mutableListOf<Detection>()

        for (ref in reference) {
            var bestIdx = -1
            var bestIou = -1f
            for (i in candidate.indices) {
                if (usedCandidate[i] || candidate[i].classId != ref.classId) continue
                val iou = computeIoU(ref.boundingBox, candidate[i].boundingBox)
                if (iou > bestIou) {
                    bestIou = iou
                    bestIdx = i
                }
            }
            if (bestIdx >= 0 && bestIou > 0f) {
                usedCandidate[bestIdx] = true
                val cand = candidate[bestIdx]
                val confDiff = abs(ref.confidence - cand.confidence)
                matched.add(
                    MatchedModelDetection(
                        classId = ref.classId,
                        label = ref.label,
                        referenceConfidence = ref.confidence,
                        candidateConfidence = cand.confidence,
                        confidenceDiff = confDiff,
                        iou = bestIou,
                        referenceBox = ref.boundingBox,
                        candidateBox = cand.boundingBox
                    )
                )
                if (isHighConfidenceCentral(ref) && bestIou < CENTRAL_MATCH_MIN_IOU) {
                    missingCentral.add(ref)
                }
            } else {
                unmatchedRef.add(ref)
                if (isHighConfidenceCentral(ref)) {
                    missingCentral.add(ref)
                }
            }
        }

        val additionalCand = candidate.filterIndexed { idx, _ -> !usedCandidate[idx] }
        val meanIou = if (matched.isNotEmpty()) matched.map { it.iou.toDouble() }.average() else 0.0
        val minIou = if (matched.isNotEmpty()) matched.minOf { it.iou.toDouble() } else 0.0
        val maxConf = if (matched.isNotEmpty()) matched.maxOf { it.confidenceDiff } else 0f

        val note = buildString {
            append("NON_EMPTY_AGREEMENT (vs 640 reference, not ground-truth accuracy): ")
            append("ref640=${reference.size}, cand512=${candidate.size}, matched=${matched.size}, ")
            append("unmatchedRef=${unmatchedRef.size}, additionalCand=${additionalCand.size}, ")
            append("missingHighConfCentral=${missingCentral.size}, meanIoU=${fmt(meanIou)}.")
        }

        return ModelDetectionComparisonSummary(
            referenceCount = reference.size,
            candidateCount = candidate.size,
            referenceClassIds = reference.map { it.classId },
            candidateClassIds = candidate.map { it.classId },
            matchedPairs = matched,
            unmatchedReference = unmatchedRef,
            additionalCandidate = additionalCand,
            missingHighConfidenceCentralObstacles = missingCentral,
            classOverlapRatio = classOverlap,
            meanMatchedIoU = meanIou,
            minMatchedIoU = minIou,
            maxConfidenceDiff = maxConf,
            hasNonEmptyDetections = true,
            agreementNote = note
        )
    }

    private fun isHighConfidenceCentral(d: Detection): Boolean =
        d.confidence >= HIGH_CONFIDENCE_CENTRAL_THRESHOLD &&
            d.boundingBox.centerX in CENTRAL_LEFT_BOUNDARY..CENTRAL_RIGHT_BOUNDARY

    private fun computeIoU(a: BoundingBox, b: BoundingBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val w = max(0f, interRight - interLeft)
        val h = max(0f, interBottom - interTop)
        val inter = w * h
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        val union = areaA + areaB - inter
        return if (union > 0f) inter / union else 0f
    }

    fun formatModelComparisonReportSection(snapshot: BenchmarkUiState): String = buildString {
        appendLine("[M1.3C-A Historical GPU Evaluation Outcome]")
        appendLine("POCO F5 CompatibilityList: false | Controlled GPU measurement failed (1 failure, latencies unavailable).")
        appendLine("Experimental GPU integration removed in M1.3C-B; CPU 4T production baseline preserved.")
        appendLine()

        appendLine("[Controlled 640 vs 512 CPU Model Comparison]")
        val ctrl = snapshot.controlledModelComparison
        if (ctrl == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${ctrl.sourceLabel} (${ctrl.frameWidth}x${ctrl.frameHeight}) | Order: ${ctrl.executionOrder.joinToString(" -> ") { it.id }} (repeats=${ctrl.repeatsPerVariant})")
            appendLine("Summary: 640 meanInterp=${fmt(ctrl.ref640InterpreterMeanMs)}ms meanDet=${fmt(ctrl.ref640DetectorMeanMs)}ms | 512 meanInterp=${ctrl.cand512InterpreterMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} meanDet=${ctrl.cand512DetectorMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} | 512 fails=${ctrl.cand512FailedCount}")
            appendLine("Thermal (start -> end): ${ctrl.startThermal?.thermalStatusLabel ?: "Unavailable"} -> ${ctrl.endThermal?.thermalStatusLabel ?: "Unavailable"} | BatteryTempC: ${ctrl.startThermal?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"} -> ${ctrl.endThermal?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"}")
            for (leg in ctrl.legs) {
                appendLine("- Leg #${leg.legIndex} [${leg.variant.id}] asset=${leg.assetPath} size=${leg.modelAssetSizeBytes ?: "Unavailable"}B layout=${leg.inputLayout} in=${leg.inputShape} out=${leg.outputShape}")
                appendLine("  init=${leg.initializationDurationMs?.let { "${fmt(it)}ms" } ?: "N/A"} threads=${leg.cpuThreadCount} warmup=${leg.warmupIterations} ok=${leg.successfulIterations}/${leg.measuredIterations} failed=${leg.failedIterations} scratch=${leg.scratchMemoryBytes}B")
                if (leg.errorMessage != null) appendLine("  error=${leg.errorMessage}")
                appendLine("  tensorPrep: ${fmtDist(leg.stageLatencies.tensorPrep)}")
                appendLine("  interpreter: ${fmtDist(leg.stageLatencies.interpreter)}")
                appendLine("  detectorTotal: ${fmtDist(leg.stageLatencies.detectorTotal)}")
            }
            ctrl.detectionComparison?.let { appendAgreementLines(it) }
            appendLine("Note: ${ctrl.comparisonNote}")
        }
        appendLine()

        appendLine("[Same-Frame 640 vs 512 Detection Comparison]")
        val sf = snapshot.sameFrameModelComparison
        if (sf == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${sf.frameSourceLabel} (${sf.frameWidth}x${sf.frameHeight}, rot=${sf.rotationDegrees})")
            sf.ref640Metadata?.let { m ->
                appendLine("640 Model: ${m.modelPath} size=${m.modelAssetSizeBytes ?: "Unavailable"}B layout=${m.modelInputLayout} in=${m.modelInputShape} out=${m.modelOutputShape}")
            }
            sf.cand512Metadata?.let { m ->
                appendLine("512 Model: ${m.modelPath} size=${m.modelAssetSizeBytes ?: "Unavailable"}B layout=${m.modelInputLayout} in=${m.modelInputShape} out=${m.modelOutputShape}")
            }
            if (sf.cand512ErrorMessage != null) {
                appendLine("512 Error: ${sf.cand512ErrorMessage}")
            }
            appendLine("640 Latency: tensorPrep=${fmt(sf.ref640Result.tensorPrepNs / 1_000_000.0)}ms interp=${fmt(sf.ref640Result.interpreterNs / 1_000_000.0)}ms detTotal=${fmt(sf.ref640Result.detectorTotalNs / 1_000_000.0)}ms dets=${sf.ref640Result.detections.size}")
            sf.cand512Result?.let { r ->
                appendLine("512 Latency: tensorPrep=${fmt(r.tensorPrepNs / 1_000_000.0)}ms interp=${fmt(r.interpreterNs / 1_000_000.0)}ms detTotal=${fmt(r.detectorTotalNs / 1_000_000.0)}ms dets=${r.detections.size}")
            }
            sf.detectionComparison?.let { appendAgreementLines(it) }
            appendLine("Note: ${sf.verificationNote}")
        }
        appendLine()

        appendLine("[Live Phone-Camera 640 vs 512 Comparison]")
        val liveCmp = snapshot.liveModelComparison
        if (liveCmp == null) {
            appendLine("Not run.")
        } else {
            appendLine("Order: ${liveCmp.executionOrder.joinToString(" -> ") { it.id }} (repeats=${liveCmp.repeatsPerVariant}, scheduler=${if (liveCmp.schedulerTargetFpsConfigured > 0.0) "${liveCmp.schedulerTargetFpsConfigured} FPS" else "Unthrottled"})")
            appendLine("Summary: 640 meanInterp=${fmt(liveCmp.ref640InterpreterMeanMs)}ms meanDet=${fmt(liveCmp.ref640DetectorMeanMs)}ms (${fmt1(liveCmp.ref640CompletedFps)} FPS) | 512 meanInterp=${liveCmp.cand512InterpreterMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} meanDet=${liveCmp.cand512DetectorMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} (${liveCmp.cand512CompletedFps?.let { "${fmt1(it)} FPS" } ?: "Unavailable"}) | 512 fails=${liveCmp.cand512FailedFrames}")
            for (leg in liveCmp.legs) {
                val s = leg.summary
                appendLine("- Leg #${leg.legIndex} [${leg.variant.id}] layout=${leg.inputLayout} out=${leg.outputShape} init=${leg.initializationDurationMs?.let { "${fmt(it)}ms" } ?: "N/A"} completed=${s.completedFrames} (${fmt1(s.completedFps)} FPS) appSkipped=${s.droppedFrames} failed=${s.failedFrames}")
                if (leg.errorMessage != null) appendLine("  error=${leg.errorMessage}")
                appendLine("  tensorPrep: ${fmtDist(s.stageLatencies.tensorPrep)}")
                appendLine("  interpreter: ${fmtDist(s.stageLatencies.interpreter)}")
                appendLine("  detectorTotal: ${fmtDist(s.stageLatencies.detectorTotal)}")
                appendLine("  totalFrameProcessing: ${fmtDist(s.stageLatencies.totalFrameProcessing)}")
                appendLine("  arrivalToPublication: ${fmtDist(s.freshnessLatencies.arrivalToPublicationMs)}")
            }
            appendLine("Note: ${liveCmp.comparisonNote}")
        }
    }

    private fun StringBuilder.appendAgreementLines(c: ModelDetectionComparisonSummary) {
        appendLine(
            "Detection Agreement: ref640=${c.referenceCount} ${c.referenceClassIds}, cand512=${c.candidateCount} ${c.candidateClassIds}, " +
                "matched=${c.matchedPairs.size}, classOverlap=${fmt(c.classOverlapRatio * 100)}%, " +
                "meanIoU=${fmt(c.meanMatchedIoU)}, minIoU=${fmt(c.minMatchedIoU)}, maxConfDiff=${fmt(c.maxConfidenceDiff.toDouble())}"
        )
        for (p in c.matchedPairs) {
            appendLine("  match: class=${p.classId}(${p.label}) iou=${fmt(p.iou.toDouble())} ref640=${fmt(p.referenceConfidence.toDouble())} cand512=${fmt(p.candidateConfidence.toDouble())} diff=${fmt(p.confidenceDiff.toDouble())}")
        }
        for (u in c.unmatchedReference) {
            appendLine("  unmatchedRef640: class=${u.classId}(${u.label}) conf=${fmt(u.confidence.toDouble())} box=${u.boundingBox}")
        }
        for (u in c.additionalCandidate) {
            appendLine("  additionalCand512: class=${u.classId}(${u.label}) conf=${fmt(u.confidence.toDouble())} box=${u.boundingBox}")
        }
        if (c.missingHighConfidenceCentralObstacles.isNotEmpty()) {
            appendLine("  WARNING missingHighConfCentral: ${c.missingHighConfidenceCentralObstacles.map { "${it.label}(${fmt(it.confidence.toDouble())})" }}")
        }
        appendLine("Agreement Note: ${c.agreementNote}")
    }

    private fun fmtDist(d: LatencyDistributionSnapshot): String =
        if (d.sampleCount == 0) "Unavailable (n=0)"
        else "n=${d.sampleCount} (rollingWindow=${d.windowSampleCount}) min=${fmt(d.minMs)} mean=${fmt(d.meanMs)} p50=${fmt(d.p50Ms)} p90=${fmt(d.p90Ms)} p95=${fmt(d.p95Ms)} max=${fmt(d.maxMs)}"

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
}
