package net.molamphy.tyler.classicassistant

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.net.Uri
import android.provider.CalendarContract
import android.text.SpannableString
import android.text.style.StyleSpan
import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkManager
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.CaptureWorker
import net.molamphy.tyler.classicassistant.assist.Outcome
import net.molamphy.tyler.classicassistant.assist.ShareActivity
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Shares text with a fake text model, but the device's real calendar. */
@RunWith(AndroidJUnit4::class)
class ShareFlowTest {

    @get:Rule(order = 0)
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_CALENDAR,
        Manifest.permission.WRITE_CALENDAR
    )

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val preferences = PreferencesRepository(context)
    private var calendarId = -1L

    @Volatile private var online = true
    /** Held closed to keep the reply from arriving. */
    @Volatile private var replyGate = CountDownLatch(0)
    @Volatile private var answer = JSONObject()
    /** What the text model was last asked to understand. */
    @Volatile private var understood = ""
    private val requests = AtomicInteger()

    private val fakeModel = Interceptor { chain ->
        requests.incrementAndGet()
        if (!online) throw IOException("offline")
        val sent = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
        understood = JSONObject(sent).getJSONArray("messages").getJSONObject(1).getString("content")
        replyGate.await(10, TimeUnit.SECONDS)
        val message = JSONObject().put("message", JSONObject().put("content", answer.toString()))
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(JSONObject().put("choices", JSONArray().put(message)).toString().toResponseBody("application/json".toMediaType()))
            .build()
    }

    @Before
    fun setUp() {
        calendarId = context.contentResolver.insert(
            asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
            ContentValues().apply {
                put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Share Test")
                put(CalendarContract.Calendars.NAME, "Share Test")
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
        }
        AssistGraph.httpClient = OkHttpClient.Builder().addInterceptor(fakeModel).build()
        clearPending()
    }

    @After
    fun tearDown() {
        replyGate.countDown()
        clearPending()
        AssistGraph.httpClient = defaultHttpClient()
        context.contentResolver.delete(
            asSyncAdapter(CalendarContract.Calendars.CONTENT_URI).buildUpon().appendPath("$calendarId").build(), null, null
        )
        runBlocking { preferences.setOpenRouterKey(null) }
    }

    private fun clearPending() {
        WorkManager.getInstance(context).cancelUniqueWork(CaptureWorker.WORK_NAME).result.get()
        AssistGraph.captureStore(context).run { list().forEach { remove(it.id) } }
    }

    private fun asSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    private data class Added(val title: String, val description: String, val start: LocalDateTime, val end: LocalDateTime)

    private fun events(): List<Added> = context.contentResolver.query(
        CalendarContract.Events.CONTENT_URI,
        arrayOf(
            CalendarContract.Events.TITLE, CalendarContract.Events.DESCRIPTION,
            CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND
        ),
        "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DELETED} = 0",
        arrayOf("$calendarId"), null
    )!!.use { cursor ->
        fun time(column: Int) =
            Instant.ofEpochMilli(cursor.getLong(column)).atZone(ZoneId.systemDefault()).toLocalDateTime()
        generateSequence {
            if (cursor.moveToNext()) Added(cursor.getString(0), cursor.getString(1), time(2), time(3)) else null
        }.toList()
    }

    private val tomorrow = LocalDate.now().plusDays(1)

    private fun answerWith(vararg fields: Pair<String, String>) {
        answerWithAll(mapOf(*fields))
    }

    private fun answerWithAll(vararg events: Map<String, String>) {
        answer = JSONObject().put("events", JSONArray(events.map { JSONObject(it) }))
    }

    private fun answerWithLunch() =
        answerWith("title" to "Lunch", "start_date" to "$tomorrow", "start_time" to "13:00", "location" to "Joe’s")

    private fun share(text: CharSequence): ActivityScenario<ShareActivity> = ActivityScenario.launch(
        Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
    )

    private fun waitForText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitUntilClosed(scenario: ActivityScenario<ShareActivity>) =
        compose.waitUntil(15_000) { scenario.state == Lifecycle.State.DESTROYED }

    @Test
    fun event_isAdded_shown_andPanelClosesByItself() {
        answerWithLunch()
        share("Lunch tomorrow at 1pm at Joe’s").use { scenario ->
            waitForText("Event added to Share Test")
            // The panel's delays follow the test clock, which can run faster than real time
            val shown = compose.mainClock.currentTime
            compose.onNodeWithText("Lunch").assertExists()
            compose.onNodeWithText("Joe’s", substring = true).assertExists()
            compose.onNodeWithText("Open in Google Calendar").assertExists()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText("Lunch").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
            }
            val visibleMs = compose.mainClock.currentTime - shown
            assertTrue("Closed after $visibleMs ms", visibleMs in 2_500..4_500)
            waitUntilClosed(scenario)
        }
        assertEquals(
            listOf(Added("Lunch", "Lunch tomorrow at 1pm at Joe’s", tomorrow.atTime(13, 0), tomorrow.atTime(14, 0))), events()
        )
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    @Test
    fun overnightEvent_endsNextDay() {
        answerWith("title" to "Party", "start_date" to "$tomorrow", "start_time" to "21:00", "end_time" to "01:00")
        share("Party tomorrow 9pm-1am").use { waitForText("Event added to Share Test") }
        assertEquals(tomorrow.plusDays(1).atTime(1, 0), events().single().end)
    }

    @Test
    fun styledText_isRead() {
        answerWithLunch()
        val text = SpannableString("Lunch tomorrow").apply { setSpan(StyleSpan(Typeface.BOLD), 0, 5, 0) }
        share(text).use { waitForText("Event added to Share Test") }
        assertEquals("Lunch tomorrow", understood)
    }

    @Test
    fun undo_removesTheEvent() {
        answerWithLunch()
        share("Lunch tomorrow at 1pm").use {
            waitForText("Undo")
            compose.onNodeWithText("Undo").performClick()
            compose.waitUntil(10_000) { events().isEmpty() }
            waitForText("Removed")
        }
    }

    @Test
    fun severalEvents_areAllAdded_andCanBeUndone() {
        val days = listOf(1L, 9L, 12L).map { LocalDate.now().plusDays(it) }
        answerWithAll(*days.map { mapOf("title" to "Practice", "start_date" to "$it", "start_time" to "17:00") }.toTypedArray())
        share("Practice on three days at 5").use {
            waitForText("3 events added to Share Test")
            assertEquals(days.map { it.atTime(17, 0) }, events().map { it.start }.sorted())
            compose.onAllNodesWithText("Undo")[1].performClick()
            compose.waitUntil(10_000) { events().size == 2 }
            assertEquals(listOf(days[0], days[2]).map { it.atTime(17, 0) }, events().map { it.start }.sorted())
            compose.onNodeWithText("Undo all").performClick()
            compose.waitUntil(10_000) { events().isEmpty() }
            waitForText("Removed")
        }
    }

    private fun answerWhenAsked(keyCode: Int, expected: String) {
        answerWithLunch()
        share("Lunch tomorrow at 1pm").use { waitForText("Event added to Share Test") }
        answerWith("title" to "Call", "start_date" to "$tomorrow", "start_time" to "13:30")
        share("Call tomorrow at 1:30pm").use { scenario ->
            waitForText("Overlaps with Lunch")
            assertEquals(1, events().size)
            compose.waitUntil(10_000) { var focused = false; scenario.onActivity { focused = it.hasWindowFocus() }; focused }
            instrumentation.sendKeyDownUpSync(keyCode)
            waitForText(expected)
        }
    }

    @Test
    fun overlappingEvent_volumeUp_addsItAnyway() {
        answerWhenAsked(KeyEvent.KEYCODE_VOLUME_UP, "Event added to Share Test")
        assertEquals(listOf("Call", "Lunch"), events().map { it.title }.sorted())
    }

    @Test
    fun overlappingEvent_volumeDown_doesntAddIt() {
        answerWhenAsked(KeyEvent.KEYCODE_VOLUME_DOWN, "Not added")
        assertEquals(listOf("Lunch"), events().map { it.title })
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    @Test
    fun calendarButton_opensTheEvent() {
        answerWithLunch()
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("content")
            addDataAuthority(CalendarContract.AUTHORITY, null)
            addDataType("vnd.android.cursor.item/event")
        }
        val monitor = instrumentation.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_OK, null), true)
        try {
            share("Lunch tomorrow at 1pm").use { scenario ->
                waitForText("Open in Google Calendar")
                compose.onNodeWithText("Open in Google Calendar").performClick()
                compose.waitUntil(5_000) { monitor.hits == 1 }
                waitUntilClosed(scenario)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun rotating_doesntAddTheEventTwice() {
        answerWithLunch()
        replyGate = CountDownLatch(1)
        share("Lunch tomorrow at 1pm").use { scenario ->
            compose.waitUntil(10_000) { requests.get() == 1 }
            scenario.recreate()
            replyGate.countDown()
            waitForText("Event added to Share Test")
            scenario.recreate()
            waitForText("Event added to Share Test")
        }
        assertEquals(1, requests.get())
        assertEquals(1, events().size)
    }

    @Test
    fun leavingEarly_keepsTheText() {
        answerWithLunch()
        replyGate = CountDownLatch(1)
        share("Lunch tomorrow at 1pm").use { scenario ->
            compose.waitUntil(10_000) { requests.get() == 1 }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitUntilClosed(scenario)
        }
        // Finished in the background
        replyGate.countDown()
        compose.waitUntil(20_000) { events().size == 1 }
    }

    @Test
    fun offline_isKept_andAddedLater() {
        answerWithLunch()
        online = false
        share("Lunch tomorrow at 1pm").use { waitForText("Saved for later") }
        WorkManager.getInstance(context).cancelUniqueWork(CaptureWorker.WORK_NAME).result.get()
        val kept = AssistGraph.captureStore(context).list().single()
        assertTrue(events().isEmpty())

        online = true
        val outcome = runBlocking { AssistGraph.processor(context).process(kept.id) }
        assertTrue("$outcome", outcome is Outcome.Saved)
        assertEquals(listOf("Lunch"), events().map { it.title })
    }

    @Test
    fun missingKeyOrCalendar_isExplained_andTextIsKept() {
        answerWithLunch()
        runBlocking { preferences.setSelectedCalendarId(Long.MAX_VALUE) }
        share("Lunch tomorrow at 1pm").use {
            waitForText("Choose a calendar in Settings to save events.")
            compose.onNodeWithText("Open settings").assertExists()
        }
        runBlocking { preferences.setOpenRouterKey(null) }
        share("Dinner tomorrow at 7").use { waitForText("Add your OpenRouter key in Settings.") }
        assertEquals(2, AssistGraph.captureStore(context).list().size)
        assertTrue(events().isEmpty())
    }

    @Test
    fun textWithoutAnEvent_addsNothing() {
        answerWithAll()
        share("https://example.com").use {
            waitForText("No event found")
            compose.onNodeWithTag("assistPanel", useUnmergedTree = true).assertExists()
        }
        assertTrue(events().isEmpty())
        assertTrue(AssistGraph.captureStore(context).list().isEmpty())
    }

    private companion object {
        const val ACCOUNT = "share-test@local"
    }
}
