package app.tempo.player.ui

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import app.tempo.player.R
import app.tempo.player.data.Category
import app.tempo.player.data.Epg
import app.tempo.player.data.Kind
import app.tempo.player.repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

fun Activity.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

/**
 * One line of a side-panel menu.
 * @param remove when given, the line ends in an ✕ button of its own (reached with RIGHT) that runs this
 */
class Option(val label: String, val icon: Int = 0, val checked: Boolean = false, val remove: (() -> Unit)? = null, val action: () -> Unit)

/**
 * A menu that slides in from the right edge, leaving the screen behind it visible.
 * Used for every choice the app asks for, so they all look and behave the same.
 */
fun Activity.panel(title: String, options: List<Option>, message: String? = null): Dialog {
    val dialog = Dialog(this, R.style.PanelDialog)
    val root = layoutInflater.inflate(R.layout.panel_menu, null)
    root.findViewById<TextView>(R.id.title).text = title
    if (message != null) root.findViewById<TextView>(R.id.message).apply { text = message; visibility = View.VISIBLE }
    val box = root.findViewById<LinearLayout>(R.id.options)
    val anyIcon = options.any { it.icon != 0 }
    for (o in options) {
        val row = layoutInflater.inflate(R.layout.row_menu, box, false)
        row.findViewById<TextView>(R.id.name).text = o.label
        // When only some rows have an icon the others keep the gap, so every label starts at the same place.
        row.findViewById<ImageView>(R.id.icon).apply {
            if (o.icon != 0) setImageResource(o.icon)
            visibility = if (o.icon != 0) View.VISIBLE else if (anyIcon) View.INVISIBLE else View.GONE
        }
        if (o.checked) row.findViewById<View>(R.id.check).visibility = View.VISIBLE
        row.setOnClickListener {
            dialog.dismiss()
            o.action()
        }
        val remove = o.remove
        if (remove == null) box.addView(row) else {
            // The row and, beside it, a small button that takes the item away.
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            line.addView(row, LinearLayout.LayoutParams(0, row.layoutParams.height, 1f))
            val x = layoutInflater.inflate(R.layout.button_remove, line, false)
            x.contentDescription = "Remove ${o.label}"
            x.setOnClickListener {
                dialog.dismiss()
                remove()
            }
            line.addView(x)
            box.addView(line)
        }
    }
    dialog.setContentView(root)
    dialog.window?.apply {
        setGravity(Gravity.END)
        setLayout((380 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
    }
    dialog.show()
    (box.getChildAt(options.indexOfFirst { it.checked }.coerceAtLeast(0)))?.requestFocus()
    return dialog
}

/**
 * A side panel for ticking which categories of one section are shown. Nothing is saved until the
 * panel closes; [onChanged] then runs if the choice is different from before.
 */
fun ComponentActivity.chooseCategories(kind: Int, onChanged: () -> Unit) {
    val dialog = Dialog(this, R.style.PanelDialog)
    val root = layoutInflater.inflate(R.layout.panel_categories, null)
    val section = when (kind) {
        Kind.LIVE -> getString(R.string.live)
        Kind.MOVIE -> getString(R.string.movies)
        else -> getString(R.string.series)
    }
    root.findViewById<TextView>(R.id.title).text = "$section categories"
    val list = root.findViewById<VerticalGridView>(R.id.list)
    val summary = root.findViewById<TextView>(R.id.summary)
    val search = root.findViewById<EditText>(R.id.search)
    val showAll = root.findViewById<TextView>(R.id.showAll)
    val hideAll = root.findViewById<TextView>(R.id.hideAll)
    var cats: List<Category> = emptyList()
    var listed: List<Category> = emptyList()        // what the search leaves of them
    val hidden = HashSet<String>()
    var before: Set<String> = emptySet()

    fun renderSummary() {
        val shown = cats.count { it.id !in hidden }
        summary.text = when {
            listed.size != cats.size -> if (listed.isEmpty()) "Nothing found" else "${listed.size} found"
            shown == cats.size -> "All ${cats.size} shown"
            else -> "$shown of ${cats.size} shown"
        }
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
        val check: View = v.findViewById(R.id.check)
    }

    fun paint(h: Holder, shown: Boolean) {
        h.check.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        h.name.alpha = if (shown) 1f else 0.5f
    }

    val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = listed.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val h = Holder(layoutInflater.inflate(R.layout.row_pick, parent, false))
            h.itemView.setOnClickListener {
                val c = listed.getOrNull(h.bindingAdapterPosition) ?: return@setOnClickListener
                if (!hidden.remove(c.id)) hidden.add(c.id)
                paint(h, c.id !in hidden)
                renderSummary()
            }
            return h
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val c = listed[position]
            holder.name.text = c.name
            holder.count.text = c.count.toString()
            paint(holder, c.id !in hidden)
        }
    }
    list.setNumColumns(1)
    list.setColumnWidth(0)
    list.itemAnimator = null
    list.adapter = adapter
    // With a search typed, the list and both buttons deal only with what was found, so
    // "every sports category" is one search and one press.
    fun filter() {
        val query = search.text.toString().trim()
        listed = if (query.isEmpty()) cats else cats.filter { it.name.contains(query, ignoreCase = true) }
        showAll.text = if (query.isEmpty()) "Show all" else "Show these"
        hideAll.text = if (query.isEmpty()) "Hide all" else "Hide these"
        adapter.notifyDataSetChanged()
        renderSummary()
    }
    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = filter()
    })
    search.setOnEditorActionListener { v, _, _ ->
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
        if (listed.isNotEmpty()) list.requestFocus()        // straight to the results once typing is done
        true
    }
    showAll.setOnClickListener {
        listed.forEach { hidden.remove(it.id) }
        adapter.notifyDataSetChanged()
        renderSummary()
    }
    hideAll.setOnClickListener {
        listed.mapTo(hidden) { it.id }
        adapter.notifyDataSetChanged()
        renderSummary()
    }
    dialog.setContentView(root)
    dialog.window?.apply {
        setGravity(Gravity.END)
        setLayout((380 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
    }
    // The keyboard stays away until the search box is chosen; otherwise it would cover the list
    // every time the panel opens.
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.setOnDismissListener {
        if (hidden == before) return@setOnDismissListener
        val save = hidden.toList()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.db.setHiddenAll(kind, save) }
            onChanged()
        }
    }
    dialog.show()
    lifecycleScope.launch {
        val db = repo.db
        val (all, was) = withContext(Dispatchers.IO) { db.categories(kind, includeHidden = true) to db.hiddenCategories(kind) }
        cats = all
        // Only what the provider still lists is kept, so the saved set cannot grow without end.
        was.filterTo(hidden) { id -> all.any { it.id == id } }
        before = HashSet(hidden)
        filter()
        list.requestFocus()
    }
}

/**
 * Asks for a line of text in the side panel. [onText] gets what was typed, trimmed; it is not
 * called for an empty answer unless [allowEmpty].
 */
fun Activity.askText(
    title: String, hint: String, initial: String = "", message: String? = null,
    inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
    allowEmpty: Boolean = false, onText: (String) -> Unit,
) {
    lateinit var field: EditText
    lateinit var dialog: Dialog
    fun submit() {
        val text = field.text.toString().trim()
        dialog.dismiss()
        if (text.isNotEmpty() || allowEmpty) onText(text)
    }
    dialog = panel(title, listOf(Option("Confirm", R.drawable.ic_check) { submit() }, Option("Cancel") {}), message)
    field = dialog.findViewById<EditText>(R.id.field).apply {
        visibility = View.VISIBLE
        this.inputType = inputType
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        this.hint = hint
        (this as? TextField)?.fieldName = title
        setText(initial)
        setSelection(text.length)
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                submit(); true
            } else false
        }
    }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    field.requestFocus()
}

/** Asks for a numeric PIN in the side panel. [onPin] gets whatever was typed, never empty. */
fun Activity.askPin(title: String, onPin: (String) -> Unit) =
    askText(title, "PIN", inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, onText = onPin)

/** Runs [then] straight away when nothing is locked, otherwise after the right PIN. */
fun Activity.withPin(then: () -> Unit) {
    if (!repo.hideLocked) {
        then(); return
    }
    askPin("Enter the parental PIN") { pin ->
        if (repo.checkPin(pin)) {
            repo.unlocked = true
            then()
        } else toast("Wrong PIN")
    }
}

/** Cards grow slightly and rise above their neighbours while they hold the highlight. */
fun View.liftOnFocus(scale: Float = 1.05f) {
    val rise = 10 * resources.displayMetrics.density
    setOnFocusChangeListener { v, has ->
        v.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f)
            .translationZ(if (has) rise else 0f).setDuration(130).start()
    }
}

/** Turns a panel's "01:30:00" into "1h 30m"; anything else is shown as it came. */
fun runtime(raw: String): String {
    val p = raw.trim().split(':').map { it.toIntOrNull() ?: return raw.trim() }
    val (h, m) = when (p.size) {
        3 -> p[0] to p[1]
        2 -> 0 to p[0]
        else -> return raw.trim()
    }
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        m > 0 -> "${m}m"
        else -> ""
    }
}

/** Up to two letters to stand in for a missing channel logo. */
fun initials(name: String): String {
    val words = name.split(' ', '-', '_', '.', ':', '|').filter { w -> w.any { it.isLetterOrDigit() } }
    val letters = when {
        words.isEmpty() -> ""
        words.size == 1 -> words[0].filter { it.isLetterOrDigit() }.take(2)
        else -> "" + words[0].first { it.isLetterOrDigit() } + words[1].first { it.isLetterOrDigit() }
    }
    return letters.uppercase()
}

/**
 * Fills [box] with one line per programme, start time first. Lines already there are reused.
 * @param wideTimes leave room for "10:30 PM" rather than "22:30"
 */
fun fillProgrammes(box: LinearLayout, list: List<Epg>, clock: DateFormat, wideTimes: Boolean) {
    val context = box.context
    val dp = context.resources.displayMetrics.density
    while (box.childCount > list.size) box.removeViewAt(box.childCount - 1)
    for ((i, e) in list.withIndex()) {
        val row = box.getChildAt(i) as? LinearLayout ?: LinearLayout(context).also { row ->
            row.orientation = LinearLayout.HORIZONTAL
            row.setPadding(0, (5 * dp).toInt(), 0, 0)
            row.addView(TextView(context).apply {
                textSize = 14f
                setTextColor(context.getColor(R.color.text_dim))
            }, LinearLayout.LayoutParams(((if (wideTimes) 78 else 52) * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(TextView(context).apply {
                textSize = 14f
                setTextColor(context.getColor(R.color.text))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row)
        }
        (row.getChildAt(0) as TextView).text = clock.format(Date(e.start * 1000))
        (row.getChildAt(1) as TextView).text = e.title
    }
}

/** Closing the app for real: every screen gone, nothing left running, no stream left open. */
object Exit {
    /** Replaced in tests, which must not lose the process they run in. */
    var endProcess: () -> Unit = { Process.killProcess(Process.myPid()) }

    private val handler = Handler(Looper.getMainLooper())
    private val end = Runnable { leaving = false; endProcess() }
    private var leaving = false

    fun now(activity: Activity) {
        leaving = true
        activity.finishAndRemoveTask()
        // The process goes once the screen has closed (see [closed]), or after this long if the system is slow to say so.
        handler.postDelayed(end, 2_500)
    }

    /** The first screen calls this when it has been taken down. */
    fun closed() {
        if (!leaving) return
        handler.removeCallbacks(end)
        handler.post(end)
    }
}

object Launch {
    /** Plays the current [Playlist] entry in the built-in player, or hands it to another app if the user chose that. */
    fun play(activity: Activity) {
        val e = Playlist.current()
        if (activity.repo.externalPlayer && external(activity, e.url, e.title)) return
        activity.startActivity(Intent(activity, PlayerActivity::class.java))
    }

    /** @return false when no other app can play video */
    fun external(activity: Activity, url: String, title: String): Boolean {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*")
            .putExtra("title", title).putExtra(Intent.EXTRA_TITLE, title)
        return try {
            activity.startActivity(Intent.createChooser(view, "Play with"))
            true
        } catch (e: ActivityNotFoundException) {
            activity.toast("No other video player is installed")
            false
        }
    }
}
