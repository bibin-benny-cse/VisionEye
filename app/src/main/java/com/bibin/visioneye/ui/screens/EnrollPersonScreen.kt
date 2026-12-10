package com.bibin.visioneye.ui.screens

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.source.ActiveCameraConsumer
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionHomeAndVoiceBar
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionScreenHeader
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionStatusIndicator
import com.bibin.visioneye.ui.components.VisionStatusSeverity
import com.bibin.visioneye.ui.components.VoiceControlButton
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.DictationFieldType
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceActionResult
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceScreenContext

private enum class EnrollmentStep {
    NAME_AND_CONSENT,
    FACE_CAPTURE,
    COMPLETE
}

/**
 * Guided 3-step face enrollment screen reusing [EnrollmentCoordinator] and [CameraController]:
 * - Step 1: Name and consent
 * - Step 2: Live camera face capture with audio & screen guidance
 * - Step 3: Confirmed completion before returning to Saved People
 */
@Composable
fun EnrollPersonScreen(
    cameraController: CameraController,
    onEnrollmentComplete: () -> Unit,
    onCancel: () -> Unit,
    onHome: () -> Unit = onCancel,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val lifecycleOwner = LocalLifecycleOwner.current
    val enrollmentState by cameraController.enrollmentState.collectAsState()
    val globalCameraState by cameraController.globalCameraState.collectAsState()

    var personNameInput by remember { mutableStateOf("") }
    var hasConsent by remember { mutableStateOf(false) }
    var hasStartedCapture by remember { mutableStateOf(false) }
    var hasCompletedNavigation by remember { mutableStateOf(false) }

    val currentStep = when {
        hasStartedCapture && enrollmentState.isComplete -> EnrollmentStep.COMPLETE
        hasStartedCapture -> EnrollmentStep.FACE_CAPTURE
        else -> EnrollmentStep.NAME_AND_CONSENT
    }

    var hasCameraPermission by remember {
        mutableStateOf(cameraController.checkCameraPermission())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted && personNameInput.isNotBlank() && hasConsent && !hasCompletedNavigation) {
            hasStartedCapture = true
            cameraController.startPersonEnrollment(personNameInput.trim())
        }
    }

    fun cancelEnrollmentFlow() {
        cameraController.stopPersonEnrollment()
        cameraController.stopCameraSession()
        cameraController.unbindCamera()
        hasStartedCapture = false
        onCancel()
    }

    fun finishCompletedEnrollment() {
        if (hasCompletedNavigation) return
        hasCompletedNavigation = true
        cameraController.stopPersonEnrollment()
        cameraController.stopCameraSession()
        cameraController.unbindCamera()
        onEnrollmentComplete()
    }

    if (globalCameraState.selectedSource != GlobalCameraSource.PHONE_CAMERA &&
        !ActiveCameraConsumer.FACE_ENROLLMENT.supportsDirectUvc
    ) {
        UnsupportedCameraSourceScreen(
            title = "Add a person",
            onReturnHome = {
                cameraController.stopPersonEnrollment()
                cameraController.stopCameraSession()
                onHome()
            },
            voiceController = voiceController,
            modifier = modifier
        )
        return
    }

    // Stop camera capture as soon as repository save succeeds and Step 3 renders
    LaunchedEffect(enrollmentState.isComplete) {
        if (hasStartedCapture && enrollmentState.isComplete) {
            cameraController.stopPersonEnrollment()
            cameraController.stopCameraSession()
            cameraController.unbindCamera()
        }
    }

    DisposableEffect(currentStep, personNameInput, hasConsent, enrollmentState, voiceController) {
        if (voiceController != null) {
            voiceController.setScreenContext(VoiceScreenContext.ENROLL_PERSON)
            voiceController.setDictationConsumer { fieldType, text ->
                if (fieldType == DictationFieldType.PERSON_NAME) {
                    val clean = text.trim()
                    personNameInput = clean
                    VoiceActionResult.Success("Person name set to $clean.")
                } else {
                    VoiceActionResult.Error("Unsupported field")
                }
            }
            val actions = ScreenVoiceActions.createEnrollPersonActions(
                isCameraActive = currentStep != EnrollmentStep.NAME_AND_CONSENT,
                onCancel = ::cancelEnrollmentFlow,
                getPersonName = { personNameInput },
                setPersonName = { personNameInput = it },
                getConsentChecked = { hasConsent },
                setConsentChecked = { hasConsent = it },
                onStartCapture = {
                    if (!hasCameraPermission) {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    } else {
                        hasStartedCapture = true
                        cameraController.startPersonEnrollment(personNameInput.trim())
                    }
                },
                isComplete = { enrollmentState.isComplete },
                onDone = ::finishCompletedEnrollment
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(VoiceScreenContext.ENROLL_PERSON)
            voiceController?.setDictationConsumer(null)
        }
    }

    BackHandler {
        when (currentStep) {
            EnrollmentStep.COMPLETE -> finishCompletedEnrollment()
            EnrollmentStep.FACE_CAPTURE -> cancelEnrollmentFlow()
            EnrollmentStep.NAME_AND_CONSENT -> cancelEnrollmentFlow()
        }
    }

    DisposableEffect(lifecycleOwner) {
        onDispose {
            if (hasStartedCapture) {
                cameraController.stopPersonEnrollment()
                cameraController.unbindCamera()
            }
        }
    }

    when (currentStep) {
        EnrollmentStep.NAME_AND_CONSENT -> {
            val isNameValid = personNameInput.isNotBlank()
            val isReadyToCapture = isNameValid && hasConsent
            val disabledReason = when {
                !isNameValid && !hasConsent -> "Enter a person's name and confirm consent to continue."
                !isNameValid -> "Enter the person's name before starting capture."
                !hasConsent -> "Confirm consent before starting capture."
                else -> null
            }

            VisionAssistanceScaffold(
                title = "Add a person",
                subtitle = "Step 1 of 3: Name and consent",
                onBack = ::cancelEnrollmentFlow,
                backLabel = "Cancel and return to Saved People",
                modifier = modifier,
                bottomContent = {
                    VisionHomeAndVoiceBar(
                        onHomeClick = {
                            cameraController.stopPersonEnrollment()
                            cameraController.unbindCamera()
                            onHome()
                        },
                        voiceController = voiceController
                    )
                }
            ) {
                Text(
                    text = "Who are you adding?",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.primaryText,
                    modifier = Modifier.semantics { heading() }
                )

                Text(
                    text = "VisionEye speaks this name when this person is recognized locally.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )

                OutlinedTextField(
                    value = personNameInput,
                    onValueChange = { personNameInput = it },
                    label = { Text("Person name", color = colors.primaryAction) },
                    placeholder = { Text("Enter name", color = colors.supportingText) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge.copy(
                        color = colors.primaryText,
                        fontWeight = FontWeight.Bold
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.primaryAction,
                        unfocusedBorderColor = colors.border,
                        focusedTextColor = colors.primaryText,
                        unfocusedTextColor = colors.primaryText,
                        cursorColor = colors.primaryAction,
                        focusedContainerColor = colors.surface,
                        unfocusedContainerColor = colors.surface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 64.dp)
                        .semantics {
                            contentDescription = "Person name"
                        }
                )

                // Explicit consent checkbox with reason
                Surface(
                    onClick = { hasConsent = !hasConsent },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = VisionEyeTokens.PrimaryTouchTarget)
                        .semantics(mergeDescendants = true) {
                            role = Role.Checkbox
                            stateDescription = if (hasConsent) "Checked" else "Not checked"
                            contentDescription = "I have this person's consent. Consent is required because VisionEye captures their face and stores a local face profile on this device."
                        },
                    shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                    color = colors.surface,
                    border = BorderStroke(
                        VisionEyeTokens.BorderWidthStandard,
                        if (hasConsent) colors.successAccent else colors.border
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(VisionEyeTokens.CardPaddingHorizontal),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Checkbox(
                            checked = hasConsent,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = colors.successAccent,
                                uncheckedColor = colors.primaryText,
                                checkmarkColor = colors.onSuccessAccent
                            )
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Consent obtained",
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.primaryText,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Consent is required before capturing and storing a local face profile on this device.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.supportingText
                            )
                        }
                    }
                }

                VisionPrimaryButton(
                    text = "Start capture",
                    enabled = isReadyToCapture,
                    iconType = VisionIconType.RECOGNIZE_PEOPLE,
                    stateLabel = if (isReadyToCapture) "Ready" else "Disabled: $disabledReason",
                    accessibilityLabel = if (isReadyToCapture) {
                        "Start capture for ${personNameInput.trim()}"
                    } else {
                        "Start capture disabled. $disabledReason"
                    },
                    onClick = {
                        if (!hasCameraPermission) {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        } else {
                            hasStartedCapture = true
                            cameraController.startPersonEnrollment(personNameInput.trim())
                        }
                    }
                )

                if (disabledReason != null) {
                    Text(
                        text = disabledReason,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                }
            }
        }

        EnrollmentStep.FACE_CAPTURE -> {
            Surface(
                modifier = modifier.fillMaxSize(),
                color = colors.background
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PreviewView(ctx).apply {
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                                cameraController.startCameraSession(
                                    consumer = ActiveCameraConsumer.FACE_ENROLLMENT,
                                    lifecycleOwner = lifecycleOwner,
                                    surfaceProvider = this.surfaceProvider
                                )
                            }
                        }
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding()
                            .padding(VisionEyeTokens.ScreenHorizontalPadding, VisionEyeTokens.ScreenVerticalPadding),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        VisionScreenHeader(
                            title = "Adding ${enrollmentState.personName}",
                            subtitle = "Step 2 of 3: Face capture",
                            onBack = ::cancelEnrollmentFlow,
                            backLabel = "Cancel capture and return to Saved People"
                        )

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                                color = colors.background.copy(alpha = 0.92f),
                                border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.primaryAction)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(VisionEyeTokens.CardPaddingHorizontal),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Capture progress",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colors.primaryAction,
                                            modifier = Modifier.semantics { heading() }
                                        )
                                        Text(
                                            text = "${enrollmentState.samplesCaptured} of ${enrollmentState.targetSamples}",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colors.primaryText
                                        )
                                    }

                                    val progress = (enrollmentState.samplesCaptured.toFloat() /
                                        enrollmentState.targetSamples.coerceAtLeast(1).toFloat())
                                        .coerceIn(0f, 1f)

                                    LinearProgressIndicator(
                                        progress = { progress },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(10.dp)
                                            .clip(RoundedCornerShape(5.dp)),
                                        color = colors.primaryAction,
                                        trackColor = colors.surfaceElevated
                                    )

                                    Text(
                                        text = enrollmentState.guidanceMessage,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.primaryText,
                                        modifier = Modifier.semantics {
                                            liveRegion = LiveRegionMode.Polite
                                        }
                                    )
                                }
                            }

                            if (voiceController != null) {
                                VoiceControlButton(
                                    voiceController = voiceController,
                                    minHeight = VisionEyeTokens.SecondaryTouchTarget
                                )
                            }

                            VisionSecondaryButton(
                                text = "Cancel",
                                iconType = VisionIconType.BACK,
                                accessibilityLabel = "Cancel enrollment and return to Saved People",
                                onClick = ::cancelEnrollmentFlow
                            )
                        }
                    }
                }
            }
        }

        EnrollmentStep.COMPLETE -> {
            VisionAssistanceScaffold(
                title = "Person saved",
                subtitle = "Step 3 of 3: Complete",
                onBack = ::finishCompletedEnrollment,
                backLabel = "Done and return to Saved People",
                modifier = modifier,
                bottomContent = {
                    VisionHomeAndVoiceBar(
                        onHomeClick = {
                            cameraController.stopPersonEnrollment()
                            cameraController.unbindCamera()
                            onHome()
                        },
                        voiceController = voiceController
                    )
                }
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                    color = colors.surface,
                    border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.successAccent)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(VisionEyeTokens.CardPaddingHorizontal),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        VisionStatusIndicator(
                            text = "Saved locally",
                            severity = VisionStatusSeverity.SUCCESS,
                            iconType = VisionIconType.CHECK,
                            announceChanges = true
                        )
                        Text(
                            text = "${enrollmentState.personName} has been added",
                            style = MaterialTheme.typography.headlineMedium,
                            color = colors.primaryText,
                            modifier = Modifier.semantics { heading() }
                        )
                        Text(
                            text = "Captured ${enrollmentState.samplesCaptured} of ${enrollmentState.targetSamples} face samples on this device.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.supportingText
                        )
                    }
                }

                VisionPrimaryButton(
                    text = "Done",
                    subtitle = "Return to Saved People",
                    iconType = VisionIconType.CHECK,
                    accessibilityLabel = "Done. Return to Saved People.",
                    onClick = ::finishCompletedEnrollment
                )
            }
        }
    }
}
