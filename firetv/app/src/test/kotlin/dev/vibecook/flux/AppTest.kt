package dev.vibecook.flux

import android.content.Context
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The whole app, used with nothing but a remote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [25, 28, 30, 36], qualifiers = "w960dp-h540dp-land-television-xhdpi-notouch-dpad")
class AppTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val decoders = FakeDecoders()

    private val tv = Remote(compose)
    private val flux = FakeFlux()

    @Before
    fun start() = flux.server.start()

    @After
    fun stop() {
        tv.close()
        flux.server.close()
    }

    private fun openHome() {
        tv.open(flux.address)
        tv.waitForFocus(hasText("Play"))
    }

    @Test
    fun connectsToATypedAddress() {
        tv.open(null)
        tv.waitForFocus(hasContentDescription("Server address", substring = true))
        tv.press(KEYCODE_DPAD_CENTER)
        compose.onNode(isFocused()).performTextInput(flux.address) // After the "http://" that is there.
        compose.onNode(isFocused()).performImeAction()
        tv.waitForFocus(hasText("Play"))
        val saved = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("server", Context.MODE_PRIVATE)
        assertEquals(flux.address, saved.getString("origin", null))
    }

    @Test
    fun theTabBarAndThePageShareTheFocus() {
        openHome()
        tv.press(KEYCODE_DPAD_UP)
        tv.waitForFocus(hasText("Home"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_DOWN)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Films"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Play"))
    }

    @Test
    fun backReturnsToTheSameCard() {
        openHome()
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT)
        tv.waitForFocus(hasContentDescription("Perihelion", substring = true))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasContentDescription("Perihelion", substring = true))
    }

    @Test
    fun theSearchFieldKeepsTheFocusWhenTheKeyboardCloses() {
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasContentDescription("Search all libraries", substring = true))
        tv.press(KEYCODE_DPAD_CENTER)
        compose.onNode(isFocused()).performTextReplacement("equi")
        compose.onNode(isFocused()).performImeAction()
        tv.waitFor(hasContentDescription("Equinox", substring = true))
        tv.waitForFocus(hasContentDescription("Search all libraries. equi"))
        tv.press(KEYCODE_DPAD_DOWN)
        tv.waitForFocus(hasContentDescription("Equinox", substring = true))
    }

    @Test
    fun playsAFilmAndSavesThePosition() {
        openHome()
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Pause"))
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT) // Ten seconds on.
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitFor(hasText("Play"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Play") and !hasText("Pause"))
        val (path, body) = flux.reports.last()
        assertEquals("/api/v1/sessions/s1/progress", path)
        val position = Regex("\"position_ms\":(\\d+)").find(body)!!.groupValues[1].toLong()
        assertTrue("$position is where it stopped", position in 10_000..60_000)
    }
}

/** A server with three films, all of them the same clip. */
private class FakeFlux {
    /** The path and body of every progress report. */
    val reports = CopyOnWriteArrayList<Pair<String, String>>()
    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
    }
    val address get() = server.url("/").toString().removeSuffix("/")

    private val clip = FakeFlux::class.java.getResourceAsStream("/clip.mp4")!!.use { it.readBytes() }

    private fun answer(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        return when {
            path == "/api/v1/server" -> json("""{"name":"Fake","version":"1","path":"lan"}""")
            path == "/api/v1/libraries" -> json("[$FILMS]")
            path == "/api/v1/home" -> json(
                """{"continue_watching":[],"recently_added":[${film(1)},${film(2)},${film(3)}],
                    "rows":[{"title":"Films","library_id":1,"items":[${film(2)},${film(3)}]},{"title":"More","items":[${film(3)}]}]}""",
            )
            path == "/api/v1/search" -> json("[${film(2)}]")
            path.endsWith("/children") -> json("[]")
            path.startsWith("/api/v1/items/") -> json(film(path.substringAfterLast('/').toInt(), DETAILS))
            path == "/api/v1/play" -> json(PLAY)
            path.endsWith("/progress") -> {
                reports += path to request.body!!.utf8()
                MockResponse(204)
            }
            path == "/clip.mp4" -> MockResponse.Builder().code(200).addHeader("Content-Type", "video/mp4").body(Buffer().write(clip)).build()
            else -> MockResponse(404)
        }
    }

    private fun json(body: String) = MockResponse(200, headersOf("Content-Type", "application/json"), body)

    private fun film(id: Int, details: String = "") =
        """{"id":$id,"kind":"movie","title":"${TITLES[id - 1]}","available":true,"badges":[],"added_at":0,"duration_ms":60000$details}"""

    private companion object {
        val TITLES = listOf("Solstice", "Equinox", "Perihelion")
        const val FILMS = """{"id":1,"name":"Films","kind":"movies","item_count":3,"roots":[{"path":"/films","available":true}],
            "scan":{"state":"idle","files_seen":3,"files_probed":3,"dirs_unavailable":0}}"""
        const val DETAILS = ""","assets":[{"id":1,"path":"clip.mp4","size":1,"container":"mp4","label":"180p","available":true,
            "probe":{"chapters":[],"tracks":[
             {"index":0,"id":1,"kind":"video","codec":"h264","default":true,"forced":false,"hearing_impaired":false},
             {"index":1,"id":2,"kind":"audio","codec":"aac","channels":2,"default":true,"forced":false,"hearing_impaired":false}]}}]"""
        const val PLAY = """{"session_id":"s1","asset_id":1,"url":"/clip.mp4","start_ms":0,"duration_ms":60000,
            "plan":{"delivery":"progressive_file","video":{"op":"copy"},"audio":[{"track":1,"op":{"op":"copy"}}]}}"""
    }
}
