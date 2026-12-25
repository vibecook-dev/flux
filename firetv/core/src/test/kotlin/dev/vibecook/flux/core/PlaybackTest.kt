package dev.vibecook.flux.core

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTest {
    private val tv = TvCapabilities(
        model = "AFTTEST",
        video = listOf(
            VideoCap("h264", listOf("Main", "High"), maxWidth = 3840, maxHeight = 2160),
            VideoCap("hevc", listOf("Main", "Main 10"), 10, 3840, 2160, listOf("hdr10", "dolby_vision"), listOf(5, 8)),
        ),
        audio = listOf(AudioCap("aac", 8), AudioCap("eac3", 8)),
        displayHdr = true,
    )

    private fun body(request: PlaybackRequest, route: Route = Route.ORIGINAL, pictures: Boolean = true): JsonObject =
        wire.encodeToJsonElement(PlayBody.serializer(), PlayBody.of(request, tv, route, pictures)).jsonObject

    private fun JsonObject.caps() = getValue("caps").jsonObject

    private fun JsonObject.strings(name: String) = getValue(name).jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun automaticChoicesAreOmittedAndZeroRestarts() {
        val automatic = body(PlaybackRequest(9))
        assertEquals(setOf("item_id", "caps"), automatic.keys)
        val caps = automatic.caps()
        assertEquals("android-tv/AFTTEST", caps.getValue("client").jsonPrimitive.content)
        assertEquals(listOf("progressive_file", "hls_fmp4"), caps.strings("delivery"))
        assertEquals(listOf("mp4", "mov", "matroska", "web_m"), caps.strings("progressive_containers"))
        assertEquals("true", caps.getValue("display_hdr").jsonPrimitive.content)
        // The server requires every list and flag it doesn't default.
        assertTrue(caps.keys.containsAll(listOf("audio", "video", "subtitles", "needs_demuxed_audio")))
        val hevc = caps.getValue("video").jsonArray[1].jsonObject
        assertEquals(listOf("5", "8"), hevc.strings("dovi_profiles"))
        assertEquals("10", hevc.getValue("max_bit_depth").jsonPrimitive.content)

        val chosen = body(PlaybackRequest(9, 33, audioTrack = 2, subtitleTrack = 8, startMs = 0))
        for ((name, value) in mapOf("asset_id" to "33", "audio_track" to "2", "subtitle_track" to "8", "start_ms" to "0")) {
            assertEquals(value, chosen.getValue(name).jsonPrimitive.content)
        }
    }

    @Test
    fun eachRouteAsksForLess() {
        val repackaged = body(PlaybackRequest(1), Route.REPACKAGED).caps()
        assertEquals(listOf("hls_fmp4"), repackaged.strings("delivery"))
        assertEquals(emptyList<String>(), repackaged.strings("progressive_containers"))
        assertEquals("A stream can't carry picture subtitles", listOf("web_vtt"), repackaged.strings("subtitles"))
        assertEquals(2, repackaged.getValue("video").jsonArray.size)

        val compatible = body(PlaybackRequest(1), Route.COMPATIBLE).caps()
        assertEquals("Offering H.264 would get the same video again", "[]", compatible.getValue("video").toString())
        assertEquals("""[{"codec":"aac","max_channels":2}]""", compatible.getValue("audio").toString())

        val direct = response(delivery = "progressive_file")
        assertEquals(Route.REPACKAGED, Route.ORIGINAL.after(direct))
        assertEquals("A stream that failed won't improve by asking again", Route.COMPATIBLE, Route.ORIGINAL.after(response()))
        assertEquals(Route.COMPATIBLE, Route.REPACKAGED.after(response()))
        assertNull(Route.COMPATIBLE.after(response()))
    }

    @Test
    fun serverResumeStaysInsideTheTitle() {
        assertEquals(500, response(start = 500).resumeMs)
        for (invalid in listOf(-20L, 1000L, 1200L)) assertEquals(0, response(start = invalid).resumeMs)
    }

    @Test
    fun saysHowTheServerPlaysIt() {
        assertEquals("Direct play", response(delivery = "progressive_file").label)
        assertEquals("Direct stream", response().label)
        assertEquals("Audio conversion", response(audioOp = "transcode").label)
        assertEquals("Transcode", response(videoOp = "transcode", audioOp = "transcode").label)
    }

    /** Opens a title against a server that answers with [answers] in turn, and returns what was asked. */
    private fun open(
        request: PlaybackRequest, vararg answers: String, probe: String = "", route: Route = Route.ORIGINAL,
    ): Pair<Stream, List<JsonObject>> = MockWebServer().use { server ->
        server.start()
        for (answer in answers) server.enqueue(MockResponse(200, headersOf("Content-Type", "application/json"), answer))
        val stream = runBlocking { FluxApi(server.url("/")).open(request, title(probe), tv, route) }
        assertEquals("Every answer was used", answers.size, server.requestCount)
        stream to answers.map { Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject }
    }

    private fun title(probe: String = "") = sampleItem(
        fields = ""","assets":[{"id":1,"path":"a.mkv","size":1,"container":"matroska","label":"4K","available":true,
            "probe":{"chapters":[]$probe,"tracks":[
             {"index":0,"id":1,"kind":"video","codec":"hevc","default":true,"forced":false,"hearing_impaired":false},
             {"index":1,"id":2,"kind":"audio","codec":"eac3","channels":6,"default":true,"forced":false,"hearing_impaired":false},
             {"index":2,"id":7,"kind":"audio","codec":"aac","channels":2,"default":false,"forced":false,"hearing_impaired":false},
             {"index":3,"id":8,"kind":"audio","codec":"dts","channels":6,"default":false,"forced":false,"hearing_impaired":false},
             {"index":4,"id":9,"kind":"subtitle","codec":"pgs","default":false,"forced":false,"hearing_impaired":false}]}}]""",
    )

    private val file = json(delivery = "progressive_file", start = 40)
    private val hls = json(start = 40)
    private val undrawn = """{"track":4,"op":{"op":"client_render"}}"""

    @Test
    fun picturesAreBurnedInOnlyWhenTheStreamWouldLoseThem() {
        val request = PlaybackRequest(1, subtitleTrack = 4)
        val (direct, once) = open(request, json(delivery = "progressive_file", subtitles = undrawn))
        assertEquals(listOf("web_vtt", "pgs"), once.single().caps().strings("subtitles"))
        assertTrue(direct.response.isDirect)

        val (_, twice) = open(request, json(start = 40, subtitles = undrawn), hls)
        assertEquals(listOf("web_vtt"), twice.last().caps().strings("subtitles"))
        assertEquals("The same position and file", "40", twice.last().getValue("start_ms").jsonPrimitive.content)
        assertEquals("1", twice.last().getValue("asset_id").jsonPrimitive.content)
    }

    @Test
    fun choosesAudioInThePlayerWhenTheTvDecodesIt() {
        val (stream, decoded) = open(PlaybackRequest(1, audioTrack = 2), file)
        assertNull("Naming it would rule out the original file", decoded.single()["audio_track"])
        assertEquals(1, TrackMatcher.audio(stream, 2, listOf(PlayerTrack("0:2", null, true), PlayerTrack("0:7", null, true))))
        val (_, default) = open(PlaybackRequest(1, audioTrack = 1), file)
        assertEquals("Naming the default is free", "1", default.single().getValue("audio_track").jsonPrimitive.content)
        val (_, converted) = open(PlaybackRequest(1, audioTrack = 3), hls)
        assertEquals("This TV has no DTS", "3", converted.single().getValue("audio_track").jsonPrimitive.content)
        val (_, repackaged) = open(PlaybackRequest(1, audioTrack = 2), hls, route = Route.REPACKAGED)
        assertEquals("2", repackaged.single().getValue("audio_track").jsonPrimitive.content)
    }

    @Test
    fun namesTheAudioOnceTheServerStreamsAnyway() {
        val (_, asked) = open(PlaybackRequest(1, audioTrack = 2), hls, hls)
        assertNull(asked.first()["audio_track"])
        assertEquals("2", asked.last().getValue("audio_track").jsonPrimitive.content)
        assertEquals("40", asked.last().getValue("start_ms").jsonPrimitive.content)
    }

    @Test
    fun neverTakesAnotherTrackOfTheSameName() {
        val main = PlayResponse.AudioRendition(1, "English (AAC)")
        val commentary = PlayResponse.AudioRendition(2, "English (AAC)")
        val player = listOf(PlayerTrack("a", "English (AAC)", true), PlayerTrack("b", "English (AAC)", true))
        val mainFirst = stream(response().copy(audio = listOf(main, commentary)))
        assertEquals(0, TrackMatcher.audio(mainFirst, 1, player))
        assertNull("The request has to name it", TrackMatcher.audio(mainFirst, 2, player))
        assertEquals(0, TrackMatcher.audio(stream(response().copy(audio = listOf(commentary, main))), 2, player))
    }

    @Test
    fun repackagesFilesThePlayerCannotSeek() {
        val (stream, asked) = open(PlaybackRequest(1, audioTrack = 2), file, hls, probe = ""","has_index":false""")
        assertEquals(Route.REPACKAGED, stream.route)
        assertEquals(listOf("hls_fmp4"), asked.last().caps().strings("delivery"))
        assertEquals("2", asked.last().getValue("audio_track").jsonPrimitive.content)
        assertEquals("40", asked.last().getValue("start_ms").jsonPrimitive.content)
        // Already a stream: nothing to repair.
        open(PlaybackRequest(1), hls, probe = ""","has_index":false""")
    }

    @Test
    fun playsTheOriginalWhenTheServerCannotRepackageIt() = MockWebServer().use { server ->
        server.start()
        val item = title(""","has_index":false""")
        fun open(status: Int): Stream {
            server.enqueue(MockResponse(200, headersOf("Content-Type", "application/json"), file))
            server.enqueue(MockResponse(status, headersOf("Content-Type", "text/plain"), "No."))
            return runBlocking { FluxApi(server.url("/")).open(PlaybackRequest(1), item, tv) }
        }
        assertEquals(Route.ORIGINAL, open(501).route)
        val error = assertThrows(FluxException.Http::class.java) { open(500) }
        assertEquals(500, error.status)
    }

    @Test
    fun neverRepackagesAFileWithoutAPicture() {
        val probe = decodeSample<MediaProbe>(
            """{"chapters":[],"has_index":false,"tracks":[
                {"index":0,"kind":"audio","codec":"aac","default":true,"forced":false,"hearing_impaired":false}]}""",
        )
        assertFalse("The server has no stream for it", tv.needsRepackaging(probe))
    }

    @Test
    fun repackagesDolbyVisionFromBluRays() {
        fun probe(profile: Int) = decodeSample<MediaProbe>(
            """{"chapters":[],"tracks":[{"index":0,"kind":"video","codec":"hevc","default":true,"forced":false,
                "hearing_impaired":false,"hdr":{"format":"dolby_vision","dovi":{"profile":$profile}}}]}""",
        )
        assertTrue(tv.needsRepackaging(probe(7)))
        assertFalse(tv.needsRepackaging(probe(8)))
        assertFalse(tv.copy(video = tv.video.map { it.copy(doviProfiles = listOf(7)) }).needsRepackaging(probe(7)))
    }

    private fun stream(response: PlayResponse) = Stream(response, title().assets.single(), Route.ORIGINAL)

    @Test
    fun findsTheServersTracksInTheOriginalFile() {
        val direct = stream(response(delivery = "progressive_file"))
        val player = listOf(PlayerTrack("0:7", null, true), PlayerTrack("0:2", null, true))
        assertEquals("The plan names track 1", 1, TrackMatcher.audio(direct, null, player))
        assertEquals(0, TrackMatcher.audio(direct, 2, player))
        assertEquals(0, TrackMatcher.audio(direct, 2, listOf(PlayerTrack("7", null, true))))
        assertNull(TrackMatcher.audio(direct, 2, listOf(PlayerTrack("7", null, false))))
        assertNull(TrackMatcher.audio(direct, 5, player))
        assertEquals(1, TrackMatcher.subtitle(direct, 4, listOf(PlayerTrack("1:x", null, true), PlayerTrack("0:9", null, true))))
        assertNull("Track 1 is audio", TrackMatcher.subtitle(direct, 1, player))
    }

    @Test
    fun findsCaptionsBesideAFileAndInsideAStream() {
        val captions = listOf(5, 6, 1048577).map { PlayResponse.SubtitleRendition(it, "The \"English\" one", "eng", "/$it.vtt") }
        val direct = stream(response(delivery = "progressive_file").copy(subtitles = captions))
        val beside = listOf(PlayerTrack("0:3", "English", true), PlayerTrack("1:flux-captions-1048577", "English", true))
        assertEquals(1, TrackMatcher.subtitle(direct, 1048577, beside))
        // As flux-hls's master_playlist writes three captions of one name.
        val inside = listOf("The 'English' one''", "The 'English' one", "The 'English' one'").map { PlayerTrack("s", it, true) }
        val playlist = stream(response().copy(subtitles = captions))
        assertEquals(listOf(1, 2, 0), captions.map { TrackMatcher.subtitle(playlist, it.track, inside) })
        assertNull("Burned in", TrackMatcher.subtitle(playlist, 4, inside))
    }

    @Test
    fun prefersTheBestRenditionTheTvSupports() {
        val stream = stream(response())
        fun player(surround: Boolean) = listOf(
            PlayerTrack("a", "French (AAC)", true), PlayerTrack("b", "English (AAC)", true),
            PlayerTrack("c", "English (E-AC-3)", surround),
        )
        assertEquals(2, TrackMatcher.audio(stream, null, player(true)))
        assertEquals(1, TrackMatcher.audio(stream, 1, player(false)))
        assertEquals(0, TrackMatcher.audio(stream, 2, player(true)))
        assertNull(TrackMatcher.audio(stream, 9, player(true)))
    }

    @Test
    fun retryKeepsTheSelectedTracks() {
        val request = PlaybackRequest(1, 99, audioTrack = 1, subtitleTrack = 3)
        assertEquals(request.copy(startMs = 12_345), request.resumingAt(12_345))
        assertEquals(12_345L, request.resumingAt(12_345).resumingAt(null).startMs)
        assertEquals(0L, request.resumingAt(12_345).resumingAt(0).startMs)
    }

    @Test
    fun interruptionIgnoresAResetClockButPeopleCanSeekToZero() = runTest {
        val sent = mutableListOf<ProgressReport>()
        val writer = ProgressWriter(this) { _, report -> sent += report }
        writer.record("s", null, paused = true)
        assertNull(writer.flush())
        writer.record("s", 600, paused = false)
        writer.flush()?.join()
        writer.record("s", 0, paused = true, interrupted = true)
        writer.flush()?.join()
        assertEquals(ProgressReport(600, true), sent.last())
        writer.record("s", 0, paused = true)
        writer.flush()?.join()
        assertEquals(listOf(600L, 600L, 0L), sent.map { it.positionMs })
    }

    @Test
    fun failureIsVisibleAndRetriedUnlessSuperseded() = runTest {
        for (newer in listOf(false, true)) {
            val sent = mutableListOf<Long>()
            val failures = mutableListOf<Boolean>()
            val writer = ProgressWriter(this, { failures += it }) { _, report ->
                sent += report.positionMs
                if (sent.size == 1) throw IOException("timed out")
            }
            writer.record("s", 50, paused = true)
            writer.flush()?.join()
            assertEquals(listOf(true), failures)
            if (newer) writer.record("s", 20, paused = false)
            writer.flush()?.join()
            assertEquals(listOf(true, false), failures)
            assertEquals(listOf(50L, if (newer) 20L else 50L), sent)
            assertNull(writer.flush())
        }
    }

    @Test
    fun coalescesQueuedReportsAcrossRetriesAndBackwardSeeks() = runTest {
        val sent = mutableListOf<Pair<String, Long>>()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val writer = ProgressWriter(this, { error("A stale failure surfaced") }) { id, report ->
            sent += id to report.positionMs
            if (sent.size == 1) {
                started.complete(Unit)
                resume.await()
                throw IOException("timed out")
            }
        }
        writer.record("first", 50, paused = false)
        started.await()
        writer.record("first", 60, paused = false)
        writer.record("second", 5, paused = true)
        resume.complete(Unit)
        writer.flush()?.join()
        assertEquals(listOf("first" to 50L, "second" to 5L), sent)
        assertNull(writer.flush())
    }

    /** Android's main dispatcher can run a new coroutine before launch returns. */
    @Test
    fun keepsWritingWhenTheDispatcherRunsImmediately() {
        val sent = mutableListOf<Long>()
        val writer = ProgressWriter(CoroutineScope(Dispatchers.Unconfined)) { _, report -> sent += report.positionMs }
        for (position in listOf(1L, 2L, 3L)) writer.record("s", position, paused = false)
        assertEquals(listOf(1L, 2L, 3L), sent)
        assertNull(writer.flush())
    }

    @Test
    fun progressRejectsIdsThatLeaveTheirPath() {
        val api = FluxApi(ServerAddress.parse("https://server.test").origin)
        for (id in listOf("", "..", ".", "../claim", "a%2Fb", "a?redirect", "a b")) {
            assertNotNull(
                assertThrows(id, FluxException.InvalidResource::class.java) {
                    runBlocking { api.reportProgress(id, ProgressReport(0, true)) }
                },
            )
        }
    }

    private fun json(
        start: Long = 0, delivery: String = "hls_fmp4", videoOp: String = "copy", audioOp: String = "copy", subtitles: String = "",
    ) = """
        {"session_id":"1.2-ab.cd","asset_id":1,"url":"/stream","start_ms":$start,"duration_ms":1000,
         "plan":{"delivery":"$delivery","video":{"op":"$videoOp"},"audio":[{"track":1,"op":{"op":"$audioOp"}}],"subtitles":[$subtitles]},
         "audio":[{"track":1,"label":"English (E-AC-3)"},{"track":1,"label":"English (AAC)"},{"track":2,"label":"French (AAC)"}],
         "subtitles":[]}
    """

    private fun response(start: Long = 0, delivery: String = "hls_fmp4", videoOp: String = "copy", audioOp: String = "copy") =
        decodeSample<PlayResponse>(json(start, delivery, videoOp, audioOp))
}
