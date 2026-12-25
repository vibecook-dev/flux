package dev.vibecook.flux

import android.content.Context
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The whole app, used with nothing but a remote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television-xhdpi-notouch-dpad")
class AppTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val flux = FakeFlux()

    @get:Rule
    val otherFlux = FakeFlux()

    private val tv = Remote(compose)
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val savedOrigin get() = context.getSharedPreferences("server", Context.MODE_PRIVATE).getString("origin", null)

    @After
    fun stop() {
        tv.close()
    }

    private fun openHome() {
        tv.open(flux.address)
        tv.waitForFocus(hasText("Play"))
    }

    private fun title(name: String) = hasContentDescription(name, substring = true)

    /** Opens the address field and presses the keyboard's button. */
    private fun connectTo(address: String) {
        tv.waitForFocus(title("Server address"))
        tv.press(KEYCODE_DPAD_CENTER)
        compose.onNode(isFocused()).performTextReplacement("http://")
        compose.onNode(isFocused()).performTextInput(address) // After the "http://" that is there.
        compose.onNode(isFocused()).performImeAction()
    }

    @Test
    @Config(sdk = [25, 28, 30, 36])
    fun connectsToATypedAddress() {
        tv.open(null)
        connectTo(flux.address)
        tv.waitForFocus(hasText("Play"))
        assertEquals(flux.address, savedOrigin)
    }

    @Test
    fun saysWhenTheServerCannotBeSaved() {
        tv.open(null)
        val folder = File(context.applicationInfo.dataDir, "shared_prefs")
        folder.deleteRecursively()
        folder.writeText("Not a folder")
        connectTo(flux.address)
        tv.waitFor(hasText("couldn't save the change", substring = true))
        assertEquals(null, savedOrigin)

        folder.delete()
        connectTo(flux.address)
        tv.waitForFocus(hasText("Play"))
        assertTrue(flux.address in File(folder, "server.xml").readText())
    }

    @Test
    fun leavingTheConnectPageStopsTheAttempt() {
        otherFlux.hold("/api/v1/server")
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Refresh"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        connectTo(otherFlux.address)
        tv.waitUntil("a request") { otherFlux.requests.isNotEmpty() }
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Change server"))
        otherFlux.release("/api/v1/server")
        tv.waitFrames(30)
        assertTrue(tv.has(hasText("Change server")))
        assertEquals(flux.address, savedOrigin)
    }

    @Test
    @Config(sdk = [25, 28, 30, 36])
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
    @Config(sdk = [25, 28, 30, 36])
    fun backReturnsToTheSameCard() {
        openHome()
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_RIGHT)
        tv.waitForFocus(title("Perihelion"))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(title("Perihelion"))
    }

    @Test
    @Config(sdk = [25, 28, 30, 36])
    fun theSearchFieldKeepsTheFocusWhenTheKeyboardCloses() {
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(title("Search all libraries"))
        tv.press(KEYCODE_DPAD_CENTER)
        compose.onNode(isFocused()).performTextReplacement("equi")
        compose.onNode(isFocused()).performImeAction()
        tv.waitFor(title("Equinox"))
        tv.waitForFocus(hasContentDescription("Search all libraries. equi"))
        tv.press(KEYCODE_DPAD_DOWN)
        tv.waitForFocus(title("Equinox"))
    }

    @Test
    fun homeIsUpToDateAfterComingBack() {
        openHome()
        tv.leave()
        flux.newest = 2
        tv.comeBack()
        tv.waitUntil("another request") { flux.requests.count { it == "/api/v1/home" } == 2 }
        tv.waitFor(hasText("Equinox"))
        tv.waitForFocus(hasText("Play"))
    }

    @Test
    fun marksAShowWatched() {
        openHome()
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN)
        tv.waitForFocus(title("Afterglow"))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Mark watched"))
        flux.hold("/api/v1/items/1000/watched")
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Cancel"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitFrames(20)
        flux.release("/api/v1/items/1000/watched")
        tv.waitForFocus(hasText("Mark unwatched"))
    }

    @Test
    fun aFilteredListKeepsItsPlace() {
        flux.filmCount = 100
        openLibrary()
        tv.waitForFocus(title("Solstice"))
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("All"))
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Show: Unwatched"))
        tv.waitFor(title("Solstice"))
        while (true) { // Beyond the first page, which has 60.
            val before = focusedFilm()
            if (before > 70) break
            tv.press(KEYCODE_DPAD_DOWN)
            tv.waitUntil("the row below $before") { focusedFilm() > before }
        }
        val film = title("Film ${focusedFilm()}")
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitFor(hasText("Mark unwatched"))

        flux.hold("/api/v1/libraries/1/items")
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(film)
        flux.release("/api/v1/libraries/1/items")
        tv.waitUntil("the film to leave the list") { !tv.has(film) }
        tv.waitForFocus(title("Film "))
        assertTrue("${focusedFilm()} is close to it", focusedFilm() > 60)
    }

    @Test
    fun aFilteredListKeepsItsPlaceWhenTheServerIsFast() {
        flux.filmCount = 50
        openLibrary()
        tv.waitForFocus(title("Solstice"))
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("All"))
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Show: Unwatched"))
        tv.waitFor(title("Solstice"))
        while (focusedFilm() < 20) {
            val before = focusedFilm()
            tv.press(KEYCODE_DPAD_DOWN)
            tv.waitUntil("the row below $before") { focusedFilm() > before }
        }
        val film = title("Film ${focusedFilm()}")
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitFor(hasText("Mark unwatched"))
        compose.mainClock.autoAdvance = false // One frame at a time, or the page is old before the answer comes.
        flux.hold("/api/v1/libraries/1/items")
        tv.pressOnce(KEYCODE_BACK)
        tv.waitForFocus(film)
        flux.release("/api/v1/libraries/1/items")
        tv.waitUntil("the film to leave the list") { !tv.has(film) }
        compose.mainClock.autoAdvance = true
        tv.waitForFocus(title("Film "))
        assertTrue("${focusedFilm()} is close to it", focusedFilm() > 10)
    }

    /** The number of the film that has the focus, or 0. */
    private fun focusedFilm(): Int {
        val names = compose.onAllNodes(isFocused()).fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription) }
        return names.flatten().firstNotNullOfOrNull { Regex("^Film (\\d+)").find(it) }?.groupValues?.get(1)?.toInt() ?: 0
    }

    @Test
    fun anEmptyLibraryStillHasTheFocus() {
        flux.filmCount = 0
        openLibrary()
        tv.waitFor(hasText("No titles yet"))
        tv.waitForFocus(hasText("Sort", substring = true))
        assertFalse(tv.has(title("Solstice")))
    }

    @Test
    fun homeGoesBackToItsStartWhenTheFocusedCardIsGone() {
        openHome()
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_DOWN)
        tv.waitForFocus(title("Afterglow"))
        tv.leave()
        flux.lastRow = 5
        tv.waitFrames(5)
        tv.comeBack()
        tv.waitUntil("the card to go") { !tv.has(title("Afterglow")) }
        tv.waitForFocus(hasText("Play"))
    }

    @Test
    fun saysWhenTheServerCannotBeForgotten() {
        openHome()
        val folder = File(context.applicationInfo.dataDir, "shared_prefs")
        folder.deleteRecursively()
        folder.writeText("Not a folder")
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Refresh"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Cancel"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitFor(hasText("couldn't save the change", substring = true))
        tv.waitForFocus(hasText("Forget server"))
    }

    @Test
    fun aScreenReaderHearsTheEpisodeNumber() {
        flux.started = listOf(1, 2).joinToString { number ->
            """{"id":5$number,"title":"Night $number","parent_title":"Long Show","subtitle":"S1 E$number","kind":"episode","available":true,
                "badges":[],"added_at":0,"duration_ms":3000000,
                "progress":{"position_ms":600000,"duration_ms":3000000,"watched":false,"updated_at":0}}"""
        }
        tv.open(flux.address)
        tv.waitForFocus(hasText("Resume"))
        tv.press(KEYCODE_DPAD_DOWN)
        tv.waitForFocus(hasContentDescription("Long Show, S1 E2, Night 2, 40m left") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun foldersKeepTheFocusInTheList() {
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Films"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("First"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Second/First"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(title("Solstice"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Second/Second"))
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Second"))
    }

    @Test
    fun tryingAgainOpensTheFirstEntry() {
        val path = "/api/v1/libraries/2/folders"
        flux.fails = { it == path }
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Films"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Try again"))
        flux.fails = { false }
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("First"))
    }

    private fun openLibrary() {
        openHome()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Films"))
        tv.press(KEYCODE_DPAD_CENTER)
    }
}
