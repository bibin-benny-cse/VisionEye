package com.bibin.visioneye.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bibin.visioneye.people.PeopleRepository
import com.bibin.visioneye.people.SavedPerson
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionHomeAndVoiceBar
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionVectorIcon
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceScreenContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Consolidated Saved People screen for viewing, adding, and deleting locally stored face profiles.
 */
@Composable
fun ManagePeopleScreen(
    repository: PeopleRepository?,
    onBack: () -> Unit,
    onAddNewPerson: () -> Unit,
    onHome: () -> Unit = onBack,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    var peopleList by remember {
        mutableStateOf(repository?.getSavedPeople() ?: emptyList())
    }
    var selectedPersonId by remember { mutableStateOf<String?>(null) }
    var personToDelete by remember { mutableStateOf<SavedPerson?>(null) }

    LaunchedEffect(repository) {
        peopleList = repository?.getSavedPeople() ?: emptyList()
    }

    BackHandler(onBack = onBack)

    DisposableEffect(peopleList, personToDelete, voiceController) {
        if (voiceController != null) {
            voiceController.setScreenContext(VoiceScreenContext.MANAGE_PEOPLE)
            val actions = ScreenVoiceActions.createManagePeopleActions(
                repository = repository,
                onBack = onBack,
                onAddNewPerson = onAddNewPerson,
                getPersonToDelete = { personToDelete },
                setPersonToDelete = { personToDelete = it },
                onConfirmDelete = { person ->
                    repository?.deletePerson(person.id)
                    peopleList = repository?.getSavedPeople() ?: emptyList()
                    if (selectedPersonId == person.id) {
                        selectedPersonId = null
                    }
                }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(VoiceScreenContext.MANAGE_PEOPLE)
        }
    }

    VisionAssistanceScaffold(
        title = "Saved People",
        subtitle = "Local face profiles",
        onBack = onBack,
        backLabel = "Back",
        scrollableBody = false,
        modifier = modifier,
        bottomContent = {
            VisionHomeAndVoiceBar(
                onHomeClick = onHome,
                voiceController = voiceController
            )
        }
    ) {
        // Prominent primary action to enroll a new person
        VisionPrimaryButton(
            text = "Add a person",
            subtitle = "Capture and save a new face profile",
            iconType = VisionIconType.MANAGE_PEOPLE,
            accessibilityLabel = "Add a person. Opens guided face enrollment.",
            onClick = onAddNewPerson
        )

        // Concise, honest local storage notice (no absolute privacy/security claims)
        Text(
            text = "Face profiles are stored locally on this device.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.supportingText
        )

        if (peopleList.isEmpty()) {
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
                        text = "No saved people yet",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText
                    )
                    Text(
                        text = "Select Add a person to enroll someone.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                }
            }
        } else {
            val countLabel = if (peopleList.size == 1) "1 saved person" else "${peopleList.size} saved people"
            Text(
                text = countLabel,
                style = MaterialTheme.typography.titleMedium,
                color = colors.primaryAction,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() }
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(peopleList, key = { it.id }) { person ->
                    val isSelected = selectedPersonId == person.id
                    SavedPersonItem(
                        person = person,
                        isSelected = isSelected,
                        onSelectToggle = {
                            selectedPersonId = if (isSelected) null else person.id
                        },
                        onDeleteRequest = { personToDelete = person }
                    )
                }
            }
        }
    }

    // Explicit delete confirmation dialog
    personToDelete?.let { person ->
        AlertDialog(
            onDismissRequest = { personToDelete = null },
            containerColor = colors.surface,
            title = {
                Text(
                    text = "Delete ${person.name}?",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.primaryText,
                    fontWeight = FontWeight.ExtraBold
                )
            },
            text = {
                Text(
                    text = "Remove ${person.name} from saved people? Their saved face samples will be removed from this device.",
                    color = colors.supportingText,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        repository?.deletePerson(person.id)
                        peopleList = repository?.getSavedPeople() ?: emptyList()
                        if (selectedPersonId == person.id) {
                            selectedPersonId = null
                        }
                        personToDelete = null
                    },
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = VisionEyeTokens.MinTouchTarget,
                            minHeight = VisionEyeTokens.MinTouchTarget
                        )
                        .semantics {
                            contentDescription = "Delete ${person.name}"
                        },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.emergencyContainer,
                        contentColor = colors.onEmergencyContainer
                    )
                ) {
                    Text(
                        text = "Delete",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { personToDelete = null },
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = VisionEyeTokens.MinTouchTarget,
                            minHeight = VisionEyeTokens.MinTouchTarget
                        )
                        .semantics {
                            contentDescription = "Cancel deletion"
                        },
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = colors.surfaceElevated,
                        contentColor = colors.primaryText
                    ),
                    border = BorderStroke(VisionEyeTokens.BorderWidthStandard, colors.border)
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        )
    }
}

@Composable
private fun SavedPersonItem(
    person: SavedPerson,
    isSelected: Boolean,
    onSelectToggle: () -> Unit,
    onDeleteRequest: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val dateFormatted = remember(person.enrolledAt) {
        val sdf = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        sdf.format(Date(person.enrolledAt))
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        border = if (isSelected) {
            BorderStroke(VisionEyeTokens.BorderWidthEmphasis, colors.primaryAction)
        } else {
            null
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal, VisionEyeTokens.CardPaddingVertical),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                onClick = onSelectToggle,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = VisionEyeTokens.MinTouchTarget)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        stateDescription = if (isSelected) "Options shown" else "Options hidden"
                        contentDescription = "${person.name}, ${person.embeddings.size} face samples, saved $dateFormatted. Activate to ${if (isSelected) "hide" else "show"} management actions."
                    },
                color = colors.surface
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    VisionVectorIcon(
                        type = VisionIconType.RECOGNIZE_PEOPLE,
                        tint = colors.primaryAction,
                        size = 24.dp
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = person.name,
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.primaryText,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${person.embeddings.size} samples • Saved $dateFormatted",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.supportingText
                        )
                    }
                    Spacer(modifier = Modifier.padding(2.dp))
                    Text(
                        text = if (isSelected) "Hide" else "Manage",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primaryAction
                    )
                }
            }

            if (isSelected) {
                VisionSecondaryButton(
                    text = "Delete ${person.name}",
                    iconType = VisionIconType.ERROR,
                    containerColor = colors.emergencyContainer,
                    contentColor = colors.onEmergencyContainer,
                    borderColor = colors.emergencyAccent,
                    accessibilityLabel = "Delete ${person.name}",
                    onClick = onDeleteRequest
                )
            }
        }
    }
}
