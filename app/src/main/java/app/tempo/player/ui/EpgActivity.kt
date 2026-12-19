package app.tempo.player.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Epg
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One channel's programme guide. Past programmes the panel has archived can be replayed (catch-up). */
class EpgActivity : ComponentActivity() {
    private var channel: Item? = null
    private var list: List<Epg> = emptyList()
    private lateinit var grid: VerticalGridView
    private lateinit var whenText: TextView
    private lateinit var name: TextView
    private lateinit var description: TextView
    private val day = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    private val clock by lazy { repo.clock() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(ID, -1)
        if (repo.account == null || id < 0) {
            finish(); return
        }
        setContentView(R.layout.activity_epg)
        val title = findViewById<TextView>(R.id.title)
        val hint = findViewById<TextView>(R.id.hint)
        val empty = findViewById<TextView>(R.id.empty)
        whenText = findViewById(R.id.`when`)
        name = findViewById(R.id.name)
        description = findViewById(R.id.description)
        grid = findViewById(R.id.programmes)
        grid.setNumColumns(1)
        grid.setColumnWidth(0)
        grid.itemAnimator = null
        grid.adapter = Adapter()
        grid.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                show(position)
            }
        })
        empty.text = "Loading…"

        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) { repo.db.item(Kind.LIVE, id) }
            if (item == null) {
                finish(); return@launch
            }
            channel = item
            title.text = item.name
            hint.text = if (item.archive > 0) "Programmes marked Replay can be watched again, going back ${item.archive} day${if (item.archive == 1) "" else "s"}."
            else "This channel has no catch-up"
            val result = runCatching { repo.epgTable(id) }
            list = result.getOrDefault(emptyList())
            empty.text = when {
                result.isFailure -> "Could not load the guide: ${result.exceptionOrNull()?.message}"
                list.isEmpty() -> "The provider has no guide for this channel"
                else -> ""
            }
            grid.adapter?.notifyDataSetChanged()
            if (list.isNotEmpty()) {
                val now = System.currentTimeMillis() / 1000
                val current = list.indexOfFirst { it.start <= now && now < it.end }.takeIf { it >= 0 }
                    ?: list.indexOfLast { it.start <= now }.coerceAtLeast(0)
                grid.selectedPosition = current
                grid.requestFocus()
                show(current)
            }
        }
    }

    private fun state(e: Epg): Int {
        val now = System.currentTimeMillis() / 1000
        return when {
            e.start <= now && now < e.end -> NOW
            e.end <= now -> if (e.archived && (channel?.archive ?: 0) > 0) REPLAY else PAST
            else -> FUTURE
        }
    }

    private fun show(position: Int) {
        val e = list.getOrNull(position) ?: return
        whenText.text = "${day.format(Date(e.start * 1000))}  ·  ${clock.format(Date(e.start * 1000))} – ${clock.format(Date(e.end * 1000))}"
        name.text = e.title
        description.text = e.description
    }

    private fun open(position: Int) {
        val e = list.getOrNull(position) ?: return
        val item = channel ?: return
        val account = repo.account ?: return
        when (state(e)) {
            NOW -> {
                Playlist.single(PlayEntry("l${item.id}", item.name, "", XtreamApi.liveUrl(account, item.id, repo.liveFormat), item.icon, true, item.id, item.num))
                Launch.play(this)
            }
            REPLAY -> {
                val minutes = ((e.end - e.start) / 60).toInt().coerceAtLeast(1)
                val url = XtreamApi.timeshiftUrl(account, item.id, e.startRaw, e.start - repo.epgShift * 3600L, minutes)
                val subtitle = "${day.format(Date(e.start * 1000))}  ${clock.format(Date(e.start * 1000))}  ·  ${item.name}"
                Playlist.single(PlayEntry("c${item.id}_${e.start}", e.title, subtitle, url, item.icon, false, item.id))
                Launch.play(this)
            }
            PAST -> toast("The provider did not keep this programme")
            else -> toast("This programme has not started yet")
        }
    }

    private class Row(v: View) : RecyclerView.ViewHolder(v) {
        val time: TextView = v.findViewById(R.id.num)
        val name: TextView = v.findViewById(R.id.name)
        val mark: TextView = v.findViewById(R.id.duration)
    }

    private inner class Adapter : RecyclerView.Adapter<Row>() {
        override fun getItemCount() = list.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            val h = Row(LayoutInflater.from(parent.context).inflate(R.layout.row_programme, parent, false))
            h.itemView.setOnClickListener {
                show(h.bindingAdapterPosition)
                open(h.bindingAdapterPosition)
            }
            return h
        }

        override fun onBindViewHolder(holder: Row, position: Int) {
            val e = list[position]
            holder.time.text = "${day.format(Date(e.start * 1000))}  ${clock.format(Date(e.start * 1000))}"
            holder.name.text = e.title
            val s = state(e)
            holder.mark.text = when (s) {
                NOW -> "LIVE"
                REPLAY -> "Replay"
                else -> ""
            }
            val icon = if (s == REPLAY) getDrawable(R.drawable.ic_replay)?.mutate()?.also {
                val size = (14 * resources.displayMetrics.density).toInt()
                it.setBounds(0, 0, size, size)
                it.setTintList(getColorStateList(R.color.item_accent))
            } else null
            holder.mark.setCompoundDrawablesRelative(icon, null, null, null)
            holder.mark.compoundDrawablePadding = (4 * resources.displayMetrics.density).toInt()
            if (s == NOW) {
                holder.mark.setBackgroundResource(R.drawable.bg_badge_live)
                holder.mark.setTextColor(getColor(R.color.text))
            } else {
                holder.mark.background = null
                holder.mark.setTextColor(getColorStateList(R.color.item_accent))
            }
            holder.itemView.alpha = if (s == PAST) 0.45f else 1f
        }
    }

    companion object {
        const val ID = "id"
        private const val PAST = 0
        private const val REPLAY = 1
        private const val NOW = 2
        private const val FUTURE = 3
    }
}
