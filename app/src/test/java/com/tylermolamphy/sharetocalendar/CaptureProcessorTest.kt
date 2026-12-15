package com.tylermolamphy.sharetocalendar

import com.tylermolamphy.sharetocalendar.assist.Capture
import com.tylermolamphy.sharetocalendar.assist.CaptureProcessor
import com.tylermolamphy.sharetocalendar.assist.CaptureStore
import com.tylermolamphy.sharetocalendar.assist.EventStore
import com.tylermolamphy.sharetocalendar.assist.Outcome
import com.tylermolamphy.sharetocalendar.assist.SavedRef
import com.tylermolamphy.sharetocalendar.assist.VoiceConfig
import com.tylermolamphy.sharetocalendar.model.CalendarEvent
import com.tylermolamphy.sharetocalendar.network.OpenRouterClient
import com.tylermolamphy.sharetocalendar.network.TickTickClient
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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
    private val events = FakeEvents()
    private var config = VoiceConfig("or-key", "speech", "text", "tt-token", null, "Inbox")

    private class FakeEvents : EventStore {
        val saved = mutableListOf<CalendarEvent>()
        override suspend fun save(event: CalendarEvent): Pair<Long, String> {
            saved += event
            return saved.size.toLong() to "Home"
        }
        override suspend fun delete(eventId: Long) = true
    }

    @Before
    fun setUp() {
        server.start()
        store = CaptureStore(folder.root.resolve("captures"))
    }

    @After
    fun tearDown() = server.shutdown()

    private fun processor(): CaptureProcessor {
        val http = OkHttpClient.Builder()
            .readTimeout(500, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        return CaptureProcessor(
            store, events, { config },
            { OpenRouterClient(http, it, server.url("/or").toString()) },
            { TickTickClient(http, it, server.url("/tt").toString()) }
        )
    }

    private fun capture(): Capture = store.add(byteArrayOf(1, 2, 3), ZonedDateTime.now())
    private fun process(capture: Capture) = runBlocking { processor().process(capture.id) }
    private fun reply(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    private fun replyTranscript(text: String) = reply("""{"text":"$text"}""")
    private fun replyItem(json: String) =
        reply("""{"choices":[{"message":{"content":"${json.replace("\"", "\\\"")}"}}]}""")
    private fun requests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.toList()

    private val task = """{"type":"task","title":"Buy milk"}"""
    private val event = """{"type":"event","title":"Dentist","start_date":"2026-12-22","start_time":"15:00"}"""

    private fun objectId(created: Instant) = "%08x".format(created.epochSecond) + "0123456789abcdef"

    @Test
    fun `event goes to the calendar and the recording is deleted`() {
        replyTranscript("dentist tuesday at 3"); replyItem(event)
        val outcome = process(capture()) as Outcome.Saved
        assertEquals("Home", outcome.destination)
        assertEquals("dentist tuesday at 3", events.saved.single().description)
        assertEquals(0, folder.root.resolve("captures").list()!!.size)
    }

    @Test
    fun `requests carry the key, audio and privacy setting`() {
        replyTranscript("dentist"); replyItem(event)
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
        replyTranscript("buy milk"); replyItem(task)
        reply("""{"id":"t1","projectId":"inbox123","title":"Buy milk"}""")
        val outcome = process(capture()) as Outcome.Saved
        assertEquals(SavedRef.Task("inbox123", "t1"), outcome.ref)
        val create = requests()[2]
        assertEquals("/tt/task", create.path)
        assertEquals("Bearer tt-token", create.getHeader("Authorization"))
        assertEquals("""{"title":"Buy milk"}""", create.body.readUtf8())

        reply("")
        runBlocking { processor().undo(outcome.ref) }
        val delete = requests().single()
        assertEquals("DELETE /tt/project/inbox123/task/t1", "${delete.method} ${delete.path}")
    }

    @Test
    fun `retry continues after the last finished step`() {
        val capture = capture()
        replyTranscript("dentist"); reply("", 503)
        assertEquals(Outcome.Later, process(capture))
        assertEquals("dentist", store.get(capture.id)!!.transcript)
        requests()

        replyItem(event)
        assertTrue(process(capture) is Outcome.Saved)
        assertEquals(listOf("/or/chat/completions"), requests().map { it.path })
        assertEquals(1, events.saved.size)
    }

    private fun submitWithLostReply(): Capture {
        val capture = capture()
        replyTranscript("buy milk"); replyItem(task)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(Outcome.Later, process(capture))
        requests()
        return capture
    }

    @Test
    fun `task whose reply was lost is found instead of added twice`() {
        val capture = submitWithLostReply()
        val id = objectId(Instant.now())
        reply("""{"tasks":[{"id":"$id","projectId":"inbox1","title":"Buy milk"}]}""")
        assertEquals(SavedRef.Task("inbox1", id), (process(capture) as Outcome.Saved).ref)
        assertEquals(listOf("GET /tt/project/inbox/data"), requests().map { "${it.method} ${it.path}" })
    }

    @Test
    fun `an older task with the same title is not mistaken for this one`() {
        val capture = submitWithLostReply()
        val old = objectId(Instant.now().minusSeconds(86_400))
        reply("""{"tasks":[{"id":"$old","projectId":"inbox1","title":"Buy milk"}]}""")
        reply("""{"id":"new","projectId":"inbox1","title":"Buy milk"}""")
        assertEquals(SavedRef.Task("inbox1", "new"), (process(capture) as Outcome.Saved).ref)
    }

    @Test
    fun `problems only the user can fix are kept and explained`() {
        val badKey = capture()
        reply("", 401)
        assertTrue((process(badKey) as Outcome.Blocked).reason.contains("OpenRouter rejected the key"))
        assertNotNull(store.get(badKey.id)!!.blockedReason)

        val noToken = capture()
        config = config.copy(tickTickToken = null)
        replyTranscript("buy milk"); replyItem(task)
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

    @Test
    fun `blank transcript and nothing to add are dropped`() {
        replyTranscript(" ")
        assertEquals(Outcome.Nothing, process(capture()))
        replyTranscript("what's the weather"); replyItem("""{"type":"none","title":""}""")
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
}
