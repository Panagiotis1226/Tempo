package app.tempo.player.data

import android.util.Base64
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TreeMap

class XtreamException(message: String, val badCredentials: Boolean = false) : IOException(message)

/**
 * Xtream Codes player API. Every call is a GET to player_api.php with username, password
 * and an optional action. All functions block; call them from a background dispatcher.
 */
class XtreamApi(private val http: OkHttpClient) {
    /** The name given to the provider's server on every API call. The player sends the same one. */
    @Volatile
    var userAgent: String = DEFAULT_USER_AGENT


    // ------------------------------------------------------------------ login
    fun login(rawUrl: String, username: String, password: String): Account {
        val base = normalizeBaseUrl(rawUrl) ?: throw XtreamException("That server address is not valid")
        val url = apiUrl(base, username, password, null, emptyMap())
        open(url).use { resp ->
            if (resp.code == 404) throw XtreamException("Server not found at that address (404)")
            if (!resp.isSuccessful) throw XtreamException("Server answered with HTTP ${resp.code}")
            // If the panel redirected us, keep the address it sent us to.
            val finalUrl = resp.request.url.toString()
            val rebased = if (finalUrl.contains("/player_api.php")) {
                finalUrl.substringBefore("/player_api.php") + "/"
            } else base

            val root = try {
                JsonParser.parseReader(resp.body!!.charStream())
            } catch (e: Exception) {
                throw XtreamException("That address did not answer like an Xtream Codes server")
            }
            if (!root.isJsonObject) throw XtreamException("That address did not answer like an Xtream Codes server")
            val user = root.asJsonObject.obj("user_info")
                ?: throw XtreamException("That address did not answer like an Xtream Codes server")
            if (user.str("auth").toIntOrNull() != 1) {
                throw XtreamException("Wrong username or password", badCredentials = true)
            }
            val status = user.str("status")
            if (!status.equals("Active", ignoreCase = true)) {
                throw XtreamException("This account is ${status.ifEmpty { "not active" }.lowercase()}", badCredentials = true)
            }
            val server = root.asJsonObject.obj("server_info")
            return Account(
                baseUrl = rebased,
                username = username,
                password = password,
                origin = streamOrigin(server, rebased),
                status = status,
                expDate = user.str("exp_date").toLongOrNull() ?: 0L,
                maxConnections = user.str("max_connections").toIntOrNull() ?: 0,
            )
        }
    }

    // ------------------------------------------------------------------ catalogue
    /**
     * Stream-parses a list action and hands each row to [onRow] as a reused map of
     * scalar fields. Nothing is buffered, so a 100,000-channel list costs no more memory
     * than a 100-channel one. Handles both array and id-keyed object replies.
     */
    fun eachRow(account: Account, action: String, only: Set<String>? = null, onRow: (Map<String, String?>) -> Unit) {
        open(apiUrl(account.baseUrl, account.username, account.password, action, emptyMap())).use { resp ->
            if (!resp.isSuccessful) throw XtreamException("HTTP ${resp.code} for $action")
            val reader = JsonReader(resp.body!!.charStream())
            reader.isLenient = true
            val row = HashMap<String, String?>(24)
            try {
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        while (reader.hasNext()) readRow(reader, row, only, onRow)
                        reader.endArray()
                    }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            reader.nextName()
                            readRow(reader, row, only, onRow)
                        }
                        reader.endObject()
                    }
                    else -> reader.skipValue()
                }
            } catch (e: java.io.EOFException) {
                // Empty body: treat as an empty list.
            } catch (e: IllegalStateException) {
                throw XtreamException("Unreadable reply for $action")
            } catch (e: com.google.gson.stream.MalformedJsonException) {
                throw XtreamException("Unreadable reply for $action")
            }
        }
    }

    private fun readRow(reader: JsonReader, row: HashMap<String, String?>, only: Set<String>?, onRow: (Map<String, String?>) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        row.clear()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (only != null && name !in only) {
                reader.skipValue()      // not kept: stepping over it costs far less than reading it
                continue
            }
            when (reader.peek()) {
                JsonToken.STRING, JsonToken.NUMBER -> row[name] = reader.nextString()
                JsonToken.BOOLEAN -> row[name] = if (reader.nextBoolean()) "1" else "0"
                JsonToken.NULL -> reader.nextNull()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        onRow(row)
    }

    // ------------------------------------------------------------------ details
    /** What is on now and next. One small request per channel; nothing is stored. */
    fun shortEpg(account: Account, streamId: Int, limit: Int = SHORT_EPG): List<Epg> =
        parseEpg(getJson(account, "get_short_epg", mapOf("stream_id" to streamId.toString(), "limit" to limit.toString())))

    /** Everything the panel knows for one channel: past programmes (for catch-up) and what is coming. */
    fun epgTable(account: Account, streamId: Int): List<Epg> =
        parseEpg(getJson(account, "get_simple_data_table", mapOf("stream_id" to streamId.toString()))).sortedBy { it.start }

    private fun parseEpg(root: JsonElement?): List<Epg> {
        val rows = (root as? JsonObject)?.get("epg_listings")
        if (rows == null || !rows.isJsonArray) return emptyList()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return rows.asJsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val start = o.str("start_timestamp").toLongOrNull()
                ?: runCatching { fmt.parse(o.str("start"))!!.time / 1000 }.getOrNull() ?: return@mapNotNull null
            val end = o.str("stop_timestamp").toLongOrNull()
                ?: runCatching { fmt.parse(o.str("end"))!!.time / 1000 }.getOrNull() ?: start
            Epg(decodeText(o.str("title")), decodeText(o.str("description")), start, end, o.str("start"), o.str("has_archive") == "1")
        }
    }

    fun movieDetail(account: Account, vodId: Int): MovieDetail {
        val root = getJson(account, "get_vod_info", mapOf("vod_id" to vodId.toString())) as? JsonObject
        val info = root?.obj("info") ?: return MovieDetail()
        return MovieDetail(
            plot = info.str("plot").ifEmpty { info.str("description") },
            genre = info.str("genre"),
            cast = info.str("cast").ifEmpty { info.str("actors") },
            director = info.str("director"),
            duration = info.str("duration"),
            releaseDate = info.str("releasedate").ifEmpty { info.str("release_date") },
            rating = info.str("rating"),
            image = info.str("movie_image").ifEmpty { info.str("cover_big") },
        )
    }

    fun seriesDetail(account: Account, seriesId: Int): SeriesDetail {
        val root = getJson(account, "get_series_info", mapOf("series_id" to seriesId.toString())) as? JsonObject
            ?: return SeriesDetail("", "", "", "", emptyMap())
        val info = root.obj("info")
        val seasons = TreeMap<Int, MutableList<Episode>>()
        // "episodes" is {"<season>": [..]} on most panels and [[..], [..]] on some.
        val groups = ArrayList<Pair<Int?, JsonElement>>()
        val eps = root.get("episodes")
        if (eps != null && eps.isJsonObject) {
            for ((k, v) in eps.asJsonObject.entrySet()) groups.add(k.toIntOrNull() to v)
        } else if (eps != null && eps.isJsonArray) {
            for (v in eps.asJsonArray) groups.add(null to v)
        }
        for ((key, list) in groups) {
            if (!list.isJsonArray) continue
            for (el in list.asJsonArray) {
                val e = el as? JsonObject ?: continue
                val id = e.str("id")
                if (id.isEmpty()) continue
                val season = e.str("season").toIntOrNull() ?: key ?: 0
                val einfo = e.obj("info")
                seasons.getOrPut(season) { ArrayList() }.add(
                    Episode(
                        id = id,
                        title = e.str("title"),
                        season = season,
                        num = e.str("episode_num").toIntOrNull() ?: 0,
                        ext = e.str("container_extension").ifEmpty { "mp4" },
                        plot = einfo?.str("plot").orEmpty(),
                        image = einfo?.str("movie_image").orEmpty(),
                        duration = einfo?.str("duration").orEmpty(),
                    )
                )
            }
        }
        for (list in seasons.values) list.sortBy { it.num }
        return SeriesDetail(
            plot = info?.str("plot").orEmpty(),
            genre = info?.str("genre").orEmpty(),
            cast = info?.str("cast").orEmpty(),
            cover = info?.str("cover").orEmpty(),
            seasons = seasons,
        )
    }

    // ------------------------------------------------------------------ transport
    private fun getJson(account: Account, action: String, extra: Map<String, String>): JsonElement? {
        open(apiUrl(account.baseUrl, account.username, account.password, action, extra)).use { resp ->
            if (!resp.isSuccessful) throw XtreamException("HTTP ${resp.code} for $action")
            return try {
                JsonParser.parseReader(resp.body!!.charStream())
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun open(url: HttpUrl): Response {
        val req = Request.Builder().url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .build()
        return try {
            http.newCall(req).execute()
        } catch (e: IOException) {
            throw XtreamException("Cannot reach the server (${e.message ?: e.javaClass.simpleName})")
        }
    }

    companion object {
        /** What is sent unless the user picks another. Some panels reject agents they do not know. */
        const val DEFAULT_USER_AGENT = "IPTVSmartersPlayer"

        /** Listings asked for per channel: the one on now, the five after it, and a spare for one that has just ended. */
        const val SHORT_EPG = 8

        /** Adds http:// when missing, strips a pasted player_api.php/get.php tail, ends with "/". */
        fun normalizeBaseUrl(raw: String): String? {
            var s = raw.trim()
            if (s.isEmpty()) return null
            if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
            val parsed = s.toHttpUrlOrNull() ?: return null
            var path = parsed.encodedPath
            for (tail in arrayOf("player_api.php", "get.php", "xmltv.php", "panel_api.php")) {
                if (path.endsWith(tail)) path = path.removeSuffix(tail)
            }
            if (!path.endsWith("/")) path += "/"
            val port = if (parsed.port != HttpUrl.defaultPort(parsed.scheme)) ":${parsed.port}" else ""
            return "${parsed.scheme}://${parsed.host}$port$path"
        }

        private fun apiUrl(base: String, user: String, pass: String, action: String?, extra: Map<String, String>): HttpUrl {
            val b = ("${base}player_api.php").toHttpUrlOrNull()?.newBuilder()
                ?: throw XtreamException("That server address is not valid")
            b.addQueryParameter("username", user).addQueryParameter("password", pass)
            if (action != null) b.addQueryParameter("action", action)
            for ((k, v) in extra) b.addQueryParameter(k, v)
            return b.build()
        }

        /** Streams are served from server_info, which can differ from the login address. */
        private fun streamOrigin(server: JsonObject?, base: String): String {
            val fallback = base.trimEnd('/')
            if (server == null) return fallback
            var host = server.str("url").removePrefix("http://").removePrefix("https://").trimEnd('/')
            if (host.isEmpty()) return fallback
            val https = server.str("server_protocol").equals("https", true)
            val port = if (https) server.str("https_port") else server.str("port")
            if (host.contains(':') && !host.startsWith("[")) host = host.substringBefore(':')
            return (if (https) "https://" else "http://") + host + (if (port.isNotEmpty()) ":$port" else "")
        }

        fun liveUrl(a: Account, streamId: Int, format: String): String = when (format) {
            "m3u8" -> "${a.origin}/live/${a.username}/${a.password}/$streamId.m3u8"
            else -> "${a.origin}/live/${a.username}/${a.password}/$streamId.ts"
        }.replace(" ", "%20")

        private val LIVE_EXT = Regex("""(/live/[^?#]*\.)(ts|m3u8)(?=$|[?#])""")

        /** "ts" or "m3u8" for a live channel address, null for anything else. */
        fun liveFormatOf(url: String): String? = LIVE_EXT.find(url)?.groupValues?.get(2)

        /** The same channel in the other container; anything that is not a live channel address comes back unchanged. */
        fun withLiveFormat(url: String, format: String): String =
            LIVE_EXT.replace(url) { it.groupValues[1] + (if (format == "m3u8") "m3u8" else "ts") }

        fun movieUrl(a: Account, streamId: Int, ext: String): String =
            "${a.origin}/movie/${a.username}/${a.password}/$streamId.${ext.ifEmpty { "mp4" }}".replace(" ", "%20")

        fun episodeUrl(a: Account, episodeId: String, ext: String): String =
            "${a.origin}/series/${a.username}/${a.password}/$episodeId.${ext.ifEmpty { "mp4" }}".replace(" ", "%20")

        /**
         * Replay of a past programme. The panel wants the start in its own time zone, so the
         * text it sent in the guide is reused when there is one.
         */
        fun timeshiftUrl(a: Account, streamId: Int, startRaw: String, startUnix: Long, minutes: Int): String {
            val m = Regex("""(\d{4}-\d{2}-\d{2})[ T](\d{2}):(\d{2})""").find(startRaw)
            val start = if (m != null) "${m.groupValues[1]}:${m.groupValues[2]}-${m.groupValues[3]}"
            else SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).format(java.util.Date(startUnix * 1000))
            return "${a.origin}/timeshift/${a.username}/${a.password}/${minutes.coerceAtLeast(1)}/$start/$streamId.ts".replace(" ", "%20")
        }

        /**
         * Panels do not agree on how a recording is served. Some send a plain MPEG-TS file, some
         * answer the same address with an HLS playlist, some only do so under .m3u8, and older ones
         * want the timeshift.php form. The player tries these in turn when one does not play.
         * Empty when [url] is not a catch-up address.
         */
        fun catchupWays(url: String): List<CatchupWay> {
            val m = Regex("""^(.*)/timeshift/([^/]+)/([^/]+)/(\d+)/([^/]+)/(\d+)\.(?:ts|m3u8)$""").find(url) ?: return emptyList()
            val (origin, user, pass, minutes, start, id) = m.destructured
            val base = "$origin/timeshift/$user/$pass/$minutes/$start/$id"
            return listOf(
                CatchupWay("$base.ts", false),
                CatchupWay("$base.ts", true),
                CatchupWay("$base.m3u8", true),
                CatchupWay("$origin/streaming/timeshift.php?username=$user&password=$pass&stream=$id&start=$start&duration=$minutes", false),
            )
        }

        /** EPG titles and descriptions are base64. Fall back to the text as sent. */
        fun decodeText(s: String): String {
            if (s.isEmpty()) return ""
            return try {
                val bytes = Base64.decode(s, Base64.DEFAULT)
                val out = String(bytes, Charsets.UTF_8)
                if (out.contains('\uFFFD')) s else out.trim()
            } catch (e: IllegalArgumentException) {
                s
            }
        }

        private fun JsonObject.str(name: String): String {
            val v = get(name) ?: return ""
            return if (v.isJsonPrimitive) v.asString else ""
        }

        private fun JsonObject.obj(name: String): JsonObject? {
            val v = get(name) ?: return null
            return if (v.isJsonObject) v.asJsonObject else null
        }
    }
}

/** One way of asking for a recording: the address, and whether the reply is to be read as an HLS playlist. */
class CatchupWay(val url: String, val hls: Boolean)
