package com.tylermolamphy.classicassistant.ui

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tylermolamphy.classicassistant.model.CalendarInfo
import com.tylermolamphy.classicassistant.validation.InputValidation
import com.tylermolamphy.classicassistant.viewmodel.EventConfirmationViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

private val DATE_FORMATTER = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")
private val TIME_FORMATTER_12H = DateTimeFormatter.ofPattern("h:mm a")
private val TIME_FORMATTER_24H = DateTimeFormatter.ofPattern("HH:mm")

private val CALENDAR_PERMISSIONS = arrayOf(
    Manifest.permission.READ_CALENDAR,
    Manifest.permission.WRITE_CALENDAR
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventConfirmationScreen(
    sharedText: String,
    onDismiss: () -> Unit,
    viewModel: EventConfirmationViewModel = viewModel()
) {
    val event by viewModel.event.collectAsState()
    val saveResult by viewModel.saveResult.collectAsState()
    val context = LocalContext.current

    // Focus / keyboard
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    // Dialog visibility state
    var showDatePicker by remember { mutableStateOf(false) }
    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }

    val isTimeRangeValid = event.isAllDay ||
        InputValidation.isValidTimeRange(event.startTime, event.endTime, event.endDayOffset)

    // Saving needs calendar access, which may not be granted yet if the user shares
    // text before ever opening the app itself.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (CALENDAR_PERMISSIONS.all { result[it] == true }) {
            viewModel.saveEvent()
        } else {
            Toast.makeText(
                context,
                "Calendar permission is required to save events. You can allow it in the app's system settings.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
    val onSave = {
        val granted = CALENDAR_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) viewModel.saveEvent() else permissionLauncher.launch(CALENDAR_PERMISSIONS)
    }

    // Title field value — tracks text + cursor/selection independently of ViewModel string
    var titleFieldValue by remember {
        val title = viewModel.event.value.title
        mutableStateOf(TextFieldValue(title, selection = TextRange(title.length)))
    }

    LaunchedEffect(sharedText) {
        // suspend — awaits Default-dispatcher parse; false if already parsed (e.g. after rotation)
        if (sharedText.isNotBlank() && viewModel.parseSharedText(sharedText)) {
            val parsedTitle = viewModel.event.value.title
            titleFieldValue = if (parsedTitle.isNotEmpty()) {
                // Title found — pre-fill fully selected so any keystroke replaces it
                TextFieldValue(parsedTitle, selection = TextRange(0, parsedTitle.length))
            } else {
                // No title detected — blank field ready for immediate input
                TextFieldValue("")
            }
        }
    }

    // Auto-focus title field and show keyboard on open
    LaunchedEffect(Unit) {
        delay(100L)
        focusRequester.requestFocus()
        keyboardController?.show()
    }

    LaunchedEffect(saveResult) {
        when (saveResult) {
            is EventConfirmationViewModel.SaveResult.Success -> {
                Toast.makeText(context, "Event saved!", Toast.LENGTH_SHORT).show()
                viewModel.resetSaveResult()
                onDismiss()
            }
            is EventConfirmationViewModel.SaveResult.Error -> {
                Toast.makeText(
                    context,
                    (saveResult as EventConfirmationViewModel.SaveResult.Error).message,
                    Toast.LENGTH_LONG
                ).show()
                viewModel.resetSaveResult()
            }
            // Handled by CalendarPickerDialog below
            is EventConfirmationViewModel.SaveResult.NeedsCalendar,
            EventConfirmationViewModel.SaveResult.Idle -> {}
        }
    }

    (saveResult as? EventConfirmationViewModel.SaveResult.NeedsCalendar)?.let { result ->
        CalendarPickerDialog(
            calendars = result.calendars,
            onSelect = { calendar ->
                viewModel.resetSaveResult()
                viewModel.selectCalendarAndSave(calendar.id)
            },
            onDismiss = { viewModel.resetSaveResult() }
        )
    }

    val dateFormatter = DATE_FORMATTER
    val timeFormatter = if (DateFormat.is24HourFormat(context)) TIME_FORMATTER_24H else TIME_FORMATTER_12H

    // M3 Date Picker Dialog
    if (showDatePicker) {
        val initialMillis = event.startDate
            .atStartOfDay(ZoneId.of("UTC"))
            .toInstant()
            .toEpochMilli()
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { millis ->
                        val date = Instant.ofEpochMilli(millis)
                            .atZone(ZoneId.of("UTC"))
                            .toLocalDate()
                        viewModel.updateEvent(event.copy(startDate = date))
                    }
                    showDatePicker = false
                }) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }

    // M3 Start Time Picker Dialog
    if (showStartTimePicker) {
        val st = event.startTime ?: LocalTime.of(9, 0)
        M3TimePickerDialog(
            initialHour = st.hour,
            initialMinute = st.minute,
            onDismiss = { showStartTimePicker = false },
            onConfirm = { hour, minute ->
                val newStart = LocalTime.of(hour, minute)
                viewModel.updateEvent(
                    event.copy(
                        startTime = newStart,
                        endDayOffset = InputValidation.resolveEndDayOffset(
                            newStart, event.endTime, event.endDayOffset
                        )
                    )
                )
                showStartTimePicker = false
            }
        )
    }

    // M3 End Time Picker Dialog
    if (showEndTimePicker) {
        val et = event.endTime ?: event.startTime?.plusHours(1) ?: LocalTime.of(10, 0)
        M3TimePickerDialog(
            initialHour = et.hour,
            initialMinute = et.minute,
            onDismiss = { showEndTimePicker = false },
            onConfirm = { hour, minute ->
                val newEnd = LocalTime.of(hour, minute)
                viewModel.updateEvent(
                    event.copy(
                        endTime = newEnd,
                        endDayOffset = InputValidation.resolveEndDayOffset(
                            event.startTime, newEnd, event.endDayOffset
                        )
                    )
                )
                showEndTimePicker = false
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Confirm Event") },
                navigationIcon = {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("cancelButton")
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Cancel")
                    }
                },
                actions = {
                    TextButton(
                        onClick = onSave,
                        modifier = Modifier.testTag("saveButton")
                    ) {
                        Text("Save")
                    }
                    IconButton(
                        onClick = {
                            keyboardController?.hide()
                            showDatePicker = true
                        },
                        modifier = Modifier.testTag("nextButton")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Next")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Title — auto-focused on open; pre-filled + fully selected if NLP found a title
            OutlinedTextField(
                value = titleFieldValue,
                onValueChange = { newValue ->
                    if (InputValidation.isTitleLengthValid(newValue.text)) {
                        titleFieldValue = newValue
                        viewModel.updateEvent(event.copy(title = newValue.text))
                    }
                },
                label = { Text("Title") },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("titleField"),
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
            )

            // All-day toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("All-day event", style = MaterialTheme.typography.bodyLarge)
                Switch(
                    checked = event.isAllDay,
                    onCheckedChange = {
                        viewModel.updateEvent(
                            event.copy(
                                isAllDay = it,
                                startTime = if (it) null else event.startTime ?: LocalTime.of(9, 0),
                                endTime = if (it) null else event.endTime ?: LocalTime.of(10, 0),
                                endDayOffset = if (it) 0 else event.endDayOffset
                            )
                        )
                    }
                )
            }

            // Date — opens M3 DatePickerDialog
            Box {
                OutlinedTextField(
                    value = event.startDate.format(dateFormatter),
                    onValueChange = {},
                    label = { Text("Date") },
                    modifier = Modifier.fillMaxWidth(),
                    readOnly = true,
                    trailingIcon = {
                        Icon(Icons.Default.DateRange, contentDescription = "Pick date")
                    }
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clickable { showDatePicker = true }
                )
            }

            // Start / End time (only if not all-day) — opens M3 TimePickerDialog
            if (!event.isAllDay) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedTextField(
                                value = event.startTime?.format(timeFormatter) ?: "",
                                onValueChange = {},
                                label = { Text("Start") },
                                modifier = Modifier.fillMaxWidth(),
                                readOnly = true,
                                trailingIcon = {
                                    Icon(Icons.Default.Edit, contentDescription = "Pick start time")
                                }
                            )
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable { showStartTimePicker = true }
                            )
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedTextField(
                                value = event.endTime?.format(timeFormatter) ?: "",
                                onValueChange = {},
                                label = { Text("End") },
                                modifier = Modifier.fillMaxWidth(),
                                readOnly = true,
                                isError = !isTimeRangeValid,
                                trailingIcon = {
                                    Icon(Icons.Default.Edit, contentDescription = "Pick end time")
                                }
                            )
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable { showEndTimePicker = true }
                            )
                        }
                    }
                    if (!isTimeRangeValid) {
                        Text(
                            text = "End time must be after start time",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    } else if (event.endDayOffset > 0) {
                        Text(
                            text = "Ends ${event.endDate.format(dateFormatter)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .testTag("endDateLabel")
                        )
                    }
                }
            }

            // Location
            OutlinedTextField(
                value = event.location,
                onValueChange = { if (InputValidation.isLocationLengthValid(it)) viewModel.updateEvent(event.copy(location = it)) },
                label = { Text("Location") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                trailingIcon = {
                    Icon(Icons.Default.LocationOn, contentDescription = null)
                }
            )

            // Description
            Column {
                OutlinedTextField(
                    value = event.description,
                    onValueChange = { if (InputValidation.isDescriptionLengthValid(it)) viewModel.updateEvent(event.copy(description = it)) },
                    label = { Text("Description") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .testTag("descriptionField"),
                    maxLines = 5
                )
                Text(
                    text = "${event.description.length} / ${InputValidation.MAX_DESCRIPTION_LENGTH}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (event.description.length >= InputValidation.MAX_DESCRIPTION_LENGTH) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.End)
                )
            }

        }
    }
}

@Composable
private fun CalendarPickerDialog(
    calendars: List<CalendarInfo>,
    onSelect: (CalendarInfo) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save to which calendar?") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "This becomes your default. You can change it later by opening the app.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                calendars.forEach { calendar ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(calendar) }
                            .padding(vertical = 12.dp)
                    ) {
                        Text(calendar.displayName, style = MaterialTheme.typography.bodyLarge)
                        Text(calendar.accountName, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun M3TimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (hour: Int, minute: Int) -> Unit
) {
    val context = LocalContext.current
    val state = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = DateFormat.is24HourFormat(context)
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select time") },
        text = { TimePicker(state = state) },
        confirmButton = {
            TextButton(onClick = { onConfirm(state.hour, state.minute) }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
