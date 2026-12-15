package com.bibin.visioneye.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.bibin.visioneye.core.mode.ModeChangeListener
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechIdGenerator
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechUtteranceListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Privacy-safe diagnostics for voice recognition and TTS coordination.
 * Excludes raw audio and free-form dictation transcripts.
 */
data class VoiceCoordinationDiagnostics(
    val recognitionState: String = "Idle",
    val activeSessionId: Long = 0L,
    val microphonePermissionGranted: Boolean = false,
    val speechSuspendedForListening: Boolean = false,
    val listeningActive: Boolean = false,
    val lastRecognitionError: String? = null,
    val lastCommandType: String? = null,
    val lastCommandOutcome: String? = null,
    val lastSessionTerminationReason: String? = null,
    val offlineRecognitionAvailable: Boolean = false
)

/**
 * Architectural contract for VisionEye button-activated voice command and dictation processing.
 */
interface VoiceController {
    /** Observable runtime state of the voice session. */
    val state: StateFlow<VoiceInputState>

    /** Observable voice/TTS coordination diagnostics. */
    val diagnostics: StateFlow<VoiceCoordinationDiagnostics>
        get() = MutableStateFlow(VoiceCoordinationDiagnostics())

    /** Current active screen context used for command scoping. */
    val currentScreenContext: StateFlow<VoiceScreenContext>

    /** Central registry containing all active UI voice actions. */
    val registry: VoiceCommandRegistry

    /** Updates the current screen context when navigating between screens. */
    fun setScreenContext(context: VoiceScreenContext)

    /** Initiates a single-utterance listening session. */
    fun startListening()

    /** Stops active listening and begins matching recognized results. */
    fun stopListening()

    /** Cancels an active or pending listening session and returns to Idle. */
    fun cancel()

    /** Stops non-emergency speech output cleanly without permanently disabling assistance. */
    fun stopSpeakingOutput() {}

    /** Executes a registered voice action directly by ID (reused by accessible UI controls). */
    fun executeActionById(actionId: String): Boolean = false

    /** Handles app backgrounding/pause lifecycle transitions cleanly. */
    fun onAppBackgrounded() {}

    /** Checks if the controller is currently capturing audio or dictation. */
    fun isListening(): Boolean

    /** Checks if RECORD_AUDIO permission is currently granted. */
    fun checkMicrophonePermission(): Boolean

    /** Called when the runtime microphone permission request dialog resolves. */
    fun onPermissionResult(granted: Boolean)

    /** Manually injects recognized speech text (useful for testing or fallback entry). */
    fun processSpokenText(spokenText: String)

    /** Configures language locale (default: Indian English en-IN). */
    fun setLanguage(locale: Locale)

    /** Configures or registers the active dictation consumer callback. */
    fun setDictationConsumer(consumer: ((DictationFieldType, String) -> VoiceActionResult)?)

    /** Releases all resources cleanly on application teardown. */
    fun destroy()
}

/**
 * Production implementation of [VoiceController] coordinating the native speech
 * recognition engine with Text-To-Speech output, mode transitions, and UI callbacks.
 *
 * Implements strict single-utterance semantics:
 * - Session-scoped recognition callbacks prevent obsolete or duplicate command dispatch
 * - Coordinates with [SpeechController.suspendNonCriticalSpeech] and [SpeechController.notifyListeningActive]
 * - Preserves [SpeechPriority.IMMEDIATE_SAFETY] interruption handling
 * - Restores non-critical speech policy on every completion, error, cancellation, timeout, or mode change
 */
class DefaultVoiceController(
    private val context: Context? = null,
    val speechController: SpeechController? = null,
    private val engine: SpeechRecognitionEngine = context?.let { AndroidSpeechRecognitionEngine(it) }
        ?: MockSpeechRecognitionEngine(),
    override val registry: VoiceCommandRegistry = VoiceCommandRegistry(),
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val waitForCueBeforeCapture: Boolean = (engine !is MockSpeechRecognitionEngine)
) : VoiceController, RecognitionCallback, ModeChangeListener {

    private val scope = CoroutineScope(SupervisorJob() + backgroundDispatcher)
    private val lock = Any()
    private val sessionSequence = AtomicLong(0L)

    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    override val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    private val _diagnostics = MutableStateFlow(
        VoiceCoordinationDiagnostics(
            microphonePermissionGranted = checkMicrophonePermission(),
            offlineRecognitionAvailable = engine.isOfflineRecognitionAvailable
        )
    )
    override val diagnostics: StateFlow<VoiceCoordinationDiagnostics> = _diagnostics.asStateFlow()

    private val _currentScreenContext = MutableStateFlow(VoiceScreenContext.MAIN_DASHBOARD)
    override val currentScreenContext: StateFlow<VoiceScreenContext> = _currentScreenContext.asStateFlow()

    // Default locale initially en-IN (Indian English) per requirements
    private var recognitionLocale: Locale = Locale.forLanguageTag("en-IN")

    private var dictationConsumer: ((DictationFieldType, String) -> VoiceActionResult)? = null
    private var activeDictationField: DictationFieldType? = null

    private var activeSessionId: Long = 0L
    private var activeSessionScreenContext: VoiceScreenContext = VoiceScreenContext.MAIN_DASHBOARD
    private var activeSessionResultConsumed: Boolean = false
    private var listeningLockHeld: Boolean = false

    private var lastRecognitionError: String? = null
    private var lastCommandType: String? = null
    private var lastCommandOutcome: String? = null
    private var lastSessionTerminationReason: String? = null

    private var startupCueJob: Job? = null
    private var watchdogJob: Job? = null
    private var executionJob: Job? = null
    private var idleResetJob: Job? = null
    private var safetyObserverJob: Job? = null

    init {
        // Register default global contextual help command
        registry.register(
            VoiceAction(
                id = "global_help",
                screenContext = null, // Global across all screens
                visibleLabel = "What can I do here?",
                canonicalCommand = "What can I do here?",
                aliases = listOf("What can I do here", "Help", "What can I do", "Commands", "Available commands"),
                description = "Speak the available controls on the current screen",
                onExecute = {
                    val helpText = registry.generateContextualHelp(_currentScreenContext.value)
                    VoiceActionResult.Success(helpText)
                }
            )
        )

        if (speechController != null) {
            safetyObserverJob = scope.launch {
                speechController.coordinationState.collect { coord ->
                    if (coord.safetyInterruptedListening) {
                        var interruptedSession = false
                        synchronized(lock) {
                            if (listeningLockHeld || isListening()) {
                                interruptedSession = true
                                terminateActiveSessionLocked(
                                    reason = "Safety announcement interrupted recognition",
                                    cancelEngine = true
                                )
                            }
                        }
                        if (interruptedSession) {
                            speechController.acknowledgeSafetyInterruption()
                        }
                    }
                }
            }
        }
        updateDiagnosticsLocked()
    }

    override fun setScreenContext(context: VoiceScreenContext) {
        synchronized(lock) {
            val previous = _currentScreenContext.value
            _currentScreenContext.value = context
            if (previous != context && (activeDictationField != null || listeningLockHeld || isListening())) {
                terminateActiveSessionLocked(
                    reason = "Screen context changed (${previous.name} -> ${context.name})",
                    cancelEngine = true
                )
            } else {
                updateDiagnosticsLocked()
            }
        }
    }

    override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {
        synchronized(lock) {
            if (listeningLockHeld || isListening() || activeDictationField != null || _state.value !is VoiceInputState.Idle) {
                terminateActiveSessionLocked(
                    reason = "Mode changed (${previousMode.name} -> ${newMode.name})",
                    cancelEngine = true
                )
            } else {
                updateDiagnosticsLocked()
            }
        }
    }

    override fun onAppBackgrounded() {
        synchronized(lock) {
            if (listeningLockHeld || isListening() || activeDictationField != null) {
                terminateActiveSessionLocked(
                    reason = "Application backgrounded",
                    cancelEngine = true
                )
            }
        }
    }

    override fun stopSpeakingOutput() {
        speechController?.stop()
    }

    override fun executeActionById(actionId: String): Boolean {
        val action: VoiceAction
        val syntheticSessionId: Long
        val targetContext: VoiceScreenContext
        synchronized(lock) {
            targetContext = _currentScreenContext.value
            val found = registry.getAvailableActions(targetContext).firstOrNull { it.id == actionId }
                ?: return false
            action = found
            if (listeningLockHeld || isListening()) {
                terminateActiveSessionLocked(
                    reason = "Direct button invocation ($actionId)",
                    cancelEngine = true
                )
            }
            idleResetJob?.cancel()
            idleResetJob = null
            executionJob?.cancel()
            syntheticSessionId = sessionSequence.incrementAndGet()
            activeSessionId = syntheticSessionId
            activeSessionScreenContext = targetContext
            activeSessionResultConsumed = true
            _state.value = VoiceInputState.Processing(action.canonicalCommand)
            updateDiagnosticsLocked()
        }

        executionJob = scope.launch {
            try {
                val result = action.onExecute()
                handleActionResult(syntheticSessionId, action.id, result)
            } catch (t: Throwable) {
                Log.e(TAG, "Error executing registered action ${action.id}", t)
                val err = "Error executing ${action.canonicalCommand}"
                synchronized(lock) {
                    if (activeSessionId != syntheticSessionId) return@launch
                    lastCommandType = action.id
                    lastCommandOutcome = "ExecutionError"
                    _state.value = VoiceInputState.SpeakingResult(err)
                    updateDiagnosticsLocked()
                }
                speakFeedback(err, SpeechPriority.USER_REQUESTED)
                resetToIdleAfterDelay(2000L, syntheticSessionId)
            }
        }
        return true
    }

    override fun setLanguage(locale: Locale) {
        synchronized(lock) {
            recognitionLocale = locale
        }
    }

    override fun setDictationConsumer(consumer: ((DictationFieldType, String) -> VoiceActionResult)?) {
        synchronized(lock) {
            dictationConsumer = consumer
        }
    }

    override fun checkMicrophonePermission(): Boolean {
        if (context == null) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun onPermissionResult(granted: Boolean) {
        if (granted) {
            synchronized(lock) {
                lastRecognitionError = null
                updateDiagnosticsLocked()
            }
            startListening()
        } else {
            val terminalSessionId: Long
            synchronized(lock) {
                terminalSessionId = sessionSequence.incrementAndGet()
                activeSessionId = terminalSessionId
                releaseTtsListeningCoordinationLocked()
                lastRecognitionError = "Microphone permission denied"
                lastSessionTerminationReason = "Permission denied"
                _state.value = VoiceInputState.Error("Microphone permission denied")
                updateDiagnosticsLocked()
            }
            speakFeedback("Microphone permission is required to use voice commands.", SpeechPriority.USER_REQUESTED)
            resetToIdleAfterDelay(2000L, terminalSessionId)
        }
    }

    override fun isListening(): Boolean {
        return when (_state.value) {
            is VoiceInputState.Listening,
            is VoiceInputState.Dictating -> true
            else -> false
        }
    }

    override fun startListening() {
        synchronized(lock) {
            if (isListening() || (startupCueJob?.isActive == true)) {
                Log.d(TAG, "Voice session already active; ignoring duplicate startListening()")
                return
            }

            idleResetJob?.cancel()
            idleResetJob = null
            executionJob?.cancel()
            executionJob = null

            if (!checkMicrophonePermission()) {
                releaseTtsListeningCoordinationLocked()
                _state.value = VoiceInputState.RequestingPermission
                lastRecognitionError = "Microphone permission required"
                updateDiagnosticsLocked()
                speakFeedback("Please grant microphone permission to speak commands.", SpeechPriority.USER_REQUESTED)
                return
            }

            if (!engine.isRecognitionAvailable) {
                val errSession = sessionSequence.incrementAndGet()
                activeSessionId = errSession
                releaseTtsListeningCoordinationLocked()
                lastRecognitionError = "Speech recognition service is unavailable"
                lastSessionTerminationReason = "Service unavailable"
                _state.value = VoiceInputState.Error("Speech recognition service unavailable")
                updateDiagnosticsLocked()
                speakFeedback("Speech recognition service is unavailable on this device.", SpeechPriority.USER_REQUESTED)
                resetToIdleAfterDelay(2500L, errSession)
                return
            }

            val sessionId = sessionSequence.incrementAndGet()
            activeSessionId = sessionId
            activeSessionScreenContext = _currentScreenContext.value
            activeSessionResultConsumed = false
            lastRecognitionError = null

            val isDictation = activeDictationField != null
            val dictationField = activeDictationField
            val sessionCallback = SessionRecognitionCallback(sessionId)

            if (!waitForCueBeforeCapture) {
                // Synchronous path for deterministic unit tests (MockSpeechRecognitionEngine)
                speechController?.stop()
                speakFeedback("Listening", SpeechPriority.NORMAL)
                acquireTtsListeningCoordinationLocked()
                _state.value = if (isDictation && dictationField != null) {
                    VoiceInputState.Dictating(dictationField, "Listening for ${dictationField.displayName}...")
                } else {
                    VoiceInputState.Listening("Listening for command...")
                }
                updateDiagnosticsLocked()
                engine.startListening(recognitionLocale, sessionCallback)
                startWatchdog(8000L, sessionId)
            } else {
                // Device path: announce short "Listening" cue BEFORE suspending & opening Android mic
                speechController?.stop()
                speechController?.notifyListeningActive(true)
                listeningLockHeld = true
                _state.value = if (isDictation && dictationField != null) {
                    VoiceInputState.Dictating(dictationField, "Starting recognition for ${dictationField.displayName}...")
                } else {
                    VoiceInputState.Listening("Starting recognition...")
                }
                updateDiagnosticsLocked()

                startupCueJob?.cancel()
                startupCueJob = scope.launch {
                    playPromptAndWaitCompletion(
                        prompt = "Listening",
                        maxWaitMs = 900L,
                        fallbackDelayMs = 450L
                    )
                    synchronized(lock) {
                        if (activeSessionId == sessionId) {
                            speechController?.suspendNonCriticalSpeech("voice_listening")
                            _state.value = if (isDictation && dictationField != null) {
                                VoiceInputState.Dictating(dictationField, "Listening for ${dictationField.displayName}...")
                            } else {
                                VoiceInputState.Listening("Listening for command...")
                            }
                            updateDiagnosticsLocked()
                            engine.startListening(recognitionLocale, sessionCallback)
                            startWatchdog(8000L, sessionId)
                        }
                    }
                }
            }
        }
    }

    override fun stopListening() {
        synchronized(lock) {
            if (startupCueJob?.isActive == true) {
                terminateActiveSessionLocked(
                    reason = "Stopped before microphone capture started",
                    cancelEngine = true
                )
                return
            }
            cancelWatchdogLocked()
            engine.stopListening()
        }
    }

    override fun cancel() {
        synchronized(lock) {
            terminateActiveSessionLocked(
                reason = "Cancelled",
                cancelEngine = true
            )
            Log.d(TAG, "Voice session cancelled and returned to Idle.")
        }
    }

    override fun destroy() {
        safetyObserverJob?.cancel()
        safetyObserverJob = null
        cancel()
        engine.destroy()
    }

    // --- RecognitionCallback Implementation (bound via SessionRecognitionCallback) ---

    private inner class SessionRecognitionCallback(
        private val sessionId: Long
    ) : RecognitionCallback {
        override fun onReadyForSpeech() {
            handleSessionReadyForSpeech(sessionId)
        }

        override fun onBeginningOfSpeech() {
            handleSessionBeginningOfSpeech(sessionId)
        }

        override fun onEndOfSpeech() {
            handleSessionEndOfSpeech(sessionId)
        }

        override fun onPartialResults(partialHypotheses: List<String>) {
            handleSessionPartialResults(sessionId, partialHypotheses)
        }

        override fun onError(errorCode: Int, errorMessage: String) {
            handleSessionError(sessionId, errorCode, errorMessage)
        }

        override fun onResults(hypotheses: List<String>) {
            handleSessionResults(sessionId, hypotheses)
        }
    }

    override fun onReadyForSpeech() {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionReadyForSpeech(currentSession)
    }

    override fun onBeginningOfSpeech() {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionBeginningOfSpeech(currentSession)
    }

    override fun onEndOfSpeech() {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionEndOfSpeech(currentSession)
    }

    override fun onPartialResults(partialHypotheses: List<String>) {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionPartialResults(currentSession, partialHypotheses)
    }

    override fun onError(errorCode: Int, errorMessage: String) {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionError(currentSession, errorCode, errorMessage)
    }

    override fun onResults(hypotheses: List<String>) {
        val currentSession = synchronized(lock) { activeSessionId }
        handleSessionResults(currentSession, hypotheses)
    }

    private fun handleSessionReadyForSpeech(sessionId: Long) {
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) return
            val current = _state.value
            if (current is VoiceInputState.Listening && current.message.contains("Starting", ignoreCase = true)) {
                _state.value = VoiceInputState.Listening("Listening for command...")
            } else if (current is VoiceInputState.Dictating && current.promptMessage.contains("Starting", ignoreCase = true)) {
                _state.value = VoiceInputState.Dictating(
                    current.fieldType,
                    "Listening for ${current.fieldType.displayName}..."
                )
            }
            updateDiagnosticsLocked()
            Log.d(TAG, "RecognitionCallback: onReadyForSpeech (session=$sessionId)")
        }
    }

    private fun handleSessionBeginningOfSpeech(sessionId: Long) {
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) return
            Log.d(TAG, "RecognitionCallback: onBeginningOfSpeech (session=$sessionId)")
            startWatchdog(6000L, sessionId)
        }
    }

    private fun handleSessionEndOfSpeech(sessionId: Long) {
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) return
            Log.d(TAG, "RecognitionCallback: onEndOfSpeech (session=$sessionId)")
            cancelWatchdogLocked()
            _state.value = VoiceInputState.Processing()
            updateDiagnosticsLocked()
        }
    }

    private fun handleSessionPartialResults(sessionId: Long, partialHypotheses: List<String>) {
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) return
            // Partial transcripts are NEVER matched or executed to avoid accidental partial triggers
            if (partialHypotheses.isNotEmpty()) {
                _diagnostics.value = _diagnostics.value.copy(recognitionState = "PartialSpeech")
            }
        }
    }

    private fun handleSessionError(sessionId: Long, errorCode: Int, errorMessage: String) {
        var userFeedbackToSpeak: String? = null
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) {
                Log.d(TAG, "Ignoring obsolete recognition error from session=$sessionId (active=$activeSessionId)")
                return
            }
            activeSessionResultConsumed = true
            cancelWatchdogLocked()
            startupCueJob?.cancel()
            startupCueJob = null
            activeDictationField = null

            if (errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                engine.cancel()
            }
            releaseTtsListeningCoordinationLocked()

            val userFeedback = mapErrorFeedback(errorCode, errorMessage)
            lastRecognitionError = errorMessage
            lastCommandOutcome = "Error ($errorCode)"
            lastSessionTerminationReason = "Error: $errorMessage"
            _state.value = VoiceInputState.Error(errorMessage)
            updateDiagnosticsLocked()
            userFeedbackToSpeak = userFeedback
        }

        userFeedbackToSpeak?.let {
            speakFeedback(it, SpeechPriority.USER_REQUESTED)
        }
        resetToIdleAfterDelay(2500L, sessionId)
    }

    private fun handleSessionResults(sessionId: Long, hypotheses: List<String>) {
        synchronized(lock) {
            if (sessionId == 0L || sessionId != activeSessionId || activeSessionResultConsumed) {
                Log.d(TAG, "Ignoring obsolete or duplicate recognition result for session=$sessionId (active=$activeSessionId)")
                return
            }
            cancelWatchdogLocked()
            startupCueJob?.cancel()
            startupCueJob = null

            val cleanHypotheses = hypotheses.map { it.trim() }.filter { it.isNotBlank() }
            if (cleanHypotheses.isEmpty()) {
                handleSessionError(sessionId, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, "No speech detected")
                return
            }

            activeSessionResultConsumed = true
            releaseTtsListeningCoordinationLocked()

            val sessionContext = activeSessionScreenContext
            if (_currentScreenContext.value != sessionContext) {
                Log.w(TAG, "Discarding recognition result: screen changed from $sessionContext to ${_currentScreenContext.value}")
                activeDictationField = null
                lastSessionTerminationReason = "Screen context changed before dispatch"
                _state.value = VoiceInputState.Idle
                updateDiagnosticsLocked()
                return
            }

            val targetDictationField = activeDictationField
            if (targetDictationField != null) {
                handleDictationUtteranceLocked(sessionId, cleanHypotheses.first(), targetDictationField)
            } else {
                handleCommandUtterancesLocked(sessionId, cleanHypotheses, sessionContext)
            }
        }
    }

    override fun processSpokenText(spokenText: String) {
        val targetSessionId = synchronized(lock) {
            if (isListening() && !activeSessionResultConsumed) {
                activeSessionId
            } else {
                val syntheticId = sessionSequence.incrementAndGet()
                activeSessionId = syntheticId
                activeSessionScreenContext = _currentScreenContext.value
                activeSessionResultConsumed = false
                syntheticId
            }
        }
        handleSessionResults(targetSessionId, listOf(spokenText))
    }

    private fun handleCommandUtterancesLocked(
        sessionId: Long,
        hypotheses: List<String>,
        sessionContext: VoiceScreenContext
    ) {
        val primary = hypotheses.first()
        _state.value = VoiceInputState.Processing(primary)
        updateDiagnosticsLocked()

        executionJob?.cancel()
        executionJob = scope.launch {
            val matchResult = registry.match(hypotheses, sessionContext)

            synchronized(lock) {
                if (activeSessionId != sessionId || _currentScreenContext.value != sessionContext) {
                    lastSessionTerminationReason = "Context changed during matching"
                    updateDiagnosticsLocked()
                    return@launch
                }
            }

            when (matchResult) {
                is MatchResult.Matched -> {
                    val action = matchResult.action
                    Log.d(TAG, "Matched action=${action.id} on screen=${sessionContext.name}")

                    try {
                        val result = action.onExecute()
                        handleActionResult(sessionId, action.id, result)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Error executing voice action ${action.id}", t)
                        val err = "Error executing ${action.canonicalCommand}"
                        synchronized(lock) {
                            if (activeSessionId != sessionId) return@launch
                            lastCommandType = action.id
                            lastCommandOutcome = "ExecutionError"
                            lastSessionTerminationReason = "Execution error"
                            _state.value = VoiceInputState.SpeakingResult(err)
                            updateDiagnosticsLocked()
                        }
                        speakFeedback(err, SpeechPriority.USER_REQUESTED)
                        resetToIdleAfterDelay(2000L, sessionId)
                    }
                }
                is MatchResult.NoMatch -> {
                    Log.d(TAG, "No command match on screen=${sessionContext.displayName}")
                    synchronized(lock) {
                        if (activeSessionId != sessionId) return@launch
                        lastCommandType = "NO_MATCH"
                        lastCommandOutcome = "NoMatch"
                        lastSessionTerminationReason = "No matching command"
                        _state.value = VoiceInputState.SpeakingResult(matchResult.feedbackMessage)
                        updateDiagnosticsLocked()
                    }
                    speakFeedback(matchResult.feedbackMessage, SpeechPriority.USER_REQUESTED)
                    resetToIdleAfterDelay(3500L, sessionId)
                }
                is MatchResult.EmptyInput -> {
                    handleSessionError(sessionId, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, "No speech detected")
                }
            }
        }
    }

    private fun handleDictationUtteranceLocked(
        sessionId: Long,
        dictatedText: String,
        fieldType: DictationFieldType
    ) {
        _state.value = VoiceInputState.Processing(dictatedText)
        activeDictationField = null
        updateDiagnosticsLocked()

        executionJob?.cancel()
        executionJob = scope.launch {
            val consumer = synchronized(lock) { dictationConsumer }
            val result = if (consumer != null) {
                consumer.invoke(fieldType, dictatedText)
            } else {
                VoiceActionResult.Success("${fieldType.displayName} set.")
            }
            handleActionResult(sessionId, "DICTATION:${fieldType.name}", result)
        }
    }

    private fun handleActionResult(
        sessionId: Long,
        commandType: String,
        result: VoiceActionResult
    ) {
        when (result) {
            is VoiceActionResult.Success -> {
                synchronized(lock) {
                    if (activeSessionId != sessionId) return
                    lastCommandType = commandType
                    lastCommandOutcome = "Success"
                    lastSessionTerminationReason = "Completed"
                    if (result.message != null) {
                        _state.value = VoiceInputState.SpeakingResult(result.message)
                    } else {
                        _state.value = VoiceInputState.Idle
                    }
                    updateDiagnosticsLocked()
                }
                if (result.message != null) {
                    speakFeedback(result.message, SpeechPriority.USER_REQUESTED)
                    resetToIdleAfterDelay(2000L, sessionId)
                }
            }
            is VoiceActionResult.Error -> {
                synchronized(lock) {
                    if (activeSessionId != sessionId) return
                    lastCommandType = commandType
                    lastCommandOutcome = "ActionError"
                    lastSessionTerminationReason = "Action error"
                    _state.value = VoiceInputState.SpeakingResult(result.errorMessage)
                    updateDiagnosticsLocked()
                }
                speakFeedback(result.errorMessage, SpeechPriority.USER_REQUESTED)
                resetToIdleAfterDelay(2500L, sessionId)
            }
            is VoiceActionResult.StartDictation -> {
                val dictationSessionId: Long
                val sessionScreen: VoiceScreenContext
                synchronized(lock) {
                    if (activeSessionId != sessionId) return
                    dictationSessionId = sessionSequence.incrementAndGet()
                    activeSessionId = dictationSessionId
                    activeSessionResultConsumed = false
                    activeSessionScreenContext = _currentScreenContext.value
                    sessionScreen = activeSessionScreenContext
                    activeDictationField = result.fieldType
                    lastCommandType = commandType
                    lastCommandOutcome = "StartedDictation"
                    _state.value = VoiceInputState.Dictating(result.fieldType, result.prompt)
                    updateDiagnosticsLocked()
                }
                speakFeedback(result.prompt, SpeechPriority.USER_REQUESTED)

                if (!waitForCueBeforeCapture) {
                    synchronized(lock) {
                        if (activeSessionId == dictationSessionId &&
                            activeDictationField != null &&
                            _currentScreenContext.value == sessionScreen
                        ) {
                            acquireTtsListeningCoordinationLocked()
                            updateDiagnosticsLocked()
                            engine.startListening(recognitionLocale, SessionRecognitionCallback(dictationSessionId))
                            startWatchdog(8000L, dictationSessionId)
                        }
                    }
                } else {
                    // Wait for TTS prompt completion (or bounded fallback) before re-acquiring suspension and opening mic
                    startupCueJob?.cancel()
                    startupCueJob = scope.launch {
                        playPromptAndWaitCompletion(
                            prompt = null, // Already spoken above
                            maxWaitMs = 2200L,
                            fallbackDelayMs = 2200L
                        )
                        synchronized(lock) {
                            if (activeSessionId == dictationSessionId &&
                                activeDictationField != null &&
                                _currentScreenContext.value == sessionScreen
                            ) {
                                acquireTtsListeningCoordinationLocked()
                                updateDiagnosticsLocked()
                                engine.startListening(recognitionLocale, SessionRecognitionCallback(dictationSessionId))
                                startWatchdog(8000L, dictationSessionId)
                            }
                        }
                    }
                }
            }
            is VoiceActionResult.HandledSilently -> {
                synchronized(lock) {
                    if (activeSessionId != sessionId) return
                    lastCommandType = commandType
                    lastCommandOutcome = "HandledSilently"
                    lastSessionTerminationReason = "Completed silently"
                    _state.value = VoiceInputState.Idle
                    updateDiagnosticsLocked()
                }
            }
        }
    }

    private suspend fun playPromptAndWaitCompletion(
        prompt: String?,
        maxWaitMs: Long,
        fallbackDelayMs: Long
    ) {
        val controller = speechController
        if (controller == null) {
            delay(fallbackDelayMs)
            return
        }
        if (prompt == null) {
            delay(fallbackDelayMs)
            return
        }

        val utteranceId = SpeechIdGenerator.nextUtteranceId("voice_cue")
        val done = CompletableDeferred<Unit>()
        val listener = object : SpeechUtteranceListener {
            override fun onUtteranceCompleted(utteranceIdParam: String) {
                if (utteranceIdParam == utteranceId) done.complete(Unit)
            }
            override fun onUtteranceCancelled(utteranceIdParam: String) {
                if (utteranceIdParam == utteranceId) done.complete(Unit)
            }
            override fun onUtteranceInterrupted(utteranceIdParam: String) {
                if (utteranceIdParam == utteranceId) done.complete(Unit)
            }
            override fun onUtteranceError(utteranceIdParam: String, errorCode: Int?) {
                if (utteranceIdParam == utteranceId) done.complete(Unit)
            }
        }
        controller.addUtteranceListener(listener)
        try {
            val submission = controller.submit(
                SpeechEvent(
                    id = utteranceId,
                    message = prompt,
                    source = SpeechSource.VOICE,
                    priority = SpeechPriority.USER_REQUESTED,
                    deduplicationKey = "voice_listening_cue",
                    isIntentionalRepeat = true
                )
            )
            if (submission.accepted) {
                withTimeoutOrNull(maxWaitMs) { done.await() }
                // Tiny acoustic tail margin so recognizer doesn't capture earpiece decay
                delay(120L)
            }
        } finally {
            controller.removeUtteranceListener(listener)
        }
    }

    private fun mapErrorFeedback(errorCode: Int, errorMessage: String): String {
        return when {
            errorMessage.contains("No speech", ignoreCase = true) ||
                errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "No speech detected. Tap Speak a command to try again."
            errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                errorMessage.contains("No match", ignoreCase = true) ->
                "I did not hear a matching command. Tap Speak a command to try again."
            errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                errorMessage.contains("permission", ignoreCase = true) ->
                "Microphone permission is required."
            errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                errorMessage.contains("busy", ignoreCase = true) ->
                "Speech recognizer was busy. Please try again."
            errorCode == SpeechRecognizer.ERROR_AUDIO ||
                errorMessage.contains("Audio", ignoreCase = true) ->
                "Audio capture error. Please check the microphone."
            errorCode == SpeechRecognizer.ERROR_NETWORK ||
                errorCode == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                errorMessage.contains("Network", ignoreCase = true) ->
                "Network error during speech recognition."
            errorCode == SpeechRecognizer.ERROR_SERVER ||
                errorCode == SpeechRecognizer.ERROR_CLIENT ->
                "Speech recognition service is unavailable right now."
            else ->
                "Speech recognition error. Please try again."
        }
    }

    private fun terminateActiveSessionLocked(reason: String, cancelEngine: Boolean) {
        startupCueJob?.cancel()
        startupCueJob = null
        cancelWatchdogLocked()
        executionJob?.cancel()
        executionJob = null
        idleResetJob?.cancel()
        idleResetJob = null
        sessionSequence.incrementAndGet().also { activeSessionId = it }
        activeSessionResultConsumed = true
        if (cancelEngine) {
            engine.cancel()
        }
        activeDictationField = null
        releaseTtsListeningCoordinationLocked()
        lastSessionTerminationReason = reason
        _state.value = VoiceInputState.Idle
        updateDiagnosticsLocked()
    }

    private fun acquireTtsListeningCoordinationLocked() {
        if (!listeningLockHeld) {
            listeningLockHeld = true
            speechController?.notifyListeningActive(true)
            speechController?.suspendNonCriticalSpeech("voice_listening")
        }
    }

    private fun releaseTtsListeningCoordinationLocked() {
        if (listeningLockHeld) {
            listeningLockHeld = false
            speechController?.resumeNonCriticalSpeech()
            speechController?.notifyListeningActive(false)
        }
    }

    private fun speakFeedback(text: String, priority: SpeechPriority = SpeechPriority.USER_REQUESTED) {
        speechController?.speak(text, priority)
    }

    private fun startWatchdog(timeoutMs: Long, sessionId: Long) {
        cancelWatchdogLocked()
        watchdogJob = scope.launch {
            delay(timeoutMs)
            var shouldSpeakTimeout = false
            synchronized(lock) {
                if (activeSessionId == sessionId && !activeSessionResultConsumed && isListening()) {
                    Log.w(TAG, "Watchdog timeout reached for session=$sessionId; aborting listening session.")
                    activeSessionResultConsumed = true
                    engine.cancel()
                    activeDictationField = null
                    releaseTtsListeningCoordinationLocked()
                    lastRecognitionError = "Listening timed out"
                    lastSessionTerminationReason = "Watchdog timeout"
                    _state.value = VoiceInputState.Error("Listening timed out")
                    updateDiagnosticsLocked()
                    shouldSpeakTimeout = true
                }
            }
            if (shouldSpeakTimeout) {
                speakFeedback("No speech detected. Tap Speak a command to try again.", SpeechPriority.USER_REQUESTED)
                resetToIdleAfterDelay(2000L, sessionId)
            }
        }
    }

    private fun cancelWatchdogLocked() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun resetToIdleAfterDelay(delayMs: Long, expectedSessionId: Long) {
        idleResetJob?.cancel()
        idleResetJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (activeSessionId == expectedSessionId) {
                    _state.value = VoiceInputState.Idle
                    updateDiagnosticsLocked()
                }
            }
        }
    }

    private fun updateDiagnosticsLocked() {
        val stateName = when (val s = _state.value) {
            is VoiceInputState.Idle -> "Idle"
            is VoiceInputState.RequestingPermission -> "RequestingPermission"
            is VoiceInputState.Listening -> if (s.message.contains("Starting", ignoreCase = true)) "StartingRecognition" else "Listening"
            is VoiceInputState.Dictating -> "Dictating:${s.fieldType.name}"
            is VoiceInputState.Processing -> "Processing"
            is VoiceInputState.SpeakingResult -> "SpeakingResult"
            is VoiceInputState.Error -> "Error"
        }
        _diagnostics.value = VoiceCoordinationDiagnostics(
            recognitionState = stateName,
            activeSessionId = activeSessionId,
            microphonePermissionGranted = checkMicrophonePermission(),
            speechSuspendedForListening = listeningLockHeld,
            listeningActive = isListening(),
            lastRecognitionError = lastRecognitionError,
            lastCommandType = lastCommandType,
            lastCommandOutcome = lastCommandOutcome,
            lastSessionTerminationReason = lastSessionTerminationReason,
            offlineRecognitionAvailable = engine.isOfflineRecognitionAvailable
        )
    }

    companion object {
        private const val TAG = "DefaultVoiceController"
    }
}

/**
 * Mock speech recognition engine used when no Android context is provided (e.g. unit tests).
 */
class MockSpeechRecognitionEngine : SpeechRecognitionEngine {
    override val isRecognitionAvailable: Boolean = true
    override val isOfflineRecognitionAvailable: Boolean = true
    private var callback: RecognitionCallback? = null

    override fun startListening(locale: Locale, callback: RecognitionCallback) {
        this.callback = callback
        callback.onReadyForSpeech()
    }

    override fun stopListening() {
        callback?.onEndOfSpeech()
    }

    override fun cancel() {
        callback = null
    }

    override fun destroy() {
        callback = null
    }

    fun simulatePartialResults(partialHypotheses: List<String>) {
        callback?.onPartialResults(partialHypotheses)
    }

    fun simulateResults(hypotheses: List<String>) {
        val cb = callback
        callback = null
        cb?.onResults(hypotheses)
    }

    fun simulateError(errorCode: Int, message: String) {
        val cb = callback
        callback = null
        cb?.onError(errorCode, message)
    }
}
