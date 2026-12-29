package net.molamphy.tyler.classicassistant

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.molamphy.tyler.classicassistant.assist.ShareActivity
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Dark-mode UI tests that mirror [MainActivityTest] but force the system into
 * night mode first.  This verifies that the activity window theme (XML) and
 * Compose theme are both correct in dark mode — the root cause of issue #9
 * (white text on a light background when tapping the Location field).
 *
 * These tests run WITHOUT calendar permissions, the same as [MainActivityTest],
 * so they can share the same CI invocation.
 */
@RunWith(AndroidJUnit4::class)
class DarkModeTest {

    @get:Rule
    val composeTestRule = createEmptyComposeRule()

    private lateinit var uiModeManager: UiModeManager

    @Before
    fun enableDarkMode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        uiModeManager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
    }

    @After
    fun restoreMode() {
        uiModeManager.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
    }

    /** Wait until a node with [text] is fully rendered and displayed. */
    private fun waitUntilDisplayed(text: String, timeoutMs: Long = 10_000) {
        composeTestRule.waitUntil(timeoutMs) {
            try {
                composeTestRule.onNodeWithText(text).assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }
    }

    @Test
    fun settingsScreen_darkMode_displaysTopBar() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntilDisplayed("ClassicAssistant")
        }
    }

    @Test
    fun settingsScreen_darkMode_showsPermissionRequest() {
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntilDisplayed("Calendar permission is required")
            composeTestRule.onNodeWithText("Grant Permission").assertIsDisplayed()
        }
    }

    @Test
    fun sharePanel_darkMode_isShown() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, " ")
        ActivityScenario.launch<ShareActivity>(intent).use { waitUntilDisplayed("Nothing to add") }
    }

    @Test
    fun darkMode_isActive() {
        // Sanity check: verify the app is actually rendering in dark mode.
        // We must read the configuration from a launched Activity because
        // setApplicationNightMode() only affects the app's local config,
        // not the system-level uiMode returned by the instrumentation context.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val nightMode = activity.resources.configuration.uiMode and
                        Configuration.UI_MODE_NIGHT_MASK
                assertTrue(
                    "Expected device to be in night mode",
                    nightMode == Configuration.UI_MODE_NIGHT_YES
                )
            }
        }
    }
}
