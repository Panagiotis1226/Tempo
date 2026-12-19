package app.tempo.player

import android.app.Application
import android.content.Context
import app.tempo.player.data.Repo
import app.tempo.player.data.Updater
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.imageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class App : Application(), ImageLoaderFactory {

    /** One HTTP client for API calls: shared connection pool, long read timeout for big lists. */
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val repo: Repo by lazy { Repo(this, http) }

    val updater: Updater by lazy { Updater(this, http) }

    private fun cacheFolders() = listOfNotNull(cacheDir, externalCacheDir)

    /** Bytes held only to make things quicker: channel logos, posters and downloaded update files. */
    fun cacheSize(): Long = cacheFolders().sumOf { dir -> dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() } }

    /**
     * Throws away everything [cacheSize] counts, and the guide entries held in memory. Lists,
     * favourites, resume positions and settings live elsewhere and are not touched.
     */
    fun clearCache() = clearCache(automatic = false)

    /**
     * @param automatic done by the app itself rather than asked for: pictures already on screen
     * and the guide in memory are left alone, and so is an update that was downloaded within the
     * last day and may be waiting to be installed.
     */
    private fun clearCache(automatic: Boolean) {
        val images = imageLoader
        if (!automatic) images.memoryCache?.clear()
        val disk = images.diskCache
        disk?.clear()      // through the cache itself, so its index stays in step with its files
        if (!automatic) repo.forgetGuide()
        val recent = System.currentTimeMillis() - DAY_MS
        for (dir in cacheFolders()) {
            dir.listFiles()?.forEach {
                if (it == disk?.directory?.toFile()) return@forEach
                val freshUpdate = automatic && it.name == "updates" && it.listFiles()?.any { f -> f.lastModified() > recent } == true
                if (!freshUpdate) it.deleteRecursively()
            }
        }
        repo.cacheClearedAt = System.currentTimeMillis()
    }

    /**
     * Clears the cache when the user's own rules say it is time: it was last cleared longer ago
     * than the chosen number of days, or it has grown past the chosen size.
     * @return true when it was cleared
     */
    fun tidyCache(now: Long = System.currentTimeMillis()): Boolean {
        val days = repo.cacheClearDays
        val limit = repo.cacheLimitMb
        if (days <= 0 && limit <= 0) return false
        // Nothing has been cleared yet: the days are counted from now, not from the dawn of time,
        // so the first look after installing or updating does not empty the cache at once.
        if (repo.cacheClearedAt == 0L) repo.cacheClearedAt = now
        val due = days > 0 && now - repo.cacheClearedAt >= days * DAY_MS
        if (!due && !(limit > 0 && cacheSize() > limit * 1_000_000L)) return false
        clearCache(automatic = true)
        return true
    }

    @Volatile private var tidyLookedAt = 0L

    /** [tidyCache] off the main thread, at most once every few minutes however often it is asked for. */
    fun tidyCacheInBackground() {
        if (repo.cacheClearDays <= 0 && repo.cacheLimitMb <= 0) return
        val now = System.currentTimeMillis()
        if (now - tidyLookedAt < 5 * 60_000) return
        tidyLookedAt = now
        Thread({ runCatching { tidyCache() } }, "cache-tidy").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    override fun newImageLoader(): ImageLoader {
        val dispatcher = Dispatcher().apply { maxRequestsPerHost = 8 }
        val client = http.newBuilder()
            .dispatcher(dispatcher)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            .allowRgb565(true)              // half the memory per logo, no visible difference on TV
            .crossfade(false)
            .respectCacheHeaders(false)     // panels send no-cache on logos; cache them anyway
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() }
            .diskCache {
                DiskCache.Builder().directory(cacheDir.resolve("images")).maxSizeBytes(150L * 1024 * 1024).build()
            }
            .build()
    }
}

private const val DAY_MS = 24 * 60 * 60 * 1000L

val Context.repo: Repo get() = (applicationContext as App).repo
val Context.updater: Updater get() = (applicationContext as App).updater
