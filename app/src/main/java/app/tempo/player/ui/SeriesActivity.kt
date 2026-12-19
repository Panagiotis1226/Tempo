package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Episode
import app.tempo.player.data.Kind
import app.tempo.player.repo
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SeriesActivity : ComponentActivity() {
    private var seasons: List<Pair<Int, List<Episode>>> = emptyList()
    private var selectedSeason = 0
    private var lastEpisode: String? = null      // the episode to carry on with, marked in the list
    private var seriesName = ""
    private var cover = ""
    private lateinit var seasonGrid: VerticalGridView
    private lateinit var episodeGrid: VerticalGridView
    private val seasonAdapter = SeasonAdapter()
    private val episodeAdapter = EpisodeAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = repo.account
        val id = intent.getIntExtra(ID, -1)
        if (account == null || id < 0) {
            finish(); return
        }
        setContentView(R.layout.activity_series)
        val title = findViewById<TextView>(R.id.title)
        val meta = findViewById<TextView>(R.id.meta)
        val plot = findViewById<TextView>(R.id.plot)
        val poster = findViewById<ImageView>(R.id.poster)
        val empty = findViewById<TextView>(R.id.empty)
        val fav = findViewById<TextView>(R.id.fav)
        seasonGrid = findViewById(R.id.seasons)
        episodeGrid = findViewById(R.id.episodes)
        for (g in arrayOf(seasonGrid, episodeGrid)) {
            g.setNumColumns(1)
            g.setColumnWidth(0)
            g.itemAnimator = null
        }
        seasonGrid.adapter = seasonAdapter
        episodeGrid.adapter = episodeAdapter
        seasonGrid.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                if (position < 0 || position == selectedSeason || position >= seasons.size) return
                selectSeason(position)
            }
        })
        empty.text = "Loading…"

        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) { repo.db.item(Kind.SERIES, id) }
            if (item == null) {
                finish(); return@launch
            }
            seriesName = item.name
            cover = item.icon
            title.text = item.name
            poster.clipToOutline = true
            if (item.icon.isNotEmpty()) {
                poster.load(item.icon)
                findViewById<ImageView>(R.id.backdrop).load(item.icon)
            } else poster.setImageResource(R.drawable.ph_tv)
            fav.setText(if (item.fav) R.string.remove_fav else R.string.add_fav)
            fav.setOnClickListener {
                item.fav = !item.fav
                val on = item.fav
                lifecycleScope.launch(Dispatchers.IO) { repo.db.setFav(Kind.SERIES, item.id, on) }
                fav.setText(if (on) R.string.remove_fav else R.string.add_fav)
            }
            val d = withContext(Dispatchers.IO) { runCatching { repo.api.seriesDetail(account, id) } }
            val detail = d.getOrNull()
            if (detail == null || detail.seasons.isEmpty()) {
                empty.text = if (d.isFailure) "Could not load episodes: ${d.exceptionOrNull()?.message}" else "No episodes listed"
                fav.requestFocus()
                return@launch
            }
            empty.text = ""
            meta.text = listOf(detail.genre, detail.cast).filter { it.isNotBlank() }.joinToString("  ·  ")
            plot.text = detail.plot
            if (item.icon.isEmpty() && detail.cover.isNotEmpty()) poster.load(detail.cover)
            seasons = detail.seasons.map { it.key to it.value }
            selectedSeason = 0
            seasonAdapter.notifyDataSetChanged()
            episodeAdapter.notifyDataSetChanged()
            showWhereLeft(focus = true)
        }
    }

    private fun selectSeason(position: Int) {
        if (position !in seasons.indices) return
        selectedSeason = position
        for (i in 0 until seasonGrid.childCount) {
            val c = seasonGrid.getChildAt(i)
            c.isActivated = seasonGrid.getChildAdapterPosition(c) == selectedSeason
        }
        episodeAdapter.notifyDataSetChanged()
        episodeGrid.selectedPosition = 0
    }

    private fun play(position: Int) {
        val account = repo.account ?: return
        val eps = seasons.getOrNull(selectedSeason)?.second ?: return
        if (position !in eps.indices) return
        // Every season goes in the list, so the player can carry on into the next one.
        val before = seasons.take(selectedSeason).sumOf { it.second.size }
        val seriesId = intent.getIntExtra(ID, -1)
        Playlist.episodes(account, seriesId, seriesName, cover, seasons.flatMap { it.second }, before + position)
        lifecycleScope.launch(Dispatchers.IO) { repo.db.touchRecent(Kind.SERIES, seriesId) }
        Launch.play(this)
    }

    /** Moves to the season and episode the series was left on, and marks that episode. */
    private fun showWhereLeft(focus: Boolean) {
        if (seasons.isEmpty()) return
        val id = intent.getIntExtra(ID, -1)
        lifecycleScope.launch {
            val last = withContext(Dispatchers.IO) { repo.db.lastEpisode(id) }
            val all = seasons.flatMap { it.second }
            val at = Playlist.resumeIndex(all, last)
            lastEpisode = all.getOrNull(at)?.id
            if (at >= 0) {
                var left = at
                var season = 0
                while (left >= seasons[season].second.size) left -= seasons[season++].second.size
                if (season != selectedSeason) {
                    selectedSeason = season
                    seasonAdapter.notifyDataSetChanged()
                    seasonGrid.selectedPosition = season
                }
                episodeAdapter.notifyDataSetChanged()
                episodeGrid.selectedPosition = left
            } else episodeAdapter.notifyDataSetChanged()
            if (focus) episodeGrid.requestFocus()
        }
    }

    /** Back from the player: it may have gone on to another episode. */
    override fun onRestart() {
        super.onRestart()
        showWhereLeft(focus = false)
    }

    private class RowHolder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val num: TextView? = v.findViewById(R.id.num)
        val count: TextView? = v.findViewById(R.id.count)
        val duration: TextView? = v.findViewById(R.id.duration)
    }

    private inner class SeasonAdapter : RecyclerView.Adapter<RowHolder>() {
        override fun getItemCount() = seasons.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val h = RowHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_category, parent, false))
            // OK on the remote, a tap or a mouse click picks the season and moves into its episodes.
            h.itemView.setOnClickListener {
                val p = h.bindingAdapterPosition
                if (p != selectedSeason) selectSeason(p)
                if (!seasonGrid.isInTouchMode) {
                    seasonGrid.selectedPosition = p
                    episodeGrid.requestFocus()
                }
            }
            return h
        }

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val (number, eps) = seasons[position]
            holder.name.text = "Season $number"
            holder.count?.text = eps.size.toString()
            holder.itemView.isActivated = position == selectedSeason
        }
    }

    private inner class EpisodeAdapter : RecyclerView.Adapter<RowHolder>() {
        private val current get() = seasons.getOrNull(selectedSeason)?.second ?: emptyList()
        override fun getItemCount() = current.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val h = RowHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_episode, parent, false))
            h.itemView.setOnClickListener { play(h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val e = current[position]
            holder.num?.text = "E${e.num}"
            holder.name.text = e.title.ifBlank { "Episode ${e.num}" }
            holder.duration?.text = if (e.id == lastEpisode) "Continue" else runtime(e.duration)
            holder.itemView.isActivated = e.id == lastEpisode
        }
    }

    companion object {
        const val ID = "id"
    }
}
