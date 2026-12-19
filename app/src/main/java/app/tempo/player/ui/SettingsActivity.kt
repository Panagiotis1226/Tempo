package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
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

/** Every setting on one screen, grouped, with a plain explanation of the highlighted one on the left. */
class SettingsActivity : ComponentActivity() {
    /** A heading when [action] is null, otherwise a setting. */
    private class Row(val title: String, val value: String = "", val help: String = "", val action: (() -> Unit)? = null)

    private var rows: List<Row> = emptyList()
    private val adapter = Adapter()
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
        list = findViewById(R.id.list)
        list.setNumColumns(1)
        list.setColumnWidth(0)
        list.itemAnimator = null
        list.adapter = adapter
        list.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                explain(position)
            }
        })
        build()
        countHidden()
        list.selectedPosition = 1
        list.requestFocus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.sync.combine(repo.version) { s, _ -> s }.collect { build() }   // refresh times change as lists land
            }
        }
    }

    private fun explain(position: Int) {
        val r = rows.getOrNull(position) ?: return
        if (r.action == null) return
        helpTitle.text = r.title
        help.text = r.help
    }

    private fun stamp(kind: Int): String {
        val at = repo.lastSync(kind)
        if (repo.sync.value is SyncState.Running && at == 0L) return "Updating…"
        if (at == 0L) return "Never updated"
        val sameDay = DateFormat.getDateInstance().format(Date(at)) == DateFormat.getDateInstance().format(Date())
        return "Updated " + if (sameDay) repo.clock().format(Date(at)) else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))
    }

    private fun onOff(on: Boolean) = if (on) "On" else "Off"

    private fun refresh(kinds: List<Int>, what: String) {
        repo.startSync(kinds)
        toast("Refreshing $what…")
    }

    private var hiddenTotal = 0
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
        val out = ArrayList<Row>()
        out += Row("Library")
        out += Row("Refresh Live TV", stamp(Kind.LIVE), "Downloads the channel list again. Movies and series are left alone.") { refresh(listOf(Kind.LIVE), "Live TV") }
        out += Row("Refresh Movies", stamp(Kind.MOVIE), "Downloads the movie list again. Live TV and series are left alone.") { refresh(listOf(Kind.MOVIE), "Movies") }
        out += Row("Refresh Series", stamp(Kind.SERIES), "Downloads the series list again. Live TV and movies are left alone.") { refresh(listOf(Kind.SERIES), "Series") }
        out += Row("Refresh everything", "", "Downloads all three lists again.") { refresh(Repo.ALL, "everything") }
        out += Row("Refresh when the app opens", onOff(repo.autoRefresh), "When on, any list older than 12 hours is refreshed in the background as the app starts. When off, lists only change when you refresh them.") {
            repo.autoRefresh = !repo.autoRefresh; build()
        }
        out += Row("Hidden categories", if (hiddenTotal == 0) "None" else hiddenTotal.toString(), "Choose which categories Live TV, Movies and Series show. Hidden ones are left out of the lists, of All and of search. The same choice is behind Edit at the top of each category list.") { chooseHidden() }
        out += Row("Playback")
        out += Row("Live stream format", if (repo.liveFormat == "m3u8") "HLS" else "MPEG-TS", "The format tried first. MPEG-TS changes channel fastest and suits most providers. If a channel will not start in one format the player tries the other by itself, so this only needs changing when most channels are slow to start.") {
            repo.liveFormat = if (repo.liveFormat == "m3u8") "ts" else "m3u8"; build()
        }
        out += Row("Video player", if (repo.externalPlayer) "Another app" else "Built-in", "Choose Another app to send every channel and title to a player you have installed, such as VLC or MX Player.") {
            repo.externalPlayer = !repo.externalPlayer; build()
        }
        out += Row("Play the next episode", onOff(repo.autoNext), "When an episode ends, the next one in the season starts on its own.") {
            repo.autoNext = !repo.autoNext; build()
        }
        out += Row("Guide")
        out += Row("Clock", if (repo.time24) "24-hour" else "12-hour", "How times are shown in the guide and on the channel banner.") {
            repo.time24 = !repo.time24; build()
        }
        out += Row("Guide time shift", (if (shift >= 0) "+" else "") + shift + " h", "If every programme in the guide is early or late by the same number of hours, correct it here.") { chooseShift() }
        out += Row("Parental control")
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
        out += Row("Account")
        val a = repo.account
        if (a != null) {
            val expiry = if (a.expDate > 0) DateFormat.getDateInstance(DateFormat.LONG).format(Date(a.expDate * 1000)) else "Never"
            out += Row("Subscription", a.status, "User: ${a.username}\nServer: ${a.baseUrl.trimEnd('/')}\nExpires: $expiry\n" +
                "Screens at once: ${if (a.maxConnections > 0) a.maxConnections.toString() else "not stated"}") {}
            out += Row("Remove this user", "", "Signs ${a.username} out of this device and deletes its favourites, resume positions and locks here.") { confirmRemove(a.username) }
        }
        val updater = updater
        if (updater.enabled) {
            out += Row("App")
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
        rows = out
        adapter.notifyDataSetChanged()
        explain(list.selectedPosition)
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
        override fun getItemViewType(position: Int) = if (rows[position].action == null) 0 else 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val layout = if (viewType == 0) R.layout.row_setting_header else R.layout.row_setting
            val h = Holder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
            if (viewType == 1) h.itemView.setOnClickListener {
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
}
