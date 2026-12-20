package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Db
import app.tempo.player.data.Item
import app.tempo.player.data.Kind
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.SyncState
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo
import coil.dispose
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

/** Categories on the left, channels or posters on the right. Used for live, movies and series. */
class BrowseActivity : ComponentActivity() {

    private class Cat(val type: Int, val id: String?, val name: String, var count: Int) {
        val key get() = "$type:${id ?: ""}"
    }

    private var kind = Kind.LIVE
    private lateinit var catGrid: VerticalGridView
    private lateinit var itemGrid: VerticalGridView
    private lateinit var search: EditText
    private lateinit var sortButton: TextView
    private lateinit var empty: TextView
    private lateinit var info: View

    private val cats = ArrayList<Cat>()
    private var locked: Set<String> = emptySet()
    private var selectedCat = 0
    private var cameWith: String? = null         // the search this screen was opened with, if any
    private val items = ArrayList<Item>()
    private val catAdapter = CatAdapter()
    private val itemAdapter = ItemAdapter()

    private var preview: Preview? = null         // Live TV only, and only while the setting is on

    // Selecting several: OK ticks instead of opening, and the ticked ones are changed together.
    private var picking = false
    private val picked = HashSet<Int>()
    private lateinit var pickBar: View

    private var loadJob: Job? = null
    private var debounceJob: Job? = null
    private var epgJob: Job? = null
    private var focusItemsWhenLoaded = false
    private var refreshRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (repo.account == null) {
            finish(); return
        }
        kind = intent.getIntExtra(KIND, Kind.LIVE)
        setContentView(R.layout.activity_browse)
        findViewById<TextView>(R.id.title).setText(kindLabel())
        findViewById<ImageView>(R.id.titleIcon).setImageResource(
            when (kind) {
                Kind.LIVE -> R.drawable.ic_tv
                Kind.MOVIE -> R.drawable.ic_movie
                else -> R.drawable.ic_series
            }
        )
        catGrid = findViewById(R.id.categories)
        itemGrid = findViewById(R.id.items)
        search = findViewById(R.id.search)
        sortButton = findViewById(R.id.sort)
        empty = findViewById(R.id.empty)
        info = findViewById(R.id.info)
        pickBar = findViewById(R.id.pickBar)

        catGrid.setNumColumns(1)
        catGrid.setColumnWidth(0)
        catGrid.setHasFixedSize(true)
        catGrid.itemAnimator = null
        catGrid.adapter = catAdapter
        // Moving the highlight with the remote previews a category; pressing OK (or tapping) opens it.
        catGrid.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                if (position < 0 || position == selectedCat || position >= cats.size) return
                selectedCat = position
                markSelectedCategory()
                if (search.text.isNotEmpty()) return      // a search spans every category
                reloadSoon(180)
            }
        })

        itemGrid.setNumColumns(if (kind == Kind.LIVE) 1 else POSTER_COLUMNS)
        itemGrid.setColumnWidth(0)
        if (kind != Kind.LIVE) {      // room for the focused poster to grow without being cut off at the edges
            val d = resources.displayMetrics.density
            itemGrid.setPadding((8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt(), (16 * d).toInt())
        }
        itemGrid.setHasFixedSize(true)
        itemGrid.itemAnimator = null
        itemGrid.setItemViewCacheSize(if (kind == Kind.LIVE) 12 else POSTER_COLUMNS * 2)
        itemGrid.adapter = itemAdapter
        if (kind == Kind.LIVE) {
            itemGrid.setOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
                override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                    showEpgFor(position)
                    previewHighlighted()
                }
            })
            if (repo.livePreview) {
                findViewById<View>(R.id.previewColumn).visibility = View.VISIBLE
                preview = Preview(this, findViewById(R.id.preview), findViewById(R.id.previewName), findViewById(R.id.previewStatus))
                // The preview follows the highlight only while it is in the channel list.
                window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> previewHighlighted() }
            }
        }

        // Arriving from "See all" on the search screen: the same search, already typed in.
        intent.getStringExtra(QUERY)?.takeIf { it.isNotBlank() }?.let {
            search.setText(it)
            cameWith = it
            focusItemsWhenLoaded = true
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = reloadSoon(300)
        })
        renderSort()
        sortButton.setOnClickListener { chooseSort() }
        findViewById<View>(R.id.editCats).setOnClickListener { editCategories() }
        findViewById<View>(R.id.refresh).setOnClickListener {
            refreshRequested = true
            repo.startSync(listOf(kind))
            toast("Refreshing ${getString(kindLabel())}…")
        }

        loadCategories(focus = true, keep = false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // A fresh list for this section landed: show it, staying on the same category.
                launch { repo.changed.collect { if (it == kind) loadCategories(focus = false, keep = true) } }
                repo.sync.collect { state ->
                    if (!refreshRequested || state is SyncState.Running) return@collect
                    refreshRequested = false
                    if (state is SyncState.Failed) toast("Could not refresh: ${state.message}")
                    else toast("${getString(kindLabel())} is up to date")
                }
            }
        }
    }

    private fun kindLabel() = when (kind) {
        Kind.LIVE -> R.string.live
        Kind.MOVIE -> R.string.movies
        else -> R.string.series
    }

    // ------------------------------------------------------------------ loading
    private fun loadCategories(focus: Boolean, keep: Boolean) {
        val keepKey = if (keep) cats.getOrNull(selectedCat)?.key else null
        lifecycleScope.launch {
            val db = repo.db
            val hide = repo.hideLocked
            class Loaded(val list: List<app.tempo.player.data.Category>, val total: Int, val favs: Int, val recents: Int, val archive: Int, val locks: Set<String>)
            val l = withContext(Dispatchers.IO) {
                Loaded(
                    db.categories(kind), db.count(kind, hide), db.favCount(kind, hide), db.recentCount(kind, hide),
                    if (kind == Kind.LIVE) db.archiveCount(hide) else 0, db.lockedCategories(kind),
                )
            }
            locked = l.locks
            cats.clear()
            cats.add(Cat(FAV, null, getString(R.string.favourites), l.favs))
            cats.add(Cat(RECENT, null, getString(R.string.recent), l.recents))
            if (l.archive > 0) cats.add(Cat(CATCHUP, null, getString(R.string.catchup), l.archive))
            cats.add(Cat(ALL, null, getString(R.string.all), l.total))
            val firstReal = cats.size
            l.list.mapTo(cats) { Cat(REAL, it.id, it.name, it.count) }
            // Open on favourites when there are any, otherwise on the first category that is not
            // locked (falling back to "All"), so the first screen is small and instant.
            val wanted = intent.getIntExtra(OPEN, -1)
            selectedCat = cats.indexOfFirst { it.key == keepKey }.takeIf { it >= 0 }
                ?: cats.indexOfFirst { it.type == wanted }.takeIf { it >= 0 }
                ?: when {
                    l.favs > 0 -> 0
                    else -> (firstReal until cats.size).firstOrNull { !isLocked(cats[it]) } ?: cats.indexOfFirst { it.type == ALL }
                }
            catAdapter.notifyDataSetChanged()
            catGrid.selectedPosition = selectedCat
            if (focus) catGrid.requestFocus()
            loadItems()
        }
    }

    private fun isLocked(c: Cat) = c.type == REAL && c.id in locked && repo.hideLocked

    private fun reloadSoon(delayMs: Long) {
        debounceJob?.cancel()
        debounceJob = lifecycleScope.launch {
            delay(delayMs)
            loadItems()
        }
    }

    /**
     * Shows the first page straight away and appends the rest when it arrives, so even
     * "All" with tens of thousands of rows appears instantly.
     */
    private fun loadItems() {
        stopPicking()               // a selection belongs to the list it was made in
        loadJob?.cancel()
        moreJob?.cancel()
        debounceJob?.cancel()
        complete = true
        val query = search.text.toString().trim().ifEmpty { null }
        val cat = cats.getOrNull(selectedCat) ?: return
        if (query == null && isLocked(cat)) {
            items.clear()
            itemAdapter.notifyDataSetChanged()
            focusItemsWhenLoaded = false
            empty.text = "This category is locked. Press OK on it and enter the PIN."
            return
        }
        val type = if (query != null) ALL else cat.type
        val sort = repo.sort(kind)
        val hide = repo.hideLocked
        val db = repo.db
        val shownKind = kind
        page = { limit, offset ->
            db.items(
                shownKind, if (type == REAL) cat.id else null, type == FAV, query, limit, offset,
                recentOnly = type == RECENT, archiveOnly = type == CATCHUP, sort = sort, hideLocked = hide && type != REAL,
            )
        }
        complete = true
        loadJob = lifecycleScope.launch {
            val first = withContext(Dispatchers.IO) { page(FIRST_PAGE, 0) }
            items.clear()
            items.addAll(first)
            itemAdapter.notifyDataSetChanged()
            if (first.isNotEmpty()) itemGrid.selectedPosition = 0
            showEmptyState()
            if (focusItemsWhenLoaded) {
                focusItemsWhenLoaded = false
                if (first.isNotEmpty() && !itemGrid.isInTouchMode) itemGrid.requestFocus()
            }
            complete = first.size < FIRST_PAGE
            // Channels are wanted in full, because the list also becomes the order for changing
            // channel in the player. They follow in the background, a chunk at a time, so moving to
            // another category never waits for a long list to finish. Movies and series are only
            // fetched as far as the user scrolls (see [wantMore]).
            while (!complete && kind == Kind.LIVE) more(CHUNK)
        }
    }

    private var page: (limit: Int, offset: Int) -> List<Item> = { _, _ -> emptyList() }
    private var complete = true
    private var moreJob: Job? = null

    private suspend fun more(count: Int) {
        val load = page
        val next = withContext(Dispatchers.IO) { load(count, items.size) }
        if (load !== page) return           // another list was asked for meanwhile
        if (next.isNotEmpty()) {
            val at = items.size
            items.addAll(next)
            itemAdapter.notifyItemRangeInserted(at, next.size)
        }
        if (next.size < count) complete = true
    }

    /** Called as rows near the end of what is loaded come into view. */
    private fun wantMore() {
        if (complete || kind == Kind.LIVE || moreJob?.isActive == true || loadJob?.isActive == true) return
        moreJob = lifecycleScope.launch { more(PAGE) }
    }

    private fun showEmptyState() {
        empty.text = when {
            items.isNotEmpty() -> ""
            repo.sync.value is SyncState.Running -> "Loading your library…"
            search.text.isNotEmpty() -> "No matches"
            cats.getOrNull(selectedCat)?.type == FAV -> "No favourites yet. Hold OK on an item to add it."
            cats.getOrNull(selectedCat)?.type == RECENT -> "Nothing watched yet"
            else -> "Nothing here"
        }
    }

    private fun markSelectedCategory() {
        for (i in 0 until catGrid.childCount) {
            val child = catGrid.getChildAt(i)
            child.isActivated = catGrid.getChildAdapterPosition(child) == selectedCat
        }
    }

    // ------------------------------------------------------------------ categories
    /** OK on the remote, a tap or a mouse click: open the category now and move into its list. */
    private fun openCategory(position: Int) {
        val cat = cats.getOrNull(position) ?: return
        if (isLocked(cat)) {
            withPin {
                // Counts change once locked items show, so rebuild the list and stay on this category.
                selectedCat = position
                focusItemsWhenLoaded = true
                loadCategories(focus = false, keep = true)
            }
            return
        }
        selectAndLoad(position)
    }

    private fun selectAndLoad(position: Int) {
        if (search.text.isNotEmpty()) search.setText("")
        selectedCat = position
        if (!catGrid.isInTouchMode) catGrid.selectedPosition = position
        markSelectedCategory()
        focusItemsWhenLoaded = true
        loadItems()
    }

    /** The side panel for ticking which categories this section shows. */
    private fun editCategories() {
        chooseCategories(kind) { loadCategories(focus = true, keep = true) }
    }

    private fun categoryMenu(position: Int): Boolean {
        val cat = cats.getOrNull(position) ?: return false
        val choose = Option("Choose which categories to show", R.drawable.ic_tune) { editCategories() }
        when (cat.type) {
            RECENT -> panel(cat.name, listOf(Option("Clear recently watched", R.drawable.ic_history) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repo.db.clearRecent(kind) }
                    loadCategories(focus = false, keep = true)
                }
            }, choose))
            REAL -> {
                val id = cat.id ?: return false
                val isLocked = id in locked
                panel(
                    cat.name,
                    listOf(
                        Option("Hide this category", R.drawable.ic_hide) { hideCategory(position, id) },
                        choose,
                        Option(if (isLocked) "Unlock this category" else "Lock with the parental PIN", R.drawable.ic_lock) {
                            if (!repo.hasPin) {
                                askPin("Choose a parental PIN") { pin ->
                                    repo.setPin(pin)
                                    repo.unlocked = true
                                    setLocked(id, true)
                                }
                            } else withPin { setLocked(id, !isLocked) }
                        },
                    ),
                    "Hiding removes a category you never use; bring it back with Edit at the top of this list. " +
                        "Locking keeps it out of lists and search until the PIN is entered.",
                )
            }
            else -> panel(cat.name, listOf(choose))
        }
        return true
    }

    private fun hideCategory(position: Int, id: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.db.setHidden(kind, id, true) }
            toast("Hidden. Use Edit at the top of the list to bring it back.")
            // Land on the neighbour rather than jumping back to the top of a long list.
            selectedCat = if (position + 1 < cats.size) position + 1 else position - 1
            loadCategories(focus = true, keep = true)
        }
    }

    private fun setLocked(id: String, on: Boolean) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.db.setLocked(kind, id, on) }
            toast(if (on) "Locked. It will be hidden the next time the app opens, or when you choose Lock now in Settings." else "Unlocked")
            loadCategories(focus = false, keep = true)
        }
    }

    // ------------------------------------------------------------------ sorting
    private val sortNames = arrayOf("Provider order", "A to Z", "Z to A", "Newest first")

    private fun renderSort() {
        sortButton.text = sortNames[repo.sort(kind).coerceIn(0, 3)]
    }

    private fun chooseSort() {
        val current = repo.sort(kind)
        panel("Sort by", sortNames.mapIndexed { i, name ->
            Option(name, checked = i == current) {
                repo.setSort(kind, i)
                renderSort()
                loadItems()
            }
        })
    }

    // ------------------------------------------------------------------ items
    private fun open(position: Int) {
        val item = items.getOrNull(position) ?: return
        val account = repo.account ?: return
        if (picking) {
            tick(position); return
        }
        when (kind) {
            Kind.LIVE -> {
                if (cats.getOrNull(selectedCat)?.type == CATCHUP && search.text.isEmpty()) {
                    openGuide(item); return
                }
                // The player zaps through exactly what is on screen.
                val cat = cats.getOrNull(selectedCat)
                val searching = search.text.isNotEmpty() || cat == null
                val tag = when {
                    searching -> ""
                    cat!!.type == FAV -> Playlist.FAVOURITES
                    cat.type == RECENT -> Playlist.RECENT
                    cat.type == REAL && cat.id != null -> Playlist.category(cat.id)
                    else -> Playlist.ALL
                }
                Playlist.channels(account, repo.liveFormat, ArrayList(items), position, if (searching) "Search results" else cat!!.name, tag)
                Launch.play(this)
            }
            Kind.MOVIE -> startActivity(Intent(this, MovieActivity::class.java).putExtra(MovieActivity.ID, item.id))
            else -> startActivity(Intent(this, SeriesActivity::class.java).putExtra(SeriesActivity.ID, item.id))
        }
    }

    private fun openGuide(item: Item) {
        startActivity(Intent(this, EpgActivity::class.java).putExtra(EpgActivity.ID, item.id))
    }

    /** Hold OK, or press MENU, on a channel or title. */
    private fun itemMenu(position: Int): Boolean {
        val item = items.getOrNull(position) ?: return false
        val account = repo.account ?: return false
        if (picking) return pickMenu()
        val options = ArrayList<Option>()
        options += Option(getString(if (item.fav) R.string.remove_fav else R.string.add_fav), R.drawable.ic_star) { toggleFavourite(position) }
        options += Option("Select several", R.drawable.ic_tick_on) { startPicking(position) }
        if (kind == Kind.LIVE) {
            options += Option(if (item.archive > 0) "Programme guide and catch-up" else getString(R.string.guide), R.drawable.ic_history) { openGuide(item) }
        }
        if (kind != Kind.SERIES) {
            options += Option("Play in another app", R.drawable.ic_open) {
                val url = if (kind == Kind.LIVE) XtreamApi.liveUrl(account, item.id, repo.liveFormat) else XtreamApi.movieUrl(account, item.id, item.ext)
                Launch.external(this, url, item.name)
            }
        }
        panel(item.name, options)
        return true
    }

    private fun toggleFavourite(position: Int) {
        val item = items.getOrNull(position) ?: return
        item.fav = !item.fav
        val on = item.fav
        lifecycleScope.launch(Dispatchers.IO) { repo.db.setFav(kind, item.id, on) }
        (itemGrid.findViewHolderForAdapterPosition(position) as? ItemHolder)?.star?.visibility =
            if (on) View.VISIBLE else View.INVISIBLE
        cats.firstOrNull()?.let {
            it.count += if (on) 1 else -1
            (catGrid.findViewHolderForAdapterPosition(0) as? CatHolder)?.count?.text = it.count.toString()
        }
    }

    // ------------------------------------------------------------------ selecting several
    private fun startPicking(position: Int) {
        picking = true
        picked.clear()
        items.getOrNull(position)?.let { picked += it.id }
        itemAdapter.notifyItemRangeChanged(0, items.size, TICK)
        showPicked()
    }

    private fun stopPicking() {
        if (!picking) return
        picking = false
        picked.clear()
        itemAdapter.notifyItemRangeChanged(0, items.size, TICK)
        showPicked()
    }

    private fun tick(position: Int) {
        val id = items.getOrNull(position)?.id ?: return
        if (!picked.remove(id)) picked += id
        itemAdapter.notifyItemChanged(position, TICK)
        showPicked()
    }

    private fun showPicked() {
        pickBar.visibility = if (picking) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.pickCount).text = "${picked.size} selected"
        findViewById<View>(R.id.previewHint).visibility = if (picking) View.INVISIBLE else View.VISIBLE
    }

    /** Hold OK, or press MENU, while selecting: what to do with the ticked ones. */
    private fun pickMenu(): Boolean {
        val n = picked.size
        // What is ticked but not loaded yet (after "Select all" in a long list) may be either.
        val known = items.filter { it.id in picked }
        val unknown = n > known.size
        val options = ArrayList<Option>()
        if (unknown || known.any { !it.fav }) options += Option("Add $n to favourites", R.drawable.ic_star) { setFavourites(true) }
        if (unknown || known.any { it.fav }) options += Option("Remove $n from favourites", R.drawable.ic_close) { setFavourites(false) }
        options += Option("Select all in this list", R.drawable.ic_tick_on) { pickAll() }
        if (n > 0) options += Option("Untick all", R.drawable.ic_tick_off) {
            picked.clear()
            itemAdapter.notifyItemRangeChanged(0, items.size, TICK)
            showPicked()
        }
        options += Option("Stop selecting", R.drawable.ic_check) { stopPicking() }
        panel(if (n == 0) "Nothing selected" else "$n selected", options)
        return true
    }

    /** Ticks the whole list, including the part of a long one that has not been scrolled to yet. */
    private fun pickAll() {
        val load = page
        lifecycleScope.launch {
            val ids = if (complete) items.map { it.id } else withContext(Dispatchers.IO) { load(Int.MAX_VALUE, 0).map { it.id } }
            if (load !== page || !picking) return@launch
            picked.clear()
            picked.addAll(ids)
            itemAdapter.notifyItemRangeChanged(0, items.size, TICK)
            showPicked()
        }
    }

    private fun setFavourites(on: Boolean) {
        val ids = picked.toList()
        val db = repo.db
        val hide = repo.hideLocked
        val inFavourites = cats.getOrNull(selectedCat)?.type == FAV && search.text.isEmpty()
        lifecycleScope.launch {
            val total = withContext(Dispatchers.IO) {
                db.setFavs(kind, ids, on)
                db.favCount(kind, hide)
            }
            for (item in items) if (item.id in picked) item.fav = on
            toast(if (on) "${ids.size} added to favourites" else "${ids.size} removed from favourites")
            cats.firstOrNull()?.let {
                it.count = total
                (catGrid.findViewHolderForAdapterPosition(0) as? CatHolder)?.count?.text = total.toString()
            }
            stopPicking()
            if (inFavourites && !on) loadItems()        // they have left this list
        }
    }

    /** The strip under the channel list: what is on now, how far in it is, and what follows. */
    private fun showEpgFor(position: Int) {
        epgJob?.cancel()
        val item = items.getOrNull(position)
        if (item == null) {
            info.visibility = View.GONE; return
        }
        epgJob = lifecycleScope.launch {
            delay(350)   // only ask once the highlight has settled
            val list = repo.epg(item.id)
            val clock = repo.clock()
            val now = System.currentTimeMillis() / 1000
            val current = list.firstOrNull { it.start <= now && now < it.end } ?: list.firstOrNull()
            val next = list.firstOrNull { it.start >= (current?.end ?: now) && it !== current }
            if (current == null) {
                info.visibility = View.GONE; return@launch
            }
            findViewById<TextView>(R.id.nowTime).text = clock.format(Date(current.start * 1000))
            findViewById<TextView>(R.id.nowTitle).text = current.title
            findViewById<ProgressBar>(R.id.nowProgress).progress =
                if (current.end > current.start) ((now - current.start) * 100 / (current.end - current.start)).toInt().coerceIn(0, 100) else 0
            findViewById<TextView>(R.id.nextTitle).text =
                if (next != null) clock.format(Date(next.start * 1000)) + "  " + next.title else "—"
            info.visibility = View.VISIBLE
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Back from the list returns to the categories before leaving the screen.
        val inList = itemGrid.hasFocus() || search.hasFocus() || sortButton.hasFocus() || findViewById<View>(R.id.refresh).hasFocus()
        // ...unless this is the "See all" list of a search: then Back goes straight back to the search screen.
        val seeAll = cameWith != null && search.text.toString() == cameWith
        if (event.keyCode == KeyEvent.KEYCODE_BACK && picking) {
            if (event.action == KeyEvent.ACTION_UP) stopPicking()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && inList && !seeAll) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (search.text.isNotEmpty()) search.setText("")
                catGrid.requestFocus()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** Tells the preview which channel the highlight is on, or that it is not on a channel. */
    private fun previewHighlighted() {
        val p = preview ?: return
        p.show(if (resumed && itemGrid.hasFocus()) items.getOrNull(itemGrid.selectedPosition) else null)
    }

    private var resumed = false

    override fun onPause() {
        super.onPause()
        // Whatever opens next (the player above all) must find the preview's stream already
        // closed, so the account never has two streams open for one viewer.
        resumed = false
        preview?.close()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        previewHighlighted()
        // Favourites and recently watched may have changed on a details screen or in the player.
        val type = cats.getOrNull(selectedCat)?.type
        if ((type == FAV || type == RECENT) && search.text.isEmpty()) loadItems()
    }

    // ------------------------------------------------------------------ adapters
    private class CatHolder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
        val lock: View = v.findViewById(R.id.lock)
    }

    private inner class CatAdapter : RecyclerView.Adapter<CatHolder>() {
        override fun getItemCount() = cats.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CatHolder {
            val h = CatHolder(LayoutInflater.from(parent.context).inflate(R.layout.row_category, parent, false))
            h.itemView.setOnClickListener { openCategory(h.bindingAdapterPosition) }
            h.itemView.setOnLongClickListener { categoryMenu(h.bindingAdapterPosition) }
            h.itemView.setOnKeyListener { _, code, ev ->
                code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_UP && categoryMenu(h.bindingAdapterPosition)
            }
            return h
        }

        override fun onBindViewHolder(holder: CatHolder, position: Int) {
            val c = cats[position]
            holder.name.text = c.name
            holder.lock.visibility = if (c.type == REAL && c.id in locked) View.VISIBLE else View.GONE
            holder.count.text = if (isLocked(c)) "" else c.count.toString()
            holder.itemView.isActivated = position == selectedCat
        }
    }

    private class ItemHolder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val icon: ImageView = v.findViewById(R.id.icon)
        val star: View = v.findViewById(R.id.star)
        val num: TextView? = v.findViewById(R.id.num)
        val initials: TextView? = v.findViewById(R.id.initials)
        val archive: View? = v.findViewById(R.id.archive)
        val rating: TextView? = v.findViewById(R.id.rating)
        val tick: ImageView = v.findViewById(R.id.tick)
    }

    private inner class ItemAdapter : RecyclerView.Adapter<ItemHolder>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemCount() = items.size
        override fun getItemId(position: Int) = items[position].id.toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemHolder {
            val layout = if (kind == Kind.LIVE) R.layout.row_channel else R.layout.cell_poster
            val h = ItemHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
            if (kind != Kind.LIVE) {
                h.icon.clipToOutline = true      // rounded poster corners
                h.itemView.liftOnFocus(1.06f)
            }
            h.itemView.setOnClickListener { open(h.bindingAdapterPosition) }
            h.itemView.setOnLongClickListener { itemMenu(h.bindingAdapterPosition) }
            h.itemView.setOnKeyListener { _, code, ev ->
                code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_UP && itemMenu(h.bindingAdapterPosition)
            }
            return h
        }

        /** The tick and the star are all that selecting changes, so the logo is left alone. */
        override fun onBindViewHolder(holder: ItemHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) onBindViewHolder(holder, position) else marks(holder, items[position])
        }

        private fun marks(holder: ItemHolder, it: Item) {
            holder.star.visibility = if (it.fav) View.VISIBLE else View.INVISIBLE
            holder.tick.visibility = if (picking) View.VISIBLE else View.GONE
            holder.tick.setImageResource(if (it.id in picked) R.drawable.ic_tick_on else R.drawable.ic_tick_off)
            holder.tick.isSelected = it.id in picked
            holder.tick.setColorFilter(getColor(if (it.id in picked) R.color.accent else R.color.text_dim))
            holder.num?.visibility = if (picking) View.INVISIBLE else View.VISIBLE
        }

        override fun onBindViewHolder(holder: ItemHolder, position: Int) {
            if (position >= items.size - PAGE / 4) itemGrid.post { wantMore() }
            val it = items[position]
            holder.name.text = it.name
            holder.num?.text = if (it.num > 0) it.num.toString() else (position + 1).toString()
            marks(holder, it)
            holder.archive?.visibility = if (it.archive > 0) View.VISIBLE else View.GONE
            val rating = it.rating.toFloatOrNull()
            holder.rating?.apply {
                visibility = if (rating != null && rating > 0f) View.VISIBLE else View.GONE
                if (rating != null) text = "★ %.1f".format(rating)
            }
            if (kind == Kind.LIVE) {
                // Letters stand in for a logo until it arrives, and stay if there is none.
                holder.initials?.text = initials(it.name)
                if (it.icon.isEmpty()) {
                    holder.icon.dispose()
                    holder.icon.setImageDrawable(null)
                } else {
                    val id = it.id
                    holder.icon.load(it.icon) {
                        listener(onSuccess = { _, _ -> if (holder.itemId == id.toLong()) holder.initials?.text = "" })
                    }
                }
            } else {
                val blank = if (kind == Kind.MOVIE) R.drawable.ph_movie else R.drawable.ph_tv
                if (it.icon.isEmpty()) {
                    holder.icon.dispose()
                    holder.icon.setImageResource(blank)
                } else {
                    holder.icon.load(it.icon) { placeholder(blank); error(blank) }
                }
            }
        }

        override fun onViewRecycled(holder: ItemHolder) {
            holder.icon.dispose()   // stop downloading logos that scrolled away
        }
    }

    companion object {
        const val KIND = "kind"
        /** Optional: the kind of list to open on, e.g. [CATCHUP]. */
        const val OPEN = "open"
        const val QUERY = "query"
        const val FAV = 0
        const val RECENT = 1
        const val CATCHUP = 2
        const val ALL = 3
        const val REAL = 4
        private const val POSTER_COLUMNS = 5
        private const val FIRST_PAGE = 200
        private const val PAGE = 400        // movies and series, as the list is scrolled
        private const val CHUNK = 2000      // channels, in the background
        private val TICK = Any()            // a rebind that only redraws the tick and the star
    }
}
