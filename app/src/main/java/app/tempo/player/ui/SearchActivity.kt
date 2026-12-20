package app.tempo.player.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.repo
import coil.dispose
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One search box for everything: channels, movies and series, each in its own row.
 * The lists are already on the device, so results follow the typing without asking the provider.
 */
class SearchActivity : ComponentActivity() {
    /** One row of results. [total] can be larger than what is shown; the row then ends in a "see all" card. */
    private inner class Section(val kind: Int, val title: Int, val label: TextView, val row: HorizontalGridView) {
        var items: List<Item> = emptyList()
        var total = 0
        val adapter = RowAdapter(this)
    }

    private lateinit var search: EditText
    private lateinit var status: TextView
    private lateinit var sections: List<Section>
    private var job: Job? = null
    private var shownFor = ""
    private var spoken = false       // the search now in the box was said, not typed

    // The device's own speech screen, where it has one. It hands back what it heard.
    private val listen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val said = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        if (result.resultCode == RESULT_OK && !said.isNullOrEmpty()) heard(said)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (repo.account == null) {
            finish(); return
        }
        setContentView(R.layout.activity_search)
        search = findViewById(R.id.search)
        status = findViewById(R.id.status)
        sections = listOf(
            Section(Kind.LIVE, R.string.live, findViewById(R.id.liveLabel), findViewById(R.id.liveRow)),
            Section(Kind.MOVIE, R.string.movies, findViewById(R.id.movieLabel), findViewById(R.id.movieRow)),
            Section(Kind.SERIES, R.string.series, findViewById(R.id.seriesLabel), findViewById(R.id.seriesRow)),
        )
        for (s in sections) {
            s.row.setNumRows(1)
            s.row.itemAnimator = null
            s.row.adapter = s.adapter
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = searchSoon()
        })
        search.setOnEditorActionListener { v, _, _ ->
            // Done typing: put the keyboard away and step into the first row that has something.
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
            sections.firstOrNull { it.items.isNotEmpty() }?.row?.requestFocus()
            true
        }
        findViewById<View>(R.id.voice).apply {
            visibility = if (speechIntent() != null) View.VISIBLE else View.GONE
            setOnClickListener { speak() }
        }
        render("")
        search.requestFocus()
    }

    /** Null on devices with nothing to turn speech into text, Fire TV among them. */
    private fun speechIntent(): Intent? =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a channel, movie or series")
            .takeIf { it.resolveActivity(packageManager) != null }

    private fun speak(): Boolean {
        val intent = speechIntent() ?: return false
        return try {
            listen.launch(intent); true
        } catch (e: Exception) {
            toast("Voice input is not available on this device"); false
        }
    }

    private fun heard(said: String) {
        spoken = true
        search.setText(said)
        search.setSelection(search.text.length)
    }

    /** A search or microphone button the system passes on starts listening, where the device can. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) && speak()) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onSearchRequested(): Boolean = speak() || super.onSearchRequested()

    private fun searchSoon() {
        job?.cancel()
        val query = search.text.toString().trim()
        if (query.length < MIN_LENGTH) {
            for (s in sections) {
                s.items = emptyList(); s.total = 0
            }
            render(query)
            return
        }
        job = lifecycleScope.launch {
            delay(250)      // wait for a pause in the typing
            val hide = repo.hideLocked
            val db = repo.db
            val found = withContext(Dispatchers.IO) {
                sections.map { db.search(it.kind, query, LIMIT, hide) to db.searchCount(it.kind, query, hide) }
            }
            sections.forEachIndexed { i, s ->
                s.items = found[i].first
                s.total = found[i].second
            }
            render(query)
        }
    }

    private fun render(query: String) {
        shownFor = query
        var any = false
        for (s in sections) {
            val show = s.items.isNotEmpty()
            any = any || show
            s.label.visibility = if (show) View.VISIBLE else View.GONE
            s.row.visibility = if (show) View.VISIBLE else View.GONE
            s.label.text = getString(s.title) + "  ·  " + "%,d".format(s.total)
            s.adapter.notifyDataSetChanged()
            if (show) s.row.selectedPosition = 0
        }
        if (spoken) {
            // What was said needs no keyboard: put it away and go straight to what was found.
            spoken = false
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0)
            sections.firstOrNull { it.items.isNotEmpty() }?.row?.requestFocus()
        }
        status.visibility = if (any) View.GONE else View.VISIBLE
        status.text = when {
            query.length < MIN_LENGTH -> "Type at least two letters. Live TV, Movies and Series are searched together.\nCategories you have hidden or locked are left out." + voiceTip()
            else -> "Nothing found for “$query”."
        }
    }

    private fun voiceTip() = when {
        speechIntent() != null -> "\nOr choose Speak and say the name."
        // Fire TV has no speech screen an app can open, but its keyboard takes dictation.
        TextField.coversScreen -> "\nTo say the name instead, hold the microphone button on the remote while the keyboard is open."
        else -> ""
    }

    private fun open(section: Section, position: Int) {
        val account = repo.account ?: return
        if (position >= section.items.size) {       // the "see all" card
            startActivity(Intent(this, BrowseActivity::class.java).putExtra(BrowseActivity.KIND, section.kind).putExtra(BrowseActivity.QUERY, shownFor)
                .putExtra(BrowseActivity.OPEN, BrowseActivity.ALL))
            return
        }
        val item = section.items[position]
        when (section.kind) {
            Kind.LIVE -> {
                // Up and down in the player then move through the other channels that were found.
                Playlist.channels(account, repo.liveFormat, section.items, position, "Search results")
                Launch.play(this)
            }
            Kind.MOVIE -> startActivity(Intent(this, MovieActivity::class.java).putExtra(MovieActivity.ID, item.id))
            else -> startActivity(Intent(this, SeriesActivity::class.java).putExtra(SeriesActivity.ID, item.id))
        }
    }

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val icon: ImageView? = v.findViewById(R.id.icon)
        val tag: TextView? = v.findViewById(R.id.tag)
        val initials: TextView? = v.findViewById(R.id.initials)
        val star: View? = v.findViewById(R.id.star)
        val rating: TextView? = v.findViewById(R.id.rating)
    }

    private inner class RowAdapter(val section: Section) : RecyclerView.Adapter<Holder>() {
        private val more get() = section.total > section.items.size
        override fun getItemCount() = section.items.size + if (more) 1 else 0
        override fun getItemViewType(position: Int) = if (position >= section.items.size) MORE else CARD

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val live = section.kind == Kind.LIVE
            val layout = if (viewType == MORE) R.layout.cell_more else if (live) R.layout.cell_recent else R.layout.cell_poster
            val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            val d = resources.displayMetrics.density
            if (viewType == CARD && !live) {
                // The poster cell is made for a grid column; in a row it needs a width of its own.
                view.layoutParams = ViewGroup.MarginLayoutParams((132 * d).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() }
            } else if (viewType == MORE && !live) {
                view.layoutParams = ViewGroup.MarginLayoutParams((132 * d).toInt(), (182 * d).toInt()).apply { marginStart = (6 * d).toInt() }
            }
            val h = Holder(view)
            if (!live) h.icon?.clipToOutline = true
            view.liftOnFocus(if (live) 1.04f else 1.06f)
            view.setOnClickListener { open(section, h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            if (position >= section.items.size) {
                h.name.text = "See all\n%,d".format(section.total)
                return
            }
            val item = section.items[position]
            h.name.text = item.name
            h.star?.visibility = if (item.fav) View.VISIBLE else View.INVISIBLE
            if (section.kind == Kind.LIVE) {
                h.tag?.text = if (item.num > 0) "Channel ${item.num}" else getString(R.string.live)
                h.tag?.setTextColor(getColor(R.color.live))
                h.initials?.text = initials(item.name)
                val icon = h.icon ?: return
                if (item.icon.isEmpty()) {
                    icon.dispose()
                    icon.setImageDrawable(null)
                } else {
                    icon.load(item.icon) { listener(onSuccess = { _, _ -> if (h.bindingAdapterPosition == position) h.initials?.text = "" }) }
                }
            } else {
                val rating = item.rating.toFloatOrNull()
                h.rating?.apply {
                    visibility = if (rating != null && rating > 0f) View.VISIBLE else View.GONE
                    if (rating != null) text = "★ %.1f".format(rating)
                }
                val icon = h.icon ?: return
                val placeholder = if (section.kind == Kind.MOVIE) R.drawable.ph_movie else R.drawable.ph_tv
                if (item.icon.isEmpty()) {
                    icon.dispose()
                    icon.setImageResource(placeholder)
                } else {
                    icon.load(item.icon) { placeholder(placeholder); error(placeholder) }
                }
            }
        }
    }

    companion object {
        const val LIMIT = 40
        private const val MIN_LENGTH = 2
        private const val CARD = 0
        private const val MORE = 1
    }
}
