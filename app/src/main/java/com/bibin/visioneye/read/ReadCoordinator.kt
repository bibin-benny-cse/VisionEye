package com.bibin.visioneye.read

import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechIdGenerator
import com.bibin.visioneye.speech.SpeechInterruptionPolicy
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import com.bibin.visioneye.speech.SpeechUtteranceListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Central coordinator for VisionEye READ mode.
 *
 * Implements the minimal, direct pipeline:
 * [Search Page] -> [Temporal Stability Check] -> [Automatic High-Res Capture] -> [Perspective Rectification] -> [Google ML Kit Latin OCR] -> [Structured Reading Order] -> [Sequential TTS Feedback]
 *
 * Adheres strictly to VisionEye principles:
 * - Reuses existing CameraX ImageAnalysis + ImageCapture
 * - Purely on-device processing
 * - Preserves exact recognized English text without spelling corrections or AI hallucination
 * - Offloads all inference, transformation, and OCR to background threads
 */
class ReadCoordinator(
    private val speechController: SpeechController? = null,
    val pageDetector: PageDetector = PageDetector(),
    val stabilityTracker: PageStabilityTracker = PageStabilityTracker(),
    val pageImageProcessor: PageImageProcessor = PageImageProcessor(),
    val ocrTextExtractor: OcrTextExtractor = OcrTextExtractor(),
    val textChunker: TextChunker = TextChunker(),
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    private val _readState = MutableStateFlow<ReadState>(ReadState.Searching)
    val readState: StateFlow<ReadState> = _readState.asStateFlow()

    internal var activeJob: Job? = null
    @Volatile
    private var isCoordinatorActive = false

    private val isCaptureInProgressAtomic = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val documentSequence = AtomicLong(0L)
    private val playbackSequence = AtomicLong(0L)

    /**
     * Prevents duplicate automatic or manual capture requests while capture or OCR is executing.
     */
    val isCaptureInProgress: Boolean
        get() = isCaptureInProgressAtomic.get()

    /**
     * Most recent detected page candidate, preserved for perspective-corrected capture.
     */
    @Volatile
    var lastDetectedPage: DetectedPage? = null
        internal set

    @Volatile
    private var lastRecognizedFullText: String? = null
    @Volatile
    private var lastRecognizedChunks: List<String> = emptyList()
    @Volatile
    private var spokenAutoDocumentId: Long = 0L

    /**
     * Diagnostic timing for the most recent high-resolution camera capture in milliseconds.
     */
    var lastCaptureDurationMs: Long = 0L
        private set

    /**
     * Diagnostic timing for the entire READ capture-to-OCR pipeline in milliseconds.
     */
    var lastTotalPipelineDurationMs: Long = 0L
        private set

    private var searchStartTimeMs: Long = 0L
    private var lastSearchGuidanceTimeMs: Long = 0L
    private var lastMovingGuidanceTimeMs: Long = 0L

    /**
     * Provider callback for triggering high-resolution captures via CameraX ImageCapture.
     */
    var captureProvider: ((onSuccess: (Bitmap) -> Unit, onError: (Throwable) -> Unit) -> Unit)? = null

    /**
     * Frame analyzer connected to CameraX [com.bibin.visioneye.camera.FrameAnalysisDispatcher].
     * Active only while in [VisionMode.READ].
     */
    val frameAnalyzer = FrameAnalyzer { imageProxy ->
        if (!isCoordinatorActive) return@FrameAnalyzer

        // Only evaluate preview frames while searching, stabilizing candidate page, or waiting after missing boundary
        val currentState = _readState.value
        if (currentState !is ReadState.Searching &&
            currentState !is ReadState.PageDetected &&
            currentState !is ReadState.PageBoundaryNotDetected
        ) {
            return@FrameAnalyzer
        }

        processPreviewFrame(imageProxy)
    }

    /**
     * Activates the READ coordinator when the user switches to [VisionMode.READ].
     */
    fun activate() {
        sessionGeneration.incrementAndGet()
        isCoordinatorActive = true
        isCaptureInProgressAtomic.set(false)
        lastDetectedPage = null
        clearStoredDocumentState()
        ReadDebugStore.reset()
        searchStartTimeMs = System.currentTimeMillis()
        lastSearchGuidanceTimeMs = 0L
        lastMovingGuidanceTimeMs = 0L
        stabilityTracker.reset()
        _readState.value = ReadState.Searching
        speechController?.announceMode(VisionMode.READ)
    }

    /**
     * Deactivates the coordinator, cancels background jobs, clears cached text/images, stops speech, and resets state.
     */
    fun deactivate() {
        sessionGeneration.incrementAndGet()
        playbackSequence.incrementAndGet()
        isCoordinatorActive = false
        isCaptureInProgressAtomic.set(false)
        lastDetectedPage = null
        activeJob?.cancel()
        activeJob = null
        clearStoredDocumentState()
        ReadDebugStore.reset()
        stabilityTracker.reset()
        speechController?.stopForSource(SpeechSource.OCR)
        _readState.value = ReadState.Searching
    }

    /**
     * Resets the coordinator to search for a new page (e.g. after completion or error).
     */
    fun scanAgain() {
        sessionGeneration.incrementAndGet()
        playbackSequence.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        isCaptureInProgressAtomic.set(false)
        lastDetectedPage = null
        clearStoredDocumentState()
        ReadDebugStore.reset()
        searchStartTimeMs = System.currentTimeMillis()
        lastSearchGuidanceTimeMs = 0L
        lastMovingGuidanceTimeMs = 0L
        stabilityTracker.reset()
        speechController?.stopForSource(SpeechSource.OCR)
        _readState.value = ReadState.Searching
        speechController?.speak("Scanning again. Align text in camera view.", SpeechPriority.HIGH)
    }

    /**
     * Manual capture: triggers immediate high-resolution capture using the verified page boundary
     * when detected, or falls back to unwarped full-frame capture for signboards, labels, and text
     * without detectable borders.
     */
    fun capturePageNow() {
        if (!isCoordinatorActive) return
        if (isCaptureInProgressAtomic.get()) {
            Log.d(TAG, "capturePageNow ignored: capture or OCR operation is already running.")
            return
        }

        val detected = lastDetectedPage
        val targetPage = if (detected != null && detected.isVerifiedBoundary) {
            detected
        } else {
            Log.d(TAG, "capturePageNow: No verified page boundary detected; using full-frame capture.")
            DetectedPage.fullFrame()
        }
        speechController?.speak("Capturing page. Hold still.", SpeechPriority.HIGH)
        triggerCapture(targetPage)
    }

    /**
     * Replays the most recently extracted document text sequentially using the reading speech pipeline.
     * Does nothing and returns false if no captured document is currently available or if capture/OCR is busy.
     */
    fun repeatReading(): Boolean {
        if (!isCoordinatorActive) return false
        if (isCaptureInProgressAtomic.get()) return false

        val text = lastRecognizedFullText ?: (_readState.value as? ReadState.Completed)?.fullText
            ?: (_readState.value as? ReadState.Reading)?.fullText
        if (text.isNullOrBlank()) return false

        val chunks = lastRecognizedChunks.ifEmpty { textChunker.chunk(text) }
        if (chunks.isEmpty()) return false

        lastRecognizedFullText = text
        lastRecognizedChunks = chunks

        val targetGen = sessionGeneration.get()
        playbackSequence.incrementAndGet()
        activeJob?.cancel()
        speechController?.stopForSource(SpeechSource.OCR)
        activeJob = scope.launch {
            try {
                vocalizeChunks(text, chunks, targetGen)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "Error repeating captured document reading", t)
            }
        }
        return true
    }

    /**
     * Stops the active reading session and queued OCR chunks without disabling READ camera or future manual requests.
     */
    fun stopReading() {
        playbackSequence.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        speechController?.stopForSource(SpeechSource.OCR)
        val existingText = lastRecognizedFullText ?: (_readState.value as? ReadState.Reading)?.fullText
        if (_readState.value is ReadState.Reading) {
            _readState.value = if (!existingText.isNullOrBlank()) {
                ReadState.Completed(existingText)
            } else {
                ReadState.Searching
            }
        }
    }

    private fun clearStoredDocumentState() {
        lastRecognizedFullText = null
        lastRecognizedChunks = emptyList()
        spokenAutoDocumentId = 0L
    }

    private fun processPreviewFrame(imageProxy: ImageProxy) {
        if (isCaptureInProgressAtomic.get()) return

        var bitmap: Bitmap? = null
        var uprightBitmap: Bitmap? = null
        try {
            val now = System.currentTimeMillis()
            val currentState = _readState.value

            // Concise spoken guidance when searching for a prolonged period without detection
            if (currentState is ReadState.Searching) {
                if (now - searchStartTimeMs >= 4500L && now - lastSearchGuidanceTimeMs >= 9000L) {
                    lastSearchGuidanceTimeMs = now
                    speechController?.speak("Looking for text. Align page or sign in camera view.", SpeechPriority.NORMAL)
                }
            }

            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            bitmap = imageProxy.toBitmap()

            uprightBitmap = if (rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            } else {
                bitmap
            }

            val detectedPage = pageDetector.detect(uprightBitmap)
            val stability = stabilityTracker.update(detectedPage)

            if (!isCoordinatorActive || isCaptureInProgressAtomic.get()) return

            if (detectedPage != null) {
                lastDetectedPage = detectedPage
                if (stability.isStable && detectedPage.isVerifiedBoundary) {
                    // Page has stabilized; trigger automatic high-res capture
                    triggerAutomaticCapture(detectedPage)
                } else {
                    _readState.value = ReadState.PageDetected(
                        progress = stability.progress,
                        detectedPage = detectedPage
                    )
                    // Concise spoken guidance when page is found but camera/page is moving
                    if (now - lastMovingGuidanceTimeMs >= 3500L) {
                        lastMovingGuidanceTimeMs = now
                        speechController?.speak("Page in view. Hold steady.", SpeechPriority.NORMAL)
                    }
                }
            } else {
                if (_readState.value is ReadState.PageDetected) {
                    _readState.value = ReadState.Searching
                    searchStartTimeMs = now
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error during preview page detection", t)
        } finally {
            if (uprightBitmap != null && uprightBitmap !== bitmap && !uprightBitmap.isRecycled) {
                uprightBitmap.recycle()
            }
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun triggerAutomaticCapture(page: DetectedPage) {
        if (!page.isVerifiedBoundary || isCaptureInProgressAtomic.get()) return
        speechController?.speak("Page detected. Hold still.", SpeechPriority.HIGH)
        triggerCapture(page)
    }

    private fun triggerCapture(page: DetectedPage) {
        if (!isCoordinatorActive) return
        val capture = captureProvider
        if (capture == null) {
            Log.w(TAG, "Capture requested but captureProvider is null")
            isCaptureInProgressAtomic.set(false)
            _readState.value = ReadState.Error("Camera capture unavailable.")
            return
        }

        if (!isCaptureInProgressAtomic.compareAndSet(false, true)) return

        val captureSessionGen = sessionGeneration.get()
        playbackSequence.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        clearStoredDocumentState()
        ReadDebugStore.reset()
        speechController?.stopForSource(SpeechSource.OCR)

        _readState.value = ReadState.Capturing(page)
        val captureStartTime = System.currentTimeMillis()

        capture(
            { highResBitmap ->
                if (!isCoordinatorActive || sessionGeneration.get() != captureSessionGen) {
                    try {
                        if (!highResBitmap.isRecycled) highResBitmap.recycle()
                    } catch (_: Throwable) {
                    }
                    isCaptureInProgressAtomic.set(false)
                    return@capture
                }
                lastCaptureDurationMs = System.currentTimeMillis() - captureStartTime
                Log.d(TAG, "High-resolution capture completed in ${lastCaptureDurationMs}ms (${highResBitmap.width}x${highResBitmap.height})")
                handleCapturedBitmap(highResBitmap, page, captureStartTime, captureSessionGen)
            },
            { exception ->
                Log.e(TAG, "High-resolution capture failed", exception)
                isCaptureInProgressAtomic.set(false)
                if (isCoordinatorActive && sessionGeneration.get() == captureSessionGen) {
                    _readState.value = ReadState.Error("Image capture failed.")
                    speechController?.speak("Capture failed.", SpeechPriority.NORMAL)
                }
            }
        )
    }

    private fun handleCapturedBitmap(
        highResBitmap: Bitmap,
        page: DetectedPage,
        pipelineStartTime: Long,
        expectedSessionGen: Long
    ) {
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                if (!isCoordinatorActive || sessionGeneration.get() != expectedSessionGen) {
                    isCaptureInProgressAtomic.set(false)
                    return@launch
                }
                _readState.value = ReadState.ProcessingOcr(isVerifiedPage = page.isVerifiedBoundary)

                // Preserve captured original image for debug inspection while document is active
                ReadDebugStore.lastCapturedBitmap = highResBitmap

                // 1. Perspective crop and straighten (bypassed automatically for full-frame manual capture)
                val rectifiedBitmap = withContext(backgroundDispatcher) {
                    pageImageProcessor.rectifyPage(highResBitmap, page)
                }
                if (!isActive || !isCoordinatorActive || sessionGeneration.get() != expectedSessionGen) {
                    isCaptureInProgressAtomic.set(false)
                    return@launch
                }
                ReadDebugStore.lastRectifiedBitmap = rectifiedBitmap

                // 2. Perform Google ML Kit Latin OCR and reading-order structuring
                val extractedText = withContext(backgroundDispatcher) {
                    ocrTextExtractor.extractText(rectifiedBitmap)
                }
                if (!isActive || !isCoordinatorActive || sessionGeneration.get() != expectedSessionGen) {
                    isCaptureInProgressAtomic.set(false)
                    return@launch
                }
                ReadDebugStore.lastOrganizedText = extractedText

                lastTotalPipelineDurationMs = System.currentTimeMillis() - pipelineStartTime
                Log.d(TAG, "READ pipeline (capture to OCR) finished in ${lastTotalPipelineDurationMs}ms")

                if (extractedText.isBlank()) {
                    isCaptureInProgressAtomic.set(false)
                    _readState.value = ReadState.Error(EMPTY_OCR_MESSAGE)
                    speechController?.speak(EMPTY_OCR_MESSAGE, SpeechPriority.HIGH)
                    return@launch
                }

                // 3. Chunk text into sequential phrases safe for TTS
                val chunks = textChunker.chunk(extractedText)
                ReadDebugStore.lastSpeechChunks = chunks

                if (chunks.isEmpty()) {
                    isCaptureInProgressAtomic.set(false)
                    _readState.value = ReadState.Error(EMPTY_OCR_MESSAGE)
                    speechController?.speak(EMPTY_OCR_MESSAGE, SpeechPriority.HIGH)
                    return@launch
                }

                val docId = documentSequence.incrementAndGet()
                lastRecognizedFullText = extractedText
                lastRecognizedChunks = chunks
                isCaptureInProgressAtomic.set(false)

                // Guard against duplicate automatic reading of the same captured document
                if (spokenAutoDocumentId == docId) {
                    return@launch
                }
                spokenAutoDocumentId = docId

                // 4. Vocalize recognized text directly and sequentially
                vocalizeChunks(extractedText, chunks, expectedSessionGen)

            } catch (t: Throwable) {
                isCaptureInProgressAtomic.set(false)
                if (t is CancellationException) throw t
                Log.e(TAG, "Error in READ OCR processing pipeline", t)
                if (isCoordinatorActive && sessionGeneration.get() == expectedSessionGen) {
                    _readState.value = ReadState.Error(t.localizedMessage ?: "OCR processing failed.")
                    speechController?.speak("Unable to read text.", SpeechPriority.NORMAL)
                }
            }
        }
    }

    private suspend fun vocalizeChunks(
        fullText: String,
        chunks: List<String>,
        expectedSessionGen: Long
    ) {
        val playbackToken = playbackSequence.get()
        val controller = speechController
        if (controller == null) {
            _readState.value = ReadState.Completed(fullText)
            return
        }

        // Flush any stale preview guidance from TTS queue without cancelling urgent safety alerts
        controller.stopForSource(SpeechSource.OCR)
        delay(40L)

        var abortedByInterruption = false
        for (i in chunks.indices) {
            if (!scope.isActive ||
                !isCoordinatorActive ||
                sessionGeneration.get() != expectedSessionGen ||
                playbackSequence.get() != playbackToken
            ) {
                abortedByInterruption = true
                break
            }

            val chunk = chunks[i]
            _readState.value = ReadState.Reading(
                fullText = fullText,
                currentChunk = chunk,
                chunkIndex = i,
                totalChunks = chunks.size
            )

            val targetUtteranceId = SpeechIdGenerator.nextUtteranceId("visioneye_read_chunk_$i")
            val completionDeferred = CompletableDeferred<Boolean>()

            val listener = object : SpeechUtteranceListener {
                override fun onUtteranceCompleted(utteranceId: String) {
                    if (utteranceId == targetUtteranceId) {
                        completionDeferred.complete(true)
                    }
                }

                override fun onUtteranceInterrupted(utteranceId: String) {
                    if (utteranceId == targetUtteranceId) {
                        completionDeferred.complete(false)
                    }
                }

                override fun onUtteranceCancelled(utteranceId: String) {
                    if (utteranceId == targetUtteranceId) {
                        completionDeferred.complete(false)
                    }
                }

                override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
                    if (utteranceId == targetUtteranceId) {
                        completionDeferred.complete(false)
                    }
                }
            }

            controller.addUtteranceListener(listener)
            try {
                val submission = controller.submit(
                    SpeechEvent(
                        id = targetUtteranceId,
                        message = chunk,
                        source = SpeechSource.OCR,
                        priority = SpeechPriority.USER_REQUESTED,
                        mode = VisionMode.READ,
                        interruptionPolicy = SpeechInterruptionPolicy.QUEUE,
                        sessionId = controller.currentSessionId(VisionMode.READ),
                        isIntentionalRepeat = true
                    )
                )
                if (submission.status == SpeechSubmissionStatus.ENGINE_UNAVAILABLE ||
                    submission.status == SpeechSubmissionStatus.REJECTED_INACTIVE_MODE ||
                    submission.status == SpeechSubmissionStatus.REJECTED_INVALID
                ) {
                    abortedByInterruption = true
                    break
                }
                // Wait for utterance completion with generous adaptive timeout
                val timeoutMs = max(10_000L, chunk.length * 160L)
                val shouldContinue = withTimeoutOrNull(timeoutMs) {
                    completionDeferred.await()
                } ?: true
                if (!shouldContinue) {
                    abortedByInterruption = true
                    break
                }
                delay(160L) // Natural acoustic pause between spoken segments
            } finally {
                controller.removeUtteranceListener(listener)
            }
        }

        if (isCoordinatorActive &&
            sessionGeneration.get() == expectedSessionGen &&
            playbackSequence.get() == playbackToken
        ) {
            _readState.value = ReadState.Completed(fullText)
        }
    }

    /**
     * Cleanly shuts down internal OCR resources.
     */
    fun release() {
        deactivate()
        ocrTextExtractor.close()
    }

    companion object {
        private const val TAG = "ReadCoordinator"
        const val EMPTY_OCR_MESSAGE = "No readable text found. Try again."
    }
}
