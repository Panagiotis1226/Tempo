package app.tempo.player.ui

import app.tempo.player.data.Account
import app.tempo.player.data.Item
import app.tempo.player.data.PlayEntry
import app.tempo.player.data.XtreamApi

/**
 * What the player is working through: a channel list for zapping, or a season of episodes.
 * Entries are produced on demand so a 50,000-channel list is never copied.
 */
object Playlist {
    /** A list together with the place in it, so the player can come back to a channel later. */
    class State internal constructor(
        internal val size: Int,
        internal val index: Int,
        internal val provider: (Int) -> PlayEntry,
        internal val idAt: ((Int) -> Int)?,
        val streamId: Int,
        val owner: Int,
        internal val label: String,
        internal val tag: String,
    )

    var size = 0
        private set
    var index = 0
    private var provider: (Int) -> PlayEntry = { throw IndexOutOfBoundsException() }
    private var idAt: ((Int) -> Int)? = null

    /** What the list is, in words ("Sports"), for the heading of the channel list over the picture. Empty when unknown. */
    var label = ""
        private set

    /** Which list it is: [ALL], [FAVOURITES], [RECENT], [category] or empty for anything else (search results, say). */
    var tag = ""
        private set

    const val ALL = "all"
    const val FAVOURITES = "fav"
    const val RECENT = "recent"
    fun category(id: String) = "cat:$id"

    /** The channels watched most recently, newest first, for the "last channel" button. */
    private val watched = ArrayList<State>()

    /**
     * @param idAt a cheap way to read the stream id at a position, so a channel can be found
     *   in a long list without building every entry
     */
    fun set(size: Int, index: Int, idAt: ((Int) -> Int)? = null, label: String = "", tag: String = "", provider: (Int) -> PlayEntry) {
        this.label = label
        this.tag = tag
        this.size = size
        this.index = index.coerceIn(0, (size - 1).coerceAtLeast(0))
        this.provider = provider
        this.idAt = idAt
    }

    fun single(entry: PlayEntry) = set(1, 0) { entry }

    /** A list of live channels, in the order given. */
    fun channels(account: Account, format: String, list: List<Item>, index: Int, label: String = "", tag: String = "") {
        set(list.size, index, idAt = { list[it].id }, label = label, tag = tag) { i ->
            val it = list[i]
            PlayEntry("l${it.id}", it.name, "", XtreamApi.liveUrl(account, it.id, format), it.icon, true, it.id, it.num)
        }
    }

    fun current(): PlayEntry = provider(index)

    fun entry(i: Int): PlayEntry = provider(i)

    /** Position of a stream in the list, or -1. */
    fun indexOf(streamId: Int): Int {
        val ids = idAt
        for (i in 0 until size) {
            if ((if (ids != null) ids(i) else provider(i).streamId) == streamId) return i
        }
        return -1
    }

    // ------------------------------------------------------------------ last channel
    /** Call once the current channel has really been watched, not merely passed while zapping. */
    fun noteWatched(owner: Int) {
        val e = runCatching { current() }.getOrNull() ?: return
        if (!e.live) return
        watched.removeAll { it.streamId == e.streamId || it.owner != owner }
        watched.add(0, State(size, index, provider, idAt, e.streamId, owner, label, tag))
        while (watched.size > 3) watched.removeAt(watched.size - 1)
    }

    /** The channel watched before [streamId], if there is one for this user. */
    fun previous(streamId: Int, owner: Int): State? = watched.firstOrNull { it.owner == owner && it.streamId != streamId }

    fun restore(state: State) {
        size = state.size
        index = state.index
        provider = state.provider
        idAt = state.idAt
        label = state.label
        tag = state.tag
    }

    fun forgetWatched() = watched.clear()
}
