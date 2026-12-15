# VisionEye — Phase 2B.1: USB Webcam Detection & Reconnection Recovery Report

> [!NOTE]
> **Verification Status**: Per Phase 2B.1 constraints, no Gradle builds, unit tests, instrumentation tests, or emulator tests were executed. **Physical hardware recovery on the POCO F5 + EMEET SmartCam C950 has NOT been verified yet** and requires manual compilation and device testing by the project owner in Android Studio.

---

## 1. Identified Software Defects & Suspected Root Causes

Inspecting the repository code alongside the cached `com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0` and `libuvc:3.6.0` AARs (`caches/`) revealed **five concrete software defects** plus **hardware/OS factors** that could cause the EMEET SmartCam C950 to be detected once and fail on subsequent connections:

### Confirmed Software Defects (From Source & Library Inspection)
1. **`USBMonitor` `RECEIVER_NOT_EXPORTED` Drops System Attach/Detach Broadcasts on Android 13+/14+ (`libuvc-3.6.0`)**:
   - Inspection of `com/jiangdg/usb/USBMonitor.class` showed `register()` registers its single `mUsbReceiver` (handling `ACTION_USB_DEVICE_ATTACHED`, `ACTION_USB_DEVICE_DETACHED`, and `com.serenegiant.USB_PERMISSION.*`) with `Context.RECEIVER_NOT_EXPORTED`.
   - On Android 14+ (targetSdk 36 / POCO F5), `RECEIVER_NOT_EXPORTED` blocks system broadcasts (`ACTION_USB_DEVICE_ATTACHED` and `ACTION_USB_DEVICE_DETACHED`), so `MultiCameraClient`'s `IDeviceConnectCallBack.onAttachDev` and `onDetachDec` can fail to fire on unplug/replug.
   - Meanwhile, [UsbDeviceDiagnostics.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/usb/UsbDeviceDiagnostics.kt) (`RECEIVER_EXPORTED`) did receive attach/detach broadcasts, but `CameraTestScreen` did not notify `DirectUvcBridge.refreshDevices()` when `usbDiagnostics` updated.
2. **Restrictive `default_device_filter.xml` in `libausbc-3.6.0`**:
   - Inspection of `libausbc-3.6.0.aar!/res/xml/default_device_filter.xml` revealed `<usb-device class="239" subclass="2" />` and `<usb-device class="14" subclass="9" />`, omitting standard UVC per-interface devices (`deviceClass = 0` with `interfaceClass = 14`, `interfaceSubclass = 1/2`). Without an explicit `DeviceFilter` for `USB_CLASS_VIDEO` (`14`, wildcard subclass `-1`), `MultiCameraClient.getDeviceList()` can return empty even when `UsbManager` sees a UVC device.
3. **Leaked / Stale `UsbControlBlock` & `activeDevice` Across Detach and Replug (`AndroidUvcPreviewBackend.kt`)**:
   - Previously, `onDetachDec` nulled `activeCtrlBlock = null` without calling `activeCtrlBlock?.close()` (potentially leaking the native `UsbDeviceConnection` handle), and only ran if `wasActive || wantPreview`.
   - `refreshDevices()` did not close/clear `activeCtrlBlock` when `device == null` or when `device.deviceName` changed across unplug/replug (e.g., `/dev/bus/usb/001/002` → `/dev/bus/usb/001/003`), allowing a stale `UsbControlBlock` to remain attached to a newer `UsbDevice`.
4. **Thread Hop & Stuck `WAITING_USB_PERMISSION` State (`AndroidUvcPreviewBackend.kt`)**:
   - `IDeviceConnectCallBack` methods updated state directly without consistently marshaling onto `mainHandler`, and `requestUsbPermission()` / `startPreview()` had no timeout if `USBMonitor` never fired `onConnectDev` or `onCancelDev` (for instance, when USB permission was already granted via `UsbDiagnosticsMonitor` or `USBMonitor`'s internal permission cache mismatched `UsbManager`).
5. **`UsbDiagnosticsMonitor.requestPermission` Missing Receiver Guard (`UsbDeviceDiagnostics.kt`)**:
   - `requestPermission()` did not verify `isPermissionReceiverRegistered` before calling `UsbManager.requestPermission(...)`.

### Suspected / Hardware-Level Contributors (Unverified Until Physical Test)
- **Xiaomi HyperOS / MIUI USB OTG Auto-Off & Power Budgeting (POCO F5)**: HyperOS often disables OTG automatically after ~10 minutes of inactivity or throttles/drops bus-powered 5V 500mA UVC devices depending on cable/OTG adapter quality or battery saver state.
- **Android 10+ `CAMERA` Permission Gating**: `UsbManager.getDeviceList()` can hide UVC video devices until Android `CAMERA` runtime permission is granted.

---

## 2. Changes Implemented

1. **Reliable System Attach/Detach Synchronization & Generic UVC Filter ([AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt))**:
   - Added a dedicated `RECEIVER_EXPORTED` `systemUsbReceiver` in `AndroidUvcPreviewBackend` listening for `ACTION_USB_DEVICE_ATTACHED` and `ACTION_USB_DEVICE_DETACHED` (paired cleanly in `startMonitoring()` / `stopMonitoring()`), compensating for `USBMonitor`'s `RECEIVER_NOT_EXPORTED` behavior without modifying the UVC library version.
   - Added `DeviceFilter(-1, -1, UsbConstants.USB_CLASS_VIDEO, -1, -1, null, null, null)` to `MultiCameraClient` (zero hardcoded VID/PID).
   - Marshaled `IDeviceConnectCallBack` events onto `mainHandler`, added `ensureClientRegisteredAndFiltered()`, and synced `CameraTestScreen` `usbDiagnostics` updates via `LaunchedEffect` to call `directUvcBridge.refreshDevices()`.
2. **Safe Reconnection, Control Block Ownership & Bounded Permission Timeout ([AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt))**:
   - Added `closeActiveControlBlock(reason)` and called it on detach, disconnect, permission denial/revocation, device node change across replug, `refreshDevices()` with no device, and `stopMonitoring()`.
   - Matched `activeCtrlBlock.device?.deviceName == device.deviceName` before opening `CameraUVC`.
   - Added a 4-second `PERMISSION_TIMEOUT_MS` guard so stuck `WAITING_USB_PERMISSION` transitions to `ERROR` with actionable diagnostics (`usbPermission`, `libraryDevices`, `node`) without infinite auto-retry loops.
   - Verified `surfaceReady` against both `texView.isAvailable || isSurfaceReady` and `texView.surfaceTexture != null`.
3. **Separated Discovery Diagnostics & 6-Condition Classification ([DirectUvcContract.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt), [CameraTestScreen.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt))**:
   - Separated `androidUvcDeviceCount` (`UsbManager`) from `libraryDiscoveredDeviceCount` / `libraryDiscoveredDeviceName` (`MultiCameraClient.getDeviceList()`).
   - Added `UvcDiscoveryCondition` distinguishing:
     - `ANDROID_NO_USB_DEVICE`
     - `ANDROID_USB_NO_VIDEO_INTERFACE`
     - `ANDROID_UVC_LIBRARY_NOT_DISCOVERED`
     - `CAMERA_PERMISSION_MISSING`
     - `USB_PERMISSION_REQUIRED`
     - `CAMERA_OPEN_FAILED`
     - `CAMERA_OPENED_NO_FRAMES`
     - `STREAMING_FRAMES`
     - `READY_IDLE`
   - Exposed all 15 required diagnostic fields in `CameraTestScreen` and `DirectUvcBridge.formatDiagnosticReportSection()`.
   - Added `Audio class interface` visibility in `UsbConnectionSection` and ensured `UsbDiagnosticsMonitor.requestPermission` verifies receiver registration first ([UsbDeviceDiagnostics.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/usb/UsbDeviceDiagnostics.kt)).
4. **Structured Logcat Diagnostics (`VisionEye_USB`)**:
   - Standardized Logcat tag `VisionEye_USB` across [UsbDeviceDiagnostics.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/usb/UsbDeviceDiagnostics.kt), [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt), and [CameraManager.kt](file:///c:/Users/benny/College/VisionEye/app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt) for lifecycle transitions, enumeration, permission outcomes, `UsbControlBlock` open/close, and error reasons—without per-frame logging or device serial numbers.

---

## 3. USB Lifecycle: Before vs. After

| Stage | Before Phase 2B.1 | After Phase 2B.1 |
| :--- | :--- | :--- |
| **Attach / Detach** | Relied on `USBMonitor` (`RECEIVER_NOT_EXPORTED` on Android 14+); `UsbDiagnosticsMonitor` changes did not refresh `DirectUvcBridge`. | Dual path: `RECEIVER_EXPORTED` receiver inside `AndroidUvcPreviewBackend` + `LaunchedEffect(usbDiagnostics.lastUpdatedAtMs)` in `CameraTestScreen`. |
| **Library Filtering** | `libausbc` `default_device_filter.xml` only (no wildcard `USB_CLASS_VIDEO` filter). | Adds `DeviceFilter(-1, -1, USB_CLASS_VIDEO, -1, -1, null, null, null)` after `register()`. |
| **Replug / Stale State** | `activeCtrlBlock` not closed on detach and retained across device-node changes in `refreshDevices()`. | `closeActiveControlBlock(...)` runs on detach, disconnect, node change, absent device, permission loss, and `stopMonitoring()`. |
| **Permission Flow** | Could hang in `WAITING_USB_PERMISSION` if `USBMonitor` missed callback; `UsbDiagnosticsMonitor` didn't verify receiver before `requestPermission`. | `UsbDiagnosticsMonitor` ensures receiver registration; `AndroidUvcPreviewBackend` verifies `isRegistered()` and applies a 4s bounded timeout to `ERROR`. |
| **Diagnostics** | Collapsed missing-device / non-video / library-mismatch / permission failures. | `UvcDiscoveryCondition` + 15 distinct diagnostic fields + `VisionEye_USB` Logcat logs. |

---

## 4. Resource Ownership and Cleanup

- **`MultiCameraClient` / `USBMonitor`**: Registered on `startMonitoring()`; `unRegister()` called on `stopMonitoring()` (avoiding `USBMonitor.destroy()` so the library singleton remains reusable on re-entry).
- **`UsbControlBlock`**: Owned exclusively by `AndroidUvcPreviewBackend.activeCtrlBlock`; always closed via `closeActiveControlBlock()` before replacement, on detach/disconnect, on device-node change, and on `stopMonitoring()`.
- **`CameraUVC`**: Opened only when `activeCtrlBlock` matches `activeDevice.deviceName` and `TextureView` surface is available; closed in `closeActiveCameraInternal()` on stop, detach, disconnect, surface destroy, and `ON_STOP` backgrounding.
- **`PendingUvcFrame` / `deliveryExecutor`**: Bounded 1-frame slot cleared and `close()`d on every session generation bump; `VisionEye-UvcFrameDelivery` executor shut down in `stopMonitoring()` and lazily recreated via `ensureDeliveryExecutor()` on restart.
- **Broadcast Receivers**: Both `UsbDiagnosticsMonitor` and `AndroidUvcPreviewBackend` pair `registerReceiver` with `unregisterReceiver` inside `stopMonitoring()`.

---

## 5. Added Diagnostic Fields & Logcat Tags

- **New Fields in `UvcDiagnosticState` (`DirectUvcContract.kt`)**:
  - `isUvcMonitorRegistered`, `androidUvcDeviceCount`, `libraryDiscoveredDeviceCount`, `libraryDiscoveredDeviceName`, `interfaceClassesSummary`, `hasVideoInterface`, `hasAudioInterface`, `activeSessionGeneration`, `lastAttachDetachEvent`, plus `UvcDiscoveryCondition`.
- **Exposed in `CameraTestScreen` & Diagnostic Report**:
  - Android USB host availability, `UsbManager` device count, Android `CAMERA` permission, USB product name, VID/PID, interface classes, video & audio interface availability, USB device permission, `USBMonitor` registration status, UVC library vs. Android UVC counts, UVC connection state, active session generation, last attach/detach event, and last failure reason.
- **Logcat Tag**: `VisionEye_USB` (across `UsbDeviceDiagnostics.kt`, `AndroidUvcPreviewBackend.kt`, and `CameraManager.kt`).

---

## 6. Remaining Hardware Uncertainties

Because no physical testing was run in Phase 2B.1, the following remain **unverified** on the **POCO F5 + EMEET SmartCam C950**:
1. Whether POCO F5 HyperOS/MIUI disables USB OTG power or requires toggling **OTG** in Android Settings between sessions.
2. Whether the USB-C OTG adapter/cable reliably sustains **5V, 500mA** for the EMEET SmartCam C950 without brownout/re-enumeration loops.
3. Whether `USBMonitor.requestPermission()` inside `libuvc-3.6.0` cleanly opens `UsbControlBlock` on POCO F5 when permission was already granted or revoked previously, or whether `USBMonitor`'s internal `mUsbReceiver` (`RECEIVER_NOT_EXPORTED`) interferes with `USB_PERMISSION` on POCO F5's Android OS version.
4. Whether the EMEET SmartCam C950 negotiates `640 × 480 MJPEG` and emits `NV21` callbacks through `CameraUVC` (vs. `RGBA` or requiring `YUY2` fallback).
5. Webcam USB microphone capture and simultaneous Bluetooth earbud routing (explicitly out of scope).

---

## 7. Manual Android Studio Validation Procedure

1. Open `C:\Users\benny\College\VisionEye` in **Android Studio** (Gradle JDK: Java 21 / Studio JBR) and verify `:app` is set to **`debug`**.
2. Run **Build → Make Project** (`Ctrl + F9`) to verify clean compilation (and optionally check **`release`** variant compiles).
3. On the **POCO F5**, confirm **Settings → Additional settings → OTG** (if present on HyperOS/MIUI) is enabled, and open Android Studio **Logcat** filtered by `tag:VisionEye_USB`.
4. Deploy `debug` to the **POCO F5** (`Shift + F10`) and test **Camera Test** (`CameraTestScreen`):
   - **Cold attach check**: Open **Camera Test** with the EMEET SmartCam C950 already plugged in → verify `UsbManager device count`, `Video interface available`, `Audio interface available`, `USBMonitor registration`, and `UVC library device discovery`.
   - **Unplug / replug check**: Unplug and replug the webcam while **Camera Test** is open → verify `Last attach/detach event` updates and `UVC library device discovery` recovers without restarting the app.
   - **Permission denial & retry**: Deny USB permission once, observe clear status (`USB permission is missing or denied`), then tap **Request UVC USB permission** or **Start preview** again and grant permission.
   - **Repeated start/stop & backgrounding**: Start and stop preview 3+ times, background (`Home`) and reopen the app, leave **Camera Test** and reopen it, and confirm preview & frame counters resume cleanly.
   - Tap **Copy diagnostic report** and capture both the report and `VisionEye_USB` Logcat lines if any hardware/OS failure persists.

---

## 8. Git Diff Summary

### Phase 2B.1 Modified Files (`git diff --stat` relative to HEAD, cumulative with Phase 2B on shared files)
- `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt` | 775 changes (+651/-124)
- `app/src/main/java/com/bibin/visioneye/camera/CameraManager.kt` | 114 changes (+109/-5)
- `app/src/main/java/com/bibin/visioneye/camera/usb/UsbDeviceDiagnostics.kt` | 27 changes (+23/-4)
- `app/src/main/java/com/bibin/visioneye/camera/uvc/DirectUvcContract.kt` | 110 changes (+106/-4)
- `app/src/main/java/com/bibin/visioneye/ui/screens/CameraTestScreen.kt` | 154 changes (+114/-40)

### Added Report
- `docs/PHASE_2B1_USB_RECOVERY_REPORT.md`

All Phase 1, Phase 2A, hardware doc, Phase 2B, and Phase 2B.1 changes remain local and uncommitted on `main`.

---

## 9. Phase 2B.1 Compilation Hotfix (`AndroidUSBCamera 3.6.0` API Compatibility)

> [!NOTE]
> **Compilation Status**: No Gradle build or automated test was executed after this hotfix. Compilation in Android Studio (`:app:compileDebugKotlin`) remains to be verified manually by the project owner.

### 9.1 Original Nine Compiler Errors (`:app:compileDebugKotlin`)
Reported in `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`:
- Line 471: `Unresolved reference 'addDeviceFilter'`
- Line 477: `Unresolved reference 'isRegistered'`
- Line 529: `Unresolved reference 'isRegistered'`
- Line 641: `Unresolved reference 'isRegistered'`
- Line 645: `Unresolved reference 'isRegistered'`
- Line 943: `Unresolved reference 'isRegistered'`
- Line 946: `Unresolved reference 'addDeviceFilter'`
- Line 950: `Unresolved reference 'isRegistered'`
- Line 1044: `Unresolved reference 'isRegistered'`

### 9.2 Root Cause
`USBMonitor` (`libuvc-3.6.0`) exposes `addDeviceFilter(DeviceFilter)` and `isRegistered()`, whereas `MultiCameraClient` (`libausbc-3.6.0`) wraps `USBMonitor` without forwarding those exact signatures:
- `MultiCameraClient` exposes the plural `addDeviceFilters(List<DeviceFilter>)` / `removeDeviceFilters(List<DeviceFilter>)` rather than `addDeviceFilter(DeviceFilter)`.
- `MultiCameraClient.isMonitorRegistered()` is `private final`, and no public registration-status accessor exists on `MultiCameraClient`.

### 9.3 Verified Public Library Method Signatures (`javap -p` on Cached `3.6.0` JARs)
Inspected using `C:\Program Files\Android\Android Studio\jbr\bin\javap.exe` against the cached `libausbc-3.6.0` and `libuvc-3.6.0` `classes.jar` artifacts:
- **`com.jiangdg.ausbc.MultiCameraClient`**:
  - `public com.jiangdg.ausbc.MultiCameraClient(android.content.Context, com.jiangdg.ausbc.callback.IDeviceConnectCallBack);`
  - `public final void register();`
  - `public final void unRegister();`
  - `public final void destroy();`
  - `public final boolean requestPermission(android.hardware.usb.UsbDevice);`
  - `public final java.lang.Boolean hasPermission(android.hardware.usb.UsbDevice);`
  - `public final java.util.List<android.hardware.usb.UsbDevice> getDeviceList(java.util.List<com.jiangdg.usb.DeviceFilter>);` (`getDeviceList$default` defaults argument to `null`)
  - `public final void addDeviceFilters(java.util.List<com.jiangdg.usb.DeviceFilter>);`
  - `public final void removeDeviceFilters(java.util.List<com.jiangdg.usb.DeviceFilter>);`
  - `private final boolean isMonitorRegistered();` *(private — inaccessible)*
- **`com.jiangdg.usb.USBMonitor`**:
  - `public synchronized void register() throws java.lang.IllegalStateException;`
  - `public synchronized void unregister() throws java.lang.IllegalStateException;`
  - `public synchronized boolean isRegistered();`
  - `public void addDeviceFilter(com.jiangdg.usb.DeviceFilter)` / `public void addDeviceFilter(java.util.List<com.jiangdg.usb.DeviceFilter>)`
  - `public void removeDeviceFilter(com.jiangdg.usb.DeviceFilter)` / `public void removeDeviceFilter(java.util.List<com.jiangdg.usb.DeviceFilter>)`
  - `public void destroy();`
- **`com.jiangdg.usb.DeviceFilter`**:
  - `public com.jiangdg.usb.DeviceFilter(int, int, int, int, int, java.lang.String, java.lang.String, java.lang.String);`

### 9.4 Exact Replacements
1. **Filter registration (Lines 471 & 946)**:
   - Replaced `client.addDeviceFilter(DeviceFilter(...))` with `client.addDeviceFilters(listOf(genericUvcDeviceFilter))` using a lazy `genericUvcDeviceFilter` (`DeviceFilter(-1, -1, UsbConstants.USB_CLASS_VIDEO, -1, -1, null, null, null)`).
   - Guarded with `hasAppliedGenericUvcFilter` so duplicate filters are not added during refresh or restart, and paired with `client.removeDeviceFilters(listOf(genericUvcDeviceFilter))` in `stopMonitoring()`.
2. **Registration state checks (Lines 477, 529, 641, 645, 943, 950, 1044)**:
   - Introduced application-owned `isClientMonitorRegistered`, `registeredClientRef`, and helper `isClientMonitorRegisteredForCurrentClient()` (`cameraClient != null && registeredClientRef === cameraClient && isClientMonitorRegistered`).
   - Replaced all seven `isRegistered()` calls with `isClientMonitorRegisteredForCurrentClient()`.

### 9.5 Registration State Lifecycle
- **Client creation / replacement**: `registeredClientRef = null`, `isClientMonitorRegistered = false`, `hasAppliedGenericUvcFilter = false`.
- **Successful `register()`**: `registeredClientRef = client`, `isClientMonitorRegistered = true` (set only after `client.register()` returns without throwing).
- **Registration failure (`catch`)**: `registeredClientRef = null`, `isClientMonitorRegistered = false`, `hasAppliedGenericUvcFilter = false`, `cameraClient = null`, `isMonitoring = false`.
- **Unregistration / teardown (`stopMonitoring()`)**: Removes `genericUvcDeviceFilter` if applied, calls `client?.unRegister()` (without calling `destroy()`), then resets `registeredClientRef = null`, `isClientMonitorRegistered = false`, `hasAppliedGenericUvcFilter = false`, `cameraClient = null`, `isMonitoring = false`.
- **Restart after stop**: `startMonitoring()` creates a new `MultiCameraClient`, sets `isClientMonitorRegistered = false` before `register()`, and transitions to `true` upon success.

### 9.6 Modified Files (Hotfix)
- [AndroidUvcPreviewBackend.kt](file:///c:/Users/benny/College/VisionEye/app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt)
- [PHASE_2B1_USB_RECOVERY_REPORT.md](file:///c:/Users/benny/College/VisionEye/docs/PHASE_2B1_USB_RECOVERY_REPORT.md)

### 9.7 Remaining Assumptions
- `isClientMonitorRegistered` (surfaced as `UvcDiagnosticState.isUvcMonitorRegistered`) represents **VisionEye's local application-tracked lifecycle state** (`register()` / `unRegister()`), not an independently queried internal `USBMonitor` singleton boolean (because `MultiCameraClient.isMonitorRegistered()` is `private`).
- If external code or another component ever mutates the `USBMonitor` singleton directly, `isClientMonitorRegistered` would not reflect that external mutation.

### 9.8 Hotfix Git Diff Summary
- `app/src/debug/java/com/bibin/visioneye/camera/uvc/AndroidUvcPreviewBackend.kt`: cumulative diff relative to `HEAD` is now `823` changes (`722 insertions(+), 101 deletions(-)`). Static search across `app/src/` confirms zero remaining `addDeviceFilter` (singular) or `isRegistered` calls.
