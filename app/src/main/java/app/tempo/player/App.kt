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
    fun clearCache() {
        val images = imageLoader
        images.memoryCache?.clear()
        val disk = images.diskCache
        disk?.clear()      // through the cache itself, so its index stays in step with its files
        repo.forgetGuide()
        for (dir in cacheFolders()) {
            dir.listFiles()?.forEach { if (it != disk?.directory?.toFile()) it.deleteRecursively() }
        }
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

val Context.repo: Repo get() = (applicationContext as App).repo
val Context.updater: Updater get() = (applicationContext as App).updater
