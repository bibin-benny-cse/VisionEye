package com.bibin.visioneye.camera.source

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Global application-wide camera acquisition source preference.
 *
 * Applies across compatible camera-consuming features (starting with Obstacle Detection in
 * M1.1R-A; remaining modes migrate in M1.1R-B). Kept strictly separate from active streaming
 * state so hardware disconnection never alters the user's saved selection.
 */
enum class GlobalCameraSource(
    val storageKey: String,
    val displayLabel: String
) {
    PHONE_CAMERA("phone_camera", "Phone camera"),
    USB_WEBCAM("usb_webcam", "USB webcam");

    fun toggled(): GlobalCameraSource = when (this) {
        PHONE_CAMERA -> USB_WEBCAM
        USB_WEBCAM -> PHONE_CAMERA
    }

    companion object {
        fun fromStorageKey(key: String?): GlobalCameraSource {
            return entries.firstOrNull { it.storageKey == key } ?: PHONE_CAMERA
        }
    }
}

/**
 * Persists the single global camera-source preference locally without storing temporary OS
 * USB device-node paths (such as `/dev/bus/usb/...`).
 */
interface GlobalCameraPreferencesRepository {
    val preferredSource: StateFlow<GlobalCameraSource>

    fun setPreferredSource(source: GlobalCameraSource)

    fun togglePreferredSource(): GlobalCameraSource {
        val next = preferredSource.value.toggled()
        setPreferredSource(next)
        return next
    }
}

/**
 * [SharedPreferences]-backed global camera preference repository.
 *
 * Performs a one-time idempotent migration from the legacy M1.2 mobility-specific preference
 * (`visioneye_mobility_camera_prefs`) on first initialization so existing user selections carry
 * forward without maintaining parallel preference stores.
 */
class SharedPreferencesGlobalCameraPreferencesRepository internal constructor(
    private val prefs: SharedPreferences,
    private val legacyPrefsProvider: () -> SharedPreferences
) : GlobalCameraPreferencesRepository {

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        legacyPrefsProvider = {
            context.applicationContext.getSharedPreferences(LEGACY_MOBILITY_PREFS_NAME, Context.MODE_PRIVATE)
        }
    )

    private val _preferredSource: MutableStateFlow<GlobalCameraSource>

    init {
        migrateLegacyMobilityPreferenceIfNeeded()
        _preferredSource = MutableStateFlow(readStoredSource())
    }

    override val preferredSource: StateFlow<GlobalCameraSource> = _preferredSource.asStateFlow()

    override fun setPreferredSource(source: GlobalCameraSource) {
        if (_preferredSource.value != source) {
            _preferredSource.value = source
        }
        prefs.edit().putString(KEY_PREFERRED_SOURCE, source.storageKey).apply()
    }

    private fun readStoredSource(): GlobalCameraSource {
        return GlobalCameraSource.fromStorageKey(
            prefs.getString(KEY_PREFERRED_SOURCE, null)
        )
    }

    private fun migrateLegacyMobilityPreferenceIfNeeded() {
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED, false)) return

        val legacyPrefs = legacyPrefsProvider()
        val hasGlobalAlready = prefs.contains(KEY_PREFERRED_SOURCE)
        val legacySourceKey = legacyPrefs.getString(LEGACY_KEY_SOURCE, null)

        val editor = prefs.edit().putBoolean(KEY_LEGACY_MIGRATED, true)
        if (!hasGlobalAlready && legacySourceKey != null) {
            val migrated = GlobalCameraSource.fromStorageKey(legacySourceKey)
            editor.putString(KEY_PREFERRED_SOURCE, migrated.storageKey)
        }
        editor.apply()

        if (legacyPrefs.contains(LEGACY_KEY_SOURCE) ||
            legacyPrefs.contains(LEGACY_KEY_UVC_WIDTH) ||
            legacyPrefs.contains(LEGACY_KEY_UVC_HEIGHT)
        ) {
            legacyPrefs.edit()
                .remove(LEGACY_KEY_SOURCE)
                .remove(LEGACY_KEY_UVC_WIDTH)
                .remove(LEGACY_KEY_UVC_HEIGHT)
                .apply()
        }
    }

    companion object {
        const val PREFS_NAME = "visioneye_global_camera_prefs"
        const val KEY_PREFERRED_SOURCE = "preferred_global_camera_source"
        const val KEY_LEGACY_MIGRATED = "migrated_from_mobility_prefs_v1"

        const val LEGACY_MOBILITY_PREFS_NAME = "visioneye_mobility_camera_prefs"
        const val LEGACY_KEY_SOURCE = "preferred_mobility_source"
        private const val LEGACY_KEY_UVC_WIDTH = "preferred_uvc_res_width"
        private const val LEGACY_KEY_UVC_HEIGHT = "preferred_uvc_res_height"
    }
}

/**
 * Deterministic in-memory global preference repository for JVM unit tests.
 */
class InMemoryGlobalCameraPreferencesRepository(
    initialSource: GlobalCameraSource = GlobalCameraSource.PHONE_CAMERA
) : GlobalCameraPreferencesRepository {

    private val _preferredSource = MutableStateFlow(initialSource)
    override val preferredSource: StateFlow<GlobalCameraSource> = _preferredSource.asStateFlow()

    override fun setPreferredSource(source: GlobalCameraSource) {
        _preferredSource.value = source
    }
}
