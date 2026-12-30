package net.molamphy.tyler.classicassistant.assist

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.AlarmClock
import java.time.DayOfWeek
import java.time.LocalTime
import java.util.Calendar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import net.molamphy.tyler.classicassistant.network.ServiceException

/** Both throw [ServiceException] if it can't be done. Label is blank if it wasn't named. */
interface ClockApp {
    suspend fun startTimer(seconds: Int, label: String)

    /** Rings the next time it is [time], or every week on [repeatDays]. */
    suspend fun setAlarm(time: LocalTime, repeatDays: Set<DayOfWeek>, label: String)
}

/**
 * The phone's own Clock app. Android only lets it be asked while this app is on screen, or may display over other
 * apps. Otherwise nothing happens, without an error.
 */
class DeviceClock(context: Context) : ClockApp {
    private val application = context.applicationContext as Application
    private var lastRequest: Request? = null

    override suspend fun startTimer(seconds: Int, label: String) =
        send(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds), label)

    override suspend fun setAlarm(time: LocalTime, repeatDays: Set<DayOfWeek>, label: String) {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, time.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
        if (repeatDays.isNotEmpty()) {
            intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(repeatDays.sorted().map(::calendarDay)))
        }
        send(intent, label)
    }

    private suspend fun send(intent: Intent, label: String) {
        // Android drops a request that arrives while the Clock app is still busy with another
        lastRequest?.awaitHandled()
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        intent.putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val request = Request()
        application.registerActivityLifecycleCallbacks(request)
        try {
            application.startActivity(intent)
            lastRequest = request
        } catch (e: ActivityNotFoundException) {
            application.unregisterActivityLifecycleCallbacks(request)
            throw unsupported(e)
        } catch (e: SecurityException) {
            application.unregisterActivityLifecycleCallbacks(request)
            throw unsupported(e)
        }
    }

    /** The assistant is paused while the Clock app handles a request, and resumed once it's done. */
    private inner class Request : Application.ActivityLifecycleCallbacks {
        private val paused = CompletableDeferred<Unit>()
        private val handled = CompletableDeferred<Unit>()

        /** Gives up waiting after a while, as a Clock app could also stay open. */
        suspend fun awaitHandled() {
            withTimeoutOrNull(PAUSE_TIMEOUT_MS) { paused.await() } ?: return
            withTimeoutOrNull(HANDLED_TIMEOUT_MS) { handled.await() }
        }

        override fun onActivityPaused(activity: Activity) {
            if (activity is AssistActivity) paused.complete(Unit)
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity is AssistActivity && paused.isCompleted) finish()
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (activity is AssistActivity) finish()
        }

        private fun finish() {
            handled.complete(Unit)
            application.unregisterActivityLifecycleCallbacks(this)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    private fun unsupported(cause: Exception) =
        ServiceException("This phone's Clock app doesn't allow it.", retryable = false, cause = cause)

    /** Calendar counts from Sunday = 1, DayOfWeek from Monday = 1. */
    private fun calendarDay(day: DayOfWeek): Int = day.value % 7 + Calendar.SUNDAY

    private companion object {
        const val PAUSE_TIMEOUT_MS = 2_000L
        const val HANDLED_TIMEOUT_MS = 5_000L
    }
}
