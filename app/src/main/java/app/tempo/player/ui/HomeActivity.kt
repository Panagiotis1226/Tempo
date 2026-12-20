package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextClock
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Account
import app.tempo.player.data.Item
import app.tempo.player.App
import app.tempo.player.data.Kind
import app.tempo.player.data.LastEpisode
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.SyncState
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo
import app.tempo.player.updater
import coil.dispose
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class HomeActivity : ComponentActivity() {
    /**
     * A channel watched lately, a movie that was started, or a series with the episode it was
     * left on. [percent] is how far through the movie or that episode is.
     */
    private class Recent(val item: Item, val percent: Int?, val last: LastEpisode? = null)

    private var resuming = false     // a series is being looked up to carry on with

    private lateinit var status: TextView
    private val recents = ArrayList<Recent>()
    private val recentAdapter = RecentAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = repo.account
        if (account == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_home)
        status = findViewById(R.id.status)

        val expiry = if (account.expDate > 0) {
            "expires " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(account.expDate * 1000))
        } else "no expiry"
        findViewById<TextView>(R.id.account).text = "${account.username}  ·  $expiry"
        findViewById<TextView>(R.id.userName).text = account.username
        val pattern = if (repo.time24) "HH:mm" else "h:mm a"
        findViewById<TextClock>(R.id.clock).apply { format12Hour = pattern; format24Hour = pattern }

        tile(R.id.live) { browse(Kind.LIVE) }
        tile(R.id.movies) { browse(Kind.MOVIE) }
        tile(R.id.series) { browse(Kind.SERIES) }
        tile(R.id.catchup) { browse(Kind.LIVE, BrowseActivity.CATCHUP) }
        findViewById<View>(R.id.search).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.multi).setOnClickListener { startActivity(Intent(this, MultiActivity::class.java)) }
        findViewById<View>(R.id.users).setOnClickListener { showUsers() }
        findViewById<View>(R.id.settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.exit).setOnClickListener { Exit.now(this) }
        findViewById<View>(R.id.live).requestFocus()

        findViewById<HorizontalGridView>(R.id.recent).apply {
            setNumRows(1)
            itemAnimator = null
            adapter = recentAdapter
        }

        lifecycleScope.launch {
            // Runs again every time the screen comes back, so what was just watched shows up.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.sync.combine(repo.version) { s, _ -> s }.collect { render(it) }
            }
        }
        // A list that was never fetched is always fetched; otherwise only when it is old and the user allows it.
        val stale = repo.staleKinds().filter { repo.autoRefresh || repo.lastSync(it) == 0L }
        if (stale.isNotEmpty()) repo.startSync(stale)
        if (updater.shouldAutoCheck()) checkForUpdates(manual = false)
        (application as App).tidyCacheInBackground()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) Exit.closed()
    }

    private var backDown = false

    /** BACK on the first screen asks before closing the app, rather than leaving it running out of sight. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) backDown = true
            else if (event.action == KeyEvent.ACTION_UP && backDown && !event.isCanceled) {
                backDown = false
                askToExit()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun askToExit() {
        panel(
            "Exit Tempo Player?",
            listOf(Option("Exit", R.drawable.ic_power) { Exit.now(this) }, Option("Stay") { }),
            "Exit closes the app completely. Nothing keeps running, and no stream stays open on your account.",
        )
    }

    /** The search button on a remote or keyboard opens search from here too. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            startActivity(Intent(this, SearchActivity::class.java))
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun tile(id: Int, open: () -> Unit) {
        findViewById<View>(id).apply {
            setOnClickListener { open() }
            liftOnFocus(1.04f)
        }
    }

    private fun browse(kind: Int, open: Int = -1) {
        startActivity(Intent(this, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, kind).putExtra(BrowseActivity.OPEN, open))
    }

    private suspend fun render(state: SyncState) {
        val hide = repo.hideLocked
        class Loaded(val counts: IntArray, val recent: List<Recent>)
        val l = withContext(Dispatchers.IO) {
            val db = repo.db
            Loaded(
                intArrayOf(db.count(Kind.LIVE, hide), db.count(Kind.MOVIE, hide), db.count(Kind.SERIES, hide), db.archiveCount(hide)),
                // Movies part-way through, then series an episode was last played from, then channels.
                db.inProgress(6, hide).map { Recent(it.first, it.second) } +
                    db.items(Kind.SERIES, null, false, null, 6, 0, recentOnly = true, hideLocked = hide).map { series ->
                        val last = db.lastEpisode(series.id)
                        val seen = last?.takeIf { !it.done }?.let { db.progress("e${it.episode}") }
                        Recent(series, seen?.let { (pos, dur) -> if (dur > 0) (pos * 100 / dur).toInt().coerceIn(1, 99) else null }, last)
                    } +
                    db.items(Kind.LIVE, null, false, null, 10, 0, recentOnly = true, hideLocked = hide).map { Recent(it, null) },
            )
        }
        // A list that has never arrived and is on its way says so, rather than "0".
        fun coming(kind: Int) = state is SyncState.Running && repo.lastSync(kind) == 0L
        fun label(n: Int, one: String, many: String, kind: Int) =
            if (n == 0 && coming(kind)) "Loading…" else "%,d ".format(n) + if (n == 1) one else many
        findViewById<TextView>(R.id.liveCount).text = label(l.counts[0], "channel", "channels", Kind.LIVE)
        findViewById<TextView>(R.id.moviesCount).text = label(l.counts[1], "title", "titles", Kind.MOVIE)
        findViewById<TextView>(R.id.seriesCount).text = label(l.counts[2], "show", "shows", Kind.SERIES)
        findViewById<TextView>(R.id.catchupCount).text =
            if (l.counts[3] == 0 && !coming(Kind.LIVE)) "Not offered by this provider" else label(l.counts[3], "channel", "channels", Kind.LIVE)

        recents.clear()
        recents.addAll(l.recent)
        recentAdapter.notifyDataSetChanged()
        findViewById<View>(R.id.recent).visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.recentHint).visibility = if (recents.isEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.recentRemove).visibility = if (recents.isEmpty()) View.GONE else View.VISIBLE

        status.text = when (state) {
            is SyncState.Running -> (if (state.now >= 0) "Updating ${Kind.name(state.now)}… " else "Updating your library… ") +
                "${state.done} of ${state.total} ${if (state.total == 1) "list" else "lists"} done"
            is SyncState.Failed -> "Could not update: ${state.message}"
            SyncState.Idle -> if (repo.lastSync > 0) {
                "Library updated " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(repo.lastSync))
            } else ""
        }
    }

    private fun open(position: Int) {
        val r = recents.getOrNull(position) ?: return
        val account = repo.account ?: return
        if (r.item.kind == Kind.MOVIE) {
            startActivity(Intent(this, MovieActivity::class.java).putExtra(MovieActivity.ID, r.item.id))
            return
        }
        if (r.item.kind == Kind.SERIES) {
            resumeSeries(r)
            return
        }
        val channels = recents.filter { it.item.kind == Kind.LIVE }.map { it.item }
        Playlist.channels(account, repo.liveFormat, channels, channels.indexOf(r.item), getString(R.string.recent), Playlist.RECENT)
        Launch.play(this)
    }

    private fun openSeries(item: Item) {
        startActivity(Intent(this, SeriesActivity::class.java).putExtra(SeriesActivity.ID, item.id))
    }

    /**
     * Carries on with a series where it was left: the episode that was part-way through, or the
     * one after it when that was watched to the end. The episode list has to be asked for first;
     * when that fails, or there is nothing to carry on with, the series screen opens instead.
     */
    private fun resumeSeries(r: Recent) {
        val account = repo.account ?: return
        if (r.last == null) {
            openSeries(r.item); return
        }
        if (resuming) return
        resuming = true
        status.text = "Opening ${r.item.name}…"
        lifecycleScope.launch {
            val detail = withContext(Dispatchers.IO) { runCatching { repo.api.seriesDetail(account, r.item.id) }.getOrNull() }
            resuming = false
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch     // the user has moved on
            render(repo.sync.value)      // puts the status line back
            val episodes = detail?.seasons?.values?.flatten().orEmpty()
            val at = Playlist.resumeIndex(episodes, r.last)
            if (at < 0) {
                openSeries(r.item); return@launch
            }
            Playlist.episodes(account, r.item.id, r.item.name, r.item.icon, episodes, at)
            withContext(Dispatchers.IO) { repo.db.touchRecent(Kind.SERIES, r.item.id) }
            Launch.play(this@HomeActivity)
        }
    }

    /** Hold OK, or press MENU, on something under "Continue watching". */
    private fun recentMenu(position: Int): Boolean {
        val r = recents.getOrNull(position) ?: return false
        val movie = r.item.kind == Kind.MOVIE
        val options = ArrayList<Option>()
        if (r.item.kind == Kind.SERIES && r.last != null) {
            options += Option("Continue watching", R.drawable.ic_play) { resumeSeries(r) }
            options += Option("All episodes", R.drawable.ic_series) { openSeries(r.item) }
        } else options += Option(if (r.item.kind == Kind.LIVE) "Watch" else "Open", R.drawable.ic_play) { open(recents.indexOf(r)) }
        options += Option("Remove from Continue watching", R.drawable.ic_hide) { remove(r) }
        panel(
            r.item.name,
            options,
            if (movie) "Removing it also forgets where you stopped, so the movie starts from the beginning next time." else null,
        )
        return true
    }

    private fun remove(r: Recent) {
        val at = recents.indexOf(r)
        if (at < 0) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // A movie is listed because it has a place to resume from; channels and series because they were watched lately.
                if (r.item.kind == Kind.MOVIE) repo.db.clearProgress("m${r.item.id}") else repo.db.removeRecent(r.item.kind, r.item.id)
            }
            render(repo.sync.value)
            val row = findViewById<HorizontalGridView>(R.id.recent)
            if (recents.isEmpty()) findViewById<View>(R.id.live).requestFocus()
            else {
                row.selectedPosition = at.coerceAtMost(recents.size - 1)
                row.requestFocus()
            }
        }
    }

    private fun showUsers() {
        val current = repo.account?.id
        val options = repo.accounts.map { a ->
            Option(a.label, R.drawable.ic_person, checked = a.id == current, remove = { confirmRemoveUser(a) }) {
                if (a.id != current) {
                    repo.switchTo(a.id)
                    startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    finish()
                }
            }
        } + Option("Add a user", R.drawable.ic_add) {
            startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.ADD, true))
        } + Option("Edit this user", R.drawable.ic_edit) {
            startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EDIT, true))
        }
        panel(getString(R.string.users), options, "Each user keeps their own favourites, resume positions and locks. To remove one, press RIGHT on it and choose ✕.")
    }

    /** The ✕ beside a user in the list. Asks first: what is stored for that user goes with it. */
    private fun confirmRemoveUser(a: Account) {
        panel("Remove ${a.username}?", listOf(
            Option("Cancel") { showUsers() },
            Option("Remove") {
                val wasCurrent = a.id == repo.account?.id
                repo.remove(a.id)
                toast("Removed ${a.username}")
                if (wasCurrent) {
                    // Another user takes over, or the sign-in screen when none is left.
                    startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    finish()
                } else showUsers()
            },
        ), "${a.label}\n\nIts favourites, resume positions and locks are deleted from this device. Your provider account itself is not affected.")
    }

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val tag: TextView = v.findViewById(R.id.tag)
        val name: TextView = v.findViewById(R.id.name)
        val icon: ImageView = v.findViewById(R.id.icon)
        val initials: TextView = v.findViewById(R.id.initials)
        val progress: ProgressBar = v.findViewById(R.id.progress)
    }

    private inner class RecentAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = recents.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val h = Holder(LayoutInflater.from(parent.context).inflate(R.layout.cell_recent, parent, false))
            h.itemView.setOnClickListener { open(h.bindingAdapterPosition) }
            h.itemView.setOnLongClickListener { recentMenu(h.bindingAdapterPosition) }
            h.itemView.setOnKeyListener { _, code, ev ->
                code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_UP && recentMenu(h.bindingAdapterPosition)
            }
            h.itemView.liftOnFocus(1.04f)
            return h
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val r = recents[position]
            val live = r.item.kind == Kind.LIVE
            h.name.text = r.item.name
            h.tag.text = when (r.item.kind) {
                Kind.MOVIE -> "Resume movie"
                Kind.SERIES -> r.last?.let {
                    when {
                        !it.done -> "Continue  ·  ${it.short}"
                        it.wasLast -> "Watched to ${it.short}"
                        else -> "Next after ${it.short}"
                    }
                } ?: "Continue series"
                else -> "Live TV"
            }
            h.tag.setTextColor(getColor(if (live) R.color.live else R.color.text_faint))
            h.progress.visibility = if (r.percent != null) View.VISIBLE else View.GONE
            h.progress.progress = r.percent ?: 0
            h.initials.text = if (live) initials(r.item.name) else ""
            h.icon.scaleType = if (live) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            if (r.item.icon.isEmpty()) {
                h.icon.dispose()
                h.icon.setImageDrawable(null)
            } else {
                h.icon.load(r.item.icon) { listener(onSuccess = { _, _ -> if (h.bindingAdapterPosition == position) h.initials.text = "" }) }
            }
        }
    }
}
