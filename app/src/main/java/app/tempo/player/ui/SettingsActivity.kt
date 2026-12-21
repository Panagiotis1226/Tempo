package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.App
import app.tempo.player.BuildConfig
import app.tempo.player.R
import app.tempo.player.data.Kind
import app.tempo.player.data.Repo
import app.tempo.player.data.SyncState
import app.tempo.player.repo
import app.tempo.player.updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Settings in sections: the sections on the left, the chosen section's few settings in the middle,
 * and a plain explanation of the highlighted setting on the right. Nothing needs scrolling to be found.
 */
class SettingsActivity : ComponentActivity() {
    private class Row(val title: String, val value: String = "", val help: String = "", val action: () -> Unit)
    private class Section(val name: String, val icon: Int, val about: String, val rows: List<Row>)

    private var sections: List<Section> = emptyList()
    private var shown = ""                       // the name of the section whose settings are listed
    private var rows: List<Row> = emptyList()
    private var explained: String? = null        // the setting the right-hand column is about
    private val adapter = Adapter()
    private val sectionAdapter = SectionAdapter()
    private lateinit var sectionList: VerticalGridView
    private lateinit var sectionTitle: TextView
    private lateinit var sectionAbout: TextView
    private lateinit var list: VerticalGridView
    private lateinit var helpTitle: TextView
    private lateinit var help: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (repo.account == null) {
            finish(); return
        }
        setContentView(R.layout.activity_settings)
        helpTitle = findViewById(R.id.helpTitle)
        help = findViewById(R.id.help)
        sectionTitle = findViewById(R.id.sectionTitle)
        sectionAbout = findViewById(R.id.sectionAbout)
        sectionList = findViewById(R.id.sections)
        sectionList.setNumColumns(1)
        sectionList.setColumnWidth(0)
        sectionList.itemAnimator = null
        sectionList.adapter = sectionAdapter
        // As in Live TV, Movies and Series: moving the highlight shows a section, OK or RIGHT goes into it.
        sectionList.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                show(position)
            }
        })
        list = findViewById(R.id.list)
        list.setNumColumns(1)
        list.setColumnWidth(0)
        list.itemAnimator = null
        list.adapter = adapter
        list.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                if (list.hasFocus() || list.isInTouchMode) explain(position)
            }
        })
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            if (now != null) explain(if (list.hasFocus()) list.selectedPosition else -1)
        }
        build()
        countHidden()
        measureCache()
        sectionList.requestFocus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var was = repo.sync.value
                repo.sync.combine(repo.version) { s, _ -> s }.collect { s ->
                    build()      // refresh times change as lists land
                    // A refresh asked for here says how it ended, since a list can fail while the others arrive.
                    if (refreshAsked && was is SyncState.Running && s !is SyncState.Running) {
                        refreshAsked = false
                        toast(if (s is SyncState.Failed) "Could not refresh: ${s.message}" else "Refresh finished")
                    }
                    was = s
                }
            }
        }
    }

    /** Lists the settings of one section. */
    private fun show(index: Int) {
        val s = sections.getOrNull(index) ?: return
        if (s.name != shown) {
            shown = s.name
            rows = s.rows
            adapter.notifyDataSetChanged()
            list.selectedPosition = 0
            explain(-1)
        }
        sectionTitle.text = s.name
        sectionAbout.text = s.about
        for (i in 0 until sectionList.childCount) {
            val child = sectionList.getChildAt(i)
            child.isActivated = sectionList.getChildAdapterPosition(child) == index
        }
    }

    /** Fills the right-hand column for the setting at [position], or with how to get to one. */
    private fun explain(position: Int) {
        val r = rows.getOrNull(position)
        explained = r?.title
        helpTitle.text = r?.title ?: ""
        help.text = r?.help ?: "Press OK or RIGHT to go to these settings. Each one is explained here as you reach it."
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Back from a setting returns to the sections before leaving the screen.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && list.hasFocus()) {
            if (event.action == KeyEvent.ACTION_UP) sectionList.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun stamp(kind: Int): String {
        val at = repo.lastSync(kind)
        val state = repo.sync.value
        if (state is SyncState.Running) {
            if (state.now == kind) return "Downloading…"
            if (kind in state.queued) return "Waiting…"
            if (at == 0L) return "Updating…"
        }
        if (repo.lastSyncError(kind) != null) return "Failed"
        if (at == 0L) return "Never updated"
        val sameDay = DateFormat.getDateInstance().format(Date(at)) == DateFormat.getDateInstance().format(Date())
        return "Updated " + if (sameDay) repo.clock().format(Date(at)) else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))
    }

    private fun onOff(on: Boolean) = if (on) "On" else "Off"

    private var refreshAsked = false

    private fun refresh(kinds: List<Int>, what: String) {
        refreshAsked = true
        repo.startSync(kinds)
        toast("Refreshing $what…")
    }

    /** What a refresh row explains, with the reason the last attempt failed when it did. */
    private fun refreshHelp(kind: Int, text: String): String {
        val reason = repo.lastSyncError(kind) ?: return text
        val at = repo.lastSync(kind)
        val kept = if (at == 0L) "" else " The list from ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))} is still in use."
        return "The last refresh failed: $reason.$kept Press OK to try again.\n\n$text"
    }

    private fun progress(): String {
        val s = repo.sync.value
        return if (s is SyncState.Running) "${s.done} of ${s.total} done" else ""
    }

    private var hiddenTotal = 0
    private var cacheBytes = -1L

    private fun megabytes(bytes: Long) = when {
        bytes < 0 -> ""
        bytes < 100_000 -> "Empty"
        else -> "%.1f MB".format(bytes / 1_000_000.0)
    }

    private fun measureCache() {
        val app = application as App
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { app.cacheSize() }
            if (n != cacheBytes) {
                cacheBytes = n
                build()
            }
        }
    }

    private fun confirmClearCache() {
        val app = application as App
        panel("Clear the cache?", listOf(
            Option("Cancel") {},
            Option("Clear") {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.clearCache() }
                    toast("Cache cleared")
                    measureCache()
                }
            },
        ), "Stored channel logos, posters and downloaded update files are deleted. They are fetched again when needed. Your users, lists, favourites, resume positions and settings are kept.")
    }
    private var checking = false

    /** Hidden-category counts come from the database, so they are fetched off the main thread and the list redrawn. */
    private fun countHidden() {
        lifecycleScope.launch {
            val db = repo.db
            val n = withContext(Dispatchers.IO) { Repo.ALL.sumOf { db.hiddenCount(it) } }
            if (n != hiddenTotal) {
                hiddenTotal = n
                build()
            }
        }
    }

    private fun chooseHidden() {
        lifecycleScope.launch {
            val db = repo.db
            val counts = withContext(Dispatchers.IO) { Repo.ALL.map { db.hiddenCount(it) } }
            fun label(name: String, n: Int) = if (n == 0) name else "$name  ·  $n hidden"
            fun pick(kind: Int, name: String, icon: Int) = Option(label(name, counts[Repo.ALL.indexOf(kind)]), icon) { chooseCategories(kind) { countHidden() } }
            panel("Hidden categories", listOf(
                pick(Kind.LIVE, "Live TV", R.drawable.ic_tv),
                pick(Kind.MOVIE, "Movies", R.drawable.ic_movie),
                pick(Kind.SERIES, "Series", R.drawable.ic_series),
            ))
        }
    }

    private fun build() {
        val shift = repo.epgShift
        val all = ArrayList<Section>()
        var out = ArrayList<Row>()
        fun section(name: String, icon: Int, about: String) {
            out = ArrayList()
            all += Section(name, icon, about, out)
        }
        section("Library", R.drawable.ic_folder, "Refreshing your lists, and which categories are shown")
        out += Row("Refresh Live TV", stamp(Kind.LIVE), refreshHelp(Kind.LIVE, "Downloads the channel list again. Movies and series are left alone.")) { refresh(listOf(Kind.LIVE), "Live TV") }
        out += Row("Refresh Movies", stamp(Kind.MOVIE), refreshHelp(Kind.MOVIE, "Downloads the movie list again. Live TV and series are left alone.")) { refresh(listOf(Kind.MOVIE), "Movies") }
        out += Row("Refresh Series", stamp(Kind.SERIES), refreshHelp(Kind.SERIES, "Downloads the series list again. Live TV and movies are left alone.")) { refresh(listOf(Kind.SERIES), "Series") }
        out += Row("Refresh everything", progress(), "Downloads all three lists again, one after the other: Live TV, then Movies, then Series. Each row above shows when its list arrives. Big movie and series lists can take a few minutes; keep the app open until they are done.") { refresh(Repo.ALL, "everything") }
        out += Row("Refresh when the app opens", onOff(repo.autoRefresh), "When on, any list older than ${Choices.refresh(repo.refreshHours)} is refreshed in the background as the app starts. When off, lists only change when you refresh them.") {
            repo.autoRefresh = !repo.autoRefresh; build()
        }
        if (repo.autoRefresh) out += Row("Refresh lists older than", Choices.refresh(repo.refreshHours), "How old a list may get before it is downloaded again when the app opens. Choose a longer time if your provider's lists rarely change or take long to download.") {
            val now = repo.refreshHours
            panel("Refresh lists older than", Choices.REFRESH_HOURS.map { (h, label) -> Option(label, checked = h == now) { repo.refreshHours = h; build() } })
        }
        out += Row("Hidden categories", if (hiddenTotal == 0) "None" else hiddenTotal.toString(), "Choose which categories Live TV, Movies and Series show. Hidden ones are left out of the lists, of All and of search. The same choice is behind Edit at the top of each category list.") { chooseHidden() }
        section("Playback", R.drawable.ic_play, "How channels and titles are played")
        out += Row("Live stream format", if (repo.liveFormat == "m3u8") "HLS" else "MPEG-TS", "The format tried first. MPEG-TS changes channel fastest and suits most providers. If a channel will not start in one format the player tries the other by itself, so this only needs changing when most channels are slow to start.") {
            repo.liveFormat = if (repo.liveFormat == "m3u8") "ts" else "m3u8"; build()
        }
        out += Row("Channel preview", onOff(repo.livePreview), "When on, staying on a channel in the Live TV list for a second plays it in a small picture beside the list, with sound. OK then opens it full screen. The preview is a stream like any other: it is closed before another is opened, so only one is ever open. Turn it off if your provider objects to channels being opened and closed often, or if the list scrolls less smoothly with it on.") {
            repo.livePreview = !repo.livePreview; build()
        }
        out += Row("Buffer", Choices.buffer(repo.buffer), "How much video is collected before it is shown. Small changes channel fastest. Large waits a few seconds longer and copes better with a connection that stutters. Normal suits most connections.") {
            val now = repo.buffer
            fun pick(value: Int, label: String) = Option(label, checked = value == now) { repo.buffer = value; build() }
            panel("Buffer", listOf(
                pick(Repo.BUFFER_SMALL, "Small  ·  fastest channel change"),
                pick(Repo.BUFFER_NORMAL, "Normal"),
                pick(Repo.BUFFER_LARGE, "Large  ·  steadier on a weak connection"),
            ))
        }
        out += Row("Video player", if (repo.externalPlayer) "Another app" else "Built-in", "Choose Another app to send every channel and title to a player you have installed, such as VLC or MX Player.") {
            repo.externalPlayer = !repo.externalPlayer; build()
        }
        out += Row("Play the next episode", onOff(repo.autoNext), "When an episode ends, the next one in the season starts on its own.") {
            repo.autoNext = !repo.autoNext; build()
        }
        section("Picture and sound", R.drawable.ic_tune, "Decoder, picture size, enhancement and languages")
        out += Row("Video decoder", if (repo.softwareVideo) "Software" else "Hardware", "Hardware uses the device's video chip and is right for almost every device. Choose Software only if the picture is black, green or broken up while the sound is fine: it is slower and may not keep up with HD or 4K. The app switches by itself, for the channel being watched, when the picture freezes twice with the sound still going. It can also be changed while watching: press MENU, then Video decoder.") {
            repo.softwareVideo = !repo.softwareVideo; build()
        }
        out += Row("Picture size", Choices.picture(repo.picture), "How the picture is fitted to the screen. It can also be changed while watching: press MENU, then Picture size.") {
            Choices.choosePicture(this) { build() }
        }
        out += Row("Audio language", Choices.language(repo.audioLanguage, "Provider's choice"), "When a channel or title has sound in several languages, this one is played. Without it, or when it is not offered, the first sound track is used.") {
            chooseLanguage("Audio language", "Provider's choice", repo.audioLanguage) { repo.audioLanguage = it }
        }
        out += Row("Subtitles", Choices.language(repo.subtitleLanguage, "Off"), "Subtitles in this language are shown whenever a channel or title has them. They can still be switched while watching: press MENU, then Subtitles.") {
            chooseLanguage("Subtitles", "Off", repo.subtitleLanguage) { repo.subtitleLanguage = it }
        }
        out += Row("Picture enhancement (beta)", Enhance.name(repo.enhance), "A beta, off unless you turn it on. For streams smaller than full HD, such as 720p channels: the picture is drawn by the graphics chip so that it can be made crisper.\n\nSharpen makes edges crisper. Upscale and sharpen also enlarges the picture to the screen with a finer filter first; it looks best and asks most of the device.\n\nIt cannot add detail the provider did not send. It is used in the full-screen player only, never above full HD, and if the device starts dropping pictures it steps itself down, then off, until the app is restarted or you choose again. It can also be changed while watching: press MENU.") {
            val now = repo.enhance
            panel("Picture enhancement (beta)", listOf(Enhance.OFF, Enhance.SHARPEN, Enhance.UPSCALE).map { mode ->
                Option(Enhance.name(mode), checked = mode == now) { repo.enhance = mode; Enhance.ceiling = Enhance.UPSCALE; build() }
            })
        }
        section("Guide", R.drawable.ic_clock, "How programme times are shown")
        out += Row("Clock", if (repo.time24) "24-hour" else "12-hour", "How times are shown in the guide and on the channel banner.") {
            repo.time24 = !repo.time24; build()
        }
        out += Row("Guide time shift", (if (shift >= 0) "+" else "") + shift + " h", "If every programme in the guide is early or late by the same number of hours, correct it here.") { chooseShift() }
        section("Connection", R.drawable.ic_link, "How the app presents itself to your provider")
        out += Row("User-Agent", Choices.userAgent(repo.userAgent), "The player name this app gives your provider's server, for lists and for streams. Leave it on Standard unless your provider asks for a particular player or refuses to connect.\n\nNow sending: ${repo.userAgent}") { chooseUserAgent() }
        section("Parental control", R.drawable.ic_lock, "A PIN for the categories you lock")
        val lockHelp = "Hold OK or press MENU on a category in Live TV, Movies or Series to lock it. Locked categories stay out of lists and search until the PIN is entered."
        if (!repo.hasPin) {
            out += Row("Set a PIN", "", lockHelp) {
                askPin("Choose a PIN") { pin -> repo.setPin(pin); repo.unlocked = true; toast("PIN saved"); build() }
            }
        } else {
            if (repo.unlocked) out += Row("Lock now", "Unlocked", "Hides the locked categories again straight away.") {
                repo.unlocked = false; toast("Locked categories are hidden again"); build()
            } else out += Row("Unlock", "Locked", "Shows the locked categories until the app is closed. $lockHelp") {
                withPin { build() }
            }
            out += Row("Change the PIN", "", "You will be asked for the current PIN first.") {
                askPin("Current PIN") { old ->
                    if (!repo.checkPin(old)) toast("Wrong PIN") else askPin("New PIN") { pin -> repo.setPin(pin); toast("PIN changed") }
                }
            }
            out += Row("Remove the PIN", "", "Turns parental control off. Everything becomes visible.") {
                askPin("Current PIN") { old ->
                    if (!repo.checkPin(old)) toast("Wrong PIN") else {
                        repo.setPin(null); toast("PIN removed"); build()
                    }
                }
            }
        }
        section("Storage", R.drawable.ic_storage, "Pictures and files the app keeps to save time")
        out += Row("Clear cache", megabytes(cacheBytes), "Deletes the channel logos, posters and update files this app has stored to save time, and forgets the guide it has in memory. Use it when pictures look wrong or the device is short of space. Lists, favourites, resume positions and settings are kept. To download the lists themselves again, use Refresh everything.") { confirmClearCache() }
        out += Row("Clear cache automatically", Choices.cacheDays(repo.cacheClearDays), "Clears the cache by itself this often, when the app is opened. Only stored pictures and old update files go; nothing you would miss.") {
            val now = repo.cacheClearDays
            panel("Clear cache automatically", Choices.CACHE_DAYS.map { (d, label) -> Option(label, checked = d == now) { repo.cacheClearDays = d; build() } })
        }
        out += Row("Clear cache when it passes", Choices.cacheLimit(repo.cacheLimitMb), "Clears the cache by itself as soon as it is larger than this, checked when the app is opened and each time you come back to the Home screen. With no limit, stored pictures still stop at 150 MB and the oldest make way for new ones.") {
            val now = repo.cacheLimitMb
            panel("Clear cache when it passes", Choices.CACHE_MB.map { (mb, label) -> Option(label, checked = mb == now) { repo.cacheLimitMb = mb; build() } })
        }
        section("Account", R.drawable.ic_person, "Your subscription and this user's sign-in details")
        val a = repo.account
        if (a != null) {
            val expiry = if (a.expDate > 0) DateFormat.getDateInstance(DateFormat.LONG).format(Date(a.expDate * 1000)) else "Never"
            out += Row("Subscription", a.status, "User: ${a.username}\nServer: ${a.baseUrl.trimEnd('/')}\nExpires: $expiry\n" +
                "Screens at once: ${if (a.maxConnections > 0) a.maxConnections.toString() else "not stated"}") {}
            out += Row("Edit this user", "", "Change the server address, username or password of ${a.username} without removing it, for when your provider gives you a new link or a new password. Favourites, resume positions, locks and hidden categories are kept. The new details are checked with the provider before they are saved.") {
                startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EDIT, true))
            }
            out += Row("Remove this user", "", "Signs ${a.username} out of this device and deletes its favourites, resume positions and locks here.") { confirmRemove(a.username) }
        }
        val updater = updater
        if (updater.enabled) {
            section("App", R.drawable.ic_info, "Version and updates")
            out += Row("Check for updates", if (checking) "Checking…" else "Version " + BuildConfig.VERSION_NAME,
                "Looks for a newer version of Tempo Player now. If there is one you are asked before anything is downloaded, and your device asks again before it is installed. Your users, favourites and settings are kept.") {
                if (!checking) {
                    checking = true
                    build()
                    checkForUpdates(manual = true) { checking = false; build() }
                }
            }
            out += Row("Look for updates when the app opens", onOff(updater.auto), "When on, the app looks for a newer version about twice a day as it starts, and asks whether you want it. When off, it only looks when you choose Check for updates.") {
                updater.auto = !updater.auto; build()
            }
        }
        val sameSections = all.map { it.name } == sections.map { it.name }
        sections = all
        val at = all.indexOfFirst { it.name == shown }.coerceAtLeast(0)
        shown = all[at].name
        rows = all[at].rows
        if (!sameSections) sectionAdapter.notifyDataSetChanged()
        adapter.notifyDataSetChanged()
        show(at)
        // Keep explaining the same setting: its text may have just changed.
        explain(rows.indexOfFirst { it.title == explained })
    }

    private fun chooseLanguage(title: String, none: String, current: String, save: (String) -> Unit) {
        val options = ArrayList<Option>()
        options += Option(none, checked = current.isEmpty()) { save(""); build() }
        Choices.LANGUAGES.mapTo(options) { (name, code) -> Option(name, checked = code == current) { save(code); build() } }
        panel(title, options)
    }

    private fun chooseUserAgent() {
        val current = repo.userAgent
        val options = ArrayList<Option>()
        Choices.USER_AGENTS.mapTo(options) { (name, value) ->
            Option("$name  ·  $value", checked = value == current) { repo.userAgent = value; build() }
        }
        val custom = Choices.USER_AGENTS.none { it.second == current }
        options += Option(if (custom) "Custom  ·  $current" else "Custom…", checked = custom) {
            askText("User-Agent", "Player name", if (custom) current else "", "Type the name exactly as your provider gave it. Leave it empty to go back to Standard.", allowEmpty = true) {
                repo.userAgent = it; build()
            }
        }
        panel("User-Agent", options)
    }

    private fun chooseShift() {
        val current = repo.epgShift
        panel("Guide time shift", (-12..12).map { h ->
            Option((if (h >= 0) "+" else "") + h + " h", checked = h == current) { repo.epgShift = h; build() }
        })
    }

    private fun confirmRemove(name: String) {
        panel("Remove $name?", listOf(
            Option("Cancel") {},
            Option("Remove") {
                repo.logout()
                startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            },
        ), "Favourites, resume positions and locks for this user are deleted from this device.")
    }

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val value: TextView? = v.findViewById(R.id.value)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val h = Holder(LayoutInflater.from(parent.context).inflate(R.layout.row_setting, parent, false))
            h.itemView.setOnClickListener {
                explain(h.bindingAdapterPosition)
                rows.getOrNull(h.bindingAdapterPosition)?.action?.invoke()
            }
            return h
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.name.text = rows[position].title
            holder.value?.text = rows[position].value
        }
    }

    private class SectionHolder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val icon: ImageView = v.findViewById(R.id.icon)
    }

    private inner class SectionAdapter : RecyclerView.Adapter<SectionHolder>() {
        override fun getItemCount() = sections.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SectionHolder {
            val h = SectionHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_section, parent, false))
            h.itemView.setOnClickListener {
                show(h.bindingAdapterPosition)
                if (!list.isInTouchMode) list.requestFocus()
            }
            return h
        }

        override fun onBindViewHolder(holder: SectionHolder, position: Int) {
            holder.name.text = sections[position].name
            holder.icon.setImageResource(sections[position].icon)
            holder.itemView.isActivated = sections[position].name == shown
        }
    }
}
