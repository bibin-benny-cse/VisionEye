package com.bibin.visioneye.camera.frame

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Snapshot of the latest frame verified by [DiagnosticFrameConsumer] without ML inference or Bitmap conversion.
 */
data class DiagnosticFrameSummary(
    val processedCount: Long = 0L,
    val lastSource: VisionFrameSource? = null,
    val lastFormat: VisionPixelFormat? = null,
    val lastWidth: Int = 0,
    val lastHeight: Int = 0,
    val lastRotationDegrees: Int = 0,
    val lastPayloadBytes: Int = 0,
    val lastError: String? = null
)

/**
 * Diagnostic-only [VisionFrameAnalyzer] used in Phase 2B to validate Direct UVC [VisionFrame]
 * delivery through [com.bibin.visioneye.camera.FrameAnalysisDispatcher] without running YOLO,
 * generating obstacle speech, or allocating Bitmaps.
 */
class DiagnosticFrameConsumer : VisionFrameAnalyzer {

    private val _summary = MutableStateFlow(DiagnosticFrameSummary())
    val summary: StateFlow<DiagnosticFrameSummary> = _summary.asStateFlow()

    override fun analyze(frame: VisionFrame) {
        if (frame.isReleased) return
        try {
            val payloadBytes = when (val data = frame.readData()) {
                is VisionFrameData.Nv21 -> data.bytes.size
                is VisionFrameData.Rgba8888 -> data.bytes.size
                is VisionFrameData.Yuv420_888 ->
                    data.yPlane.buffer.remaining() +
                        data.uPlane.buffer.remaining() +
                        data.vPlane.buffer.remaining()
            }
            val current = _summary.value
            _summary.value = DiagnosticFrameSummary(
                processedCount = current.processedCount + 1L,
                lastSource = frame.source,
                lastFormat = frame.format,
                lastWidth = frame.width,
                lastHeight = frame.height,
                lastRotationDegrees = frame.rotationDegrees,
                lastPayloadBytes = payloadBytes,
                lastError = null
            )
        } catch (t: Throwable) {
            _summary.value = _summary.value.copy(
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
        }
    }

    fun reset() {
        _summary.value = DiagnosticFrameSummary()
    }
}
