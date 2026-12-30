package net.molamphy.tyler.classicassistant.pebble

import android.util.Log
import io.rebble.pebblekit2.client.BasePebbleListenerService
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.ReceiveResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.CaptureWorker

/**
 * Receives recordings from the watch app. The Pebble app starts this when the watch app is opened. Confirming a
 * message tells the watch that its contents are safe here, and the last one makes it show a check mark.
 */
class WatchListenerService : BasePebbleListenerService() {
    override val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sender = lazy { DefaultPebbleSender(this) }

    override suspend fun onMessageReceived(
        watchappUUID: UUID,
        data: PebbleDictionary,
        watch: WatchIdentifier
    ): ReceiveResult {
        if (watchappUUID != WatchApp.ID) return ReceiveResult.Nack
        return try {
            if (receive(data, watch)) ReceiveResult.Ack else ReceiveResult.Nack
        } catch (e: IOException) {
            Log.e("WatchListenerService", "Couldn't store a recording", e)
            ReceiveResult.Nack
        } catch (e: IllegalStateException) {
            Log.e("WatchListenerService", "Couldn't store a recording", e)
            ReceiveResult.Nack
        }
    }

    /** Returns false if the watch has to send it again. */
    private fun receive(data: PebbleDictionary, watch: WatchIdentifier): Boolean {
        val recordings = AssistGraph.watchRecordings(this)
        val session = data.number(SESSION) ?: return false
        val sequence = data.number(SEQUENCE)
        val audio = (data[AUDIO] as? PebbleDictionaryItem.Bytes)?.value
        val total = data.number(TOTAL)
        if (sequence != null && audio != null) {
            when (recordings.add(session, sequence, audio) ?: return false) {
                WatchRecordings.Heard.SPEECH -> Unit
                WatchRecordings.Heard.FINISHED -> finish(session, HEARD, watch)
                WatchRecordings.Heard.NOTHING -> finish(session, SILENCE, watch)
            }
            return true
        }
        if (total != null) {
            val result = recordings.finish(session, total)
            if (result is WatchRecordings.Result.Stored) CaptureWorker.enqueueUrgent(this)
            return result != WatchRecordings.Result.Incomplete
        }
        if (CANCEL in data) recordings.discard(session)
        return true
    }

    /** Tells the watch to stop listening. If that fails, the next chunk makes this try again. */
    private fun finish(session: Long, reason: Int, watch: WatchIdentifier) {
        // The watch only gets it after the answer to its own message
        coroutineScope.launch {
            sender.value.sendDataToPebble(
                WatchApp.ID,
                mapOf(SESSION to PebbleDictionaryItem.UInt32(session.toUInt()), FINISH to PebbleDictionaryItem.Int32(reason)),
                listOf(watch)
            )
        }
    }

    override fun onDestroy() {
        if (sender.isInitialized()) sender.value.close()
        coroutineScope.cancel()
        super.onDestroy()
    }

    /** All numbers arrive with 32 bits, whatever the watch sent. */
    private fun PebbleDictionary.number(key: UInt): Long? = when (val item = this[key]) {
        is PebbleDictionaryItem.UInt32 -> item.value.toLong()
        is PebbleDictionaryItem.Int32 -> item.value.toUInt().toLong()
        else -> null
    }

    private companion object {
        const val SESSION = 0u
        const val SEQUENCE = 1u
        const val AUDIO = 2u
        const val TOTAL = 3u
        const val CANCEL = 4u
        const val FINISH = 5u

        const val HEARD = 1
        const val SILENCE = 2
    }
}
