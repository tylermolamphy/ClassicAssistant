package com.tylermolamphy.classicassistant.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.tylermolamphy.classicassistant.assist.LogEntry
import com.tylermolamphy.classicassistant.assist.LogLine
import com.tylermolamphy.classicassistant.assist.SpokenItem
import com.tylermolamphy.classicassistant.assist.notSetTitle
import com.tylermolamphy.classicassistant.viewmodel.LogsViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(onBack: () -> Unit, viewModel: LogsViewModel = viewModel()) {
    val entries by viewModel.entries.collectAsState()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recent Actions") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { padding ->
        // Null until loaded
        val loaded = entries ?: return@Scaffold
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    if (loaded.isEmpty()) "Nothing in the last hour. What you say and share will show up here."
                    else "What you said and shared in the last hour.\nOnly kept on this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(loaded, key = { it.id }) { entry ->
                HorizontalDivider(modifier = Modifier.padding(bottom = 12.dp))
                LogEntryRow(entry)
            }
        }
    }
}

@Composable
private fun LogEntryRow(entry: LogEntry) {
    val context = LocalContext.current
    val time = DateUtils.formatDateTime(
        context, entry.time.toInstant().toEpochMilli(),
        DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or
            DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_ALL
    )
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "$time · ${if (entry.isShared) "Shared text" else "Voice"}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        entry.text?.takeIf { it.isNotBlank() }?.let {
            Text("“$it”", style = MaterialTheme.typography.bodyLarge)
        }
        entry.lines.forEach { line ->
            Text(
                line.describe(DateFormat.is24HourFormat(context)),
                style = MaterialTheme.typography.bodyMedium,
                color = if (line.result == LogLine.Result.REFUSED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary
            )
        }
        entry.status?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Such as "Added to Personal: Dentist · Tue, Dec 22 · 3:00 PM". */
internal fun LogLine.describe(is24Hour: Boolean): String {
    val heading = when (result) {
        LogLine.Result.ADDED -> when (item.type) {
            SpokenItem.Type.TIMER -> "Timer started"
            SpokenItem.Type.ALARM -> "Alarm set"
            else -> "Added to $detail"
        }
        LogLine.Result.REFUSED -> item.notSetTitle()
        LogLine.Result.REMOVED -> "Removed"
    }
    val what = listOfNotNull(item.title.ifBlank { null }, item.describeWhen(is24Hour)).joinToString(" · ")
    val line = if (what.isEmpty()) heading else "$heading: $what"
    return if (result == LogLine.Result.REFUSED) "$line. $detail" else line
}
