package com.bibin.visioneye.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Callback interface from the underlying TTS engine into [DefaultSpeechController].
 */
interface SpeechEngineListener {
    fun onEngineReady()
    fun onEngineInitFailed(reason: String)
    fun onUtteranceStarted(utteranceId: String)
    fun onUtteranceCompleted(utteranceId: String)
    fun onUtteranceInterrupted(utteranceId: String)
    fun onUtteranceCancelled(utteranceId: String)
    fun onUtteranceError(utteranceId: String, errorCode: Int? = null)
}

/**
 * Thin hardware/platform abstraction over Android [TextToSpeech] so speech lifecycle,
 * timeouts, and priority arbitration can be tested deterministically on the JVM.
 */
interface SpeechEngine {
    fun initialize(listener: SpeechEngineListener)
    fun speak(text: String, queueMode: Int, utteranceId: String): Boolean
    fun stop(): Boolean
    fun setSpeechRate(rate: Float)
    fun setPitch(pitch: Float)
    fun shutdown()
}

/**
 * Production Android [TextToSpeech] engine implementation.
 */
class AndroidTtsSpeechEngine(
    private val context: Context,
    private var speechRate: Float = 1.05f,
    private var speechPitch: Float = 1.0f
) : SpeechEngine, TextToSpeech.OnInitListener {

    private var textToSpeech: TextToSpeech? = null
    private var listener: SpeechEngineListener? = null
    private var isReady: Boolean = false
    private val lock = Any()

    override fun initialize(listener: SpeechEngineListener) {
        synchronized(lock) {
            this.listener = listener
            isReady = false
            try {
                textToSpeech = TextToSpeech(context.applicationContext, this)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to instantiate Android TextToSpeech", t)
                listener.onEngineInitFailed(t.localizedMessage ?: "TextToSpeech instantiation failed")
            }
        }
    }

    override fun onInit(status: Int) {
        val currentListener: SpeechEngineListener?
        val initSucceeded: Boolean
        var failureReason = "TextToSpeech init failed with status $status"

        synchronized(lock) {
            currentListener = listener
            val tts = textToSpeech
            if (status == TextToSpeech.SUCCESS && tts != null) {
                val langResult = tts.setLanguage(Locale.US)
                if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "Locale.US not supported by TTS; falling back to default locale.")
                    tts.language = Locale.getDefault()
                }
                tts.setSpeechRate(speechRate)
                tts.setPitch(speechPitch)
                tts.setOnUtteranceProgressListener(createProgressListener())
                isReady = true
                initSucceeded = true
            } else {
                isReady = false
                initSucceeded = false
                if (tts == null) {
                    failureReason = "TextToSpeech instance was null on init"
                }
            }
        }

        if (initSucceeded) {
            currentListener?.onEngineReady()
        } else {
            Log.e(TAG, failureReason)
            currentListener?.onEngineInitFailed(failureReason)
        }
    }

    override fun speak(text: String, queueMode: Int, utteranceId: String): Boolean {
        val tts = synchronized(lock) {
            if (!isReady) return false
            textToSpeech
        } ?: return false

        return try {
            val result = tts.speak(text, queueMode, null, utteranceId)
            result == TextToSpeech.SUCCESS
        } catch (t: Throwable) {
            Log.e(TAG, "Android TextToSpeech.speak failed for utteranceId=$utteranceId", t)
            false
        }
    }

    override fun stop(): Boolean {
        val tts = synchronized(lock) { textToSpeech } ?: return false
        return try {
            tts.stop() == TextToSpeech.SUCCESS
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping Android TextToSpeech", t)
            false
        }
    }

    override fun setSpeechRate(rate: Float) {
        synchronized(lock) {
            speechRate = rate
            if (isReady) {
                textToSpeech?.setSpeechRate(rate)
            }
        }
    }

    override fun setPitch(pitch: Float) {
        synchronized(lock) {
            speechPitch = pitch
            if (isReady) {
                textToSpeech?.setPitch(pitch)
            }
        }
    }

    override fun shutdown() {
        synchronized(lock) {
            isReady = false
            listener = null
            try {
                textToSpeech?.stop()
                textToSpeech?.shutdown()
            } catch (t: Throwable) {
                Log.w(TAG, "Error shutting down Android TextToSpeech", t)
            } finally {
                textToSpeech = null
            }
        }
    }

    private fun createProgressListener(): UtteranceProgressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            listener?.onUtteranceStarted(utteranceId ?: "")
        }

        override fun onDone(utteranceId: String?) {
            listener?.onUtteranceCompleted(utteranceId ?: "")
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            val id = utteranceId ?: ""
            if (interrupted) {
                listener?.onUtteranceInterrupted(id)
            } else {
                listener?.onUtteranceCancelled(id)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            listener?.onUtteranceError(utteranceId ?: "", null)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            listener?.onUtteranceError(utteranceId ?: "", errorCode)
        }
    }

    companion object {
        private const val TAG = "AndroidTtsSpeechEngine"
    }
}
