package dev.vibecook.flux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.printToString
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Duration
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

/** The app on a Fire TV: opens it, presses its remote's buttons and waits for what they do. */
class Remote(private val compose: ComposeTestRule) {
    private var scenario: ActivityScenario<MainActivity>? = null

    /** Opens the app as it is after connecting to [server] once, or as new. */
    fun open(server: String?) {
        val application = ApplicationProvider.getApplicationContext<Context>()
        application.getSharedPreferences("server", Context.MODE_PRIVATE).edit().putString("origin", server).commit()
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        if (Build.VERSION.SDK_INT >= 28) loadImageDecoder()
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    fun close() = scenario?.close()

    /** The Home button: the app stays in memory. */
    fun leave() {
        scenario!!.moveToState(Lifecycle.State.CREATED)
    }

    /** Something lies over a part of the app. */
    fun cover() {
        scenario!!.moveToState(Lifecycle.State.STARTED)
    }

    fun comeBack() {
        scenario!!.moveToState(Lifecycle.State.RESUMED)
    }

    /** The player on the screen. Use it on the main thread. */
    val player: Player
        get() {
            lateinit var player: Player
            scenario!!.onActivity { activity ->
                fun find(view: View): PlayerView? = view as? PlayerView
                    ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::find)
                player = find(activity.window.decorView)!!.player!!
            }
            return player
        }

    val isPlaying: Boolean get() = compose.runOnIdle { player.isPlaying }

    /**
     * Robolectric's native library aborts the JVM when it first reads image
     * files on several threads at once, which is how artwork loads.
     */
    @RequiresApi(28)
    private fun loadImageDecoder() {
        val file = File.createTempFile("pixel", ".png")
        file.outputStream().use { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
        file.delete()
    }

    fun press(vararg keys: Int) {
        for (key in keys) {
            pressOnce(key)
            compose.waitForIdle()
        }
    }

    /** Without waiting for animations to end. */
    fun pressOnce(key: Int) = compose.runOnUiThread {
        val window = topWindow()
        val time = SystemClock.uptimeMillis()
        window.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0))
        window.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, key, 0))
    }

    /** An open menu is a window over the activity's. */
    private fun topWindow(): View {
        val manager = Class.forName("android.view.WindowManagerGlobal")
        val windows = ReflectionHelpers.getField<List<View>>(manager.getMethod("getInstance").invoke(null), "mViews")
        return windows.last { it.isShown }
    }

    /** Time passes for the app while it waits for a server that needs real time. */
    fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) {
                val screen = compose.onAllNodes(isRoot()).printToString(maxDepth = Int.MAX_VALUE)
                throw ComposeTimeoutException("Still waiting for: $what\n$screen")
            }
            frame()
            compose.waitForIdle()
        }
    }

    /** Also passes time for an app that isn't on the screen, which draws no frames. */
    fun waitFrames(count: Int) = repeat(count) {
        frame()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun frame() {
        Thread.sleep(5)
        ShadowSystemClock.advanceBy(Duration.ofMillis(16))
        compose.mainClock.advanceTimeByFrame()
    }

    fun waitFor(matcher: SemanticsMatcher) = waitUntil(matcher.description) { has(matcher) }

    fun waitForFocus(matcher: SemanticsMatcher) = waitFor(matcher and isFocused())

    fun has(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
}
