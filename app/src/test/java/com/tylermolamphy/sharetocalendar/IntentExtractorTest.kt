package com.tylermolamphy.sharetocalendar

import com.tylermolamphy.sharetocalendar.assist.IntentExtractor
import com.tylermolamphy.sharetocalendar.assist.SpokenItem
import com.tylermolamphy.sharetocalendar.assist.SpokenItem.Type
import com.tylermolamphy.sharetocalendar.network.ServiceException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentExtractorTest {

    private val today = LocalDate.of(2026, 12, 15)

    private fun parse(vararg fields: Pair<String, String>): SpokenItem? = IntentExtractor.parseReply(
        fields.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" }, today
    )

    @Test
    fun `event without an end lasts an hour`() {
        val item = parse("type" to "event", "title" to "Dentist", "start_date" to "2026-12-22", "start_time" to "15:00")!!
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
            )!!
            assertEquals(endDate, "01:00" to 1L, item.endTime to item.endDayOffset)
        }
        val late = parse("type" to "event", "title" to "Drinks", "start_date" to "2026-12-18", "start_time" to "23:30")!!
        assertEquals("00:30" to 1L, late.endTime to late.endDayOffset)
    }

    @Test
    fun `end before the start on another day falls back to an hour`() {
        val item = parse(
            "type" to "event", "title" to "Trip", "start_date" to "2026-12-18",
            "start_time" to "10:00", "end_date" to "2026-12-10", "end_time" to "12:00"
        )!!
        assertEquals("11:00" to 0L, item.endTime to item.endDayOffset)
    }

    @Test
    fun `all-day events can last several days`() {
        val item = parse(
            "type" to "event", "title" to "Vacation", "start_date" to "2027-01-04", "end_date" to "2027-01-08"
        )!!
        val event = item.toCalendarEvent("")
        assertTrue(event.isAllDay)
        assertEquals(LocalDate.of(2027, 1, 8), event.endDate)
        assertEquals("Mon, Jan 4 – Fri, Jan 8", item.describeWhen(false))
    }

    @Test
    fun `time without a date means the day it was spoken`() {
        assertEquals("2026-12-15", parse("type" to "task", "title" to "Call mom", "start_time" to "17:00")!!.date)
    }

    @Test
    fun `event without any date becomes a task`() {
        assertEquals(Type.TASK, parse("type" to "event", "title" to "Lunch with Sam")!!.type)
    }

    @Test
    fun `none means nothing to add`() {
        assertNull(parse("type" to "none"))
    }

    @Test
    fun `reply wrapped in a code block still works`() {
        val reply = "```json\n{\"type\":\"task\",\"title\":\"Buy milk\"}\n```"
        assertEquals("Buy milk", IntentExtractor.parseReply(reply, today)!!.title)
    }

    @Test
    fun `unusable replies are rejected so they can be retried`() {
        val replies = listOf(
            "", "}{", "Sorry, I can't", "[]", "{\"title\":\"x\"}",
            "{\"type\":\"reminder\",\"title\":\"x\"}",
            "{\"type\":\"task\",\"title\":\" \"}",
            "{\"type\":\"event\",\"title\":\"x\",\"start_date\":\"2026-02-30\"}",
            "{\"type\":\"event\",\"title\":\"x\",\"start_date\":\"2026-12-20\",\"start_time\":\"3pm\"}"
        )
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
