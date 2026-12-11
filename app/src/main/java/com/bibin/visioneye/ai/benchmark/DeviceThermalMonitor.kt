package com.bibin.visioneye.ai.benchmark

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/**
 * Snapshot of public Android thermal and battery telemetry during sustained benchmarking.
 *
 * Uses strictly public Android APIs:
 * - [PowerManager.getCurrentThermalStatus] (Android 10 / API 29+)
 * - Sticky `Intent.ACTION_BATTERY_CHANGED` extras ([BatteryManager.EXTRA_TEMPERATURE] explicitly
 *   labeled as battery temperature, never SoC/CPU junction temperature).
 */
data class DeviceThermalSnapshot(
    val capturedAtElapsedMs: Long,
    val thermalStatusCode: Int?,
    val thermalStatusLabel: String,
    val batteryLevelPercent: Int?,
    val isCharging: Boolean?,
    val batteryStatusLabel: String,
    val batteryTempCelsius: Float?,
    val deviceModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val supportedAbis: List<String>
)

fun interface ThermalTelemetryProvider {
    fun captureSnapshot(): DeviceThermalSnapshot
}

/**
 * Default Android implementation of [ThermalTelemetryProvider] using public system services.
 */
class DeviceThermalMonitor(
    context: Context,
    private val elapsedTimeProvider: () -> Long = { SystemClock.elapsedRealtime() }
) : ThermalTelemetryProvider {

    private val appContext = context.applicationContext

    override fun captureSnapshot(): DeviceThermalSnapshot {
        val elapsedMs = runCatching { elapsedTimeProvider() }.getOrDefault(0L)

        var thermalCode: Int? = null
        var thermalLabel = "UNAVAILABLE"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (powerManager != null) {
                    val code = powerManager.currentThermalStatus
                    thermalCode = code
                    thermalLabel = mapThermalStatus(code)
                }
            } catch (_: Throwable) {
                thermalLabel = "UNAVAILABLE"
            }
        }

        var batteryPct: Int? = null
        var charging: Boolean? = null
        var statusLabel = "UNKNOWN"
        var batteryTempC: Float? = null

        try {
            val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batteryIntent != null) {
                val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    batteryPct = ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
                }
                val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                statusLabel = when (status) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> {
                        charging = true
                        "CHARGING"
                    }
                    BatteryManager.BATTERY_STATUS_FULL -> {
                        charging = false
                        "FULL"
                    }
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> {
                        charging = false
                        "DISCHARGING"
                    }
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> {
                        charging = false
                        "NOT_CHARGING"
                    }
                    else -> "UNKNOWN"
                }
                val rawTempTenths = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (rawTempTenths != Int.MIN_VALUE && rawTempTenths > -1000 && rawTempTenths < 2000) {
                    batteryTempC = rawTempTenths / 10.0f
                }
            }
        } catch (_: Throwable) {
            // Unavailable on headless test or restricted caller
        }

        return DeviceThermalSnapshot(
            capturedAtElapsedMs = elapsedMs,
            thermalStatusCode = thermalCode,
            thermalStatusLabel = thermalLabel,
            batteryLevelPercent = batteryPct,
            isCharging = charging,
            batteryStatusLabel = statusLabel,
            batteryTempCelsius = batteryTempC,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Unknown" },
            androidRelease = Build.VERSION.RELEASE ?: "Unknown",
            sdkInt = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        )
    }

    companion object {
        fun mapThermalStatus(code: Int): String = when (code) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN($code)"
        }
    }
}
