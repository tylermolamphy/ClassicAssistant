package net.molamphy.tyler.classicassistant.model

import java.time.LocalDate
import java.time.LocalTime

data class CalendarEvent(
    val title: String = "",
    val startDate: LocalDate = LocalDate.now(),
    val startTime: LocalTime? = null,
    val endTime: LocalTime? = null,
    val location: String = "",
    val description: String = "",
    val isAllDay: Boolean = false,
    /** Days between [startDate] and the day [endTime] falls on (1 = ends the next day). */
    val endDayOffset: Long = 0,
    /** Minutes before the start to remind the user, or null to leave reminders to the calendar. */
    val reminderMinutes: Int? = null
) {
    val endDate: LocalDate get() = startDate.plusDays(endDayOffset)
}
