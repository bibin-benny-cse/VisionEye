package com.bibin.visioneye.camera.usb

import android.Manifest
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
    val hasPermission: Boolean,
    val deviceInspectionError: String? = null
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
    val hasCameraPermission: Boolean = false,
    val rawDeviceCount: Int = 0,
    val inspectedDeviceCount: Int = 0,
    val devices: List<UsbDeviceDiagnostic> = emptyList(),
    val enumerationErrorCategory: String? = null,
    val enumerationErrorMessage: String? = null,
    val lastEventSummary: String? = null,
    val lastUpdatedAtMs: Long = 0L
) {
    val hasAnyUsbDevice: Boolean
        get() = rawDeviceCount > 0 || devices.isNotEmpty()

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

    private var isSystemReceiverRegistered = false
    private var isPermissionReceiverRegistered = false
    private val receiverLock = Any()

    @Volatile
    private var pendingPermissionDeviceName: String? = null

    private val usbSystemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = extractUsbDeviceExtra(intent)
            val summary = when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED ->
                    "USB attached: ${describeDeviceShort(device)}"
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    "USB detached: ${describeDeviceShort(device)}"
                else -> action
            }
            Log.i(TAG, "System broadcast received: $summary (node=${device?.deviceName ?: "unknown"})")
            val updated = buildSnapshot(eventSummary = summary)
            _snapshot.value = updated
            onDevicesChanged?.invoke(updated)
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != ACTION_USB_PERMISSION) return

            val manager = usbManager
            val extraDevice = extractUsbDeviceExtra(intent)
            val fallbackName = pendingPermissionDeviceName
            val resolvedDevice = extraDevice ?: fallbackName?.let { name ->
                try {
                    manager?.deviceList?.get(name)
                } catch (_: Throwable) {
                    null
                }
            }
            pendingPermissionDeviceName = null

            val verifiedGranted = if (manager != null && resolvedDevice != null) {
                try {
                    manager.hasPermission(resolvedDevice)
                } catch (_: Throwable) {
                    intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                }
            } else {
                intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            }

            val summary = "USB permission ${if (verifiedGranted) "granted" else "denied"}: ${describeDeviceShort(resolvedDevice)}"
            Log.i(TAG, "Permission broadcast resolved: granted=$verifiedGranted device=${describeDeviceShort(resolvedDevice)}")
            val updated = buildSnapshot(eventSummary = summary)
            _snapshot.value = updated
            onDevicesChanged?.invoke(updated)
        }
    }

    private fun extractUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /**
     * Re-queries [UsbManager] and updates [snapshot].
     */
    fun refresh(eventSummary: String? = _snapshot.value.lastEventSummary): UsbHostDiagnosticSnapshot {
        val updated = buildSnapshot(eventSummary = eventSummary)
        _snapshot.value = updated
        Log.i(
            TAG,
            "UsbManager refresh: host=${updated.isUsbHostSupported} camPerm=${updated.hasCameraPermission} " +
                "rawDevices=${updated.rawDeviceCount} videoDevices=${updated.devices.count { it.hasVideoClassInterface }} " +
                "audioDevices=${updated.devices.count { it.hasAudioClassInterface }}" +
                (updated.enumerationErrorCategory?.let { " err=[$it] ${updated.enumerationErrorMessage}" } ?: "")
        )
        return updated
    }

    /**
     * Starts listening for system USB attach/detach (exported) and app-private USB permission
     * results (not exported). Idempotent.
     */
    fun startMonitoring() {
        synchronized(receiverLock) {
            if (!isSystemReceiverRegistered) {
                val systemFilter = IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }
                try {
                    ContextCompat.registerReceiver(
                        appContext,
                        usbSystemReceiver,
                        systemFilter,
                        ContextCompat.RECEIVER_EXPORTED
                    )
                    isSystemReceiverRegistered = true
                    Log.i(TAG, "Registered system USB attach/detach receiver (RECEIVER_EXPORTED)")
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to register system USB broadcast receiver", t)
                }
            }
            if (!isPermissionReceiverRegistered) {
                val permissionFilter = IntentFilter(ACTION_USB_PERMISSION)
                try {
                    ContextCompat.registerReceiver(
                        appContext,
                        usbPermissionReceiver,
                        permissionFilter,
                        ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                    isPermissionReceiverRegistered = true
                    Log.i(TAG, "Registered app-private USB permission receiver (RECEIVER_NOT_EXPORTED)")
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to register app-private USB permission receiver", t)
                }
            }
        }
        refresh()
    }

    /**
     * Unregisters both USB broadcast receivers cleanly. Safe to call multiple times.
     */
    fun stopMonitoring() {
        synchronized(receiverLock) {
            if (isSystemReceiverRegistered) {
                try {
                    appContext.unregisterReceiver(usbSystemReceiver)
                } catch (t: Throwable) {
                    Log.w(TAG, "Error unregistering system USB broadcast receiver", t)
                } finally {
                    isSystemReceiverRegistered = false
                    Log.i(TAG, "Unregistered system USB attach/detach receiver")
                }
            }
            if (isPermissionReceiverRegistered) {
                try {
                    appContext.unregisterReceiver(usbPermissionReceiver)
                } catch (t: Throwable) {
                    Log.w(TAG, "Error unregistering USB permission broadcast receiver", t)
                } finally {
                    isPermissionReceiverRegistered = false
                    Log.i(TAG, "Unregistered USB permission receiver")
                }
            }
        }
    }

    /**
     * Requests standard Android USB host permission for [deviceName] so permission state can be tested.
     */
    fun requestPermission(deviceName: String): Boolean {
        if (!isPermissionReceiverRegistered) {
            startMonitoring()
        }
        val manager = usbManager ?: return false
        val device = try {
            manager.deviceList[deviceName]
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading UsbManager.deviceList during permission request", t)
            null
        } ?: run {
            Log.w(TAG, "Cannot request USB permission: device '$deviceName' not in UsbManager.deviceList")
            return false
        }

        val alreadyGranted = try {
            manager.hasPermission(device)
        } catch (_: Throwable) {
            false
        }
        if (alreadyGranted) {
            Log.i(TAG, "USB permission already granted for ${describeDeviceShort(device)}")
            refresh("USB permission already granted: ${describeDeviceShort(device)}")
            return true
        }
        return try {
            pendingPermissionDeviceName = deviceName
            val permissionIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(appContext.packageName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(appContext, 0, permissionIntent, flags)
            Log.i(TAG, "Requesting Android USB permission for ${describeDeviceShort(device)}")
            manager.requestPermission(device, pendingIntent)
            true
        } catch (t: Throwable) {
            pendingPermissionDeviceName = null
            Log.w(TAG, "Failed to request USB permission for $deviceName", t)
            false
        }
    }

    private fun buildSnapshot(eventSummary: String?): UsbHostDiagnosticSnapshot {
        val hostFeature = appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val hasCameraPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val manager = usbManager

        if (manager == null) {
            return UsbHostDiagnosticSnapshot(
                isUsbHostSupported = hostFeature,
                usbManagerAvailable = false,
                hasCameraPermission = hasCameraPerm,
                rawDeviceCount = 0,
                inspectedDeviceCount = 0,
                devices = emptyList(),
                enumerationErrorCategory = "ServiceUnavailable",
                enumerationErrorMessage = "UsbManager system service is unavailable.",
                lastEventSummary = eventSummary,
                lastUpdatedAtMs = System.currentTimeMillis()
            )
        }

        var errorCategory: String? = null
        var errorMessage: String? = null
        val rawMap: Map<String, UsbDevice>? = try {
            manager.deviceList
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading UsbManager.deviceList", t)
            errorCategory = t.javaClass.simpleName
            errorMessage = t.localizedMessage ?: "Failed reading UsbManager.deviceList"
            null
        }

        val rawCount = rawMap?.size ?: 0
        val diagnostics = rawMap?.values
            ?.sortedBy { dev ->
                try {
                    dev.deviceName
                } catch (_: Throwable) {
                    ""
                }
            }
            ?.map { dev -> toDeviceDiagnostic(dev, manager) }
            ?: emptyList()

        if (errorCategory == null) {
            val firstDeviceError = diagnostics.firstNotNullOfOrNull { it.deviceInspectionError }
            if (firstDeviceError != null) {
                errorCategory = "PartialDescriptorFailure"
                errorMessage = firstDeviceError
            }
        }

        return UsbHostDiagnosticSnapshot(
            isUsbHostSupported = hostFeature,
            usbManagerAvailable = true,
            hasCameraPermission = hasCameraPerm,
            rawDeviceCount = rawCount,
            inspectedDeviceCount = diagnostics.size,
            devices = diagnostics,
            enumerationErrorCategory = errorCategory,
            enumerationErrorMessage = errorMessage,
            lastEventSummary = eventSummary,
            lastUpdatedAtMs = System.currentTimeMillis()
        )
    }

    private fun toDeviceDiagnostic(device: UsbDevice, manager: UsbManager): UsbDeviceDiagnostic {
        val deviceErrors = mutableListOf<String>()

        val safeName = try {
            device.deviceName
        } catch (t: Throwable) {
            deviceErrors.add("deviceName: ${t.javaClass.simpleName}")
            "unknown"
        }
        val safeVid = try {
            device.vendorId
        } catch (t: Throwable) {
            deviceErrors.add("vendorId: ${t.javaClass.simpleName}")
            0
        }
        val safePid = try {
            device.productId
        } catch (t: Throwable) {
            deviceErrors.add("productId: ${t.javaClass.simpleName}")
            0
        }
        val safeClass = try {
            device.deviceClass
        } catch (t: Throwable) {
            deviceErrors.add("deviceClass: ${t.javaClass.simpleName}")
            UsbConstants.USB_CLASS_PER_INTERFACE
        }
        val safeSubclass = try {
            device.deviceSubclass
        } catch (_: Throwable) {
            0
        }
        val safeProtocol = try {
            device.deviceProtocol
        } catch (_: Throwable) {
            0
        }

        val interfaceList = mutableListOf<UsbInterfaceDiagnostic>()
        try {
            val count = device.interfaceCount
            for (idx in 0 until count) {
                try {
                    val iface = device.getInterface(idx)
                    interfaceList.add(
                        UsbInterfaceDiagnostic(
                            id = iface.id,
                            interfaceClass = iface.interfaceClass,
                            interfaceSubclass = iface.interfaceSubclass,
                            interfaceProtocol = iface.interfaceProtocol,
                            classLabel = usbClassLabel(iface.interfaceClass),
                            isVideoClass = iface.interfaceClass == UsbConstants.USB_CLASS_VIDEO
                        )
                    )
                } catch (t: Throwable) {
                    deviceErrors.add("interface#$idx: ${t.javaClass.simpleName}: ${t.localizedMessage ?: "error"}")
                }
            }
        } catch (t: Throwable) {
            deviceErrors.add("interfaceCount: ${t.javaClass.simpleName}: ${t.localizedMessage ?: "error"}")
        }

        val hasVideo = safeClass == UsbConstants.USB_CLASS_VIDEO ||
            interfaceList.any { it.isVideoClass }
        val hasAudio = safeClass == UsbConstants.USB_CLASS_AUDIO ||
            interfaceList.any { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }

        val product = try {
            device.productName
        } catch (t: Throwable) {
            if (t !is SecurityException) {
                deviceErrors.add("productName: ${t.javaClass.simpleName}")
            }
            null
        }
        val manufacturer = try {
            device.manufacturerName
        } catch (t: Throwable) {
            if (t !is SecurityException) {
                deviceErrors.add("manufacturerName: ${t.javaClass.simpleName}")
            }
            null
        }
        val hasPerm = try {
            manager.hasPermission(device)
        } catch (t: Throwable) {
            deviceErrors.add("hasPermission: ${t.javaClass.simpleName}")
            false
        }

        return UsbDeviceDiagnostic(
            deviceName = safeName,
            vendorId = safeVid,
            productId = safePid,
            productName = product,
            manufacturerName = manufacturer,
            deviceClass = safeClass,
            deviceSubclass = safeSubclass,
            deviceProtocol = safeProtocol,
            deviceClassLabel = usbClassLabel(safeClass),
            interfaces = interfaceList,
            hasVideoClassInterface = hasVideo,
            hasAudioClassInterface = hasAudio,
            hasPermission = hasPerm,
            deviceInspectionError = deviceErrors.takeIf { it.isNotEmpty() }?.joinToString("; ")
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
        private const val TAG = "VisionEye_USB"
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
