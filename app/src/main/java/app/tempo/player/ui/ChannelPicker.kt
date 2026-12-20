package app.tempo.player.ui

import android.app.Dialog
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.leanback.widget.VerticalGridView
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
 * A side panel for choosing one live channel without leaving the screen underneath: the
 * categories first, then the channels of the one that is opened. The search box looks through
 * every channel at once. Hidden categories are left out and locked ones ask for the PIN, as
 * they do everywhere else.
 */
class ChannelPicker(private val activity: ComponentActivity, title: String, private val onPicked: (Item) -> Unit) {
    private class Cat(val id: String?, val name: String, val count: Int, val favs: Boolean = false, val recents: Boolean = false, val locked: Boolean = false)

    private val dialog = Dialog(activity, R.style.PanelDialog)
    private val root: View = activity.layoutInflater.inflate(R.layout.panel_channels, null)
    private val heading: TextView = root.findViewById(R.id.title)
    private val hint: TextView = root.findViewById(R.id.hint)
    private val search: EditText = root.findViewById(R.id.search)
    private val list: VerticalGridView = root.findViewById(R.id.list)
    private val repo = activity.repo
    private val baseTitle = title

    private var cats: List<Cat> = emptyList()
    private var channels: List<Item>? = null     // null while the categories are listed
    private var openCat = -1                      // the category [channels] came from, -1 for a search
    private var job: Job? = null
    private val adapter = Rows()

    init {
        list.setNumColumns(1)
        list.setColumnWidth(0)
        list.itemAnimator = null
        list.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = searchSoon()
        })
        search.setOnEditorActionListener { v, _, _ ->
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
            list.requestFocus()
            true
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setGravity(Gravity.END)
            setLayout((420 * activity.resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
            // The keyboard stays away until the search box is chosen, so the list is not covered.
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        // BACK from a category's channels returns to the categories; from the categories it closes the panel.
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK || channels == null || search.text.isNotEmpty()) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) showCategories(openCat)
            true
        }
        dialog.setOnDismissListener { job?.cancel() }
    }

    fun show(): Dialog {
        dialog.show()
        val hide = repo.hideLocked
        job = activity.lifecycleScope.launch {
            val db = repo.db
            val loaded = withContext(Dispatchers.IO) {
                val locks = db.lockedCategories(Kind.LIVE)
                val out = ArrayList<Cat>()
                val favs = db.favCount(Kind.LIVE, hide)
                val recents = db.recentCount(Kind.LIVE, hide)
                if (favs > 0) out += Cat(null, activity.getString(R.string.favourites), favs, favs = true)
                if (recents > 0) out += Cat(null, activity.getString(R.string.recent), recents, recents = true)
                out += Cat(null, "All channels", db.count(Kind.LIVE, hide))
                db.categories(Kind.LIVE).mapTo(out) { Cat(it.id, it.name, it.count, locked = it.id in locks) }
                out
            }
            cats = loaded
            showCategories(0)
        }
        return dialog
    }

    private fun showCategories(focus: Int) {
        channels = null
        openCat = -1
        heading.text = baseTitle
        hint.text = "Open a category, or search every channel"
        adapter.notifyDataSetChanged()
        list.selectedPosition = focus.coerceIn(0, (cats.size - 1).coerceAtLeast(0))
        list.requestFocus()
    }

    private fun showChannels(found: List<Item>, name: String, from: Int) {
        channels = found
        openCat = from
        heading.text = name
        hint.text = when {
            found.isEmpty() -> "No channels here"
            from >= 0 -> "%,d channels  ·  BACK for the categories".format(found.size)
            found.size >= SEARCH_LIMIT -> "The first $SEARCH_LIMIT that match"
            else -> "%,d found".format(found.size)
        }
        adapter.notifyDataSetChanged()
        list.selectedPosition = 0
        if (from >= 0) list.requestFocus()      // while searching, the highlight stays in the box
    }

    private fun open(position: Int) {
        val found = channels
        if (found != null) {
            val item = found.getOrNull(position) ?: return
            dialog.dismiss()
            onPicked(item)
            return
        }
        val c = cats.getOrNull(position) ?: return
        if (c.locked && repo.hideLocked) activity.withPin { load(c, position) } else load(c, position)
    }

    private fun load(c: Cat, position: Int) {
        job?.cancel()
        val hide = repo.hideLocked
        val sort = repo.sort(Kind.LIVE)
        job = activity.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                repo.db.items(Kind.LIVE, c.id, c.favs, null, recentOnly = c.recents, sort = sort, hideLocked = hide && c.id == null)
            }
            if (dialog.isShowing) showChannels(found, c.name, position)
        }
    }

    private fun searchSoon() {
        job?.cancel()
        val query = search.text.toString().trim()
        if (query.length < 2) {
            if (channels != null && openCat < 0) showCategories(0)
            return
        }
        val hide = repo.hideLocked
        job = activity.lifecycleScope.launch {
            delay(250)      // wait for a pause in the typing
            val found = withContext(Dispatchers.IO) { repo.db.search(Kind.LIVE, query, SEARCH_LIMIT, hide) }
            if (dialog.isShowing) showChannels(found, "Search results", -1)
        }
    }

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView? = v.findViewById(R.id.count)
        val lock: View? = v.findViewById(R.id.lock)
        val num: TextView? = v.findViewById(R.id.num)
        val icon: ImageView? = v.findViewById(R.id.icon)
        val initials: TextView? = v.findViewById(R.id.initials)
        val star: View? = v.findViewById(R.id.star)
    }

    private inner class Rows : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = channels?.size ?: cats.size
        override fun getItemViewType(position: Int) = if (channels == null) CATEGORY else CHANNEL

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val layout = if (viewType == CATEGORY) R.layout.row_category else R.layout.row_channel
            val h = Holder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
            h.itemView.setOnClickListener { open(h.bindingAdapterPosition) }
            return h
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val found = channels
            if (found == null) {
                val c = cats[position]
                h.name.text = c.name
                h.lock?.visibility = if (c.locked) View.VISIBLE else View.GONE
                h.count?.text = if (c.locked && repo.hideLocked) "" else "%,d".format(c.count)
                return
            }
            val item = found[position]
            h.name.text = item.name
            h.num?.text = if (item.num > 0) item.num.toString() else ""
            h.star?.visibility = if (item.fav) View.VISIBLE else View.INVISIBLE
            h.initials?.text = initials(item.name)
            val icon = h.icon ?: return
            if (item.icon.isEmpty()) {
                icon.dispose()
                icon.setImageDrawable(null)
            } else {
                icon.load(item.icon) { listener(onSuccess = { _, _ -> if (h.bindingAdapterPosition == position) h.initials?.text = "" }) }
            }
        }

        override fun onViewRecycled(h: Holder) {
            h.icon?.dispose()
        }
    }

    private companion object {
        const val CATEGORY = 0
        const val CHANNEL = 1
        const val SEARCH_LIMIT = 200
    }
}
