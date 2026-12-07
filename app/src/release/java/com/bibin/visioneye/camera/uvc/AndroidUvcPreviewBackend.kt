package com.bibin.visioneye.camera.uvc

import android.content.Context
import android.view.View
import com.bibin.visioneye.camera.frame.CameraFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

fun createPlatformDirectUvcBridge(context: Context): DirectUvcBridge {
    return ReleaseNoOpUvcBridge()
}

private class ReleaseNoOpUvcBridge : DirectUvcBridge {
    private val _uvcState = MutableStateFlow(
        UvcDiagnosticState(
            isSupportedInBuild = false,
            sessionState = UvcSessionState.UNSUPPORTED_IN_BUILD,
            statusMessage = "Direct UVC preview is enabled in debug builds only."
        )
    )
    override val uvcState: StateFlow<UvcDiagnosticState> = _uvcState.asStateFlow()

    override fun createPreviewView(context: Context): View = View(context)
    override fun startMonitoring() = Unit
    override fun stopMonitoring() = Unit
    override fun refreshDevices() = Unit
    override fun requestUsbPermission(): Boolean = false
    override fun startPreview(requestedResolution: UvcResolution) = Unit
    override fun selectResolution(resolution: UvcResolution) = Unit
    override fun retryConnection() = Unit
    override fun stopPreview() = Unit
    override fun setFrameConsumer(consumer: ((CameraFrame) -> Unit)?) = Unit
}
