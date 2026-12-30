package net.molamphy.tyler.classicassistant.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import net.molamphy.tyler.classicassistant.assist.Capture
import net.molamphy.tyler.classicassistant.assist.InboxReminders
import net.molamphy.tyler.classicassistant.assist.WordCorrection
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.TickTickProject
import net.molamphy.tyler.classicassistant.viewmodel.CorrectionRow
import net.molamphy.tyler.classicassistant.viewmodel.KeyCheck
import net.molamphy.tyler.classicassistant.viewmodel.VoiceSettingsViewModel
import net.molamphy.tyler.classicassistant.viewmodel.WatchStatus

@Composable
fun VoiceSettingsSection(
    modifier: Modifier = Modifier,
    viewModel: VoiceSettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val config by viewModel.config.collectAsState()
    val setup by viewModel.setup.collectAsState()
    val pending by viewModel.pending.collectAsState()
    val openRouterCheck by viewModel.openRouterCheck.collectAsState()
    val tickTickCheck by viewModel.tickTickCheck.collectAsState()
    val projects by viewModel.projects.collectAsState()
    val inboxReminders by viewModel.inboxReminders.collectAsState()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refresh()
        // Android stops showing the prompt after repeated refusals; the app's page still works
        if (!granted) context.open(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        )
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Voice assistant", style = MaterialTheme.typography.titleLarge)

        PendingSection(pending, viewModel::retryPending, viewModel::discard)

        SectionTitle("Setup")
        SetupRow(
            done = setup.isAssistant,
            title = "Default assistant",
            detail = if (setup.isAssistant) {
                "If holding power doesn't open it, look for the power or side button in your phone's settings."
            } else {
                "Choose ClassicAssistant as the digital assistant app."
            },
            action = if (setup.isAssistant) "Change" else "Choose"
        ) { context.open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS), Intent(Settings.ACTION_SETTINGS)) }
        SetupRow(
            done = setup.microphone,
            title = "Microphone",
            detail = "Only used while the assistant is open.",
            action = if (setup.microphone) null else "Allow"
        ) { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SetupRow(
                done = setup.notifications,
                title = "Notifications",
                detail = "Tells you when something is added later.",
                action = if (setup.notifications) null else "Allow"
            ) { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        setup.watch?.let { watch ->
            HorizontalDivider()
            SectionTitle("Pebble watch")
            WatchRows(
                watch,
                onInstall = { viewModel.installWatchApp { context.open(it) } },
                onAllowTimers = {
                    context.open(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null)
                        ),
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    )
                }
            )
        }

        HorizontalDivider()
        SectionTitle("OpenRouter")
        Text(
            "Turns your speech into text and works out what to add. Recordings, and text you share to this app, " +
                "are sent to OpenRouter and the companies running the models, limited to those that don't collect your data.",
            style = MaterialTheme.typography.bodyMedium
        )
        KeyField(
            label = "OpenRouter API key",
            tag = "openRouterKey",
            isSaved = config?.openRouterKey != null,
            check = openRouterCheck,
            onSave = viewModel::saveOpenRouterKey,
            onTest = { viewModel.checkOpenRouter() },
            onRemove = viewModel::removeOpenRouterKey
        )

        HorizontalDivider()
        SectionTitle("TickTick")
        Text(
            "Where tasks go. Create a token in the TickTick web app under Settings > Account > API Token.",
            style = MaterialTheme.typography.bodyMedium
        )
        KeyField(
            label = "TickTick API token",
            tag = "tickTickToken",
            isSaved = config?.tickTickToken != null,
            check = tickTickCheck,
            onSave = viewModel::saveTickTickToken,
            onTest = { viewModel.checkTickTick() },
            onRemove = viewModel::removeTickTickToken
        )
        if (config?.tickTickToken != null) {
            ProjectPicker(
                selected = config?.tickTickProjectName.orEmpty(),
                projects = projects,
                onOpen = { if (projects.isEmpty()) viewModel.checkTickTick() },
                onSelect = viewModel::selectProject
            )
            InboxRemindersSection(
                reminders = inboxReminders,
                canNotify = setup.notifications,
                onEnabledChange = { enabled ->
                    viewModel.setInboxReminders(enabled)
                    if (enabled && !setup.notifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onAdd = viewModel::addInboxReminder,
                onRemove = viewModel::removeInboxReminder
            )
        }

        viewModel.corrections?.let { rows ->
            HorizontalDivider()
            CorrectionsSection(
                rows, viewModel::addCorrection, viewModel::editCorrection, viewModel::removeCorrection
            )
        }

        config?.let { current ->
            HorizontalDivider()
            ModelSection(current.speechModel, current.textModel, viewModel::saveModels)
        }
    }
}

@Composable
private fun SectionTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun SetupRow(
    done: Boolean,
    title: String,
    detail: String,
    action: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = if (done) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (done) "Done" else "To do",
            tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (action != null) TextButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun WatchRows(watch: WatchStatus, onInstall: () -> Unit, onAllowTimers: () -> Unit) {
    SetupRow(
        done = watch.isCurrent,
        title = "Watch app",
        detail = when {
            watch.isCurrent -> "Listens as soon as you open it. Up is done, down is cancel."
            watch.wasInstalled -> "There is a new version."
            else -> "Adds what you say to your watch. The Pebble app installs it, and has to allow the microphone."
        },
        action = when {
            watch.isCurrent -> "Reinstall"
            watch.wasInstalled -> "Update"
            else -> "Install"
        },
        onClick = onInstall
    )
    SetupRow(
        done = watch.canSetTimers,
        title = "Timers and alarms",
        detail = "To set them from your watch, Android requires “Display over other apps”.",
        action = if (watch.canSetTimers) null else "Allow",
        onClick = onAllowTimers
    )
}

/** Saved keys are never shown again, only replaced, tested or removed. */
@Composable
private fun KeyField(
    label: String,
    tag: String,
    isSaved: Boolean,
    check: KeyCheck,
    onSave: (String) -> Unit,
    onTest: () -> Unit,
    onRemove: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    Column {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            label = { Text(if (isSaved) "$label (saved)" else label) },
            placeholder = { Text(if (isSaved) "Paste a new one to replace it" else "Paste it here") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(tag)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { onSave(input); input = "" },
                enabled = input.isNotBlank(),
                modifier = Modifier.testTag("${tag}Save")
            ) { Text("Save") }
            if (isSaved) {
                TextButton(onClick = onTest, enabled = check != KeyCheck.Checking) { Text("Test") }
                TextButton(onClick = onRemove) { Text("Remove") }
            }
        }
        when (check) {
            KeyCheck.Idle -> Unit
            KeyCheck.Checking -> Text("Checking…", style = MaterialTheme.typography.bodySmall)
            KeyCheck.Works -> Text(
                "It works.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            is KeyCheck.Failed -> Text(
                check.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun ProjectPicker(
    selected: String,
    projects: List<TickTickProject>,
    onOpen: () -> Unit,
    onSelect: (TickTickProject?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { onOpen(); expanded = true }) { Text("Add tasks to: $selected") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Inbox") }, onClick = { onSelect(null); expanded = false })
            projects.forEach { project ->
                DropdownMenuItem(
                    text = { Text(project.name) },
                    onClick = { onSelect(project); expanded = false }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InboxRemindersSection(
    reminders: InboxReminders,
    canNotify: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onAdd: (LocalTime) -> Unit,
    onRemove: (LocalTime) -> Unit
) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val format = remember(is24Hour) { DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a") }
    var picking by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(reminders.enabled, role = Role.Checkbox, onValueChange = onEnabledChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // The whole row is what can be tapped
        Checkbox(checked = reminders.enabled, onCheckedChange = null)
        Column {
            Text("Inbox Reminders", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Notifies you if anything in your TickTick inbox has no date.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    if (!reminders.enabled) return
    if (!canNotify) {
        Text(
            "Allow notifications under Setup, or reminders can't be shown.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
    if (reminders.times.isEmpty()) {
        Text("Add at least one time of day to check your inbox.", style = MaterialTheme.typography.bodyMedium)
    }
    reminders.times.forEach { time ->
        val label = time.format(format)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            IconButton(onClick = { onRemove(time) }) {
                Icon(Icons.Default.Close, contentDescription = "Remove $label")
            }
        }
    }
    OutlinedButton(onClick = { picking = true }) { Text("Add a time") }
    if (picking) {
        val picker = rememberTimePickerState(initialHour = 9, initialMinute = 0, is24Hour = is24Hour)
        TimePickerDialog(
            onDismissRequest = { picking = false },
            title = { Text("Check inbox at") },
            confirmButton = {
                TextButton(onClick = { onAdd(LocalTime.of(picker.hour, picker.minute)); picking = false }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } }
        ) { TimePicker(picker) }
    }
}

@Composable
private fun CorrectionsSection(
    rows: List<CorrectionRow>,
    onAdd: () -> Int,
    onEdit: (Int, WordCorrection) -> Unit,
    onRemove: (Int) -> Unit
) {
    var justAdded by remember { mutableStateOf<Int?>(null) }
    SectionTitle("Word corrections")
    Text(
        "For words that are often misheard, such as “mosh pit” when you say “Mazda”. " +
            "Each one is replaced before anything is added.",
        style = MaterialTheme.typography.bodyMedium
    )
    rows.forEach { (id, correction) ->
        key(id) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                if (justAdded == id) {
                    justAdded = null
                    focus.requestFocus()
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CorrectionField(
                    value = correction.word,
                    onValueChange = { onEdit(id, correction.copy(word = it)) },
                    label = "Word",
                    imeAction = ImeAction.Next,
                    modifier = Modifier.weight(1f).focusRequester(focus)
                )
                CorrectionField(
                    value = correction.replacement,
                    onValueChange = { onEdit(id, correction.copy(replacement = it)) },
                    label = "Replacement",
                    imeAction = ImeAction.Done,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { onRemove(id) }) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Remove ${correction.word.ifBlank { "empty correction" }}"
                    )
                }
            }
        }
    }
    OutlinedButton(onClick = { justAdded = onAdd() }) { Text("Add a word") }
}

@Composable
private fun CorrectionField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    imeAction: ImeAction,
    modifier: Modifier
) = OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    singleLine = true,
    // Misheard words are just what the keyboard would want to change
    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = imeAction),
    modifier = modifier
)

@Composable
private fun ModelSection(speechModel: String, textModel: String, onSave: (String, String) -> Unit) {
    var speech by remember(speechModel) { mutableStateOf(speechModel) }
    var text by remember(textModel) { mutableStateOf(textModel) }
    SectionTitle("Models")
    OutlinedTextField(
        value = speech,
        onValueChange = { speech = it },
        label = { Text("Speech to text") },
        placeholder = { Text(PreferencesRepository.DEFAULT_SPEECH_MODEL) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Understanding") },
        placeholder = { Text(PreferencesRepository.DEFAULT_TEXT_MODEL) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Row {
        TextButton(
            onClick = { onSave(speech, text) },
            enabled = speech != speechModel || text != textModel
        ) { Text("Save") }
        TextButton(onClick = { onSave("", "") }) { Text("Use defaults") }
    }
}

@Composable
private fun PendingSection(pending: List<Capture>, onRetry: () -> Unit, onDiscard: (Capture) -> Unit) {
    if (pending.isEmpty()) return
    SectionTitle("Not added yet")
    pending.forEach { capture ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    (capture.unsaved.map { it.item } + capture.questions.map { it.item })
                        .joinToString(", ") { it.title }.ifEmpty { null }
                        ?: capture.transcript
                        ?: "Recording from ${capture.spokenAtTime.format(RECORDED_AT)}",
                    style = MaterialTheme.typography.bodyLarge,
                    // Shared text can be long
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    capture.blockedReason
                        ?: if (capture.questions.isEmpty()) "Will be retried automatically"
                        else "Overlaps with other events. “Retry now” asks whether to add it anyway.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = { onDiscard(capture) }) { Text("Discard") }
        }
    }
    OutlinedButton(onClick = onRetry) { Text("Retry now") }
    HorizontalDivider()
}

private val RECORDED_AT = DateTimeFormatter.ofPattern("MMM d, HH:mm")

/** Opens the first of [intents] that this device supports. Returns false if there is none. */
private fun Context.open(vararg intents: Intent): Boolean {
    for (intent in intents) {
        try {
            startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // Try the next one
        }
    }
    return false
}
