package com.tylermolamphy.classicassistant.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.model.CalendarInfo
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    suspend fun canAddTo(calendarId: Long): Boolean = getCalendarName(calendarId) != null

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
        val zoneId = ZoneId.systemDefault()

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
                val start = event.startDate.atTime(event.startTime!!)
                val end   = event.endTime?.let { event.endDate.atTime(it) } ?: start.plusHours(1)
                put(CalendarContract.Events.DTSTART, startMillis(event))
                put(CalendarContract.Events.DTEND, end.atZone(zoneId).toInstant().toEpochMilli())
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
