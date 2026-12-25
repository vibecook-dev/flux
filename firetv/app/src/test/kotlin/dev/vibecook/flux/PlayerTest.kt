package dev.vibecook.flux

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
import androidx.annotation.OptIn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers

/** Watching a film with a remote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television-xhdpi-notouch-dpad")
class PlayerTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val decoders = FakeDecoders()

    @get:Rule
    val flux = FakeFlux()

    private val tv = Remote(compose)
    private val pausedButton = hasText("Play") and !hasText("Pause")
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val audio get() = shadowOf(context.getSystemService(AudioManager::class.java))
    private val pictureSubtitles =
        """,{"index":2,"id":3,"kind":"subtitle","codec":"pgs","language":"eng","default":false,"forced":false,"hearing_impaired":false}"""

    @After
    fun stop() {
        tv.close()
    }

    /** Presses Play on Home, without waiting for the film. */
    private fun startFilm() {
        tv.open(flux.address)
        tv.waitForFocus(hasText("Play"))
        tv.press(KEYCODE_DPAD_CENTER)
    }

    private fun openFilm() {
        startFilm()
        tv.waitForFocus(hasText("Pause"))
    }

    private fun watchToTheEnd() {
        openFilm()
        tv.press(KEYCODE_DPAD_UP)
        repeat(6) { tv.press(KEYCODE_DPAD_RIGHT) }
        tv.waitForFocus(hasText("Back"))
        assertTrue(tv.has(hasText("Finished")))
    }

    @Test
    @Config(sdk = [25, 28, 30, 36])
    fun playsAFilmAndSavesThePosition() {
        openFilm()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT) // Ten seconds on.
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitFor(pausedButton)
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Play"))
        val last = flux.reports.last()
        assertEquals("/api/v1/sessions/s1/progress", last.path)
        assertTrue("${last.positionMs} is where it stopped", last.positionMs in 10_000..59_000)
    }

    @Test
    fun aFilmThatOpensBehindTheLauncherWaits() {
        flux.hold("/api/v1/play")
        startFilm()
        tv.waitUntil("the request") { "/api/v1/play" in flux.requests }
        tv.leave()
        flux.release("/api/v1/play")
        tv.waitFrames(100)
        assertTrue("Holds no decoder in the background", "/clip.mp4" !in flux.requests)

        tv.comeBack()
        tv.waitForFocus(pausedButton)
        assertTrue(flux.reports.all { it.paused && it.positionMs == 0L })
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitUntil("the film") { tv.isPlaying }
    }

    @Test
    fun homePausesAndKeepsThePlace() {
        openFilm()
        tv.press(KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT)
        tv.leave()
        tv.waitFrames(30)
        val left = flux.reports.last()
        assertTrue(left.paused)
        tv.comeBack()
        tv.waitFor(pausedButton)
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitUntil("the film") { tv.isPlaying }
        assertTrue(compose.runOnIdle { tv.player.currentPosition } >= left.positionMs)
    }

    @Test
    fun watchesAgainAfterTheAppWasInTheBackground() {
        watchToTheEnd()
        tv.leave()
        tv.waitFrames(10)
        tv.comeBack()
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitUntil("the film") { tv.isPlaying }
        assertFalse(tv.has(hasText("Finished")))
    }

    /** The buttons and Alexa reach the player without the "Finished" screen. */
    @Test
    fun rewindsAFinishedFilmAfterTheAppWasInTheBackground() {
        watchToTheEnd()
        tv.leave()
        tv.waitFrames(10)
        flux.fails = { it == "/clip.mp4" }
        tv.comeBack()
        tv.waitFrames(60)
        assertTrue("Loads nothing yet", tv.has(hasText("Finished")))
        flux.fails = { false }
        compose.runOnUiThread { tv.player.seekBack() }
        tv.waitForFocus(pausedButton)
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitUntil("the film") { tv.isPlaying }
    }

    @Test
    fun aPlayCommandLeavesTheFinishedScreen() = playCommandOnFinished(inBackground = false)

    @Test
    fun aPlayCommandLeavesTheFinishedScreenAfterTheAppWasInTheBackground() = playCommandOnFinished(inBackground = true)

    @OptIn(UnstableApi::class)
    private fun playCommandOnFinished(inBackground: Boolean) {
        watchToTheEnd()
        if (inBackground) {
            tv.leave()
            tv.waitFrames(10)
            tv.comeBack()
        }
        val before = flux.reports.size
        compose.runOnUiThread { Util.handlePlayButtonAction(tv.player) }
        tv.waitUntil("the film") { tv.isPlaying }
        assertFalse(tv.has(hasText("Finished")))
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitUntil("a report") { flux.reports.size > before && flux.reports.last().paused }
        assertTrue(flux.reports.drop(before).all { it.positionMs < 60_000 })
    }

    @Test
    fun aMenuDoesNotComeBackAfterTheEnd() {
        flux.moreTracks = pictureSubtitles
        openFilm()
        tv.press(KEYCODE_DPAD_RIGHT)
        tv.waitForFocus(hasText("Subtitles"))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Off"))
        compose.runOnUiThread { tv.player.seekTo(59_000) }
        tv.waitForFocus(hasText("Back"))
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitUntil("the film") { tv.isPlaying }
        assertFalse(tv.has(hasText("Off")))
    }

    @Test
    fun asksWhatToDoWhenThePositionCannotBeSaved() {
        openFilm()
        tv.press(KEYCODE_BACK) // Hides the controls.
        flux.fails = { it.endsWith("/progress") }
        tv.press(KEYCODE_BACK)
        tv.waitForFocus(hasText("Retry"))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Retry"))
        assertFalse(tv.isPlaying)
        tv.press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Play"))
    }

    @Test
    fun aKeyBringsTheControlsBackWhileTheyFade() {
        openFilm()
        compose.mainClock.autoAdvance = false
        tv.pressOnce(KEYCODE_BACK)
        tv.waitFrames(10)
        assertTrue("Still fading", tv.has(hasContentDescription("Position")))
        tv.pressOnce(KEYCODE_DPAD_CENTER)
        tv.waitFrames(60)
        compose.mainClock.autoAdvance = true
        tv.waitForFocus(pausedButton)
    }

    @Test
    fun theFilmDoesNotWaitForItsSubtitles() {
        flux.morePlay = ""","subtitles":[{"track":2,"label":"English","language":"eng","url":"/captions.vtt","forced":true}]"""
        flux.moreTracks =
            """,{"index":2,"id":3,"kind":"subtitle","codec":"subrip","language":"eng","default":false,"forced":true,"hearing_impaired":false}"""
        flux.hold("/captions.vtt")
        openFilm()
        tv.waitUntil("the subtitles' request") { "/captions.vtt" in flux.requests }
        tv.waitUntil("the film") { tv.isPlaying }
        flux.release("/captions.vtt")
        tv.waitUntil("a line") { showsALine() }

        // The server may have to collect the lines again by now.
        flux.hold("/captions.vtt")
        tv.leave()
        tv.waitFrames(10)
        tv.comeBack()
        tv.waitFor(pausedButton)
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitUntil("the film") { tv.isPlaying }
        tv.waitUntil("a line") { showsALine() }
        assertEquals(1, flux.requests.count { it == "/captions.vtt" })
    }

    private fun showsALine() = compose.runOnIdle { tv.player.currentCues.cues.any { it.text.toString() == "A line" } }

    @Test
    fun asksForAnotherStreamWhenThePlayerLacksThePlannedSound() {
        flux.soundId = 9
        startFilm()
        tv.waitUntil("another stream") { flux.requests.count { it == "/api/v1/play" } == 2 }
    }

    /** Alexa lies over the app and takes the sound, in either order. */
    @Test
    fun theFilmGoesOnAfterAlexa() {
        openFilm()
        tv.waitUntil("the film") { tv.isPlaying }
        for (soundFirst in listOf(true, false)) {
            if (soundFirst) loseTheSound()
            tv.cover()
            tv.waitFrames(20)
            assertFalse(tv.isPlaying)
            if (!soundFirst) loseTheSound()
            tv.comeBack()
            tv.waitUntil("the film") { tv.isPlaying }
        }
    }

    private fun loseTheSound() {
        val request = audio.lastAudioFocusRequest.audioFocusRequest
        val listener = ReflectionHelpers.callInstanceMethod<AudioManager.OnAudioFocusChangeListener>(request, "getOnAudioFocusChangeListener")
        compose.runOnUiThread { listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS) }
        tv.waitFrames(20)
    }

    @Test
    fun aPausedFilmStaysPausedAfterAlexa() {
        openFilm()
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitForFocus(pausedButton)
        repeat(2) {
            tv.cover()
            tv.waitFrames(20)
            if (it == 0) loseTheSound() // The second request must not start it either.
            tv.comeBack()
            tv.waitFrames(60)
            assertFalse(tv.isPlaying)
        }

        // So does one that lost its headphones in the meantime.
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitUntil("the film") { tv.isPlaying }
        tv.cover()
        tv.waitFrames(20)
        compose.runOnUiThread { context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
        tv.waitFrames(20)
        tv.comeBack()
        tv.waitFrames(60)
        assertFalse(tv.isPlaying)
    }

    @Test
    fun aFilmPausedByVoiceStaysPaused() {
        openFilm()
        tv.waitUntil("the film") { tv.isPlaying }
        tv.cover()
        tv.waitFrames(20)
        loseTheSound()
        val sessions = ReflectionHelpers.getStaticField<Map<String, MediaSession>>(MediaSession::class.java, "SESSION_ID_TO_SESSION_MAP")
        compose.runOnUiThread { sessions.values.single().player.pause() }
        tv.comeBack()
        tv.waitFrames(60)
        assertFalse(tv.isPlaying)

        // Also after the next request.
        tv.cover()
        tv.waitFrames(20)
        tv.comeBack()
        tv.waitFrames(60)
        assertFalse(tv.isPlaying)
    }

    @Test
    fun aFinishedFilmStaysFinishedAfterAlexa() {
        watchToTheEnd()
        tv.cover()
        tv.waitFrames(20)
        tv.comeBack()
        tv.waitFrames(60)
        assertTrue(tv.has(hasText("Finished")))
        assertFalse(tv.isPlaying)
    }

    @Test
    fun theFilmStopsWithoutAScreenAlsoWithHeadphones() {
        val hdmi = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_HDMI).build()
        val headphones = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        audio.setOutputDevices(listOf(hdmi, headphones))
        openFilm()
        tv.waitUntil("the film") { tv.isPlaying }
        compose.runOnUiThread { audio.removeOutputDevice(hdmi, true) }
        tv.waitFor(pausedButton)
        assertFalse(tv.isPlaying)
    }

    @Test
    fun aPausedFilmStaysPausedWhenItNeedsAnotherStream() {
        flux.moreTracks = pictureSubtitles
        openFilm()
        tv.press(KEYCODE_MEDIA_PLAY_PAUSE)
        tv.waitForFocus(pausedButton)
        flux.videoPlan = """{"op":"copy","burn_subtitle":2}"""
        tv.press(KEYCODE_DPAD_RIGHT)
        tv.waitForFocus(hasText("Subtitles"))
        tv.press(KEYCODE_DPAD_CENTER)
        tv.waitForFocus(hasText("Off"))
        tv.press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
        tv.waitUntil("another stream") { flux.requests.count { it == "/api/v1/play" } == 2 }
        tv.waitFor(pausedButton)
        assertFalse(tv.isPlaying)
    }
}
