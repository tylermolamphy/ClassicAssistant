package com.tylermolamphy.classicassistant.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tylermolamphy.classicassistant.data.CalendarRepository
import com.tylermolamphy.classicassistant.data.PreferencesRepository
import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.model.CalendarInfo
import com.tylermolamphy.classicassistant.parser.NaturalLanguageParser
import com.tylermolamphy.classicassistant.validation.InputValidation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EventConfirmationViewModel(application: Application) : AndroidViewModel(application) {

    private val calendarRepository = CalendarRepository(application.contentResolver)
    private val preferencesRepository = PreferencesRepository(application)

    private val _event = MutableStateFlow(CalendarEvent())
    val event: StateFlow<CalendarEvent> = _event.asStateFlow()

    private val _saveResult = MutableStateFlow<SaveResult>(SaveResult.Idle)
    val saveResult: StateFlow<SaveResult> = _saveResult.asStateFlow()

    private var parsedText: String? = null
    private var saveJob: Job? = null

    /**
     * Parse [text] into [event]. Returns false without touching the event when [text] was already
     * parsed, so recreating the screen (e.g. on rotation) keeps the user's edits.
     */
    suspend fun parseSharedText(text: String): Boolean {
        if (text == parsedText) return false
        val parsed = withContext(Dispatchers.Default) {
            NaturalLanguageParser.parse(text)
        }
        _event.value = parsed.copy(
            title = InputValidation.shortenParsedTitle(parsed.title),
            location = InputValidation.truncate(parsed.location, InputValidation.MAX_LOCATION_LENGTH),
            description = InputValidation.truncate(text, InputValidation.MAX_DESCRIPTION_LENGTH)
        )
        parsedText = text
        return true
    }

    fun updateEvent(event: CalendarEvent) {
        _event.value = event
    }

    /** Make [calendarId] the default calendar, then save the event to it. */
    fun selectCalendarAndSave(calendarId: Long) = launchSave {
        preferencesRepository.setSelectedCalendarId(calendarId)
        save()
    }

    /** Requires calendar permission; the UI asks for it before calling this. */
    fun saveEvent() = launchSave { save() }

    /** Runs [block] unless a save is already in progress, so a double tap can't save twice. */
    private fun launchSave(block: suspend () -> Unit) {
        if (saveJob?.isActive == true) return
        saveJob = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("EventConfirmationVM", "Failed to save event", e)
                _saveResult.value = SaveResult.Error("Failed to save event. Please try again.")
            }
        }
    }

    private suspend fun save() {
        val sanitizedTitle = InputValidation.sanitizeTitle(_event.value.title)
        if (sanitizedTitle == null) {
            _saveResult.value = SaveResult.Error("Event title cannot be empty.")
            return
        }
        val currentEvent = _event.value.copy(
            title = sanitizedTitle,
            location = InputValidation.sanitizeLocation(_event.value.location)
        )
        if (!currentEvent.isAllDay && !InputValidation.isValidTimeRange(
                currentEvent.startTime, currentEvent.endTime, currentEvent.endDayOffset
            )
        ) {
            _saveResult.value = SaveResult.Error("End time must be after start time.")
            return
        }

        // The stored calendar may have been removed or become read-only since it was chosen
        val calendarId = preferencesRepository.selectedCalendarId.first()
            ?.takeIf { calendarRepository.canAddTo(it) }
        if (calendarId == null) {
            val calendars = calendarRepository.getCalendars()
            _saveResult.value = if (calendars.isEmpty()) {
                SaveResult.Error("No calendars to add events to on this device.")
            } else {
                SaveResult.NeedsCalendar(calendars)
            }
            return
        }

        val eventId = calendarRepository.insertEvent(calendarId, currentEvent)
        _saveResult.value = if (eventId != null) {
            SaveResult.Success
        } else {
            SaveResult.Error("Failed to save event.")
        }
    }

    fun resetSaveResult() {
        _saveResult.value = SaveResult.Idle
    }

    sealed class SaveResult {
        /** No usable default calendar: the user has to pick one of [calendars] first. */
        data class NeedsCalendar(val calendars: List<CalendarInfo>) : SaveResult()
        data object Idle : SaveResult()
        data object Success : SaveResult()
        data class Error(val message: String) : SaveResult()
    }
}
