package com.bibin.visioneye.camera.source

import android.content.Context
import com.bibin.visioneye.camera.uvc.UvcResolution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-selected camera acquisition preference for Mobility Assistance ([VisionMode.NAVIGATE]).
 *
 * Kept strictly distinct from the currently active camera session so unplugging a USB webcam
 * does not silently overwrite the user's saved preference, and non-mobility modes (OCR, Currency,
 * People) keep using their existing phone-camera pipeline.
 */
enum class MobilityCameraSourcePreference(
    val storageKey: String,
    val displayLabel: String
) {
    PHONE_CAMERA("phone_camera", "Phone camera"),
    USB_WEBCAM("usb_webcam", "USB webcam");

    companion object {
        fun fromStorageKey(key: String?): MobilityCameraSourcePreference {
            return entries.firstOrNull { it.storageKey == key } ?: PHONE_CAMERA
        }
    }
}

/**
 * Contract for persisting the user's mobility camera preferences locally.
 *
 * Temporary OS USB device-node paths (e.g., `/dev/bus/usb/001/002`) are never stored here.
 */
interface MobilityCameraPreferencesRepository {
    val preferredSource: StateFlow<MobilityCameraSourcePreference>
    val preferredUvcResolution: StateFlow<UvcResolution>

    fun setPreferredSource(source: MobilityCameraSourcePreference)
    fun setPreferredUvcResolution(resolution: UvcResolution)
}

/**
 * [SharedPreferences]-backed local preference repository defaulting to [MobilityCameraSourcePreference.PHONE_CAMERA]
 * and [UvcResolution.DEFAULT_CONSERVATIVE] (`640x480`).
 */
class SharedPreferencesMobilityCameraPreferencesRepository(
    context: Context
) : MobilityCameraPreferencesRepository {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private val _preferredSource = MutableStateFlow(readStoredSource())
    override val preferredSource: StateFlow<MobilityCameraSourcePreference> =
        _preferredSource.asStateFlow()

    private val _preferredUvcResolution = MutableStateFlow(readStoredResolution())
    override val preferredUvcResolution: StateFlow<UvcResolution> =
        _preferredUvcResolution.asStateFlow()

    override fun setPreferredSource(source: MobilityCameraSourcePreference) {
        if (_preferredSource.value != source) {
            _preferredSource.value = source
        }
        prefs.edit().putString(KEY_PREFERRED_SOURCE, source.storageKey).apply()
    }

    override fun setPreferredUvcResolution(resolution: UvcResolution) {
        if (resolution.width <= 0 || resolution.height <= 0) return
        if (_preferredUvcResolution.value != resolution) {
            _preferredUvcResolution.value = resolution
        }
        prefs.edit()
            .putInt(KEY_UVC_RES_WIDTH, resolution.width)
            .putInt(KEY_UVC_RES_HEIGHT, resolution.height)
            .apply()
    }

    private fun readStoredSource(): MobilityCameraSourcePreference {
        return MobilityCameraSourcePreference.fromStorageKey(
            prefs.getString(KEY_PREFERRED_SOURCE, null)
        )
    }

    private fun readStoredResolution(): UvcResolution {
        val w = prefs.getInt(KEY_UVC_RES_WIDTH, UvcResolution.DEFAULT_CONSERVATIVE.width)
        val h = prefs.getInt(KEY_UVC_RES_HEIGHT, UvcResolution.DEFAULT_CONSERVATIVE.height)
        return if (w > 0 && h > 0) {
            UvcResolution(w, h)
        } else {
            UvcResolution.DEFAULT_CONSERVATIVE
        }
    }

    companion object {
        private const val PREFS_NAME = "visioneye_mobility_camera_prefs"
        private const val KEY_PREFERRED_SOURCE = "preferred_mobility_source"
        private const val KEY_UVC_RES_WIDTH = "preferred_uvc_res_width"
        private const val KEY_UVC_RES_HEIGHT = "preferred_uvc_res_height"
    }
}

/**
 * Deterministic in-memory implementation used for unit tests without Android persistence.
 */
class InMemoryMobilityCameraPreferencesRepository(
    initialSource: MobilityCameraSourcePreference = MobilityCameraSourcePreference.PHONE_CAMERA,
    initialResolution: UvcResolution = UvcResolution.DEFAULT_CONSERVATIVE
) : MobilityCameraPreferencesRepository {

    private val _preferredSource = MutableStateFlow(initialSource)
    override val preferredSource: StateFlow<MobilityCameraSourcePreference> =
        _preferredSource.asStateFlow()

    private val _preferredUvcResolution = MutableStateFlow(initialResolution)
    override val preferredUvcResolution: StateFlow<UvcResolution> =
        _preferredUvcResolution.asStateFlow()

    override fun setPreferredSource(source: MobilityCameraSourcePreference) {
        _preferredSource.value = source
    }

    override fun setPreferredUvcResolution(resolution: UvcResolution) {
        if (resolution.width > 0 && resolution.height > 0) {
            _preferredUvcResolution.value = resolution
        }
    }
}
