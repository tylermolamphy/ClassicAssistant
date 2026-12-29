package net.molamphy.tyler.classicassistant

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.molamphy.tyler.classicassistant.assist.ShareActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests that run WITHOUT calendar permissions.
 * Must be run in a separate instrumentation invocation from [DefaultCalendarTest]
 * because revoking dangerous permissions on API 31+ kills the app process.
 * The CI workflow runs this class first, before any permissions are granted.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityTest {

    @get:Rule
    val composeTestRule = createEmptyComposeRule()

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
    fun settingsScreen_displaysTopBar() {
        // Launch without a share intent — lands on settings screen
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntilDisplayed("ClassicAssistant")
        }
    }

    @Test
    fun settingsScreen_showsPermissionRequest() {
        // Permission isn't granted in test, so the request UI should show
        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntilDisplayed("Calendar permission is required")
            composeTestRule.onNodeWithText("Grant Permission").assertIsDisplayed()
        }
    }

    @Test
    fun sharingBlankText_addsNothing() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, " ")
        ActivityScenario.launch<ShareActivity>(intent).use { waitUntilDisplayed("Nothing to add") }
    }
}
