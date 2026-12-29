package net.molamphy.tyler.classicassistant

import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.InboxReminders
import net.molamphy.tyler.classicassistant.network.TickTickClient
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InboxRemindersTest {
    private val nine = LocalTime.of(9, 0)
    private val evening = LocalTime.of(17, 30)
    private val reminders = InboxReminders(enabled = true, times = listOf(nine, evening))

    private fun next(now: String, from: InboxReminders = reminders) = from.next(ZonedDateTime.parse(now))?.toString()

    @Test
    fun next_isTheFirstTimeStillToCome() {
        assertEquals("2026-12-24T09:00-05:00[America/New_York]", next("2026-12-24T08:59:59-05:00[America/New_York]"))
        assertEquals("2026-12-24T17:30-05:00[America/New_York]", next("2026-12-24T12:00-05:00[America/New_York]"))
        assertEquals("2026-12-25T09:00-05:00[America/New_York]", next("2026-12-24T18:00-05:00[America/New_York]"))
    }

    @Test
    fun next_isNotTheOneThatIsDueNow() {
        assertEquals("2026-12-24T17:30Z[UTC]", next("2026-12-24T09:00Z[UTC]"))
        assertEquals("2026-12-25T09:00Z[UTC]", next("2026-12-24T09:00Z[UTC]", InboxReminders(true, listOf(nine))))
    }

    @Test
    fun next_keepsTheTimeOfDay_whenTheClocksChange() {
        assertEquals("2026-03-08T09:00-04:00[America/New_York]", next("2026-03-07T18:00-05:00[America/New_York]"))
        // 2:30 doesn't exist on that day
        val night = InboxReminders(true, listOf(LocalTime.of(2, 30)))
        assertEquals("2026-03-08T03:30-04:00[America/New_York]", next("2026-03-07T18:00-05:00[America/New_York]", night))
        // 1:30 exists twice, but is only due once
        val twice = InboxReminders(true, listOf(LocalTime.of(1, 30)))
        assertEquals("2026-11-02T01:30-05:00[America/New_York]", next("2026-11-01T01:30-04:00[America/New_York]", twice))
    }

    @Test
    fun next_withoutTimes_isNull() = assertNull(next("2026-12-24T12:00Z[UTC]", InboxReminders(enabled = true)))

    @Test
    fun times_areSorted_withoutDuplicates() {
        assertEquals(listOf(nine, evening), InboxReminders().with(evening).with(nine).with(evening).times)
        assertEquals(listOf(evening), reminders.without(nine).times)
    }

    @Test
    fun undatedTasks_haveNeitherDate() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"project":{"id":"inbox1"},"tasks":[
                        {"id":"a","title":"None"},
                        {"id":"b","title":"Null","startDate":null,"dueDate":""},
                        {"id":"c","title":"Start","startDate":"2026-12-24T03:00:00+0000"},
                        {"id":"d","title":"Due","dueDate":"2026-12-24T03:00:00+0000"}]}"""
                )
            )
            val tasks = TickTickClient(OkHttpClient(), "t", server.url("/tt").toString()).getOpenTasks(null)
            assertEquals(listOf("None", "Null"), tasks.filter { it.isUndated }.map { it.title })
            assertEquals("/tt/project/inbox/data", server.takeRequest().path)
        }
    }
}
