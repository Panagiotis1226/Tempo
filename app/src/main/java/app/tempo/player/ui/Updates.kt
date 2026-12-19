package app.tempo.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import app.tempo.player.BuildConfig
import app.tempo.player.R
import app.tempo.player.data.Update
import app.tempo.player.updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Looks for a newer version and offers it.
 * A [manual] check always reports what it found; an automatic one stays silent unless there is
 * a new version the user has not skipped. [onDone] runs when the answer is in, whatever it is.
 */
fun ComponentActivity.checkForUpdates(manual: Boolean, onDone: () -> Unit = {}) {
    val updater = updater
    if (!updater.enabled) {
        if (manual) toast("This build has no update address")
        onDone()
        return
    }
    lifecycleScope.launch {
        val update = try {
            updater.check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onDone()
            if (manual) toast("Could not check for updates: ${e.message ?: "no connection"}")
            return@launch
        }
        onDone()
        when {
            update == null -> if (manual) toast("You have the latest version (${BuildConfig.VERSION_NAME})")
            !manual && update.versionCode <= updater.skipped -> Unit
            // The answer can arrive after the user has moved on; the question waits until this screen is back.
            else -> lifecycle.withResumed { offerUpdate(update, manual) }
        }
    }
}

private fun ComponentActivity.offerUpdate(update: Update, manual: Boolean) {
    val options = arrayListOf(
        Option("Update now", R.drawable.ic_download) { downloadUpdate(update) },
        Option("Later") {},
    )
    if (!manual) options += Option("Skip this version") { updater.skipped = update.versionCode }
    val message = "Version ${update.versionName} is ready. You have ${BuildConfig.VERSION_NAME}." +
        (if (update.notes.isEmpty()) "" else "\n\n" + update.notes)
    panel("Update available", options, message).findViewById<TextView>(R.id.message).apply {
        maxLines = 12                       // long notes must not push the buttons off the screen
        ellipsize = TextUtils.TruncateAt.END
    }
}

private fun ComponentActivity.downloadUpdate(update: Update) {
    var job: Job? = null
    val dialog = panel("Downloading version ${update.versionName}", listOf(Option("Cancel") { job?.cancel() }), "Starting…")
    val text = dialog.findViewById<TextView>(R.id.message)
    val bar = dialog.findViewById<ProgressBar>(R.id.progress).apply {
        isIndeterminate = true
        visibility = View.VISIBLE
    }
    dialog.setOnDismissListener { job?.cancel() }       // BACK stops the download as well
    fun close() {
        dialog.setOnDismissListener(null)
        dialog.dismiss()
    }
    job = lifecycleScope.launch {
        try {
            val file = updater.download(update) { done, total ->
                runOnUiThread {
                    if (total > 0) {
                        bar.isIndeterminate = false
                        bar.progress = (done * 100 / total).toInt()
                        text.text = "%d%%  ·  %.1f of %.1f MB".format(done * 100 / total, done / 1048576.0, total / 1048576.0)
                    } else text.text = "%.1f MB".format(done / 1048576.0)
                }
            }
            close()
            installUpdate(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close()
            toast("The update could not be downloaded: ${e.message ?: "no connection"}")
        }
    }
}

private fun ComponentActivity.installUpdate(file: File) {
    val problem = updater.problem(file)
    if (problem != null) {
        file.delete()
        toast(problem)
        return
    }
    if (updater.mayInstall()) {
        openInstaller(file)
        return
    }
    // First update on this device: it has not yet been told that this app may install apps.
    panel("Allow updates", listOf(
        Option("Continue", R.drawable.ic_download) { openInstaller(file) },
        Option("Open settings", R.drawable.ic_settings) { openInstallSettings() },
        Option("Cancel") {},
    ), "Your device has to allow Tempo Player to install apps before it can update itself. Choose Continue and it should ask you.\n\n" +
        "If it does not, turn it on yourself and then use Check for updates in Settings:\n\n" +
        "Fire TV:  Settings › My Fire TV › Developer options › Install unknown apps\n\n" +
        "Android TV:  Settings › Apps › Security & restrictions › Unknown sources")
}

private fun ComponentActivity.openInstaller(file: File) {
    try {
        startActivity(updater.installIntent(file))
    } catch (e: Exception) {
        toast("This device has no app installer")
    }
}

private fun ComponentActivity.openInstallSettings() {
    val tries = ArrayList<Intent>()
    if (Build.VERSION.SDK_INT >= 26) tries += Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
    tries += Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    tries += Intent(Settings.ACTION_SETTINGS)
    for (intent in tries) {
        try {
            startActivity(intent)
            return
        } catch (e: Exception) {
            // not every TV has every settings page; try the next one
        }
    }
    toast("Open Settings from the home screen of your device")
}
