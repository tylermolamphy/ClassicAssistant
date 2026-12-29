package net.molamphy.tyler.classicassistant.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.molamphy.tyler.classicassistant.assist.hasCalendarPermission
import net.molamphy.tyler.classicassistant.data.CalendarRepository
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.model.CalendarInfo

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val calendarRepository = CalendarRepository(application.contentResolver)
    private val preferencesRepository = PreferencesRepository(application)

    private val _calendars = MutableStateFlow<List<CalendarInfo>?>(null)
    /** Null until loaded. */
    val calendars: StateFlow<List<CalendarInfo>?> = _calendars.asStateFlow()

    val selectedCalendarId: StateFlow<Long?> = preferencesRepository.selectedCalendarId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _permissionGranted = MutableStateFlow(application.hasCalendarPermission())
    val permissionGranted: StateFlow<Boolean> = _permissionGranted.asStateFlow()

    /** Call when the screen is shown: access and calendars can change while the user is elsewhere. */
    fun refresh() {
        _permissionGranted.value = getApplication<Application>().hasCalendarPermission()
        if (!_permissionGranted.value) return
        viewModelScope.launch { _calendars.value = calendarRepository.getCalendars() }
    }

    /** Whether events have somewhere to go. Returns once [calendars] and [selectedCalendarId] are up to date. */
    suspend fun hasUsableCalendar(): Boolean {
        if (!getApplication<Application>().hasCalendarPermission()) return false
        val chosen = preferencesRepository.selectedCalendarId.first() ?: return false
        selectedCalendarId.first { it == chosen }
        return calendars.filterNotNull().first().any { it.id == chosen }
    }

    fun selectCalendar(calendarId: Long) {
        viewModelScope.launch {
            preferencesRepository.setSelectedCalendarId(calendarId)
        }
    }
}
