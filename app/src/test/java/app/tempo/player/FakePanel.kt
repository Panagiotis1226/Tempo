package app.tempo.player

import android.util.Base64
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/** An Xtream Codes panel small enough to live inside a unit test. Login: demo / demo. */
class FakePanel(private val channels: Int = 50, private val quirks: Boolean = false) : Dispatcher() {
    val server = MockWebServer()
    val paths = ArrayList<String>()

    /** The short guide lists a whole evening instead of two programmes. */
    @Volatile
    var longGuide = false

    /** The sign-in the panel accepts; a provider can change either. */
    @Volatile var username = "demo"
    @Volatile var password = "demo"

    /** How many more times an action is answered with HTTP 500; -1 for every time. */
    val failing = HashMap<String, Int>()

    /** Actions answered with nothing at all, as an overloaded panel does. */
    val blank = HashSet<String>()

    /** The User-Agent each path was last asked for with. */
    val agents = HashMap<String, String>()

    /** What to answer for a stream path. Any stream path not listed here gets a 404. */
    val streams = HashMap<String, String>()

    init {
        server.dispatcher = this
        server.start()
    }

    val url: String get() = "127.0.0.1:${server.port}"

    private fun b64(s: String) = Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP)
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    override fun dispatch(request: RecordedRequest): MockResponse {
        val u = request.requestUrl!!
        synchronized(paths) {
            paths.add(request.path ?: "")
            agents[u.encodedPath] = request.getHeader("User-Agent") ?: ""
        }
        if (u.encodedPath == "/old/player_api.php") {
            return MockResponse().setResponseCode(302)
                .setHeader("Location", "http://127.0.0.1:${server.port}/player_api.php?${u.encodedQuery}")
        }
        synchronized(streams) { streams[u.encodedPath] }?.let { return MockResponse().setBody(it) }
        if (u.encodedPath != "/player_api.php") return MockResponse().setResponseCode(404)
        val ok = u.queryParameter("username") == username && u.queryParameter("password") == password
        val action = u.queryParameter("action")
        if (!ok) return json("""{"user_info":{"auth":0}}""")
        synchronized(failing) {
            val left = failing[action] ?: 0
            if (left != 0) {
                if (left > 0) failing[action!!] = left - 1
                return MockResponse().setResponseCode(500)
            }
            if (action in blank) return MockResponse().setBody("")
        }
        if (action == null) return json(
            """{"user_info":{"username":"demo","password":"demo","message":"","auth":1,"status":"Active",
               "exp_date":"1893456000","is_trial":"0","active_cons":"0","created_at":"1700000000",
               "max_connections":"2","allowed_output_formats":["m3u8","ts"]},
               "server_info":{"url":"127.0.0.1","port":"${server.port}","https_port":"443",
               "server_protocol":"http","rtmp_port":"1935","timezone":"UTC","timestamp_now":1,"time_now":"x"}}"""
        )
        return when (action) {
            "get_live_categories" -> json("""[{"category_id":"1","category_name":"News","parent_id":0},
                {"category_id":"2","category_name":"Sports","parent_id":0},
                {"category_id":"3","category_name":"Empty","parent_id":0}]""")
            "get_vod_categories" -> json("""[{"category_id":"10","category_name":"Action","parent_id":0}]""")
            "get_series_categories" -> json("""[{"category_id":"20","category_name":"Drama","parent_id":0}]""")
            "get_live_streams" -> {
                val sb = StringBuilder(channels * 220)
                sb.append(if (quirks) "{" else "[")
                for (i in 1..channels) {
                    if (i > 1) sb.append(',')
                    if (quirks) sb.append("\"").append(i).append("\":")
                    val id = if (quirks) "\"${1000 + i}\"" else "${1000 + i}"
                    sb.append("""{"num":$i,"name":"Channel $i ${if (i % 2 == 0) "HD" else "SD"}","stream_type":"live","stream_id":$id,""")
                    sb.append(""""stream_icon":"","epg_channel_id":null,"added":"1700000000","category_id":"${if (i % 2 == 0) 2 else 1}",""")
                    sb.append(""""custom_sid":"","tv_archive":${if (i == 1) 1 else 0},"direct_source":"","tv_archive_duration":${if (i == 1) 3 else 0},"category_ids":[1,2]}""")
                }
                sb.append(if (quirks) "}" else "]")
                json(sb.toString())
            }
            "get_vod_streams" -> json("""[{"num":1,"name":"Test Movie","stream_type":"movie","stream_id":501,
                "stream_icon":"","rating":"7.5","rating_5based":3.8,"added":"1","category_id":"10",
                "container_extension":"mkv","custom_sid":"","direct_source":""}]""")
            "get_series" -> json("""[{"num":1,"name":"Test Show","series_id":900,"cover":"","plot":"A plot.",
                "cast":"A","director":"B","genre":"Drama","releaseDate":"2020","last_modified":"1","rating":"8",
                "backdrop_path":["http://x/y.jpg"],"youtube_trailer":"","category_id":"20"}]""")
            "get_vod_info" -> json("""{"info":{"plot":"Movie plot.","genre":"Action","cast":"X","director":"Y",
                "duration":"01:30:00","releasedate":"2021-05-05","rating":"7.5","movie_image":""},
                "movie_data":{"stream_id":501,"container_extension":"mkv"}}""")
            "get_series_info" -> {
                fun ep(id: Int, s: Int, n: Int) = """{"id":"$id","episode_num":$n,"title":"Ep $n","container_extension":"mp4",
                    "season":$s,"info":{"plot":"p","duration":"00:45:00","movie_image":""}}"""
                val s1 = "[${ep(9002, 1, 2)},${ep(9001, 1, 1)}]"
                val s2 = "[${ep(9003, 2, 1)}]"
                val eps = if (quirks) "[$s1,$s2]" else """{"1":$s1,"2":$s2}"""
                json("""{"seasons":[],"info":{"plot":"Show plot.","genre":"Drama","cast":"A","cover":""},"episodes":$eps}""")
            }
            "get_short_epg" -> {
                val now = System.currentTimeMillis() / 1000
                if (longGuide) {
                    // A full evening, with one listing sent twice as some panels do. Only as many as were asked for.
                    val titles = listOf("Evening News", "Weather", "Weather", "Quiz Hour", "Documentary", "Football", "Late Film", "Night Music", "Sign-off")
                    var from = now - 600
                    var last = ""
                    val rows = titles.mapIndexed { n, title ->
                        if (title == last) from -= 1200
                        last = title
                        val row = """{"id":"$n","title":"${b64(title)}","description":"","start_timestamp":"$from","stop_timestamp":"${from + 1200}"}"""
                        from += 1200
                        row
                    }.take(u.queryParameter("limit")?.toIntOrNull() ?: 4)
                    return json("""{"epg_listings":[${rows.joinToString(",")}]}""")
                }
                json("""{"epg_listings":[
                    {"id":"1","title":"${b64("Evening News")}","description":"${b64("Headlines")}",
                     "start":"2026-01-01 10:00:00","end":"2026-01-01 11:00:00",
                     "start_timestamp":"${now - 600}","stop_timestamp":"${now + 600}"},
                    {"id":"2","title":"${b64("Weather")}","description":"",
                     "start_timestamp":"${now + 600}","stop_timestamp":"${now + 1800}"}]}""")
            }
            "get_simple_data_table" -> {
                val now = System.currentTimeMillis() / 1000
                json("""{"epg_listings":[
                    {"id":"2","title":"${b64("Evening News")}","description":"${b64("Headlines")}","has_archive":0,"now_playing":1,
                     "start":"2026-01-01 10:00:00","end":"2026-01-01 11:00:00",
                     "start_timestamp":"${now - 600}","stop_timestamp":"${now + 600}"},
                    {"id":"1","title":"${b64("Morning Show")}","description":"${b64("Earlier today")}","has_archive":1,"now_playing":0,
                     "start":"2026-01-01 08:30:00","end":"2026-01-01 10:00:00",
                     "start_timestamp":"${now - 6000}","stop_timestamp":"${now - 600}"},
                    {"id":"3","title":"${b64("Weather")}","description":"","has_archive":0,"now_playing":0,
                     "start":"2026-01-01 11:00:00","end":"2026-01-01 11:30:00",
                     "start_timestamp":"${now + 600}","stop_timestamp":"${now + 2400}"}]}""")
            }
            else -> json("[]")
        }
    }
}
