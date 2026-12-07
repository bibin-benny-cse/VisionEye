package com.bibin.visioneye.camera.uvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcSessionCoreTest {

    private val webcamNodeA = UvcUsbDeviceIdentity(
        deviceName = "/dev/bus/usb/001/002",
        productName = "USB Composite Device",
        vendorId = 0x4C4A,
        productId = 0x4A55,
        hasVideoClassInterface = true,
        hasAudioClassInterface = true
    )

    private val webcamNodeBAfterReplug = UvcUsbDeviceIdentity(
        deviceName = "/dev/bus/usb/001/003",
        productName = "USB Composite Device",
        vendorId = 0x4C4A,
        productId = 0x4A55,
        hasVideoClassInterface = true,
        hasAudioClassInterface = true
    )

    private val differentWebcam = UvcUsbDeviceIdentity(
        deviceName = "/dev/bus/usb/001/004",
        productName = "Alt Webcam 1080p",
        vendorId = 0x046D,
        productId = 0x082D,
        hasVideoClassInterface = true,
        hasAudioClassInterface = false
    )

    private val unrelatedUsbAudioAdapter = UvcUsbDeviceIdentity(
        deviceName = "/dev/bus/usb/001/009",
        productName = "USB-C Audio Dongle",
        vendorId = 0x1234,
        productId = 0x5678,
        hasVideoClassInterface = false,
        hasAudioClassInterface = true
    )

    @Test
    fun staleSessionCallback_isRejectedWhenGenerationChanges() {
        assertFalse(UvcSessionPolicy.isGenerationCurrent(0L, 1L))
        assertFalse(UvcSessionPolicy.isGenerationCurrent(1L, 2L))
        assertFalse(UvcSessionPolicy.isGenerationCurrent(3L, 2L))
        assertTrue(UvcSessionPolicy.isGenerationCurrent(2L, 2L))
    }

    @Test
    fun unrelatedUsbDetach_doesNotDisconnectActiveWebcam() {
        val relevantAudioDetach = UvcDeviceSelectionPolicy.isRelevantDetachEvent(
            trackedDevice = webcamNodeA,
            detachedDevice = unrelatedUsbAudioAdapter,
            remainingUvcDevices = listOf(webcamNodeA)
        )
        assertFalse(relevantAudioDetach)

        val relevantSecondCamDetach = UvcDeviceSelectionPolicy.isRelevantDetachEvent(
            trackedDevice = webcamNodeA,
            detachedDevice = differentWebcam,
            remainingUvcDevices = listOf(webcamNodeA)
        )
        assertFalse(relevantSecondCamDetach)
    }

    @Test
    fun actualWebcamDetach_triggersDisconnect_andReattachClearsStaleError() {
        val relevant = UvcDeviceSelectionPolicy.isRelevantDetachEvent(
            trackedDevice = webcamNodeA,
            detachedDevice = webcamNodeA,
            remainingUvcDevices = emptyList()
        )
        assertTrue(relevant)

        val disconnectedState = UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.DISCONNECTED,
            activeDevice = null,
            hasUsbPermission = false,
            supportedResolutions = listOf(UvcResolution(1280, 720), UvcResolution(640, 480)),
            capabilitiesDiscoveredForHardwareKey = webcamNodeA.hardwareTypeKey,
            lastError = "USB webcam detached (USB Composite Device)"
        )

        val reattachedNoPerm = UvcSessionPolicy.applyDeviceRefresh(
            current = disconnectedState,
            detectedDevice = webcamNodeBAfterReplug,
            hasUsbPermission = false,
            hasCameraPermission = true
        )
        assertEquals(UvcSessionState.PERMISSION_REQUIRED, reattachedNoPerm.sessionState)
        assertFalse(reattachedNoPerm.hasUsbPermission)
        assertNull(reattachedNoPerm.lastError)
        assertEquals(webcamNodeBAfterReplug.deviceName, reattachedNoPerm.connectedDeviceName)

        val reattachedWithPerm = UvcSessionPolicy.applyDeviceRefresh(
            current = reattachedNoPerm,
            detectedDevice = webcamNodeBAfterReplug,
            hasUsbPermission = true,
            hasCameraPermission = true
        )
        assertEquals(UvcSessionState.DEVICE_DETECTED, reattachedWithPerm.sessionState)
        assertTrue(reattachedWithPerm.hasUsbPermission)
        assertNull(reattachedWithPerm.lastError)
    }

    @Test
    fun usbDeviceSelection_ignoresNonVideoDevicesAndTracksSelectedNode() {
        val picked = UvcDeviceSelectionPolicy.selectPreferredUvcDevice(
            candidates = listOf(unrelatedUsbAudioAdapter, webcamNodeA),
            preferredDeviceName = null
        )
        assertEquals(webcamNodeA, picked)

        val noneValid = UvcDeviceSelectionPolicy.selectPreferredUvcDevice(
            candidates = listOf(unrelatedUsbAudioAdapter),
            preferredDeviceName = unrelatedUsbAudioAdapter.deviceName
        )
        assertNull(noneValid)
    }

    @Test
    fun frameValidation_acceptsValidAndRejectsInvalidBuffers() {
        val nv21Size640x480 = 640 * 480 * 3 / 2
        val validNv21 = UvcFrameValidator.validateBufferMetadata(
            isNullBuffer = false,
            byteCount = nv21Size640x480,
            width = 640,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertTrue(validNv21.isValid)

        val truncatedNv21 = UvcFrameValidator.validateBufferMetadata(
            isNullBuffer = false,
            byteCount = nv21Size640x480 - 1,
            width = 640,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse(truncatedNv21.isValid)

        val nullBuffer = UvcFrameValidator.validate(
            data = null,
            width = 640,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse(nullBuffer.isValid)

        val badDimensions = UvcFrameValidator.validateBufferMetadata(
            isNullBuffer = false,
            byteCount = 1024,
            width = 0,
            height = 480,
            format = UvcDecodedPixelFormat.NV21
        )
        assertFalse(badDimensions.isValid)

        val unknownFormat = UvcFrameValidator.validateBufferMetadata(
            isNullBuffer = false,
            byteCount = 640 * 480 * 4,
            width = 640,
            height = 480,
            format = UvcDecodedPixelFormat.UNKNOWN
        )
        assertFalse(unknownFormat.isValid)
    }

    @Test
    fun capabilityFiltering_omitsUnsupported1080p_andResetsForDifferentWebcam() {
        val reported720pDevice = listOf(
            UvcResolution(640, 480),
            UvcResolution(1280, 720),
            UvcResolution(640, 360),
            UvcResolution(352, 288),
            UvcResolution(352, 240),
            UvcResolution(640, 480) // duplicate should collapse
        )

        val resultDefault = UvcCapabilityResolver.resolve(
            reportedSizes = reported720pDevice,
            requestedResolution = UvcResolution.DEFAULT_CONSERVATIVE
        )
        assertTrue(resultDefault.requestedWasSupported)
        assertEquals(UvcResolution(640, 480), resultDefault.effectiveRequestedResolution)
        assertEquals(5, resultDefault.supportedResolutions.size)
        assertFalse(resultDefault.supportedResolutions.any { it.width == 1920 && it.height == 1080 })

        val resultUnsupported1080p = UvcCapabilityResolver.resolve(
            reportedSizes = reported720pDevice,
            requestedResolution = UvcResolution(1920, 1080)
        )
        assertFalse(resultUnsupported1080p.requestedWasSupported)
        assertEquals(UvcResolution(640, 480), resultUnsupported1080p.effectiveRequestedResolution)

        val initialStateBeforeDiscovery = UvcDiagnosticState(isSupportedInBuild = true)
        assertEquals(
            listOf(UvcResolution.DEFAULT_CONSERVATIVE),
            UvcCapabilityResolver.selectableResolutions(initialStateBeforeDiscovery)
        )

        val currentFor720p = UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.DEVICE_DETECTED,
            activeDevice = webcamNodeA,
            hasUsbPermission = true,
            requestedResolution = UvcResolution(1280, 720),
            supportedResolutions = resultDefault.supportedResolutions,
            capabilitiesDiscoveredForHardwareKey = webcamNodeA.hardwareTypeKey
        )
        val swappedHardware = UvcSessionPolicy.applyDeviceRefresh(
            current = currentFor720p,
            detectedDevice = differentWebcam,
            hasUsbPermission = false,
            hasCameraPermission = true
        )
        assertTrue(swappedHardware.supportedResolutions.isEmpty())
        assertNull(swappedHardware.capabilitiesDiscoveredForHardwareKey)
        assertEquals(UvcResolution.DEFAULT_CONSERVATIVE, swappedHardware.requestedResolution)
    }

    @Test
    fun sessionStates_andMonotonicWatchdog_enforceFirstFrameAndStallGuards() {
        assertFalse(UvcSessionState.CONNECTING.isLiveVideoActive)
        assertFalse(UvcSessionState.WAITING_FOR_FIRST_FRAME.isLiveVideoActive)
        assertFalse(UvcSessionState.DISCONNECTED.isLiveVideoActive)
        assertTrue(UvcSessionState.STREAMING.isLiveVideoActive)

        val beforeTimeout = UvcSessionPolicy.evaluateWatchdog(
            sessionState = UvcSessionState.WAITING_FOR_FIRST_FRAME,
            stateEnteredElapsedMs = 1_000L,
            lastValidFrameElapsedMs = null,
            nowElapsedMs = 5_500L
        )
        assertEquals(UvcWatchdogOutcome.NoOp, beforeTimeout)

        val atFirstFrameTimeout = UvcSessionPolicy.evaluateWatchdog(
            sessionState = UvcSessionState.WAITING_FOR_FIRST_FRAME,
            stateEnteredElapsedMs = 1_000L,
            lastValidFrameElapsedMs = null,
            nowElapsedMs = 6_000L
        )
        assertEquals(UvcWatchdogOutcome.FirstFrameTimeout, atFirstFrameTimeout)

        val healthyStream = UvcSessionPolicy.evaluateWatchdog(
            sessionState = UvcSessionState.STREAMING,
            stateEnteredElapsedMs = 1_000L,
            lastValidFrameElapsedMs = 10_000L,
            nowElapsedMs = 11_200L
        )
        assertEquals(UvcWatchdogOutcome.Active(1_200L), healthyStream)

        val stalledStream = UvcSessionPolicy.evaluateWatchdog(
            sessionState = UvcSessionState.STREAMING,
            stateEnteredElapsedMs = 1_000L,
            lastValidFrameElapsedMs = 10_000L,
            nowElapsedMs = 13_500L
        )
        assertEquals(UvcWatchdogOutcome.StreamStalled(3_500L), stalledStream)
    }
}
