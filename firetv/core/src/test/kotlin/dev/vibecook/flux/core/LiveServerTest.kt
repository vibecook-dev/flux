package dev.vibecook.flux.core

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run by scripts/smoke-test.py. Never claims a link or writes progress on a person's server. */
class LiveServerTest {
    private val tv = TvCapabilities(
        model = "smoke",
        video = listOf("h264", "hevc").map { VideoCap(it, maxWidth = 1920, maxHeight = 1080) },
        audio = listOf(AudioCap("aac", 8)),
        displayHdr = false,
    )

    // Media3 fetches streams itself, without the device key.
    private val media = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()

    @Test
    fun pairsBrowsesAndPlays() = runBlocking {
        val link = System.getenv("FLUX_SMOKE_LINK")
        assumeTrue("Needs the disposable server of scripts/smoke-test.py", link != null)
        val address = ServerAddress.parse(link)
        assertTrue("A loopback server", address.origin.scheme == "http" && address.origin.host == "127.0.0.1")
        val name = System.getenv("FLUX_SMOKE_NAME").orEmpty()
        assertTrue("A smoke-test server", name.startsWith("smoke-"))
        UUID.fromString(name.removePrefix("smoke-"))
        val guest = FluxApi(address.origin)
        val info = guest.server()
        assertEquals(name, info.name)
        assertNull(info.you)

        val token = address.token!!
        val api = FluxApi(address.origin, guest.claim(token, "Flux smoke test"))
        assertEquals("owner", api.server().you?.role)
        assertEquals("Flux smoke test", api.server().you?.displayName)
        val reused = assertThrows(FluxException.Http::class.java) { runBlocking { guest.claim(token, "Duplicate") } }
        assertEquals(410, reused.status)

        val libraries = waitForScan(api).associateBy { it.kind }
        checkPages(api, libraries.getValue("videos").id)
        val films = api.items(libraries.getValue("movies").id).items.associate { it.title to it.id }
        checkOriginal(api, api.item(films.getValue("Solstice")))
        checkMissingIndex(api, api.item(films.getValue("Equinox")))
        checkConversion(api, api.item(films.getValue("Perihelion")))
        val radio = api.item(films.getValue("Radio"))
        assertTrue("Nothing but sound", api.open(PlaybackRequest(radio.id), radio, tv).response.isDirect)
        checkEpisode(api, libraries.getValue("shows").id)
    }

    private suspend fun waitForScan(api: FluxApi): List<Library> {
        val expected = mapOf("movies" to 4, "shows" to 1, "videos" to 61)
        repeat(300) {
            val libraries = api.libraries()
            if (libraries.all { it.scan.state == "idle" } && libraries.associate { it.kind to it.itemCount } == expected) {
                return libraries
            }
            delay(100)
        }
        throw AssertionError("Scan timed out: ${api.libraries().map { "${it.name} ${it.scan.state} ${it.itemCount}" }}")
    }

    private suspend fun checkPages(api: FluxApi, library: Long) {
        val first = api.items(library)
        assertEquals(61, first.total)
        assertEquals(60, first.items.size)
        val second = api.items(library, cursor = first.next)
        assertNull(second.next)
        val ids = LibraryListing().append(first.items, first.next).append(second.items, second.next).items.map { it.id }.toSet()
        assertEquals(61, ids.size)

        val folder = api.folders(library).folders.single { it.name == "Day & Night" }
        val inside = api.folders(library, folder.folder)
        assertEquals(61, inside.total)
        val last = api.folders(library, folder.folder, cursor = inside.next)
        assertNull(last.next)
        assertEquals(ids, (inside.items + last.items).map { it.id }.toSet())
    }

    private suspend fun checkOriginal(api: FluxApi, film: MediaItem) {
        assertTrue(api.search("Solstice").any { it.id == film.id })
        val captions = film.assets.first().subtitleFiles.first().track
        val stream = api.open(PlaybackRequest(film.id, subtitleTrack = captions), film, tv)
        assertTrue("Captions don't cost the original file", stream.response.isDirect)
        assertEquals("ftyp", String(fetch(api.resourceUrl(stream.response.url)), 4, 4))
        val text = String(fetch(api.resourceUrl(stream.response.subtitles.single { it.track == captions }.url)))
        assertTrue(text.startsWith("WEBVTT") && "Sunrise" in text)

        // H.264 that the TV refused has to come back as another H.264.
        val converted = api.open(PlaybackRequest(film.id), film, tv, Route.COMPATIBLE)
        assertEquals("transcode", converted.response.plan.video.op)

        api.reportProgress(stream.response.sessionId, ProgressReport(6_000, true))
        assertTrue(api.home().continueWatching.any { it.id == film.id })
        assertEquals(6_000, api.open(PlaybackRequest(film.id), film, tv).response.startMs)
        assertEquals(0, api.open(PlaybackRequest(film.id, startMs = 0), film, tv).response.startMs)
        api.markWatched(film.id, true)
        assertTrue(api.item(film.id).isWatched)
        api.markWatched(film.id, false)
        assertFalse(api.item(film.id).isWatched)
    }

    private suspend fun checkMissingIndex(api: FluxApi, film: MediaItem) {
        assertFalse("ffmpeg can't index what it pipes", film.assets.single().probe!!.hasIndex)
        val stream = api.open(PlaybackRequest(film.id), film, tv)
        assertEquals(Route.REPACKAGED, stream.route)
        assertEquals("copy", stream.response.plan.video.op)
        assertFalse(stream.response.isDirect)
    }

    private suspend fun checkConversion(api: FluxApi, film: MediaItem) {
        assertTrue(api.open(PlaybackRequest(film.id), film, tv).response.isDirect)
        val repackaged = api.open(PlaybackRequest(film.id), film, tv, Route.REPACKAGED)
        assertEquals("copy", repackaged.response.plan.video.op)
        val converted = api.open(PlaybackRequest(film.id), film, tv, Route.COMPATIBLE)
        assertEquals("transcode", converted.response.plan.video.op)
        assertEquals("Transcode", converted.response.label)
        val master = api.resourceUrl(converted.response.url)
        assertTrue("avc1" in playlist(master))
        assertEquals("ftyp", String(fetch(firstResource(master).resolve("init.mp4")!!), 4, 4))
        assertEquals("styp", String(fetch(firstResource(firstResource(master))), 4, 4))
    }

    private suspend fun checkEpisode(api: FluxApi, library: Long) {
        val show = api.items(library).items.single { it.kind == "show" }
        val season = api.children(show.id).single { it.kind == "season" }
        val episode = api.item(api.children(season.id).single { it.kind == "episode" }.id)
        assertEquals(show.id, episode.showId)
        assertEquals(1, episode.seasonNumber)
        assertEquals(listOf(1), episode.episodeNumbers)
        val tracks = episode.assets.single().probe!!.tracks
        val french = tracks.last { it.kind == "audio" }.index
        val request = PlaybackRequest(episode.id, audioTrack = french)
        assertTrue("The player switches audio itself", api.open(request, episode, tv).response.isDirect)

        // Media3 lists a stream's tracks by the names in its playlist.
        val stream = api.open(request, episode, tv, Route.REPACKAGED)
        val master = playlist(api.resourceUrl(stream.response.url))
        fun names(type: String) = master.lines().filter { it.startsWith("#EXT-X-MEDIA:TYPE=$type") }
            .map { PlayerTrack(null, Regex("NAME=\"([^\"]*)\"").find(it)!!.groupValues[1], true) }
        fun line(type: String, index: Int) = master.lines().filter { it.startsWith("#EXT-X-MEDIA:TYPE=$type") }[index]
        val audio = TrackMatcher.audio(stream, french, names("AUDIO"))
        assertTrue("URI=\"a/$french/index.m3u8\"" in line("AUDIO", audio!!))
        val captions = tracks.filter { it.kind == "subtitle" }.map { it.index }
        assertEquals(2, captions.size)
        for (track in captions) {
            val index = TrackMatcher.subtitle(stream, track, names("SUBTITLES"))
            assertNotNull(index)
            assertTrue("Repeated names stay apart", "URI=\"s/$track.m3u8\"" in line("SUBTITLES", index!!))
        }
    }

    private fun fetch(url: HttpUrl): ByteArray = media.newCall(Request.Builder().url(url).build()).execute().use {
        assertEquals(url.toString(), 200, it.code)
        it.body.bytes()
    }

    private fun playlist(url: HttpUrl) = String(fetch(url)).also { assertTrue(url.toString(), it.startsWith("#EXTM3U")) }

    private fun firstResource(url: HttpUrl) = url.resolve(playlist(url).lines().first { it.isNotEmpty() && !it.startsWith("#") })!!
}
