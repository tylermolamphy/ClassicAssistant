package net.molamphy.tyler.classicassistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.CaptureWorker
import net.molamphy.tyler.classicassistant.assist.InboxReminderReceiver
import net.molamphy.tyler.classicassistant.assist.InboxReminderScheduler
import net.molamphy.tyler.classicassistant.assist.InboxReminderWorker
import net.molamphy.tyler.classicassistant.assist.InboxReminders
import net.molamphy.tyler.classicassistant.assist.LogCleaner
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.defaultHttpClient
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Inbox reminders with a fake TickTick, but the device's real alarms and notifications. */
@RunWith(AndroidJUnit4::class)
class InboxReminderTest {

    @get:Rule(order = 0)
    val permissions: GrantPermissionRule = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        GrantPermissionRule.grant()
    }

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val preferences = PreferencesRepository(context)
    private val notifications = context.getSystemService(NotificationManager::class.java)

    @Volatile private var code = 200
    @Volatile private var tasks = ""
    @Volatile private var requested = 0

    private val fakeTickTick = Interceptor { chain ->
        val path = chain.request().url.encodedPath
        if (path == "/open/v1/project/inbox/data") requested++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body("""{"tasks":[$tasks]}""".toResponseBody("application/json".toMediaType())).build()
    }

    @Before
    fun setUp() {
        AssistGraph.httpClient = OkHttpClient.Builder().addInterceptor(fakeTickTick).build()
        reset(token = "test-token")
    }

    @After
    fun tearDown() {
        reset(token = null)
        AssistGraph.httpClient = defaultHttpClient()
    }

    private fun reset(token: String?) = runBlocking {
        WorkManager.getInstance(context).cancelUniqueWork(InboxReminderWorker.WORK_NAME).result.get()
        notifications.cancelAll()
        preferences.setTickTickToken(token)
        preferences.updateInboxReminders { InboxReminders() }
        InboxReminderScheduler.sync(context)
    }

    private fun enable(vararg times: LocalTime) = runBlocking {
        preferences.updateInboxReminders { InboxReminders(enabled = true, times = times.toList()) }
        InboxReminderScheduler.sync(context)
    }

    private fun shown(): StatusBarNotification? =
        notifications.activeNotifications.find { it.tag == InboxReminderWorker.TAG }

    private fun StatusBarNotification.text(key: String) = notification.extras.getCharSequence(key).toString()

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (!condition()) {
            assertTrue("Timed out waiting: $what", System.nanoTime() < end)
            Thread.sleep(50)
        }
    }

    /** Does what the alarm does, and waits until the inbox was checked. */
    private fun remind(due: Instant = Instant.now()) {
        val before = workIds()
        context.sendBroadcast(
            Intent(context, InboxReminderReceiver::class.java)
                .setAction(InboxReminderReceiver.ACTION_DUE)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(InboxReminderReceiver.EXTRA_DUE, due.toEpochMilli())
        )
        waitUntil("inbox check") { work().any { it.id !in before && it.state == WorkInfo.State.SUCCEEDED } }
    }

    private fun work(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(InboxReminderWorker.WORK_NAME).get()

    private fun workIds() = work().map { it.id }

    private fun alarmIsSet(): Boolean = instrumentation.uiAutomation.executeShellCommand("dumpsys alarm").let { output ->
        ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().readText()
            // What comes after this includes alarms from the past
            .substringBefore("Past-due").lineSequence()
            .any { InboxReminderReceiver.ACTION_DUE in it }
    }

    @Test
    fun undatedItems_areNotified() {
        enable(LocalTime.NOON)
        tasks = """{"id":"a","title":"Call"},{"id":"b","title":"Read"},{"id":"c","dueDate":"2026-12-24T03:00:00+0000"}"""
        remind()
        waitUntil("notification") { shown() != null }
        val shown = shown()!!
        assertEquals("Inbox items to process!", shown.text(Notification.EXTRA_TITLE))
        assertEquals("2 items have no date", shown.text(Notification.EXTRA_TEXT))
    }

    @Test
    fun action_opensTheInbox_andRemovesTheNotification() {
        enable(LocalTime.NOON)
        tasks = """{"id":"a","title":"Call"}"""
        remind()
        waitUntil("notification") { shown() != null }
        val action = shown()!!.notification.actions.single()
        assertEquals("Open inbox", action.title.toString())

        val web = IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addDataAuthority("ticktick.com", null)
        }
        val opened = Instrumentation.ActivityMonitor(web, Instrumentation.ActivityResult(Activity.RESULT_OK, null), true)
        instrumentation.addMonitor(opened)
        // Android only lets an app that is on screen open another
        ActivityScenario.launch(MainActivity::class.java).use {
            action.actionIntent.send()
            waitUntil("TickTick") { opened.hits > 0 }
            waitUntil("notification to go") { shown() == null }
        }
        instrumentation.removeMonitor(opened)
    }

    @Test
    fun withoutUndatedItems_nothingIsShown_andAnOldNotificationGoes() {
        enable(LocalTime.NOON)
        tasks = """{"id":"a","title":"Call"}"""
        remind()
        waitUntil("notification") { shown() != null }
        tasks = """{"id":"a","title":"Call","startDate":"2026-12-24T03:00:00+0000"}"""
        remind()
        waitUntil("notification to go") { shown() == null }
        assertEquals(2, requested)
    }

    @Test
    fun rejectedToken_isExplained() {
        enable(LocalTime.NOON)
        code = 401
        remind()
        waitUntil("notification") { shown() != null }
        assertEquals("Couldn't check your TickTick inbox", shown()!!.text(Notification.EXTRA_TITLE))
        assertNull(shown()!!.notification.actions)
    }

    @Test
    fun lateOrDisabledReminders_dontCheck() {
        tasks = """{"id":"a","title":"Call"}"""
        remind()
        enable(LocalTime.NOON)
        remind(due = Instant.now().minus(Duration.ofHours(3)))
        assertEquals(0, requested)
        assertNull(shown())
    }

    @Test
    fun alarm_followsTheSettings() {
        assertFalse(alarmIsSet())
        enable(LocalTime.NOON)
        assertTrue(alarmIsSet())
        enable()
        assertFalse(alarmIsSet())
        enable(LocalTime.NOON)
        runBlocking {
            preferences.setTickTickToken(null)
            InboxReminderScheduler.sync(context)
        }
        assertFalse(alarmIsSet())
    }

    /** As after an update in which the workers' classes were renamed. */
    @Test
    @SuppressLint("RestrictedApi")
    fun update_restartsWorkWhoseClassIsGone() {
        val manager = WorkManager.getInstance(context)
        fun info(name: String) = manager.getWorkInfosForUniqueWork(name).get().single()
        val capture = OneTimeWorkRequestBuilder<CaptureWorker>().build()
        capture.workSpec.workerClassName = "com.example.Gone"
        manager.enqueueUniqueWork(CaptureWorker.WORK_NAME, ExistingWorkPolicy.REPLACE, capture).result.get()
        waitUntil("old work to fail") { info(CaptureWorker.WORK_NAME).state == WorkInfo.State.FAILED }
        // Tagged with the class it was made for, which tells it from the new work. Too early to run.
        val cleaner = PeriodicWorkRequestBuilder<InboxReminderWorker>(Duration.ofMinutes(15))
            .setInitialDelay(Duration.ofHours(1)).build()
        manager.enqueueUniquePeriodicWork(
            LogCleaner.WORK_NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, cleaner
        ).result.get()

        InboxReminderReceiver.restartWork(context)
        waitUntil("new work") {
            info(CaptureWorker.WORK_NAME).let { it.id != capture.id && it.state != WorkInfo.State.FAILED } &&
                LogCleaner::class.java.name in info(LogCleaner.WORK_NAME).tags
        }
        manager.cancelUniqueWork(CaptureWorker.WORK_NAME).result.get()
        manager.cancelUniqueWork(LogCleaner.WORK_NAME).result.get()
    }

    private fun saved() = runBlocking { preferences.inboxReminders.first() }

    @Test
    fun settings_defineTheTimes() {
        ActivityScenario.launch<MainActivity>(MainActivity.voiceSettingsIntent(context)).use {
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Inbox Reminders").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Add a time").assertDoesNotExist()
            compose.onNodeWithText("Inbox Reminders").performScrollTo().assertIsOff().performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Add a time").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Inbox Reminders").assertIsOn()

            compose.onNodeWithText("Add a time").performScrollTo().performClick()
            compose.onNodeWithText("Add").performClick()
            compose.waitUntil(10_000) { saved().times == listOf(LocalTime.of(9, 0)) }
            waitUntil("alarm") { alarmIsSet() }

            val label = if (android.text.format.DateFormat.is24HourFormat(context)) "09:00" else "9:00 AM"
            compose.waitUntil(10_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Remove $label").performScrollTo().performClick()
            compose.waitUntil(10_000) { saved().times.isEmpty() }
            waitUntil("no alarm") { !alarmIsSet() }

            compose.onNodeWithText("Inbox Reminders").performScrollTo().performClick()
            compose.waitUntil(10_000) { !saved().enabled }
        }
    }
}
