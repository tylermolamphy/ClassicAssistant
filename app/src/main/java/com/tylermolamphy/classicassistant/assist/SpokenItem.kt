package com.tylermolamphy.classicassistant.assist

import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.network.TickTickTask
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/**
 * What the user asked to add. Dates and times are ISO strings so the item can be stored.
 * An event always has a [date]; without a [startTime] it is all-day. For a task, [date] and
 * [startTime] are when it is due.
 */
@Serializable
data class SpokenItem(
    val type: Type,
    val title: String,
    val date: String? = null,
    val startTime: String? = null,
    val endTime: String? = null,
    val endDayOffset: Long = 0,
    val location: String = "",
    val notes: String = ""
) {
    enum class Type { EVENT, TASK }

    fun toCalendarEvent(description: String): CalendarEvent = CalendarEvent(
        title = title,
        startDate = LocalDate.parse(requireNotNull(date)),
        startTime = startTime?.let(LocalTime::parse),
        endTime = endTime?.let(LocalTime::parse),
        location = location,
        description = description,
        isAllDay = startTime == null,
        endDayOffset = endDayOffset
    )

    fun toTask(zone: ZoneId, projectId: String?): TickTickTask {
        val due = date?.let {
            LocalDate.parse(it)
                .atTime(startTime?.let(LocalTime::parse) ?: LocalTime.MIDNIGHT)
                .atZone(zone)
                .format(TICKTICK_DATE)
        }
        return TickTickTask(
            projectId = projectId,
            title = title,
            content = notes.ifBlank { null },
            isAllDay = if (due != null) startTime == null else null,
            startDate = due,
            dueDate = due,
            timeZone = if (due != null) zone.id else null
        )
    }

    /** One-line summary of when it happens, or null for a task with no due date. */
    fun describeWhen(is24Hour: Boolean): String? {
        val start = date?.let(LocalDate::parse) ?: return null
        val timeFormat = if (is24Hour) TIME_24H else TIME_12H
        val from = startTime?.let { LocalTime.parse(it).format(timeFormat) }
        val to = endTime?.let { LocalTime.parse(it).format(timeFormat) }
        val lastDay = if (endDayOffset > 0) start.plusDays(endDayOffset).format(DATE) else null
        return buildString {
            append(start.format(DATE))
            if (from != null) append(" · ").append(from)
            if (to != null || lastDay != null) {
                append(" – ").append(listOfNotNull(lastDay, to).joinToString(" "))
            }
        }
    }

    private companion object {
        val TICKTICK_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ")
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d")
        val TIME_12H: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a")
        val TIME_24H: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
