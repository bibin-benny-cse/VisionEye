package com.bibin.visioneye.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.bibin.visioneye.BuildConfig
import com.bibin.visioneye.camera.GlobalCameraState
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionModeCard
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionScreenHeader
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionVectorIcon
import com.bibin.visioneye.ui.components.VoiceControlButton
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceScreenContext

/**
 * Metadata mapping each visible home-screen entry to its existing [VisionMode].
 * Preserves the architectural distinction between [VisionMode.NAVIGATE] (camera obstacle alerts)
 * and [VisionMode.NAVIGATION] (GPS pedestrian route guidance).
 */
data class HomeFeatureSpec(
    val mode: VisionMode,
    val title: String,
    val description: String,
    val iconType: VisionIconType,
    val accessibilityLabel: String
)

object HomeFeatureCatalog {
    val assistanceModes: List<HomeFeatureSpec> = listOf(
        HomeFeatureSpec(
            mode = VisionMode.NAVIGATE,
            title = "Obstacle Detection",
            description = "Detect obstacles ahead",
            iconType = VisionIconType.OBSTACLE_DETECTION,
            accessibilityLabel = "Obstacle Detection. Camera alerts for obstacles ahead."
        ),
        HomeFeatureSpec(
            mode = VisionMode.READ,
            title = "Read Text",
            description = "Read printed text aloud",
            iconType = VisionIconType.READ_TEXT,
            accessibilityLabel = "Read Text. Scan printed text and read it aloud."
        ),
        HomeFeatureSpec(
            mode = VisionMode.CURRENCY,
            title = "Identify Money",
            description = "Recognize rupee notes",
            iconType = VisionIconType.IDENTIFY_MONEY,
            accessibilityLabel = "Identify Money. Recognize Indian Rupee banknotes."
        ),
        HomeFeatureSpec(
            mode = VisionMode.PEOPLE,
            title = "Recognize People",
            description = "Identify saved faces",
            iconType = VisionIconType.RECOGNIZE_PEOPLE,
            accessibilityLabel = "Recognize People. Identify locally saved people by face."
        ),
        HomeFeatureSpec(
            mode = VisionMode.NAVIGATION,
            title = "GPS Navigation",
            description = "Walking directions",
            iconType = VisionIconType.GPS_NAVIGATION,
            accessibilityLabel = "GPS Navigation. Outdoor pedestrian walking directions."
        )
    )

    val emergencyFeature = HomeFeatureSpec(
        mode = VisionMode.SOS,
        title = "Emergency SOS",
        description = "Open emergency screen",
        iconType = VisionIconType.EMERGENCY_SOS,
        accessibilityLabel = "Emergency SOS. Opens emergency screen without sending an alert."
    )
}

/**
 * Minimal, nonvisual-first VisionEye Home Screen.
 *
 * Structure:
 * 1. VisionEye header with global camera-switch button
 *    (and debug-only multi-tap on the title for Help & Camera Test)
 * 2. Prominent Speak a command button
 * 3. Scrollable assistance actions:
 *    - Obstacle Detection
 *    - Read Text
 *    - Identify Money
 *    - Recognize People
 *    - GPS Navigation
 *    - Saved People
 * 4. Persistent, clearly separated Emergency SOS footer (always reachable without scrolling)
 */
@Composable
fun MainScreen(
    currentMode: VisionMode,
    onModeSelected: (VisionMode) -> Unit,
    onStartCamera: () -> Unit = {},
    onStartReadMode: () -> Unit = {},
    onStartCurrencyMode: () -> Unit = {},
    onStartPeopleMode: () -> Unit = {},
    onSavePerson: () -> Unit = {},
    onManagePeople: () -> Unit = {},
    globalCameraState: GlobalCameraState = GlobalCameraState(),
    onToggleGlobalCamera: () -> Unit = {},
    onOpenCameraTest: (() -> Unit)? = null,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val scrollState = rememberScrollState()
    var showHelpDialog by rememberSaveable { mutableStateOf(false) }
    var debugTitleTapCount by remember { mutableIntStateOf(0) }
    var lastDebugTitleTapMs by remember { mutableLongStateOf(0L) }
    var lastTapMs by remember { mutableLongStateOf(0L) }
    var lastTappedKey by remember { mutableStateOf<String?>(null) }

    fun guardNavigationTap(key: String, action: () -> Unit) {
        val now = System.currentTimeMillis()
        if (lastTappedKey == key && (now - lastTapMs) < 350L) return
        lastTappedKey = key
        lastTapMs = now
        action()
    }

    DisposableEffect(voiceController) {
        if (voiceController != null) {
            voiceController.setScreenContext(VoiceScreenContext.MAIN_DASHBOARD)
            val actions = ScreenVoiceActions.createMainScreenActions(
                onStartCamera = onStartCamera,
                onStartReadMode = onStartReadMode,
                onStartCurrencyMode = onStartCurrencyMode,
                onStartPeopleMode = onStartPeopleMode,
                onSavePerson = onSavePerson,
                onManagePeople = onManagePeople,
                onStartNavigation = { onModeSelected(VisionMode.NAVIGATION) },
                onOpenSos = { onModeSelected(VisionMode.SOS) }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(VoiceScreenContext.MAIN_DASHBOARD)
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            // Scrollable main content strictly above persistent Emergency SOS footer
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(
                        horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                        vertical = VisionEyeTokens.ScreenVerticalPadding
                    ),
                verticalArrangement = Arrangement.spacedBy(VisionEyeTokens.ItemSpacing)
            ) {
                // 1. Header + Global Camera Switch (replaces Help button; debug 5-tap title opens Help + Camera Test)
                val isUsbSelected = globalCameraState.selectedSource == GlobalCameraSource.USB_WEBCAM
                val isWebcamAttached = globalCameraState.isUsbWebcamAttached
                val switchContentDescription = when {
                    !isUsbSelected -> "Phone camera selected. Switch to USB webcam."
                    isWebcamAttached -> "USB webcam selected, camera connected. Switch to phone camera."
                    else -> "USB webcam selected, camera not connected. Switch to phone camera."
                }
                val titleDebugModifier = if (BuildConfig.DEBUG) {
                    Modifier
                        .testTag("home_header_title")
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = {
                                    val now = System.currentTimeMillis()
                                    if (now - lastDebugTitleTapMs > 1800L) {
                                        debugTitleTapCount = 1
                                    } else {
                                        debugTitleTapCount += 1
                                    }
                                    lastDebugTitleTapMs = now
                                    if (debugTitleTapCount >= 5) {
                                        debugTitleTapCount = 0
                                        showHelpDialog = true
                                    }
                                }
                            )
                        }
                } else {
                    Modifier.testTag("home_header_title")
                }

                VisionScreenHeader(
                    title = "VisionEye",
                    subtitle = "Your personal vision assistant",
                    titleModifier = titleDebugModifier,
                    trailingAction = {
                        Surface(
                            onClick = onToggleGlobalCamera,
                            modifier = Modifier
                                .testTag("home_camera_switch_button")
                                .defaultMinSize(
                                    minWidth = VisionEyeTokens.MinTouchTarget,
                                    minHeight = VisionEyeTokens.MinTouchTarget
                                )
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = switchContentDescription
                                },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isUsbSelected) colors.surfaceElevated else colors.surface,
                            border = BorderStroke(
                                if (isUsbSelected) VisionEyeTokens.BorderWidthEmphasis else VisionEyeTokens.BorderWidthStandard,
                                if (isUsbSelected) colors.primaryAction else colors.border
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                VisionVectorIcon(
                                    type = if (isUsbSelected) VisionIconType.USB_WEBCAM else VisionIconType.PHONE_CAMERA,
                                    tint = colors.primaryAction,
                                    size = 20.dp
                                )
                                Text(
                                    text = if (isUsbSelected) "USB" else "Phone",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.primaryText
                                )
                            }
                        }
                    }
                )

                Text(
                    text = "Supplementary aid — does not replace a white cane or guide dog.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )

                // 2. Prominent Voice Control
                if (voiceController != null) {
                    VoiceControlButton(
                        voiceController = voiceController,
                        minHeight = VisionEyeTokens.PrimaryTouchTarget
                    )
                } else {
                    VisionPrimaryButton(
                        text = "Speak a command",
                        subtitle = "Voice input unavailable in preview",
                        iconType = VisionIconType.MICROPHONE,
                        enabled = false,
                        minHeight = VisionEyeTokens.PrimaryTouchTarget,
                        onClick = {}
                    )
                }

                // 3. Vertically arranged assistance modes
                HomeFeatureCatalog.assistanceModes.forEach { feature ->
                    val action = when (feature.mode) {
                        VisionMode.NAVIGATE -> onStartCamera
                        VisionMode.READ -> onStartReadMode
                        VisionMode.CURRENCY -> onStartCurrencyMode
                        VisionMode.PEOPLE -> onStartPeopleMode
                        VisionMode.NAVIGATION -> { { onModeSelected(VisionMode.NAVIGATION) } }
                        VisionMode.SOS -> { { onModeSelected(VisionMode.SOS) } }
                    }

                    VisionModeCard(
                        title = feature.title,
                        iconType = feature.iconType,
                        isActive = false,
                        accentColor = colors.primaryAction,
                        iconTint = colors.onPrimaryAction,
                        containerColor = colors.surface,
                        borderColor = null,
                        accessibilityLabel = feature.accessibilityLabel,
                        onClick = { guardNavigationTap(feature.title, action) }
                    )
                }

                // 4. Single consolidated Saved People entry
                VisionSecondaryButton(
                    text = "Saved People",
                    iconType = VisionIconType.MANAGE_PEOPLE,
                    accessibilityLabel = "Saved People. View, add, or remove locally saved people.",
                    onClick = { guardNavigationTap("saved_people", onManagePeople) }
                )
            }

            // 5. Persistent, clearly separated Emergency SOS action (always reachable without scrolling)
            HorizontalDivider(
                thickness = 1.dp,
                color = colors.divider
            )
            val emergency = HomeFeatureCatalog.emergencyFeature
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                        vertical = 10.dp
                    )
            ) {
                VisionPrimaryButton(
                    text = emergency.title,
                    iconType = emergency.iconType,
                    containerColor = colors.emergencyContainer,
                    contentColor = colors.onEmergencyContainer,
                    minHeight = VisionEyeTokens.PrimaryTouchTarget,
                    accessibilityLabel = emergency.accessibilityLabel,
                    onClick = { guardNavigationTap("emergency_sos") { onModeSelected(VisionMode.SOS) } }
                )
            }
        }
    }

    if (showHelpDialog) {
        VisionHelpDialog(
            onOpenCameraTest = if (BuildConfig.DEBUG) {
                onOpenCameraTest?.let { callback ->
                    {
                        showHelpDialog = false
                        callback()
                    }
                }
            } else {
                null
            },
            onDismiss = { showHelpDialog = false }
        )
    }
}

/**
 * Accessible Help & Instructions dialog containing detailed feature descriptions,
 * voice command examples, safety boundaries, and SOS confirmation safeguards.
 */
@Composable
private fun VisionHelpDialog(
    onOpenCameraTest: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val colors = VisionEyeTheme.colors
    val dialogScroll = rememberScrollState()

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
            color = colors.surface,
            border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.primaryAction)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(dialogScroll)
                    .padding(VisionEyeTokens.CardPaddingHorizontal),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "VisionEye Help",
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.primaryText,
                    modifier = Modifier.semantics { heading() }
                )

                Text(
                    text = "VisionEye is an assistive aid prototype. Always continue using your white cane or guide dog.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )

                HelpItem(
                    title = "Obstacle Detection",
                    detail = "Uses the rear camera to detect nearby obstacles and estimate close/medium/far distance. Voice: \"Navigate\"."
                )
                HelpItem(
                    title = "Read Text",
                    detail = "Align printed signs, labels, or pages in camera view to hear text aloud. Voice: \"Read\"."
                )
                HelpItem(
                    title = "Identify Money",
                    detail = "Hold Indian Rupee banknotes in camera view to hear the denomination. Voice: \"Currency\"."
                )
                HelpItem(
                    title = "Recognize People",
                    detail = "Identifies faces saved locally on this device with consent. Voice: \"Who is this?\"."
                )
                HelpItem(
                    title = "Saved People",
                    detail = "Add a new person with consent or review and remove saved local face profiles. Voice: \"Saved people\"."
                )
                HelpItem(
                    title = "GPS Navigation",
                    detail = "Provides outdoor turn-by-turn pedestrian directions. Voice: \"Go to <destination>\"."
                )
                HelpItem(
                    title = "Emergency SOS",
                    detail = "Opens emergency controls and countdown confirmation before sending SMS. Opening Emergency SOS from Home never sends an alert automatically. Voice: \"SOS\"."
                )

                if (BuildConfig.DEBUG && onOpenCameraTest != null) {
                    HorizontalDivider(thickness = 1.dp, color = colors.divider)
                    Text(
                        text = "Developer diagnostics (Debug only)",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.primaryAction,
                        fontWeight = FontWeight.Bold
                    )
                    VisionSecondaryButton(
                        text = "Camera Test",
                        subtitle = "Check USB webcam and CameraX compatibility",
                        iconType = VisionIconType.OBSTACLE_DETECTION,
                        onClick = onOpenCameraTest
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                VisionPrimaryButton(
                    text = "Close Help",
                    minHeight = VisionEyeTokens.SecondaryTouchTarget,
                    onClick = onDismiss
                )
            }
        }
    }
}

@Composable
private fun HelpItem(
    title: String,
    detail: String
) {
    val colors = VisionEyeTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = colors.primaryAction,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.primaryText
        )
    }
}
