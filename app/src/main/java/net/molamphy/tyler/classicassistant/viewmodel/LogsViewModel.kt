package net.molamphy.tyler.classicassistant.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.LogEntry
import net.molamphy.tyler.classicassistant.assist.LogLine
import net.molamphy.tyler.classicassistant.assist.SavedRef
import net.molamphy.tyler.classicassistant.network.ServiceException

/** How undoing something is going. */
sealed interface UndoState {
    data object Removing : UndoState
    data class Failed(val reason: String) : UndoState
}

class LogsViewModel(application: Application) : AndroidViewModel(application) {

    private val processor = AssistGraph.processor(application)

    private val _entries = MutableStateFlow<List<LogEntry>?>(null)
    /** Newest first. Null until loaded. */
    val entries: StateFlow<List<LogEntry>?> = _entries.asStateFlow()

    private val _undoing = MutableStateFlow<Map<SavedRef, UndoState>>(emptyMap())
    val undoing: StateFlow<Map<SavedRef, UndoState>> = _undoing.asStateFlow()

    /** Call when the screen is shown. */
    fun refresh() {
        viewModelScope.launch { load() }
    }

    /** Removes what [line] of [entry] says was added. */
    fun undo(entry: LogEntry, line: LogLine) {
        val ref = line.ref ?: return
        if (!entry.canUndo(line) || _undoing.value[ref] == UndoState.Removing) return
        _undoing.update { it + (ref to UndoState.Removing) }
        viewModelScope.launch {
            try {
                processor.undo(entry.id, line.item, ref)
            } catch (e: ServiceException) {
                _undoing.update { it + (ref to UndoState.Failed(e.message.orEmpty())) }
                return@launch
            }
            // Before the button could come back
            load()
            _undoing.update { it - ref }
        }
    }

    private suspend fun load() {
        _entries.value = withContext(Dispatchers.IO) { AssistGraph.log(getApplication()).list() }
    }
}
