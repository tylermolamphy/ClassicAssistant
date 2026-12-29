package net.molamphy.tyler.classicassistant.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.molamphy.tyler.classicassistant.model.CalendarEvent
import net.molamphy.tyler.classicassistant.model.CalendarInfo

class CalendarRepository(private val contentResolver: ContentResolver) {

    /** Visible calendars that events can be added to, so not e.g. public holidays. */
    suspend fun getCalendars(): List<CalendarInfo> = withContext(Dispatchers.IO) {
        val calendars = mutableListOf<CalendarInfo>()
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.CALENDAR_COLOR
        )
        val cursor = contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
            arrayOf("${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}"),
            "${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} ASC"
        )
        cursor?.use {
            while (it.moveToNext()) {
                calendars.add(
                    CalendarInfo(
                        id = it.getLong(0),
                        displayName = it.getString(1) ?: "",
                        accountName = it.getString(2) ?: "",
                        color = it.getInt(3)
                    )
                )
            }
        }
        calendars
    }

    /**
     * Display name of the calendar, or null if it is not on this device or is read-only. Android
     * accepts events for a read-only calendar, but they would never sync.
     */
    suspend fun getCalendarName(calendarId: Long): String? = withContext(Dispatchers.IO) {
        contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, calendarId),
            arrayOf(
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
            ),
            null,
            null,
            null
        )?.use {
            if (it.moveToFirst() && it.getInt(1) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
                it.getString(0).orEmpty()
            } else {
                null
            }
        }
    }

    /** Returns false if the event was already gone. */
    suspend fun deleteEvent(eventId: Long): Boolean = withContext(Dispatchers.IO) {
        contentResolver.delete(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), null, null
        ) > 0
    }

    /** The highest event id on this device, or 0 if there are no events. Null if it can't be read. */
    suspend fun newestEventId(): Long? = withContext(Dispatchers.IO) {
        contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID),
            null,
            null,
            "${CalendarContract.Events._ID} DESC"
        )?.use { if (it.moveToFirst()) it.getLong(0) else 0 }
    }

    /**
     * Event and calendar id of an event with the title and start of [event] that was added after
     * [afterId] and isn't in [except], or null if there is none. It can be in any calendar, as
     * the default may have changed since.
     */
    suspend fun findEvent(event: CalendarEvent, afterId: Long, except: Set<Long>): Pair<Long, Long>? =
        withContext(Dispatchers.IO) {
            contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID),
                "${CalendarContract.Events._ID} > ? AND ${CalendarContract.Events.TITLE} = ? AND " +
                    "${CalendarContract.Events.DTSTART} = ? AND ${CalendarContract.Events.ALL_DAY} = ? AND " +
                    "${CalendarContract.Events.DELETED} = 0",
                arrayOf("$afterId", event.title, "${startMillis(event)}", if (event.isAllDay) "1" else "0"),
                "${CalendarContract.Events._ID} ASC"
            )?.use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getLong(0) to cursor.getLong(1) else null }
                    .firstOrNull { it.first !in except }
            }
        }

    /**
     * Titles of what is already in any calendar on this device during [event], except for the events
     * [except], or null if that can't be read. What doesn't take up time isn't included: all-day
     * events such as birthdays, and those that are declined, cancelled or marked as free.
     */
    suspend fun findOverlapping(event: CalendarEvent, except: Set<Long>): List<String>? = withContext(Dispatchers.IO) {
        if (event.isAllDay) return@withContext emptyList()
        val start = startMillis(event)
        val end = endMillis(event)
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .also { ContentUris.appendId(it, start) }
            .also { ContentUris.appendId(it, end) }
            .build()
        contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.STATUS,
                CalendarContract.Instances.AVAILABILITY,
                CalendarContract.Instances.SELF_ATTENDEE_STATUS
            ),
            "${CalendarContract.Instances.VISIBLE} = 1 AND ${CalendarContract.Instances.ALL_DAY} = 0",
            null,
            "${CalendarContract.Instances.BEGIN} ASC"
        )?.use { cursor ->
            val titles = mutableListOf<String>()
            while (cursor.moveToNext()) {
                val begins = cursor.getLong(2)
                // One without a length still takes up its start. One that only touches this doesn't overlap.
                val overlaps = begins < end && maxOf(cursor.getLong(3), begins + 1) > start
                val takesTime = cursor.getInt(4) != CalendarContract.Events.STATUS_CANCELED &&
                    cursor.getInt(5) != CalendarContract.Events.AVAILABILITY_FREE &&
                    cursor.getInt(6) != CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
                if (overlaps && takesTime && cursor.getLong(0) !in except) titles += cursor.getString(1).orEmpty()
            }
            titles.distinct()
        }
    }

    /** Timed events without an end last an hour. */
    private fun endMillis(event: CalendarEvent): Long {
        val end = event.endTime?.let { event.endDate.atTime(it) } ?: event.startDate.atTime(event.startTime!!).plusHours(1)
        return end.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    /** All-day events start at midnight UTC, others in the phone's time zone. */
    private fun startMillis(event: CalendarEvent): Long {
        val start = if (event.isAllDay) {
            event.startDate.atStartOfDay(ZoneId.of("UTC"))
        } else {
            event.startDate.atTime(event.startTime!!).atZone(ZoneId.systemDefault())
        }
        return start.toInstant().toEpochMilli()
    }

    suspend fun insertEvent(calendarId: Long, event: CalendarEvent): Long? = withContext(Dispatchers.IO) {
        val timeZone = TimeZone.getDefault().id

        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, event.title)
            put(CalendarContract.Events.EVENT_TIMEZONE, timeZone)

            if (event.isAllDay) {
                put(CalendarContract.Events.ALL_DAY, 1)
                // All-day events run from midnight UTC to midnight UTC after the last day
                val end = event.endDate.plusDays(1).atStartOfDay(ZoneId.of("UTC"))
                put(CalendarContract.Events.DTSTART, startMillis(event))
                put(CalendarContract.Events.DTEND, end.toInstant().toEpochMilli())
                put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            } else {
                put(CalendarContract.Events.DTSTART, startMillis(event))
                put(CalendarContract.Events.DTEND, endMillis(event))
            }

            if (event.location.isNotBlank()) {
                put(CalendarContract.Events.EVENT_LOCATION, event.location)
            }
            if (event.description.isNotBlank()) {
                put(CalendarContract.Events.DESCRIPTION, event.description)
            }
        }

        val uri = contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
        val eventId = uri?.lastPathSegment?.toLongOrNull()
        if (eventId != null && event.reminderMinutes != null) {
            contentResolver.insert(
                CalendarContract.Reminders.CONTENT_URI,
                ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventId)
                    put(CalendarContract.Reminders.MINUTES, event.reminderMinutes)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                }
            )
        }
        eventId
    }
}
