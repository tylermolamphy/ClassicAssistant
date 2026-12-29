package net.molamphy.tyler.classicassistant.assist

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.Serializable
import net.molamphy.tyler.classicassistant.model.CalendarEvent
import net.molamphy.tyler.classicassistant.network.TickTickSubtask
import net.molamphy.tyler.classicassistant.network.TickTickTask

/**
 * What the user asked to add. Dates and times are ISO strings so the item can be stored.
 * An event always has a [date]; without a [startTime] it is all-day. For a task, [date] and
 * [startTime] are when it is due. For an alarm they are when it rings, unless it repeats on
 * [repeatDays]. A timer only has [seconds]. The [title] of a timer or alarm is blank if it wasn't named.
 * An idea is a task that was talked through at length: it gets everything that was said as its description,
 * and may have [subtasks].
 * [corrected] has what a [WordCorrection] put into the recording, whether or not this item uses it.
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
    val notes: String = "",
    val seconds: Int? = null,
    val repeatDays: Set<DayOfWeek> = emptySet(),
    val corrected: Set<String> = emptySet(),
    val isIdea: Boolean = false,
    val subtasks: List<Subtask> = emptyList()
) {
    /** Something to do for an idea. [date] and [startTime] are when it is due, as for a task. */
    @Serializable
    data class Subtask(val title: String, val date: String? = null, val startTime: String? = null)

    enum class Type { EVENT, TASK, TIMER, ALARM }

    /** Timers and alarms are handed to the Clock app, and only make sense right away. */
    val isForClock: Boolean get() = type == Type.TIMER || type == Type.ALARM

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

    /** An event that reminds the user at the time of this alarm. */
    fun alarmAsCalendarEvent(): CalendarEvent {
        val start = LocalDate.parse(requireNotNull(date)).atTime(LocalTime.parse(requireNotNull(startTime)))
        val end = start.plusMinutes(15)
        return CalendarEvent(
            title = title.ifBlank { "Alarm" },
            startDate = start.toLocalDate(),
            startTime = start.toLocalTime(),
            endTime = end.toLocalTime(),
            endDayOffset = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate()),
            reminderMinutes = 0
        )
    }

    /** [transcript] is everything that was said, which only an idea keeps. */
    fun toTask(zone: ZoneId, projectId: String?, transcript: String? = null): TickTickTask {
        val due = dueDate(date, startTime, zone)
        val description = (if (isIdea) transcript else null) ?: notes.ifBlank { null }
        val items = subtasks.mapIndexed { index, subtask ->
            val subtaskDue = dueDate(subtask.date, subtask.startTime, zone)
            TickTickSubtask(
                title = subtask.title,
                sortOrder = index.toLong(),
                isAllDay = if (subtaskDue != null) subtask.startTime == null else null,
                startDate = subtaskDue,
                timeZone = if (subtaskDue != null) zone.id else null
            )
        }.ifEmpty { null }
        return TickTickTask(
            projectId = projectId,
            title = title,
            // TickTick has another field for the description of a task with subtasks
            content = description.takeIf { items == null },
            desc = description.takeIf { items != null },
            isAllDay = if (due != null) startTime == null else null,
            startDate = due,
            dueDate = due,
            timeZone = if (due != null) zone.id else null,
            items = items
        )
    }

    private fun dueDate(date: String?, time: String?, zone: ZoneId): String? = date?.let {
        LocalDate.parse(it).atTime(time?.let(LocalTime::parse) ?: LocalTime.MIDNIGHT).atZone(zone).format(TICKTICK_DATE)
    }

    /** Such as "3 subtasks", or null if there are none. */
    fun describeSubtasks(): String? = when (subtasks.size) {
        0 -> null
        1 -> "1 subtask"
        else -> "${subtasks.size} subtasks"
    }

    /** One-line summary of when it happens or how long it takes, or null for a task with no due date. */
    fun describeWhen(is24Hour: Boolean): String? {
        if (type == Type.TIMER) return seconds?.let(::describeDuration)
        val timeFormat = if (is24Hour) TIME_24H else TIME_12H
        if (repeatDays.isNotEmpty()) {
            return listOfNotNull(
                describeDays(repeatDays), startTime?.let { LocalTime.parse(it).format(timeFormat) }
            ).joinToString(" · ")
        }
        val start = date?.let(LocalDate::parse) ?: return null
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

    private fun describeDuration(seconds: Int): String = listOf(
        seconds / 3600 to "hour", seconds / 60 % 60 to "minute", seconds % 60 to "second"
    ).filter { it.first > 0 }.joinToString(" ") { (count, unit) -> if (count == 1) "1 $unit" else "$count ${unit}s" }

    private fun describeDays(days: Set<DayOfWeek>): String = when (days) {
        DayOfWeek.entries.toSet() -> "Every day"
        WEEKEND -> "Weekends"
        DayOfWeek.entries.toSet() - WEEKEND -> "Weekdays"
        else -> days.sorted().joinToString(", ") { it.getDisplayName(TextStyle.SHORT, Locale.getDefault()) }
    }

    private companion object {
        val WEEKEND = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        val TICKTICK_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ")
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d")
        val TIME_12H: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a")
        val TIME_24H: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
