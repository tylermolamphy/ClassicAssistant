package net.molamphy.tyler.classicassistant.assist

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle

/**
 * Shows nothing itself, but opens the TickTick inbox from a notification. A notification can only
 * open one thing, while this can try the next if the TickTick app isn't installed.
 */
class OpenInboxActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Tapping a notification's button doesn't remove it
        InboxReminderWorker.cancelNotification(this)
        val inbox = Intent(Intent.ACTION_VIEW, Uri.parse(INBOX))
        val intents = listOf(
            Intent(inbox).setPackage(TICKTICK),
            // In case the app stops accepting links to the inbox
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(TICKTICK),
            inbox
        )
        for (intent in intents) {
            try {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                break
            } catch (_: ActivityNotFoundException) {
                // Try the next one
            }
        }
        finish()
    }

    private companion object {
        const val TICKTICK = "com.ticktick.task"
        const val INBOX = "https://ticktick.com/webapp/#p/inbox/tasks"
    }
}
