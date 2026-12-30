package net.molamphy.tyler.classicassistant.assist

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.text.format.DateFormat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Duration
import net.molamphy.tyler.classicassistant.MainActivity
import net.molamphy.tyler.classicassistant.R
import net.molamphy.tyler.classicassistant.validation.InputValidation

/** Adds recordings and shared text that couldn't be added while the assistant screen was open. */
class CaptureWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {

    private val processor = AssistGraph.processor(applicationContext)
    private val store = AssistGraph.captureStore(applicationContext)

    override suspend fun doWork(): Result {
        val answered = inputData.getString(CAPTURE_ID)
        if (answered != null) {
            processor.answer(answered, inputData.getInt(INDEX, -1), inputData.getBoolean(ADD, false))
            // There may be no connection, which this doesn't wait for
            if (handle(answered)) enqueue(applicationContext, Duration.ofSeconds(10))
            return Result.success()
        }
        var retry = false
        store.list().filterNot { store.isAsking(it.id) }.forEach { capture ->
            if (capture.blockedReason == null) {
                if (handle(capture.id)) retry = true
            } else {
                capture.questions.forEach { ask(capture.id, it) }
            }
        }
        return if (retry) Result.retry() else Result.success()
    }

    /** Shown while working on what [enqueueUrgent] was called for, which only Android 11 and older need. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            NotificationChannelCompat.Builder(WORKING_CHANNEL, NotificationManagerCompat.IMPORTANCE_MIN)
                .setName("Working in the background")
                .build()
        )
        return ForegroundInfo(
            WORKING_ID,
            NotificationCompat.Builder(applicationContext, WORKING_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Adding what you said")
                .build()
        )
    }

    /** Returns whether to try again later. */
    private suspend fun handle(captureId: String): Boolean {
        val capture = store.get(captureId) ?: return false
        val isShared = capture.isShared
        val needsAttention = "${if (isShared) "A shared event" else "A recording"} needs your attention"
        val outcome = processor.process(captureId)
        // Those that still have to be answered are updated below
        val open = (outcome as? Outcome.Saved)?.questions.orEmpty().map { it.index }
        cancelQuestions(applicationContext, captureId, capture.questions.map { it.index } - open.toSet())
        when (outcome) {
            is Outcome.Saved -> {
                if (outcome.items.isNotEmpty()) notifySaved(captureId, outcome.items)
                outcome.rejected.forEachIndexed { index, rejected ->
                    notify("$captureId-rejected$index", rejected.item.notSetTitle(), rejected.reason)
                }
                outcome.unsaved?.reason?.let { notify("$captureId-unsaved", needsAttention, it) }
                if (outcome.questions.isNotEmpty() && !canNotify()) {
                    // There's no way to ask, and it shouldn't get lost
                    outcome.questions.forEach { processor.answer(captureId, it.index, add = true) }
                    return handle(captureId)
                }
                outcome.questions.forEach { ask(captureId, it) }
                return outcome.unsaved != null && outcome.unsaved.reason == null
            }
            is Outcome.NotUnderstood ->
                notify(
                    captureId, "Nothing was added",
                    if (isShared) "No event found in “${InputValidation.truncate(outcome.transcript, 200)}”"
                    else "Heard: “${outcome.transcript}”"
                )
            is Outcome.Blocked ->
                notify(captureId, needsAttention, outcome.reason)
            Outcome.Later -> return true
            Outcome.Declined, Outcome.Nothing -> Unit
        }
        return false
    }

    private fun ask(captureId: String, question: Question) {
        val time = question.item.describeWhen(DateFormat.is24HourFormat(applicationContext))
        notify(
            questionTag(captureId, question.index),
            "Add “${question.item.title}” anyway?",
            listOfNotNull(time, question.describeOverlaps(withTitles = true)).joinToString("\n")
        ) {
            addAction(0, "Yes", AnswerReceiver.intent(applicationContext, captureId, question.index, add = true))
            addAction(0, "No", AnswerReceiver.intent(applicationContext, captureId, question.index, add = false))
            // It has to be answered with the buttons
            setAutoCancel(false)
            setOnlyAlertOnce(true)
        }
    }

    private fun canNotify(): Boolean = NotificationManagerCompat.from(applicationContext).run {
        areNotificationsEnabled() &&
            getNotificationChannelCompat(CHANNEL)?.importance != NotificationManagerCompat.IMPORTANCE_NONE
    }

    private fun notifySaved(captureId: String, items: List<SavedItem>) {
        val is24Hour = DateFormat.is24HourFormat(applicationContext)
        fun details(saved: SavedItem) =
            listOfNotNull(saved.item.describeWhen(is24Hour), saved.item.describeSubtasks(), saved.destination).joinToString(" · ")

        val single = items.singleOrNull()
        // A recording can be finished in several goes, so don't replace the earlier notification
        val tag = "$captureId-${items.first().ref}"
        if (single != null) {
            notify(tag, "Added: ${single.item.title}", details(single))
        } else {
            notify(tag, "Added ${items.size} items", items.joinToString("\n") { "${it.item.title} · ${details(it)}" })
        }
    }

    @SuppressLint("MissingPermission") // Checked below
    private fun notify(tag: String, title: String, text: String, change: NotificationCompat.Builder.() -> Unit = {}) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !applicationContext.hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) return
        val manager = NotificationManagerCompat.from(applicationContext)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("Voice assistant")
                .build()
        )
        val open = PendingIntent.getActivity(
            applicationContext, 0, MainActivity.voiceSettingsIntent(applicationContext),
            PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            tag, 0,
            NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .setAutoCancel(true)
                .apply(change)
                .build()
        )
    }

    companion object {
        const val WORK_NAME = "captures"
        private const val CHANNEL = "voice_assistant"
        private const val WORKING_CHANNEL = "working"
        private const val WORKING_ID = 1
        private const val CAPTURE_ID = "captureId"
        private const val INDEX = "index"
        private const val ADD = "add"

        private fun questionTag(captureId: String, index: Int) = "$captureId-question$index"

        /** Removes the notifications that ask about the entries [indices] of a capture. */
        fun cancelQuestions(context: Context, captureId: String, indices: List<Int>) =
            indices.forEach { NotificationManagerCompat.from(context).cancel(questionTag(captureId, it), 0) }

        /** Adds the event that a notification asked about, or not, and removes the notification. */
        fun answer(context: Context, captureId: String, index: Int, add: Boolean) {
            cancelQuestions(context, captureId, listOf(index))
            // Only the first answer counts
            WorkManager.getInstance(context).enqueueUniqueWork(
                questionTag(captureId, index), ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<CaptureWorker>()
                    .setInputData(workDataOf(CAPTURE_ID to captureId, INDEX to index, ADD to add))
                    .build()
            )
        }

        /** Processes everything pending once online, after [delay]. Restarts any earlier backoff. */
        fun enqueue(context: Context, delay: Duration = Duration.ZERO) =
            enqueue(context) { setInitialDelay(delay) }

        /** Like [enqueue], but doesn't let Android put it off while the phone is asleep in a pocket. */
        fun enqueueUrgent(context: Context) =
            enqueue(context) { setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }

        private fun enqueue(context: Context, change: OneTimeWorkRequest.Builder.() -> Unit) {
            val request = OneTimeWorkRequestBuilder<CaptureWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
                .apply(change)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
