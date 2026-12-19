package app.tempo.player.data

object Kind {
    const val LIVE = 0
    const val MOVIE = 1
    const val SERIES = 2

    fun name(kind: Int): String = when (kind) {
        LIVE -> "Live TV"
        MOVIE -> "Movies"
        else -> "Series"
    }
}

data class Account(
    val baseUrl: String,      // where player_api.php lives, always ends with "/"
    val username: String,
    val password: String,
    val origin: String,       // scheme://host:port that serves streams, from server_info
    val status: String,
    val expDate: Long,        // unix seconds, 0 = never expires
    val maxConnections: Int,
    val id: Int = 0,          // local profile number; picks the catalogue file
) {
    /** What the user sees in the list of profiles. */
    val label: String get() = username + "  @  " + baseUrl.substringAfter("://").trimEnd('/')
}

data class Category(val id: String, val name: String, val count: Int)

/** One row of the catalogue: a channel, a movie or a series. Kept small on purpose. */
data class Item(
    val kind: Int,
    val id: Int,
    val num: Int,
    val name: String,
    val icon: String,
    val ext: String,
    val rating: String,
    var fav: Boolean,
    val archive: Int = 0,     // days of catch-up the channel keeps, 0 = none
)

data class Epg(
    val title: String,
    val description: String,
    val start: Long,                  // unix seconds
    val end: Long,
    val startRaw: String = "",        // start as the panel wrote it, in the panel's own time zone
    val archived: Boolean = false,    // the panel can replay it
)

/** What is on now and what follows it, picked out of a channel's listings. */
class Guide(val current: Epg?, val next: List<Epg>) {
    companion object {
        /** How many programmes after the current one are shown. */
        const val UPCOMING = 5

        /** @param now unix seconds */
        fun at(listings: List<Epg>, now: Long, count: Int = UPCOMING): Guide {
            val sorted = listings.sortedBy { it.start }
            val current = sorted.lastOrNull { it.start <= now && now < it.end }
            val next = ArrayList<Epg>()
            var lastStart = current?.start ?: Long.MIN_VALUE
            for (e in sorted) {
                // Panels sometimes send a listing twice; each start time is listed once.
                if (e === current || e.end <= now || e.end <= e.start || e.start <= lastStart) continue
                next += e
                lastStart = e.start
                if (next.size == count) break
            }
            return Guide(current, next)
        }
    }
}

data class MovieDetail(
    val plot: String = "",
    val genre: String = "",
    val cast: String = "",
    val director: String = "",
    val duration: String = "",
    val releaseDate: String = "",
    val rating: String = "",
    val image: String = "",
)

data class Episode(
    val id: String,
    val title: String,
    val season: Int,
    val num: Int,
    val ext: String,
    val plot: String,
    val image: String,
    val duration: String,
)

data class SeriesDetail(
    val plot: String,
    val genre: String,
    val cast: String,
    val cover: String,
    val seasons: Map<Int, List<Episode>>,   // sorted by season number
)

/**
 * Where a series was left. [done] means [episode] was watched to the end, and [wasLast] that no
 * episode came after it then (one may have been added since).
 */
class LastEpisode(val episode: String, val label: String, val done: Boolean, val wasLast: Boolean = false) {
    /** "S2 E5" out of "S2 E5  ·  The Return". */
    val short: String get() = label.substringBefore("  ·  ")
}

/** Something the player can play. */
data class PlayEntry(
    val key: String,          // resume-position key, e.g. "m501" or "e9001"
    val title: String,
    val subtitle: String,
    val url: String,
    val icon: String,
    val live: Boolean,
    val streamId: Int,        // the channel or movie; for an episode, the series it belongs to
    val number: Int = 0,
) {
    /** The episode id when this is an episode of a series, otherwise null. */
    val episodeId: String? get() = if (!live && streamId > 0 && key.startsWith("e")) key.substring(1) else null
}
