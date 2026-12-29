package net.molamphy.tyler.classicassistant

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.CalendarContract
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isNotDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkManager
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.AssistActivity
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.AssistSounds
import net.molamphy.tyler.classicassistant.assist.AssistState
import net.molamphy.tyler.classicassistant.assist.AssistViewModel
import net.molamphy.tyler.classicassistant.assist.CaptureWorker
import net.molamphy.tyler.classicassistant.assist.ClockApp
import net.molamphy.tyler.classicassistant.assist.DeviceClock
import net.molamphy.tyler.classicassistant.assist.Entry
import net.molamphy.tyler.classicassistant.assist.MicrophoneRecorder
import net.molamphy.tyler.classicassistant.assist.Outcome
import net.molamphy.tyler.classicassistant.assist.SavedRef
import net.molamphy.tyler.classicassistant.assist.SpokenItem
import net.molamphy.tyler.classicassistant.assist.VoiceRecorder
import net.molamphy.tyler.classicassistant.assist.WordCorrection
import net.molamphy.tyler.classicassistant.assist.applyTo
import net.molamphy.tyler.classicassistant.data.CalendarRepository
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.defaultHttpClient
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the assistant screen with a fake microphone and network, but the device's real calendar. */
@RunWith(AndroidJUnit4::class)
class VoiceAssistantTest {

    @get:Rule(order = 0)
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_CALENDAR,
        Manifest.permission.WRITE_CALENDAR,
        Manifest.permission.RECORD_AUDIO
    )

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = PreferencesRepository(context)
    private var calendarId = -1L

    @Volatile private var online = true
    @Volatile private var items = listOf<JSONObject>()
    @Volatile private var tickTickUp = true
    private val clockCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** Held closed to keep the recording from being sent, or its transcript from arriving. */
    @Volatile private var sendGate = CountDownLatch(0)
    @Volatile private var replyGate = CountDownLatch(0)
    /** Held closed to keep the text model from answering. */
    @Volatile private var understandGate = CountDownLatch(0)
    /** Held closed to keep listening. */
    @Volatile private var recordGate = CountDownLatch(0)
    private val taskCount = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var recording: ByteArray? = byteArrayOf(1, 2, 3)
    @Volatile private var heard = "what I said"
    /** What the text model was last asked to understand. */
    @Volatile private var understood = ""
    private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val fakeServices = Interceptor { chain ->
        val request = chain.request()
        requests += "${request.method} ${request.url.encodedPath}"
        if (!online) throw IOException("offline")
        if (!tickTickUp && request.url.host == "api.ticktick.com") throw IOException("TickTick is down")
        if (request.url.encodedPath.endsWith("/audio/transcriptions")) {
            sendGate.await(10, TimeUnit.SECONDS)
            request.body!!.writeTo(Buffer())
            replyGate.await(10, TimeUnit.SECONDS)
        }
        if (request.url.encodedPath.endsWith("/chat/completions")) {
            val sent = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            understood = JSONObject(sent).getJSONArray("messages").getJSONObject(1).getString("content")
            understandGate.await(10, TimeUnit.SECONDS)
        }
        val body = when {
            request.url.encodedPath.endsWith("/audio/transcriptions") -> JSONObject().put("text", heard).toString()
            request.url.encodedPath.endsWith("/chat/completions") -> JSONObject().put(
                "choices",
                JSONArray().put(JSONObject().put("message", JSONObject().put("content", JSONObject().put("items", JSONArray(items)).toString())))
            ).toString()
            request.url.encodedPath.endsWith("/task") -> """{"id":"t${taskCount.incrementAndGet()}","projectId":"inbox1"}"""
            else -> "{}"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }

    @Before
    fun setUp() {
        calendarId = context.contentResolver.insert(
            asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
            ContentValues().apply {
                put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Voice Test")
                put(CalendarContract.Calendars.NAME, "Voice Test")
                put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
                put(CalendarContract.Calendars.OWNER_ACCOUNT, ACCOUNT)
                put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
                put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(CalendarContract.Calendars.VISIBLE, 1)
                put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            }
        )!!.lastPathSegment!!.toLong()
        runBlocking {
            preferences.setSelectedCalendarId(calendarId)
            preferences.setOpenRouterKey("test-key")
            preferences.setTickTickToken("test-token")
            preferences.setWordCorrections { emptyList() }
        }
        AssistGraph.httpClient = OkHttpClient.Builder().addInterceptor(fakeServices).build()
        AssistGraph.recorderFactory = {
            object : VoiceRecorder {
                override suspend fun record(onLevel: (Float) -> Unit, stopRequested: () -> Boolean): ByteArray? {
                    delay(300)
                    while (recordGate.count > 0 && !stopRequested()) delay(20)
                    return recording
                }
            }
        }
        AssistGraph.clockFactory = {
            object : ClockApp {
                override suspend fun startTimer(seconds: Int, label: String) { clockCalls += "timer $seconds" }
                override suspend fun setAlarm(time: LocalTime, repeatDays: Set<DayOfWeek>, label: String) {
                    clockCalls += "alarm $time"
                }
            }
        }
        clearPending()
    }

    @After
    fun tearDown() {
        clearPending()
        AssistGraph.httpClient = defaultHttpClient()
        AssistGraph.recorderFactory = ::MicrophoneRecorder
        AssistGraph.clockFactory = ::DeviceClock
        context.contentResolver.delete(
            asSyncAdapter(CalendarContract.Calendars.CONTENT_URI).buildUpon().appendPath("$calendarId").build(),
            null, null
        )
        runBlocking {
            preferences.setOpenRouterKey(null)
            preferences.setTickTickToken(null)
            preferences.setWordCorrections { emptyList() }
        }
    }

    private fun clearPending() {
        WorkManager.getInstance(context).cancelUniqueWork(CaptureWorker.WORK_NAME).result.get()
        AssistGraph.captureStore(context).run { list().forEach { remove(it.id) } }
        context.noBackupFilesDir.resolve("log").deleteRecursively()
    }

    private fun asSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    private fun eventTitles(): List<String> = context.contentResolver.query(
        CalendarContract.Events.CONTENT_URI,
        arrayOf(CalendarContract.Events.TITLE),
        "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DELETED} = 0",
        arrayOf("$calendarId"),
        null
    )!!.use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }

    private fun launch(): ActivityScenario<AssistActivity> = ActivityScenario.launch(
        Intent(Intent.ACTION_ASSIST).setClass(context, AssistActivity::class.java)
    )

    private fun waitForText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    /** A part of the panel. Being clickable, the panel hides its parts' tags from the merged tree. */
    private fun panelPart(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun task(title: String) = JSONObject(mapOf("type" to "task", "title" to title))

    private fun dentist() = JSONObject(
        mapOf("type" to "event", "title" to "Dentist", "start_date" to LocalDate.now().plusDays(1).toString(), "start_time" to "15:00")
    )

    @Test
    fun event_isSaved_shown_andScreenCloses() {
        items = listOf(dentist())
        launch().use { scenario ->
            waitForText("Event added to Voice Test")
            compose.onNodeWithText("Dentist").assertExists()
            assertEquals(listOf("Dentist"), eventTitles())
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    /** Stores a recording as it is left if the app is killed around saving [entries], then retries it. */
    private suspend fun resume(vararg entries: Entry): Outcome.Saved {
        val store = AssistGraph.captureStore(context)
        val capture = store.add(byteArrayOf(1, 2, 3), ZonedDateTime.now())
        store.update(capture.copy(transcript = "what I said", entries = entries.toList()))
        return AssistGraph.processor(context).process(capture.id) as Outcome.Saved
    }

    private fun spokenEvent(title: String, startTime: String?) =
        SpokenItem(SpokenItem.Type.EVENT, title, LocalDate.now().plusDays(1).toString(), startTime)

    @Test
    fun interruptedEvents_areFound_notAddedTwice() = runBlocking {
        val calendars = CalendarRepository(context.contentResolver)
        val items = listOf(spokenEvent("Dentist", "15:00"), spokenEvent("Holiday", null))
        val before = calendars.newestEventId()
        val ids = items.map { calendars.insertEvent(calendarId, it.toCalendarEvent(""))!! }

        val saved = resume(*items.map { Entry(it, eventsBefore = before) }.toTypedArray()).items
        assertEquals(ids.map { SavedRef.Event(it) }, saved.map { it.ref })
        assertEquals(listOf("Voice Test", "Voice Test"), saved.map { it.destination })
        assertEquals(listOf("Dentist", "Holiday"), eventTitles().sorted())
    }

    @Test
    fun interruptedEvent_isAdded_ifOnlyOthersLikeItExist() = runBlocking {
        val calendars = CalendarRepository(context.contentResolver)
        val item = spokenEvent("Dentist", "15:00")
        calendars.insertEvent(calendarId, item.toCalendarEvent(""))
        val before = calendars.newestEventId()
        val other = calendars.insertEvent(calendarId, spokenEvent("Dentist", "14:00").toCalendarEvent(""))!!

        val ref = resume(Entry(item, eventsBefore = before, addAnyway = true)).items.single().ref as SavedRef.Event
        assertTrue(ref.eventId > other)
        assertEquals(3, eventTitles().size)
    }

    /** Plays silence as a music app would, and runs [block] with the audio focus changes it is told about. */
    private fun withMusic(playing: Boolean, block: (List<Int>) -> Unit) {
        val audio = context.getSystemService(AudioManager::class.java)
        val changes = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ changes += it }, android.os.Handler(android.os.Looper.getMainLooper()))
            .build()
        val silence = ShortArray(44_100)
        val format = AudioFormat.Builder().setSampleRate(44_100)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(silence.size * 2).build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(focus))
            if (playing) {
                track.write(silence, 0, silence.size)
                track.setLoopPoints(0, silence.size, -1)
                track.play()
            }
            compose.waitUntil(10_000) { audio.isMusicActive == playing }
            block(changes)
        } finally {
            track.release()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    @Test
    fun musicOnSpeaker_isPaused_untilDone() {
        items = listOf(dentist())
        replyGate = CountDownLatch(1)
        withMusic(playing = true) { changes ->
            launch().use {
                compose.waitUntil(10_000) { requests.any { it.endsWith("/audio/transcriptions") } }
                compose.waitUntil(10_000) { changes.isNotEmpty() }
                assertEquals(listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT), changes)
                replyGate.countDown()
                waitForText("Event added to Voice Test")
                compose.waitUntil(10_000) { changes.size == 2 }
                assertEquals(AudioManager.AUDIOFOCUS_GAIN, changes.last())
            }
        }
    }

    @Test
    fun musicOnSpeaker_resumes_whenAssistantIsLeftEarly() {
        replyGate = CountDownLatch(1)
        withMusic(playing = true) { changes ->
            launch().use { compose.waitUntil(10_000) { changes.isNotEmpty() } }
            compose.waitUntil(10_000) { changes.size == 2 }
            assertEquals(listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_GAIN), changes)
            replyGate.countDown()
        }
    }

    @Test
    fun otherApps_areLeftAlone_whenNothingPlays() {
        items = listOf(dentist())
        withMusic(playing = false) { changes ->
            launch().use { waitForText("Event added to Voice Test") }
            assertEquals(emptyList<Int>(), changes)
        }
    }

    @Test
    fun sendingAndWaiting_areShownSeparately() {
        items = listOf(dentist())
        sendGate = CountDownLatch(1)
        replyGate = CountDownLatch(1)
        launch().use {
            compose.waitUntil(10_000) { panelPart("sendingWave").isDisplayed() }
            panelPart("replyStream").assertDoesNotExist()
            sendGate.countDown()
            compose.waitUntil(5_000) { panelPart("replyStream").isDisplayed() }
            compose.waitUntil(5_000) { panelPart("sendingWave").isNotDisplayed() }
            replyGate.countDown()
            waitForText("Event added to Voice Test")
        }
    }

    @Test
    fun onlyGoingBack_closesThePanel() {
        recording = null
        launch().use { scenario ->
            waitForText("Didn't hear anything")
            // Touching the panel stops it from closing by itself
            compose.onNodeWithText("Didn't hear anything").performClick()
            compose.onNodeWithTag("assistScreen").performTouchInput { click(Offset(centerX, height * 0.1f)) }
            compose.mainClock.advanceTimeBy(1_000)
            Thread.sleep(1_000)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            compose.onNodeWithText("Didn't hear anything").assertIsDisplayed()

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    private fun timer(duration: String) = JSONObject(mapOf("type" to "timer", "title" to "", "duration" to duration))

    @Test
    fun timer_isStarted_andCantBeUndone() {
        items = listOf(timer("00:10:00"))
        launch().use {
            waitForText("Timer started")
            compose.onNodeWithText("10 minutes").assertExists()
            compose.onNodeWithText("Open Clock").assertExists()
            compose.onNodeWithText("Undo").assertDoesNotExist()
            compose.onNodeWithText("Undo all").assertDoesNotExist()
        }
        assertEquals(listOf("timer 600"), clockCalls.toList())
    }

    /** Distance in dp from the bottom of the "Open Clock" button to the top of the navigation bar. */
    private fun roomUnderButtons(scenario: ActivityScenario<AssistActivity>): Float {
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Open Clock").fetchSemanticsNodes().isNotEmpty() }
        val button = compose.onNodeWithText("Open Clock").fetchSemanticsNode()
        val panel = panelPart("assistPanel").fetchSemanticsNode()
        var navigationBar = 0
        scenario.onActivity {
            navigationBar = ViewCompat.getRootWindowInsets(it.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        }
        return (panel.boundsInRoot.bottom - navigationBar - button.boundsInRoot.bottom) / button.layoutInfo.density.density
    }

    @Test
    fun alarm_leavesRoomForTheClockAppsToast() {
        // Alarms more than a day ahead go to the calendar instead
        val at = LocalDateTime.now().plusHours(2).truncatedTo(ChronoUnit.MINUTES)
        items = listOf(
            JSONObject(mapOf("type" to "alarm", "title" to "", "start_date" to at.toLocalDate().toString(), "start_time" to at.toLocalTime().toString()))
        )
        launch().use { scenario ->
            // The toast reaches about 106 dp above the navigation bar
            val room = roomUnderButtons(scenario)
            assertTrue("$room dp", room >= 120f)
        }
        assertEquals(listOf("alarm ${at.toLocalTime()}"), clockCalls.toList())
    }

    @Test
    fun timer_needsNoRoomForAToast() {
        items = listOf(timer("00:10:00"))
        launch().use { scenario ->
            // The Clock app shows no toast for a timer
            val room = roomUnderButtons(scenario)
            assertTrue("$room dp", room < 48f)
            assertFalse(partIsShown("alarmToastClearance"))
        }
    }

    @Test
    fun undoAll_leavesTheTimerAlone() {
        items = listOf(timer("00:10:00"), dentist())
        launch().use {
            waitForText("2 items added")
            compose.onNodeWithContentDescription("Open Clock for Timer").assertExists()
            compose.onNodeWithText("Undo all").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription("Removed Dentist").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("10 minutes", substring = true).assertExists()
        }
        assertTrue(eventTitles().isEmpty())
    }

    @Test
    fun alarmTooFarAhead_canGoToTheCalendar() {
        val day = LocalDate.now().plusDays(3).toString()
        items = listOf(JSONObject(mapOf("type" to "alarm", "title" to "", "start_date" to day, "start_time" to "07:00")))
        launch().use {
            waitForText("Alarm not set")
            assertTrue(clockCalls.isEmpty())
            compose.onNodeWithText("Add to calendar").performClick()
            waitForText("Event added to Voice Test")
            assertEquals(listOf("Alarm"), eventTitles())
            compose.onNodeWithText("Undo").performClick()
            waitForText("Removed")
        }
        assertTrue(eventTitles().isEmpty())
    }

    @Test
    fun undo_removesTheEvent() {
        items = listOf(dentist())
        launch().use {
            waitForText("Undo")
            compose.onNodeWithText("Undo").performClick()
            waitForText("Removed")
            assertTrue(eventTitles().isEmpty())
        }
    }

    /** Nothing may move while a finger is on the panel: a button that slides away ignores the tap. */
    @Test
    fun undo_worksWithASlowTapOnTheEdge() {
        items = listOf(dentist())
        launch().use {
            waitForText("Undo")
            compose.waitForIdle()
            val edge = compose.onNodeWithText("Undo").fetchSemanticsNode().boundsInRoot.run { Offset(right - width * 0.1f, center.y) }
            // Touches the whole screen, as the finger would follow the button if it was what's touched
            compose.onNodeWithTag("assistScreen").performTouchInput { down(edge) }
            compose.waitForIdle()
            // A real finger never keeps perfectly still, and it's a move that cancels the tap
            compose.onNodeWithTag("assistScreen").performTouchInput {
                move()
                up()
            }
            waitForText("Removed")
            assertTrue(eventTitles().isEmpty())
        }
    }

    @Test
    fun task_goesToTickTick_andUndoDeletesIt() {
        items = listOf(task("Buy milk"))
        launch().use {
            waitForText("Task added to Inbox")
            assertTrue(requests.toString(), "POST /open/v1/task" in requests)
            compose.onNodeWithText("Undo").performClick()
            waitForText("Removed")
            assertTrue(requests.toString(), "DELETE /open/v1/project/inbox1/task/t1" in requests)
            assertTrue(eventTitles().isEmpty())
        }
    }

    @Test
    fun idea_showsItsSubtasks_andIsUndoneAsOne() {
        val subtasks = JSONArray(listOf("Measure it", "Call Bob").map { JSONObject(mapOf("title" to it)) })
        items = listOf(JSONObject(mapOf("type" to "idea", "title" to "Garage workshop", "subtasks" to subtasks)))
        launch().use {
            waitForText("Task added to Inbox")
            compose.onNodeWithText("Garage workshop").assertExists()
            compose.onNodeWithText("2 subtasks").assertExists()
            compose.onNodeWithText("Undo").performClick()
            waitForText("Removed")
            assertEquals(1, requests.count { it.startsWith("DELETE ") })
        }
    }

    @Test
    fun severalItems_canBeUndoneOneByOne() {
        items = listOf(task("Do dishes"), dentist(), task("Take out trash"))
        launch().use {
            waitForText("3 items added")
            assertEquals(listOf("Dentist"), eventTitles())
            compose.onNodeWithContentDescription("Undo Do dishes").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription("Removed Do dishes").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf("DELETE /open/v1/project/inbox1/task/t1"), requests.filter { it.startsWith("DELETE") })
            assertEquals(listOf("Dentist"), eventTitles())

            compose.onNodeWithContentDescription("Undo Dentist").performClick()
            compose.waitUntil(10_000) { eventTitles().isEmpty() }
            compose.onNodeWithContentDescription("Undo Take out trash").performClick()
            waitForText("Removed")
        }
    }

    @Test
    fun severalItems_undoAllRemovesEverything() {
        items = (1..8).map { task("Task $it") } + dentist()
        launch().use {
            waitForText("9 items added")
            compose.onNodeWithText("Undo all").assertIsDisplayed().performClick()
            // Each row says this once it is removed, so the first one doesn't mean that all are
            waitForText("Removed")
            compose.waitUntil(10_000) {
                requests.count { it.startsWith("DELETE") } == 8 && eventTitles().isEmpty()
            }
        }
    }

    @Test
    fun severalItems_cardClosesByItself() {
        items = listOf(task("Do dishes"), task("Take out trash"))
        launch().use { scenario ->
            waitForText("2 tasks added to Inbox")
            compose.waitUntil(15_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertTrue(requests.none { it.startsWith("DELETE") })
    }

    @Test
    fun partlyOffline_savesTheRest_andUndoAllCancelsWhatIsLeft() {
        items = listOf(task("Buy milk"), dentist())
        tickTickUp = false
        launch().use {
            waitForText("1 more item will be added when the connection works again.")
            assertEquals(listOf("Dentist"), eventTitles())
            assertEquals(1, AssistGraph.captureStore(context).list().size)
            compose.onNodeWithText("Undo all").performClick()
            waitForText("Removed")
        }
        assertTrue(eventTitles().isEmpty())
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    @Test
    fun undoAll_alsoRemovesWhatWasAddedInTheBackground() {
        items = listOf(task("Buy milk"), dentist())
        tickTickUp = false
        launch().use {
            waitForText("1 more item will be added when the connection works again.")
            tickTickUp = true
            // What the background retry does
            val id = AssistGraph.captureStore(context).list().single().id
            assertEquals(1, runBlocking { AssistGraph.processor(context).process(id) as Outcome.Saved }.items.size)
            compose.onNodeWithText("Undo all").performClick()
            waitForText("Removed")
        }
        assertTrue(eventTitles().isEmpty())
        assertEquals(1, requests.count { it.startsWith("DELETE") && it.endsWith("/t1") })
    }

    @Test
    fun failedUndo_isExplained_andCanBeRetried() {
        items = listOf(task("Do dishes"), task("Take out trash"))
        launch().use {
            waitForText("2 tasks added to Inbox")
            tickTickUp = false
            compose.onNodeWithText("Undo all").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Couldn't undo.", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size == 2
            }
            tickTickUp = true
            compose.onNodeWithText("Undo all").performClick()
            waitForText("Removed")
        }
    }

    @Test
    fun offline_recordingIsKept_andAddedLater() {
        items = listOf(dentist())
        online = false
        launch().use { waitForText("Saved for later") }
        assertEquals(1, AssistGraph.captureStore(context).list().size)
        assertTrue(eventTitles().isEmpty())

        online = true
        CaptureWorker.enqueue(context)
        compose.waitUntil(30_000) { eventTitles() == listOf("Dentist") }
        compose.waitUntil(5_000) { AssistGraph.captureStore(context).list().isEmpty() }
    }

    @Test
    fun silence_addsNothing() {
        recording = null
        launch().use { waitForText("Didn't hear anything") }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun missingKey_explainsWhatToDo() {
        runBlocking { preferences.setOpenRouterKey(null) }
        launch().use {
            waitForText("Add your OpenRouter key first.")
            compose.onNodeWithText("Open settings").assertExists()
        }
    }

    /** Holds the animations and draws one frame at a time until [done], calling [onFrame] after each. */
    private fun eachFrame(done: () -> Boolean, onFrame: () -> Unit = {}) {
        compose.mainClock.autoAdvance = false
        repeat(1_500) {
            compose.mainClock.advanceTimeByFrame()
            // The rest of the app runs in real time
            Thread.sleep(5)
            onFrame()
            if (done()) return
        }
        throw AssertionError("Still not done after 1500 frames")
    }

    private fun partIsShown(tag: String) =
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun panelHeight(): Float =
        panelPart("assistPanel").fetchSemanticsNode().run { size.height / layoutInfo.density.density }

    @Test
    fun listening_appearsOnceAndStays() {
        recording = null
        launch().use {
            waitForText("Try again")
            recording = byteArrayOf(1, 2, 3)
            recordGate = CountDownLatch(1)
            compose.mainClock.autoAdvance = false
            val timesShown = mutableListOf<Int>()
            var framesLeft = 60
            eachFrame(done = { timesShown.last() > 0 && --framesLeft == 0 }) {
                timesShown += compose.onAllNodesWithContentDescription("Listening", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size
                // Once is enough, even if the sound that comes with the message is still playing
                if (timesShown.size == 1) compose.onNodeWithText("Try again").performSemanticsAction(SemanticsActions.OnClick)
            }
            recordGate.countDown()
            // Getting ready looked the same as listening, so one was faded out while the other faded in
            assertEquals("$timesShown", 1, timesShown.max())
            assertEquals("$timesShown", timesShown.sorted(), timesShown)
        }
    }

    /** The sound for a failed recording can start just as the screen is closed. */
    @Test
    fun sound_startedAfterTheScreenClosed_doesNothing() = runBlocking {
        val closed = launch(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
            cancel()
            AssistSounds(context).play(R.raw.assist_problem)
        }
        closed.join()
        assertTrue(closed.isCancelled)
    }

    private fun words(): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.map { it.text }

    @Test
    fun panel_staysSmallAndWordless_untilSomethingIsAdded() {
        items = listOf(dentist())
        recordGate = CountDownLatch(1)
        replyGate = CountDownLatch(1)
        understandGate = CountDownLatch(1)
        launch().use {
            compose.waitUntil(10_000) { partIsShown("listeningDots") }
            compose.waitForIdle()
            val listening = panelHeight()
            var navigationBar = 0f
            it.onActivity { activity ->
                navigationBar = (ViewCompat.getRootWindowInsets(activity.window.decorView)
                    ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0) /
                    activity.resources.displayMetrics.density
            }
            assertTrue("$listening dp, $navigationBar of it navigation bar", listening - navigationBar < 100)
            recordGate.countDown()
            compose.waitUntil(10_000) { partIsShown("replyStream") }
            compose.waitForIdle()
            assertEquals(listening, panelHeight(), 1f)

            // What was heard is known now, but isn't shown
            replyGate.countDown()
            compose.waitUntil(10_000) { understood.isNotEmpty() }
            compose.waitForIdle()
            assertEquals(listening, panelHeight(), 1f)
            assertTrue(words().toString(), words().isEmpty())

            understandGate.countDown()
            waitForText("Event added to Voice Test")
            compose.waitForIdle()
            assertTrue(panelHeight() > listening)
        }
    }

    @Test
    fun recents_showWhatWasHeardAddedAndRemoved() {
        heard = "dentist tomorrow at three"
        items = listOf(dentist())
        launch().use {
            waitForText("Undo")
            compose.onNodeWithText("Undo").performClick()
            waitForText("Removed")
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForText("Recent Actions >")
            compose.onNodeWithText("Recent Actions >").performClick()
            waitForText("“dentist tomorrow at three”")
            compose.onNodeWithText("Added to Voice Test: Dentist", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Removed: Dentist", substring = true).assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            waitForText("Select default calendar")
        }
    }

    @Test
    fun recents_canUndo_afterTheCardIsGone() {
        items = listOf(dentist(), task("Buy milk"), timer("00:10:00"))
        launch().use { waitForText("Undo all") }
        ActivityScenario.launch(LogsActivity::class.java).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Undo").fetchSemanticsNodes().size == 2 }
            compose.onNodeWithContentDescription("Undo Dentist").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Removed: Dentist", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(eventTitles().isEmpty())
            compose.onNodeWithContentDescription("Undo Dentist").assertDoesNotExist()

            tickTickUp = false
            compose.onNodeWithContentDescription("Undo Buy milk").performClick()
            waitForText("Couldn't undo. Couldn't reach TickTick.")
            tickTickUp = true
            compose.onNodeWithContentDescription("Undo Buy milk").performClick()
            waitForText("Removed: Buy milk")
            assertTrue(requests.toString(), "DELETE /open/v1/project/inbox1/task/t1" in requests)
            compose.onNodeWithText("Undo").assertDoesNotExist()
            compose.onNodeWithText("Couldn't undo.", substring = true).assertDoesNotExist()
        }
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val streams = listOf(
        AudioManager.STREAM_MUSIC, AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_ALARM, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_VOICE_CALL
    )
    private fun volumes() = streams.map { audio.getStreamVolume(it) }
    private fun press(keyCode: Int) = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)

    /** Puts back any volume that a test changed. */
    private fun restore(volumes: List<Int>) = streams.zip(volumes).forEach { (stream, volume) ->
        runCatching { if (audio.getStreamVolume(stream) != volume) audio.setStreamVolume(stream, volume, 0) }
    }

    /** Whether the system's volume slider is on screen. A first press often only shows it. */
    private fun volumeSliderShown(): Boolean {
        val windows = shell("dumpsys window windows")
        return windows.split("  Window #").any { "VolumeDialog" in it.substringBefore('\n') && "isVisible=true" in it }
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command)
        .let { ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }

    /** Keys go to the window with focus, which a system dialog could have taken. */
    private fun waitForFocus(scenario: ActivityScenario<AssistActivity>) {
        try {
            compose.waitUntil(10_000) { var focused = false; scenario.onActivity { focused = it.hasWindowFocus() }; focused }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Never had focus: " + shell("dumpsys window").lines().filter { "mCurrentFocus" in it || "mFocusedApp" in it }, e)
        }
    }

    @Test
    fun listening_showsOnlyTheDots() {
        recordGate = CountDownLatch(1)
        launch().use {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription("Listening", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(words().toString(), words().isEmpty())
            panelPart("listeningDots").assertIsDisplayed()
        }
    }

    /** Presses [keyCode] while listening, and checks that neither the volume nor its slider changes. */
    private fun pressWhileListening(keyCode: Int, afterwards: (ActivityScenario<AssistActivity>) -> Unit) {
        items = listOf(dentist())
        recordGate = CountDownLatch(1)
        val before = volumes()
        try {
            launch().use { scenario ->
                compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Listening", substring = true).fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(10_000) { !volumeSliderShown() }
                // Keys go to the window with focus, which a system dialog could have taken
                waitForFocus(scenario)
                press(keyCode)
                afterwards(scenario)
                // It takes a moment to appear
                Thread.sleep(700)
                assertFalse("The volume slider appeared", volumeSliderShown())
                assertEquals(before, volumes())
            }
        } finally {
            restore(before)
        }
    }

    @Test
    fun volumeUp_finishesListening_withoutChangingTheVolume() =
        pressWhileListening(KeyEvent.KEYCODE_VOLUME_UP) {
            waitForText("Event added to Voice Test")
            assertEquals(listOf("Dentist"), eventTitles())
        }

    @Test
    fun volumeDown_cancelsListening_withoutChangingTheVolume() {
        pressWhileListening(KeyEvent.KEYCODE_VOLUME_DOWN) { scenario ->
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertTrue(requests.toString(), requests.isEmpty())
        assertTrue(eventTitles().isEmpty())
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    /** How many sounds the app has started when [block] is done, not counting those before it. */
    private fun soundsDuring(block: () -> Unit): Int {
        val playing = Collections.synchronizedList(mutableListOf<Int>())
        val callback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                playing += configs.count { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_SONIFICATION }
            }
        }
        audio.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
        try {
            block()
            Thread.sleep(1_500)
        } finally {
            audio.unregisterAudioPlaybackCallback(callback)
        }
        return (listOf(0) + playing.toList()).zipWithNext().count { (before, after) -> after > before }
    }

    /** Leaves with [leave] while listening. Returns how many sounds that made. */
    private fun soundsWhenLeaving(leave: (ActivityScenario<AssistActivity>) -> Unit): Int {
        recordGate = CountDownLatch(1)
        launch().use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Listening", substring = true).fetchSemanticsNodes().isNotEmpty() }
            waitForFocus(scenario)
            // Until the sound that it starts with is gone
            compose.waitUntil(5_000) {
                audio.activePlaybackConfigurations.none { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_SONIFICATION }
            }
            return soundsDuring {
                leave(scenario)
                compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
            }
        }
    }

    @Test
    fun volumeDown_makesASound() {
        val before = volumes()
        try {
            assertEquals(1, soundsWhenLeaving { press(KeyEvent.KEYCODE_VOLUME_DOWN) })
        } finally {
            restore(before)
        }
    }

    @Test
    fun back_cancelsListening_withASound() {
        items = listOf(dentist())
        assertEquals(1, soundsWhenLeaving {
            press(KeyEvent.KEYCODE_BACK)
            // Too late: what was said doesn't count anymore
            recordGate.countDown()
        })
        assertTrue(requests.toString(), requests.isEmpty())
        assertTrue(eventTitles().isEmpty())
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    /** Presses [keyCode] once it says that it's not sure what to add, and checks that the volume stays the same. */
    private fun pressWhenNotUnderstood(keyCode: Int, afterwards: (ActivityScenario<AssistActivity>) -> Unit) {
        items = emptyList()
        val before = volumes()
        try {
            launch().use { scenario ->
                waitForText("Not sure what to add")
                waitForFocus(scenario)
                items = listOf(dentist())
                press(keyCode)
                afterwards(scenario)
                Thread.sleep(700)
                assertFalse("The volume slider appeared", volumeSliderShown())
                assertEquals(before, volumes())
            }
        } finally {
            restore(before)
        }
    }

    @Test
    fun volumeUp_triesAgain_whenNotUnderstood() =
        pressWhenNotUnderstood(KeyEvent.KEYCODE_VOLUME_UP) {
            waitForText("Event added to Voice Test")
            assertEquals(listOf("Dentist"), eventTitles())
        }

    @Test
    fun volumeDown_closes_whenNotUnderstood() {
        pressWhenNotUnderstood(KeyEvent.KEYCODE_VOLUME_DOWN) { scenario ->
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
        assertTrue(eventTitles().isEmpty())
    }

    /** A press isn't lost if the sound that comes with the message is still playing. */
    @Test
    fun tryAgain_worksAtOnce() {
        items = emptyList()
        launch().use { scenario ->
            var pressed = false
            compose.waitUntil(10_000) {
                scenario.onActivity { activity ->
                    val viewModel = ViewModelProvider(activity)[AssistViewModel::class.java]
                    if (viewModel.state.value is AssistState.Message) {
                        items = listOf(dentist())
                        viewModel.retry()
                        pressed = true
                    }
                }
                pressed
            }
            waitForText("Event added to Voice Test")
        }
    }

    /** Also shows that the tests above would notice a press that got through. */
    @Test
    fun volumeButtons_workAsUsual_whenNotListening() {
        items = listOf(dentist())
        val before = volumes()
        try {
            launch().use { scenario ->
                waitForText("Event added to Voice Test")
                compose.waitUntil(10_000) { !volumeSliderShown() }
                waitForFocus(scenario)
                press(KeyEvent.KEYCODE_VOLUME_DOWN)
                compose.waitUntil(5_000) { volumeSliderShown() }
            }
        } finally {
            restore(before)
        }
    }

    @Test
    fun rotation_doesNotRecordOrSaveTwice() {
        items = listOf(dentist())
        launch().use { scenario ->
            waitForText("Event added to Voice Test")
            scenario.recreate()
            waitForText("Event added to Voice Test")
            assertEquals(listOf("Dentist"), eventTitles())
        }
    }

    @Test
    fun settings_saveKeyEncrypted() {
        runBlocking { preferences.setOpenRouterKey(null) }
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            waitForText("OpenRouter API key")
            compose.onNodeWithTag("openRouterKey").performScrollTo().performTextInput("sk-or-secret")
            compose.onNodeWithTag("openRouterKeySave").performScrollTo().performClick()
            waitForText("It works.")
        }
        assertEquals("sk-or-secret", runBlocking { preferences.voiceConfig.first() }.openRouterKey)
        val stored = context.filesDir.resolve("datastore/settings.preferences_pb").readBytes().decodeToString()
        assertFalse("Key must not be stored in plain text", "sk-or-secret" in stored)
    }

    @Test
    fun openSettings_startsAtTheVoiceSection_onceACalendarIsChosen() {
        fun top() = compose.onNodeWithTag("voiceSettings").fetchSemanticsNode().positionInWindow.y
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForText("Events will be saved to \"Voice Test\"")
            compose.waitForIdle()
            compose.onNodeWithText("Select default calendar").assertIsDisplayed()
        }
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Select default calendar").fetchSemanticsNodes()
                    .singleOrNull()?.boundsInRoot?.isEmpty == true
            }
            compose.onNodeWithText("Voice assistant").assertIsDisplayed()
            assertTrue("Voice section at ${top()}", top() >= 0)
        }
        // Choosing one is at the top
        runBlocking { preferences.setSelectedCalendarId(-1) }
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            waitForText("Voice Test")
            compose.waitForIdle()
            compose.onNodeWithText("Select default calendar").assertIsDisplayed()
        }
    }

    /** Not a tap at a position, as the keyboard may be sliding in and moving everything up. */
    private fun SemanticsNodeInteraction.clickWhileTyping() = performSemanticsAction(SemanticsActions.OnClick)

    @Test
    fun wordCorrections_areSavedAndUsed() {
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            waitForText("Add a word")
            compose.onNodeWithText("Add a word").clickWhileTyping()
            compose.onNodeWithText("Word").performScrollTo().assertIsFocused().performTextInput("mosh pit")
            compose.onNodeWithText("Replacement").performTextInput("Mazda")
            compose.onNodeWithText("Add a word").clickWhileTyping()
            compose.onAllNodesWithText("Word")[1].performTextInput("half filled in")
        }
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            waitForText("mosh pit")
            compose.onNodeWithText("Mazda").assertExists()
            compose.onNodeWithText("half filled in").assertExists()
        }

        heard = "Wash the Mosh pit, half filled in"
        items = listOf(dentist())
        launch().use {
            waitForText("Event added to Voice Test")
            assertEquals("Wash the Mazda, half filled in", understood)
        }
    }

    @Test
    fun wordCorrections_canBeChangedAndRemoved() {
        runBlocking {
            preferences.setWordCorrections { listOf(WordCorrection("mosh pit", "Mazda"), WordCorrection("cat", "dog")) }
        }
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            waitForText("Mazda")
            compose.onNodeWithText("Mazda").performScrollTo().performTextReplacement("Mazda 3")
            compose.onNodeWithContentDescription("Remove cat").clickWhileTyping()
            compose.onNodeWithText("dog").assertDoesNotExist()
            compose.onNodeWithText("mosh pit").assertExists()
        }
        val expected = listOf(WordCorrection("mosh pit", "Mazda 3"))
        compose.waitUntil(5_000) { runBlocking { preferences.wordCorrections.first() } == expected }
    }

    /** The parts of the only [text] on the panel that are bold. */
    private fun boldIn(text: String): List<String> {
        val shown = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].single()
        return shown.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }.map { shown.text.substring(it.start, it.end) }
    }

    @Test
    fun correctedWords_areBold() {
        runBlocking {
            preferences.setWordCorrections {
                listOf(WordCorrection("mosh pit", "Mazda"), WordCorrection("she's von", "Siobhan"), WordCorrection("cat", "Dentist"))
            }
        }
        heard = "service the mosh pit at she's von's"
        items = listOf(dentist().put("title", "Service the Mazda").put("location", "Siobhan's garage"))
        launch().use {
            waitForText("Event added to Voice Test")
            assertEquals(listOf("Mazda"), boldIn("Service the Mazda"))
            val details = compose.onNodeWithText("Siobhan's garage", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertEquals(listOf("Siobhan"), boldIn(details))
        }

        // The other correction wasn't needed, so its word isn't bold
        // At another time, as it would overlap with the first one
        items = listOf(dentist().put("start_time", "09:00"), task("Wash the Mazda"))
        launch().use {
            waitForText("2 items added")
            assertEquals(emptyList<String>(), boldIn("Dentist"))
            assertEquals(listOf("Mazda"), boldIn("Wash the Mazda"))
        }

        items = listOf(JSONObject(mapOf("type" to "timer", "title" to "Mazda", "duration" to "")))
        launch().use {
            waitForText("Timer not started")
            assertEquals(listOf("Mazda"), boldIn("Mazda"))
        }
    }

    /** Android's regular expressions differ from those that the unit tests run with. */
    @Test
    fun wordCorrections_matchTheSameOnAndroid() {
        val corrections = listOf(
            WordCorrection("mosh pit", "Mazda"), WordCorrection("she's von", "Siobhan"),
            WordCorrection("\u00fcber", "Uber"), WordCorrection("c++", "\$1 \\E"), WordCorrection("caf", "x")
        )
        assertEquals(
            "Mazda's Siobhan Uber \$1 \\E caf\u00e9 caf2 moshpit",
            corrections.applyTo("MOSH-PIT's She\u2019s von \u00dcBER C++ caf\u00e9 caf2 moshpit")
        )
    }

    private val calendars = CalendarRepository(context.contentResolver)

    /** Something from 14:30 to 15:30 tomorrow, which [dentist] overlaps with. */
    private fun addMeeting() = runBlocking {
        calendars.insertEvent(calendarId, spokenEvent("Meeting", "14:30").toCalendarEvent(""))!!
    }

    private fun pressWhenAsked(keyCode: Int, afterwards: (ActivityScenario<AssistActivity>) -> Unit) {
        addMeeting()
        items = listOf(dentist())
        val before = volumes()
        try {
            launch().use { scenario ->
                waitForText("Add anyway?")
                compose.onNodeWithText("Dentist").assertExists()
                compose.onNodeWithText("Overlaps with Meeting").assertExists()
                assertEquals(listOf("Meeting"), eventTitles())
                compose.waitUntil(10_000) { !volumeSliderShown() }
                waitForFocus(scenario)
                press(keyCode)
                afterwards(scenario)
                Thread.sleep(700)
                assertFalse("The volume slider appeared", volumeSliderShown())
                assertEquals(before, volumes())
            }
        } finally {
            restore(before)
        }
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    @Test
    fun overlappingEvent_volumeUp_addsItAnyway() = pressWhenAsked(KeyEvent.KEYCODE_VOLUME_UP) {
        waitForText("Event added to Voice Test")
        assertEquals(listOf("Dentist", "Meeting"), eventTitles().sorted())
    }

    @Test
    fun overlappingEvent_volumeDown_doesntAddIt() = pressWhenAsked(KeyEvent.KEYCODE_VOLUME_DOWN) {
        waitForText("Not added")
        assertEquals(listOf("Meeting"), eventTitles())
    }

    @Test
    fun overlappingEvent_goingBack_doesntAddIt() = pressWhenAsked(KeyEvent.KEYCODE_BACK) {
        waitForText("Not added")
        assertEquals(listOf("Meeting"), eventTitles())
    }

    @Test
    fun overlappingEvents_areAskedAboutOneByOne_afterTheRestIsAdded() {
        addMeeting()
        items = listOf(dentist(), task("Buy milk"), dentist().put("title", "Haircut").put("start_time", "15:15"))
        launch().use {
            waitForText("Add anyway? (1 of 2)")
            compose.onNodeWithText("Dentist").assertExists()
            assertEquals(1, taskCount.get())
            compose.onNodeWithText("No").performClick()
            waitForText("Add anyway? (2 of 2)")
            compose.onNodeWithText("Haircut").assertExists()
            compose.onNodeWithText("Yes").performClick()
            waitForText("2 items added")
            compose.onNodeWithText("Buy milk").assertExists()
        }
        assertEquals(listOf("Haircut", "Meeting"), eventTitles().sorted())
    }

    private val notifications = context.getSystemService(NotificationManager::class.java)

    private fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Leaves the question on screen, and returns the notification that asks it instead. */
    private fun leaveQuestion(): Notification {
        allowNotifications()
        notifications.cancelAll()
        addMeeting()
        items = listOf(dentist())
        launch().use { waitForText("Add anyway?") }
        fun question() = notifications.activeNotifications.map { it.notification }
            .find { it.extras.getCharSequence(Notification.EXTRA_TITLE).toString() == "Add “Dentist” anyway?" }
        waitUntil(30_000) { question() != null }
        assertEquals(listOf("Meeting"), eventTitles())
        return question()!!
    }

    /** Compose's own waits need a screen to be open. */
    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            assertTrue("Timed out", SystemClock.elapsedRealtime() < end)
            Thread.sleep(100)
        }
    }

    @Test
    fun unansweredQuestion_isAskedByANotification_yes() {
        val notification = leaveQuestion()
        assertTrue("Overlaps with Meeting" in notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        notification.actions.single { it.title == "Yes" }.actionIntent.send()
        waitUntil(30_000) { eventTitles().sorted() == listOf("Dentist", "Meeting") }
        waitUntil(10_000) { AssistGraph.captureStore(context).list().isEmpty() }
        waitUntil(10_000) {
            notifications.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
                .filter { "Dentist" in it } == listOf("Added: Dentist")
        }
        notifications.cancelAll()
    }

    @Test
    fun unansweredQuestion_isAskedByANotification_no() {
        leaveQuestion().actions.single { it.title == "No" }.actionIntent.send()
        waitUntil(30_000) { AssistGraph.captureStore(context).list().isEmpty() }
        waitUntil(10_000) { notifications.activeNotifications.none { "question" in it.tag.orEmpty() } }
        assertEquals(listOf("Meeting"), eventTitles())
    }

    @Test
    fun onlyWhatTakesUpTime_overlaps() = runBlocking {
        fun add(title: String, start: String, end: String, day: LocalDate = tomorrow, vararg extra: Pair<String, Any>) {
            fun millis(time: String) = day.atTime(LocalTime.parse(time)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
                put(CalendarContract.Events.DTSTART, millis(start))
                if (extra.none { it.first == CalendarContract.Events.RRULE }) put(CalendarContract.Events.DTEND, millis(end))
                extra.forEach { (key, value) -> if (value is Int) put(key, value) else put(key, value.toString()) }
            })!!
        }
        // Before, after, and on another day
        add("Ends as it starts", "14:00", "15:00")
        add("Starts as it ends", "16:00", "17:00")
        add("Next day", "15:00", "16:00", tomorrow.plusDays(1))
        // Not really in the way
        add("Free", "15:00", "16:00", tomorrow, CalendarContract.Events.AVAILABILITY to CalendarContract.Events.AVAILABILITY_FREE)
        add("Cancelled", "15:00", "16:00", tomorrow, CalendarContract.Events.STATUS to CalendarContract.Events.STATUS_CANCELED)
        val event = spokenEvent("Dentist", "15:00").toCalendarEvent("")
        calendars.insertEvent(calendarId, spokenEvent("Birthday", null).toCalendarEvent(""))
        assertEquals(emptyList<String>(), calendars.findOverlapping(event, emptySet()))

        add("Around", "14:00", "17:00")
        add("Within", "15:15", "15:30")
        add("Reminder", "15:45", "15:45")
        add("Weekly", "15:50", "", tomorrow.minusWeeks(3),
            CalendarContract.Events.RRULE to "FREQ=WEEKLY", CalendarContract.Events.DURATION to "PT1H")
        val meeting = addMeeting()
        assertEquals(
            listOf("Around", "Meeting", "Within", "Reminder", "Weekly"), calendars.findOverlapping(event, emptySet())
        )
        assertEquals(listOf("Around", "Within", "Reminder", "Weekly"), calendars.findOverlapping(event, setOf(meeting)))
        // An all-day event doesn't get in the way of anything
        assertEquals(emptyList<String>(), calendars.findOverlapping(spokenEvent("Holiday", null).toCalendarEvent(""), emptySet()))
    }

    private val tomorrow: LocalDate = LocalDate.now().plusDays(1)

    private companion object {
        const val ACCOUNT = "voice@local"
    }
}
