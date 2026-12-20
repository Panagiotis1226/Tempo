package app.tempo.player.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/**
 * Local copy of the catalogue. The app always reads from here, so screens open instantly
 * and scrolling never waits on the network.
 */
class Db(context: Context, name: String? = "catalogue.db") : SQLiteOpenHelper(context, name, null, 5) {

    init {
        setWriteAheadLoggingEnabled(true)   // lists stay readable while a refresh is writing
    }

    override fun onConfigure(db: SQLiteDatabase) {
        // Everything here can be fetched again, so a write need not wait for the storage to
        // confirm every batch. On the slow flash of a TV stick that wait is most of an import.
        runCatching { db.execSQL("PRAGMA synchronous=NORMAL") }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE category(kind INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, pos INTEGER NOT NULL, PRIMARY KEY(kind, id))")
        db.execSQL(
            "CREATE TABLE item(kind INTEGER NOT NULL, id INTEGER NOT NULL, pos INTEGER NOT NULL, num INTEGER NOT NULL, " +
                "name TEXT NOT NULL, icon TEXT NOT NULL, cat TEXT NOT NULL, ext TEXT NOT NULL, rating TEXT NOT NULL, " +
                "archive INTEGER NOT NULL DEFAULT 0, added INTEGER NOT NULL DEFAULT 0, " +
                "PRIMARY KEY(kind, id)) WITHOUT ROWID"
        )
        db.execSQL("CREATE INDEX item_cat ON item(kind, cat, pos)")
        db.execSQL("CREATE INDEX item_pos ON item(kind, pos)")
        db.execSQL("CREATE TABLE fav(kind INTEGER NOT NULL, id INTEGER NOT NULL, PRIMARY KEY(kind, id)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE progress(key TEXT PRIMARY KEY, pos INTEGER NOT NULL, dur INTEGER NOT NULL, at INTEGER NOT NULL)")
        createV2(db)
        createV3(db)
        createV4(db)
        createV5(db)
    }

    /** Version 5 remembers, for each series, the episode that was played last, so it can be picked up again without hunting for it. */
    private fun createV5(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE last_episode(series INTEGER PRIMARY KEY, episode TEXT NOT NULL, label TEXT NOT NULL, " +
                "done INTEGER NOT NULL DEFAULT 0, at INTEGER NOT NULL)"
        )
    }

    /**
     * Version 4 is about never counting or rewriting the big table while someone waits:
     *  - `tally` holds how many items each category has, worked out once per import, so totals
     *    and category lists come from a few hundred small rows instead of every item;
     *  - `slot` says under which value of item.kind the current list of each kind is stored. A
     *    refresh writes the new list under the other value and then flips this one row, where it
     *    used to rewrite every row it had just written;
     *  - `item_arch` lists only channels with catch-up.
     */
    private fun createV4(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE slot(kind INTEGER PRIMARY KEY, slot INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE tally(kind INTEGER NOT NULL, cat TEXT NOT NULL, n INTEGER NOT NULL, arch INTEGER NOT NULL, PRIMARY KEY(kind, cat)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX item_arch ON item(kind, pos) WHERE archive>0")
    }

    private fun createV3(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE hidden(kind INTEGER NOT NULL, cat TEXT NOT NULL, PRIMARY KEY(kind, cat)) WITHOUT ROWID")
    }

    private fun createV2(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE recent(kind INTEGER NOT NULL, id INTEGER NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(kind, id)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE lock(kind INTEGER NOT NULL, cat TEXT NOT NULL, PRIMARY KEY(kind, cat)) WITHOUT ROWID")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE item ADD COLUMN archive INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE item ADD COLUMN added INTEGER NOT NULL DEFAULT 0")
            createV2(db)
        }
        if (oldVersion < 3) createV3(db)
        if (oldVersion < 4) {
            createV4(db)
            db.execSQL("DELETE FROM item WHERE kind>=$STAGING")     // what an interrupted refresh left behind
            for (kind in 0..2) rebuildTally(db, kind, kind)
        }
        if (oldVersion < 5) createV5(db)
    }

    private fun rebuildTally(db: SQLiteDatabase, kind: Int, slot: Int) {
        db.execSQL("DELETE FROM tally WHERE kind=$kind")
        db.execSQL("INSERT INTO tally(kind, cat, n, arch) SELECT $kind, cat, COUNT(*), 0 FROM item INDEXED BY item_cat WHERE kind=$slot GROUP BY cat")
        if (kind != Kind.LIVE) return
        val archived = ArrayList<Pair<String, Int>>()
        db.rawQuery("SELECT cat, COUNT(*) FROM item INDEXED BY item_arch WHERE kind=$slot AND archive>0 GROUP BY cat", null).use { c ->
            while (c.moveToNext()) archived.add(c.getString(0) to c.getInt(1))
        }
        for ((cat, n) in archived) db.execSQL("UPDATE tally SET arch=? WHERE kind=$kind AND cat=?", arrayOf<Any>(n, cat))
    }

    // ------------------------------------------------------------------ where each list lives
    private val slots = java.util.concurrent.atomic.AtomicIntegerArray(intArrayOf(-1, -1, -1))

    /** The value of item.kind the current list of [kind] is stored under. */
    private fun slot(kind: Int): Int {
        val known = slots.get(kind)
        if (known >= 0) return known
        synchronized(slots) {
            if (slots.get(kind) < 0) {
                val found = intArrayOf(0, 1, 2)
                readableDatabase.rawQuery("SELECT kind, slot FROM slot", null).use { c ->
                    while (c.moveToNext()) if (c.getInt(0) in 0..2) found[c.getInt(0)] = c.getInt(1)
                }
                for (k in 0..2) slots.set(k, found[k])
            }
        }
        return slots.get(kind)
    }

    /** Removes one slot's rows a few thousand at a time, so other writes get a turn in between. */
    private fun purge(slot: Int) {
        val delete = writableDatabase.compileStatement(
            "DELETE FROM item WHERE kind=$slot AND id IN (SELECT id FROM item WHERE kind=$slot LIMIT $PURGE_CHUNK)"
        )
        try {
            while (delete.executeUpdateDelete() > 0) Thread.yield()
        } finally {
            delete.close()
        }
    }

    // ------------------------------------------------------------------ import
    /**
     * Writes a fresh list for one kind. Rows land in the slot that is not in use, in short
     * batches; [commit] then makes that slot the current one, which is a one-row change however
     * long the list is, and the old rows are cleared away afterwards. Until [commit] the old
     * list stays visible.
     */
    inner class Importer internal constructor(private val kind: Int) {
        private val current = slot(kind)
        private val staging = if (current == kind) kind + STAGING else kind
        private val db = writableDatabase
        private val insert: SQLiteStatement = db.compileStatement(
            "INSERT OR REPLACE INTO item(kind, id, pos, num, name, icon, cat, ext, rating, archive, added) VALUES(?,?,?,?,?,?,?,?,?,?,?)"
        )
        private var pos = 0
        private var inBatch = 0

        /** Rows written so far. */
        val size: Int get() = pos

        init {
            purge(staging)
        }

        fun add(id: Int, num: Int, name: String, icon: String, cat: String, ext: String, rating: String, archive: Int = 0, added: Long = 0) {
            if (inBatch == 0) db.beginTransactionNonExclusive()
            insert.bindLong(1, staging.toLong())
            insert.bindLong(2, id.toLong())
            insert.bindLong(3, pos.toLong())
            insert.bindLong(4, num.toLong())
            insert.bindString(5, name)
            insert.bindString(6, icon)
            insert.bindString(7, cat)
            insert.bindString(8, ext)
            insert.bindString(9, rating)
            insert.bindLong(10, archive.toLong())
            insert.bindLong(11, added)
            insert.executeInsert()
            pos++
            if (++inBatch >= BATCH) flush()
        }

        private fun flush() {
            if (inBatch > 0) {
                db.setTransactionSuccessful()
                db.endTransaction()
                inBatch = 0
            }
        }

        fun commit(categories: List<Pair<String, String>>): Int {
            flush()
            insert.close()
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("INSERT OR REPLACE INTO slot(kind, slot) VALUES($kind, $staging)")
                rebuildTally(db, kind, staging)
                db.delete("category", "kind=?", arrayOf(kind.toString()))
                val c = db.compileStatement("INSERT OR REPLACE INTO category(kind, id, name, pos) VALUES(?,?,?,?)")
                categories.forEachIndexed { i, (id, name) ->
                    c.bindLong(1, kind.toLong()); c.bindString(2, id); c.bindString(3, name); c.bindLong(4, i.toLong())
                    c.executeInsert()
                }
                c.close()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            slots.set(kind, staging)
            purge(current)
            return pos
        }

        fun abort() {
            if (inBatch > 0) {
                db.endTransaction()
                inBatch = 0
            }
            insert.close()
            purge(staging)
        }
    }

    fun importer(kind: Int) = Importer(kind)

    // ------------------------------------------------------------------ reads
    private fun scalar(sql: String): Int = readableDatabase.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    // Written without a reference to the outer row, so SQLite works each list out once per query
    // and not once per item.
    private fun notHidden(kind: Int, column: String = "i.cat") = " AND $column NOT IN (SELECT cat FROM hidden WHERE kind=$kind)"
    private fun notLocked(kind: Int, column: String = "i.cat") = " AND $column NOT IN (SELECT cat FROM lock WHERE kind=$kind)"

    /** Every row of the list in use, hidden and locked categories included. */
    fun stored(kind: Int): Int = scalar("SELECT COUNT(*) FROM item WHERE kind=${slot(kind)}")

    fun count(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COALESCE(SUM(n), 0) FROM tally WHERE kind=$kind" + notHidden(kind, "cat") + (if (hideLocked) notLocked(kind, "cat") else ""))

    // Favourites and recently watched are short lists: start from them and look each item up,
    // never the other way round.
    fun favCount(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM fav f CROSS JOIN item i ON i.kind=${slot(kind)} AND i.id=f.id WHERE f.kind=$kind" + (if (hideLocked) notLocked(kind) else ""))

    fun recentCount(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM recent r CROSS JOIN item i ON i.kind=${slot(kind)} AND i.id=r.id WHERE r.kind=$kind" + (if (hideLocked) notLocked(kind) else ""))

    /** Channels the panel keeps a replay archive for. */
    fun archiveCount(hideLocked: Boolean = false): Int = scalar(
        "SELECT COALESCE(SUM(arch), 0) FROM tally WHERE kind=${Kind.LIVE}" + notHidden(Kind.LIVE, "cat") +
            (if (hideLocked) notLocked(Kind.LIVE, "cat") else "")
    )

    /** @param includeHidden also list the categories the user chose to hide */
    fun categories(kind: Int, includeHidden: Boolean = false): List<Category> {
        val out = ArrayList<Category>()
        readableDatabase.rawQuery(
            "SELECT c.id, c.name, COALESCE(t.n, 0) FROM category c LEFT JOIN tally t ON t.kind=$kind AND t.cat=c.id WHERE c.kind=$kind" +
                (if (includeHidden) "" else notHidden(kind, "c.id")) + " ORDER BY c.pos", null
        ).use { c ->
            while (c.moveToNext()) {
                val n = c.getInt(2)
                if (n > 0) out.add(Category(c.getString(0), c.getString(1), n))
            }
        }
        return out
    }

    /**
     * @param cat category id, or null for every category
     * @param favOnly restrict to favourites
     * @param query substring to match against the name, or null
     * @param limit maximum rows, or -1 for all
     * @param recentOnly only what was watched lately, newest first
     * @param archiveOnly only channels with catch-up
     * @param sort one of the SORT_ constants
     * @param hideLocked leave out everything in a locked category
     *
     * Hidden categories are left out unless one is asked for by id. Favourites and recently
     * watched always show: the user picked those by hand.
     */
    fun items(
        kind: Int, cat: String?, favOnly: Boolean, query: String?, limit: Int = -1, offset: Int = 0,
        recentOnly: Boolean = false, archiveOnly: Boolean = false, sort: Int = SORT_DEFAULT, hideLocked: Boolean = false,
    ): List<Item> {
        val slot = slot(kind)
        val fav = "fav f ON f.kind=$kind AND f.id=i.id"
        val sql = StringBuilder("SELECT $COLUMNS FROM ")
        when {
            // Short lists the user made: start from them and look each item up.
            recentOnly -> sql.append("recent r CROSS JOIN item i ON i.kind=$slot AND i.id=r.id ${if (favOnly) "JOIN" else "LEFT JOIN"} $fav WHERE r.kind=$kind")
            favOnly -> sql.append("fav f CROSS JOIN item i ON i.kind=$slot AND i.id=f.id WHERE f.kind=$kind")
            else -> {
                // Say which index walks the list, so a long one comes out in order without being
                // sorted first. A search is left to SQLite: it has to read every name anyway.
                val index = when {
                    !query.isNullOrBlank() -> ""
                    cat != null -> " INDEXED BY item_cat"
                    archiveOnly -> " INDEXED BY item_arch"
                    sort == SORT_DEFAULT -> " INDEXED BY item_pos"
                    else -> ""
                }
                sql.append("item i$index LEFT JOIN $fav WHERE i.kind=$slot")
            }
        }
        val args = ArrayList<String>()
        if (cat != null) {
            sql.append(" AND i.cat=?"); args.add(cat)
        }
        if (archiveOnly) sql.append(" AND i.archive>0")
        if (cat == null && !favOnly && !recentOnly) sql.append(notHidden(kind))
        if (hideLocked) sql.append(notLocked(kind))
        if (!query.isNullOrBlank()) sql.append(match(query, args))
        sql.append(
            when {
                recentOnly -> " ORDER BY r.at DESC"
                sort == SORT_AZ -> " ORDER BY i.name COLLATE NOCASE, i.pos"
                sort == SORT_ZA -> " ORDER BY i.name COLLATE NOCASE DESC, i.pos"
                sort == SORT_NEWEST -> " ORDER BY i.added DESC, i.pos"
                else -> " ORDER BY i.pos"
            }
        )
        sql.append(" LIMIT ").append(limit).append(" OFFSET ").append(offset)
        val out = ArrayList<Item>(if (limit > 0) limit else 256)
        readableDatabase.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
            while (c.moveToNext()) out.add(read(kind, c))
        }
        return out
    }

    private fun escape(word: String) = word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * The WHERE part for a typed search: every word has to be somewhere in the name, in any order.
     * SQLite only ignores case for plain Latin letters, so each word is also tried in lower case,
     * upper case and with a capital first letter; that covers Greek, Cyrillic and accented names.
     */
    private fun match(query: String, args: MutableList<String>): String {
        val sql = StringBuilder()
        for (word in query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(6)) {
            val forms = linkedSetOf(word, word.lowercase(), word.uppercase(), word.lowercase().replaceFirstChar { it.uppercase() })
            sql.append(" AND (").append(forms.joinToString(" OR ") { "i.name LIKE ? ESCAPE '\\'" }).append(")")
            forms.mapTo(args) { "%" + escape(it) + "%" }
        }
        return sql.toString()
    }

    /**
     * Search across a whole section, for the search screen: hidden categories are left out, names
     * that start with what was typed come first, then names with a word that starts with it.
     */
    fun search(kind: Int, query: String, limit: Int, hideLocked: Boolean = false): List<Item> {
        val args = ArrayList<String>()
        val where = match(query, args)
        if (where.isEmpty()) return emptyList()
        val typed = escape(query.trim())
        args.add("$typed%")
        args.add("% $typed%")
        val out = ArrayList<Item>()
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=$kind AND f.id=i.id WHERE i.kind=${slot(kind)}" +
                notHidden(kind) + (if (hideLocked) notLocked(kind) else "") + where +
                " ORDER BY CASE WHEN i.name LIKE ? ESCAPE '\\' THEN 0 WHEN i.name LIKE ? ESCAPE '\\' THEN 1 ELSE 2 END, i.pos LIMIT " + limit,
            args.toTypedArray()
        ).use { c -> while (c.moveToNext()) out.add(read(kind, c)) }
        return out
    }

    /** How many names in a section [search] would find without its limit. */
    fun searchCount(kind: Int, query: String, hideLocked: Boolean = false): Int {
        val args = ArrayList<String>()
        val where = match(query, args)
        if (where.isEmpty()) return 0
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM item i WHERE i.kind=${slot(kind)}" + notHidden(kind) + (if (hideLocked) notLocked(kind) else "") + where, args.toTypedArray()
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** @param hideLocked leave out an item whose category is locked */
    fun item(kind: Int, id: Int, hideLocked: Boolean = false): Item? =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=$kind AND f.id=i.id WHERE i.kind=${slot(kind)} AND i.id=?" +
                (if (hideLocked) notLocked(kind) else ""),
            arrayOf(id.toString())
        ).use { c -> if (c.moveToFirst()) read(kind, c) else null }

    /** The channel with this number, for typing a number on the remote. */
    fun itemByNum(kind: Int, num: Int, hideLocked: Boolean = false): Item? =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=$kind AND f.id=i.id WHERE i.kind=${slot(kind)} AND i.num=?" +
                notHidden(kind) + (if (hideLocked) notLocked(kind) else "") + " ORDER BY i.pos LIMIT 1",
            arrayOf(num.toString())
        ).use { c -> if (c.moveToFirst()) read(kind, c) else null }

    private fun read(kind: Int, c: android.database.Cursor) =
        Item(kind, c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6) != 0, c.getInt(7))

    /** Movies that were started and not finished, most recent first, each with the percentage watched. */
    fun inProgress(limit: Int, hideLocked: Boolean = false): List<Pair<Item, Int>> {
        val out = ArrayList<Pair<Item, Int>>()
        readableDatabase.rawQuery(
            // From the handful of resume positions to their movies by id. Matching the other way,
            // building a key from every movie, read the whole movie list each time Home opened.
            "SELECT $COLUMNS, p.pos, p.dur FROM progress p CROSS JOIN item i ON i.kind=${slot(Kind.MOVIE)} AND i.id=CAST(substr(p.key, 2) AS INTEGER) " +
                "LEFT JOIN fav f ON f.kind=${Kind.MOVIE} AND f.id=i.id WHERE p.key LIKE 'm%' AND p.pos>10000" + (if (hideLocked) notLocked(Kind.MOVIE) else "") +
                " ORDER BY p.at DESC LIMIT $limit", null
        ).use { c ->
            while (c.moveToNext()) {
                val dur = c.getLong(9)
                out.add(read(Kind.MOVIE, c) to if (dur > 0) (c.getLong(8) * 100 / dur).toInt().coerceIn(1, 99) else 0)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ recently watched
    fun touchRecent(kind: Int, id: Int) {
        val db = writableDatabase
        db.execSQL("INSERT OR REPLACE INTO recent(kind, id, at) VALUES(?,?,?)", arrayOf<Any>(kind, id, System.currentTimeMillis()))
        db.execSQL(
            "DELETE FROM recent WHERE kind=? AND id NOT IN (SELECT id FROM recent WHERE kind=? ORDER BY at DESC LIMIT $RECENT_MAX)",
            arrayOf<Any>(kind, kind)
        )
    }

    /** Takes one channel, movie or series out of "recently watched". */
    fun removeRecent(kind: Int, id: Int) {
        writableDatabase.delete("recent", "kind=? AND id=?", arrayOf(kind.toString(), id.toString()))
    }

    fun clearRecent(kind: Int) {
        writableDatabase.delete("recent", "kind=?", arrayOf(kind.toString()))
    }

    // ------------------------------------------------------------------ parental lock
    fun lockedCategories(kind: Int): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT cat FROM lock WHERE kind=?", arrayOf(kind.toString())).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun setLocked(kind: Int, cat: String, on: Boolean) {
        if (on) writableDatabase.execSQL("INSERT OR IGNORE INTO lock(kind, cat) VALUES(?,?)", arrayOf<Any>(kind, cat))
        else writableDatabase.delete("lock", "kind=? AND cat=?", arrayOf(kind.toString(), cat))
    }

    // ------------------------------------------------------------------ hidden categories
    fun hiddenCategories(kind: Int): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT cat FROM hidden WHERE kind=?", arrayOf(kind.toString())).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    /** How many of the categories the panel currently lists are hidden. */
    fun hiddenCount(kind: Int): Int =
        scalar("SELECT COUNT(*) FROM hidden h JOIN category c ON c.kind=h.kind AND c.id=h.cat WHERE h.kind=$kind")

    fun setHidden(kind: Int, cat: String, on: Boolean) {
        if (on) writableDatabase.execSQL("INSERT OR IGNORE INTO hidden(kind, cat) VALUES(?,?)", arrayOf<Any>(kind, cat))
        else writableDatabase.delete("hidden", "kind=? AND cat=?", arrayOf(kind.toString(), cat))
    }

    /** Replaces the whole hidden set for one kind. */
    fun setHiddenAll(kind: Int, cats: Collection<String>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.delete("hidden", "kind=?", arrayOf(kind.toString()))
            for (c in cats) db.execSQL("INSERT OR IGNORE INTO hidden(kind, cat) VALUES(?,?)", arrayOf<Any>(kind, c))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ------------------------------------------------------------------ favourites and resume
    fun setFav(kind: Int, id: Int, on: Boolean) {
        if (on) writableDatabase.execSQL("INSERT OR IGNORE INTO fav(kind, id) VALUES(?,?)", arrayOf<Any>(kind, id))
        else writableDatabase.delete("fav", "kind=? AND id=?", arrayOf(kind.toString(), id.toString()))
    }

    /** Many at once, in one transaction, so a long selection is one quick write. */
    fun setFavs(kind: Int, ids: Collection<Int>, on: Boolean) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (id in ids) {
                if (on) db.execSQL("INSERT OR IGNORE INTO fav(kind, id) VALUES(?,?)", arrayOf<Any>(kind, id))
                else db.delete("fav", "kind=? AND id=?", arrayOf(kind.toString(), id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** @return position and duration in milliseconds, or null */
    fun progress(key: String): Pair<Long, Long>? =
        readableDatabase.rawQuery("SELECT pos, dur FROM progress WHERE key=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
        }

    fun saveProgress(key: String, pos: Long, dur: Long) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO progress(key, pos, dur, at) VALUES(?,?,?,?)",
            arrayOf<Any>(key, pos, dur, System.currentTimeMillis())
        )
    }

    fun clearProgress(key: String) {
        writableDatabase.delete("progress", "key=?", arrayOf(key))
    }

    // ------------------------------------------------------------------ the episode a series was left on
    /** @param label how the episode is shown, e.g. "S2 E5  ·  The Return" */
    fun setLastEpisode(series: Int, episode: String, label: String) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO last_episode(series, episode, label, done, at) VALUES(?,?,?,0,?)",
            arrayOf<Any>(series, episode, label, System.currentTimeMillis())
        )
    }

    /**
     * The episode was watched to the end: the one after it is where to carry on.
     * @param wasLast there was no episode after it at the time
     */
    fun markEpisodeDone(series: Int, episode: String, wasLast: Boolean = false) {
        writableDatabase.execSQL(
            "UPDATE last_episode SET done=? WHERE series=? AND episode=?", arrayOf<Any>(if (wasLast) 2 else 1, series, episode)
        )
    }

    fun lastEpisode(series: Int): LastEpisode? =
        readableDatabase.rawQuery("SELECT episode, label, done FROM last_episode WHERE series=?", arrayOf(series.toString())).use {
            if (it.moveToFirst()) LastEpisode(it.getString(0), it.getString(1), it.getInt(2) != 0, it.getInt(2) == 2) else null
        }

    fun clearAll() {
        val db = writableDatabase
        for (t in arrayOf("item", "category", "fav", "progress", "recent", "lock", "hidden", "tally", "slot", "last_episode")) db.delete(t, null, null)
        for (k in 0..2) slots.set(k, k)
    }

    companion object {
        const val SORT_DEFAULT = 0
        const val SORT_AZ = 1
        const val SORT_ZA = 2
        const val SORT_NEWEST = 3
        private const val STAGING = 10
        private const val BATCH = 2000
        private const val RECENT_MAX = 60
        private const val PURGE_CHUNK = 4000
        private const val COLUMNS = "i.id, i.num, i.name, i.icon, i.ext, i.rating, f.id IS NOT NULL, i.archive"
    }
}
