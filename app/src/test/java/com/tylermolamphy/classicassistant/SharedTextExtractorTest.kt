package com.tylermolamphy.classicassistant

import com.tylermolamphy.classicassistant.assist.SharedTextExtractor
import com.tylermolamphy.classicassistant.assist.SpokenItem
import com.tylermolamphy.classicassistant.network.ServiceException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedTextExtractorTest {

    private val today = LocalDate.of(2026, 12, 22)

    private fun parse(vararg fields: Pair<String, String>, text: String = "shared"): SpokenItem? =
        SharedTextExtractor.parseReply(
            fields.joinToString("", "{\"has_event\":true", "}") { (k, v) -> ",\"$k\":\"$v\"" }, text, today
        )

    @Test
    fun `every field is used`() {
        val item = parse(
            "title" to "Review", "start_date" to "2026-12-23", "start_time" to "15:00", "end_time" to "17:30",
            "location" to " Room 5 "
        )!!
        assertEquals(
            SpokenItem(SpokenItem.Type.EVENT, "Review", "2026-12-23", "15:00", "17:30", location = "Room 5"), item
        )
    }

    @Test
    fun `text without a date is for today`() {
        val allDay = parse("title" to "Gym")!!
        assertEquals("2026-12-22" to null, allDay.date to allDay.startTime)
        assertTrue(allDay.toCalendarEvent("").isAllDay)
        assertEquals("2026-12-22" to "18:00", parse("title" to "Gym", "start_time" to "18:00")!!.run { date to startTime })
    }

    @Test
    fun `overnight and multi-day events end on the right day`() {
        val party = parse("title" to "Party", "start_date" to "2026-12-31", "start_time" to "21:00", "end_time" to "01:00")!!
        assertEquals("01:00" to 1L, party.endTime to party.endDayOffset)
        val conference = parse("title" to "Conference", "start_date" to "2027-01-05", "end_date" to "2027-01-07")!!
        assertEquals(LocalDate.of(2027, 1, 7), conference.toCalendarEvent("").endDate)
    }

    @Test
    fun `a missing title comes from the text`() {
        assertEquals("Lunch at 1pm", parse("title" to " ", text = "\n  Lunch at 1pm\nbring cake")!!.title)
        assertEquals(150, parse("title" to "", text = "x".repeat(500))!!.title.length)
    }

    @Test
    fun `no event means nothing to add`() {
        assertNull(SharedTextExtractor.parseReply("""{"has_event":false,"title":""}""", "https://x.y", today))
    }

    @Test
    fun `unusable replies can be retried`() {
        for (reply in listOf(
            "", "Sorry", "{}", "{\"title\":\"x\"}",
            "{\"has_event\":true,\"title\":\"x\",\"start_date\":\"2027-02-30\"}",
            "{\"has_event\":true,\"title\":\"x\",\"start_time\":\"3 p.m.\"}"
        )) {
            val error = assertThrows(reply, ServiceException::class.java) {
                SharedTextExtractor.parseReply(reply, "shared", today)
            }
            assertTrue(reply, error.retryable)
        }
    }

    @Test
    fun `prompt follows the phone's date order, day and zone`() {
        val now = ZonedDateTime.of(2026, 12, 22, 14, 5, 0, 0, ZoneId.of("America/New_York"))
        val us = SharedTextExtractor.systemPrompt(now, Locale.US)
        assertTrue(us, "month/day: 3/5 is March 5" in us)
        assertTrue(us, "shared on Tuesday 2026-12-22 at 14:05 (America/New_York)" in us)
        assertTrue(us, "\n- Wednesday 2026-12-23\n" in us)
        assertFalse(us, "{upcoming}" in us)
        val uk = SharedTextExtractor.systemPrompt(now, Locale.UK)
        assertTrue(uk, "day/month: 3/5 is 3 May" in uk)
    }

    @Test
    fun `date order is known for other places`() {
        assertTrue(SharedTextExtractor.isMonthFirst(Locale.US))
        assertTrue(SharedTextExtractor.isMonthFirst(Locale.JAPAN))
        for (locale in listOf(Locale.UK, Locale.GERMANY, Locale.FRANCE)) {
            assertFalse("$locale", SharedTextExtractor.isMonthFirst(locale))
        }
    }
}
