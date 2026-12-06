package com.bibin.visioneye.ui

import androidx.activity.ComponentActivity
import androidx.camera.core.Preview
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.LifecycleOwner
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.core.mode.DefaultModeManager
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.emergency.EmergencyContact
import com.bibin.visioneye.emergency.EmergencyContactRepository
import com.bibin.visioneye.emergency.EmergencyController
import com.bibin.visioneye.emergency.EmergencyState
import com.bibin.visioneye.navigation.NavigationController
import com.bibin.visioneye.navigation.NavigationGpsDiagnostics
import com.bibin.visioneye.navigation.NavigationState
import com.bibin.visioneye.people.EnrollmentState
import com.bibin.visioneye.people.PeopleRepository
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.people.SavedPerson
import com.bibin.visioneye.read.ReadState
import com.bibin.visioneye.speech.SpeechController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * End-to-end Compose UI navigation verification covering Task 9 workflows:
 * - Home -> Saved People -> Add a person -> Cancel -> Saved People
 * - Home -> Saved People -> Add a person -> Completion -> Saved People with updated list
 * - Saved People -> Select person -> Delete confirmation -> Updated list
 * - Home -> Recognize People -> Saved People -> Back -> Recognize People
 * - Home -> Emergency SOS -> Back without auto-dispatch
 * - Home -> GPS Navigation -> Back/Home
 */
class NavigationWorkflowsUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun savedPeopleConsolidationAndEnrollmentWorkflowsWorkPredictably() {
        val repo = InMemoryPeopleRepo(
            mutableListOf(
                SavedPerson(id = "p1", name = "Meera", embeddings = listOf(floatArrayOf(0.1f, 0.2f)))
            )
        )
        val camera = FakeUiCameraController(repo)
        val modeManager = DefaultModeManager()
        val nav = FakeUiNavController()
        val sos = FakeUiSosController()

        composeRule.setContent {
            VisionEyeApp(
                modeManager = modeManager,
                cameraController = camera,
                navigationController = nav,
                emergencyController = sos
            )
        }

        // 1. Home -> Saved People -> displays Meera
        composeRule.onNodeWithContentDescription("Saved People", substring = true)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText("Saved People").assertIsDisplayed()
        composeRule.onNodeWithText("Meera").assertIsDisplayed()

        // 2. Saved People -> Select person -> Delete confirmation (Cancel preserves Meera, Delete removes Meera)
        composeRule.onNodeWithContentDescription("Meera", substring = true).performClick()
        composeRule.onNodeWithContentDescription("Delete Meera").performClick()
        composeRule.onNodeWithText("Delete Meera?").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Cancel deletion").performClick()
        composeRule.onNodeWithText("Meera").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Delete Meera").performClick()
        composeRule.onNodeWithContentDescription("Delete Meera").performClick()
        composeRule.onNodeWithText("No saved people yet").assertIsDisplayed()

        // 3. Saved People -> Add a person -> Name/Consent validation -> Cancel returns to Saved People
        composeRule.onNodeWithContentDescription("Add a person", substring = true).performClick()
        composeRule.onNodeWithText("Who are you adding?").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Start capture disabled", substring = true)
            .performScrollTo()
            .assertIsNotEnabled()

        composeRule.onNodeWithContentDescription("Cancel and return to Saved People").performClick()
        composeRule.onNodeWithText("Saved People").assertIsDisplayed()

        // 4. Add a person -> Enter name & consent -> Start capture -> Complete -> Saved People updated list
        composeRule.onNodeWithContentDescription("Add a person", substring = true).performClick()
        composeRule.onNodeWithContentDescription("Person name").performTextInput("Kiran")
        composeRule.onNodeWithContentDescription("I have this person's consent", substring = true)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithContentDescription("Start capture for Kiran", substring = true)
            .performScrollTo()
            .performClick()

        // Simulate EnrollmentCoordinator completing and saving profile
        repo.savePerson(SavedPerson(id = "p2", name = "Kiran", embeddings = listOf(floatArrayOf(0.5f))))
        camera.completeEnrollment(name = "Kiran", samples = 5)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Kiran has been added").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Done. Return to Saved People.").performClick()
        composeRule.onNodeWithText("Saved People").assertIsDisplayed()
        composeRule.onNodeWithText("Kiran").assertIsDisplayed()
    }

    @Test
    fun recognizePeopleToSavedPeopleAndSosAndGpsBackWorkflowsPreserveState() {
        val repo = InMemoryPeopleRepo(mutableListOf())
        val camera = FakeUiCameraController(repo)
        val modeManager = DefaultModeManager()
        val nav = FakeUiNavController()
        val sos = FakeUiSosController()

        composeRule.setContent {
            VisionEyeApp(
                modeManager = modeManager,
                cameraController = camera,
                navigationController = nav,
                emergencyController = sos
            )
        }

        // Workflow 6: Home -> Recognize People -> Saved People -> Back -> Recognize People -> Home
        composeRule.onNodeWithContentDescription("Recognize People", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(VisionMode.PEOPLE, modeManager.getMode())
        composeRule.onNodeWithContentDescription("Open Saved People").performScrollTo().performClick()
        composeRule.onNodeWithText("Saved People").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(VisionMode.PEOPLE, modeManager.getMode())
        composeRule.onNodeWithContentDescription("Return to Home screen").performClick()

        // Workflow 7: Home -> Emergency SOS -> Back without triggering dispatch
        composeRule.onNodeWithContentDescription("Emergency SOS", substring = true).performClick()
        assertEquals(VisionMode.SOS, modeManager.getMode())
        assertFalse("Opening SOS must never trigger countdown/dispatch", sos.triggerCalled)
        composeRule.onNodeWithText("Emergency SOS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back to Home").performClick()
        assertEquals(VisionMode.NAVIGATE, modeManager.getMode())

        // Workflow 8: Home -> GPS Navigation -> Back
        composeRule.onNodeWithContentDescription("GPS Navigation", substring = true)
            .performScrollTo()
            .performClick()
        assertEquals(VisionMode.NAVIGATION, modeManager.getMode())
        composeRule.onNodeWithText("GPS Navigation").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back to Home").performClick()
        assertEquals(VisionMode.NAVIGATE, modeManager.getMode())
        assertTrue(nav.deactivateCount >= 1)
    }

    private class InMemoryPeopleRepo(
        private val items: MutableList<SavedPerson>
    ) : PeopleRepository {
        override fun getSavedPeople(): List<SavedPerson> = items.toList()
        override fun getPersonById(id: String): SavedPerson? = items.find { it.id == id }
        override fun savePerson(person: SavedPerson) {
            items.removeAll { it.id == person.id }
            items.add(person)
        }
        override fun deletePerson(id: String): Boolean = items.removeAll { it.id == id }
        override fun clearAll() { items.clear() }
    }

    private class FakeUiCameraController(
        override val peopleRepository: PeopleRepository
    ) : CameraController {
        override val speechController: SpeechController? = null
        override val state: StateFlow<CameraState> = MutableStateFlow(CameraState.Idle)
        override val diagnostics: StateFlow<FrameAnalysisDiagnostics> = MutableStateFlow(FrameAnalysisDiagnostics())
        override val yoloState: StateFlow<YoloDebugState> = MutableStateFlow(YoloDebugState())
        override val readState: StateFlow<ReadState> = MutableStateFlow(ReadState.Searching)
        override val peopleState: StateFlow<PeopleState> = MutableStateFlow(PeopleState())
        override val currencyState: StateFlow<CurrencyState> = MutableStateFlow(CurrencyState())
        private val _enrollmentState = MutableStateFlow(EnrollmentState())
        override val enrollmentState: StateFlow<EnrollmentState> = _enrollmentState

        override val hasPermission: Boolean = true
        override fun checkCameraPermission(): Boolean = true
        override fun bindCamera(lifecycleOwner: LifecycleOwner, surfaceProvider: Preview.SurfaceProvider?) {}
        override fun unbindCamera() {}
        override fun startCamera() {}
        override fun pauseCamera() {}
        override fun stopCamera() {}
        override fun setFrameAnalyzer(analyzer: FrameAnalyzer) {}
        override fun clearFrameAnalyzer() {}
        override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {}

        override fun startPersonEnrollment(name: String) {
            _enrollmentState.value = EnrollmentState(
                personName = name,
                samplesCaptured = 0,
                targetSamples = 5,
                guidanceMessage = "Hold camera steady",
                isComplete = false,
                isCameraScanning = true
            )
        }

        override fun stopPersonEnrollment() {
            _enrollmentState.value = _enrollmentState.value.copy(isCameraScanning = false)
        }

        fun completeEnrollment(name: String, samples: Int) {
            _enrollmentState.value = EnrollmentState(
                personName = name,
                samplesCaptured = samples,
                targetSamples = samples,
                guidanceMessage = "$name saved successfully!",
                isComplete = true,
                isCameraScanning = false
            )
        }
    }

    private class FakeUiNavController : NavigationController {
        override val state: StateFlow<NavigationState> = MutableStateFlow(NavigationState.Inactive)
        override val diagnostics: StateFlow<NavigationGpsDiagnostics> = MutableStateFlow(NavigationGpsDiagnostics())
        var deactivateCount = 0
        override fun activate() {}
        override fun deactivate() { deactivateCount++ }
        override fun onPermissionResult(granted: Boolean) {}
        override fun startGuidance(destinationAddress: String) {}
        override fun stopGuidance() {}
        override fun searchDestinationAndRoute(query: String) {}
        override fun cancelRouteSearch() {}
        override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {}
    }

    private class FakeUiSosController : EmergencyController {
        override val isTriggered: Boolean = false
        override val state: StateFlow<EmergencyState> = MutableStateFlow(EmergencyState.Idle)
        override val contactRepository: EmergencyContactRepository = object : EmergencyContactRepository {
            override fun getContact(): EmergencyContact? = null
            override fun saveContact(contact: EmergencyContact) {}
            override fun clearContact() {}
        }
        var triggerCalled = false
        override fun activate() {}
        override fun deactivate() {}
        override fun triggerSos(reason: String?) { triggerCalled = true }
        override fun cancelSos() {}
        override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {}
    }
}
