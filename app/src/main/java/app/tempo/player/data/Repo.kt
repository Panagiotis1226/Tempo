package app.tempo.player.data

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale

sealed class SyncState {
    object Idle : SyncState()
    /** [done] of [total] lists are in; [now] is the list being downloaded and [queued] the ones still to come. */
    data class Running(val done: Int, val total: Int = 3, val now: Int = -1, val queued: List<Int> = emptyList()) : SyncState()
    /** At least one list could not be downloaded; [message] says which and why. Lists that did arrive are in use. */
    data class Failed(val message: String) : SyncState()
}

/**
 * Profiles, settings and the catalogue. Every profile keeps its own catalogue file, so
 * favourites, resume positions and locks stay with the profile they belong to.
 *
 * @param fixedDb used by tests: one database for every profile
 */
class Repo(private val context: Context, val http: OkHttpClient, private val fixedDb: Db? = null) {
    private val prefs = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    val api = XtreamApi(http).also { it.userAgent = userAgent }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncThread = java.util.concurrent.Executors.newSingleThreadExecutor { work ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            work.run()
        }, "library-refresh").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val syncLock = Mutex()
    private val pending = LinkedHashSet<Int>()
    private val databases = HashMap<Int, Db>()

    private val _sync = MutableStateFlow<SyncState>(SyncState.Idle)
    val sync: StateFlow<SyncState> = _sync

    /** Bumped every time a list finishes importing. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    /** Emits the kind whose list was just replaced, so the screen showing it can reload. */
    private val _changed = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val changed: SharedFlow<Int> = _changed

    // ------------------------------------------------------------------ EPG cache (declared early: select() uses it)
    private val epgCache = object : LinkedHashMap<Int, Pair<Long, List<Epg>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Pair<Long, List<Epg>>>?) = size > 300
    }

    // ------------------------------------------------------------------ profiles
    var accounts: List<Account> = loadAccounts()
        private set

    var account: Account? = accounts.firstOrNull { it.id == prefs.getInt("current", 0) } ?: accounts.firstOrNull()
        private set

    var db: Db = dbFor(account?.id ?: 0)
        private set

    private fun dbFor(id: Int): Db = fixedDb ?: synchronized(databases) {
        databases.getOrPut(id) { Db(context, dbName(id)) }
    }

    private fun dbName(id: Int) = if (id == 0) "catalogue.db" else "catalogue_$id.db"

    private fun loadAccounts(): List<Account> {
        val json = prefs.getString("accounts", null)
        if (json != null) {
            return runCatching {
                JsonParser.parseString(json).asJsonArray.map { el ->
                    val o = el.asJsonObject
                    Account(
                        baseUrl = o.get("base").asString, username = o.get("user").asString, password = o.get("pass").asString,
                        origin = o.get("origin").asString, status = o.get("status").asString, expDate = o.get("exp").asLong,
                        maxConnections = o.get("maxcon").asInt, id = o.get("id").asInt,
                    )
                }
            }.getOrDefault(emptyList())
        }
        // Version 1.0 kept a single account in separate keys.
        val base = prefs.getString("base", null) ?: return emptyList()
        val old = Account(
            baseUrl = base,
            username = prefs.getString("user", "") ?: "",
            password = prefs.getString("pass", "") ?: "",
            origin = prefs.getString("origin", "") ?: "",
            status = prefs.getString("status", "") ?: "",
            expDate = prefs.getLong("exp", 0),
            maxConnections = prefs.getInt("maxcon", 0),
            id = 0,
        )
        val at = prefs.getLong("synced_at", 0)
        prefs.edit().apply {
            // Live TV is left out on purpose: the catch-up flags need one fresh download.
            putLong(syncKey(0, Kind.MOVIE), at); putLong(syncKey(0, Kind.SERIES), at)
            for (k in arrayOf("base", "user", "pass", "origin", "status", "exp", "maxcon", "synced_at")) remove(k)
        }.apply()
        return listOf(old).also { saveAccounts(it, 0) }
    }

    private fun saveAccounts(list: List<Account>, current: Int?) {
        val arr = JsonArray()
        for (a in list) {
            arr.add(JsonObject().apply {
                addProperty("id", a.id); addProperty("base", a.baseUrl); addProperty("user", a.username)
                addProperty("pass", a.password); addProperty("origin", a.origin); addProperty("status", a.status)
                addProperty("exp", a.expDate); addProperty("maxcon", a.maxConnections)
            })
        }
        prefs.edit().putString("accounts", arr.toString()).apply {
            if (current != null) putInt("current", current) else remove("current")
        }.apply()
    }

    private fun select(a: Account?) {
        account = a
        db = dbFor(a?.id ?: 0)
        unlocked = false
        forgetFormats()
        synchronized(epgCache) { epgCache.clear() }
        _version.value = _version.value + 1
    }

    /** Signs in and makes that profile the current one. A profile that already exists is updated. */
    suspend fun login(url: String, username: String, password: String): Account = withContext(Dispatchers.IO) {
        val fresh = api.login(url, username, password)
        val existing = accounts.firstOrNull { it.baseUrl == fresh.baseUrl && it.username == fresh.username }
        val a = fresh.copy(id = existing?.id ?: ((accounts.maxOfOrNull { it.id } ?: -1) + 1))
        accounts = accounts.filter { it.id != a.id } + a
        saveAccounts(accounts, a.id)
        select(a)
        a
    }

    /**
     * Changes the sign-in details of the current profile where it stands: a new server address,
     * username or password. The profile keeps its number, and with it its favourites, resume
     * positions, locks and hidden categories. The new details are tried on the provider first, and
     * nothing is changed when they are refused.
     * @return true when the server or the username changed, so the lists have to be fetched again
     */
    suspend fun editAccount(url: String, username: String, password: String): Boolean = withContext(Dispatchers.IO) {
        val current = account ?: throw XtreamException("No user is signed in")
        val fresh = api.login(url, username, password)
        if (accounts.any { it.id != current.id && it.baseUrl == fresh.baseUrl && it.username == fresh.username }) {
            throw XtreamException("That server and username are already saved as another user")
        }
        val a = fresh.copy(id = current.id)
        val moved = a.baseUrl != current.baseUrl || a.username != current.username
        accounts = accounts.map { if (it.id == a.id) a else it }
        saveAccounts(accounts, a.id)
        // Lists from the old address stay on screen until the new ones land, but count as never fetched.
        if (moved) prefs.edit().apply { for (k in ALL) { remove(syncKey(a.id, k)); remove(errorKey(a.id, k)) } }.apply()
        select(a)
        moved
    }

    fun switchTo(id: Int) {
        val a = accounts.firstOrNull { it.id == id } ?: return
        prefs.edit().putInt("current", id).apply()
        select(a)
    }

    /** Removes the current profile and everything stored for it. */
    fun logout() {
        account?.let { remove(it.id) }
    }

    /**
     * Removes one profile, current or not, and everything stored for it. When it was the current
     * one, the first of those left takes over.
     */
    fun remove(id: Int) {
        val a = accounts.firstOrNull { it.id == id } ?: return
        val wasCurrent = account?.id == id
        accounts = accounts.filter { it.id != id }
        val next = if (wasCurrent) accounts.firstOrNull() else account
        saveAccounts(accounts, next?.id)
        prefs.edit().apply {
            for (k in ALL) { remove(syncKey(a.id, k)); remove(errorKey(a.id, k)) }
            remove("multi_channels_${a.id}")
        }.apply()
        if (fixedDb != null) {
            if (wasCurrent) scope.launch { fixedDb.clearAll() }
        } else {
            synchronized(databases) { databases.remove(id) }?.close()
            context.deleteDatabase(dbName(id))
        }
        if (wasCurrent) select(next)
    }

    // ------------------------------------------------------------------ settings
    var liveFormat: String
        get() = prefs.getString("live_format", "ts") ?: "ts"
        set(value) {
            prefs.edit().putString("live_format", value).apply()
            forgetFormats()
        }

    // What the player learned this session about which stream format really plays. Nothing here is
    // saved: the setting above stays the user's choice, and a restart starts from it again.
    private val channelFormat = HashMap<Int, String>()
    private var sessionFormat: String? = null
    private var fallbackStreak = 0

    /** Which of [XtreamApi.catchupWays] last played for this user, so the next recording starts with it. */
    var catchupForm: Int
        get() = prefs.getInt("catchup_form_${account?.id ?: 0}", 0)
        set(v) = prefs.edit().putInt("catchup_form_${account?.id ?: 0}", v).apply()

    /** The format to try first for a channel: what worked for it before, else what has been working, else the setting. */
    @Synchronized
    fun formatFor(streamId: Int): String = channelFormat[streamId] ?: sessionFormat ?: liveFormat

    /**
     * The player reports each channel that starts. After two channels in a row only played in the
     * other format, that format is tried first for the rest of the session, so zapping is not slowed
     * down by a failed attempt on every channel.
     */
    @Synchronized
    fun reportFormat(streamId: Int, format: String, firstChoice: String) {
        if (format != firstChoice) {
            channelFormat[streamId] = format
            if (++fallbackStreak >= 2) sessionFormat = format
        } else if (channelFormat[streamId] == null) {
            fallbackStreak = 0
        }
    }

    @Synchronized
    private fun forgetFormats() {
        channelFormat.clear()
        sessionFormat = null
        fallbackStreak = 0
    }

    var time24: Boolean
        get() = prefs.getBoolean("time24", false)      // 12-hour until the user chooses otherwise
        set(value) = prefs.edit().putBoolean("time24", value).apply()

    /** Hours added to every guide time, for panels whose guide is off by a time zone. */
    var epgShift: Int
        get() = prefs.getInt("epg_shift", 0)
        set(value) {
            prefs.edit().putInt("epg_shift", value).apply()
            synchronized(epgCache) { epgCache.clear() }
        }

    /** Days between automatic clear-outs of the cache; 0 for never. Every three days until the user chooses. */
    var cacheClearDays: Int
        get() = prefs.getInt("cache_clear_days", DEFAULT_CACHE_DAYS)
        set(value) {
            // The count starts when the option is switched on, not from a clear-out long ago.
            prefs.edit().putInt("cache_clear_days", value).putLong("cache_cleared_at", System.currentTimeMillis()).apply()
        }

    /** The cache is cleared when it grows past this many megabytes; 0 for no limit. */
    var cacheLimitMb: Int
        get() = prefs.getInt("cache_limit_mb", 0)
        set(value) = prefs.edit().putInt("cache_limit_mb", value).apply()

    var cacheClearedAt: Long
        get() = prefs.getLong("cache_cleared_at", 0)
        set(value) = prefs.edit().putLong("cache_cleared_at", value).apply()

    var autoRefresh: Boolean
        get() = prefs.getBoolean("auto_refresh", true)
        set(value) = prefs.edit().putBoolean("auto_refresh", value).apply()

    /** How old a list may get before it is fetched again when the app opens. */
    var refreshHours: Int
        get() = prefs.getInt("refresh_hours", DEFAULT_REFRESH_HOURS).coerceAtLeast(1)
        set(value) = prefs.edit().putInt("refresh_hours", value).apply()

    /** The player name sent to the provider. Blank puts the standard one back. */
    var userAgent: String
        get() = prefs.getString("user_agent", null)?.takeIf { it.isNotBlank() } ?: XtreamApi.DEFAULT_USER_AGENT
        set(value) {
            val clean = value.filter { it >= ' ' && it.code < 127 }.trim()      // header values cannot hold line breaks
            if (clean.isEmpty() || clean == XtreamApi.DEFAULT_USER_AGENT) prefs.edit().remove("user_agent").apply()
            else prefs.edit().putString("user_agent", clean).apply()
            api.userAgent = userAgent
        }

    /** [BUFFER_SMALL], [BUFFER_NORMAL] or [BUFFER_LARGE]: how much video is held before it is shown. */
    var buffer: Int
        get() = prefs.getInt("buffer", BUFFER_NORMAL)
        set(value) = prefs.edit().putInt("buffer", value).apply()

    /** True to use Android's own software video decoders ahead of the device's chip. */
    var softwareVideo: Boolean
        get() = prefs.getBoolean("software_video", false)
        set(value) = prefs.edit().putBoolean("software_video", value).apply()

    /** True to play the highlighted channel in a small picture beside the Live TV list. */
    var livePreview: Boolean
        get() = prefs.getBoolean("live_preview", true)
        set(value) = prefs.edit().putBoolean("live_preview", value).apply()

    /** Picture enhancement in the full-screen player, a beta: see Enhance. Off unless chosen. */
    var enhance: Int
        get() = prefs.getInt("enhance", 0).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("enhance", value.coerceIn(0, 2)).apply()

    /** How many screens multi-screen shows: two, three or four. */
    var multiCount: Int
        get() = prefs.getInt("multi_count", 4).coerceIn(2, 4)
        set(value) = prefs.edit().putInt("multi_count", value.coerceIn(2, 4)).apply()

    /** The channel on each screen of multi-screen as this user left it, 0 for a screen with nothing on it. */
    var multiChannels: List<Int>
        get() = (prefs.getString("multi_channels_${account?.id ?: 0}", "") ?: "").split(',').mapNotNull { it.toIntOrNull() }
        set(value) = prefs.edit().putString("multi_channels_${account?.id ?: 0}", value.joinToString(",")).apply()

    /** [PICTURE_FIT], [PICTURE_STRETCH] or [PICTURE_ZOOM]. */
    var picture: Int
        get() = prefs.getInt("picture", PICTURE_FIT)
        set(value) = prefs.edit().putInt("picture", value).apply()

    /** Two-letter language code, or empty to take whichever sound track the stream puts first. */
    var audioLanguage: String
        get() = prefs.getString("audio_lang", "") ?: ""
        set(value) = prefs.edit().putString("audio_lang", value).apply()

    /** Two-letter language code, or empty for no subtitles unless they are picked while watching. */
    var subtitleLanguage: String
        get() = prefs.getString("subtitle_lang", "") ?: ""
        set(value) = prefs.edit().putString("subtitle_lang", value).apply()

    var autoNext: Boolean
        get() = prefs.getBoolean("auto_next", true)
        set(value) = prefs.edit().putBoolean("auto_next", value).apply()

    var externalPlayer: Boolean
        get() = prefs.getBoolean("external_player", false)
        set(value) = prefs.edit().putBoolean("external_player", value).apply()

    fun sort(kind: Int): Int = prefs.getInt("sort_$kind", Db.SORT_DEFAULT)
    fun setSort(kind: Int, sort: Int) = prefs.edit().putInt("sort_$kind", sort).apply()

    fun clock(): SimpleDateFormat = SimpleDateFormat(if (time24) "HH:mm" else "h:mm a", Locale.getDefault())

    // ------------------------------------------------------------------ parental lock
    val hasPin: Boolean get() = prefs.getString("pin", null) != null

    /** True once the PIN was entered; lasts until the app is closed or locked again. */
    var unlocked = false

    /** Locked categories stay out of lists and search until the PIN is entered. */
    val hideLocked: Boolean get() = hasPin && !unlocked

    fun checkPin(pin: String): Boolean = prefs.getString("pin", null) == hash(pin)

    fun setPin(pin: String?) {
        if (pin == null) prefs.edit().remove("pin").apply() else prefs.edit().putString("pin", hash(pin)).apply()
    }

    private fun hash(pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("tempo:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ catalogue refresh
    private fun syncKey(id: Int, kind: Int) = "synced_${id}_$kind"
    private fun errorKey(id: Int, kind: Int) = "sync_error_${id}_$kind"

    /** Why the last attempt at this list failed; null when it worked, or was never made. */
    fun lastSyncError(kind: Int): String? = prefs.getString(errorKey(account?.id ?: 0, kind), null)

    /**
     * Pauses before a list that failed is asked for again. Providers commonly refuse or cut off a
     * big download that follows straight after another one, and answer it a little later.
     */
    var retryPauses = longArrayOf(4_000, 15_000)

    fun lastSync(kind: Int): Long = prefs.getLong(syncKey(account?.id ?: 0, kind), 0)

    /** When the oldest of the three lists was fetched; 0 when one never was. */
    val lastSync: Long get() = ALL.minOf { lastSync(it) }

    fun staleKinds(): List<Int> {
        val now = System.currentTimeMillis()
        val limit = refreshHours * 60 * 60 * 1000L
        return ALL.filter { now - lastSync(it) > limit }
    }

    fun needsSync(): Boolean = staleKinds().isNotEmpty()

    /** Refreshes the given lists in the background. Requests made during a refresh run after it. */
    fun startSync(kinds: List<Int> = ALL) {
        scope.launch { sync(kinds) }
    }

    suspend fun sync(kinds: List<Int> = ALL) {
        synchronized(pending) { pending.addAll(kinds) }
        if (!syncLock.tryLock()) return      // the running refresh picks these up when it is done
        try {
            while (true) {
                val batch = synchronized(pending) { pending.toList().also { pending.clear() } }
                val a = account
                if (batch.isEmpty() || a == null) break
                runBatch(a, dbFor(a.id), batch)
            }
        } finally {
            syncLock.unlock()
        }
        if (synchronized(pending) { pending.isNotEmpty() } && account != null) sync(emptyList())
    }

    private suspend fun runBatch(a: Account, target: Db, kinds: List<Int>) {
        val order = kinds.distinct().sorted()
        val reasons = LinkedHashMap<Int, String>()
        // One list at a time, Live TV first, on a thread that gives way to the screen. Three
        // lists side by side kept a TV stick's processor and storage busy enough that every
        // screen waited on them; in turn, each list is usable as soon as it lands.
        withContext(syncThread) {
            var todo = order
            for (round in 0..retryPauses.size) {
                val failed = ArrayList<Int>()
                for ((i, kind) in todo.withIndex()) {
                    val done = order.size - todo.size + i - failed.size
                    _sync.value = SyncState.Running(done.coerceAtLeast(0), order.size, kind, todo.drop(i + 1))
                    val reason = try {
                        importKind(a, target, kind)
                        null
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        reasonFor(e)
                    }
                    if (reason == null) {
                        reasons.remove(kind)
                        prefs.edit().putLong(syncKey(a.id, kind), System.currentTimeMillis()).remove(errorKey(a.id, kind)).apply()
                    } else {
                        reasons[kind] = reason
                        failed.add(kind)
                        prefs.edit().putString(errorKey(a.id, kind), reason).apply()
                    }
                    _version.value = _version.value + 1
                    _changed.tryEmit(kind)
                }
                // When nothing at all came through, the provider is down or the device is offline:
                // waiting would only delay saying so. When some lists arrived, the rest are worth
                // another go after a pause.
                if (failed.isEmpty() || failed.size == order.size || round == retryPauses.size) break
                _sync.value = SyncState.Running(order.size - failed.size, order.size, -1, failed)
                kotlinx.coroutines.delay(retryPauses[round])
                todo = failed
            }
        }
        _sync.value = when {
            reasons.isEmpty() -> SyncState.Idle
            // Everything failed the same way: the reason alone says it.
            reasons.size == order.size && reasons.values.toSet().size == 1 -> SyncState.Failed(reasons.values.first())
            else -> SyncState.Failed(reasons.entries.joinToString(", ") { "${Kind.name(it.key)} (${it.value})" })
        }
    }

    private fun reasonFor(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "the provider took too long to answer"
        is java.net.UnknownHostException -> "the provider's address could not be found"
        is java.net.ConnectException -> "could not connect to the provider"
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    private fun importKind(a: Account, target: Db, kind: Int) {
        val (catAction, listAction, idField, iconField) = when (kind) {
            Kind.LIVE -> Actions("get_live_categories", "get_live_streams", "stream_id", "stream_icon")
            Kind.MOVIE -> Actions("get_vod_categories", "get_vod_streams", "stream_id", "stream_icon")
            else -> Actions("get_series_categories", "get_series", "series_id", "cover")
        }
        val cats = ArrayList<Pair<String, String>>()
        api.eachRow(a, catAction) { r ->
            val id = r["category_id"]
            if (!id.isNullOrEmpty()) cats.add(id to (r["category_name"] ?: "").trim())
        }
        val imp = target.importer(kind)
        try {
            api.eachRow(a, listAction, STORED) { r ->
                val id = r[idField]?.toIntOrNull() ?: return@eachRow
                val archived = r["tv_archive"]?.toIntOrNull() == 1
                imp.add(
                    id = id,
                    num = r["num"]?.toIntOrNull() ?: 0,
                    name = (r["name"] ?: "").trim(),
                    icon = r[iconField] ?: "",
                    cat = r["category_id"] ?: "",
                    ext = r["container_extension"] ?: "",
                    rating = r["rating"] ?: "",
                    archive = if (archived) (r["tv_archive_duration"]?.toIntOrNull() ?: 1).coerceAtLeast(1) else 0,
                    added = (r["added"] ?: r["last_modified"])?.toLongOrNull() ?: 0L,
                )
            }
        } catch (e: Exception) {
            imp.abort()
            throw e
        }
        // A provider that is overloaded sometimes answers with nothing at all. That is not taken
        // to mean the list is now empty: the one already here is kept and the refresh counts as failed.
        if (imp.size == 0 && target.stored(kind) > 0) {
            imp.abort()
            throw XtreamException("the provider sent an empty list")
        }
        imp.commit(cats)
    }

    /** The fields of a list row that are kept; the parser passes over everything else. */
    private val STORED = setOf(
        "stream_id", "series_id", "num", "name", "stream_icon", "cover", "category_id", "container_extension", "rating",
        "tv_archive", "tv_archive_duration", "added", "last_modified",
    )

    private data class Actions(val cats: String, val list: String, val id: String, val icon: String)

    // ------------------------------------------------------------------ EPG (on demand)
    private fun shifted(list: List<Epg>): List<Epg> {
        val by = epgShift * 3600L
        return if (by == 0L) list else list.map { it.copy(start = it.start + by, end = it.end + by) }
    }

    /** Drops the guide entries held in memory, so the next look at a channel asks the provider again. */
    fun forgetGuide() = synchronized(epgCache) { epgCache.clear() }

    /** Now and next for one channel. Cached for a few minutes; never throws. */
    suspend fun epg(streamId: Int): List<Epg> {
        val a = account ?: return emptyList()
        val now = System.currentTimeMillis()
        synchronized(epgCache) { epgCache[streamId] }?.let { (at, list) ->
            if (now - at < EPG_TTL_MS) return list
        }
        return withContext(Dispatchers.IO) {
            val list = try {
                shifted(api.shortEpg(a, streamId))
            } catch (e: Exception) {
                emptyList()
            }
            synchronized(epgCache) { epgCache[streamId] = now to list }
            list
        }
    }

    /** The whole guide for one channel, past and future. Throws when the panel cannot be reached. */
    suspend fun epgTable(streamId: Int): List<Epg> {
        val a = account ?: return emptyList()
        return withContext(Dispatchers.IO) { shifted(api.epgTable(a, streamId)) }
    }

    companion object {
        val ALL = listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES)
        const val DEFAULT_REFRESH_HOURS = 6
        const val DEFAULT_CACHE_DAYS = 3
        const val BUFFER_SMALL = 0
        const val BUFFER_NORMAL = 1
        const val BUFFER_LARGE = 2
        const val PICTURE_FIT = 0
        const val PICTURE_STRETCH = 1
        const val PICTURE_ZOOM = 2
        private const val EPG_TTL_MS = 5 * 60 * 1000L
    }
}
