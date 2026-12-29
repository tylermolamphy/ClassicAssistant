package net.molamphy.tyler.classicassistant.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.roundToInt
import net.molamphy.tyler.classicassistant.BuildConfig
import net.molamphy.tyler.classicassistant.LogsActivity
import net.molamphy.tyler.classicassistant.model.CalendarInfo
import net.molamphy.tyler.classicassistant.viewmodel.SettingsViewModel

/** Everything on one page. [openAtVoice] starts it at the voice assistant section. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    openAtVoice: Boolean,
    viewModel: SettingsViewModel = viewModel()
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    val context = LocalContext.current
    val scroll = rememberScrollState()
    var voiceTop by remember { mutableIntStateOf(0) }
    // Saved so that rotating later doesn't scroll there again
    var voicePending by rememberSaveable { mutableStateOf(openAtVoice) }
    LaunchedEffect(Unit) {
        if (!voicePending) return@LaunchedEffect
        // Without a calendar, choosing one at the top comes first
        if (viewModel.hasUsableCalendar()) {
            // Wait until the calendars are laid out, as they push the section down
            repeat(2) { withFrameNanos {} }
            scroll.scrollTo(voiceTop)
        }
        voicePending = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ClassicAssistant") },
                actions = {
                    TextButton(onClick = { context.startActivity(Intent(context, LogsActivity::class.java)) }) {
                        Text("Recent Actions >", color = MaterialTheme.colorScheme.onPrimaryContainer)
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
                .imePadding()
                .verticalScroll(scroll)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "Add things to your calendar and TickTick in a few words. Hold the power button and say something " +
                    "like “dentist Tuesday at 3” or “buy milk”, or share text from any app to add it as an event.",
                style = MaterialTheme.typography.bodyMedium
            )
            HorizontalDivider()
            CalendarSection(viewModel)
            HorizontalDivider()
            VoiceSettingsSection(
                Modifier
                    .testTag("voiceSettings")
                    .onPlaced { voiceTop = it.positionInParent().y.roundToInt() }
            )
            HorizontalDivider()
            Credits()
        }
    }
}

@Composable
private fun CalendarSection(viewModel: SettingsViewModel) {
    val calendars by viewModel.calendars.collectAsState()
    val selectedCalendarId by viewModel.selectedCalendarId.collectAsState()
    val permissionGranted by viewModel.permissionGranted.collectAsState()
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { viewModel.refresh() }

    if (!permissionGranted) {
        PermissionRequest(
            onRequestPermission = {
                permissionLauncher.launch(
                    arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                )
            }
        )
        return
    }
    val loaded = calendars ?: return
    if (loaded.isEmpty()) {
        Text(
            text = "No calendars to add events to on this device.",
            style = MaterialTheme.typography.bodyLarge
        )
        return
    }

    Column {
        Text(
            text = "Select default calendar",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(bottom = 12.dp)
        )
        loaded.find { it.id == selectedCalendarId }?.let { selected ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Events will be saved to \"${selected.displayName}\"",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
        loaded.forEach { calendar ->
            CalendarListItem(
                calendar = calendar,
                isSelected = calendar.id == selectedCalendarId,
                onClick = { viewModel.selectCalendar(calendar.id) }
            )
        }
    }
}

@Composable
private fun CalendarListItem(
    calendar: CalendarInfo,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = isSelected,
            onClick = onClick
        )
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(Color(calendar.color))
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(
                text = calendar.displayName,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = calendar.accountName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun Credits() {
    val context = LocalContext.current
    Column {
        Text(
            text = "by Tyler Molamphy",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            textDecoration = TextDecoration.Underline,
            modifier = Modifier.clickable {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://molamphy.net"))
                )
            }
        )
        Text(
            text = "View on GitHub",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            textDecoration = TextDecoration.Underline,
            modifier = Modifier.clickable {
                context.startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/tylermolamphy/ClassicAssistant/releases")
                    )
                )
            }
        )
        Text(
            text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PermissionRequest(onRequestPermission: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Calendar permission is required",
            style = MaterialTheme.typography.headlineSmall
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "This app needs access to your calendars to read available calendars and save events.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 32.dp)
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onRequestPermission) {
            Text("Grant Permission")
        }
    }
}
