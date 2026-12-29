package net.molamphy.tyler.classicassistant.assist

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri

/** The buttons of the notification that asks whether to add an event that overlaps with others. */
class AnswerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val (captureId, index, add) = intent.data?.pathSegments?.takeIf { it.size == 3 } ?: return
        CaptureWorker.answer(context, captureId, index.toIntOrNull() ?: return, add.toBoolean())
    }

    companion object {
        fun intent(context: Context, captureId: String, index: Int, add: Boolean): PendingIntent =
            PendingIntent.getBroadcast(
                context, 0,
                // In the address, as intents that only differ in their extras would share one PendingIntent
                Intent(context, AnswerReceiver::class.java).setData(Uri.parse("answer:///$captureId/$index/$add")),
                PendingIntent.FLAG_IMMUTABLE
            )
    }
}
