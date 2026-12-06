package com.bibin.visioneye.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.bibin.visioneye.emergency.EmergencyContact
import com.bibin.visioneye.emergency.EmergencyController
import com.bibin.visioneye.emergency.EmergencyState
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionHomeAndVoiceBar
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionStatusIndicator
import com.bibin.visioneye.ui.components.VisionStatusSeverity
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.DictationFieldType
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceActionResult
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceScreenContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Accessible Emergency SOS Screen using [VisionAssistanceScaffold] and the unified dark palette.
 *
 * Preserves accidental-trigger protection (countdown + Cancel SOS before dispatch) and never sends
 * an emergency message merely by opening this screen.
 */
@Composable
fun SosScreen(
    emergencyController: EmergencyController,
    onExitSos: () -> Unit,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colors = VisionEyeTheme.colors
    val emergencyState by emergencyController.state.collectAsState()

    var contact by remember { mutableStateOf(emergencyController.contactRepository.getContact()) }
    var isEditingContact by remember { mutableStateOf(contact == null) }
    var contactNameInput by remember { mutableStateOf(contact?.name ?: "") }
    var contactPhoneInput by remember { mutableStateOf(contact?.phoneNumber ?: "") }
    var contactError by remember { mutableStateOf<String?>(null) }

    var hasSmsPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.SEND_SMS
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasSmsPermission = granted
    }

    fun exitSosFlow() {
        emergencyController.deactivate()
        onExitSos()
    }

    DisposableEffect(isEditingContact, contactNameInput, contactPhoneInput, emergencyState, voiceController) {
        if (voiceController != null) {
            voiceController.setScreenContext(VoiceScreenContext.SOS_EMERGENCY)
            voiceController.setDictationConsumer { fieldType, text ->
                when (fieldType) {
                    DictationFieldType.EMERGENCY_CONTACT_NAME -> {
                        val clean = text.trim()
                        contactNameInput = clean
                        VoiceActionResult.Success("Contact name set to $clean.")
                    }
                    DictationFieldType.EMERGENCY_CONTACT_PHONE -> {
                        val normalized = ScreenVoiceActions.normalizeSpokenPhoneNumber(text)
                        contactPhoneInput = normalized
                        VoiceActionResult.Success("Phone number set to $normalized.")
                    }
                    else -> VoiceActionResult.Error("Unsupported field")
                }
            }

            val actions = ScreenVoiceActions.createSosActions(
                emergencyController = emergencyController,
                onExitSos = ::exitSosFlow,
                getIsEditingContact = { isEditingContact },
                setIsEditingContact = { isEditingContact = it },
                getContactNameInput = { contactNameInput },
                setContactNameInput = { contactNameInput = it },
                getContactPhoneInput = { contactPhoneInput },
                setContactPhoneInput = { contactPhoneInput = it },
                onSaveContact = {
                    val trimmedName = contactNameInput.trim()
                    val trimmedPhone = contactPhoneInput.trim()
                    val newContact = EmergencyContact(trimmedName, trimmedPhone)
                    emergencyController.contactRepository.saveContact(newContact)
                    contact = newContact
                    contactError = null
                }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(VoiceScreenContext.SOS_EMERGENCY)
            voiceController?.setDictationConsumer(null)
        }
    }

    BackHandler {
        exitSosFlow()
    }

    VisionAssistanceScaffold(
        title = "Emergency SOS",
        subtitle = "Emergency assistance and location dispatch",
        onBack = ::exitSosFlow,
        backLabel = "Back to Home",
        modifier = modifier,
        bottomContent = {
            VisionHomeAndVoiceBar(
                onHomeClick = ::exitSosFlow,
                voiceController = voiceController
            )
        }
    ) {
        // 1. Operating status & current result
        SosStatusCard(emergencyState = emergencyState)

        // 2. Primary Emergency Action
        when (emergencyState) {
            is EmergencyState.Countdown -> {
                VisionPrimaryButton(
                    text = "Cancel SOS",
                    subtitle = "Stop countdown before sending",
                    iconType = VisionIconType.BACK,
                    containerColor = colors.surfaceElevated,
                    contentColor = colors.primaryText,
                    borderColor = colors.primaryAction,
                    minHeight = VisionEyeTokens.EmergencyTouchTarget,
                    accessibilityLabel = "Cancel SOS countdown",
                    onClick = { emergencyController.cancelSos() }
                )
            }
            is EmergencyState.AcquiringLocation, is EmergencyState.Sending -> {
                VisionSecondaryButton(
                    text = "Cancel SOS",
                    iconType = VisionIconType.BACK,
                    minHeight = VisionEyeTokens.PrimaryTouchTarget,
                    onClick = { emergencyController.cancelSos() }
                )
            }
            else -> {
                VisionPrimaryButton(
                    text = "Trigger SOS",
                    subtitle = "Starts confirmation countdown before sending SMS",
                    iconType = VisionIconType.EMERGENCY_SOS,
                    containerColor = colors.emergencyContainer,
                    contentColor = colors.onEmergencyContainer,
                    minHeight = VisionEyeTokens.EmergencyTouchTarget,
                    accessibilityLabel = "Trigger SOS. Starts countdown before sending your location to your emergency contact.",
                    onClick = { emergencyController.triggerSos() }
                )
            }
        }

        // 3. SMS permission notice if needed
        if (!hasSmsPermission) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                color = colors.surface,
                border = BorderStroke(VisionEyeTokens.BorderWidthStandard, colors.primaryAction)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(VisionEyeTokens.CardPaddingHorizontal),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "SMS permission needed",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = "Allow SMS access so VisionEye can send an emergency message with your location.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                    VisionSecondaryButton(
                        text = "Allow SMS access",
                        onClick = { smsPermissionLauncher.launch(Manifest.permission.SEND_SMS) }
                    )
                }
            }
        }

        // 4. Emergency contact configuration
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
            color = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(VisionEyeTokens.CardPaddingHorizontal),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Emergency contact",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { heading() }
                    )
                    if (!isEditingContact && contact != null) {
                        VisionSecondaryButton(
                            text = "Edit contact",
                            minHeight = VisionEyeTokens.MinTouchTarget,
                            modifier = Modifier.fillMaxWidth(0.45f),
                            onClick = {
                                contactNameInput = contact?.name ?: ""
                                contactPhoneInput = contact?.phoneNumber ?: ""
                                isEditingContact = true
                            }
                        )
                    }
                }

                if (isEditingContact) {
                    OutlinedTextField(
                        value = contactNameInput,
                        onValueChange = { contactNameInput = it },
                        label = { Text("Contact name", color = colors.primaryAction) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = colors.primaryText,
                            unfocusedTextColor = colors.primaryText,
                            focusedBorderColor = colors.primaryAction,
                            unfocusedBorderColor = colors.border,
                            focusedContainerColor = colors.background,
                            unfocusedContainerColor = colors.background
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 60.dp)
                            .semantics { contentDescription = "Contact name" }
                    )

                    OutlinedTextField(
                        value = contactPhoneInput,
                        onValueChange = { contactPhoneInput = it },
                        label = { Text("Phone number", color = colors.primaryAction) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = colors.primaryText,
                            unfocusedTextColor = colors.primaryText,
                            focusedBorderColor = colors.primaryAction,
                            unfocusedBorderColor = colors.border,
                            focusedContainerColor = colors.background,
                            unfocusedContainerColor = colors.background
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 60.dp)
                            .semantics { contentDescription = "Phone number" }
                    )

                    contactError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.emergencyAccent
                        )
                    }

                    VisionPrimaryButton(
                        text = "Save contact",
                        minHeight = VisionEyeTokens.SecondaryTouchTarget,
                        onClick = {
                            val trimmedName = contactNameInput.trim()
                            val trimmedPhone = contactPhoneInput.trim()
                            if (trimmedName.isBlank()) {
                                contactError = "Enter a contact name"
                            } else if (!EmergencyContact.isValidPhoneNumber(trimmedPhone)) {
                                contactError = "Enter a valid phone number (7–15 digits)"
                            } else {
                                val newContact = EmergencyContact(trimmedName, trimmedPhone)
                                emergencyController.contactRepository.saveContact(newContact)
                                contact = newContact
                                contactError = null
                                isEditingContact = false
                            }
                        }
                    )
                } else if (contact != null) {
                    Text(
                        text = contact?.name.orEmpty(),
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText
                    )
                    Text(
                        text = contact?.phoneNumber.orEmpty(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.supportingText
                    )
                } else {
                    Text(
                        text = "No emergency contact saved.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.emergencyAccent
                    )
                }
            }
        }
    }
}

@Composable
private fun SosStatusCard(emergencyState: EmergencyState) {
    val colors = VisionEyeTheme.colors

    val (badgeText, severity) = when (emergencyState) {
        is EmergencyState.Idle -> "Ready" to VisionStatusSeverity.NEUTRAL
        is EmergencyState.Countdown -> "Countdown ${emergencyState.secondsRemaining}s" to VisionStatusSeverity.WARNING
        is EmergencyState.AcquiringLocation -> "Getting location" to VisionStatusSeverity.WARNING
        is EmergencyState.Sending -> "Sending" to VisionStatusSeverity.WARNING
        is EmergencyState.Sent -> "Message submitted" to VisionStatusSeverity.SUCCESS
        is EmergencyState.Failed -> "Failed" to VisionStatusSeverity.ERROR
        is EmergencyState.Cancelled -> "Cancelled" to VisionStatusSeverity.NEUTRAL
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal)
                .semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                },
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VisionStatusIndicator(
                text = badgeText,
                severity = severity,
                iconType = VisionIconType.EMERGENCY_SOS
            )

            val detail = when (emergencyState) {
                is EmergencyState.Idle ->
                    "No emergency alert has been sent. Use Trigger SOS when you need help."
                is EmergencyState.Countdown ->
                    "Sending emergency SMS in ${emergencyState.secondsRemaining} seconds. Select Cancel SOS to stop."
                is EmergencyState.AcquiringLocation ->
                    "Checking current GPS location before sending SMS."
                is EmergencyState.Sending ->
                    "Submitting emergency SMS to your saved contact."
                is EmergencyState.Sent -> {
                    val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                        .format(Date(emergencyState.timestampMs))
                    "Emergency SMS submitted for ${emergencyState.recipient} at $timeStr."
                }
                is EmergencyState.Failed ->
                    emergencyState.reason
                is EmergencyState.Cancelled ->
                    "Emergency alert cancelled. No message sent."
            }

            Text(
                text = detail,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.primaryText
            )
        }
    }
}
