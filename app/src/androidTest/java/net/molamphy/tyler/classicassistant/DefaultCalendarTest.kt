package net.molamphy.tyler.classicassistant

import android.Manifest
import android.content.ContentValues
import android.provider.CalendarContract
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.data.CalendarRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DefaultCalendarTest {

    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.READ_CALENDAR,
        Manifest.permission.WRITE_CALENDAR
    )

    @get:Rule(order = 1)
    val composeTestRule = createEmptyComposeRule()

    private var testCalendarId: Long = -1
    private var readOnlyCalendarId: Long = -1

    @Before
    fun seedCalendars() {
        testCalendarId = seedCalendar("CI Test Calendar", CalendarContract.Calendars.CAL_ACCESS_OWNER)
        readOnlyCalendarId = seedCalendar("CI Holidays", CalendarContract.Calendars.CAL_ACCESS_READ)
    }

    private fun seedCalendar(name: String, accessLevel: Int): Long {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.NAME, name)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, name)
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF1A73E8.toInt())
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, accessLevel)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, "test@local")
            put(CalendarContract.Calendars.ACCOUNT_NAME, "test@local")
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.VISIBLE, 1)
        }
        val uri = context.contentResolver.insert(
            CalendarContract.Calendars.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "test@local")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                .build(),
            values
        )
        return uri?.lastPathSegment?.toLong() ?: -1
    }

    @After
    fun removeCalendars() {
        for (id in listOf(testCalendarId, readOnlyCalendarId).filter { it > 0 }) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.contentResolver.delete(
                CalendarContract.Calendars.CONTENT_URI.buildUpon()
                    .appendPath(id.toString())
                    .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                    .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "test@local")
                    .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                    .build(),
                null, null
            )
        }
    }

    @Test
    fun settingsScreen_showsCalendarList() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // Wait for the calendar list to appear (async load from ContentResolver)
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("Select default calendar")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Top bar should say "ClassicAssistant"
            composeTestRule.onNodeWithText("ClassicAssistant").assertIsDisplayed()

            // Our seeded calendar should be visible
            composeTestRule.onNodeWithText("CI Test Calendar").assertIsDisplayed()
        }
    }

    @Test
    fun settingsScreen_hasEverythingOnOnePage_creditsLast() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("CI Test Calendar").fetchSemanticsNodes().isNotEmpty() &&
                    composeTestRule.onAllNodesWithText("Use defaults").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithText("Hold the power button", substring = true).assertIsDisplayed()
            val tops = listOf(
                "Select default calendar", "Voice assistant", "Setup", "OpenRouter", "TickTick",
                "Word corrections", "Models", "by Tyler Molamphy", "View on GitHub"
            ).map { composeTestRule.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }
            assertEquals(tops.sorted(), tops)
            composeTestRule.onNodeWithText("View on GitHub").performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun readOnlyCalendars_cantBeChosenOrUsed() {
        ActivityScenario.launch(MainActivity::class.java).use {
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("CI Test Calendar").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithText("CI Holidays").assertDoesNotExist()
        }
        val calendars = CalendarRepository(InstrumentationRegistry.getInstrumentation().targetContext.contentResolver)
        runBlocking {
            assertTrue(calendars.getCalendarName(testCalendarId) != null)
            // May have been chosen with an earlier version
            assertFalse(calendars.getCalendarName(readOnlyCalendarId) != null)
        }
    }

    @Test
    fun settingsScreen_selectDefaultCalendar() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // Wait for the calendar list to appear
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("CI Test Calendar")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Tap on the test calendar to select it
            composeTestRule.onNodeWithText("CI Test Calendar").performScrollTo().performClick()

            // Wait for async DataStore write + Flow emission to update the UI
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText(
                    "Events will be saved to \"CI Test Calendar\"",
                    substring = false
                ).fetchSemanticsNodes().isNotEmpty()
            }

            // The confirmation card should now show the selected calendar
            composeTestRule.onNodeWithText(
                "Events will be saved to \"CI Test Calendar\"",
                substring = false
            ).assertIsDisplayed()
        }
    }
}
