package com.bibin.visioneye.camera.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Diagnostic descriptor for a single USB interface exposed by a connected USB device.
 */
data class UsbInterfaceDiagnostic(
    val id: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val classLabel: String,
    val isVideoClass: Boolean
)

/**
 * Diagnostic snapshot of a connected USB device without accessing serial numbers or personal data.
 */
data class UsbDeviceDiagnostic(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val manufacturerName: String?,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val deviceClassLabel: String,
    val interfaces: List<UsbInterfaceDiagnostic>,
    val hasVideoClassInterface: Boolean,
    val hasAudioClassInterface: Boolean,
    val hasPermission: Boolean
) {
    val vendorIdHex: String
        get() = String.format("0x%04X", vendorId)

    val productIdHex: String
        get() = String.format("0x%04X", productId)
}

/**
 * Aggregate USB host diagnostic state.
 */
data class UsbHostDiagnosticSnapshot(
    val isUsbHostSupported: Boolean = false,
    val usbManagerAvailable: Boolean = false,
    val devices: List<UsbDeviceDiagnostic> = emptyList(),
    val lastEventSummary: String? = null,
    val lastUpdatedAtMs: Long = 0L
) {
    val hasAnyUsbDevice: Boolean
        get() = devices.isNotEmpty()

    val hasVideoClassDevice: Boolean
        get() = devices.any { it.hasVideoClassInterface }
}

/**
 * Queries Android [UsbManager] and observes USB attach, detach, and permission events safely.
 *
 * Checks both device-level USB class and individual interface classes so composite UVC webcams
 * (typically deviceClass = USB_CLASS_MISC 0xEF with an interface in USB_CLASS_VIDEO 14) are
 * detected accurately. Does not perform raw USB transfers or UVC frame decoding.
 */
class UsbDiagnosticsMonitor(
    context: Context,
    private val onDevicesChanged: ((UsbHostDiagnosticSnapshot) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val usbManager: UsbManager? = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _snapshot = MutableStateFlow(buildSnapshot(eventSummary = null))
    val snapshot: StateFlow<UsbHostDiagnosticSnapshot> = _snapshot.asStateFlow()

    private var isReceiverRegistered = false
    private val receiverLock = Any()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            val summary = when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                    "USB attached: ${describeDeviceShort(device)}"
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    "USB detached: ${describeDeviceShort(device)}"
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    "USB permission ${if (granted) "granted" else "denied"}: ${describeDeviceShort(device)}"
                }
                else -> action
            }
            Log.d(TAG, summary)
            val updated = buildSnapshot(eventSummary = summary)
            _snapshot.value = updated
            onDevicesChanged?.invoke(updated)
        }
    }

    /**
     * Re-queries [UsbManager] and updates [snapshot].
     */
    fun refresh(eventSummary: String? = _snapshot.value.lastEventSummary): UsbHostDiagnosticSnapshot {
        val updated = buildSnapshot(eventSummary = eventSummary)
        _snapshot.value = updated
        return updated
    }

    /**
     * Starts listening for USB attach/detach and permission broadcasts. Idempotent.
     */
    fun startMonitoring() {
        synchronized(receiverLock) {
            if (isReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_USB_PERMISSION)
            }
            try {
                ContextCompat.registerReceiver(
                    appContext,
                    usbReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                isReceiverRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to register USB broadcast receiver", t)
            }
        }
        refresh()
    }

    /**
     * Unregisters the USB broadcast receiver cleanly. Safe to call multiple times.
     */
    fun stopMonitoring() {
        synchronized(receiverLock) {
            if (!isReceiverRegistered) return
            try {
                appContext.unregisterReceiver(usbReceiver)
            } catch (t: Throwable) {
                Log.w(TAG, "Error unregistering USB broadcast receiver", t)
            } finally {
                isReceiverRegistered = false
            }
        }
    }

    /**
     * Requests standard Android USB host permission for [deviceName] so permission state can be tested.
     */
    fun requestPermission(deviceName: String): Boolean {
        val manager = usbManager ?: return false
        val device = manager.deviceList[deviceName] ?: return false
        if (manager.hasPermission(device)) {
            refresh("USB permission already granted: ${describeDeviceShort(device)}")
            return true
        }
        return try {
            val permissionIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(appContext.packageName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(appContext, 0, permissionIntent, flags)
            manager.requestPermission(device, pendingIntent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to request USB permission for $deviceName", t)
            false
        }
    }

    private fun buildSnapshot(eventSummary: String?): UsbHostDiagnosticSnapshot {
        val hostFeature = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val manager = usbManager
        val diagnostics = try {
            manager?.deviceList?.values
                ?.sortedBy { it.deviceName }
                ?.map { toDeviceDiagnostic(it, manager) }
                ?: emptyList()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed enumerating USB devices", t)
            emptyList()
        }

        return UsbHostDiagnosticSnapshot(
            isUsbHostSupported = hostFeature,
            usbManagerAvailable = manager != null,
            devices = diagnostics,
            lastEventSummary = eventSummary,
            lastUpdatedAtMs = System.currentTimeMillis()
        )
    }

    private fun toDeviceDiagnostic(device: UsbDevice, manager: UsbManager): UsbDeviceDiagnostic {
        val interfaceList = (0 until device.interfaceCount).map { idx ->
            val iface = device.getInterface(idx)
            UsbInterfaceDiagnostic(
                id = iface.id,
                interfaceClass = iface.interfaceClass,
                interfaceSubclass = iface.interfaceSubclass,
                interfaceProtocol = iface.interfaceProtocol,
                classLabel = usbClassLabel(iface.interfaceClass),
                isVideoClass = iface.interfaceClass == UsbConstants.USB_CLASS_VIDEO
            )
        }
        val hasVideo = device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
            interfaceList.any { it.isVideoClass }
        val hasAudio = device.deviceClass == UsbConstants.USB_CLASS_AUDIO ||
            interfaceList.any { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }

        val product = try {
            device.productName
        } catch (_: SecurityException) {
            null
        }
        val manufacturer = try {
            device.manufacturerName
        } catch (_: SecurityException) {
            null
        }
        val hasPerm = try {
            manager.hasPermission(device)
        } catch (_: Throwable) {
            false
        }

        return UsbDeviceDiagnostic(
            deviceName = device.deviceName,
            vendorId = device.vendorId,
            productId = device.productId,
            productName = product,
            manufacturerName = manufacturer,
            deviceClass = device.deviceClass,
            deviceSubclass = device.deviceSubclass,
            deviceProtocol = device.deviceProtocol,
            deviceClassLabel = usbClassLabel(device.deviceClass),
            interfaces = interfaceList,
            hasVideoClassInterface = hasVideo,
            hasAudioClassInterface = hasAudio,
            hasPermission = hasPerm
        )
    }

    private fun describeDeviceShort(device: UsbDevice?): String {
        if (device == null) return "unknown device"
        val vid = String.format("0x%04X", device.vendorId)
        val pid = String.format("0x%04X", device.productId)
        val label = try {
            device.productName?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
        return if (label != null) "$label ($vid:$pid)" else "$vid:$pid"
    }

    companion object {
        private const val TAG = "UsbDiagnosticsMonitor"
        private const val ACTION_USB_PERMISSION = "com.bibin.visioneye.USB_PERMISSION"

        fun usbClassLabel(usbClass: Int): String = when (usbClass) {
            UsbConstants.USB_CLASS_PER_INTERFACE -> "Per-Interface (0)"
            UsbConstants.USB_CLASS_AUDIO -> "Audio (1)"
            UsbConstants.USB_CLASS_COMM -> "Comm (2)"
            UsbConstants.USB_CLASS_HID -> "HID (3)"
            UsbConstants.USB_CLASS_PHYSICA -> "Physical (5)"
            UsbConstants.USB_CLASS_STILL_IMAGE -> "Still Image (6)"
            UsbConstants.USB_CLASS_PRINTER -> "Printer (7)"
            UsbConstants.USB_CLASS_MASS_STORAGE -> "Mass Storage (8)"
            UsbConstants.USB_CLASS_HUB -> "Hub (9)"
            UsbConstants.USB_CLASS_CDC_DATA -> "CDC Data (10)"
            UsbConstants.USB_CLASS_CSCID -> "Smart Card (11)"
            UsbConstants.USB_CLASS_CONTENT_SEC -> "Content Security (13)"
            UsbConstants.USB_CLASS_VIDEO -> "Video UVC (14)"
            UsbConstants.USB_CLASS_WIRELESS_CONTROLLER -> "Wireless (224)"
            UsbConstants.USB_CLASS_MISC -> "Misc / Composite (239)"
            UsbConstants.USB_CLASS_APP_SPEC -> "App Specific (254)"
            UsbConstants.USB_CLASS_VENDOR_SPEC -> "Vendor Specific (255)"
            else -> "Class ($usbClass)"
        }
    }
}
