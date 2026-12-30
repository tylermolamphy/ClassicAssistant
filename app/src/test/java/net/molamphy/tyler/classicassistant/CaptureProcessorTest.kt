package net.molamphy.tyler.classicassistant

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.molamphy.tyler.classicassistant.assist.AssistLog
import net.molamphy.tyler.classicassistant.assist.Capture
import net.molamphy.tyler.classicassistant.assist.CaptureProcessor
import net.molamphy.tyler.classicassistant.assist.CaptureStore
import net.molamphy.tyler.classicassistant.assist.ClockApp
import net.molamphy.tyler.classicassistant.assist.Entry
import net.molamphy.tyler.classicassistant.assist.EventStore
import net.molamphy.tyler.classicassistant.assist.LogLine
import net.molamphy.tyler.classicassistant.assist.Outcome
import net.molamphy.tyler.classicassistant.assist.Question
import net.molamphy.tyler.classicassistant.assist.SavedItem
import net.molamphy.tyler.classicassistant.assist.SavedRef
import net.molamphy.tyler.classicassistant.assist.SpokenItem
import net.molamphy.tyler.classicassistant.assist.Unsaved
import net.molamphy.tyler.classicassistant.assist.VoiceConfig
import net.molamphy.tyler.classicassistant.assist.WordCorrection
import net.molamphy.tyler.classicassistant.model.CalendarEvent
import net.molamphy.tyler.classicassistant.network.OpenRouterClient
import net.molamphy.tyler.classicassistant.network.ServiceException
import net.molamphy.tyler.classicassistant.network.TickTickClient
import net.molamphy.tyler.classicassistant.ui.describe
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs recordings through the real clients against a local server. */
class CaptureProcessorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var store: CaptureStore
    private lateinit var log: AssistLog
    private var logTime = Instant.parse("2026-12-15T12:00:00Z")
    private val events = FakeEvents()
    private var config = VoiceConfig("or-key", "speech", "text", "tt-token", null, "Inbox")

    private class FakeEvents : EventStore {
        val saved = mutableListOf<CalendarEvent>()
        /** Called right after an event was saved, before the app can note it. */
        var afterSave: () -> Unit = {}
        override suspend fun save(event: CalendarEvent): Pair<Long, String> {
            saved += event
            afterSave()
            return saved.size.toLong() to "Home"
        }
        override suspend fun newestId() = saved.size.toLong()
        override suspend fun find(event: CalendarEvent, afterId: Long, except: Set<Long>): Pair<Long, String>? =
            saved.withIndex().map { (index, it) -> index + 1L to it }
                .firstOrNull { (id, it) ->
                    id > afterId && id !in except && it.title == event.title &&
                        it.startDate == event.startDate && it.startTime == event.startTime
                }?.let { it.first to "Home" }
        /** Titles of what is in the calendar whenever something is added. */
        var busy = listOf<String>()
        var exceptions = setOf<Long>()
        override suspend fun overlapping(event: CalendarEvent, except: Set<Long>): List<String> {
            exceptions = except
            return busy
        }
        var deleteError: Exception? = null
        val deleted = mutableListOf<Long>()
        override suspend fun delete(eventId: Long): Boolean {
            deleteError?.let { throw it }
            deleted += eventId
            return true
        }
    }

    @Before
    fun setUp() {
        server.start()
        store = CaptureStore(folder.root.resolve("captures"))
        log = AssistLog(folder.root.resolve("log"), now = { logTime })
    }

    @After
    fun tearDown() = server.shutdown()

    private class FakeClock : ClockApp {
        val calls = mutableListOf<String>()
        override suspend fun startTimer(seconds: Int, label: String) { calls += "timer $seconds $label".trim() }
        override suspend fun setAlarm(time: LocalTime, repeatDays: Set<DayOfWeek>, label: String) {
            calls += "alarm $time ${repeatDays.joinToString(",")} $label".trim()
        }
    }

    /** Null stands for the background, where the Clock app can't be reached. */
    private var clock: FakeClock? = FakeClock()
    /** Null stands for Android not letting the Clock app be opened from the background. */
    private var watchClock: FakeClock? = null
    private val tuesdayEvening = ZonedDateTime.of(2026, 12, 15, 21, 30, 0, 0, ZoneId.of("America/New_York"))

    private fun processor(): CaptureProcessor {
        val http = OkHttpClient.Builder()
            .readTimeout(500, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        return CaptureProcessor(
            store, log, events, { config },
            { OpenRouterClient(http, it, server.url("/or").toString()) },
            { TickTickClient(http, it, server.url("/tt").toString()) },
            clock,
            watchClock,
            { tuesdayEvening }
        )
    }

    private fun capture(): Capture = store.add(byteArrayOf(1, 2, 3), ZonedDateTime.now())
    private fun process(capture: Capture) = runBlocking { processor().process(capture.id) }
    private fun reply(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun replyTranscript(text: String) = reply("""{"text":"$text"}""")
    private fun replyItems(vararg items: String) {
        val json = items.joinToString(",", """{"items":[""", "]}")
        reply("""{"choices":[{"message":{"content":"${json.replace("\"", "\\\"")}"}}]}""")
    }
    private fun replyCreated(id: String, title: String) =
        reply("""{"id":"$id","projectId":"inbox1","title":"$title"}""")
    private fun taskNamed(title: String) = """{"type":"task","title":"$title"}"""
    private fun loseReply() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
    private val Outcome.saved get() = (this as Outcome.Saved).items
    private val Outcome.titles get() = saved.map { it.item.title }
    private fun requests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()

    private val task = """{"type":"task","title":"Buy milk"}"""
    private val event = """{"type":"event","title":"Dentist","start_date":"2026-12-22","start_time":"15:00"}"""

    private fun objectId(created: Instant) = "%08x".format(created.epochSecond) + "0123456789abcdef"

    @Test
    fun `event goes to the calendar and the recording is deleted`() {
        replyTranscript("dentist tuesday at 3"); replyItems(event)
        val outcome = process(capture())
        assertEquals("Home", outcome.saved.single().destination)
        assertEquals("dentist tuesday at 3", events.saved.single().description)
        assertEquals(0, folder.root.resolve("captures").list()!!.size)
    }

    @Test
    fun `requests carry the key, audio and privacy setting`() {
        replyTranscript("dentist"); replyItems(event)
        process(capture())
        val (speech, text) = requests()
        assertEquals("/or/audio/transcriptions", speech.path)
        assertEquals("Bearer or-key", speech.getHeader("Authorization"))
        val speechBody = speech.body.readUtf8()
        assertTrue(speechBody, "\"data\":\"AQID\",\"format\":\"wav\"" in speechBody)
        assertTrue(speechBody, "\"data_collection\":\"deny\"" in speechBody)
        val textBody = text.body.readUtf8()
        assertEquals("/or/chat/completions", text.path)
        assertTrue(textBody, "\"strict\":true" in textBody && "\"data_collection\":\"deny\"" in textBody)
    }

    @Test
    fun `task goes to the TickTick inbox and can be undone`() {
        replyTranscript("buy milk"); replyItems(task)
        reply("""{"id":"t1","projectId":"inbox123","title":"Buy milk"}""")
        val ref = process(capture()).saved.single().ref
        assertEquals(SavedRef.Task("inbox123", "t1"), ref)
        val create = requests()[2]
        assertEquals("/tt/task", create.path)
        assertEquals("Bearer tt-token", create.getHeader("Authorization"))
        assertEquals("""{"title":"Buy milk"}""", create.body.readUtf8())

        reply("")
        runBlocking { processor().undo(ref) }
        val delete = requests().single()
        assertEquals("DELETE /tt/project/inbox123/task/t1", "${delete.method} ${delete.path}")
    }

    /** Longer than what other descriptions are cut off at. */
    private val longSpeech = "I have been thinking about turning the garage into a workshop. ".repeat(40).trim()

    private fun sentTask() = Json.parseToJsonElement(requests().single { it.path == "/tt/task" }.body.readUtf8()).jsonObject

    @Test
    fun `an idea is one task with everything that was said and its subtasks`() {
        replyTranscript(longSpeech)
        replyItems(
            """{"type":"idea","title":"Garage workshop","subtasks":[{"title":"Measure it"},{"title":"Call Bob","start_date":"2026-12-18"}]}"""
        )
        replyCreated("t1", "Garage workshop")
        assertEquals(SavedRef.Task("inbox1", "t1"), process(capture()).saved.single().ref)
        val sent = sentTask()
        assertEquals(setOf("title", "desc", "items"), sent.keys)
        assertEquals(longSpeech, sent.getValue("desc").jsonPrimitive.content)
        val (first, second) = sent.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals("""{"title":"Measure it","sortOrder":0}""", first.toString())
        assertEquals("Call Bob", second.getValue("title").jsonPrimitive.content)
        assertTrue(second.getValue("startDate").jsonPrimitive.content.startsWith("2026-12-18T00:00:00"))
        assertTrue(second.getValue("isAllDay").jsonPrimitive.boolean)
        val line = log.list().single().lines.single()
        assertEquals("Added to Inbox: Garage workshop · 2 subtasks", line.describe(is24Hour = true))
    }

    @Test
    fun `an idea without subtasks has everything that was said too`() {
        replyTranscript(longSpeech); replyItems("""{"type":"idea","title":"Garage workshop","subtasks":[]}""")
        replyCreated("t1", "Garage workshop")
        process(capture())
        val sent = sentTask()
        assertEquals(setOf("title", "content"), sent.keys)
        assertEquals(longSpeech, sent.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `long speech is kept even if the model finds nothing to add`() {
        replyTranscript(longSpeech); replyItems()
        replyCreated("t1", "x")
        val title = process(capture()).titles.single()
        assertEquals("I have been thinking about turning the garage into a…", title)
        assertEquals(longSpeech, sentTask().getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `an idea is still whole after a retry`() {
        val capture = capture()
        replyTranscript(longSpeech)
        replyItems("""{"type":"idea","title":"Garage workshop","subtasks":[{"title":"Measure it"},{"title":"Call Bob"}]}""")
        reply("", 503)
        assertEquals(Outcome.Later, process(capture))
        requests()
        reply("""{"tasks":[]}"""); replyCreated("t1", "Garage workshop")
        process(capture)
        val sent = sentTask()
        assertEquals(longSpeech, sent.getValue("desc").jsonPrimitive.content)
        assertEquals(2, sent.getValue("items").jsonArray.size)
    }

    @Test
    fun `long recordings get more time`() {
        assertEquals(0L, OpenRouterClient.extraTimeMs(0))
        assertEquals(0L, OpenRouterClient.extraTimeMs(30 * 32_000L))
        assertEquals(135_000L, OpenRouterClient.extraTimeMs(300 * 32_000L))
    }

    @Test
    fun `misheard words are corrected before anything uses the transcript`() {
        config = config.copy(corrections = listOf(WordCorrection("mosh pit", "Mazda")))
        replyTranscript("service the mosh pit tuesday at 3"); replyItems(event)
        process(capture())
        assertEquals("service the Mazda tuesday at 3", log.list().single().text)
        val understood = requests()[1].body.readUtf8()
        assertTrue(understood, "\"service the Mazda tuesday at 3\"" in understood)
        assertEquals("service the Mazda tuesday at 3", events.saved.single().description)
    }

    @Test
    fun `items know which corrections were made, even after a retry`() {
        config = config.copy(corrections = listOf(WordCorrection("mosh pit", "Mazda"), WordCorrection("cat", "dog")))
        val capture = capture()
        replyTranscript("service the mosh pit"); reply("", 503)
        assertEquals(Outcome.Later, process(capture))

        // Changing them in the meantime makes no difference
        config = config.copy(corrections = emptyList())
        replyItems(event)
        assertEquals(setOf("Mazda"), process(capture).saved.single().item.corrected)

        replyTranscript("dentist"); replyItems(event)
        assertEquals(emptySet<String>(), process(capture()).saved.single().item.corrected)
    }

    @Test
    fun `retry continues after the last finished step`() {
        val capture = capture()
        replyTranscript("dentist"); reply("", 503)
        assertEquals(Outcome.Later, process(capture))
        assertEquals("dentist", store.get(capture.id)!!.transcript)
        requests()

        replyItems(event)
        assertTrue(process(capture) is Outcome.Saved)
        assertEquals(listOf("/or/chat/completions"), requests().map { it.path })
        assertEquals(1, events.saved.size)
    }

    private fun submitWithLostReply(): Capture {
        val capture = capture()
        replyTranscript("buy milk"); replyItems(task)
        loseReply()
        assertEquals(Outcome.Later, process(capture))
        requests()
        return capture
    }

    @Test
    fun `task whose reply was lost is found instead of added twice`() {
        val capture = submitWithLostReply()
        val id = objectId(Instant.now())
        reply("""{"tasks":[{"id":"$id","projectId":"inbox1","title":"Buy milk"}]}""")
        assertEquals(SavedRef.Task("inbox1", id), process(capture).saved.single().ref)
        assertEquals(listOf("GET /tt/project/inbox/data"), requests().map { "${it.method} ${it.path}" })
    }

    @Test
    fun `an older task with the same title is not mistaken for this one`() {
        val capture = submitWithLostReply()
        val old = objectId(Instant.now().minusSeconds(86_400))
        reply("""{"tasks":[{"id":"$old","projectId":"inbox1","title":"Buy milk"}]}""")
        reply("""{"id":"new","projectId":"inbox1","title":"Buy milk"}""")
        assertEquals(SavedRef.Task("inbox1", "new"), process(capture).saved.single().ref)
    }

    @Test
    fun `a retired model is named, and the recording is kept until it's changed`() {
        val replies = listOf(
            404 to """{"error":{"message":"No endpoints found for old/model.","code":404}}""",
            400 to """{"error":{"message":"old/model is not a valid model ID","code":400}}""",
            200 to """{"error":{"message":"No endpoints found for old/model.","code":404}}"""
        )
        for ((code, body) in replies) {
            val capture = capture()
            reply(body, code)
            val reason = (process(capture) as Outcome.Blocked).reason
            assertTrue(reason, config.speechModel in reason && "Settings" in reason)
            assertEquals(reason, store.get(capture.id)!!.blockedReason)
        }
        reply("""{"error":{"message":"Audio is too short","code":400}}""", 400)
        assertEquals("OpenRouter refused the request (error 400).", (process(capture()) as Outcome.Blocked).reason)
    }

    @Test
    fun `calendar errors while undoing or adding an alarm are explained instead of crashing`() {
        events.deleteError = SecurityException("no permission")
        val undo = assertThrows(ServiceException::class.java) {
            runBlocking { processor().undo(SavedRef.Event(1)) }
        }
        assertEquals("It couldn't be removed.", undo.message)

        events.afterSave = { throw IllegalStateException("provider died") }
        val alarm = SpokenItem(SpokenItem.Type.ALARM, "", "2026-12-20", "07:00")
        val add = assertThrows(ServiceException::class.java) {
            runBlocking { processor().saveAlarmAsEvent(alarm) }
        }
        assertEquals("It couldn't be added to the calendar.", add.message)
    }

    /** Errors aren't caught, so the recording stays as it would if the app were killed. */
    private class KilledError : Error()

    @Test
    fun `event saved just before the app was killed is found instead of added twice`() {
        val capture = capture()
        replyTranscript("dentist"); replyItems(event)
        events.afterSave = { throw KilledError() }
        assertThrows(KilledError::class.java) { process(capture) }
        assertNull(store.get(capture.id)!!.entries!!.single().ref)

        events.afterSave = {}
        assertEquals(SavedRef.Event(1), process(capture).saved.single().ref)
        assertEquals(1, events.saved.size)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `an older event that looks the same is not mistaken for this one`() {
        replyTranscript("dentist"); replyItems(event)
        process(capture())

        val capture = capture()
        replyTranscript("dentist"); replyItems(event)
        // Killed before the event was saved
        events.afterSave = { events.saved.removeAt(events.saved.lastIndex); throw KilledError() }
        assertThrows(KilledError::class.java) { process(capture) }
        events.afterSave = {}
        assertEquals(SavedRef.Event(2), process(capture).saved.single().ref)
    }

    @Test
    fun `an event asked for twice isn't mistaken for an interrupted one`() {
        val capture = capture()
        replyTranscript("dentist and dentist"); replyItems(event, event)
        // The first can't be saved, the second can
        events.afterSave = {
            events.afterSave = {}
            events.saved.clear()
            throw ServiceException("The calendar didn't accept the event.", retryable = true)
        }
        assertEquals(1, process(capture).saved.size)
        assertEquals(SavedRef.Event(2), process(capture).saved.single().ref)
        assertEquals(2, events.saved.size)
    }

    @Test
    fun `every item is saved where it belongs`() {
        replyTranscript("dishes, dentist and trash")
        replyItems(taskNamed("Do dishes"), event, taskNamed("Take out trash"))
        replyCreated("t1", "Do dishes"); replyCreated("t2", "Take out trash")
        val outcome = process(capture())
        assertEquals(listOf("Do dishes", "Dentist", "Take out trash"), outcome.titles)
        assertEquals(
            listOf(SavedRef.Task("inbox1", "t1"), SavedRef.Event(1), SavedRef.Task("inbox1", "t2")),
            outcome.saved.map { it.ref }
        )
        assertNull((outcome as Outcome.Saved).unsaved)
        // The transcript is mostly about the other items
        assertEquals("", events.saved.single().description)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `only items that failed are retried`() {
        val capture = capture()
        replyTranscript("a, b, c and dentist")
        replyItems(taskNamed("A"), taskNamed("B"), taskNamed("C"), event)
        replyCreated("t1", "A"); reply("", 503)
        val first = process(capture)
        // C isn't attempted while TickTick is down, but the calendar doesn't depend on it
        assertEquals(listOf("A", "Dentist"), first.titles)
        assertEquals(Unsaved(2, null), (first as Outcome.Saved).unsaved)
        assertEquals(4, requests().size)

        reply("""{"tasks":[]}"""); replyCreated("t2", "B"); replyCreated("t3", "C")
        val second = process(capture)
        assertEquals(listOf("B", "C"), second.titles)
        assertNull((second as Outcome.Saved).unsaved)
        assertEquals(1, events.saved.size)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `missing TickTick token doesn't hold back events`() {
        config = config.copy(tickTickToken = null)
        val capture = capture()
        replyTranscript("milk and dentist"); replyItems(task, event)
        val outcome = process(capture) as Outcome.Saved
        assertEquals(listOf("Dentist"), outcome.titles)
        assertEquals(1, outcome.unsaved!!.count)
        assertTrue(outcome.unsaved!!.reason!!.contains("TickTick token"))
        assertEquals(listOf("Buy milk"), store.get(capture.id)!!.unsaved.map { it.item.title })

        config = config.copy(tickTickToken = "tt-token")
        store.unblockAll()
        replyCreated("t1", "Buy milk")
        assertEquals(listOf("Buy milk"), process(capture).titles)
        assertEquals(1, events.saved.size)
    }

    @Test
    fun `the same thing asked for twice isn't mistaken for a lost reply`() {
        val capture = capture()
        val first = objectId(Instant.now())
        replyTranscript("buy milk and buy milk"); replyItems(task, task)
        replyCreated(first, "Buy milk"); loseReply()
        assertEquals(1, process(capture).saved.size)

        reply("""{"tasks":[{"id":"$first","projectId":"inbox1","title":"Buy milk"}]}""")
        replyCreated("second", "Buy milk")
        assertEquals(SavedRef.Task("inbox1", "second"), process(capture).saved.single().ref)
    }

    @Test
    fun `stopping part way keeps what was saved and finishes the rest later`() = runBlocking<Unit> {
        val capture = capture()
        replyTranscript("a and b"); replyItems(taskNamed("A"), taskNamed("B"))
        replyCreated("t1", "A")
        val saved = mutableListOf<String>()
        val job = launch(start = CoroutineStart.LAZY) {
            processor().process(capture.id, onSaved = { saved += it.item.title; coroutineContext.cancel() })
        }
        job.join()
        assertEquals(listOf("A"), saved)
        assertEquals(listOf("B"), store.get(capture.id)!!.unsaved.map { it.item.title })

        replyCreated("t2", "B")
        assertEquals(listOf("B"), processor().process(capture.id).titles)
    }

    @Test
    fun `recordings waiting since version 0_2_0 still work`() {
        val capture = capture()
        folder.root.resolve("captures/${capture.id}.json").writeText(
            """{"id":"${capture.id}","spokenAt":"${capture.spokenAt}","transcript":"buy milk",""" +
                """"item":{"type":"TASK","title":"Buy milk"},"taskSubmitted":true,"attempts":1}"""
        )
        val id = objectId(Instant.now())
        reply("""{"tasks":[{"id":"$id","projectId":"inbox1","title":"Buy milk"}]}""")
        assertEquals(SavedRef.Task("inbox1", id), process(capture).saved.single().ref)
        assertEquals(1, requests().size)
    }

    @Test
    fun `problems only the user can fix are kept and explained`() {
        val badKey = capture()
        reply("", 401)
        assertTrue((process(badKey) as Outcome.Blocked).reason.contains("OpenRouter rejected the key"))
        assertNotNull(store.get(badKey.id)!!.blockedReason)

        val noToken = capture()
        config = config.copy(tickTickToken = null)
        replyTranscript("buy milk"); replyItems(task)
        assertTrue((process(noToken) as Outcome.Blocked).reason.contains("TickTick token"))

        store.unblockAll()
        assertTrue(store.list().all { it.blockedReason == null })
    }

    @Test
    fun `error inside a successful reply is treated as an error`() {
        reply("""{"error":{"code":402,"message":"Insufficient credits"}}""")
        assertTrue((process(capture()) as Outcome.Blocked).reason.contains("out of credit"))
        reply("""{"error":{"code":429,"message":"Slow down"}}""")
        assertEquals(Outcome.Later, process(capture()))
        reply("<html>not json</html>")
        assertEquals(Outcome.Later, process(capture()))
    }

    @Test
    fun `gives up after too many attempts but keeps the recording`() {
        val capture = capture()
        repeat(CaptureProcessor.MAX_ATTEMPTS - 1) {
            reply("", 500)
            assertEquals(Outcome.Later, process(capture))
        }
        reply("", 500)
        assertTrue(process(capture) is Outcome.Blocked)
        assertNotNull(store.get(capture.id))
    }

    private fun alarm(time: String, date: String = "", days: String = "") =
        """{"type":"alarm","title":"","start_time":"$time","start_date":"$date","repeat_days":"$days"}"""
    private fun timer(duration: String, title: String = "") =
        """{"type":"timer","title":"$title","duration":"$duration"}"""

    private fun processItems(vararg items: String): Outcome {
        replyTranscript("set it"); replyItems(*items)
        return process(capture())
    }

    @Test
    fun `timers and alarms go to the Clock app before anything slower`() {
        replyTranscript("milk, pasta timer, alarm"); replyItems(task, timer("00:10:00", "Pasta"), alarm("07:00"))
        replyCreated("t1", "Buy milk")
        val outcome = process(capture())
        assertEquals(listOf("timer 600 Pasta", "alarm 07:00"), clock!!.calls)
        assertEquals(
            listOf(SavedRef.Task("inbox1", "t1"), SavedRef.Clock(true, 1), SavedRef.Clock(false, 2)),
            outcome.saved.map { it.ref }
        )
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `alarms show the day they will really ring`() {
        // It is Tuesday 21:30
        for ((alarm, day) in listOf(
            alarm("07:00") to "2026-12-16",
            alarm("22:00") to "2026-12-15",
            alarm("21:30") to "2026-12-16",
            alarm("07:00", "2026-12-16") to "2026-12-16",
            // The day was guessed wrong: 7:00 today is over
            alarm("07:00", "2026-12-15") to "2026-12-16"
        )) assertEquals(alarm, day, processItems(alarm).saved.single().item.date)

        assertNull(processItems(alarm("06:30", days = "MON,FRI")).saved.single().item.date)
        assertEquals("alarm 06:30 MONDAY,FRIDAY", clock!!.calls.last())
    }

    @Test
    fun `alarm too far ahead is refused instead of ringing on the wrong day`() {
        for (asked in listOf(alarm("07:00", "2026-12-18"), alarm("22:00", "2026-12-16"))) {
            val outcome = processItems(asked) as Outcome.Saved
            assertEquals(CaptureProcessor.TOO_FAR_AHEAD, outcome.rejected.single().reason)
            assertTrue(outcome.items.isEmpty())
        }
        assertTrue(clock!!.calls.isEmpty())
        assertTrue(store.list().isEmpty())

        val rejected = (processItems(alarm("07:00", "2026-12-18")) as Outcome.Saved).rejected.single()
        val saved = runBlocking { processor().saveAlarmAsEvent(rejected.item) }
        assertEquals(SavedRef.Event(1), saved.ref)
        assertEquals(0, events.saved.single().reminderMinutes)
    }

    @Test
    fun `unfinished or impossible requests are explained`() {
        val outcome = processItems(timer(""), timer("25:00:00"), """{"type":"alarm","title":""}""") as Outcome.Saved
        assertEquals(
            listOf("Say how long it should run.", "Timers can't be longer than 24 hours.", "Say what time it should ring."),
            outcome.rejected.map { it.reason }
        )
        assertTrue(clock!!.calls.isEmpty())
    }

    @Test
    fun `a timer is never set late`() {
        val capture = capture()
        replyTranscript("ten minute timer and buy milk"); reply("", 503)
        assertEquals(Outcome.Later, process(capture))

        // Retried in the background, where TickTick is still down
        clock = null
        replyItems(timer("00:10:00"), task); reply("", 503)
        val first = process(capture) as Outcome.Saved
        assertTrue(first.rejected.single().reason.contains("no connection"))
        assertEquals(Unsaved(1, null), first.unsaved)

        // The timer is neither retried nor reported again
        clock = FakeClock()
        requests()
        reply("""{"tasks":[]}"""); replyCreated("t1", "Buy milk")
        val second = process(capture) as Outcome.Saved
        assertEquals(listOf("Buy milk"), second.titles)
        assertTrue(second.rejected.isEmpty())
        assertTrue(clock!!.calls.isEmpty())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `a timer asked for on the watch is set in the background, unless it's late`() {
        clock = null
        fun ask(secondsAgo: Long, fromWatch: Boolean = true, seconds: Int = 30): Outcome.Saved {
            replyTranscript("ten minute timer"); replyItems(timer("00:10:00", "Pasta"))
            val wav = ByteArray(44 + seconds * 32_000)
            return process(store.add(wav, tuesdayEvening.minusSeconds(secondsAgo), fromWatch)) as Outcome.Saved
        }

        assertTrue(ask(secondsAgo = 35).rejected.single().reason.contains("Display over other apps"))

        watchClock = FakeClock()
        assertEquals(SavedRef.Clock(true, 0), ask(secondsAgo = 35).items.single().ref)
        assertEquals(listOf("timer 600 Pasta"), watchClock!!.calls)
        // It took five minutes to say
        assertEquals(1, ask(secondsAgo = 310, seconds = 300).items.size)

        assertTrue(ask(secondsAgo = 200).rejected.single().reason.contains("no connection"))
        assertTrue("not from the watch", ask(secondsAgo = 35, fromWatch = false).rejected.single().reason.contains("no connection"))
        assertEquals(2, watchClock!!.calls.size)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `blank transcript and nothing to add are dropped`() {
        replyTranscript(" ")
        assertEquals(Outcome.Nothing, process(capture()))
        replyTranscript("what's the weather"); replyItems()
        assertEquals(Outcome.NotUnderstood("what's the weather"), process(capture()))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `missing audio blocks instead of crashing`() {
        val capture = capture()
        assertTrue(folder.root.resolve("captures/${capture.id}.wav").delete())
        assertTrue(process(capture) is Outcome.Blocked)
    }

    @Test
    fun `discarded recording does not come back`() {
        val capture = capture()
        store.remove(capture.id)
        store.update(capture.copy(attempts = 1))
        assertNull(store.get(capture.id))
        assertEquals(Outcome.Nothing, process(capture))
    }

    /** Answers with [body], but only after the user did [first]. */
    private fun answerAfter(body: String, first: () -> Unit) {
        val dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                first()
                return MockResponse().setBody(body)
            }
        }
        server.dispatcher = dispatcher
    }

    @Test
    fun `nothing is added if it is discarded while being understood`() {
        val capture = share("Lunch tomorrow at 1pm")
        answerAfter(sharedReply(lunch)) { store.remove(capture.id) }
        assertEquals(Outcome.Nothing, process(capture))
        assertTrue(events.saved.isEmpty() && store.list().isEmpty())
    }

    @Test
    fun `discarding while an event is saved removes it and skips the rest`() {
        val capture = capture()
        replyTranscript("dentist and milk"); replyItems(event, task)
        events.afterSave = { store.remove(capture.id) }
        assertEquals(Outcome.Nothing, process(capture))
        assertEquals(listOf(1L), events.deleted)
        assertEquals(2, requests().size)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `discarding while a task is sent removes it`() {
        val capture = capture()
        assertTrue(store.update(capture.copy(transcript = "milk", entries = listOf(Entry(SpokenItem(SpokenItem.Type.TASK, "Buy milk"))))))
        answerAfter("""{"id":"t1","projectId":"inbox1","title":"Buy milk"}""") { store.remove(capture.id) }
        assertEquals(Outcome.Nothing, process(capture))
        assertEquals(listOf("POST", "DELETE"), requests().map { it.method })
    }

    @Test
    fun `an item that can't be removed after discarding is still reported`() {
        for (discard in listOf<(String) -> Unit>({ store.remove(it) }, { store.takeBack(it) })) {
            val capture = capture()
            replyTranscript("dentist"); replyItems(event)
            events.deleteError = ServiceException("No access.", retryable = false)
            events.afterSave = { discard(capture.id) }
            assertEquals(listOf("Dentist"), process(capture).titles)
        }
    }

    @Test
    fun `what was added before discarding stays and is reported, unless it is undone`() {
        for (undone in listOf(false, true)) {
            events.saved.clear(); events.deleted.clear()
            val capture = capture()
            replyTranscript("two things"); replyItems(event, event.replace("Dentist", "Lunch"))
            events.afterSave = {
                if (events.saved.size == 2) {
                    if (undone) assertEquals(listOf(SavedItem::class), store.takeBack(capture.id).map { it::class })
                    else store.remove(capture.id)
                }
            }
            val outcome = process(capture)
            if (undone) assertEquals(Outcome.Nothing, outcome) else assertEquals(listOf("Dentist"), outcome.titles)
            assertEquals(listOf(2L), events.deleted)
        }
    }

    @Test
    fun `items added by a later retry can be taken back`() {
        val capture = capture()
        replyTranscript("dentist and milk"); replyItems(event, task); reply("", 503)
        assertEquals(Unsaved(1, null), (process(capture) as Outcome.Saved).unsaved)
        reply("""{"tasks":[]}"""); replyCreated("t1", "Buy milk")
        assertEquals(listOf("Buy milk"), process(capture).titles)
        assertTrue(store.list().isEmpty())

        val added = store.takeBack(capture.id)
        assertEquals(listOf(SavedRef.Event(1), SavedRef.Task("inbox1", "t1")), added.map { it.ref })
        assertEquals(listOf("Home", "Inbox"), added.map { it.destination })
        assertTrue(store.takeBack(capture.id).isEmpty())
    }

    @Test
    fun `only lists that accept tasks are offered`() {
        reply(
            """[{"id":"a","name":"Work","kind":"TASK","permission":"write"},{"id":"b","name":"Old","closed":true},
               {"id":"c","name":"Notes","kind":"NOTE"},{"id":"d","name":"Shared","permission":"read"},{"id":"e","name":"Home"}]"""
        )
        val client = TickTickClient(OkHttpClient(), "t", server.url("/tt").toString())
        assertEquals(listOf("Work", "Home"), runBlocking { client.getProjects() }.map { it.name })
        assertFalse(requests().isEmpty())
    }

    private val logged get() = log.list().single()
    private val loggedLines get() = logged.lines.map { it.describe(is24Hour = false) }

    @Test
    fun `log says what was heard, what was added and what is left`() {
        val capture = capture()
        reply("", 503)
        process(capture)
        assertNull(logged.text)
        assertEquals("Not added yet. It will be retried automatically.", logged.status)

        replyTranscript("dentist and milk"); replyItems(event, task); reply("", 503)
        process(capture)
        assertEquals("dentist and milk", logged.text)
        assertEquals(listOf("Added to Home: Dentist · Tue, Dec 22 · 3:00 PM – 4:00 PM"), loggedLines)
        assertEquals("1 more item not added yet. It will be retried automatically.", logged.status)

        reply("""{"tasks":[]}"""); replyCreated("t1", "Buy milk")
        process(capture)
        assertEquals(listOf("Added to Home: Dentist · Tue, Dec 22 · 3:00 PM – 4:00 PM", "Added to Inbox: Buy milk"), loggedLines)
        assertNull(logged.status)
        assertFalse(logged.isShared)
    }

    @Test
    fun `what the log says was added can be undone, once, except timers`() {
        replyTranscript("x"); replyItems(event, task, timer("00:05:00")); replyCreated("t1", "Buy milk")
        process(capture())
        val undoable = logged.lines.filter { logged.canUndo(it) }
        assertEquals(setOf(SavedRef.Event(1), SavedRef.Task("inbox1", "t1")), undoable.map { it.ref }.toSet())

        val dentist = undoable.single { it.ref is SavedRef.Event }
        // On the card and in the log
        repeat(2) { runBlocking { processor().undo(logged.id, dentist.item, dentist.ref!!) } }
        assertEquals(listOf("Removed: Dentist · Tue, Dec 22 · 3:00 PM – 4:00 PM"), loggedLines.filter { it.startsWith("Removed") })
        assertEquals(listOf("Buy milk"), logged.lines.filter { logged.canUndo(it) }.map { it.item.title })

        val milk = logged.lines.single { logged.canUndo(it) }
        for ((code, reason) in listOf(404 to "It's no longer in that TickTick list.", 503 to "TickTick is having problems.")) {
            reply("", code)
            val error = assertThrows(ServiceException::class.java) {
                runBlocking { processor().undo(logged.id, milk.item, milk.ref!!) }
            }
            assertEquals(reason, error.message)
            assertTrue(logged.canUndo(milk))
        }
    }

    @Test
    fun `log entries from before 1_9_4 are shown without undo`() {
        val directory = folder.root.resolve("log").apply { mkdirs() }
        directory.resolve("old.json").writeText(
            """{"id":"old","at":"2026-12-15T12:00:00Z","isShared":false,"changedAt":${logTime.toEpochMilli()},"text":"milk",
               "lines":[{"item":{"type":"TASK","title":"Buy milk"},"result":"ADDED","detail":"Inbox"}]}"""
        )
        assertEquals(listOf("Added to Inbox: Buy milk"), loggedLines)
        assertFalse(logged.canUndo(logged.lines.single()))
    }

    @Test
    fun `log explains what couldn't be done`() {
        processItems(timer("25:00:00", "Roast"), timer("00:05:00"))
        assertEquals(
            listOf("Timer not started: Roast · 25 hours. Timers can't be longer than 24 hours.", "Timer started: 5 minutes"),
            loggedLines
        )
        for ((expected, run) in listOf<Pair<String, () -> Unit>>(
            "Nothing to add was found" to { processItems() },
            "No words were heard" to { replyTranscript(" "); process(capture()) },
            "No event found" to { replyShared(); process(share("hello")) },
            "Not added yet. Add your OpenRouter key in Settings." to {
                config = config.copy(openRouterKey = null); process(share("hello"))
            }
        )) {
            folder.root.resolve("log").deleteRecursively()
            run()
            assertEquals(expected, logged.status)
        }
    }

    @Test
    fun `discarding is logged and stays that way`() {
        val capture = share("Lunch tomorrow at 1pm")
        answerAfter(sharedReply(lunch)) {
            log.discarded(capture.id)
            store.remove(capture.id)
        }
        process(capture)
        assertEquals("Discarded", logged.status)
        assertTrue(logged.isShared && logged.lines.isEmpty())
    }

    @Test
    fun `log entries are deleted an hour after they last changed`() {
        processItems(event)
        val first = logged
        logTime = logTime.plusSeconds(59 * 60)
        replyTranscript("milk"); replyItems(task); replyCreated("t1", "Buy milk")
        process(capture())
        assertEquals(2, log.list().size)

        logTime = logTime.plusSeconds(60)
        assertTrue(first.id !in log.list().map { it.id })
        assertEquals(1, folder.root.resolve("log").list()!!.size)
        log.add(first.id, LogLine(first.lines[0].item, LogLine.Result.REMOVED))
        assertEquals(1, log.list().size)

        logTime = logTime.plusSeconds(59 * 60)
        assertFalse(log.prune())
        assertEquals(0, folder.root.resolve("log").list()!!.size)
    }

    @Test
    fun `a broken log doesn't stop anything from being added`() {
        folder.root.resolve("log").writeText("not a directory")
        assertEquals(listOf("Dentist"), processItems(event).titles)
        assertTrue(log.list().isEmpty())
    }

    private fun share(text: String): Capture = store.addText(text, tuesdayEvening)
    private fun sharedReply(vararg events: String): String {
        val json = events.joinToString(",", """{"events":[""", "]}")
        return """{"choices":[{"message":{"content":"${json.replace("\"", "\\\"")}"}}]}"""
    }
    private fun replyShared(vararg events: String) = reply(sharedReply(*events))
    private val lunch = """{"title":"Lunch","start_date":"2026-12-16","start_time":"13:00"}"""

    @Test
    fun `shared text goes to the calendar without a transcription`() {
        // Word corrections are for misheard speech
        config = config.copy(corrections = listOf(WordCorrection("Lunch", "Brunch")), tickTickToken = null)
        replyShared(lunch)
        val outcome = process(share("Lunch tomorrow at 1pm"))
        assertEquals(listOf("Lunch"), outcome.titles)
        assertEquals("Lunch tomorrow at 1pm", events.saved.single().description)
        val request = requests().single()
        assertEquals("/or/chat/completions", request.path)
        val body = request.body.readUtf8()
        assertTrue(body, "shared_events" in body && "Lunch tomorrow at 1pm" in body && "\"data_collection\":\"deny\"" in body)
        assertEquals(0, folder.root.resolve("captures").list()!!.size)
    }

    @Test
    fun `shared text can have several events, each with the text`() {
        val text = "Practice Jul 4th, 12th and 15th at 5. Bring water"
        val days = listOf("2027-07-04", "2027-07-12", "2027-07-15")
        replyShared(*days.map { """{"title":"Practice","start_date":"$it","start_time":"17:00"}""" }.toTypedArray())
        assertEquals(List(3) { "Practice" }, process(share(text)).titles)
        assertEquals(days, events.saved.map { it.startDate.toString() })
        assertEquals(List(3) { text }, events.saved.map { it.description })
        assertEquals(3, logged.lines.count { logged.canUndo(it) })
    }

    @Test
    fun `text shared offline is added later, on the day that was meant`() {
        val capture = share("Lunch tomorrow at 1pm")
        reply("", 503)
        assertEquals(Outcome.Later, process(capture))
        assertTrue(store.get(capture.id)!!.isShared)
        requests()

        replyShared(lunch)
        assertEquals(1, process(capture).saved.size)
        assertTrue("shared on Tuesday 2026-12-15" in requests().single().body.readUtf8())
        assertEquals(Outcome.Nothing, process(capture))
        assertEquals(1, events.saved.size)
    }

    @Test
    fun `shared text is kept while there is no key`() {
        config = config.copy(openRouterKey = null)
        val capture = share("Lunch tomorrow at 1pm")
        assertTrue((process(capture) as Outcome.Blocked).reason.contains("OpenRouter key"))
        assertNotNull(store.get(capture.id))
    }

    @Test
    fun `shared text without an event is dropped`() {
        replyShared()
        assertEquals(Outcome.NotUnderstood("https://x.y"), process(share("https://x.y")))
        assertTrue(store.list().isEmpty() && events.saved.isEmpty())
    }

    private fun answer(capture: Capture, index: Int, add: Boolean) = runBlocking { processor().answer(capture.id, index, add) }
    private val Outcome.questions get() = (this as Outcome.Saved).questions

    @Test
    fun `an overlapping event is only added once the user says so`() {
        events.busy = listOf("Lunch")
        replyTranscript("dentist tuesday at 3"); replyItems(event)
        val capture = capture()
        val question = process(capture).questions.single()
        assertEquals("Dentist", question.item.title)
        assertEquals(listOf("Lunch"), question.overlaps)
        assertEquals("1 event overlaps with others. Waiting for your answer.", log.list().single().status)
        // Still asked if it's tried again before there is an answer
        assertEquals(listOf(question), process(capture).questions)
        assertTrue(events.saved.isEmpty())

        answer(capture, question.index, add = true)
        assertEquals(listOf("Dentist"), process(capture).titles)
        assertEquals(1, events.saved.size)
        assertNull(log.list().single().status)
        assertTrue(store.list().isEmpty())
        assertEquals("Nothing was sent again", 2, requests().size)
    }

    @Test
    fun `an overlapping event that isn't wanted is never added`() {
        events.busy = listOf("Lunch")
        replyTranscript("dentist tuesday at 3"); replyItems(event)
        val capture = capture()
        process(capture)
        answer(capture, 0, add = false)
        // Too late to change it
        answer(capture, 0, add = true)
        assertEquals(Outcome.Declined, process(capture))
        assertTrue(events.saved.isEmpty() && store.list().isEmpty())
        val entry = log.list().single()
        assertNull(entry.status)
        assertEquals(LogLine.Result.DECLINED, entry.lines.single().result)
        assertFalse(entry.canUndo(entry.lines.single()))
        assertEquals("Not added, as it overlaps: Dentist · Tue, Dec 22 · 3:00 PM – 4:00 PM", entry.lines.single().describe(false).replace('\u202f', ' '))
    }

    @Test
    fun `an overlapping event is added without an answer once there is room`() {
        events.busy = listOf("Lunch")
        replyTranscript("dentist tuesday at 3"); replyItems(event)
        val capture = capture()
        process(capture)
        events.busy = emptyList()
        assertEquals(listOf("Dentist"), process(capture).titles)
    }

    @Test
    fun `an overlapping event doesn't hold back the rest`() {
        events.busy = listOf("Lunch")
        replyTranscript("dentist, milk and a timer")
        replyItems(event, task, """{"type":"timer","title":"","duration":"00:05:00"}""")
        loseReply()
        val capture = capture()
        val outcome = process(capture) as Outcome.Saved
        assertEquals(listOf(0), outcome.questions.map { it.index })
        // The event isn't counted, as it's not retried without an answer
        assertEquals(Unsaved(1, null), outcome.unsaved)
        assertEquals(listOf(1), store.get(capture.id)!!.unsaved.map { entry -> store.get(capture.id)!!.entries!!.indexOf(entry) })
    }

    @Test
    fun `events from the same recording may overlap`() {
        replyTranscript("dentist tuesday at 3, and call Bob at 3"); replyItems(event, event.replace("Dentist", "Call Bob"))
        process(capture())
        assertEquals(setOf(1L), events.exceptions)
        assertEquals(2, events.saved.size)
    }

    @Test
    fun `overlaps are described without saying too much`() {
        fun describe(vararg titles: String, withTitles: Boolean = true) =
            Question(0, SpokenItem(SpokenItem.Type.EVENT, "Dentist"), titles.toList()).describeOverlaps(withTitles)
        assertEquals("Overlaps with Lunch", describe("Lunch"))
        assertEquals("Overlaps with Lunch and Gym", describe("Lunch", "Gym"))
        assertEquals("Overlaps with Lunch and 2 more", describe("Lunch", "Gym", "Work"))
        assertEquals("Overlaps with Lunch and 1 more", describe("", "Lunch"))
        assertEquals("Overlaps with another event", describe(""))
        assertEquals("Overlaps with another event", describe("Lunch", withTitles = false))
        assertEquals("Overlaps with 2 other events", describe("Lunch", "Gym", withTitles = false))
    }
}
