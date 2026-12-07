package com.bibin.visioneye.camera.uvc

/**
 * Outcome of validating a raw decoded UVC frame before counting or displaying it as live video.
 */
data class UvcFrameValidationResult(
    val isValid: Boolean,
    val expectedMinByteCount: Long,
    val failureReason: String? = null
)

/**
 * Validates UVC preview callback dimensions, pixel format, and byte buffer capacity.
 */
object UvcFrameValidator {

    fun expectedMinBytes(
        width: Int,
        height: Int,
        format: UvcDecodedPixelFormat
    ): Long {
        if (width <= 0 || height <= 0) return 0L
        val pixelCount = width.toLong() * height.toLong()
        return when (format) {
            UvcDecodedPixelFormat.NV21 -> (pixelCount * 3L) / 2L
            UvcDecodedPixelFormat.RGBA -> pixelCount * 4L
            UvcDecodedPixelFormat.UNKNOWN -> 0L
        }
    }

    fun validate(
        data: ByteArray?,
        width: Int,
        height: Int,
        format: UvcDecodedPixelFormat
    ): UvcFrameValidationResult {
        return validateBufferMetadata(
            isNullBuffer = data == null,
            byteCount = data?.size ?: 0,
            width = width,
            height = height,
            format = format
        )
    }

    fun validateBufferMetadata(
        isNullBuffer: Boolean,
        byteCount: Int,
        width: Int,
        height: Int,
        format: UvcDecodedPixelFormat
    ): UvcFrameValidationResult {
        if (isNullBuffer) {
            return UvcFrameValidationResult(false, 0L, "Null frame buffer")
        }
        if (width <= 0 || height <= 0) {
            return UvcFrameValidationResult(false, 0L, "Invalid dimensions (${width}x${height})")
        }
        if (format == UvcDecodedPixelFormat.UNKNOWN) {
            return UvcFrameValidationResult(false, 0L, "Unsupported decoded pixel format")
        }
        val expected = expectedMinBytes(width, height, format)
        if (byteCount <= 0 || byteCount.toLong() < expected) {
            return UvcFrameValidationResult(
                isValid = false,
                expectedMinByteCount = expected,
                failureReason = "Truncated ${format.label} buffer (${byteCount}B < expected ${expected}B)"
            )
        }
        return UvcFrameValidationResult(isValid = true, expectedMinByteCount = expected)
    }
}

/**
 * Capability filtering result after querying UVC camera preview sizes.
 */
data class UvcCapabilityResolutionResult(
    val supportedResolutions: List<UvcResolution>,
    val effectiveRequestedResolution: UvcResolution,
    val requestedWasSupported: Boolean
)

/**
 * Filters and normalizes device-reported UVC preview sizes without injecting unsupported presets.
 */
object UvcCapabilityResolver {

    fun resolve(
        reportedSizes: List<UvcResolution>,
        requestedResolution: UvcResolution
    ): UvcCapabilityResolutionResult {
        val normalized = reportedSizes
            .asSequence()
            .filter { it.width > 0 && it.height > 0 }
            .distinctBy { it.width to it.height }
            .sortedWith(compareByDescending<UvcResolution> { it.width.toLong() * it.height.toLong() }.thenByDescending { it.width })
            .toList()

        if (normalized.isEmpty()) {
            return UvcCapabilityResolutionResult(
                supportedResolutions = emptyList(),
                effectiveRequestedResolution = requestedResolution,
                requestedWasSupported = false
            )
        }

        val exactMatch = normalized.firstOrNull {
            it.width == requestedResolution.width && it.height == requestedResolution.height
        }
        if (exactMatch != null) {
            return UvcCapabilityResolutionResult(
                supportedResolutions = normalized,
                effectiveRequestedResolution = exactMatch,
                requestedWasSupported = true
            )
        }

        val conservativeFallback = normalized.firstOrNull {
            it.width == UvcResolution.DEFAULT_CONSERVATIVE.width &&
                it.height == UvcResolution.DEFAULT_CONSERVATIVE.height
        } ?: normalized.last()

        return UvcCapabilityResolutionResult(
            supportedResolutions = normalized,
            effectiveRequestedResolution = conservativeFallback,
            requestedWasSupported = false
        )
    }

    fun selectableResolutions(state: UvcDiagnosticState): List<UvcResolution> {
        return if (state.supportedResolutions.isNotEmpty()) {
            state.supportedResolutions
        } else {
            listOf(UvcResolution.DEFAULT_CONSERVATIVE)
        }
    }
}

/**
 * Pure USB device selection and detach relevance rules so non-UVC devices never hijack or
 * falsely disconnect an active webcam session.
 */
object UvcDeviceSelectionPolicy {

    fun selectPreferredUvcDevice(
        candidates: List<UvcUsbDeviceIdentity>,
        preferredDeviceName: String? = null
    ): UvcUsbDeviceIdentity? {
        val validUvc = candidates
            .filter { it.hasVideoClassInterface }
            .sortedBy { it.deviceName }
        if (validUvc.isEmpty()) return null

        if (!preferredDeviceName.isNullOrBlank()) {
            validUvc.firstOrNull { it.deviceName == preferredDeviceName }?.let { return it }
        }
        return validUvc.first()
    }

    fun isRelevantDetachEvent(
        trackedDevice: UvcUsbDeviceIdentity?,
        detachedDevice: UvcUsbDeviceIdentity?,
        remainingUvcDevices: List<UvcUsbDeviceIdentity>
    ): Boolean {
        if (trackedDevice == null) return false
        if (detachedDevice != null) {
            if (!detachedDevice.hasVideoClassInterface) {
                return false
            }
            if (trackedDevice.sameDeviceNodeAs(detachedDevice)) {
                return true
            }
            return false
        }
        // Only treat missing node info as disconnect if the tracked device vanished from UsbManager
        return remainingUvcDevices.none { it.sameDeviceNodeAs(trackedDevice) }
    }
}

/**
 * Result of a monotonic-clock watchdog evaluation for first-frame and stream-stall guards.
 */
sealed interface UvcWatchdogOutcome {
    data object NoOp : UvcWatchdogOutcome
    data object FirstFrameTimeout : UvcWatchdogOutcome
    data class Active(val timeSinceLastValidMs: Long) : UvcWatchdogOutcome
    data class StreamStalled(val timeSinceLastValidMs: Long) : UvcWatchdogOutcome
}

/**
 * Pure lifecycle and watchdog helpers shared by [AndroidUvcPreviewBackend] and JVM unit tests.
 */
object UvcSessionPolicy {

    const val FIRST_FRAME_TIMEOUT_MS: Long = 5_000L
    const val STREAM_STALL_TIMEOUT_MS: Long = 3_000L

    fun isGenerationCurrent(callbackGeneration: Long, activeGeneration: Long): Boolean {
        return callbackGeneration > 0L && callbackGeneration == activeGeneration
    }

    fun evaluateWatchdog(
        sessionState: UvcSessionState,
        stateEnteredElapsedMs: Long,
        lastValidFrameElapsedMs: Long?,
        nowElapsedMs: Long,
        firstFrameTimeoutMs: Long = FIRST_FRAME_TIMEOUT_MS,
        streamStallTimeoutMs: Long = STREAM_STALL_TIMEOUT_MS
    ): UvcWatchdogOutcome {
        return when (sessionState) {
            UvcSessionState.WAITING_FOR_FIRST_FRAME -> {
                val waited = (nowElapsedMs - stateEnteredElapsedMs).coerceAtLeast(0L)
                if (waited >= firstFrameTimeoutMs) {
                    UvcWatchdogOutcome.FirstFrameTimeout
                } else {
                    UvcWatchdogOutcome.NoOp
                }
            }
            UvcSessionState.STREAMING -> {
                val reference = lastValidFrameElapsedMs ?: stateEnteredElapsedMs
                val age = (nowElapsedMs - reference).coerceAtLeast(0L)
                if (age >= streamStallTimeoutMs) {
                    UvcWatchdogOutcome.StreamStalled(age)
                } else {
                    UvcWatchdogOutcome.Active(age)
                }
            }
            else -> UvcWatchdogOutcome.NoOp
        }
    }

    /**
     * Reconciles live UsbManager discovery with the current [UvcDiagnosticState], clearing
     * obsolete disconnection errors upon valid reconnection and resetting capabilities if a
     * different webcam hardware model attaches.
     */
    fun applyDeviceRefresh(
        current: UvcDiagnosticState,
        detectedDevice: UvcUsbDeviceIdentity?,
        hasUsbPermission: Boolean,
        hasCameraPermission: Boolean
    ): UvcDiagnosticState {
        if (detectedDevice == null) {
            val nextSession = when {
                current.sessionState.isConnectingOrActive ||
                    current.sessionState == UvcSessionState.DISCONNECTED -> UvcSessionState.DISCONNECTED
                else -> UvcSessionState.IDLE
            }
            val clearedCapabilities = if (nextSession == UvcSessionState.DISCONNECTED) {
                current
            } else {
                current.copy(
                    supportedResolutions = emptyList(),
                    capabilitiesDiscoveredForHardwareKey = null
                )
            }
            return clearedCapabilities.copy(
                activeDevice = null,
                hasUsbPermission = false,
                negotiatedResolution = null,
                negotiatedTransportFormat = "Not negotiated",
                frameMetadata = UvcFrameMetadata(),
                isStreamStalled = false,
                sessionState = nextSession,
                statusMessage = when {
                    !hasCameraPermission -> "CAMERA permission not granted"
                    nextSession == UvcSessionState.DISCONNECTED -> "USB webcam disconnected"
                    else -> "No UVC video device attached"
                }
            )
        }

        val hardwareChanged = current.capabilitiesDiscoveredForHardwareKey != null &&
            current.capabilitiesDiscoveredForHardwareKey != detectedDevice.hardwareTypeKey
        val baseSupported = if (hardwareChanged) emptyList() else current.supportedResolutions
        val baseCapKey = if (hardwareChanged) null else current.capabilitiesDiscoveredForHardwareKey
        val baseRequested = if (hardwareChanged) UvcResolution.DEFAULT_CONSERVATIVE else current.requestedResolution

        // While actively opening/streaming the same device node, keep active stream state unless USB permission vanished
        val sameNode = detectedDevice.sameDeviceNodeAs(current.activeDevice)
        if (sameNode && current.sessionState.isConnectingOrActive &&
            (hasUsbPermission || current.sessionState == UvcSessionState.WAITING_USB_PERMISSION)
        ) {
            return current.copy(
                activeDevice = detectedDevice,
                hasUsbPermission = hasUsbPermission,
                supportedResolutions = baseSupported,
                capabilitiesDiscoveredForHardwareKey = baseCapKey,
                requestedResolution = baseRequested
            )
        }

        val nextSession = if (hasUsbPermission) {
            UvcSessionState.DEVICE_DETECTED
        } else {
            UvcSessionState.PERMISSION_REQUIRED
        }
        val nextStatus = if (hasUsbPermission) {
            "UVC device detected and permitted (${detectedDevice.displayName})"
        } else {
            "USB permission required for ${detectedDevice.displayName}"
        }
        val clearedError = if (current.sessionState == UvcSessionState.DISCONNECTED ||
            current.sessionState == UvcSessionState.ERROR ||
            current.sessionState == UvcSessionState.PERMISSION_REQUIRED ||
            current.sessionState == UvcSessionState.DEVICE_DETECTED ||
            current.sessionState == UvcSessionState.IDLE
        ) {
            null
        } else {
            current.lastError
        }

        return current.copy(
            sessionState = nextSession,
            activeDevice = detectedDevice,
            hasUsbPermission = hasUsbPermission,
            requestedResolution = baseRequested,
            negotiatedResolution = if (nextSession.isLiveVideoActive) current.negotiatedResolution else null,
            negotiatedTransportFormat = if (nextSession.isLiveVideoActive) current.negotiatedTransportFormat else "Not negotiated",
            supportedResolutions = baseSupported,
            capabilitiesDiscoveredForHardwareKey = baseCapKey,
            frameMetadata = if (nextSession.isLiveVideoActive) current.frameMetadata else UvcFrameMetadata(),
            isStreamStalled = false,
            statusMessage = nextStatus,
            lastError = clearedError
        )
    }
}
