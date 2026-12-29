package dev.vibecook.flux

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import org.junit.rules.ExternalResource

/** A server with some films, all of them the same clip of a minute, and one show. */
class FakeFlux : ExternalResource() {
    class Report(val path: String, val positionMs: Long, val paused: Boolean)

    /** Every path that was asked for, in order. */
    val requests = CopyOnWriteArrayList<String>()
    val reports = CopyOnWriteArrayList<Report>()

    @Volatile var filmCount = 3

    /** The film on top of Home, and what is in its last row. */
    @Volatile var newest = 1
    @Volatile var lastRow = SHOW

    /** JSON for titles that Home shows as started. */
    @Volatile var started = ""

    /** Whether a request for this path fails. */
    @Volatile var fails: (String) -> Boolean = { false }

    /** More JSON for the film's tracks and for the answer to /play, starting with a comma. */
    @Volatile var moreTracks = ""
    @Volatile var morePlay = ""

    /** The number that the film's sound has in the server's answers. In the file it is 2. */
    @Volatile var soundId = 2
    @Volatile var videoPlan = """{"op":"copy"}"""

    private val watched = ConcurrentHashMap.newKeySet<Int>()
    private val held = ConcurrentHashMap<String, CountDownLatch>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
    }
    val address get() = server.url("/").toString().removeSuffix("/")

    private val clip = FakeFlux::class.java.getResourceAsStream("/clip.mp4")!!.use { it.readBytes() }

    override fun before() = server.start()

    override fun after() {
        held.values.forEach { it.countDown() }
        server.close()
    }

    /** Requests for [path] get no answer until [release]. */
    fun hold(path: String) {
        held[path] = CountDownLatch(1)
    }

    fun release(path: String) = held.remove(path)!!.countDown()

    private fun answer(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        requests += path
        held[path]?.await(20, TimeUnit.SECONDS)
        if (fails(path)) return MockResponse(503)
        val id = path.split('/').getOrNull(4)?.toIntOrNull()
        return when {
            path == "/api/v1/server" -> json("""{"name":"Fake","version":"1","path":"lan"}""")
            path == "/api/v1/libraries" -> json("[$LIBRARY,$VIDEOS]")
            path == "/api/v1/libraries/1/items" -> json(items(request))
            path == "/api/v1/libraries/2/folders" -> json(folders(request.url.queryParameter("folder").orEmpty()))
            path == "/api/v1/home" -> json(
                """{"continue_watching":[$started],"recently_added":[${title(newest)},${title(3)}],
                    "rows":[{"title":"Films","library_id":1,"items":[${title(2)},${title(3)}]},{"title":"More","items":[${title(3)}]},
                    {"title":"Shows","items":[${title(lastRow)}]}]}""",
            )
            path == "/api/v1/search" -> json("[${title(2)}]")
            path.endsWith("/children") -> json("[]")
            path.endsWith("/watched") -> {
                watched += id!!
                MockResponse(204)
            }
            path.startsWith("/api/v1/items/") -> json(title(id!!, details = true))
            path == "/api/v1/play" -> json(play(request.body!!.utf8()))
            path.endsWith("/progress") -> {
                val report = request.body!!.utf8()
                reports += Report(path, Regex("\"position_ms\":(\\d+)").find(report)!!.groupValues[1].toLong(), "\"paused\":true" in report)
                MockResponse(204)
            }
            path == "/clip.mp4" -> MockResponse.Builder().code(200).addHeader("Content-Type", "video/mp4").body(Buffer().write(clip)).build()
            path == "/captions.vtt" -> MockResponse(200, headersOf("Content-Type", "text/vtt"), "WEBVTT\n\n00:00.000 --> 00:59.000\nA line\n")
            else -> MockResponse(404)
        }
    }

    private fun json(body: String) = MockResponse(200, headersOf("Content-Type", "application/json"), body)

    /** The server's pages of 60, with the position as the cursor. */
    private fun items(request: RecordedRequest): String {
        val ids = (1..filmCount).filter { request.url.queryParameter("filter") != "unwatched" || it !in watched }
        val start = request.url.queryParameter("cursor")?.toInt() ?: 0
        val end = minOf(start + 60, ids.size)
        val next = if (end < ids.size) ""","next":"$end"""" else ""
        return """{"items":[${ids.subList(start, end).joinToString { title(it) }}]$next}"""
    }

    /** Two folders at the top, two in each of those, and a film in every folder below. */
    private fun folders(parent: String): String {
        val names = if ('/' in parent) emptyList() else listOf("First", "Second").map { if (parent.isEmpty()) it else "$parent/$it" }
        val folders = names.joinToString { """{"folder":"$it","name":"$it","item_count":2}""" }
        return """{"at":{"folder":"$parent","name":"$parent"},"parents":[],"total":1,"folders":[$folders],"items":[${if (names.isEmpty()) title(1) else ""}]}"""
    }

    private fun title(id: Int, details: Boolean = false): String {
        val name = if (id == SHOW) "Afterglow" else NAMES.getOrElse(id - 1) { "Film $id" }
        val state = when {
            id == SHOW -> """"kind":"show","unwatched_count":${if (id in watched) 0 else 2}"""
            else -> """"kind":"movie","duration_ms":60000,"progress":{"position_ms":0,"duration_ms":60000,"watched":${id in watched},"updated_at":0}"""
        }
        val assets = if (!details || id == SHOW) "" else ""","assets":[{"id":1,"path":"clip.mp4","size":1,"container":"mp4","label":"180p",
            "available":true,"probe":{"chapters":[],"tracks":[
             {"index":0,"id":1,"kind":"video","codec":"h264","default":true,"forced":false,"hearing_impaired":false},
             {"index":1,"id":$soundId,"kind":"audio","codec":"aac","channels":2,"default":true,"forced":false,"hearing_impaired":false}$moreTracks]}}]"""
        return """{"id":$id,"title":"$name","available":true,"badges":[],"added_at":0,$state$assets}"""
    }

    private fun play(request: String): String {
        val start = Regex("\"start_ms\":(\\d+)").find(request)?.groupValues?.get(1) ?: "0"
        return """{"session_id":"s1","asset_id":1,"url":"/clip.mp4","start_ms":$start,"duration_ms":60000$morePlay,
            "plan":{"delivery":"progressive_file","video":$videoPlan,"audio":[{"track":1,"op":{"op":"copy"}}]}}"""
    }

    private companion object {
        const val SHOW = 1000
        val NAMES = listOf("Solstice", "Equinox", "Perihelion")
        const val VIDEOS = """{"id":2,"name":"Videos","kind":"videos","item_count":4,"roots":[{"path":"/videos","available":true}],
            "scan":{"state":"idle","files_seen":4,"files_probed":4,"dirs_unavailable":0}}"""
        const val LIBRARY = """{"id":1,"name":"Films","kind":"movies","item_count":3,"roots":[{"path":"/films","available":true}],
            "scan":{"state":"idle","files_seen":3,"files_probed":3,"dirs_unavailable":0}}"""
    }
}
