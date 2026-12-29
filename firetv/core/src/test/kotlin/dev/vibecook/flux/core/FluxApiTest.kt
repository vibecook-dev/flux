package dev.vibecook.flux.core

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FluxApiTest {
    private val server = MockWebServer()

    @Before fun start() = server.start()

    @After fun stop() = server.close()

    private fun respond(answer: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
    }

    private fun json(body: String) = MockResponse(200, headersOf("Content-Type", "application/json"), body)

    private fun text(status: Int, body: String) =
        MockResponse(status, headersOf("Content-Type", "text/plain; charset=utf-8"), body)

    @Test
    fun resourceUrlsStayOnServerAndReplaceWidth() {
        val api = FluxApi(ServerAddress.parse("https://cinema.local").origin)
        assertEquals("https://cinema.local/poster?v=1&w=480", api.resourceUrl("/poster?v=1&w=100", 480).toString())
        assertEquals("https://cinema.local/media/1/file", api.resourceUrl("/media/1/file").toString())
        for (path in listOf(
            "", "//other/a", "https://other/a", "https://cinema.local:8443/b", "http://cinema.local/b",
            "https://user@cinema.local", "/x#y", "/\\other/a", "file:///a",
        )) {
            assertThrows(path, FluxException.InvalidResource::class.java) { api.resourceUrl(path) }
        }
    }

    @Test
    fun artOfUnknownSizeIsNeverEnlarged() {
        val api = FluxApi(ServerAddress.parse("https://cinema.local").origin)
        val provider = ArtRef("/api/v1/art/7", source = "provider")
        assertEquals("640", api.artUrl(provider, 960).queryParameter("w"))
        assertEquals("320", api.artUrl(provider, 320).queryParameter("w"))
        assertEquals("1280", api.artUrl(provider, 1920, backdrop = true).queryParameter("w"))
        assertEquals("960", api.artUrl(provider.copy(width = 1000), 960).queryParameter("w"))
    }

    @Test
    fun mediaRequestsCarryNoKey() = runBlocking {
        respond { MockResponse(200, headersOf("Content-Type", "text/vtt"), "WEBVTT\n") }
        val api = FluxApi(server.url("/"), "key")
        assertEquals("WEBVTT\n", api.captions("/media/1/subtitles/2.vtt"))
        val request = server.takeRequest()
        assertEquals("/media/1/subtitles/2.vtt", request.url.encodedPath)
        assertNull(request.headers["X-Flux-Device"])
    }

    @Test
    fun claimsOnceThenSendsTheKeyAndEscapesQueries() = runBlocking {
        respond { request ->
            when (request.url.encodedPath) {
                "/api/v1/owner/claim" -> json("""{"key":"key"}""")
                "/api/v1/search" -> json("[]")
                "/api/v1/libraries/7/items" -> json("""{"items":[],"next":null,"total":0}""")
                "/api/v1/items/42/watched" -> MockResponse(204)
                else -> text(404, "No such item\n")
            }
        }
        val origin = server.url("/")
        val guest = FluxApi(origin)
        assertThrows(FluxException.InvalidAddress::class.java) { runBlocking { guest.claim("invalid+", "TV") } }
        val api = FluxApi(origin, guest.claim("one-time", "TV"))
        val claim = server.takeRequest()
        assertNull(claim.headers["X-Flux-Device"])
        assertEquals("""{"token":"one-time","name":"TV"}""", claim.body?.utf8())

        api.search("A+B & C")
        val search = server.takeRequest()
        assertEquals("A+B & C", search.url.queryParameter("q"))
        assertTrue("A literal plus is a space to the server", "%2B" in search.url.encodedQuery!!)
        api.items(7, cursor = "a&+é #")
        val items = server.takeRequest()
        assertEquals("a&+é #", items.url.queryParameter("cursor"))
        assertNull(items.url.queryParameter("filter"))
        api.markWatched(42, true)
        val watched = server.takeRequest()
        assertEquals("""{"watched":true}""", watched.body?.utf8())
        for (request in listOf(search, items, watched)) {
            assertEquals("key", request.headers["X-Flux-Device"])
            assertEquals("1", request.headers["X-Flux-Request"])
            assertFalse("one-time" in request.url.toString())
        }

        val missing = assertThrows(FluxException.Http::class.java) { runBlocking { api.item(42) } }
        assertEquals(404, missing.status)
        assertEquals("No such item", missing.message)
    }

    @Test
    fun neverFollowsARedirectWithCredentials() {
        MockWebServer().use { other ->
            other.start()
            respond { MockResponse(307, headersOf("Location", other.url("/").toString())) }
            val api = FluxApi(server.url("/"), "key")
            val error = assertThrows(FluxException.Http::class.java) { runBlocking { api.claim("one-time", "TV") } }
            assertEquals(307, error.status)
            assertEquals(0, other.requestCount)
        }
    }

    @Test
    fun explainsErrorsWithoutShowingMarkup() {
        val answers = mapOf(
            MockResponse(502, headersOf("Content-Type", "text/html"), "<h1>Bad gateway</h1>")
                to "Flux returned HTTP 502.",
            text(421, "misdirected") to
                "Flux doesn't recognize that address. Use the server's own network address or Tailscale name, " +
                "or allow this one on the server with --allow-host (FLUX_ALLOW_HOSTS in Docker).",
            json("<html>") to "This server sent an unexpected response. Check the address and Flux version.",
        )
        for ((answer, message) in answers) {
            respond { answer }
            val error = assertThrows(FluxException::class.java) { runBlocking { FluxApi(server.url("/")).server() } }
            assertEquals(message, error.message)
        }
    }

    /** The server's own samples, which its tests keep equal to its types. */
    @Test
    fun readsTheServersGoldenSamples() {
        val golden = Json.parseToJsonElement(File(System.getProperty("flux.golden")).readText()).jsonObject
        fun samples(name: String) = golden.getValue("samples").jsonObject.getValue(name).toString()
        assertEquals("owner", decodeSample<ServerInfo>(samples("ServerInfo")).you?.role)
        assertEquals(10, decodeSample<Library>(samples("Library")).itemCount)
        assertEquals(1000L, decodeSample<Home>(samples("Home")).continueWatching.first().progress?.positionMs)
        assertEquals(emptyList<MediaAsset>(), decodeSample<ItemPage>(samples("PageItemSummary")).items.first().assets)
        assertEquals(4, decodeSample<FolderPage>(samples("FolderPage")).folders.first().itemCount)
        val asset = decodeSample<MediaItem>(samples("ItemDetail")).assets.first()
        assertTrue(asset.probe!!.tracks.first().isDefault)
        assertEquals(1L, asset.probe.tracks.first().id)
        assertEquals(8, asset.probe.tracks.first().hdr?.dovi?.profile)
        assertEquals(1048580, asset.subtitleFiles.first().track)
        val play = decodeSample<PlayResponse>(samples("PlayResponse"))
        assertEquals("copy", play.plan.video.op)
        assertEquals(2, play.audio.count { it.track == play.plan.audio.first().track })
        assertEquals("/media/p1/s/2.vtt", play.subtitles.first().url)
        assertTrue(play.losesSubtitle(3))
        assertFalse(play.losesSubtitle(2))
    }
}
