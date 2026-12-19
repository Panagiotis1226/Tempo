package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.tempo.player.R
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MovieActivity : ComponentActivity() {
    private var item: Item? = null
    private lateinit var play: TextView
    private lateinit var restart: TextView
    private lateinit var fav: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = repo.account
        val id = intent.getIntExtra(ID, -1)
        if (account == null || id < 0) {
            finish(); return
        }
        setContentView(R.layout.activity_movie)
        play = findViewById(R.id.play)
        restart = findViewById(R.id.restart)
        fav = findViewById(R.id.fav)
        val title = findViewById<TextView>(R.id.title)
        val meta = findViewById<TextView>(R.id.meta)
        val plot = findViewById<TextView>(R.id.plot)
        val poster = findViewById<ImageView>(R.id.poster)
        play.requestFocus()

        lifecycleScope.launch {
            val it = withContext(Dispatchers.IO) { repo.db.item(Kind.MOVIE, id) }
            if (it == null) {
                finish(); return@launch
            }
            item = it
            title.text = it.name
            poster.clipToOutline = true
            if (it.icon.isNotEmpty()) {
                poster.load(it.icon)
                findViewById<ImageView>(R.id.backdrop).load(it.icon)     // a soft wash of the artwork behind the page
            } else poster.setImageResource(R.drawable.ph_movie)
            renderFav()
            play.setOnClickListener { start(resume = true) }
            restart.setOnClickListener { start(resume = false) }
            fav.setOnClickListener { _ ->
                it.fav = !it.fav
                val on = it.fav
                lifecycleScope.launch(Dispatchers.IO) { repo.db.setFav(Kind.MOVIE, it.id, on) }
                renderFav()
            }
            // Details are a nicety; the Play button works before they arrive.
            val d = withContext(Dispatchers.IO) { runCatching { repo.api.movieDetail(account, id) }.getOrNull() }
            if (d != null) {
                meta.text = listOf(d.releaseDate.take(4), runtime(d.duration), d.genre, if (d.rating.isNotEmpty()) "★ ${d.rating}" else "")
                    .filter { s -> s.isNotBlank() }.joinToString("  ·  ")
                plot.text = buildString {
                    append(d.plot)
                    if (d.cast.isNotBlank()) append("\n\nCast: ").append(d.cast)
                    if (d.director.isNotBlank()) append("\nDirector: ").append(d.director)
                }
                if (it.icon.isEmpty() && d.image.isNotEmpty()) poster.load(d.image)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val it = item ?: return
        lifecycleScope.launch { renderResume(it) }
    }

    private suspend fun renderResume(it: Item) {
        val p = withContext(Dispatchers.IO) { repo.db.progress("m${it.id}") }
        val resumable = p != null && p.first > 10_000
        play.setText(if (resumable) R.string.resume else R.string.play)
        restart.visibility = if (resumable) View.VISIBLE else View.GONE
        findViewById<View>(R.id.resumeBox).visibility = if (resumable) View.VISIBLE else View.GONE
        if (p != null && resumable && p.second > 0) {
            findViewById<ProgressBar>(R.id.progress).progress = (p.first * 100 / p.second).toInt()
            val left = (p.second - p.first) / 60_000
            findViewById<TextView>(R.id.resumeInfo).text =
                if (left >= 60) "${left / 60} h ${left % 60} min left" else "$left min left"
        }
    }

    private fun renderFav() {
        val it = item ?: return
        fav.setText(if (it.fav) R.string.remove_fav else R.string.add_fav)
        lifecycleScope.launch { renderResume(it) }
    }

    private fun start(resume: Boolean) {
        val it = item ?: return
        val account = repo.account ?: return
        val key = "m${it.id}"
        if (!resume) repo.db.clearProgress(key)
        Playlist.single(PlayEntry(key, it.name, "", XtreamApi.movieUrl(account, it.id, it.ext), it.icon, false, it.id))
        lifecycleScope.launch(Dispatchers.IO) { repo.db.touchRecent(Kind.MOVIE, it.id) }
        Launch.play(this)
    }

    companion object {
        const val ID = "id"
    }
}
