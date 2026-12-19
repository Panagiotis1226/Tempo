package app.tempo.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.tempo.player.data.Updater
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.MessageDigest

/** A web folder holding an update file and an APK, as the GitHub repository does. */
class FakeUpdates(var manifest: String, val apk: ByteArray = ByteArray(300_000) { (it * 7).toByte() }) : Dispatcher() {
    val server = MockWebServer()
    val paths = ArrayList<String>()
    var truncate = false

    init {
        server.dispatcher = this
        server.start()
    }

    val url: String get() = server.url("/app/update.json").toString()
    val sha256: String get() = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    override fun dispatch(request: RecordedRequest): MockResponse {
        synchronized(paths) { paths.add(request.path ?: "") }
        return when (request.requestUrl!!.encodedPath) {
            "/app/update.json" -> MockResponse().setBody(manifest)
            "/app/Tempo.apk" -> MockResponse().setBody(Buffer().write(if (truncate) apk.copyOf(1000) else apk))
            else -> MockResponse().setResponseCode(404)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UpdaterTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var web: FakeUpdates? = null

    private fun web(manifest: String) = FakeUpdates(manifest).also { web = it }
    private fun updater(w: FakeUpdates, installed: Int = 5) = Updater(context, OkHttpClient(), w.url, installed)

    @After
    fun tearDown() {
        web?.server?.shutdown()
    }

    @Test
    fun newer_version_is_found_and_the_same_or_older_is_not() = runBlocking {
        val w = web("""{"versionCode": 6, "versionName": "1.5", "url": "Tempo.apk", "sha256": " ABC ", "notes": ["Faster", "Fixes"]}""")
        val u = updater(w).check()
        assertNotNull(u)
        assertEquals(6, u!!.versionCode)
        assertEquals("1.5", u.versionName)
        assertEquals(w.server.url("/app/Tempo.apk").toString(), u.url)      // a bare file name sits beside the update file
        assertEquals("ABC", u.sha256)
        assertEquals("•  Faster\n•  Fixes", u.notes)
        assertNull(updater(w, installed = 6).check())
        assertNull(updater(w, installed = 7).check())

        w.manifest = """{"versionCode": 9, "url": "https://example.com/x/Tempo.apk", "notes": "One line", "minSdk": 99}"""
        assertNull("a version this device cannot run is not offered", updater(w).check())
        w.manifest = """{"versionCode": 9, "url": "https://example.com/x/Tempo.apk", "notes": "One line"}"""
        val full = updater(w).check()!!
        assertEquals("https://example.com/x/Tempo.apk", full.url)
        assertEquals("9", full.versionName)
        assertEquals("One line", full.notes)
    }

    @Test
    fun a_broken_update_file_is_an_error_not_an_update() = runBlocking {
        val w = web("<html>Not found</html>")
        for (bad in listOf("<html>Not found</html>", """{"versionName": "2.0"}""", """{"versionCode": 9}""")) {
            w.manifest = bad
            try {
                updater(w).check(); fail("accepted: $bad")
            } catch (e: IOException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
        try {
            Updater(context, OkHttpClient(), w.server.url("/missing.json").toString(), 5).check(); fail()
        } catch (e: IOException) {
            assertEquals("the server answered 404", e.message)
        }
    }

    @Test
    fun automatic_checks_are_spaced_out_and_can_be_turned_off() = runBlocking {
        val w = web("""{"versionCode": 6, "url": "Tempo.apk"}""")
        val up = updater(w)
        assertTrue(up.shouldAutoCheck())
        up.check()
        assertFalse("just checked", up.shouldAutoCheck())
        assertFalse(up.shouldAutoCheck(System.currentTimeMillis() + Updater.INTERVAL_MS - 60_000))
        assertTrue(up.shouldAutoCheck(System.currentTimeMillis() + Updater.INTERVAL_MS + 60_000))
        up.auto = false
        assertFalse(up.shouldAutoCheck(System.currentTimeMillis() + Updater.INTERVAL_MS + 60_000))
        assertFalse(Updater(context, OkHttpClient(), "", 5).enabled)
        assertFalse(Updater(context, OkHttpClient(), "", 5).shouldAutoCheck())
    }

    @Test
    fun download_is_checked_reused_and_cleaned_up() = runBlocking {
        val w = web("")
        w.manifest = """{"versionCode": 6, "url": "Tempo.apk", "sha256": "${w.sha256}"}"""
        val up = updater(w)
        val update = up.check()!!
        var last = 0L to 0L
        val file = up.download(update) { done, total -> last = done to total }
        assertTrue(file.readBytes().contentEquals(w.apk))
        assertEquals(w.apk.size.toLong() to w.apk.size.toLong(), last)
        assertEquals(1, w.paths.count { it == "/app/Tempo.apk" })

        assertEquals(file, up.download(update) { _, _ -> })
        assertEquals("an intact copy is not downloaded again", 1, w.paths.count { it == "/app/Tempo.apk" })

        // Once that version is the installed one, the downloaded copy is thrown away.
        assertNull(updater(w, installed = 6).check())
        assertFalse(file.exists())
    }

    @Test
    fun a_damaged_or_cut_off_download_is_refused() = runBlocking {
        val w = web("")
        w.manifest = """{"versionCode": 6, "url": "Tempo.apk", "sha256": "${"0".repeat(64)}"}"""
        val up = updater(w)
        try {
            up.download(up.check()!!) { _, _ -> }; fail()
        } catch (e: IOException) {
            assertEquals("the file does not match the published one", e.message)
        }
        w.manifest = """{"versionCode": 6, "url": "Tempo.apk", "sha256": "${w.sha256}"}"""
        w.truncate = true
        try {
            up.download(up.check()!!) { _, _ -> }; fail()
        } catch (e: IOException) {
            assertEquals("the file does not match the published one", e.message)
        }
        try {
            up.download(app.tempo.player.data.Update(6, "x", w.server.url("/app/none.apk").toString(), "", "")) { _, _ -> }; fail()
        } catch (e: IOException) {
            assertEquals("the server answered 404", e.message)
        }
        assertEquals("nothing half-finished is left behind", 0, context.cacheDir.resolve("updates").listFiles()!!.size)
    }
}
