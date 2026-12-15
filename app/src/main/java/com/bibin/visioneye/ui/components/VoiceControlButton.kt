package com.bibin.visioneye.ui.components

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceInputState

/**
 * Accessible voice-control entry point bound to the existing [VoiceController].
 *
 * Uses static high-contrast colors without decorative infinite animations, clearly displays the
 * real [VoiceInputState], and enforces generous touch targets (`minHeight` default `72.dp` for
 * full-width primary placement; `58.dp` for compact overlays on secondary screens).
 */
@Composable
fun VoiceControlButton(
    voiceController: VoiceController?,
    modifier: Modifier = Modifier,
    isCompact: Boolean = false,
    minHeight: Dp = VisionEyeTokens.PrimaryTouchTarget
) {
    if (voiceController == null) return

    val voiceState by voiceController.state.collectAsState()
    val isListening = voiceController.isListening()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        voiceController.onPermissionResult(granted)
    }

    val clickAction = {
        if (isListening) {
            voiceController.stopListening()
        } else {
            if (!voiceController.checkMicrophonePermission()) {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                voiceController.startListening()
            }
        }
    }

    VoiceControlPresentation(
        voiceState = voiceState,
        onClick = clickAction,
        modifier = modifier,
        isCompact = isCompact,
        minHeight = minHeight
    )
}

/**
 * Stateless presentation composable for Voice Control, reusable across screens and UI tests.
 */
@Composable
fun VoiceControlPresentation(
    voiceState: VoiceInputState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isCompact: Boolean = false,
    minHeight: Dp = VisionEyeTokens.PrimaryTouchTarget
) {
    val colors = VisionEyeTheme.colors

    val containerColor: Color
    val contentColor: Color
    val borderColor: Color
    val primaryLabel: String
    val statusText: String
    val stateSummary: String

    when (voiceState) {
        is VoiceInputState.Listening -> {
            val isStarting = voiceState.message.contains("Starting", ignoreCase = true)
            containerColor = colors.surfaceElevated
            contentColor = colors.primaryText
            borderColor = colors.successAccent
            primaryLabel = if (isStarting) "Starting voice..." else "Listening..."
            statusText = if (isStarting) "Preparing microphone." else "Speak your command now. Tap to stop."
            stateSummary = if (isStarting) "Starting" else "Listening"
        }
        is VoiceInputState.Dictating -> {
            containerColor = colors.surfaceElevated
            contentColor = colors.primaryText
            borderColor = colors.successAccent
            primaryLabel = "Listening for ${voiceState.fieldType.displayName}"
            statusText = "Speak clearly now. Tap to stop."
            stateSummary = "Dictating ${voiceState.fieldType.displayName}"
        }
        is VoiceInputState.Processing -> {
            containerColor = colors.surface
            contentColor = colors.primaryText
            borderColor = colors.primaryAction
            primaryLabel = "Processing command..."
            statusText = "Matching your voice command."
            stateSummary = "Processing"
        }
        is VoiceInputState.SpeakingResult -> {
            containerColor = colors.surface
            contentColor = colors.primaryText
            borderColor = colors.border
            primaryLabel = "Speak a command"
            statusText = "Speaking response."
            stateSummary = "Speaking"
        }
        is VoiceInputState.RequestingPermission -> {
            containerColor = colors.surface
            contentColor = colors.primaryText
            borderColor = colors.primaryAction
            primaryLabel = "Speak a command"
            statusText = "Microphone permission required."
            stateSummary = "Permission needed"
        }
        is VoiceInputState.Error -> {
            containerColor = colors.emergencySurface
            contentColor = colors.onEmergencySurfaceText
            borderColor = colors.emergencyAccent
            primaryLabel = "Speak a command"
            statusText = "${voiceState.reason} Tap to retry."
            stateSummary = "Error: ${voiceState.reason}"
        }
        VoiceInputState.Idle -> {
            containerColor = colors.primaryAction
            contentColor = colors.onPrimaryAction
            borderColor = colors.primaryAction
            primaryLabel = "Speak a command"
            statusText = "Voice ready. Tap to speak a command."
            stateSummary = "Idle"
        }
    }

    val accessibilityDescription = if (voiceState is VoiceInputState.Idle) {
        "Speak a command. Tap to activate voice input."
    } else {
        "$primaryLabel. $statusText"
    }

    if (isCompact) {
        Surface(
            onClick = onClick,
            modifier = modifier
                .size(58.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityDescription
                    stateDescription = stateSummary
                },
            shape = CircleShape,
            color = containerColor,
            border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, borderColor)
        ) {
            Box(contentAlignment = Alignment.Center) {
                VisionVectorIcon(
                    type = VisionIconType.MICROPHONE,
                    tint = contentColor,
                    size = 28.dp
                )
            }
        }
    } else {
        val shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius)
        Button(
            onClick = onClick,
            modifier = modifier
                .fillMaxWidth()
                .defaultMinSize(minWidth = VisionEyeTokens.MinTouchTarget, minHeight = minHeight)
                .semantics(mergeDescendants = true) {
                    contentDescription = accessibilityDescription
                    stateDescription = stateSummary
                },
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = containerColor,
                contentColor = contentColor
            ),
            border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, borderColor),
            contentPadding = PaddingValues(
                horizontal = VisionEyeTokens.CardPaddingHorizontal,
                vertical = VisionEyeTokens.CardPaddingVertical
            )
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                VisionVectorIcon(
                    type = VisionIconType.MICROPHONE,
                    tint = if (voiceState is VoiceInputState.Error) colors.emergencyAccent else contentColor,
                    size = 30.dp
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = primaryLabel,
                        style = MaterialTheme.typography.titleLarge,
                        color = contentColor,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (voiceState is VoiceInputState.Idle) contentColor else colors.supportingText,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Legacy helper retained for backward compatibility.
 */
@Composable
fun MicrophoneIcon(
    color: Color,
    modifier: Modifier = Modifier
) {
    VisionVectorIcon(
        type = VisionIconType.MICROPHONE,
        tint = color,
        modifier = modifier
    )
}
