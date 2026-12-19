package app.tempo.player.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.tempo.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A version newer than the one installed, as described by the update file. */
class Update(val versionCode: Int, val versionName: String, val url: String, val sha256: String, val notes: String)

/**
 * Finds, downloads and hands over new versions of the app.
 *
 * The app reads one small JSON file ([manifestUrl]) that sits next to the APK:
 *
 *     { "versionCode": 6, "versionName": "1.5", "url": "TempoPlayer-1.5.apk",
 *       "sha256": "…", "notes": "What changed" }
 *
 * `url` may be a full address or a file name beside the JSON file. `sha256` and `notes` are optional.
 * Nothing is installed silently: the download is given to the system installer, which asks the user,
 * and Android itself refuses any file that is not signed with the key this app was signed with.
 */
class Updater(
    private val context: Context,
    private val http: OkHttpClient,
    var manifestUrl: String = BuildConfig.UPDATE_URL,
    private val installed: Int = BuildConfig.VERSION_CODE,
) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    /** False in builds that were given no update address. */
    val enabled: Boolean get() = manifestUrl.isNotEmpty()

    /** Whether the app looks for a new version by itself when it opens. */
    var auto: Boolean
        get() = prefs.getBoolean("auto", true)
        set(value) = prefs.edit().putBoolean("auto", value).apply()

    /** The newest version the user said not to be asked about again. */
    var skipped: Int
        get() = prefs.getInt("skipped", 0)
        set(value) = prefs.edit().putInt("skipped", value).apply()

    /** True when the app should look by itself now: allowed, and not looked at in the last [INTERVAL_MS]. */
    fun shouldAutoCheck(now: Long = System.currentTimeMillis()): Boolean =
        enabled && auto && now - prefs.getLong("checked_at", 0) >= INTERVAL_MS

    private fun request(url: String) = Request.Builder().url(url)
        .header("User-Agent", "TempoPlayer/" + BuildConfig.VERSION_NAME)
        .header("Cache-Control", "no-cache")
        .build()

    /**
     * Reads the update file.
     * @return the newer version, or null when this one is the newest
     * @throws IOException when the file cannot be fetched or makes no sense
     */
    suspend fun check(): Update? = withContext(Dispatchers.IO) {
        val base = manifestUrl.toHttpUrlOrNull() ?: throw IOException("the update address is not valid")
        val text = http.newCall(request(manifestUrl)).execute().use { r ->
            if (!r.isSuccessful) throw IOException("the server answered ${r.code}")
            r.peekBody(256 * 1024).string()
        }
        val update = try {
            val o = JSONObject(text)
            val code = o.getInt("versionCode")
            val link = base.resolve(o.getString("url").trim()) ?: throw IOException("the update file has a bad download address")
            val notes = when (val n = o.opt("notes")) {
                is JSONArray -> (0 until n.length()).joinToString("\n") { "•  " + n.optString(it).trim() }
                is String -> n.trim()
                else -> ""
            }
            if (o.optInt("minSdk", 0) > Build.VERSION.SDK_INT) null
            else Update(code, o.optString("versionName").ifBlank { code.toString() }, link.toString(), o.optString("sha256").trim(), notes)
        } catch (e: org.json.JSONException) {
            throw IOException("the update file could not be read")
        }
        prefs.edit().putLong("checked_at", System.currentTimeMillis()).apply()
        if (update == null || update.versionCode <= installed) {
            folder().listFiles()?.forEach { it.delete() }      // an update that has been installed is not kept
            null
        } else update
    }

    /** Before Android 7 the installer can only read a plain file, which has to be outside the private folder. */
    private fun folder(): File =
        File(if (Build.VERSION.SDK_INT >= 24) context.cacheDir else context.externalCacheDir ?: context.cacheDir, "updates")

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { src ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Downloads [update] and checks it against the fingerprint in the update file.
     * A copy that is already there and intact is used again. [onProgress] is called on a background
     * thread with bytes so far and the total (-1 when the server does not say).
     */
    suspend fun download(update: Update, onProgress: (done: Long, total: Long) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = folder().apply { mkdirs() }
        val target = File(dir, "tempo-${update.versionCode}.apk")
        val part = File(dir, target.name + ".part")
        dir.listFiles()?.forEach { if (it != target) it.delete() }
        if (target.isFile && update.sha256.isNotEmpty() && sha256(target).equals(update.sha256, ignoreCase = true)) return@withContext target
        target.delete()
        try {
            http.newCall(request(update.url)).execute().use { r ->
                if (!r.isSuccessful) throw IOException("the server answered ${r.code}")
                val body = r.body ?: throw IOException("the server sent nothing")
                val total = body.contentLength()
                var done = 0L
                var told = 0L
                onProgress(0, total)
                part.outputStream().use { out ->
                    val src = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - told >= 128 * 1024) {
                            told = done
                            onProgress(done, total)
                        }
                    }
                }
                if (total > 0 && done != total) throw IOException("the download stopped early")
                onProgress(done, done)
            }
            if (update.sha256.isNotEmpty() && !sha256(part).equals(update.sha256, ignoreCase = true)) {
                throw IOException("the file does not match the published one")
            }
            if (!part.renameTo(target)) throw IOException("the file could not be saved")
            target
        } finally {
            part.delete()
        }
    }

    /** @return why [file] cannot be installed over this app, or null when it can */
    @Suppress("DEPRECATION")
    fun problem(file: File): String? {
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0) ?: return "The downloaded file is not an app"
        if (info.packageName != context.packageName) return "The downloaded file is a different app"
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (code <= installed) return "The downloaded file is not newer than this version"
        return null
    }

    /** False when the device has not been told that this app may install apps. Always true before Android 8. */
    fun mayInstall(): Boolean = Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** Opens the system installer on [file]. The user confirms there. */
    fun installIntent(file: File): Intent {
        val uri = if (Build.VERSION.SDK_INT >= 24) {
            FileProvider.getUriForFile(context, context.packageName + ".files", file)
        } else {
            file.setReadable(true, false)
            Uri.fromFile(file)
        }
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    companion object {
        const val INTERVAL_MS = 12 * 60 * 60 * 1000L
        const val APK_TYPE = "application/vnd.android.package-archive"
    }
}
