package net.molamphy.tyler.classicassistant.assist

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.molamphy.tyler.classicassistant.MainActivity
import net.molamphy.tyler.classicassistant.R
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.ServiceException

/** When to look for tasks without a date in the TickTick inbox. [times] are sorted, without duplicates. */
data class InboxReminders(val enabled: Boolean = false, val times: List<LocalTime> = emptyList()) {

    fun with(time: LocalTime) = copy(times = (times + time).distinct().sorted())

    fun without(time: LocalTime) = copy(times = times - time)

    /** The first of [times] after [now], or null if there are none. */
    fun next(now: ZonedDateTime): ZonedDateTime? = times
        .flatMap { time -> listOf(0L, 1L).map { now.toLocalDate().plusDays(it).atTime(time).atZone(now.zone) } }
        .filter { it.isAfter(now) }
        .minOrNull()
}

/** Keeps an alarm set for the next of the [InboxReminders]. */
object InboxReminderScheduler {
    private val LOCK = Mutex()

    /** Sets or cancels the alarm to match the settings. Call after they, the clock or the app changed. */
    suspend fun sync(context: Context) = LOCK.withLock {
        val app = context.applicationContext
        val preferences = PreferencesRepository(app)
        val reminders = preferences.inboxReminders.first()
        val next = if (reminders.enabled && preferences.hasTickTickToken.first()) reminders.next(ZonedDateTime.now()) else null
        val alarms = app.getSystemService(AlarmManager::class.java)
        val alarm = alarm(app, next?.toInstant() ?: Instant.EPOCH)
        if (next == null) {
            alarms.cancel(alarm)
            return@withLock
        }
        val at = next.toInstant().toEpochMilli()
        // Only Android 12 lets the user take this away. The reminder can be late then.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm)
        }
    }

    private fun alarm(context: Context, due: Instant): PendingIntent = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, InboxReminderReceiver::class.java)
            .setAction(InboxReminderReceiver.ACTION_DUE)
            // Doesn't wait behind other apps' broadcasts, which can take a while on a busy phone
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(InboxReminderReceiver.EXTRA_DUE, due.toEpochMilli()),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

/** Called when a reminder is due, and when Android dropped the alarm or its time may be wrong, such as after a restart. */
class InboxReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DUE) {
            InboxReminderWorker.enqueue(context, Instant.ofEpochMilli(intent.getLongExtra(EXTRA_DUE, 0)))
        }
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) restartWork(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                InboxReminderScheduler.sync(context)
            } catch (e: Exception) {
                Log.e("InboxReminderReceiver", "Couldn't set the next reminder", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_DUE = "net.molamphy.tyler.classicassistant.INBOX_REMINDER_DUE"
        const val EXTRA_DUE = "due"

        /**
         * WorkManager stores the class names of workers, and an update can rename them, as the one after
         * 1.12.0 did. Work from before then fails: for good if it's to run once, or every time if it repeats.
         */
        @VisibleForTesting
        fun restartWork(context: Context) {
            CaptureWorker.enqueue(context)
            LogCleaner.schedule(context)
        }
    }
}

/** Looks in the TickTick inbox, and notifies the user if it has tasks without a date. */
class InboxReminderWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        val due = Instant.ofEpochMilli(inputData.getLong(DUE, 0))
        // Without a connection until now. Better none than one in the middle of the night.
        if (Duration.between(due, Instant.now()) > MAX_DELAY) return Result.success()
        val preferences = PreferencesRepository(applicationContext)
        // Turned off in the meantime
        if (!preferences.inboxReminders.first().enabled) return Result.success()
        val token = preferences.voiceConfig.first().tickTickToken

        try {
            if (token == null) throw ServiceException("Add your TickTick token again in Settings.", retryable = false)
            val undated = AssistGraph.tickTick(token).getOpenTasks(projectId = null).count { it.isUndated }
            if (undated > 0) notifyUndated(undated) else cancelNotification(applicationContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServiceException) {
            if (e.retryable) return Result.retry()
            // Staying silent would look like an empty inbox
            notifyProblem(e.message.orEmpty())
        } catch (e: IllegalArgumentException) {
            // OkHttp rejects header values with characters no real token has
            Log.w("InboxReminderWorker", "Unusable token", e)
            notifyProblem("The TickTick token isn't valid. Check it in Settings.")
        }
        return Result.success()
    }

    private fun notifyUndated(count: Int) {
        val open = activity(Intent(applicationContext, OpenInboxActivity::class.java))
        notify("Inbox items to process!", if (count == 1) "1 item has no date" else "$count items have no date", open) {
            addAction(R.drawable.ic_notification, "Open inbox", open)
        }
    }

    private fun notifyProblem(reason: String) =
        notify("Couldn't check your TickTick inbox", reason, activity(MainActivity.voiceSettingsIntent(applicationContext)))

    private fun activity(intent: Intent): PendingIntent =
        PendingIntent.getActivity(applicationContext, 0, intent, PendingIntent.FLAG_IMMUTABLE)

    @SuppressLint("MissingPermission") // Checked below
    private fun notify(
        title: String,
        text: String,
        open: PendingIntent,
        more: NotificationCompat.Builder.() -> Unit = {}
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !applicationContext.hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) return
        val manager = NotificationManagerCompat.from(applicationContext)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("Inbox reminders")
                .build()
        )
        manager.notify(
            TAG, 0,
            NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(open)
                .setAutoCancel(true)
                .apply(more)
                .build()
        )
    }

    companion object {
        const val WORK_NAME = "inbox"
        const val TAG = "inbox"
        private const val CHANNEL = "inbox_reminders"
        private const val DUE = "due"
        private val MAX_DELAY: Duration = Duration.ofHours(2)

        /** Looks as soon as there's a connection. Replaces an earlier reminder that is still waiting for one. */
        fun enqueue(context: Context, due: Instant) {
            val request = OneTimeWorkRequestBuilder<InboxReminderWorker>()
                .setInputData(workDataOf(DUE to due.toEpochMilli()))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .apply {
                    // Runs even if the phone is dozing. Before Android 12 this would need a foreground service.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancelNotification(context: Context) = NotificationManagerCompat.from(context).cancel(TAG, 0)
    }
}
