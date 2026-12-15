package com.bibin.visioneye.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bibin.visioneye.ui.theme.HighContrastBlack
import com.bibin.visioneye.ui.theme.HighContrastBorder
import com.bibin.visioneye.ui.theme.HighContrastCard
import com.bibin.visioneye.ui.theme.HighContrastSurface
import com.bibin.visioneye.ui.theme.HighContrastTextMuted
import com.bibin.visioneye.ui.theme.HighContrastWhite
import com.bibin.visioneye.ui.theme.HighContrastYellow
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens

/**
 * Severity levels for [VisionStatusIndicator], pairing color with unmistakable icons and text.
 */
enum class VisionStatusSeverity {
    NEUTRAL,
    ACTIVE,
    SUCCESS,
    WARNING,
    ERROR
}

/**
 * Accessible high-contrast primary action button (Material 3 [Button]).
 *
 * Uses `#FFD54F` primary container with `#0B0F14` dark foreground (13.61:1 contrast) by default
 * and expandable vertical sizing (`minHeight = 72.dp`, no upper clamp) for large system fonts.
 */
@Composable
fun VisionPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    iconType: VisionIconType? = null,
    enabled: Boolean = true,
    minHeight: Dp = VisionEyeTokens.PrimaryTouchTarget,
    containerColor: Color = VisionEyeTheme.colors.primaryAction,
    contentColor: Color = VisionEyeTheme.colors.onPrimaryAction,
    borderColor: Color? = null,
    stateLabel: String? = null,
    accessibilityLabel: String? = null
) {
    val shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius)
    val resolvedDescription = accessibilityLabel ?: listOfNotNull(text, subtitle).joinToString(". ")

    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minWidth = VisionEyeTokens.MinTouchTarget, minHeight = minHeight)
            .semantics {
                contentDescription = resolvedDescription
                if (stateLabel != null) {
                    stateDescription = stateLabel
                }
            },
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = VisionEyeTheme.colors.surfaceElevated,
            disabledContentColor = VisionEyeTheme.colors.supportingText
        ),
        border = borderColor?.let { BorderStroke(VisionEyeTokens.BorderWidthEmphasis, it) },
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
            if (iconType != null) {
                VisionVectorIcon(
                    type = iconType,
                    tint = if (enabled) contentColor else VisionEyeTheme.colors.supportingText,
                    size = 28.dp
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.titleLarge,
                    color = if (enabled) contentColor else VisionEyeTheme.colors.supportingText,
                    fontWeight = FontWeight.ExtraBold
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (enabled) contentColor else VisionEyeTheme.colors.supportingText,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Accessible high-contrast secondary action button (Material 3 [OutlinedButton]).
 *
 * Uses `#1C2530` surface container with crisp `#FFFFFF` foreground (15.66:1 contrast) and >=56dp height.
 */
@Composable
fun VisionSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    iconType: VisionIconType? = null,
    enabled: Boolean = true,
    minHeight: Dp = VisionEyeTokens.SecondaryTouchTarget,
    containerColor: Color = VisionEyeTheme.colors.surface,
    contentColor: Color = VisionEyeTheme.colors.primaryText,
    borderColor: Color = VisionEyeTheme.colors.border,
    stateLabel: String? = null,
    accessibilityLabel: String? = null
) {
    val shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius)
    val resolvedDescription = accessibilityLabel ?: listOfNotNull(text, subtitle).joinToString(". ")

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minWidth = VisionEyeTokens.MinTouchTarget, minHeight = minHeight)
            .semantics {
                contentDescription = resolvedDescription
                if (stateLabel != null) {
                    stateDescription = stateLabel
                }
            },
        shape = shape,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = VisionEyeTheme.colors.background,
            disabledContentColor = VisionEyeTheme.colors.supportingText
        ),
        border = BorderStroke(VisionEyeTokens.BorderWidthStandard, borderColor),
        contentPadding = PaddingValues(
            horizontal = VisionEyeTokens.CardPaddingHorizontal,
            vertical = 12.dp
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (iconType != null) {
                VisionVectorIcon(
                    type = iconType,
                    tint = if (enabled) contentColor else VisionEyeTheme.colors.supportingText,
                    size = 24.dp
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) contentColor else VisionEyeTheme.colors.supportingText,
                    fontWeight = FontWeight.Bold
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = VisionEyeTheme.colors.supportingText
                    )
                }
            }
        }
    }
}

/**
 * Shared accessible scaffold for VisionEye screens.
 *
 * Ensures consistent inset/keyboard handling, predictable TalkBack header-to-content-to-footer
 * traversal order, scrollable body content that is never overlapped by persistent bottom controls,
 * and standard Home + Voice action footer support.
 */
@Composable
fun VisionAssistanceScaffold(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "Back",
    headerAction: (@Composable () -> Unit)? = null,
    scrollableBody: Boolean = true,
    bottomContent: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = VisionEyeTheme.colors
    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .let { base ->
                        if (scrollableBody) {
                            base.verticalScroll(rememberScrollState())
                        } else {
                            base
                        }
                    }
                    .padding(
                        horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                        vertical = VisionEyeTokens.ScreenVerticalPadding
                    ),
                verticalArrangement = Arrangement.spacedBy(VisionEyeTokens.ItemSpacing)
            ) {
                VisionScreenHeader(
                    title = title,
                    subtitle = subtitle,
                    onBack = onBack,
                    backLabel = backLabel,
                    trailingAction = headerAction
                )
                content()
            }

            if (bottomContent != null) {
                HorizontalDivider(
                    thickness = 1.dp,
                    color = colors.divider
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.background)
                        .padding(
                            horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                            vertical = 10.dp
                        ),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    bottomContent()
                }
            }
        }
    }
}

/**
 * Reusable accessible card representing one VisionEye assistance mode or primary feature destination.
 *
 * Uses merged semantics, explicit [Role.Button], large `72.dp` minimum touch target, crisp decorative
 * vector icon (hidden from TalkBack so focus stops once per mode), and clear text contrast without
 * excessive borders or fixed height clipping under enlarged system fonts.
 */
@Composable
fun VisionModeCard(
    title: String,
    description: String? = null,
    iconType: VisionIconType,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
    accentColor: Color = VisionEyeTheme.colors.primaryAction,
    iconTint: Color = VisionEyeTheme.colors.onPrimaryAction,
    containerColor: Color = VisionEyeTheme.colors.surface,
    contentColor: Color = VisionEyeTheme.colors.primaryText,
    supportingContentColor: Color = VisionEyeTheme.colors.supportingText,
    borderColor: Color? = if (isActive) VisionEyeTheme.colors.activeBorder else null,
    activeBadgeText: String = "Active",
    accessibilityLabel: String = buildString {
        append(title)
        if (!description.isNullOrBlank()) {
            append(". ")
            append(description)
        }
        if (isActive) {
            append(". Currently ")
            append(activeBadgeText.lowercase())
        }
    }
) {
    val borderStroke = borderColor?.let {
        BorderStroke(
            if (isActive) VisionEyeTokens.BorderWidthEmphasis else VisionEyeTokens.BorderWidthStandard,
            it
        )
    }
    val shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius)

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minWidth = VisionEyeTokens.MinTouchTarget, minHeight = VisionEyeTokens.PrimaryTouchTarget)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = accessibilityLabel
                if (isActive) {
                    stateDescription = activeBadgeText
                }
            },
        shape = shape,
        color = containerColor,
        border = borderStroke
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = VisionEyeTokens.CardPaddingHorizontal,
                    vertical = VisionEyeTokens.CardPaddingVertical
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accentColor),
                contentAlignment = Alignment.Center
            ) {
                VisionVectorIcon(
                    type = iconType,
                    tint = iconTint,
                    size = 24.dp
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = contentColor,
                    fontWeight = FontWeight.ExtraBold
                )
                if (!description.isNullOrBlank()) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = supportingContentColor
                    )
                }
                if (isActive) {
                    VisionStatusIndicator(
                        text = activeBadgeText,
                        severity = VisionStatusSeverity.ACTIVE,
                        iconType = VisionIconType.CHECK,
                        announceChanges = false
                    )
                }
            }
        }
    }
}

/**
 * Accessible status indicator combining icon + text so status is never conveyed by color alone.
 */
@Composable
fun VisionStatusIndicator(
    text: String,
    severity: VisionStatusSeverity,
    modifier: Modifier = Modifier,
    iconType: VisionIconType = when (severity) {
        VisionStatusSeverity.SUCCESS -> VisionIconType.CHECK
        VisionStatusSeverity.ACTIVE -> VisionIconType.CHECK
        VisionStatusSeverity.WARNING -> VisionIconType.SAFETY
        VisionStatusSeverity.ERROR -> VisionIconType.ERROR
        VisionStatusSeverity.NEUTRAL -> VisionIconType.MICROPHONE
    },
    announceChanges: Boolean = false
) {
    val colors = VisionEyeTheme.colors
    val accentTint: Color
    val chipBackground: Color
    val textColor: Color
    val borderStrokeColor: Color

    when (severity) {
        VisionStatusSeverity.SUCCESS -> {
            accentTint = colors.successAccent
            chipBackground = colors.successSurface
            textColor = colors.primaryText
            borderStrokeColor = colors.successAccent
        }
        VisionStatusSeverity.ACTIVE -> {
            accentTint = colors.primaryAction
            chipBackground = colors.surfaceElevated
            textColor = colors.primaryText
            borderStrokeColor = colors.primaryAction
        }
        VisionStatusSeverity.WARNING -> {
            accentTint = colors.primaryAction
            chipBackground = colors.surfaceElevated
            textColor = colors.primaryText
            borderStrokeColor = colors.primaryAction
        }
        VisionStatusSeverity.ERROR -> {
            accentTint = colors.emergencyAccent
            chipBackground = colors.emergencySurface
            textColor = colors.onEmergencySurfaceText
            borderStrokeColor = colors.emergencyAccent
        }
        VisionStatusSeverity.NEUTRAL -> {
            accentTint = colors.supportingText
            chipBackground = colors.surfaceElevated
            textColor = colors.primaryText
            borderStrokeColor = colors.border
        }
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(chipBackground)
            .border(1.dp, borderStrokeColor, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                if (announceChanges) {
                    liveRegion = LiveRegionMode.Polite
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        VisionVectorIcon(
            type = iconType,
            tint = accentTint,
            size = 18.dp
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = textColor,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * Accessible error panel with unmistakable border/icon, descriptive text, and large retry action.
 */
@Composable
fun VisionErrorState(
    title: String,
    message: String,
    retryLabel: String = "Try again",
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.emergencySurface,
        border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.emergencyAccent)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                VisionVectorIcon(
                    type = VisionIconType.ERROR,
                    tint = colors.emergencyAccent,
                    size = 24.dp
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.onEmergencySurfaceText,
                    modifier = Modifier.semantics { heading() }
                )
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.supportingText
            )
            VisionSecondaryButton(
                text = retryLabel,
                iconType = VisionIconType.RETRY,
                onClick = onRetry,
                containerColor = colors.surface,
                contentColor = colors.primaryText,
                borderColor = colors.emergencyAccent
            )
        }
    }
}

/**
 * Screen header with accessible back button (min 48x48dp), heading title, optional subtitle,
 * and optional trailing accessible icon/button action.
 */
@Composable
fun VisionScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "Back",
    trailingAction: (@Composable () -> Unit)? = null
) {
    val colors = VisionEyeTheme.colors

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            Surface(
                onClick = onBack,
                modifier = Modifier
                    .defaultMinSize(minWidth = VisionEyeTokens.MinTouchTarget, minHeight = VisionEyeTokens.MinTouchTarget)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = backLabel
                    },
                shape = RoundedCornerShape(10.dp),
                color = colors.surface,
                border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.primaryAction)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    VisionVectorIcon(
                        type = VisionIconType.BACK,
                        tint = colors.primaryAction,
                        size = 20.dp
                    )
                    Text(
                        text = "Back",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primaryAction
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) {
                    heading()
                    contentDescription = if (subtitle != null) "$title. $subtitle" else title
                },
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineLarge,
                color = colors.primaryText
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.supportingText
                )
            }
        }

        if (trailingAction != null) {
            trailingAction()
        }
    }
}

/**
 * Consistent reusable bottom action area pairing a Home destination action and Voice Control trigger
 * for mode screens redesigned in subsequent phases.
 */
@Composable
fun VisionHomeAndVoiceBar(
    onHomeClick: () -> Unit,
    voiceController: com.bibin.visioneye.voice.VoiceController?,
    modifier: Modifier = Modifier,
    homeLabel: String = "Home",
    compactVoice: Boolean = false
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (voiceController != null) {
            VoiceControlButton(
                voiceController = voiceController,
                isCompact = compactVoice,
                minHeight = VisionEyeTokens.SecondaryTouchTarget
            )
        }
        VisionSecondaryButton(
            text = homeLabel,
            iconType = VisionIconType.HOME,
            onClick = onHomeClick,
            accessibilityLabel = "Return to Home screen"
        )
    }
}

@Composable
fun VisionHomeAndVoiceBar(
    onHomeClick: () -> Unit,
    voiceContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    homeLabel: String = "Home"
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        voiceContent()
        VisionSecondaryButton(
            text = homeLabel,
            iconType = VisionIconType.HOME,
            onClick = onHomeClick,
            accessibilityLabel = "Return to Home screen"
        )
    }
}

// =============================================================================
// Preserved Reusable Components (Backwards-compatible for untouched screens)
// =============================================================================

/**
 * Legacy screen header retained cleanly for secondary screens not yet redesigned.
 */
@Composable
fun VisionHeader(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "Back to main menu",
    badgeText: String? = null,
    badgeColor: Color = HighContrastYellow,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 80.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(HighContrastCard)
                    .border(2.dp, HighContrastYellow, RoundedCornerShape(10.dp))
                    .clickable(onClick = onBack)
                    .semantics {
                        role = Role.Button
                        contentDescription = backLabel
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    VisionVectorIcon(
                        type = VisionIconType.BACK,
                        tint = HighContrastYellow,
                        size = 16.dp
                    )
                    Text(
                        text = "BACK",
                        color = HighContrastYellow,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = if (onBack != null) 10.dp else 0.dp)
                .semantics(mergeDescendants = true) {
                    heading()
                    contentDescription = if (subtitle != null) "$title. $subtitle" else title
                },
            horizontalAlignment = if (onBack != null) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = HighContrastYellow,
                fontWeight = FontWeight.ExtraBold
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = HighContrastWhite,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        if (badgeText != null) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(badgeColor.copy(alpha = 0.2f))
                    .border(1.dp, badgeColor, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeColor,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }
    }
}

/**
 * Compact, accessible prototype safety notice highlighting white cane / guide dog
 * priority without dominating screen space.
 */
@Composable
fun VisionSafetyBanner(
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, colors.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = "Safety notice: VisionEye is a supplementary assistive tool. It does not replace a white cane or guide dog."
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            VisionVectorIcon(
                type = VisionIconType.SAFETY,
                tint = colors.primaryAction,
                size = 20.dp
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Assistive Aid Notice",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primaryAction
                )
                Text(
                    text = "Supplementary aid to a white cane or guide dog.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.supportingText
                )
            }
        }
    }
}

/**
 * Legacy action card retained for source compatibility; delegates to [VisionModeCard] conventions.
 */
@Composable
fun VisionActionCard(
    title: String,
    subtitle: String,
    iconGlyph: String,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    accessibilityLabel: String = "$title. $subtitle",
    badgeText: String? = null,
    badgeColor: Color = HighContrastWhite,
    badgeTextColor: Color = HighContrastBlack,
    cardContainerColor: Color? = null
) {
    val borderColor = if (isSelected) HighContrastWhite else HighContrastBorder
    val borderWidth = if (isSelected) 3.dp else 1.5.dp
    val container = cardContainerColor ?: if (isSelected) HighContrastSurface else HighContrastCard

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(container)
            .border(borderWidth, borderColor, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (isSelected) {
                    stateDescription = "Active"
                }
                contentDescription = accessibilityLabel
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(accentColor),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = iconGlyph,
                        fontSize = 22.sp,
                        modifier = Modifier.semantics { hideFromAccessibility() }
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = HighContrastWhite,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = HighContrastTextMuted
                    )
                }
            }

            val badgeToDisplay = badgeText ?: if (isSelected) "Active" else null
            if (badgeToDisplay != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeColor)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = badgeToDisplay,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeTextColor,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }
    }
}

/**
 * High-contrast semantic section title.
 */
@Composable
fun VisionSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    color: Color = VisionEyeTheme.colors.primaryAction
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = color,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp)
            .semantics { heading() }
    )
}

/**
 * Accessible button with minimum 48dp+ touch target and high contrast styling.
 */
@Composable
fun VisionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconGlyph: String? = null,
    backgroundColor: Color = HighContrastSurface,
    contentColor: Color = HighContrastWhite,
    borderColor: Color = HighContrastBorder,
    borderWidth: Dp = 1.5.dp,
    minHeight: Dp = 48.dp,
    accessibilityLabel: String = text
) {
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .clip(RoundedCornerShape(10.dp))
            .background(backgroundColor)
            .border(borderWidth, borderColor, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = accessibilityLabel
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (iconGlyph != null) {
                Text(
                    text = iconGlyph,
                    fontSize = 16.sp,
                    color = contentColor,
                    modifier = Modifier.semantics { hideFromAccessibility() }
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
