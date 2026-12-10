package com.bibin.visioneye.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.bibin.visioneye.BuildConfig
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.core.mode.ModeManager
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.emergency.EmergencyController
import com.bibin.visioneye.navigation.NavigationController
import com.bibin.visioneye.ui.screens.CameraAssistanceScreen
import com.bibin.visioneye.ui.screens.CameraTestScreen
import com.bibin.visioneye.ui.screens.EnrollPersonScreen
import com.bibin.visioneye.ui.screens.MainScreen
import com.bibin.visioneye.ui.screens.ManagePeopleScreen
import com.bibin.visioneye.ui.screens.NavigationGpsScreen
import com.bibin.visioneye.ui.screens.SosScreen
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.voice.VoiceController

/**
 * Root Composable for VisionEye.
 *
 * Coordinates navigation between the home dashboard ([MainScreen]),
 * live camera assistance ([CameraAssistanceScreen]), consolidated Saved People ([ManagePeopleScreen]),
 * guided face enrollment ([EnrollPersonScreen]), GPS wayfinding ([NavigationGpsScreen]), and SOS ([SosScreen]).
 */
@Composable
fun VisionEyeApp(
    modeManager: ModeManager,
    cameraController: CameraController,
    navigationController: NavigationController,
    emergencyController: EmergencyController,
    voiceController: VoiceController? = null
) {
    val currentMode by modeManager.currentMode.collectAsState()
    val globalCameraState by cameraController.globalCameraState.collectAsState()
    var isCameraActive by rememberSaveable { mutableStateOf(false) }
    var isEnrollingPerson by rememberSaveable { mutableStateOf(false) }
    var isManagingPeople by rememberSaveable { mutableStateOf(false) }
    var isCameraTestOpen by rememberSaveable { mutableStateOf(false) }
    var returnToSavedPeopleAfterEnroll by rememberSaveable { mutableStateOf(false) }
    var returnToPeopleCameraAfterManage by rememberSaveable { mutableStateOf(false) }

    val isHomeVisible = !isCameraTestOpen &&
        !isEnrollingPerson &&
        !isManagingPeople &&
        !(isCameraActive && currentMode.requiresCamera) &&
        currentMode != VisionMode.NAVIGATION &&
        currentMode != VisionMode.SOS

    DisposableEffect(isHomeVisible, cameraController) {
        if (isHomeVisible) {
            cameraController.startHomeUsbMonitoring()
        }
        onDispose {
            if (isHomeVisible) {
                cameraController.stopHomeUsbMonitoring()
            }
        }
    }

    fun navigateHome() {
        cameraController.stopPersonEnrollment()
        cameraController.stopDiagnosticPreview()
        cameraController.stopCameraSession()
        navigationController.deactivate()
        emergencyController.deactivate()
        isEnrollingPerson = false
        isManagingPeople = false
        isCameraActive = false
        isCameraTestOpen = false
        returnToSavedPeopleAfterEnroll = false
        returnToPeopleCameraAfterManage = false
        modeManager.setMode(VisionMode.NAVIGATE)
    }

    VisionEyeTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = VisionEyeTheme.colors.background
        ) {
            when {
                BuildConfig.DEBUG && isCameraTestOpen -> {
                    CameraTestScreen(
                        cameraController = cameraController,
                        onBack = {
                            cameraController.stopDiagnosticPreview()
                            isCameraTestOpen = false
                        }
                    )
                }
                isEnrollingPerson -> {
                    EnrollPersonScreen(
                        cameraController = cameraController,
                        onEnrollmentComplete = {
                            isEnrollingPerson = false
                            if (returnToSavedPeopleAfterEnroll) {
                                isManagingPeople = true
                                returnToSavedPeopleAfterEnroll = false
                            } else {
                                isManagingPeople = true
                            }
                        },
                        onCancel = {
                            isEnrollingPerson = false
                            if (returnToSavedPeopleAfterEnroll) {
                                isManagingPeople = true
                                returnToSavedPeopleAfterEnroll = false
                            }
                        },
                        onHome = ::navigateHome,
                        voiceController = voiceController
                    )
                }
                isManagingPeople -> {
                    ManagePeopleScreen(
                        repository = cameraController.peopleRepository,
                        onBack = {
                            isManagingPeople = false
                            if (returnToPeopleCameraAfterManage) {
                                returnToPeopleCameraAfterManage = false
                                modeManager.setMode(VisionMode.PEOPLE)
                                isCameraActive = true
                            }
                        },
                        onAddNewPerson = {
                            if (!isEnrollingPerson) {
                                isManagingPeople = false
                                returnToSavedPeopleAfterEnroll = true
                                isEnrollingPerson = true
                            }
                        },
                        onHome = ::navigateHome,
                        voiceController = voiceController
                    )
                }
                isCameraActive && currentMode.requiresCamera -> {
                    CameraAssistanceScreen(
                        currentMode = currentMode,
                        cameraController = cameraController,
                        onStopCamera = {
                            cameraController.stopCameraSession()
                            isCameraActive = false
                        },
                        onOpenSavedPeople = {
                            cameraController.stopCamera()
                            isCameraActive = false
                            returnToPeopleCameraAfterManage = true
                            isManagingPeople = true
                        },
                        voiceController = voiceController
                    )
                }
                currentMode == VisionMode.NAVIGATION -> {
                    NavigationGpsScreen(
                        navigationController = navigationController,
                        onStopNavigation = {
                            modeManager.setMode(VisionMode.NAVIGATE)
                        },
                        voiceController = voiceController
                    )
                }
                currentMode == VisionMode.SOS -> {
                    SosScreen(
                        emergencyController = emergencyController,
                        onExitSos = {
                            modeManager.setMode(VisionMode.NAVIGATE)
                        },
                        voiceController = voiceController
                    )
                }
                else -> {
                    MainScreen(
                        currentMode = currentMode,
                        onModeSelected = { selectedMode ->
                            modeManager.setMode(selectedMode)
                        },
                        onStartCamera = {
                            if (!isCameraActive) {
                                modeManager.setMode(VisionMode.NAVIGATE)
                                isCameraActive = true
                            }
                        },
                        onStartReadMode = {
                            if (!isCameraActive) {
                                modeManager.setMode(VisionMode.READ)
                                isCameraActive = true
                            }
                        },
                        onStartCurrencyMode = {
                            if (!isCameraActive) {
                                modeManager.setMode(VisionMode.CURRENCY)
                                isCameraActive = true
                            }
                        },
                        onStartPeopleMode = {
                            if (!isCameraActive) {
                                modeManager.setMode(VisionMode.PEOPLE)
                                isCameraActive = true
                            }
                        },
                        onSavePerson = {
                            if (!isEnrollingPerson) {
                                returnToSavedPeopleAfterEnroll = true
                                isEnrollingPerson = true
                            }
                        },
                        onManagePeople = {
                            if (!isManagingPeople) {
                                returnToPeopleCameraAfterManage = false
                                isManagingPeople = true
                            }
                        },
                        globalCameraState = globalCameraState,
                        onToggleGlobalCamera = {
                            cameraController.toggleGlobalCameraSource()
                        },
                        onOpenCameraTest = if (BuildConfig.DEBUG) {
                            {
                                if (!isCameraTestOpen) {
                                    isCameraTestOpen = true
                                }
                            }
                        } else {
                            null
                        },
                        voiceController = voiceController
                    )
                }
            }
        }
    }
}
