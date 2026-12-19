package app.tempo.player.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/**
 * Local copy of the catalogue. The app always reads from here, so screens open instantly
 * and scrolling never waits on the network.
 */
class Db(context: Context, name: String? = "catalogue.db") : SQLiteOpenHelper(context, name, null, 3) {

    init {
        setWriteAheadLoggingEnabled(true)   // lists stay readable while a refresh is writing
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
    }

    // ------------------------------------------------------------------ import
    /**
     * Writes a fresh list for one kind. Rows land under a staging kind in short batches,
     * so several downloads can interleave, then replace the live rows in one quick swap.
     * Until [commit] the old list stays visible.
     */
    inner class Importer internal constructor(private val kind: Int) {
        private val staging = kind + STAGING
        private val db = writableDatabase
        private val insert: SQLiteStatement = db.compileStatement(
            "INSERT OR REPLACE INTO item(kind, id, pos, num, name, icon, cat, ext, rating, archive, added) VALUES(?,?,?,?,?,?,?,?,?,?,?)"
        )
        private var pos = 0
        private var inBatch = 0

        init {
            db.delete("item", "kind=?", arrayOf(staging.toString()))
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
                db.delete("item", "kind=?", arrayOf(kind.toString()))
                db.execSQL("UPDATE item SET kind=? WHERE kind=?", arrayOf<Any>(kind, staging))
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
            return pos
        }

        fun abort() {
            if (inBatch > 0) {
                db.endTransaction()
                inBatch = 0
            }
            insert.close()
            db.delete("item", "kind=?", arrayOf(staging.toString()))
        }
    }

    fun importer(kind: Int) = Importer(kind)

    // ------------------------------------------------------------------ reads
    private fun scalar(sql: String, vararg args: Any): Int =
        readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun count(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM item i WHERE i.kind=?" + NOT_HIDDEN + (if (hideLocked) NOT_LOCKED else ""), kind)

    fun favCount(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM fav f JOIN item i ON i.kind=f.kind AND i.id=f.id WHERE f.kind=?" + (if (hideLocked) NOT_LOCKED else ""), kind)

    fun recentCount(kind: Int, hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM recent r JOIN item i ON i.kind=r.kind AND i.id=r.id WHERE r.kind=?" + (if (hideLocked) NOT_LOCKED else ""), kind)

    /** Channels the panel keeps a replay archive for. */
    fun archiveCount(hideLocked: Boolean = false): Int =
        scalar("SELECT COUNT(*) FROM item i WHERE i.kind=? AND i.archive>0" + NOT_HIDDEN + (if (hideLocked) NOT_LOCKED else ""), Kind.LIVE)

    /** @param includeHidden also list the categories the user chose to hide */
    fun categories(kind: Int, includeHidden: Boolean = false): List<Category> {
        val out = ArrayList<Category>()
        readableDatabase.rawQuery(
            "SELECT c.id, c.name, (SELECT COUNT(*) FROM item i WHERE i.kind=c.kind AND i.cat=c.id) " +
                "FROM category c WHERE c.kind=?" +
                (if (includeHidden) "" else " AND c.id NOT IN (SELECT cat FROM hidden WHERE kind=c.kind)") +
                " ORDER BY c.pos", arrayOf(kind.toString())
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
        val sql = StringBuilder(
            "SELECT $COLUMNS FROM item i " +
                (if (favOnly) "JOIN" else "LEFT JOIN") + " fav f ON f.kind=i.kind AND f.id=i.id" +
                (if (recentOnly) " JOIN recent r ON r.kind=i.kind AND r.id=i.id" else "") + " WHERE i.kind=?"
        )
        val args = ArrayList<String>()
        args.add(kind.toString())
        if (cat != null) {
            sql.append(" AND i.cat=?"); args.add(cat)
        }
        if (archiveOnly) sql.append(" AND i.archive>0")
        if (cat == null && !favOnly && !recentOnly) sql.append(NOT_HIDDEN)
        if (hideLocked) sql.append(NOT_LOCKED)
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
        args.add(kind.toString())
        val where = match(query, args)
        if (where.isEmpty()) return emptyList()
        val typed = escape(query.trim())
        args.add("$typed%")
        args.add("% $typed%")
        val out = ArrayList<Item>()
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=i.kind AND f.id=i.id WHERE i.kind=?" +
                NOT_HIDDEN + (if (hideLocked) NOT_LOCKED else "") + where +
                " ORDER BY CASE WHEN i.name LIKE ? ESCAPE '\\' THEN 0 WHEN i.name LIKE ? ESCAPE '\\' THEN 1 ELSE 2 END, i.pos LIMIT " + limit,
            args.toTypedArray()
        ).use { c -> while (c.moveToNext()) out.add(read(kind, c)) }
        return out
    }

    /** How many names in a section [search] would find without its limit. */
    fun searchCount(kind: Int, query: String, hideLocked: Boolean = false): Int {
        val args = ArrayList<String>()
        args.add(kind.toString())
        val where = match(query, args)
        if (where.isEmpty()) return 0
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM item i WHERE i.kind=?" + NOT_HIDDEN + (if (hideLocked) NOT_LOCKED else "") + where, args.toTypedArray()
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun item(kind: Int, id: Int): Item? =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=i.kind AND f.id=i.id WHERE i.kind=? AND i.id=?",
            arrayOf(kind.toString(), id.toString())
        ).use { c -> if (c.moveToFirst()) read(kind, c) else null }

    /** The channel with this number, for typing a number on the remote. */
    fun itemByNum(kind: Int, num: Int, hideLocked: Boolean = false): Item? =
        readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM item i LEFT JOIN fav f ON f.kind=i.kind AND f.id=i.id WHERE i.kind=? AND i.num=?" +
                NOT_HIDDEN + (if (hideLocked) NOT_LOCKED else "") + " ORDER BY i.pos LIMIT 1",
            arrayOf(kind.toString(), num.toString())
        ).use { c -> if (c.moveToFirst()) read(kind, c) else null }

    private fun read(kind: Int, c: android.database.Cursor) =
        Item(kind, c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6) != 0, c.getInt(7))

    /** Movies that were started and not finished, most recent first, each with the percentage watched. */
    fun inProgress(limit: Int, hideLocked: Boolean = false): List<Pair<Item, Int>> {
        val out = ArrayList<Pair<Item, Int>>()
        readableDatabase.rawQuery(
            "SELECT $COLUMNS, p.pos, p.dur FROM progress p JOIN item i ON i.kind=${Kind.MOVIE} AND p.key=('m'||i.id) " +
                "LEFT JOIN fav f ON f.kind=i.kind AND f.id=i.id WHERE p.pos>10000" + (if (hideLocked) NOT_LOCKED else "") +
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
        scalar("SELECT COUNT(*) FROM hidden h JOIN category c ON c.kind=h.kind AND c.id=h.cat WHERE h.kind=?", kind)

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

    fun clearAll() {
        val db = writableDatabase
        for (t in arrayOf("item", "category", "fav", "progress", "recent", "lock", "hidden")) db.delete(t, null, null)
    }

    companion object {
        const val SORT_DEFAULT = 0
        const val SORT_AZ = 1
        const val SORT_ZA = 2
        const val SORT_NEWEST = 3
        private const val STAGING = 10
        private const val BATCH = 1000
        private const val RECENT_MAX = 60
        private const val COLUMNS = "i.id, i.num, i.name, i.icon, i.ext, i.rating, f.id IS NOT NULL, i.archive"
        private const val NOT_HIDDEN = " AND i.cat NOT IN (SELECT cat FROM hidden WHERE kind=i.kind)"
        private const val NOT_LOCKED = " AND i.cat NOT IN (SELECT cat FROM lock WHERE kind=i.kind)"
    }
}
