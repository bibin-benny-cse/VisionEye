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
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.navigation.GpsStatus
import com.bibin.visioneye.navigation.NavigationController
import com.bibin.visioneye.navigation.NavigationGpsDiagnostics
import com.bibin.visioneye.navigation.RouteSearchState
import com.bibin.visioneye.navigation.guidance.GuidanceProgress
import com.bibin.visioneye.navigation.guidance.GuidanceStatus
import com.bibin.visioneye.navigation.routing.Route
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionErrorState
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
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Accessible Outdoor GPS Navigation screen built on [VisionAssistanceScaffold].
 *
 * Keeps destination entry, active turn-by-turn guidance, route summary, and consistent Voice + Home
 * controls prominent while hiding raw coordinate/sensor debug clutter from normal users.
 */
@Composable
fun NavigationGpsScreen(
    navigationController: NavigationController,
    onStopNavigation: () -> Unit,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val diagnostics by navigationController.diagnostics.collectAsState()
    var destinationInput by rememberSaveable { mutableStateOf("") }

    fun stopAndExit() {
        navigationController.deactivate()
        onStopNavigation()
    }

    DisposableEffect(destinationInput, voiceController) {
        if (voiceController != null) {
            voiceController.setScreenContext(VoiceScreenContext.NAVIGATION_GPS)
            voiceController.setDictationConsumer { fieldType, text ->
                if (fieldType == DictationFieldType.NAVIGATION_DESTINATION) {
                    val clean = text.trim()
                    destinationInput = clean
                    VoiceActionResult.Success("Destination set to $clean. Say Start route to calculate walking route.")
                } else {
                    VoiceActionResult.Error("Unsupported field")
                }
            }
            val actions = ScreenVoiceActions.createNavigationGpsActions(
                navigationController = navigationController,
                onStopNavigation = ::stopAndExit,
                getDestinationInput = { destinationInput },
                setDestinationInput = { destinationInput = it },
                onStartRouteSearch = { query -> navigationController.searchDestinationAndRoute(query) },
                onCancelRouteSearch = { navigationController.cancelRouteSearch() }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(VoiceScreenContext.NAVIGATION_GPS)
            voiceController?.setDictationConsumer(null)
        }
    }

    var hasLocationPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        hasLocationPermission = granted
        navigationController.onPermissionResult(granted)
    }

    BackHandler {
        stopAndExit()
    }

    DisposableEffect(lifecycleOwner) {
        navigationController.activate()
        onDispose {
            navigationController.deactivate()
        }
    }

    val colors = VisionEyeTheme.colors

    VisionAssistanceScaffold(
        title = "GPS Navigation",
        subtitle = "Outdoor walking directions",
        onBack = ::stopAndExit,
        backLabel = "Back to Home",
        modifier = modifier,
        bottomContent = {
            VisionHomeAndVoiceBar(
                onHomeClick = ::stopAndExit,
                voiceController = voiceController
            )
        }
    ) {
        if (!hasLocationPermission) {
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
                    Text(
                        text = "Allow location access",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = "VisionEye needs location access to provide walking directions.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.supportingText
                    )
                    VisionPrimaryButton(
                        text = "Allow location access",
                        iconType = VisionIconType.GPS_NAVIGATION,
                        onClick = {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    )
                }
            }
            return@VisionAssistanceScaffold
        }

        // Concise GPS operating status
        GpsStatusBar(diagnostics = diagnostics)

        // Active turn-by-turn guidance when navigating
        if (diagnostics.guidanceProgress.status != GuidanceStatus.IDLE) {
            ActiveGuidanceSection(
                guidance = diagnostics.guidanceProgress,
                onStopGuidance = { navigationController.stopGuidance() }
            )
        }

        // Destination entry and route search
        DestinationEntrySection(
            diagnostics = diagnostics,
            destinationInput = destinationInput,
            onDestinationInputChange = { destinationInput = it },
            onSearchDestination = { query -> navigationController.searchDestinationAndRoute(query) },
            onCancelSearch = { navigationController.cancelRouteSearch() }
        )

        // Route summary when available
        diagnostics.currentRoute?.let { route ->
            RouteSummarySection(route = route)
        }

        Text(
            text = "Supplementary walking aid — continue using a white cane or guide dog.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.supportingText
        )
    }
}

@Composable
private fun GpsStatusBar(diagnostics: NavigationGpsDiagnostics) {
    val (statusText, severity) = when (diagnostics.status) {
        GpsStatus.ACTIVE -> {
            val acc = diagnostics.locationFix?.accuracyMeters?.toInt()
            val detail = if (acc != null) "GPS ready (±${acc}m)" else "GPS ready"
            detail to VisionStatusSeverity.SUCCESS
        }
        GpsStatus.ACQUIRING -> "Finding GPS signal" to VisionStatusSeverity.WARNING
        GpsStatus.PERMISSION_DENIED -> "Location permission denied" to VisionStatusSeverity.ERROR
        GpsStatus.UNAVAILABLE -> "GPS unavailable" to VisionStatusSeverity.ERROR
    }

    VisionStatusIndicator(
        text = statusText,
        severity = severity,
        iconType = VisionIconType.GPS_NAVIGATION
    )
}

@Composable
private fun DestinationEntrySection(
    diagnostics: NavigationGpsDiagnostics,
    destinationInput: String,
    onDestinationInputChange: (String) -> Unit,
    onSearchDestination: (String) -> Unit,
    onCancelSearch: () -> Unit
) {
    val colors = VisionEyeTheme.colors
    val isSearching = diagnostics.routeState == RouteSearchState.GEOCODING ||
        diagnostics.routeState == RouteSearchState.ROUTE_LOADING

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
            Text(
                text = "Where do you want to go?",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            OutlinedTextField(
                value = destinationInput,
                onValueChange = onDestinationInputChange,
                label = { Text("Destination", color = colors.primaryAction) },
                placeholder = { Text("Enter street or place name", color = colors.supportingText) },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium.copy(
                    color = colors.primaryText,
                    fontWeight = FontWeight.Bold
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = colors.primaryText,
                    unfocusedTextColor = colors.primaryText,
                    focusedBorderColor = colors.primaryAction,
                    unfocusedBorderColor = colors.border,
                    cursorColor = colors.primaryAction,
                    focusedContainerColor = colors.background,
                    unfocusedContainerColor = colors.background
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 60.dp)
                    .semantics { contentDescription = "Destination" }
            )

            VisionPrimaryButton(
                text = if (isSearching) "Searching..." else "Start route",
                iconType = VisionIconType.GPS_NAVIGATION,
                enabled = destinationInput.isNotBlank() && !isSearching,
                accessibilityLabel = if (destinationInput.isBlank()) {
                    "Start route disabled. Enter a destination first."
                } else {
                    "Start walking route to ${destinationInput.trim()}"
                },
                onClick = { onSearchDestination(destinationInput) }
            )

            if (isSearching || diagnostics.currentRoute != null || destinationInput.isNotBlank()) {
                VisionSecondaryButton(
                    text = "Clear route",
                    iconType = VisionIconType.RETRY,
                    onClick = {
                        onDestinationInputChange("")
                        onCancelSearch()
                    }
                )
            }

            if (diagnostics.routeState == RouteSearchState.GEOCODING) {
                VisionStatusIndicator(
                    text = "Finding destination...",
                    severity = VisionStatusSeverity.WARNING,
                    announceChanges = true
                )
            } else if (diagnostics.routeState == RouteSearchState.ROUTE_LOADING) {
                VisionStatusIndicator(
                    text = "Calculating walking route...",
                    severity = VisionStatusSeverity.WARNING,
                    announceChanges = true
                )
            }

            if (diagnostics.routeState == RouteSearchState.GEOCODING_FAILED ||
                diagnostics.routeState == RouteSearchState.ROUTE_FAILED
            ) {
                VisionErrorState(
                    title = "Route unavailable",
                    message = diagnostics.routeErrorMessage ?: "Unable to calculate walking route.",
                    retryLabel = "Try again",
                    onRetry = {
                        if (destinationInput.isNotBlank()) {
                            onSearchDestination(destinationInput)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ActiveGuidanceSection(
    guidance: GuidanceProgress,
    onStopGuidance: () -> Unit
) {
    val colors = VisionEyeTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surfaceElevated,
        border = BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.primaryAction)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = guidance.currentInstruction.ifBlank { "Follow route" },
                style = MaterialTheme.typography.headlineMedium,
                color = colors.primaryText,
                modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Polite
                }
            )
            Text(
                text = "Next turn: ${formatGuidanceDistance(guidance.distanceToNextManeuver)} • Remaining: ${formatGuidanceDistance(guidance.remainingRouteDistance)}",
                style = MaterialTheme.typography.bodyLarge,
                color = colors.supportingText
            )
            Text(
                text = "Step ${guidance.currentStepIndex + 1} of ${guidance.totalSteps}",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.primaryAction
            )

            VisionSecondaryButton(
                text = "Stop guidance",
                containerColor = colors.emergencyContainer,
                contentColor = colors.onEmergencyContainer,
                borderColor = colors.emergencyAccent,
                onClick = onStopGuidance
            )
        }
    }
}

@Composable
private fun RouteSummarySection(route: Route) {
    val colors = VisionEyeTheme.colors
    val formattedDistance = if (route.totalDistanceMeters >= 1000.0) {
        String.format(Locale.US, "%.1f km", route.totalDistanceMeters / 1000.0)
    } else {
        "${route.totalDistanceMeters.toInt()} meters"
    }
    val totalMins = (route.totalDurationSeconds / 60.0).roundToInt()
    val formattedDuration = if (totalMins >= 60) {
        val hrs = totalMins / 60
        val rem = totalMins % 60
        if (rem > 0) "$hrs hr $rem min" else "$hrs hr"
    } else if (totalMins > 0) {
        "$totalMins min"
    } else {
        "Under 1 min"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Route ready",
                style = MaterialTheme.typography.titleMedium,
                color = colors.successAccent,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                text = route.destination,
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$formattedDistance • $formattedDuration • ${route.steps.size} steps",
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.supportingText
                )
            }
        }
    }
}

private fun formatGuidanceDistance(meters: Double): String {
    return if (meters >= 1000.0) {
        String.format(Locale.US, "%.1f km", meters / 1000.0)
    } else {
        "${meters.toInt()} m"
    }
}
