package com.bibin.visioneye.ai.benchmark

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.GpuFailureCategory
import com.bibin.visioneye.ai.InferenceBackend
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure comparison & report-formatting helpers for CPU vs experimental GPU evaluations.
 */
object BackendComparisonHelper {

    const val PROVISIONAL_MIN_IOU = 0.90
    const val PROVISIONAL_MAX_CONF_DIFF = 0.05f
    const val HIGH_CONFIDENCE_CENTRAL_THRESHOLD = 0.50f
    const val CENTRAL_LEFT_BOUNDARY = 0.33f
    const val CENTRAL_RIGHT_BOUNDARY = 0.67f

    /**
     * Compares raw Float32 output tensors from CPU reference and GPU candidate on the same frame.
     */
    fun compareRawOutputs(
        cpuOutputShape: List<Int>,
        cpuRaw: FloatArray,
        cpuNonFinite: Int,
        gpuOutputShape: List<Int>,
        gpuRaw: FloatArray,
        gpuNonFinite: Int
    ): RawOutputComparisonResult {
        val shapesMatch = cpuOutputShape == gpuOutputShape && cpuRaw.size == gpuRaw.size
        val count = min(cpuRaw.size, gpuRaw.size)
        if (!shapesMatch || count == 0) {
            return RawOutputComparisonResult(
                cpuOutputShape = cpuOutputShape,
                gpuOutputShape = gpuOutputShape,
                shapesMatch = false,
                elementCount = max(cpuRaw.size, gpuRaw.size),
                cpuNonFiniteCount = cpuNonFinite,
                gpuNonFiniteCount = gpuNonFinite,
                maxAbsDiff = Float.POSITIVE_INFINITY,
                meanAbsDiff = Double.POSITIVE_INFINITY,
                rmse = Double.POSITIVE_INFINITY
            )
        }

        var maxAbsDiff = 0f
        var sumAbsDiff = 0.0
        var sumSqDiff = 0.0
        for (i in 0 until count) {
            val a = cpuRaw[i]
            val b = gpuRaw[i]
            if (!a.isFinite() || !b.isFinite()) {
                maxAbsDiff = Float.POSITIVE_INFINITY
                sumAbsDiff = Double.POSITIVE_INFINITY
                sumSqDiff = Double.POSITIVE_INFINITY
                break
            }
            val diff = abs(a - b)
            if (diff > maxAbsDiff) maxAbsDiff = diff
            sumAbsDiff += diff.toDouble()
            sumSqDiff += diff.toDouble() * diff.toDouble()
        }

        val meanAbs = if (sumAbsDiff.isFinite()) sumAbsDiff / count.toDouble() else Double.POSITIVE_INFINITY
        val rmse = if (sumSqDiff.isFinite()) sqrt(sumSqDiff / count.toDouble()) else Double.POSITIVE_INFINITY

        return RawOutputComparisonResult(
            cpuOutputShape = cpuOutputShape,
            gpuOutputShape = gpuOutputShape,
            shapesMatch = true,
            elementCount = count,
            cpuNonFiniteCount = cpuNonFinite,
            gpuNonFiniteCount = gpuNonFinite,
            maxAbsDiff = maxAbsDiff,
            meanAbsDiff = meanAbs,
            rmse = rmse
        )
    }

    /**
     * Class-aware detection matching with M1.3C-A provisional thresholds:
     * same class ID, matched-box IoU >= 0.90, abs confidence diff <= 0.05.
     *
     * Never classifies 0 vs 0 detections as meaningful equivalence.
     */
    fun compareBackendDetections(
        reference: List<Detection>,
        candidate: List<Detection>,
        minMatchedIoU: Double = PROVISIONAL_MIN_IOU,
        maxConfidenceDiff: Float = PROVISIONAL_MAX_CONF_DIFF
    ): BackendDetectionConsistencyResult {
        if (reference.isEmpty() && candidate.isEmpty()) {
            return BackendDetectionConsistencyResult(
                cpuCount = 0,
                gpuCount = 0,
                cpuClassIds = emptyList(),
                gpuClassIds = emptyList(),
                matchedPairs = emptyList(),
                unmatchedReference = emptyList(),
                unmatchedCandidate = emptyList(),
                missingHighConfidenceCentralDetections = emptyList(),
                classOverlapRatio = 0.0,
                meanMatchedIoU = 0.0,
                minMatchedIoU = 0.0,
                maxConfidenceDiff = 0f,
                hasNonEmptyDetections = false,
                meetsEquivalenceCriteria = false,
                minIouThreshold = minMatchedIoU,
                maxConfidenceDiffThreshold = maxConfidenceDiff,
                evidenceNote = "ZERO_DETECTIONS: Both CPU and GPU produced 0 detections; " +
                    "not classified as meaningful detection equivalence. Capture a recognizable object."
            )
        }

        // Compute class-ID multiset intersection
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

        // Greedy best-IoU same-class matching
        val usedCandidate = BooleanArray(candidate.size)
        val matched = mutableListOf<MatchedDetectionPair>()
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
                val pair = MatchedDetectionPair(
                    classId = ref.classId,
                    label = ref.label,
                    cpuConfidence = ref.confidence,
                    gpuConfidence = cand.confidence,
                    confidenceDiff = confDiff,
                    iou = bestIou,
                    cpuBox = ref.boundingBox,
                    gpuBox = cand.boundingBox
                )
                matched.add(pair)
                if (isHighConfidenceCentral(ref) &&
                    (bestIou < minMatchedIoU || confDiff > maxConfidenceDiff)
                ) {
                    missingCentral.add(ref)
                }
            } else {
                unmatchedRef.add(ref)
                if (isHighConfidenceCentral(ref)) {
                    missingCentral.add(ref)
                }
            }
        }

        val unmatchedCand = candidate.filterIndexed { idx, _ -> !usedCandidate[idx] }
        val meanIou = if (matched.isNotEmpty()) matched.map { it.iou.toDouble() }.average() else 0.0
        val minIou = if (matched.isNotEmpty()) matched.minOf { it.iou.toDouble() } else 0.0
        val maxConf = if (matched.isNotEmpty()) matched.maxOf { it.confidenceDiff } else 0f

        val allMatchedPass = matched.isNotEmpty() &&
            matched.all { it.iou >= minMatchedIoU && it.confidenceDiff <= maxConfidenceDiff }
        val meetsCriteria = unmatchedRef.isEmpty() &&
            unmatchedCand.isEmpty() &&
            missingCentral.isEmpty() &&
            allMatchedPass

        val note = buildString {
            append("NON_EMPTY_DETECTIONS: CPU=${reference.size}, GPU=${candidate.size}, ")
            append("matched=${matched.size}, unmatchedCpu=${unmatchedRef.size}, unmatchedGpu=${unmatchedCand.size}, ")
            append("missingHighConfCentral=${missingCentral.size}. ")
            append(
                if (meetsCriteria) {
                    "Passes provisional single-frame thresholds (IoU>=${fmt(minMatchedIoU)}, confDiff<=${fmt(maxConfidenceDiff.toDouble())}); " +
                        "not sufficient alone for real-world safety validation."
                } else {
                    "Deviations detected against provisional thresholds (IoU>=${fmt(minMatchedIoU)}, confDiff<=${fmt(maxConfidenceDiff.toDouble())})."
                }
            )
        }

        return BackendDetectionConsistencyResult(
            cpuCount = reference.size,
            gpuCount = candidate.size,
            cpuClassIds = reference.map { it.classId },
            gpuClassIds = candidate.map { it.classId },
            matchedPairs = matched,
            unmatchedReference = unmatchedRef,
            unmatchedCandidate = unmatchedCand,
            missingHighConfidenceCentralDetections = missingCentral,
            classOverlapRatio = classOverlap,
            meanMatchedIoU = meanIou,
            minMatchedIoU = minIou,
            maxConfidenceDiff = maxConf,
            hasNonEmptyDetections = true,
            meetsEquivalenceCriteria = meetsCriteria,
            minIouThreshold = minMatchedIoU,
            maxConfidenceDiffThreshold = maxConfidenceDiff,
            evidenceNote = note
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

    fun formatBackendReportSection(snapshot: BenchmarkUiState): String = buildString {
        appendLine("[Experimental GPU Acceleration Status]")
        val bs = snapshot.backendStatus
        appendLine("Requested Backend: ${bs.requestedBackend.name} | Active Backend: ${bs.activeBackend.name} | Init State: ${bs.initState.name}")
        appendLine("CPU Production Threads: ${bs.cpuThreadCount}")
        appendLine("Precision Configuration: ${bs.precisionConfig}")
        appendLine("Delegate Activation: ${bs.delegateActivationResult}")
        appendLine("Owner Thread: ${bs.ownerThreadName ?: "Unavailable (GPU session not initialized)"}")
        appendLine("GPU Init Duration: ${bs.initializationDurationMs?.let { "${fmt(it)} ms" } ?: "Unavailable"}")
        bs.compatibilityResult?.let { c ->
            appendLine("CompatibilityList: supported=${c.isSupported}, checkedOn=${c.checkedOnThread}, details=${c.details}")
            if (c.errorMessage != null) appendLine("Compatibility Error: ${c.errorMessage}")
        } ?: appendLine("CompatibilityList: Not checked.")
        if (bs.failureCategory != GpuFailureCategory.NONE || bs.failureReason != null) {
            appendLine("Backend Failure: [${bs.failureCategory.name}] ${bs.failureReason ?: "Unknown"}")
        }
        appendLine("GPU Utilization / Delegated Op Count / GPU Memory: Unavailable (not exposed by TFLite 2.16.1 Java API)")
        appendLine()

        appendLine("[Controlled CPU vs GPU Comparison]")
        val ctrl = snapshot.controlledBackendComparison
        if (ctrl == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${ctrl.sourceLabel} (${ctrl.frameWidth}x${ctrl.frameHeight}) | Order: ${ctrl.executionOrder.joinToString(" -> ") { it.name }} (repeats=${ctrl.repeatsPerBackend})")
            appendLine("Summary: CPU meanInterp=${fmt(ctrl.cpuInterpreterMeanMs)}ms meanDet=${fmt(ctrl.cpuDetectorMeanMs)}ms | GPU meanInterp=${ctrl.gpuInterpreterMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} meanDet=${ctrl.gpuDetectorMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} | GPU failed=${ctrl.gpuFailedCount}")
            appendLine("Thermal (start -> end): ${ctrl.startThermal?.thermalStatusLabel ?: "Unavailable"} -> ${ctrl.endThermal?.thermalStatusLabel ?: "Unavailable"} | BatteryTempC: ${ctrl.startThermal?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"} -> ${ctrl.endThermal?.batteryTempCelsius?.let { fmt1(it.toDouble()) } ?: "Unavailable"}")
            for (leg in ctrl.legs) {
                appendLine("- Leg #${leg.legIndex} [${leg.backend.name}] init=${leg.initializationDurationMs?.let { "${fmt(it)}ms" } ?: "N/A"} warmup=${leg.warmupIterations} ok=${leg.successfulIterations}/${leg.measuredIterations} failed=${leg.failedIterations}")
                appendLine("  activation=${leg.activationResult} | precision=${leg.precisionConfig}")
                if (leg.runtimeError != null) {
                    appendLine("  error=[${leg.failureCategory.name}] ${leg.runtimeError}")
                }
                appendLine("  tensorPrep: ${fmtDist(leg.stageLatencies.tensorPrep)}")
                appendLine("  interpreter: ${fmtDist(leg.stageLatencies.interpreter)}")
                appendLine("  detectorTotal: ${fmtDist(leg.stageLatencies.detectorTotal)}")
                appendLine("  knownScratchMem: ${leg.scratchMemoryBytes} bytes | gpuMem: ${leg.gpuMemoryUsageNote}")
            }
            ctrl.consistency?.let { appendConsistencyLines(it) }
            appendLine("Note: ${ctrl.comparisonNote}")
        }
        appendLine()

        appendLine("[Same-Frame CPU vs GPU Correctness Verification]")
        val sf = snapshot.sameFrameBackendVerification
        if (sf == null) {
            appendLine("Not run.")
        } else {
            appendLine("Source: ${sf.frameSourceLabel} (${sf.frameWidth}x${sf.frameHeight}, rot=${sf.rotationDegrees})")
            appendLine("GPU Activation: state=${sf.backendStatus.initState.name}, precision=${sf.backendStatus.precisionConfig}")
            if (sf.gpuErrorMessage != null) {
                appendLine("GPU Error: [${sf.gpuFailureCategory.name}] ${sf.gpuErrorMessage}")
            }
            sf.inputTensorEquivalence?.let { eq ->
                appendLine("Input Tensor Equivalence: elements=${eq.elementCount}, bitwiseEqual=${eq.isBitwiseEqual}, maxAbsDiff=${eq.maxAbsDiff}, mismatched=${eq.mismatchedElements}")
            }
            sf.rawOutputComparison?.let { raw ->
                appendLine("Raw Output Comparison: cpuShape=${raw.cpuOutputShape}, gpuShape=${raw.gpuOutputShape}, shapesMatch=${raw.shapesMatch}, cpuNonFinite=${raw.cpuNonFiniteCount}, gpuNonFinite=${raw.gpuNonFiniteCount}, maxAbsDiff=${raw.maxAbsDiff}, meanAbsDiff=${fmt(raw.meanAbsDiff)}, rmse=${fmt(raw.rmse)}")
            }
            appendLine("CPU Latency: interp=${fmt(sf.cpuResult.interpreterNs / 1_000_000.0)}ms, detTotal=${fmt(sf.cpuResult.detectorTotalNs / 1_000_000.0)}ms, dets=${sf.cpuResult.detections.size}")
            sf.gpuResult?.let { gr ->
                appendLine("GPU Latency: interp=${fmt(gr.interpreterNs / 1_000_000.0)}ms, detTotal=${fmt(gr.detectorTotalNs / 1_000_000.0)}ms, dets=${gr.detections.size}")
            }
            sf.detectionConsistency?.let { appendConsistencyLines(it) }
            appendLine("Note: ${sf.verificationNote}")
        }
        appendLine()

        appendLine("[Live Phone-Camera CPU vs GPU Comparison]")
        val liveCmp = snapshot.liveBackendComparison
        if (liveCmp == null) {
            appendLine("Not run.")
        } else {
            appendLine("Order: ${liveCmp.executionOrder.joinToString(" -> ") { it.name }} (repeats=${liveCmp.repeatsPerBackend}, scheduler=${if (liveCmp.schedulerTargetFpsConfigured > 0.0) "${liveCmp.schedulerTargetFpsConfigured} FPS" else "Unthrottled"})")
            appendLine("Summary: CPU meanInterp=${fmt(liveCmp.cpuInterpreterMeanMs)}ms meanDet=${fmt(liveCmp.cpuDetectorMeanMs)}ms (${fmt1(liveCmp.cpuCompletedFps)} FPS) | GPU meanInterp=${liveCmp.gpuInterpreterMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} meanDet=${liveCmp.gpuDetectorMeanMs?.let { "${fmt(it)}ms" } ?: "Unavailable"} (${liveCmp.gpuCompletedFps?.let { "${fmt1(it)} FPS" } ?: "Unavailable"}) | gpuFailed=${liveCmp.gpuTotalFailedFrames}")
            for (leg in liveCmp.legs) {
                val s = leg.summary
                appendLine("- Leg #${leg.legIndex} [${leg.backend.name}] init=${leg.initializationDurationMs?.let { "${fmt(it)}ms" } ?: "N/A"} completed=${s.completedFrames} (${fmt1(s.completedFps)} FPS) delivered=${s.receivedFrames} admitted=${s.admittedFrames} appSkipped=${s.droppedFrames} failed=${s.failedFrames}")
                if (leg.runtimeError != null) appendLine("  error=[${leg.failureCategory.name}] ${leg.runtimeError}")
                appendLine("  interpreter: ${fmtDist(s.stageLatencies.interpreter)}")
                appendLine("  detectorTotal: ${fmtDist(s.stageLatencies.detectorTotal)}")
                appendLine("  totalFrameProcessing: ${fmtDist(s.stageLatencies.totalFrameProcessing)}")
                appendLine("  arrivalToPublication: ${fmtDist(s.freshnessLatencies.arrivalToPublicationMs)}")
            }
            appendLine("Note: ${liveCmp.comparisonNote}")
        }
        appendLine()

        appendLine("[Sustained Experimental GPU Benchmark]")
        val susGpu = snapshot.sustainedGpuSummary
        if (susGpu == null) {
            appendLine("Not run.")
        } else {
            appendLine("Backend State: requested=${susGpu.backendStatus.requestedBackend.name}, activeAtRun=${susGpu.backendStatus.activeBackend.name}, state=${susGpu.backendStatus.initState.name}")
            appendLine("Failed Inferences: ${susGpu.totalFailedInferences} | Thermal Progression: ${susGpu.thermalProgression}")
            if (susGpu.stoppedEarlyReason != null) {
                appendLine("Stopped Early: ${susGpu.stoppedEarlyReason}")
            }
            susGpu.earlyWindow?.let { e ->
                appendLine("Early: ${e.windowLabel} | samples=${e.sampleCount} | fps=${fmt1(e.completedFps)} | det=${fmtDist(e.detectorTotal)} | interp=${fmtDist(e.interpreter)}")
            }
            susGpu.lateWindow?.let { l ->
                appendLine("Late: ${l.windowLabel} | samples=${l.sampleCount} | fps=${fmt1(l.completedFps)} | det=${fmtDist(l.detectorTotal)} | interp=${fmtDist(l.interpreter)}")
            }
        }
    }

    private fun StringBuilder.appendConsistencyLines(c: BackendDetectionConsistencyResult) {
        appendLine(
            "Detection Consistency: cpuCount=${c.cpuCount} ${c.cpuClassIds}, gpuCount=${c.gpuCount} ${c.gpuClassIds}, " +
                "matched=${c.matchedPairs.size}, classOverlap=${fmt(c.classOverlapRatio * 100)}%, " +
                "meanIoU=${fmt(c.meanMatchedIoU)}, minIoU=${fmt(c.minMatchedIoU)}, maxConfDiff=${fmt(c.maxConfidenceDiff.toDouble())}, " +
                "meetsCriteria=${c.meetsEquivalenceCriteria}"
        )
        for (p in c.matchedPairs) {
            appendLine(
                "  match: class=${p.classId}(${p.label}) iou=${fmt(p.iou.toDouble())} " +
                    "cpuConf=${fmt(p.cpuConfidence.toDouble())} gpuConf=${fmt(p.gpuConfidence.toDouble())} diff=${fmt(p.confidenceDiff.toDouble())}"
            )
        }
        for (u in c.unmatchedReference) {
            appendLine("  unmatchedCpu: class=${u.classId}(${u.label}) conf=${fmt(u.confidence.toDouble())} box=${u.boundingBox}")
        }
        for (u in c.unmatchedCandidate) {
            appendLine("  unmatchedGpu: class=${u.classId}(${u.label}) conf=${fmt(u.confidence.toDouble())} box=${u.boundingBox}")
        }
        if (c.missingHighConfidenceCentralDetections.isNotEmpty()) {
            appendLine("  WARNING missingHighConfCentral: ${c.missingHighConfidenceCentralDetections.map { "${it.label}(${fmt(it.confidence.toDouble())})" }}")
        }
        appendLine("Consistency Note: ${c.evidenceNote}")
    }

    private fun fmtDist(d: LatencyDistributionSnapshot): String =
        if (d.sampleCount == 0) "Unavailable (n=0)"
        else "n=${d.sampleCount} (rollingWindow=${d.windowSampleCount}) min=${fmt(d.minMs)} mean=${fmt(d.meanMs)} p50=${fmt(d.p50Ms)} p90=${fmt(d.p90Ms)} p95=${fmt(d.p95Ms)} max=${fmt(d.maxMs)}"

    private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
}
