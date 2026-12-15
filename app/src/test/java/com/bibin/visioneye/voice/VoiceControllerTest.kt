package com.bibin.visioneye.voice

import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechPriority
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Fake SpeechController recording spoken utterances and priorities for unit testing.
 */
class FakeVoiceSpeechController : SpeechController {
    val spokenMessages = mutableListOf<Pair<String, SpeechPriority>>()
    var stopCount = 0
    var suspendCount = 0
    var resumeCount = 0
    val listeningActiveHistory = mutableListOf<Boolean>()
    var isSuspendedNow = false
    var isListeningNow = false

    override fun speak(utterance: String, priority: SpeechPriority) {
        spokenMessages.add(Pair(utterance, priority))
    }

    override fun stop() {
        stopCount++
    }

    override fun suspendNonCriticalSpeech(reason: String) {
        suspendCount++
        isSuspendedNow = true
    }

    override fun resumeNonCriticalSpeech() {
        resumeCount++
        isSuspendedNow = false
    }

    override fun notifyListeningActive(active: Boolean) {
        listeningActiveHistory.add(active)
        isListeningNow = active
    }
}

/**
 * Unit tests for [DefaultVoiceController] verifying single-utterance state machine,
 * command execution, dictation transitions, error recovery, and contextual help.
 */
class VoiceControllerTest {

    private lateinit var mockEngine: MockSpeechRecognitionEngine
    private lateinit var fakeSpeech: FakeVoiceSpeechController
    private lateinit var registry: VoiceCommandRegistry
    private lateinit var controller: DefaultVoiceController

    @Before
    fun setUp() {
        mockEngine = MockSpeechRecognitionEngine()
        fakeSpeech = FakeVoiceSpeechController()
        registry = VoiceCommandRegistry()

        controller = DefaultVoiceController(
            speechController = fakeSpeech,
            engine = mockEngine,
            registry = registry,
            backgroundDispatcher = Dispatchers.Unconfined
        )
    }

    @Test
    fun startListening_transitionsStateAndAnnouncesListening() = runBlocking {
        controller.startListening()

        assertTrue(controller.state.value is VoiceInputState.Listening)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("Listening") })
    }

    @Test
    fun recognizedCommand_executesAndSpeaksResult() = runBlocking {
        var executed = false
        registry.register(
            VoiceAction(
                id = "test_cmd",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "NAVIGATE",
                canonicalCommand = "Navigate",
                onExecute = {
                    executed = true
                    VoiceActionResult.Success("Navigate mode activated.")
                }
            )
        )

        controller.startListening()
        mockEngine.simulateResults(listOf("Navigate"))

        assertTrue(executed)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("Navigate mode activated") })
        assertTrue(controller.state.value is VoiceInputState.SpeakingResult)
        controller.cancel()
        assertTrue(controller.state.value is VoiceInputState.Idle)
    }

    @Test
    fun dictationFlow_transitionsToDictatingAndFeedsConsumer() = runBlocking {
        var savedDestination = ""
        registry.register(
            VoiceAction(
                id = "nav_dest",
                screenContext = VoiceScreenContext.NAVIGATION_GPS,
                visibleLabel = "Enter destination",
                canonicalCommand = "Enter destination",
                isDictation = true,
                onExecute = {
                    VoiceActionResult.StartDictation(
                        prompt = "Destination field ready. Say the place name.",
                        fieldType = DictationFieldType.NAVIGATION_DESTINATION
                    )
                }
            )
        )
        controller.setScreenContext(VoiceScreenContext.NAVIGATION_GPS)
        controller.setDictationConsumer { fieldType, text ->
            if (fieldType == DictationFieldType.NAVIGATION_DESTINATION) {
                savedDestination = text
                VoiceActionResult.Success("Destination set to $text.")
            } else {
                VoiceActionResult.Error("Unknown field")
            }
        }

        // 1. Initial command: "Enter destination"
        controller.startListening()
        mockEngine.simulateResults(listOf("Enter destination"))

        // Should transition into Dictating state
        assertTrue(controller.state.value is VoiceInputState.Dictating)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("Destination field ready") })

        // 2. User dictates place name
        mockEngine.simulateResults(listOf("Central Park"))

        assertEquals("Central Park", savedDestination)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("Destination set to Central Park") })
        assertTrue(controller.state.value is VoiceInputState.SpeakingResult)
        controller.cancel()
        assertTrue(controller.state.value is VoiceInputState.Idle)
    }

    @Test
    fun helpQuery_speaksDynamicAvailableCommands() = runBlocking {
        registry.register(
            VoiceAction(
                id = "cmd1",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "NAVIGATE",
                canonicalCommand = "Navigate",
                onExecute = { VoiceActionResult.Success("OK") }
            )
        )
        registry.register(
            VoiceAction(
                id = "cmd2",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "READ TEXT",
                canonicalCommand = "Read text",
                onExecute = { VoiceActionResult.Success("OK") }
            )
        )

        controller.startListening()
        mockEngine.simulateResults(listOf("What can I do here?"))

        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("On Main Dashboard, you can say") && it.first.contains("Navigate") && it.first.contains("Read text") })
        assertTrue(controller.state.value is VoiceInputState.SpeakingResult)
        controller.cancel()
        assertTrue(controller.state.value is VoiceInputState.Idle)
    }

    @Test
    fun recognitionError_recoversToIdleAndSpeaksConstructiveMessage() = runBlocking {
        controller.startListening()
        mockEngine.simulateError(7, "No speech input")

        assertTrue(controller.state.value is VoiceInputState.Error)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("No speech detected") })
        controller.cancel()
        assertTrue(controller.state.value is VoiceInputState.Idle)
    }

    @Test
    fun cancel_resetsListeningEngine() = runBlocking {
        controller.startListening()
        assertTrue(controller.isListening())
        controller.cancel()

        assertFalse(controller.isListening())
        assertTrue(controller.state.value is VoiceInputState.Idle)
    }

    @Test
    fun startListening_suspendsNonCriticalSpeechAndRestoresOnCompletion() = runBlocking {
        var execCount = 0
        registry.register(
            VoiceAction(
                id = "nav_cmd",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "NAVIGATE",
                canonicalCommand = "Navigate",
                onExecute = {
                    execCount++
                    VoiceActionResult.Success("Opening Navigate.")
                }
            )
        )

        controller.startListening()
        assertEquals(1, fakeSpeech.suspendCount)
        assertTrue(fakeSpeech.isSuspendedNow)
        assertTrue(fakeSpeech.isListeningNow)

        mockEngine.simulateResults(listOf("Navigate"))

        assertEquals(1, execCount)
        assertEquals(1, fakeSpeech.resumeCount)
        assertFalse(fakeSpeech.isSuspendedNow)
        assertFalse(fakeSpeech.isListeningNow)
        assertEquals(listOf(true, false), fakeSpeech.listeningActiveHistory)
        controller.cancel()
    }

    @Test
    fun recognitionError_restoresSpeechSuspensionCleanly() = runBlocking {
        controller.startListening()
        assertTrue(fakeSpeech.isSuspendedNow)

        mockEngine.simulateError(3, "Audio recording error")

        assertFalse(fakeSpeech.isSuspendedNow)
        assertFalse(fakeSpeech.isListeningNow)
        assertEquals(1, fakeSpeech.resumeCount)
        assertTrue(fakeSpeech.spokenMessages.any { it.first.contains("Audio capture error") })
        controller.cancel()
    }

    @Test
    fun partialAndDuplicateResults_executeCommandAtMostOnce() = runBlocking {
        var execCount = 0
        registry.register(
            VoiceAction(
                id = "nav_cmd",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "NAVIGATE",
                canonicalCommand = "Navigate",
                onExecute = {
                    execCount++
                    VoiceActionResult.Success("Done")
                }
            )
        )

        controller.startListening()
        mockEngine.simulatePartialResults(listOf("Navigate"))
        assertEquals("Partial results must not execute commands", 0, execCount)

        mockEngine.simulateResults(listOf("Navigate"))
        assertEquals("First final result executes command once", 1, execCount)

        // Simulate duplicate delivery on the already-completed session
        controller.onResults(listOf("Navigate"))
        assertEquals("Duplicate final result for completed session must be ignored", 1, execCount)
        controller.cancel()
    }

    @Test
    fun obsoleteCallbacksAfterCancel_areIgnoredAndSuspensionReleased() = runBlocking {
        controller.startListening()
        assertTrue(fakeSpeech.isSuspendedNow)

        controller.cancel()
        assertFalse(fakeSpeech.isSuspendedNow)
        assertTrue(controller.state.value is VoiceInputState.Idle)

        val msgsBefore = fakeSpeech.spokenMessages.size
        // Obsolete callback arriving after cancellation
        controller.onError(7, "No match")

        assertTrue(controller.state.value is VoiceInputState.Idle)
        assertEquals("Obsolete error after cancel must not speak", msgsBefore, fakeSpeech.spokenMessages.size)
    }

    @Test
    fun modeChangeDuringListening_cancelsSessionAndRestoresTts() = runBlocking {
        controller.startListening()
        assertTrue(controller.isListening())
        assertTrue(fakeSpeech.isSuspendedNow)

        controller.onModeChanged(VisionMode.SOS, VisionMode.NAVIGATE)

        assertFalse(controller.isListening())
        assertFalse(fakeSpeech.isSuspendedNow)
        assertFalse(fakeSpeech.isListeningNow)
        assertTrue(controller.state.value is VoiceInputState.Idle)
        assertEquals("Mode changed (NAVIGATE -> SOS)", controller.diagnostics.value.lastSessionTerminationReason)
    }
}
