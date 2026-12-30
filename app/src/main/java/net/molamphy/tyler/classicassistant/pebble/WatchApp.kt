package net.molamphy.tyler.classicassistant.pebble

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import io.rebble.pebblekit2.client.DefaultPebbleAndroidAppPicker
import java.io.File
import java.io.IOException
import java.util.UUID

/** The app for Pebble watches, which is inside this one. Its source is in `watchapp`. */
object WatchApp {
    /** The same as in its `package.json`, as are the keys in [WatchListenerService]. */
    val ID: UUID = UUID.fromString("9b0f6c1e-3d0a-4c39-8a57-5f1d2f7f4c61")
    private const val FILE = "ClassicAssistant.pbw"

    /** Whether there is a Pebble app to install it with, and it was included when this app was built. */
    fun canInstall(context: Context): Boolean =
        pebbleApp(context) != null && context.assets.list("").orEmpty().contains(FILE)

    /** Opens the Pebble app to install it, or returns null if that isn't possible. */
    fun installIntent(context: Context): Intent? {
        val pebbleApp = pebbleApp(context) ?: return null
        val file = File(context.cacheDir, "watchapp/$FILE")
        try {
            file.parentFile?.mkdirs()
            context.assets.open(FILE).use { input -> file.outputStream().use(input::copyTo) }
        } catch (e: IOException) {
            Log.e("WatchApp", "Couldn't unpack the watch app", e)
            return null
        }
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.files", file), "application/octet-stream")
            .setPackage(pebbleApp)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun pebbleApp(context: Context): String? =
        DefaultPebbleAndroidAppPicker.getInstance(context).getAllEligibleApps().firstOrNull()
}
