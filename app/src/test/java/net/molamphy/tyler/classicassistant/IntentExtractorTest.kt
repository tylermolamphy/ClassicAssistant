package net.molamphy.tyler.classicassistant

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import net.molamphy.tyler.classicassistant.assist.IntentExtractor
import net.molamphy.tyler.classicassistant.assist.SpokenItem
import net.molamphy.tyler.classicassistant.assist.SpokenItem.Type
import net.molamphy.tyler.classicassistant.network.ServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentExtractorTest {

    private val today = LocalDate.of(2026, 12, 15)

    private fun parse(vararg fields: Pair<String, String>): SpokenItem = IntentExtractor.parseReply(
        fields.joinToString(",", "{\"items\":[{", "}]}") { (k, v) -> "\"$k\":\"$v\"" }, today
    ).single()

    @Test
    fun `event without an end lasts an hour`() {
        val item = parse("type" to "event", "title" to "Dentist", "start_date" to "2026-12-22", "start_time" to "15:00")
        assertEquals(Type.EVENT, item.type)
        assertEquals("16:00", item.endTime)
        assertEquals(0L, item.endDayOffset)
        val event = item.toCalendarEvent("said")
        assertEquals(LocalDate.of(2026, 12, 22), event.startDate)
        assertEquals(LocalTime.of(15, 0), event.startTime)
        assertEquals("said", event.description)
    }

    @Test
    fun `overnight events end the next day however the model writes it`() {
        for (endDate in listOf("", "2026-12-18", "2026-12-19")) {
            val item = parse(
                "type" to "event", "title" to "Party", "start_date" to "2026-12-18",
                "start_time" to "22:00", "end_date" to endDate, "end_time" to "01:00"
            )
            assertEquals(endDate, "01:00" to 1L, item.endTime to item.endDayOffset)
        }
        val late = parse("type" to "event", "title" to "Drinks", "start_date" to "2026-12-18", "start_time" to "23:30")
        assertEquals("00:30" to 1L, late.endTime to late.endDayOffset)
    }

    @Test
    fun `end before the start on another day falls back to an hour`() {
        val item = parse(
            "type" to "event", "title" to "Trip", "start_date" to "2026-12-18",
            "start_time" to "10:00", "end_date" to "2026-12-10", "end_time" to "12:00"
        )
        assertEquals("11:00" to 0L, item.endTime to item.endDayOffset)
    }

    @Test
    fun `all-day events can last several days`() {
        val item = parse(
            "type" to "event", "title" to "Vacation", "start_date" to "2027-01-04", "end_date" to "2027-01-08"
        )
        val event = item.toCalendarEvent("")
        assertTrue(event.isAllDay)
        assertEquals(LocalDate.of(2027, 1, 8), event.endDate)
        assertEquals("Mon, Jan 4 – Fri, Jan 8", item.describeWhen(false))
    }

    @Test
    fun `time without a date means the day it was spoken`() {
        assertEquals("2026-12-15", parse("type" to "task", "title" to "Call mom", "start_time" to "17:00").date)
    }

    @Test
    fun `timers have a length and maybe a name`() {
        for ((duration, seconds, text) in listOf(
            Triple("00:10:00", 600, "10 minutes"), Triple("00:90:00", 5400, "1 hour 30 minutes"),
            Triple("00:01:30", 90, "1 minute 30 seconds"), Triple("00:00:45", 45, "45 seconds")
        )) {
            val item = parse("type" to "timer", "title" to "", "duration" to duration)
            assertEquals(Type.TIMER to seconds, item.type to item.seconds)
            assertEquals(text, item.describeWhen(false))
        }
        assertEquals("Pasta", parse("type" to "timer", "title" to " Pasta ", "duration" to "00:09:00").title)
        assertNull(parse("type" to "timer", "title" to "", "duration" to "").seconds)
        assertNull(parse("type" to "timer", "title" to "", "duration" to "00:00:00").seconds)
    }

    @Test
    fun `alarms ring once or on certain days`() {
        val once = parse("type" to "alarm", "title" to "", "start_time" to "07:00")
        assertEquals(Type.ALARM to "07:00", once.type to once.startTime)
        assertNull("Today must not be assumed, as 7:00 may be tomorrow", once.date)

        val weekdays = parse(
            "type" to "alarm", "title" to "Work", "start_date" to "2026-12-16", "start_time" to "06:30",
            "repeat_days" to "MON, TUE,wed,THU,FRI"
        )
        assertNull(weekdays.date)
        assertEquals("Weekdays · 6:30 AM", weekdays.describeWhen(false))
        val some = parse("type" to "alarm", "title" to "", "start_time" to "09:00", "repeat_days" to "WED,MON")
        assertEquals("Mon, Wed · 09:00", some.describeWhen(true))
        assertNull(parse("type" to "alarm", "title" to "").startTime)
    }

    @Test
    fun `alarm turned into an event reminds at its start`() {
        val event = SpokenItem(Type.ALARM, "", "2026-12-18", "23:50").alarmAsCalendarEvent()
        assertEquals("Alarm" to 0, event.title to event.reminderMinutes)
        assertEquals(LocalTime.of(0, 5) to LocalDate.of(2026, 12, 19), event.endTime to event.endDate)
    }

    @Test
    fun `event without any date becomes a task`() {
        assertEquals(Type.TASK, parse("type" to "event", "title" to "Lunch with Sam").type)
    }

    @Test
    fun `no items means nothing to add`() {
        assertTrue(IntentExtractor.parseReply("{\"items\":[]}", today).isEmpty())
    }

    @Test
    fun `every item is returned in order`() {
        val reply = """{"items":[{"type":"task","title":"Do dishes"},
            {"type":"event","title":"Dentist","start_date":"2026-12-22","start_time":"15:00"},
            {"type":"task","title":"Take out trash","start_date":"2026-12-16"}]}"""
        val items = IntentExtractor.parseReply(reply, today)
        assertEquals(listOf("Do dishes", "Dentist", "Take out trash"), items.map { it.title })
        assertEquals(listOf(Type.TASK, Type.EVENT, Type.TASK), items.map { it.type })
        assertEquals(listOf(null, "2026-12-22", "2026-12-16"), items.map { it.date })
    }

    private fun parseIdea(subtasks: String) = IntentExtractor.parseReply(
        """{"items":[{"type":"idea","title":"Garage workshop","subtasks":[$subtasks]}]}""", today
    ).single()

    @Test
    fun `an idea is a task with subtasks`() {
        val idea = parseIdea(
            """{"title":"Measure the garage"},{"title":"Call Bob","start_date":"2026-12-18"},{"title":"Buy wood","start_time":"17:00"}"""
        )
        assertEquals(Type.TASK to true, idea.type to idea.isIdea)
        assertEquals(
            listOf(
                SpokenItem.Subtask("Measure the garage"), SpokenItem.Subtask("Call Bob", "2026-12-18"),
                SpokenItem.Subtask("Buy wood", "2026-12-15", "17:00")
            ),
            idea.subtasks
        )
        assertEquals("3 subtasks", idea.describeSubtasks())
    }

    @Test
    fun `an idea with only one thing to do has no subtasks`() {
        assertEquals(emptyList<SpokenItem.Subtask>(), parseIdea("""{"title":"Measure the garage"}""").subtasks)
        assertNull(parseIdea("").describeSubtasks())
    }

    @Test
    fun `reply wrapped in a code block still works`() {
        val reply = "```json\n{\"items\":[{\"type\":\"task\",\"title\":\"Buy milk\"}]}\n```"
        assertEquals("Buy milk", IntentExtractor.parseReply(reply, today).single().title)
    }

    @Test
    fun `unusable replies are rejected so they can be retried`() {
        val replies = listOf(
            "", "}{", "Sorry, I can't", "[]", "{}", "{\"type\":\"task\",\"title\":\"x\"}",
            // Cut off part way
            "{\"items\":[{\"type\":\"task\",\"title\":\"x\"},{\"type\":\"ta"
        ) + listOf(
            "{\"title\":\"x\"}",
            "{\"type\":\"reminder\",\"title\":\"x\"}",
            "{\"type\":\"task\",\"title\":\" \"}",
            "{\"type\":\"timer\",\"duration\":\"ten minutes\"}",
            "{\"type\":\"alarm\",\"start_time\":\"07:00\",\"repeat_days\":\"SOMEDAY\"}",
            "{\"type\":\"event\",\"title\":\"x\",\"start_date\":\"2026-02-30\"}",
            "{\"type\":\"event\",\"title\":\"x\",\"start_date\":\"2026-12-20\",\"start_time\":\"3pm\"}"
        ).map { bad -> "{\"items\":[{\"type\":\"task\",\"title\":\"fine\"},$bad]}" }
        for (reply in replies) {
            val error = assertThrows(reply, ServiceException::class.java) { IntentExtractor.parseReply(reply, today) }
            assertTrue(reply, error.retryable)
        }
    }

    @Test
    fun `prompt gives the spoken date and correct weekdays`() {
        val prompt = IntentExtractor.systemPrompt(ZonedDateTime.of(2026, 12, 15, 14, 5, 0, 0, ZoneId.of("America/New_York")))
        assertTrue(prompt, "spoken on Tuesday 2026-12-15 at 14:05 (America/New_York)" in prompt)
        assertTrue(prompt, "- Tuesday 2026-12-22" in prompt)
        assertTrue(prompt, "\n- Wednesday 2026-12-16\n" in prompt)
    }

    @Test
    fun `tasks use TickTick's date format in the spoken time zone`() {
        val zone = ZoneId.of("America/New_York")
        val timed = SpokenItem(Type.TASK, "Call mom", "2026-12-15", "17:00").toTask(zone, null)
        assertEquals("2026-12-15T17:00:00-0500", timed.dueDate)
        assertEquals(false, timed.isAllDay)
        val dated = SpokenItem(Type.TASK, "Report", "2026-12-18").toTask(zone, "p1")
        assertEquals("2026-12-18T00:00:00-0500", dated.dueDate)
        assertEquals(true, dated.isAllDay)
        val undated = SpokenItem(Type.TASK, "Buy milk").toTask(zone, null)
        assertNull(undated.dueDate)
        assertNull(undated.isAllDay)
    }

    @Test
    fun `times are described in the device's format`() {
        val item = SpokenItem(Type.EVENT, "Party", "2026-12-18", "22:00", "01:00", endDayOffset = 1)
        assertEquals("Fri, Dec 18 · 22:00 – Sat, Dec 19 01:00", item.describeWhen(true))
        assertEquals("Fri, Dec 18 · 3:00 PM – 4:00 PM", SpokenItem(Type.EVENT, "x", "2026-12-18", "15:00", "16:00").describeWhen(false))
    }
}
