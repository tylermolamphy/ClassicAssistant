package com.tylermolamphy.classicassistant.assist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.tylermolamphy.classicassistant.data.CalendarRepository
import com.tylermolamphy.classicassistant.data.PreferencesRepository
import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.network.OpenRouterClient
import com.tylermolamphy.classicassistant.network.ServiceException
import com.tylermolamphy.classicassistant.network.TickTickClient
import com.tylermolamphy.classicassistant.network.defaultHttpClient
import java.io.File
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient

/** Builds the voice assistant's parts. UI tests replace the microphone and network. */
object AssistGraph {
    @VisibleForTesting
    var httpClient: OkHttpClient = defaultHttpClient()

    @VisibleForTesting
    var recorderFactory: (Context) -> VoiceRecorder = ::MicrophoneRecorder

    @VisibleForTesting
    var clockFactory: (Context) -> ClockApp = ::DeviceClock

    @Volatile
    private var store: CaptureStore? = null

    fun captureStore(context: Context): CaptureStore = store ?: synchronized(this) {
        store ?: CaptureStore(File(context.applicationContext.noBackupFilesDir, "captures")).also { store = it }
    }

    @Volatile
    private var log: AssistLog? = null

    fun log(context: Context): AssistLog = log ?: synchronized(this) {
        val app = context.applicationContext
        log ?: AssistLog(File(app.noBackupFilesDir, "log"), onNewEntry = { LogCleaner.schedule(app) }).also { log = it }
    }

    fun openRouter(key: String) = OpenRouterClient(httpClient, key)

    fun tickTick(token: String) = TickTickClient(httpClient, token)

    /** [onScreen] is whether the assistant is open, which setting timers and alarms needs. */
    fun processor(context: Context, onScreen: Boolean = false): CaptureProcessor {
        val app = context.applicationContext
        val preferences = PreferencesRepository(app)
        return CaptureProcessor(
            store = captureStore(app),
            log = log(app),
            events = DeviceCalendar(app, preferences),
            config = { preferences.voiceConfig.first() },
            openRouter = ::openRouter,
            tickTick = ::tickTick,
            clock = if (onScreen) clockFactory(app) else null
        )
    }
}

internal fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

internal fun Context.hasCalendarPermission(): Boolean =
    hasPermission(Manifest.permission.READ_CALENDAR) && hasPermission(Manifest.permission.WRITE_CALENDAR)

/** Saves to the calendar chosen in Settings. */
private class DeviceCalendar(
    private val context: Context,
    private val preferences: PreferencesRepository
) : EventStore {
    private val calendars = CalendarRepository(context.contentResolver)

    override suspend fun save(event: CalendarEvent): Pair<Long, String> {
        requirePermission()
        val calendarId = preferences.selectedCalendarId.first()
        val name = calendarId?.let { calendars.getCalendarName(it) }
            ?: throw ServiceException("Choose a calendar in Settings to save events.", retryable = false)
        val eventId = calendars.insertEvent(calendarId, event)
            ?: throw ServiceException("The calendar didn't accept the event.", retryable = true)
        return eventId to name
    }

    override suspend fun newestId(): Long {
        requirePermission()
        return calendars.newestEventId()
            ?: throw ServiceException("The calendar couldn't be read.", retryable = true)
    }

    override suspend fun find(event: CalendarEvent, afterId: Long, except: Set<Long>): Pair<Long, String>? {
        requirePermission()
        val (eventId, calendarId) = calendars.findEvent(event, afterId, except) ?: return null
        return eventId to calendars.getCalendarName(calendarId).orEmpty()
    }

    override suspend fun overlapping(event: CalendarEvent, except: Set<Long>): List<String> {
        requirePermission()
        return calendars.findOverlapping(event, except)
            ?: throw ServiceException("The calendar couldn't be read.", retryable = true)
    }

    private fun requirePermission() {
        if (!context.hasCalendarPermission()) {
            throw ServiceException("Allow calendar access in Settings first.", retryable = false)
        }
    }

    override suspend fun delete(eventId: Long): Boolean {
        requirePermission()
        return calendars.deleteEvent(eventId)
    }
}
