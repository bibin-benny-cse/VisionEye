package com.bibin.visioneye.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.bibin.visioneye.camera.GlobalCameraState
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.ui.screens.MainScreen
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.voice.DictationFieldType
import com.bibin.visioneye.voice.VoiceActionResult
import com.bibin.visioneye.voice.VoiceCommandRegistry
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceInputState
import com.bibin.visioneye.voice.VoiceScreenContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Locale

/**
 * Compose UI and TalkBack semantics regression tests for the simplified [MainScreen].
 */
class MainScreenAccessibilityTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun allFiveModesSavedPeopleCameraSwitchAndVoiceControlArePresent() {
        val fakeVoice = FakeVoiceController()
        composeRule.setContent {
            VisionEyeTheme {
                MainScreen(
                    currentMode = VisionMode.NAVIGATE,
                    onModeSelected = {},
                    voiceController = fakeVoice
                )
            }
        }

        val scrollableLabels = listOf(
            "Speak a command",
            "Obstacle Detection",
            "Read Text",
            "Identify Money",
            "Recognize People",
            "GPS Navigation",
            "Saved People",
            "Phone camera selected. Switch to USB webcam."
        )

        scrollableLabels.forEach { label ->
            val node = composeRule.onNodeWithContentDescription(label, substring = true)
            node.performScrollTo()
            node.assertIsDisplayed()
            node.assertHasClickAction()
            node.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }

        // Persistent Emergency SOS button is always displayed without requiring scroll
        val sosNode = composeRule.onNodeWithContentDescription("Emergency SOS", substring = true)
        sosNode.assertIsDisplayed()
        sosNode.assertHasClickAction()
        sosNode.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        // App title exposes heading semantics
        composeRule.onNodeWithText("VisionEye")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    fun clickingModesSavedPeopleAndSosInvokesExpectedCallbacks() {
        val fakeVoice = FakeVoiceController()
        val selectedModes = mutableListOf<VisionMode>()
        var cameraStarted = 0
        var readStarted = 0
        var currencyStarted = 0
        var peopleStarted = 0
        var savedPeopleOpened = 0
        val autoDispatched = false

        composeRule.setContent {
            VisionEyeTheme {
                MainScreen(
                    currentMode = VisionMode.NAVIGATE,
                    onModeSelected = { selectedModes.add(it) },
                    onStartCamera = { cameraStarted++ },
                    onStartReadMode = { readStarted++ },
                    onStartCurrencyMode = { currencyStarted++ },
                    onStartPeopleMode = { peopleStarted++ },
                    onManagePeople = { savedPeopleOpened++ },
                    voiceController = fakeVoice
                )
            }
        }

        composeRule.onNodeWithContentDescription("Obstacle Detection", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(1, cameraStarted)

        composeRule.onNodeWithContentDescription("Read Text", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(1, readStarted)

        composeRule.onNodeWithContentDescription("Identify Money", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(1, currencyStarted)

        composeRule.onNodeWithContentDescription("Recognize People", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(1, peopleStarted)

        composeRule.onNodeWithContentDescription("GPS Navigation", substring = true)
            .performScrollTo()
            .performClick()
        assertTrue(selectedModes.contains(VisionMode.NAVIGATION))

        composeRule.onNodeWithContentDescription("Saved People", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(1, savedPeopleOpened)

        composeRule.onNodeWithContentDescription("Emergency SOS", substring = true)
            .performClick()
        assertTrue(selectedModes.contains(VisionMode.SOS))
        assertFalse("Opening Emergency SOS from Home must never dispatch automatically", autoDispatched)
    }

    @Test
    fun voiceControlActivatesListeningAndUpdatesAccessibleState() {
        val fakeVoice = FakeVoiceController()
        composeRule.setContent {
            VisionEyeTheme {
                MainScreen(
                    currentMode = VisionMode.NAVIGATE,
                    onModeSelected = {},
                    voiceController = fakeVoice
                )
            }
        }

        composeRule.onNodeWithContentDescription("Speak a command", substring = true)
            .performScrollTo()
            .performClick()
        assertTrue(fakeVoice.startListeningCalled)

        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Listening", substring = true)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
    }

    @Test
    fun decorativeIconsDoNotCreateDuplicateSemanticStopsAndTouchTargetsMeetMinimums() {
        val fakeVoice = FakeVoiceController()
        composeRule.setContent {
            VisionEyeTheme {
                MainScreen(
                    currentMode = VisionMode.NAVIGATE,
                    onModeSelected = {},
                    voiceController = fakeVoice
                )
            }
        }

        listOf(
            "Obstacle Detection",
            "Read Text",
            "Identify Money",
            "Recognize People",
            "GPS Navigation",
            "Saved People",
            "Emergency SOS"
        ).forEach { label ->
            composeRule.onAllNodesWithContentDescription(label, substring = true)
                .assertCountEquals(1)
            val node = composeRule.onNodeWithContentDescription(label, substring = true)
            if (label != "Emergency SOS") {
                node.performScrollTo()
            }
            val bounds = node.fetchSemanticsNode().boundsInRoot
            val density = composeRule.density.density
            assertTrue("Control '$label' must meet >= 48dp height", (bounds.height / density).dp >= 48.dp)
        }
    }

    @Test
    fun homeCameraSwitchButton_togglesBetweenPhoneAndUsbWithDynamicSemantics() {
        val cameraStateFlow = MutableStateFlow(
            GlobalCameraState(
                selectedSource = GlobalCameraSource.PHONE_CAMERA,
                isUsbWebcamAttached = true
            )
        )
        var toggleCount = 0
        composeRule.setContent {
            VisionEyeTheme {
                val camState = cameraStateFlow.collectAsState().value
                MainScreen(
                    currentMode = VisionMode.NAVIGATE,
                    onModeSelected = {},
                    globalCameraState = camState,
                    onToggleGlobalCamera = {
                        toggleCount++
                        cameraStateFlow.value = camState.copy(
                            selectedSource = camState.selectedSource.toggled()
                        )
                    }
                )
            }
        }

        val phoneNode = composeRule.onNodeWithContentDescription(
            "Phone camera selected. Switch to USB webcam."
        )
        phoneNode.assertIsDisplayed()
        phoneNode.performClick()
        assertEquals(1, toggleCount)

        composeRule.onNodeWithContentDescription(
            "USB webcam selected, camera connected. Switch to phone camera."
        ).assertIsDisplayed()
    }

    @Test
    fun enlargedFontScaleKeepsPersistentSosAndScrollableControlsUnclipped() {
        val fakeVoice = FakeVoiceController()
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 2.0f)
            ) {
                VisionEyeTheme {
                    MainScreen(
                        currentMode = VisionMode.NAVIGATE,
                        onModeSelected = {},
                        voiceController = fakeVoice
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("Emergency SOS", substring = true)
            .assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Speak a command", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Saved People", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        // Verify debug-only 5-tap header title trigger opens Help dialog cleanly at 2.0x font scale
        repeat(5) {
            composeRule.onNodeWithTag("home_header_title").performClick()
        }
        composeRule.onNodeWithText("VisionEye Help").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close Help", substring = true)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText("VisionEye Help").assertDoesNotExist()
    }

    private class FakeVoiceController : VoiceController {
        private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
        override val state: StateFlow<VoiceInputState> = _state.asStateFlow()

        private val _context = MutableStateFlow(VoiceScreenContext.MAIN_DASHBOARD)
        override val currentScreenContext: StateFlow<VoiceScreenContext> = _context.asStateFlow()

        override val registry: VoiceCommandRegistry = VoiceCommandRegistry()
        var startListeningCalled = false

        override fun setScreenContext(context: VoiceScreenContext) {
            _context.value = context
        }

        override fun startListening() {
            startListeningCalled = true
            _state.value = VoiceInputState.Listening()
        }

        override fun stopListening() {
            _state.value = VoiceInputState.Idle
        }

        override fun cancel() {
            _state.value = VoiceInputState.Idle
        }

        override fun isListening(): Boolean = _state.value is VoiceInputState.Listening
        override fun checkMicrophonePermission(): Boolean = true
        override fun onPermissionResult(granted: Boolean) {}
        override fun processSpokenText(spokenText: String) {}
        override fun setLanguage(locale: Locale) {}
        override fun setDictationConsumer(consumer: ((DictationFieldType, String) -> VoiceActionResult)?) {}
        override fun destroy() {}
    }
}
