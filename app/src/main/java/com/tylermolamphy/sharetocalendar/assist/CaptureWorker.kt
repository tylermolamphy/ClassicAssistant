package com.tylermolamphy.sharetocalendar.assist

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
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tylermolamphy.sharetocalendar.MainActivity
import com.tylermolamphy.sharetocalendar.R
import java.time.Duration

/** Adds recordings that couldn't be added while the assistant screen was open. */
class CaptureWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        val processor = AssistGraph.processor(applicationContext)
        var retry = false
        AssistGraph.captureStore(applicationContext).list()
            .filter { it.blockedReason == null }
            .forEach { capture ->
                when (val outcome = processor.process(capture.id)) {
                    is Outcome.Saved -> {
                        val time = outcome.item.describeWhen(DateFormat.is24HourFormat(applicationContext))
                        notify(
                            capture.id,
                            "Added: ${outcome.item.title}",
                            listOfNotNull(time, outcome.destination).joinToString(" · ")
                        )
                    }
                    is Outcome.NotUnderstood ->
                        notify(capture.id, "Nothing was added", "Heard: “${outcome.transcript}”")
                    is Outcome.Blocked ->
                        notify(capture.id, "A recording needs your attention", outcome.reason)
                    Outcome.Later -> retry = true
                    Outcome.Nothing -> Unit
                }
            }
        return if (retry) Result.retry() else Result.success()
    }

    @SuppressLint("MissingPermission") // Checked below
    private fun notify(tag: String, title: String, text: String) {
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
                .build()
        )
    }

    companion object {
        const val WORK_NAME = "captures"
        private const val CHANNEL = "voice_assistant"

        /** Processes everything pending once online, after [delay]. Restarts any earlier backoff. */
        fun enqueue(context: Context, delay: Duration = Duration.ZERO) {
            val request = OneTimeWorkRequestBuilder<CaptureWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(delay)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(30))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
