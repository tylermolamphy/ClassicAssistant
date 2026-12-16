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
            "${CalendarContract.Calendars.VISIBLE} = 1",
            null,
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

    suspend fun calendarExists(calendarId: Long): Boolean = getCalendarName(calendarId) != null

    /** Display name of the calendar, or null if it is not on this device. */
    suspend fun getCalendarName(calendarId: Long): String? = withContext(Dispatchers.IO) {
        contentResolver.query(
            ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, calendarId),
            arrayOf(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { if (it.moveToFirst()) it.getString(0).orEmpty() else null }
    }

    /** Returns false if the event was already gone. */
    suspend fun deleteEvent(eventId: Long): Boolean = withContext(Dispatchers.IO) {
        contentResolver.delete(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), null, null
        ) > 0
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
                val utc = ZoneId.of("UTC")
                val start = event.startDate.atStartOfDay(utc)
                val end   = event.endDate.plusDays(1).atStartOfDay(utc)
                put(CalendarContract.Events.DTSTART, start.toInstant().toEpochMilli())
                put(CalendarContract.Events.DTEND, end.toInstant().toEpochMilli())
                put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            } else {
                val start = event.startDate.atTime(event.startTime!!)
                val end   = event.endTime?.let { event.endDate.atTime(it) } ?: start.plusHours(1)
                put(CalendarContract.Events.DTSTART, start.atZone(zoneId).toInstant().toEpochMilli())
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
