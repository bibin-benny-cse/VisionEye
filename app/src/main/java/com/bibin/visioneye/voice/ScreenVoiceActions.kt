package com.bibin.visioneye.voice

import android.os.SystemClock
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyDenomination
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.emergency.EmergencyContact
import com.bibin.visioneye.emergency.EmergencyController
import com.bibin.visioneye.fusion.decision.AlertMessageFormatter
import com.bibin.visioneye.navigation.GpsStatus
import com.bibin.visioneye.navigation.NavigationController
import com.bibin.visioneye.navigation.guidance.GuidanceStatus
import com.bibin.visioneye.people.PeopleRepository
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.people.SavedPerson
import com.bibin.visioneye.path.PathAssistanceState
import com.bibin.visioneye.read.ReadState
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Factory and registrar mapping exact visible UI labels to canonical voice commands
 * across all VisionEye screens.
 *
 * Core rule: The canonical spoken phrase matches the exact visible label in the UI.
 */
object ScreenVoiceActions {

    // =========================================================================
    // 1. MAIN SCREEN DASHBOARD
    // =========================================================================

    fun createMainScreenActions(
        onStartCamera: () -> Unit,
        onStartPathAssistance: () -> Unit = {},
        onStartReadMode: () -> Unit,
        onStartCurrencyMode: () -> Unit,
        onStartPeopleMode: () -> Unit,
        onSavePerson: () -> Unit,
        onManagePeople: () -> Unit,
        onStartNavigation: () -> Unit,
        onOpenSos: () -> Unit
    ): List<VoiceAction> {
        return listOf(
            VoiceAction(
                id = "main_navigate",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "NAVIGATE",
                canonicalCommand = "Navigate",
                aliases = listOf("Navigate mode", "Start navigate", "Obstacle detection", "Start obstacle detection"),
                description = "Open camera-based obstacle detection",
                onExecute = {
                    onStartCamera()
                    VoiceActionResult.Success("Opening Navigate mode. Starting visual assistance.")
                }
            ),
            VoiceAction(
                id = "main_path_assistance",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "WALKABLE PATH ASSISTANCE",
                canonicalCommand = "Walkable path assistance",
                aliases = listOf("Walkable path", "Walkable path mode", "Path assistance", "Sidewalk mode"),
                description = "Open walkable path semantic segmentation assistance",
                onExecute = {
                    onStartPathAssistance()
                    VoiceActionResult.Success("Opening Walkable Path Assistance. Starting visual assistance.")
                }
            ),
            VoiceAction(
                id = "main_read_text",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "READ TEXT",
                canonicalCommand = "Read text",
                aliases = listOf("Read", "Read mode", "Scan document"),
                description = "Open document-reading mode",
                onExecute = {
                    onStartReadMode()
                    VoiceActionResult.Success("Opening Read text mode. Align documents in camera view.")
                }
            ),
            VoiceAction(
                id = "main_scan_currency",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "SCAN CURRENCY",
                canonicalCommand = "Scan currency",
                aliases = listOf("Currency", "Currency mode", "Scan rupee", "Identify money", "Identify currency"),
                description = "Open banknote-recognition mode",
                onExecute = {
                    onStartCurrencyMode()
                    VoiceActionResult.Success("Opening Scan currency mode. Hold banknote in camera view.")
                }
            ),
            VoiceAction(
                id = "main_recognize_people",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "RECOGNIZE PEOPLE",
                canonicalCommand = "Recognize people",
                aliases = listOf("People", "People mode", "Who is this"),
                description = "Open saved-person identification mode",
                onExecute = {
                    onStartPeopleMode()
                    VoiceActionResult.Success("Opening Recognize people mode. Scanning for registered faces.")
                }
            ),
            VoiceAction(
                id = "main_save_person",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "SAVE PERSON",
                canonicalCommand = "Save person",
                aliases = listOf("Enroll person", "Enroll new person", "Add person"),
                description = "Open face enrollment flow",
                onExecute = {
                    onSavePerson()
                    VoiceActionResult.Success("Opening face enrollment flow.")
                }
            ),
            VoiceAction(
                id = "main_manage_people",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "MANAGE PEOPLE",
                canonicalCommand = "Manage people",
                aliases = listOf("Saved people", "People directory", "Face directory"),
                description = "Open saved-person management",
                onExecute = {
                    onManagePeople()
                    VoiceActionResult.Success("Opening saved people directory.")
                }
            ),
            VoiceAction(
                id = "main_outdoor_gps",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "OUTDOOR GPS NAVIGATION",
                canonicalCommand = "Outdoor GPS navigation",
                aliases = listOf("Navigation", "GPS navigation", "Start navigation", "Outdoor navigation"),
                description = "Open GPS wayfinding",
                onExecute = {
                    onStartNavigation()
                    VoiceActionResult.Success("Opening Outdoor GPS navigation.")
                }
            ),
            VoiceAction(
                id = "main_emergency_sos",
                screenContext = VoiceScreenContext.MAIN_DASHBOARD,
                visibleLabel = "EMERGENCY SOS",
                canonicalCommand = "Emergency SOS",
                aliases = listOf("Emergency", "SOS", "Open SOS"),
                description = "Open the emergency screen only",
                onExecute = {
                    // Critical safety requirement: Opens screen ONLY without dispatching
                    onOpenSos()
                    VoiceActionResult.Success("Opening Emergency SOS screen. Emergency has not been dispatched.")
                }
            )
        )
    }

    // =========================================================================
    // 2. CAMERA ASSISTANCE SCREEN (NAVIGATE, CURRENCY, PEOPLE, READ)
    // =========================================================================

    fun createCameraAssistanceActions(
        currentMode: VisionMode,
        cameraController: CameraController,
        onStopCamera: () -> Unit,
        getShowDebugOverlay: () -> Boolean,
        onToggleOverlay: () -> Unit,
        onSwitchMode: ((VisionMode) -> Unit)? = null,
        onStopSpeaking: (() -> Unit)? = null,
        repeatMaxAgeMs: Long = 5000L,
        monotonicClock: () -> Long = { safeMonotonicUptimeMs() }
    ): List<VoiceAction> {
        val screenContext = when (currentMode) {
            VisionMode.NAVIGATE -> VoiceScreenContext.CAMERA_NAVIGATE
            VisionMode.PATH_ASSISTANCE -> VoiceScreenContext.CAMERA_PATH_ASSISTANCE
            VisionMode.READ -> VoiceScreenContext.CAMERA_READ
            VisionMode.CURRENCY -> VoiceScreenContext.CAMERA_CURRENCY
            VisionMode.PEOPLE -> VoiceScreenContext.CAMERA_PEOPLE
            else -> VoiceScreenContext.CAMERA_NAVIGATE
        }

        val actions = mutableListOf<VoiceAction>()

        // 1. Universal Stop Camera / Stop obstacle detection / Go home
        actions.add(
            VoiceAction(
                id = "camera_stop",
                screenContext = screenContext,
                visibleLabel = "STOP CAMERA",
                canonicalCommand = "Stop camera",
                aliases = when (currentMode) {
                    VisionMode.NAVIGATE -> listOf("Stop", "Exit camera", "Close camera", "Back", "Stop obstacle detection", "Go home", "Return home", "Home")
                    VisionMode.PATH_ASSISTANCE -> listOf("Stop", "Exit camera", "Close camera", "Back", "Stop path assistance", "Go home", "Return home", "Home")
                    else -> listOf("Stop", "Exit camera", "Close camera", "Back", "Go home", "Return home", "Home")
                },
                description = "Stop camera assistance and return to mode selection",
                onExecute = {
                    cameraController.stopCamera()
                    onStopCamera()
                    VoiceActionResult.Success("Camera stopped. Returning to dashboard.")
                }
            )
        )

        // 2. Mode-specific controls
        when (currentMode) {
            VisionMode.NAVIGATE -> {
                actions.add(
                    VoiceAction(
                        id = "camera_boxes_toggle",
                        screenContext = screenContext,
                        visibleLabel = if (getShowDebugOverlay()) "BOXES: ON" else "BOXES: OFF",
                        canonicalCommand = if (getShowDebugOverlay()) "Boxes off" else "Boxes on",
                        aliases = listOf("Toggle boxes", "Boxes on", "Boxes off", "Bounding boxes"),
                        description = "Toggle detection bounding boxes on display",
                        onExecute = {
                            onToggleOverlay()
                            val newState = if (getShowDebugOverlay()) "on" else "off"
                            VoiceActionResult.Success("Bounding boxes turned $newState.")
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_navigate_start",
                        screenContext = screenContext,
                        visibleLabel = "START OBSTACLE DETECTION",
                        canonicalCommand = "Start obstacle detection",
                        aliases = listOf("Start detection", "Resume detection", "Restart obstacle detection"),
                        description = "Ensure obstacle detection camera assistance is running",
                        onExecute = {
                            val cameraState = cameraController.state.value
                            if (cameraState is CameraState.Idle || cameraState is CameraState.Paused || cameraState is CameraState.Error) {
                                cameraController.startCamera()
                                VoiceActionResult.Success("Starting visual assistance.")
                            } else {
                                val statusMsg = buildNavigateStatusMessage(
                                    cameraState = cameraState,
                                    yolo = cameraController.yoloState.value,
                                    diagnostics = cameraController.diagnostics.value,
                                    monotonicNowMs = monotonicClock(),
                                    maxFrameAgeMs = repeatMaxAgeMs
                                )
                                VoiceActionResult.Success(statusMsg)
                            }
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_navigate_status",
                        screenContext = screenContext,
                        visibleLabel = "NAVIGATE",
                        canonicalCommand = "Navigate",
                        aliases = listOf(
                            "Status",
                            "Obstacle status",
                            "What is ahead",
                            "What is ahead?",
                            "What's ahead",
                            "What's ahead?",
                            "What is in front",
                            "Scan ahead"
                        ),
                        description = "Report current obstacle detection readiness and visible obstacles",
                        onExecute = {
                            val msg = buildNavigateStatusMessage(
                                cameraState = cameraController.state.value,
                                yolo = cameraController.yoloState.value,
                                diagnostics = cameraController.diagnostics.value,
                                monotonicNowMs = monotonicClock(),
                                maxFrameAgeMs = repeatMaxAgeMs
                            )
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_navigate_repeat",
                        screenContext = screenContext,
                        visibleLabel = "REPEAT",
                        canonicalCommand = "Repeat",
                        aliases = listOf("Repeat alert", "Repeat last alert", "Say again"),
                        description = "Repeat the latest current obstacle announcement if still valid",
                        onExecute = {
                            val cameraState = cameraController.state.value
                            val yolo = cameraController.yoloState.value
                            val diagnostics = cameraController.diagnostics.value
                            val nowMs = monotonicClock()

                            val freshStatus = buildNavigateStatusMessage(
                                cameraState = cameraState,
                                yolo = yolo,
                                diagnostics = diagnostics,
                                monotonicNowMs = nowMs,
                                maxFrameAgeMs = repeatMaxAgeMs
                            )

                            val isReadyAndFresh = cameraState is CameraState.Streaming &&
                                yolo.isReady &&
                                !yolo.isInitializing &&
                                !yolo.isFrameStale &&
                                (yolo.lastValidFrameTimestampMs == 0L || (nowMs - yolo.lastValidFrameTimestampMs) <= repeatMaxAgeMs)

                            val ann = yolo.announcementDiagnostics
                            val candidateRepeat = ann.lastCompletedMessage ?: ann.activeAlertMessage
                            val activeTrackIds = yolo.trackingDiagnostics.activeTrackIds.toSet()
                            val hasActiveTrack = ann.associatedTrackIds.isNotEmpty() &&
                                ann.associatedTrackIds.any { activeTrackIds.contains(it) } &&
                                yolo.relevantObstacles.any { obs -> obs.groupedTrackIds.any { ann.associatedTrackIds.contains(it) } }
                            val isAgeValid = ann.lastAnnouncementAgeMs == null || ann.lastAnnouncementAgeMs <= repeatMaxAgeMs

                            val msg = if (isReadyAndFresh && candidateRepeat != null && hasActiveTrack && isAgeValid) {
                                candidateRepeat
                            } else if (candidateRepeat != null) {
                                "Previous warning is no longer current. $freshStatus"
                            } else {
                                freshStatus
                            }
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_stop_speaking",
                        screenContext = screenContext,
                        visibleLabel = "STOP SPEAKING",
                        canonicalCommand = "Stop speaking",
                        aliases = listOf("Stop speech", "Be quiet", "Silence", "Quiet"),
                        description = "Stop current non-emergency obstacle speech output",
                        onExecute = {
                            onStopSpeaking?.invoke()
                            VoiceActionResult.HandledSilently
                        }
                    )
                )
                if (onSwitchMode != null) {
                    actions.add(
                        VoiceAction(
                            id = "camera_switch_read",
                            screenContext = screenContext,
                            visibleLabel = "READ MODE",
                            canonicalCommand = "Read mode",
                            aliases = listOf("Switch to read", "Read text"),
                            description = "Switch from obstacle detection to document reading mode",
                            onExecute = {
                                onSwitchMode(VisionMode.READ)
                                VoiceActionResult.Success("Switching to Read mode.")
                            }
                        )
                    )
                    actions.add(
                        VoiceAction(
                            id = "camera_switch_currency",
                            screenContext = screenContext,
                            visibleLabel = "CURRENCY MODE",
                            canonicalCommand = "Currency mode",
                            aliases = listOf("Switch to currency", "Scan currency"),
                            description = "Switch from obstacle detection to currency recognition mode",
                            onExecute = {
                                onSwitchMode(VisionMode.CURRENCY)
                                VoiceActionResult.Success("Switching to Currency mode.")
                            }
                        )
                    )
                    actions.add(
                        VoiceAction(
                            id = "camera_switch_people",
                            screenContext = screenContext,
                            visibleLabel = "PEOPLE MODE",
                            canonicalCommand = "People mode",
                            aliases = listOf("Switch to people", "Recognize people"),
                            description = "Switch from obstacle detection to face recognition mode",
                            onExecute = {
                                onSwitchMode(VisionMode.PEOPLE)
                                VoiceActionResult.Success("Switching to People mode.")
                            }
                        )
                    )
                    actions.add(
                        VoiceAction(
                            id = "camera_switch_path",
                            screenContext = screenContext,
                            visibleLabel = "WALKABLE PATH MODE",
                            canonicalCommand = "Walkable path mode",
                            aliases = listOf("Path assistance", "Walkable path", "Switch to path assistance"),
                            description = "Switch from obstacle detection to walkable path segmentation mode",
                            onExecute = {
                                onSwitchMode(VisionMode.PATH_ASSISTANCE)
                                VoiceActionResult.Success("Switching to Walkable path mode.")
                            }
                        )
                    )
                }
            }

            VisionMode.PATH_ASSISTANCE -> {
                actions.add(
                    VoiceAction(
                        id = "camera_boxes_toggle",
                        screenContext = screenContext,
                        visibleLabel = if (getShowDebugOverlay()) "MASK: ON" else "MASK: OFF",
                        canonicalCommand = if (getShowDebugOverlay()) "Mask off" else "Mask on",
                        aliases = listOf("Toggle mask", "Mask on", "Mask off", "Show mask", "Hide mask"),
                        description = "Toggle floor, sidewalk, and road segmentation mask overlay",
                        onExecute = {
                            onToggleOverlay()
                            val newState = if (getShowDebugOverlay()) "on" else "off"
                            VoiceActionResult.Success("Segmentation mask turned $newState.")
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_path_status",
                        screenContext = screenContext,
                        visibleLabel = "STATUS",
                        canonicalCommand = "Status",
                        aliases = listOf("Path status", "Path assistance", "Walkable path mode", "Walkable path", "What is ahead", "What's ahead", "Scan path"),
                        description = "Report current floor, sidewalk, or road status",
                        onExecute = {
                            val msg = buildPathStatusMessage(
                                cameraState = cameraController.state.value,
                                pathState = cameraController.pathState.value,
                                monotonicNowMs = monotonicClock(),
                                maxFrameAgeMs = repeatMaxAgeMs
                            )
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_path_repeat",
                        screenContext = screenContext,
                        visibleLabel = "REPEAT",
                        canonicalCommand = "Repeat",
                        aliases = listOf("Repeat alert", "Say again"),
                        description = "Repeat the latest current walkable path announcement if still valid",
                        onExecute = {
                            val cam = cameraController.state.value
                            val path = cameraController.pathState.value
                            val nowMs = monotonicClock()
                            val recentAnn = path.lastSpokenAnnouncement
                            val ageValid = path.lastSpokenTimestampMs > 0L && (nowMs - path.lastSpokenTimestampMs) <= repeatMaxAgeMs
                            val msg = if (cam is CameraState.Streaming && path.isReady && !path.isInitializing && recentAnn != null && ageValid) {
                                recentAnn
                            } else {
                                buildPathStatusMessage(
                                    cameraState = cam,
                                    pathState = path,
                                    monotonicNowMs = nowMs,
                                    maxFrameAgeMs = repeatMaxAgeMs
                                )
                            }
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_stop_speaking",
                        screenContext = screenContext,
                        visibleLabel = "STOP SPEAKING",
                        canonicalCommand = "Stop speaking",
                        aliases = listOf("Stop speech", "Be quiet", "Silence", "Quiet"),
                        description = "Stop current non-emergency speech output",
                        onExecute = {
                            onStopSpeaking?.invoke()
                            VoiceActionResult.HandledSilently
                        }
                    )
                )
                if (onSwitchMode != null) {
                    actions.add(
                        VoiceAction(
                            id = "camera_switch_navigate",
                            screenContext = screenContext,
                            visibleLabel = "NAVIGATE MODE",
                            canonicalCommand = "Navigate mode",
                            aliases = listOf("Obstacle detection", "Switch to navigate"),
                            description = "Switch to object detection mode",
                            onExecute = {
                                onSwitchMode(VisionMode.NAVIGATE)
                                VoiceActionResult.Success("Switching to Navigate mode.")
                            }
                        )
                    )
                }
            }

            VisionMode.CURRENCY -> {
                actions.add(
                    VoiceAction(
                        id = "currency_query_note",
                        screenContext = screenContext,
                        visibleLabel = "CURRENCY",
                        canonicalCommand = "What note is this?",
                        aliases = listOf("What note is this", "What note", "Which note", "Check currency", "Currency"),
                        description = "Identify banknote currently visible in camera view",
                        onExecute = {
                            val msg = buildCurrencyQueryMessage(
                                cameraState = cameraController.state.value,
                                state = cameraController.currencyState.value,
                                monotonicNowMs = monotonicClock(),
                                maxAgeMs = repeatMaxAgeMs
                            )
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "currency_repeat_denomination",
                        screenContext = screenContext,
                        visibleLabel = "REPEAT",
                        canonicalCommand = "Repeat",
                        aliases = listOf("Repeat denomination", "Repeat last denomination", "Repeat the last denomination", "Repeat note", "Say again"),
                        description = "Repeat the currently visible currency denomination",
                        onExecute = {
                            val cameraState = cameraController.state.value
                            val state = cameraController.currencyState.value
                            val nowMs = monotonicClock()
                            val msg = if (isCurrencyDetectionFresh(cameraState, state, nowMs, repeatMaxAgeMs) &&
                                state.isConfirmed &&
                                state.confirmedDenominations.isNotEmpty()
                            ) {
                                CurrencyDenomination.formatSpokenAnnouncement(state.confirmedDenominations)
                            } else if (cameraState !is CameraState.Streaming || !state.isReady) {
                                buildCurrencyQueryMessage(cameraState, state, nowMs, repeatMaxAgeMs)
                            } else {
                                "No Indian banknote is currently confirmed in view."
                            }
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "currency_status",
                        screenContext = screenContext,
                        visibleLabel = "STATUS",
                        canonicalCommand = "Status",
                        aliases = listOf("Currency status", "What is the status", "Current status"),
                        description = "Report current currency recognition status",
                        onExecute = {
                            val msg = buildCurrencyStatusMessage(
                                cameraState = cameraController.state.value,
                                state = cameraController.currencyState.value,
                                monotonicNowMs = monotonicClock(),
                                maxAgeMs = repeatMaxAgeMs
                            )
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "camera_stop_speaking",
                        screenContext = screenContext,
                        visibleLabel = "STOP SPEAKING",
                        canonicalCommand = "Stop speaking",
                        aliases = listOf("Stop speech", "Be quiet", "Silence", "Quiet"),
                        description = "Stop current currency speech output",
                        onExecute = {
                            onStopSpeaking?.invoke()
                            VoiceActionResult.HandledSilently
                        }
                    )
                )
            }

            VisionMode.PEOPLE -> {
                actions.add(
                    VoiceAction(
                        id = "people_query_who",
                        screenContext = screenContext,
                        visibleLabel = "PEOPLE",
                        canonicalCommand = "Who is this?",
                        aliases = listOf("Who is this", "Who is that", "Recognize", "People"),
                        description = "Identify person in camera view against saved profiles",
                        onExecute = {
                            val state = cameraController.peopleState.value
                            val msg = if (state.isConfirmed) {
                                when {
                                    state.recognizedNames.isNotEmpty() ->
                                        "${PeopleState.formatNames(state.recognizedNames)} recognized ahead in camera view."
                                    state.hasUnknownPerson ->
                                        "Unknown person detected ahead in camera view."
                                    else -> "1 person confirmed ahead."
                                }
                            } else {
                                state.statusMessage
                            }
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "people_boxes_toggle",
                        screenContext = screenContext,
                        visibleLabel = if (getShowDebugOverlay()) "BOXES: ON" else "BOXES: OFF",
                        canonicalCommand = if (getShowDebugOverlay()) "Boxes off" else "Boxes on",
                        aliases = listOf("Toggle boxes", "Boxes on", "Boxes off"),
                        description = "Toggle face detection bounding boxes",
                        onExecute = {
                            onToggleOverlay()
                            val newState = if (getShowDebugOverlay()) "on" else "off"
                            VoiceActionResult.Success("Face bounding boxes turned $newState.")
                        }
                    )
                )
            }

            VisionMode.READ -> {
                actions.add(
                    VoiceAction(
                        id = "read_capture_page",
                        screenContext = screenContext,
                        visibleLabel = "CAPTURE PAGE NOW",
                        canonicalCommand = "Capture page",
                        aliases = listOf("Read text", "Capture page now", "Capture now", "Take picture", "Read page"),
                        description = "Trigger immediate capture for printed-text OCR reading",
                        isAvailable = {
                            val state = cameraController.readState.value
                            state !is ReadState.Capturing && state !is ReadState.ProcessingOcr
                        },
                        onExecute = {
                            val state = cameraController.readState.value
                            if (state is ReadState.Capturing || state is ReadState.ProcessingOcr) {
                                VoiceActionResult.Error("Document OCR is currently processing. Please wait.")
                            } else {
                                cameraController.capturePageNow()
                                VoiceActionResult.Success("Capturing page. Hold still.")
                            }
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "read_scan_another",
                        screenContext = screenContext,
                        visibleLabel = "SCAN ANOTHER DOCUMENT",
                        canonicalCommand = "Scan again",
                        aliases = listOf("Scan another document", "Scan another page", "Another document", "Retry", "Retry scan", "Retry scanning"),
                        description = "Reset and scan another printed page, label, or sign",
                        isAvailable = {
                            val state = cameraController.readState.value
                            state !is ReadState.Capturing && state !is ReadState.ProcessingOcr
                        },
                        onExecute = {
                            cameraController.scanAgain()
                            VoiceActionResult.Success("Ready to scan another document.")
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "read_repeat_text",
                        screenContext = screenContext,
                        visibleLabel = "REPEAT TEXT",
                        canonicalCommand = "Repeat text",
                        aliases = listOf("Repeat", "Read again", "Repeat reading"),
                        description = "Replay the captured document text aloud",
                        onExecute = {
                            val state = cameraController.readState.value
                            when (state) {
                                is ReadState.Capturing, is ReadState.ProcessingOcr ->
                                    VoiceActionResult.Error("Document OCR is processing. Please wait.")
                                is ReadState.Reading, is ReadState.Completed -> {
                                    if (cameraController.repeatReadText()) {
                                        VoiceActionResult.HandledSilently
                                    } else if (state is ReadState.Completed && state.fullText.isNotBlank()) {
                                        VoiceActionResult.Success(state.fullText)
                                    } else {
                                        VoiceActionResult.Success("No captured text to repeat.")
                                    }
                                }
                                is ReadState.Error -> VoiceActionResult.Success(state.message)
                                else -> {
                                    if (cameraController.repeatReadText()) {
                                        VoiceActionResult.HandledSilently
                                    } else {
                                        VoiceActionResult.Success("No captured text to repeat.")
                                    }
                                }
                            }
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "read_stop_reading",
                        screenContext = screenContext,
                        visibleLabel = "STOP READING",
                        canonicalCommand = "Stop reading",
                        aliases = listOf("Stop speaking", "Stop speech", "Be quiet", "Quiet", "Silence"),
                        description = "Stop reading the current document without leaving Read mode",
                        onExecute = {
                            cameraController.stopReading()
                            onStopSpeaking?.invoke()
                            VoiceActionResult.HandledSilently
                        }
                    )
                )
                actions.add(
                    VoiceAction(
                        id = "read_status",
                        screenContext = screenContext,
                        visibleLabel = "STATUS",
                        canonicalCommand = "Status",
                        aliases = listOf("Read status", "What is the status", "Current status"),
                        description = "Report current Read Text mode status",
                        onExecute = {
                            val msg = when (val state = cameraController.readState.value) {
                                is ReadState.Searching -> "Searching for printed text in camera view."
                                is ReadState.PageDetected -> "Page in view. Hold steady or say Capture page."
                                is ReadState.PageBoundaryNotDetected -> state.message
                                is ReadState.Capturing -> "Capturing image."
                                is ReadState.ProcessingOcr -> "Processing printed text. Please wait."
                                is ReadState.Reading -> "Reading aloud, part ${state.chunkIndex + 1} of ${state.totalChunks}."
                                is ReadState.Completed -> "Finished reading captured text. Say Repeat text or Scan again."
                                is ReadState.Error -> state.message
                            }
                            VoiceActionResult.Success(msg)
                        }
                    )
                )
            }

            else -> {}
        }

        return actions
    }

    // =========================================================================
    // 3. OUTDOOR GPS NAVIGATION SCREEN
    // =========================================================================

    fun createNavigationGpsActions(
        navigationController: NavigationController,
        onStopNavigation: () -> Unit,
        getDestinationInput: () -> String,
        setDestinationInput: (String) -> Unit,
        onStartRouteSearch: (String) -> Unit,
        onCancelRouteSearch: () -> Unit
    ): List<VoiceAction> {
        val screenContext = VoiceScreenContext.NAVIGATION_GPS
        val actions = mutableListOf<VoiceAction>()

        // 1. Back button
        actions.add(
            VoiceAction(
                id = "nav_back",
                screenContext = screenContext,
                visibleLabel = "BACK",
                canonicalCommand = "Back",
                aliases = listOf("Go back", "Return"),
                description = "Exit outdoor navigation and return to dashboard",
                onExecute = {
                    navigationController.deactivate()
                    onStopNavigation()
                    VoiceActionResult.Success("Exiting navigation. Returning to dashboard.")
                }
            )
        )

        // 2. Destination Dictation Field
        actions.add(
            VoiceAction(
                id = "nav_enter_destination",
                screenContext = screenContext,
                visibleLabel = "Enter destination",
                canonicalCommand = "Enter destination",
                aliases = listOf("Destination", "Set destination", "Destination field"),
                description = "Select destination field and dictate place name",
                isDictation = true,
                onExecute = {
                    VoiceActionResult.StartDictation(
                        prompt = "Destination field ready. Say the place name.",
                        fieldType = DictationFieldType.NAVIGATION_DESTINATION
                    )
                }
            )
        )

        // 3. START / ROUTE button
        actions.add(
            VoiceAction(
                id = "nav_start_route",
                screenContext = screenContext,
                visibleLabel = "START / ROUTE",
                canonicalCommand = "Start route",
                aliases = listOf("Start route", "Route", "Find route", "Calculate route", "Start slash route"),
                description = "Calculate walking route to destination",
                isAvailable = { getDestinationInput().isNotBlank() },
                onExecute = {
                    val dest = getDestinationInput().trim()
                    if (dest.isBlank()) {
                        VoiceActionResult.Error("Please enter a destination name first.")
                    } else {
                        onStartRouteSearch(dest)
                        VoiceActionResult.Success("Searching walking route to $dest.")
                    }
                }
            )
        )

        // 4. CANCEL button
        actions.add(
            VoiceAction(
                id = "nav_cancel_search",
                screenContext = screenContext,
                visibleLabel = "CANCEL",
                canonicalCommand = "Cancel",
                aliases = listOf("Cancel search", "Clear destination"),
                description = "Cancel destination route search and clear input",
                onExecute = {
                    setDestinationInput("")
                    onCancelRouteSearch()
                    VoiceActionResult.Success("Route search cancelled.")
                }
            )
        )

        // 5. STOP NAVIGATION button
        actions.add(
            VoiceAction(
                id = "nav_stop_navigation",
                screenContext = screenContext,
                visibleLabel = "STOP NAVIGATION",
                canonicalCommand = "Stop navigation",
                aliases = listOf("Stop navigation", "Exit navigation", "Halt navigation"),
                description = "Stop outdoor GPS guidance and return to dashboard",
                onExecute = {
                    navigationController.deactivate()
                    onStopNavigation()
                    VoiceActionResult.Success("Navigation stopped.")
                }
            )
        )

        // 6. STOP GUIDANCE button (when guidance is active)
        actions.add(
            VoiceAction(
                id = "nav_stop_guidance",
                screenContext = screenContext,
                visibleLabel = "STOP GUIDANCE",
                canonicalCommand = "Stop guidance",
                aliases = listOf("Stop guidance", "End guidance"),
                description = "Halt turn-by-turn guidance and return to route overview",
                isAvailable = {
                    navigationController.diagnostics.value.guidanceProgress.status != GuidanceStatus.IDLE
                },
                onExecute = {
                    navigationController.stopGuidance()
                    VoiceActionResult.Success("Guidance stopped.")
                }
            )
        )

        // 7. Spoken Information Queries (Telemetry & Cards)
        actions.add(
            VoiceAction(
                id = "nav_query_gps_status",
                screenContext = screenContext,
                visibleLabel = "GPS STATUS",
                canonicalCommand = "Read GPS status",
                aliases = listOf("GPS status", "Check GPS", "GPS signal"),
                description = "Read current GPS acquisition status",
                onExecute = {
                    val diag = navigationController.diagnostics.value
                    val statusText = when (diag.status) {
                        GpsStatus.ACTIVE -> "GPS status is Active with accuracy plus or minus ${diag.locationFix?.accuracyMeters?.toInt() ?: 0} meters."
                        GpsStatus.ACQUIRING -> "GPS status: Acquiring satellite fix. Please wait."
                        GpsStatus.PERMISSION_DENIED -> "GPS status: Location permission denied."
                        GpsStatus.UNAVAILABLE -> "GPS status: Location service unavailable on this device."
                    }
                    VoiceActionResult.Success(statusText)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_telemetry",
                screenContext = screenContext,
                visibleLabel = "COORDINATE TELEMETRY",
                canonicalCommand = "Read coordinate telemetry",
                aliases = listOf("Where am I", "Where am i", "Current coordinates", "Read coordinates", "My location"),
                description = "Read current geographic coordinates and accuracy",
                onExecute = {
                    val fix = navigationController.diagnostics.value.locationFix
                    val msg = if (fix != null) {
                        val lat = String.format(Locale.US, "%.5f", fix.latitude)
                        val lon = String.format(Locale.US, "%.5f", fix.longitude)
                        val acc = fix.accuracyMeters.toInt()
                        "You are at latitude $lat, longitude $lon, with accuracy plus or minus $acc meters."
                    } else {
                        "GPS coordinates acquiring. No satellite fix available yet."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_compass",
                screenContext = screenContext,
                visibleLabel = "COMPASS",
                canonicalCommand = "Read compass",
                aliases = listOf("Compass", "Which way am I facing", "Heading", "Direction"),
                description = "Read current compass heading and cardinal direction",
                onExecute = {
                    val diag = navigationController.diagnostics.value
                    val msg = if (diag.headingDegrees != null && diag.cardinalDirection != null) {
                        "Facing ${diag.cardinalDirection}, heading ${diag.headingDegrees.toInt()} degrees."
                    } else {
                        "Compass sensor is currently initializing."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_instruction",
                screenContext = screenContext,
                visibleLabel = "Current instruction",
                canonicalCommand = "Read current instruction",
                aliases = listOf("Current instruction", "What is my next direction", "Repeat direction", "Next direction", "Read navigation guidance"),
                description = "Read active pedestrian guidance instruction",
                onExecute = {
                    val guidance = navigationController.diagnostics.value.guidanceProgress
                    val msg = if (guidance.status != GuidanceStatus.IDLE && guidance.currentInstruction.isNotBlank()) {
                        val dist = formatDistance(guidance.distanceToNextManeuver)
                        "${guidance.currentInstruction}. Distance: $dist."
                    } else {
                        "No navigation route is currently active."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_distance_maneuver",
                screenContext = screenContext,
                visibleLabel = "Distance to maneuver",
                canonicalCommand = "Read distance to maneuver",
                aliases = listOf("Distance to maneuver", "Distance to next turn", "How far to turn"),
                description = "Read distance to next turn or maneuver",
                onExecute = {
                    val guidance = navigationController.diagnostics.value.guidanceProgress
                    val msg = if (guidance.status != GuidanceStatus.IDLE) {
                        "Distance to next maneuver is ${formatDistance(guidance.distanceToNextManeuver)}."
                    } else {
                        "No navigation guidance is currently active."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_remaining_route",
                screenContext = screenContext,
                visibleLabel = "Remaining route",
                canonicalCommand = "Read remaining route",
                aliases = listOf("Remaining route", "How much distance is remaining", "Distance remaining"),
                description = "Read remaining distance to destination",
                onExecute = {
                    val diag = navigationController.diagnostics.value
                    val guidance = diag.guidanceProgress
                    val route = diag.currentRoute
                    val msg = if (guidance.status != GuidanceStatus.IDLE) {
                        "Remaining route distance is ${formatDistance(guidance.remainingRouteDistance)}."
                    } else if (route != null) {
                        "Total route distance is ${formatDistance(route.totalDistanceMeters)}."
                    } else {
                        "No destination route loaded."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_arrival_time",
                screenContext = screenContext,
                visibleLabel = "Estimated walking time",
                canonicalCommand = "How long until arrival?",
                aliases = listOf("How long until arrival", "Time remaining", "ETA", "Walking time"),
                description = "Read estimated time to destination arrival",
                onExecute = {
                    val route = navigationController.diagnostics.value.currentRoute
                    val msg = if (route != null) {
                        val totalMins = (route.totalDurationSeconds / 60.0).roundToInt()
                        val formattedDuration = if (totalMins >= 60) {
                            val hrs = totalMins / 60
                            val remMins = totalMins % 60
                            if (remMins > 0) "$hrs hours $remMins minutes" else "$hrs hours"
                        } else if (totalMins > 0) {
                            "$totalMins minutes"
                        } else {
                            "less than one minute"
                        }
                        "Estimated walking time is $formattedDuration to ${route.destination}."
                    } else {
                        "No route is currently loaded."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "nav_query_step",
                screenContext = screenContext,
                visibleLabel = "Current step",
                canonicalCommand = "Read current step",
                aliases = listOf("Current step", "Step number", "Which step"),
                description = "Read the current navigation maneuver step number",
                onExecute = {
                    val guidance = navigationController.diagnostics.value.guidanceProgress
                    val msg = if (guidance.status != GuidanceStatus.IDLE) {
                        "Step ${guidance.currentStepIndex + 1} of ${guidance.totalSteps}."
                    } else {
                        "No active guidance steps."
                    }
                    VoiceActionResult.Success(msg)
                }
            )
        )

        return actions
    }

    // =========================================================================
    // 4. MANAGE PEOPLE SCREEN
    // =========================================================================

    fun createManagePeopleActions(
        repository: PeopleRepository?,
        onBack: () -> Unit,
        onAddNewPerson: () -> Unit,
        getPersonToDelete: () -> SavedPerson?,
        setPersonToDelete: (SavedPerson?) -> Unit,
        onConfirmDelete: (SavedPerson) -> Unit
    ): List<VoiceAction> {
        val screenContext = VoiceScreenContext.MANAGE_PEOPLE
        val actions = mutableListOf<VoiceAction>()

        // 1. Back
        actions.add(
            VoiceAction(
                id = "manage_people_back",
                screenContext = screenContext,
                visibleLabel = "BACK",
                canonicalCommand = "Back",
                aliases = listOf("Go back", "Return to main"),
                description = "Back to main menu",
                onExecute = {
                    onBack()
                    VoiceActionResult.Success("Returning to main menu.")
                }
            )
        )

        // 2. Enroll new person
        actions.add(
            VoiceAction(
                id = "manage_people_enroll",
                screenContext = screenContext,
                visibleLabel = "ENROLL NEW PERSON",
                canonicalCommand = "Enroll new person",
                aliases = listOf("Add a person", "Enroll person", "Add person", "Save person"),
                description = "Open camera to capture and save a new face profile",
                onExecute = {
                    onAddNewPerson()
                    VoiceActionResult.Success("Opening face enrollment flow.")
                }
            )
        )

        // 3. Delete confirmation actions (when dialog is active)
        actions.add(
            VoiceAction(
                id = "manage_people_confirm_delete",
                screenContext = screenContext,
                visibleLabel = "DELETE",
                canonicalCommand = "Delete",
                aliases = listOf("Confirm delete", "Confirm"),
                description = "Confirm deletion of selected face profile",
                isAvailable = { getPersonToDelete() != null },
                onExecute = {
                    val person = getPersonToDelete()
                    if (person != null) {
                        onConfirmDelete(person)
                        setPersonToDelete(null)
                        VoiceActionResult.Success("Profile for ${person.name} deleted.")
                    } else {
                        VoiceActionResult.Error("No profile selected for deletion.")
                    }
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "manage_people_cancel_delete",
                screenContext = screenContext,
                visibleLabel = "CANCEL",
                canonicalCommand = "Cancel",
                aliases = listOf("Cancel delete", "Dismiss"),
                description = "Cancel profile deletion",
                isAvailable = { getPersonToDelete() != null },
                onExecute = {
                    setPersonToDelete(null)
                    VoiceActionResult.Success("Deletion cancelled.")
                }
            )
        )

        // 4. Dynamic profile deletion commands for currently saved people
        val savedPeople = repository?.getSavedPeople() ?: emptyList()
        for (person in savedPeople) {
            actions.add(
                VoiceAction(
                    id = "delete_person_${person.id}",
                    screenContext = screenContext,
                    visibleLabel = "Delete ${person.name}",
                    canonicalCommand = "Delete profile for ${person.name}",
                    aliases = listOf("Delete ${person.name}", "Remove ${person.name}", "Delete profile for ${person.name}"),
                    description = "Delete profile for ${person.name}",
                    onExecute = {
                        setPersonToDelete(person)
                        VoiceActionResult.Success(
                            "Are you sure you want to delete profile for ${person.name}? Say Delete to confirm, or Cancel."
                        )
                    }
                )
            )
        }

        return actions
    }

    // =========================================================================
    // 5. ENROLL PERSON SCREEN
    // =========================================================================

    fun createEnrollPersonActions(
        isCameraActive: Boolean,
        onCancel: () -> Unit,
        getPersonName: () -> String,
        setPersonName: (String) -> Unit,
        getConsentChecked: () -> Boolean,
        setConsentChecked: (Boolean) -> Unit,
        onStartCapture: () -> Unit,
        isComplete: () -> Boolean,
        onDone: () -> Unit
    ): List<VoiceAction> {
        val screenContext = VoiceScreenContext.ENROLL_PERSON
        val actions = mutableListOf<VoiceAction>()

        if (!isCameraActive) {
            // Step 1: Identity & Consent
            actions.add(
                VoiceAction(
                    id = "enroll_back",
                    screenContext = screenContext,
                    visibleLabel = "BACK",
                    canonicalCommand = "Back",
                    aliases = listOf("Cancel", "Cancel enrollment"),
                    description = "Cancel enrollment and return to menu",
                    onExecute = {
                        onCancel()
                        VoiceActionResult.Success("Enrollment cancelled.")
                    }
                )
            )

            actions.add(
                VoiceAction(
                    id = "enroll_name_field",
                    screenContext = screenContext,
                    visibleLabel = "Person Name",
                    canonicalCommand = "Person name",
                    aliases = listOf("Enter name", "Name field"),
                    description = "Select person name field and begin dictation",
                    isDictation = true,
                    onExecute = {
                        VoiceActionResult.StartDictation(
                            prompt = "Person name field ready. Say the person's name.",
                            fieldType = DictationFieldType.PERSON_NAME
                        )
                    }
                )
            )

            // Visible Consent Control (Core requirement from AGENTS.md & Phase 6)
            actions.add(
                VoiceAction(
                    id = "enroll_consent_action",
                    screenContext = screenContext,
                    visibleLabel = "Consent obtained",
                    canonicalCommand = "Consent obtained",
                    aliases = listOf("I confirm consent", "Confirm consent", "Consent"),
                    description = "Confirm explicit informed consent to enroll this face",
                    onExecute = {
                        val current = getConsentChecked()
                        val updated = !current
                        setConsentChecked(updated)
                        val status = if (updated) "confirmed" else "unconfirmed"
                        VoiceActionResult.Success("Enrollment consent $status.")
                    }
                )
            )

            // Start capture
            actions.add(
                VoiceAction(
                    id = "enroll_start_capture",
                    screenContext = screenContext,
                    visibleLabel = "START FACE CAPTURE",
                    canonicalCommand = "Start capture",
                    aliases = listOf("Start face capture", "Begin capture", "Take photos"),
                    description = "Begin camera-guided face capture",
                    isAvailable = { getPersonName().isNotBlank() && getConsentChecked() },
                    onExecute = {
                        val name = getPersonName().trim()
                        val consent = getConsentChecked()
                        when {
                            name.isBlank() -> {
                                VoiceActionResult.Error("Please enter a person name before starting face capture.")
                            }
                            !consent -> {
                                VoiceActionResult.Error("Explicit consent must be confirmed before enrolling face.")
                            }
                            else -> {
                                onStartCapture()
                                VoiceActionResult.Success("Starting camera face capture for $name.")
                            }
                        }
                    }
                )
            )
        } else {
            // Step 2: Live Camera Capture
            actions.add(
                VoiceAction(
                    id = "enroll_camera_cancel",
                    screenContext = screenContext,
                    visibleLabel = "CANCEL",
                    canonicalCommand = "Cancel",
                    aliases = listOf("Cancel capture", "Stop"),
                    description = "Cancel camera face capture and unbind camera",
                    onExecute = {
                        onCancel()
                        VoiceActionResult.Success("Face capture cancelled.")
                    }
                )
            )

            actions.add(
                VoiceAction(
                    id = "enroll_done",
                    screenContext = screenContext,
                    visibleLabel = "DONE (RETURN TO MAIN)",
                    canonicalCommand = "Done",
                    aliases = listOf("Done return to main", "Finish", "Complete enrollment"),
                    description = "Complete face enrollment and return to main screen",
                    isAvailable = { isComplete() },
                    onExecute = {
                        if (isComplete()) {
                            onDone()
                            VoiceActionResult.Success("Face profile successfully enrolled.")
                        } else {
                            VoiceActionResult.Error("Face capture is still in progress. Please wait for samples.")
                        }
                    }
                )
            )
        }

        return actions
    }

    // =========================================================================
    // 6. EMERGENCY SOS SCREEN
    // =========================================================================

    fun createSosActions(
        emergencyController: EmergencyController,
        onExitSos: () -> Unit,
        getIsEditingContact: () -> Boolean,
        setIsEditingContact: (Boolean) -> Unit,
        getContactNameInput: () -> String,
        setContactNameInput: (String) -> Unit,
        getContactPhoneInput: () -> String,
        setContactPhoneInput: (String) -> Unit,
        onSaveContact: () -> Unit
    ): List<VoiceAction> {
        val screenContext = VoiceScreenContext.SOS_EMERGENCY
        val actions = mutableListOf<VoiceAction>()

        // 1. Return to Main Menu / Back
        actions.add(
            VoiceAction(
                id = "sos_back",
                screenContext = screenContext,
                visibleLabel = "RETURN TO MAIN MENU",
                canonicalCommand = "Return to main menu",
                aliases = listOf("Back", "Return to main", "Exit SOS"),
                description = "Return to main menu and exit SOS mode",
                onExecute = {
                    emergencyController.deactivate()
                    onExitSos()
                    VoiceActionResult.Success("Exiting Emergency SOS. Returning to dashboard.")
                }
            )
        )

        // 2. Edit contact
        actions.add(
            VoiceAction(
                id = "sos_edit_contact",
                screenContext = screenContext,
                visibleLabel = "EDIT",
                canonicalCommand = "Edit",
                aliases = listOf("Edit contact", "Change contact"),
                description = "Edit emergency contact information",
                isAvailable = { !getIsEditingContact() },
                onExecute = {
                    setIsEditingContact(true)
                    VoiceActionResult.Success("Editing emergency contact. Say Contact Name or Phone Number.")
                }
            )
        )

        // 3. Contact editing dictation fields
        actions.add(
            VoiceAction(
                id = "sos_field_name",
                screenContext = screenContext,
                visibleLabel = "Contact Name",
                canonicalCommand = "Contact name",
                aliases = listOf("Name", "Edit name"),
                description = "Dictate emergency contact name",
                isAvailable = { getIsEditingContact() },
                isDictation = true,
                onExecute = {
                    VoiceActionResult.StartDictation(
                        prompt = "Contact name field ready. Say contact name.",
                        fieldType = DictationFieldType.EMERGENCY_CONTACT_NAME
                    )
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "sos_field_phone",
                screenContext = screenContext,
                visibleLabel = "Phone Number",
                canonicalCommand = "Phone number",
                aliases = listOf("Phone", "Number", "Mobile"),
                description = "Dictate emergency contact phone number",
                isAvailable = { getIsEditingContact() },
                isDictation = true,
                onExecute = {
                    VoiceActionResult.StartDictation(
                        prompt = "Phone number field ready. Say the phone number digits.",
                        fieldType = DictationFieldType.EMERGENCY_CONTACT_PHONE
                    )
                }
            )
        )

        actions.add(
            VoiceAction(
                id = "sos_save_contact",
                screenContext = screenContext,
                visibleLabel = "SAVE CONTACT",
                canonicalCommand = "Save contact",
                aliases = listOf("Save", "Save changes"),
                description = "Validate and save emergency contact",
                isAvailable = { getIsEditingContact() },
                onExecute = {
                    val name = getContactNameInput().trim()
                    val phone = getContactPhoneInput().trim()
                    if (name.isBlank()) {
                        VoiceActionResult.Error("Please enter a contact name.")
                    } else if (!EmergencyContact.isValidPhoneNumber(phone)) {
                        VoiceActionResult.Error("Please enter a valid phone number with 7 to 15 digits.")
                    } else {
                        onSaveContact()
                        setIsEditingContact(false)
                        VoiceActionResult.Success("Emergency contact saved: $name, $phone.")
                    }
                }
            )
        )

        // 4. TRIGGER SOS button
        actions.add(
            VoiceAction(
                id = "sos_trigger",
                screenContext = screenContext,
                visibleLabel = "TRIGGER SOS",
                canonicalCommand = "Trigger SOS",
                aliases = listOf("Trigger emergency", "Send SOS", "Send emergency"),
                description = "Initiate emergency assistance countdown",
                isAvailable = { !emergencyController.isTriggered },
                onExecute = {
                    emergencyController.triggerSos()
                    VoiceActionResult.Success("Emergency SOS triggered. Countdown started.")
                }
            )
        )

        // 5. CANCEL SOS button
        actions.add(
            VoiceAction(
                id = "sos_cancel",
                screenContext = screenContext,
                visibleLabel = "CANCEL SOS",
                canonicalCommand = "Cancel SOS",
                aliases = listOf("Cancel", "Abort SOS", "Cancel emergency"),
                description = "Cancel active emergency SOS countdown or dispatch",
                isAvailable = { emergencyController.isTriggered },
                onExecute = {
                    emergencyController.cancelSos()
                    VoiceActionResult.Success("Emergency SOS cancelled.")
                }
            )
        )

        return actions
    }

    private fun formatDistance(meters: Double): String {
        return if (meters >= 1000.0) {
            String.format(Locale.US, "%.1f kilometers", meters / 1000.0)
        } else {
            "${meters.toInt()} meters"
        }
    }

    /**
     * Converts spoken numbers (e.g. "plus nine one nine eight...") into a clean phone number string.
     */
    fun normalizeSpokenPhoneNumber(spoken: String): String {
        val wordDigitMap = mapOf(
            "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
            "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
            "plus" to "+"
        )
        var result = spoken.lowercase(Locale.ROOT)
        for ((word, digit) in wordDigitMap) {
            result = result.replace(word, digit)
        }
        return result.replace(Regex("[^0-9+]"), "")
    }

    private fun buildPathStatusMessage(
        cameraState: CameraState,
        pathState: PathAssistanceState,
        monotonicNowMs: Long,
        maxFrameAgeMs: Long
    ): String {
        return when {
            cameraState is CameraState.PermissionRequired ->
                "Camera permission is required for visual assistance."
            cameraState is CameraState.Error ->
                "Camera unavailable. Visual assistance stopped."
            cameraState is CameraState.Idle || cameraState is CameraState.Paused ->
                "Camera is not active. Visual assistance stopped."
            cameraState is CameraState.Initializing ->
                "Starting walkable path assistance."
            pathState.isInitializing || pathState.statusCode == DetectorStatusCode.INITIALIZING ->
                "Starting walkable path assistance. Model is initializing."
            pathState.statusCode == DetectorStatusCode.MODEL_MISSING ||
                pathState.statusCode == DetectorStatusCode.MODEL_LOAD_ERROR ||
                pathState.statusCode == DetectorStatusCode.MODEL_SCHEMA_MISMATCH ||
                pathState.statusCode == DetectorStatusCode.CLOSED ->
                "Walkable path assistance unavailable."
            pathState.statusCode == DetectorStatusCode.INFERENCE_ERROR || pathState.isFrameStale ->
                "Walkable path assistance interrupted."
            pathState.lastValidFrameTimestampMs > 0L && (monotonicNowMs - pathState.lastValidFrameTimestampMs) > maxFrameAgeMs ->
                "Walkable path assistance interrupted. Waiting for live camera frames."
            !pathState.isReady ->
                "Walkable path assistance unavailable."
            else -> pathState.surfaceType.spokenPhrase ?: "Surface uncertain ahead."
        }
    }

    private fun buildNavigateStatusMessage(
        cameraState: CameraState,
        yolo: YoloDebugState,
        diagnostics: FrameAnalysisDiagnostics,
        monotonicNowMs: Long,
        maxFrameAgeMs: Long
    ): String {
        return when {
            cameraState is CameraState.PermissionRequired ->
                "Camera permission is required for visual assistance."
            cameraState is CameraState.Error ->
                "Camera unavailable. Visual assistance stopped."
            cameraState is CameraState.Idle || cameraState is CameraState.Paused ->
                "Camera is not active. Visual assistance stopped."
            cameraState is CameraState.Initializing ->
                "Starting visual assistance."
            yolo.isInitializing || yolo.statusCode == DetectorStatusCode.INITIALIZING ->
                "Starting visual assistance. Object detection is initializing."
            yolo.statusCode == DetectorStatusCode.MODEL_MISSING ||
                yolo.statusCode == DetectorStatusCode.MODEL_LOAD_ERROR ||
                yolo.statusCode == DetectorStatusCode.MODEL_SCHEMA_MISMATCH ||
                yolo.statusCode == DetectorStatusCode.CLOSED ->
                "Object detection unavailable."
            yolo.statusCode == DetectorStatusCode.INFERENCE_ERROR ->
                "Visual assistance interrupted."
            yolo.isFrameStale ->
                "Visual assistance interrupted. Waiting for live camera frames."
            yolo.lastValidFrameTimestampMs > 0L && (monotonicNowMs - yolo.lastValidFrameTimestampMs) > maxFrameAgeMs ->
                "Visual assistance interrupted. Waiting for live camera frames."
            cameraState is CameraState.Streaming &&
                diagnostics.receivedFrameCount == 0L &&
                yolo.lastValidFrameTimestampMs == 0L ->
                "Starting visual assistance."
            !yolo.isReady ->
                "Object detection unavailable."
            else -> {
                val activeRelevant = yolo.relevantObstacles.filter { cand ->
                    val obsAge = cand.spatialAssessment?.lastObservationAgeMs ?: 0L
                    obsAge == 0L
                }
                if (activeRelevant.isNotEmpty()) {
                    val summary = AlertMessageFormatter.formatMultiClause(
                        activeRelevant.take(2).map { it.spokenMessage }
                    )
                    summary.ifBlank { "${activeRelevant.size} obstacle candidate(s) detected." }
                } else {
                    "No objects detected at the moment."
                }
            }
        }
    }

    private fun isCurrencyDetectionFresh(
        cameraState: CameraState,
        state: CurrencyState,
        monotonicNowMs: Long,
        maxAgeMs: Long
    ): Boolean {
        if (cameraState !is CameraState.Streaming || !state.isReady) return false
        val ts = state.lastInferenceTimestamp
        return ts == 0L || (monotonicNowMs >= ts && (monotonicNowMs - ts) <= maxAgeMs)
    }

    private fun buildCurrencyStatusMessage(
        cameraState: CameraState,
        state: CurrencyState,
        monotonicNowMs: Long,
        maxAgeMs: Long
    ): String {
        return when {
            cameraState is CameraState.PermissionRequired ->
                "Camera permission is required for currency recognition."
            cameraState is CameraState.Error ->
                "Camera unavailable. Currency recognition stopped."
            cameraState is CameraState.Idle || cameraState is CameraState.Paused ->
                "Camera is not active. Currency recognition stopped."
            cameraState is CameraState.Initializing ->
                "Starting currency recognition."
            state.statusCode == DetectorStatusCode.INITIALIZING ->
                "Loading currency recognition model."
            !state.isReady ->
                "Currency recognition unavailable."
            state.isConfirmed && state.confirmedDenominations.isNotEmpty() &&
                isCurrencyDetectionFresh(cameraState, state, monotonicNowMs, maxAgeMs) ->
                CurrencyDenomination.formatSpokenAnnouncement(state.confirmedDenominations)
            else ->
                "Ready. Hold an Indian banknote flat in front of the camera."
        }
    }

    private fun buildCurrencyQueryMessage(
        cameraState: CameraState,
        state: CurrencyState,
        monotonicNowMs: Long,
        maxAgeMs: Long
    ): String {
        if (!isCurrencyDetectionFresh(cameraState, state, monotonicNowMs, maxAgeMs)) {
            return if (cameraState is CameraState.Streaming && state.isReady) {
                "No Indian banknote detected in camera view right now. Hold note flat in front of camera."
            } else {
                buildCurrencyStatusMessage(cameraState, state, monotonicNowMs, maxAgeMs)
            }
        }
        return when {
            state.isConfirmed && state.confirmedDenominations.isNotEmpty() ->
                CurrencyDenomination.formatSpokenAnnouncement(state.confirmedDenominations)
            state.detections.isNotEmpty() ->
                "Detecting banknote. Hold steady."
            else ->
                "No Indian banknote detected in camera view. Hold note flat in front of camera."
        }
    }

    private fun safeMonotonicUptimeMs(): Long = try {
        SystemClock.uptimeMillis()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }
}
