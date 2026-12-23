package com.tylermolamphy.classicassistant.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tylermolamphy.classicassistant.assist.AssistGraph
import com.tylermolamphy.classicassistant.assist.LogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogsViewModel(application: Application) : AndroidViewModel(application) {

    private val _entries = MutableStateFlow<List<LogEntry>?>(null)
    /** Newest first. Null until loaded. */
    val entries: StateFlow<List<LogEntry>?> = _entries.asStateFlow()

    /** Call when the screen is shown. */
    fun refresh() {
        viewModelScope.launch {
            _entries.value = withContext(Dispatchers.IO) { AssistGraph.log(getApplication()).list() }
        }
    }
}
