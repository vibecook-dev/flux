package dev.vibecook.flux.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.MediaTime
import dev.vibecook.flux.core.PlaybackRequest
import dev.vibecook.flux.core.ProgressWriter
import dev.vibecook.flux.core.audioOptions
import dev.vibecook.flux.core.subtitleOptions
import dev.vibecook.flux.ui.Choice
import dev.vibecook.flux.ui.ChoiceDialog
import dev.vibecook.flux.ui.FluxButton
import dev.vibecook.flux.ui.Icons
import dev.vibecook.flux.ui.Message
import dev.vibecook.flux.ui.Overscan
import dev.vibecook.flux.ui.Page
import dev.vibecook.flux.ui.Palette
import dev.vibecook.flux.ui.Spinner
import dev.vibecook.flux.ui.Tag
import dev.vibecook.flux.ui.Type
import dev.vibecook.flux.ui.choice
import dev.vibecook.flux.ui.remembersFocus
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the controls stay after the last key while a film plays. */
private const val CONTROLS_MS = 4_000L

/** Presses closer together than this count as one skip on the screen. */
private const val SKIP_PAUSE_MS = 900L

/** Longer than a server takes that already knows the file. */
private const val SLOW_MS = 8_000L

class PlayerPage(private val session: Session, private val item: MediaItem, private val request: PlaybackRequest) : Page() {
    private var unsaved by mutableStateOf(false)

    // In the app's scope: "Close anyway" must not cancel a report on its way.
    private val writer = ProgressWriter(session.scope, { unsaved = it }) { id, report -> session.api.reportProgress(id, report) }

    /** Null until the user leaves. */
    private var closing by mutableStateOf<Job?>(null)

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val player = remember { PlayerSession(context, session.api, item, request, writer, scope) }
        DisposableEffect(player) { onDispose { player.release() } }
        // Alexa pauses the app without stopping it.
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { player.cover() }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { player.uncover() }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player.suspend() }
        LifecycleEventEffect(Lifecycle.Event.ON_START) { player.resume() }

        val controls = remember { Controls(player, scope) }
        BackHandler {
            when {
                closing != null -> leave()
                controls.visible && player.state == PlayerSession.State.Playing && player.playing -> controls.hide()
                else -> close(player, scope)
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                { PlayerView(it).apply { useController = false; isFocusable = false; this.player = player.player } },
                Modifier.fillMaxSize(),
                update = { it.keepScreenOn = player.playing && player.state == PlayerSession.State.Playing },
            )
            // Not under "Couldn't save your place", which needs the focus.
            if (closing == null) when (val state = player.state) {
                PlayerSession.State.Opening -> Opening()
                PlayerSession.State.Playing -> Playing(player, controls)
                PlayerSession.State.Ended -> Message("Finished", item.title) {
                    FluxButton("Back", Modifier.remembersFocus("back", first = true)) { close(player, scope) }
                    FluxButton("Watch again", Modifier.remembersFocus("again"), Icons.restart, onClick = player::watchAgain)
                }
                is PlayerSession.State.Failed -> Message("Playback stopped", state.message) {
                    FluxButton("Try again", Modifier.remembersFocus("retry", first = true), Icons.restart, primary = true, onClick = player::retry)
                    FluxButton("Back", Modifier.remembersFocus("back")) { close(player, scope) }
                }
            }
            when {
                closing != null -> Closing(player, scope)
                unsaved -> Tag("Progress didn’t sync", Modifier.align(Alignment.TopEnd).padding(Overscan.horizontal, Overscan.vertical))
            }
        }
    }

    @Composable
    private fun BoxScope.Opening() {
        var slow by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(SLOW_MS)
            slow = true
        }
        Spinner(Modifier.align(Alignment.Center))
        if (slow) {
            Text(
                "Still opening. The first time a large file plays, Flux may have to read all of it.",
                Modifier.align(Alignment.Center).padding(top = 120.dp).semantics { liveRegion = LiveRegionMode.Polite }, Palette.textDim,
            )
        }
    }

    /** Waits for the last report, so Home shows the new position. */
    private fun close(player: PlayerSession, scope: CoroutineScope) {
        player.close()
        closing?.cancel() // Or it takes the new attempt for a success, and leaves.
        closing = scope.launch {
            writer.flush()?.join()
            if (!unsaved) leave()
        }
    }

    private fun leave() {
        if (session.navigator.current !== this) return
        session.recordWatch(item)
        session.navigator.back()
    }

    @Composable
    private fun Closing(player: PlayerSession, scope: CoroutineScope) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.85f))) {
            if (unsaved) {
                Message("Couldn’t save your place", "Flux didn’t answer.") {
                    FluxButton("Retry", Modifier.remembersFocus("save", first = true), primary = true) { close(player, scope) }
                    FluxButton("Close anyway", Modifier.remembersFocus("leave"), onClick = ::leave)
                }
            } else {
                Spinner(Modifier.align(Alignment.Center))
            }
        }
    }

    /** The picture has the focus until a key brings up the controls. */
    @Composable
    private fun BoxScope.Playing(player: PlayerSession, controls: Controls) {
        val picture = remember { FocusRequester() }
        // Or a menu that was open at the end is there again in the next stream.
        DisposableEffect(Unit) { onDispose { controls.menu = null } }
        LaunchedEffect(controls.visible) { if (!controls.visible) picture.requestFocus() }
        // Something other than a key may have paused it, and a still picture doesn't say so.
        LaunchedEffect(player.playing) { if (!player.playing) controls.show() }
        LaunchedEffect(controls.visible, controls.lastKey, player.playing, controls.menu) {
            if (!player.playing || controls.menu != null) return@LaunchedEffect
            delay(CONTROLS_MS)
            controls.hide()
        }
        Box(Modifier.fillMaxSize().onPreviewKeyEvent(controls::onKey)) {
            // Beside the controls: Back would first move the focus to a parent of theirs.
            Box(Modifier.fillMaxSize().focusRequester(picture).semantics { contentDescription = item.title }.focusable())
            if (player.buffering) Spinner(Modifier.align(Alignment.Center))
            controls.skipped?.let { Skipped(it) }
            AnimatedVisibility(controls.visible, Modifier.fillMaxSize(), fadeIn(), fadeOut()) { Overlay(player, controls) }
        }
        Menus(player, controls)
    }

    @Composable
    private fun BoxScope.Skipped(milliseconds: Long) {
        val sign = if (milliseconds < 0) "−" else "+"
        Text(
            "$sign${abs(milliseconds) / 1000} s",
            Modifier.align(if (milliseconds < 0) Alignment.CenterStart else Alignment.CenterEnd).padding(horizontal = 72.dp)
                .background(Palette.canvas.copy(alpha = 0.8f), CircleShape).padding(horizontal = 20.dp, vertical = 10.dp),
            style = Type.heading,
        )
    }

    @Composable
    private fun Overlay(player: PlayerSession, controls: Controls) {
        var position by remember { mutableLongStateOf(player.player.currentPosition) }
        LaunchedEffect(player) {
            while (true) {
                position = player.player.currentPosition
                delay(250)
            }
        }
        val duration = player.durationMs
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.7f), 0.3f to Color.Transparent,
                    0.55f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.85f),
                ),
            ).padding(horizontal = Overscan.horizontal, vertical = Overscan.vertical),
        ) {
            Column(Modifier.align(Alignment.TopStart)) {
                item.parentTitle?.takeIf { it != item.title }?.let { Text(it, color = Palette.textDim, style = Type.label) }
                Text(item.title, style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                player.stream?.let { Text(it.response.label, color = Palette.textDim, style = Type.caption) }
            }
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(), Arrangement.spacedBy(14.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(MediaTime.clock(position), style = Type.label)
                    Scrubber(position, duration, controls, Modifier.weight(1f))
                    Text("−${MediaTime.clock((duration - position).coerceAtLeast(0))}", style = Type.label)
                }
                Buttons(player, controls)
            }
        }
    }

    @Composable
    private fun Scrubber(position: Long, duration: Long, controls: Controls, modifier: Modifier) {
        val interaction = remember { MutableInteractionSource() }
        val focused by interaction.collectIsFocusedAsState()
        val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
        Box(
            modifier.height(24.dp).onKeyEvent(controls::onScrubberKey)
                .semantics { contentDescription = "Position"; stateDescription = MediaTime.clock(position) }
                .focusable(interactionSource = interaction),
            Alignment.CenterStart,
        ) {
            val height = if (focused) 10.dp else 4.dp
            Box(Modifier.fillMaxWidth().height(height).background(Color.White.copy(alpha = 0.25f), CircleShape)) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(if (focused) Color.White else Palette.text, CircleShape))
            }
        }
    }

    @Composable
    private fun Buttons(player: PlayerSession, controls: Controls) {
        val first = remember { FocusRequester() }
        // A key can bring the controls back before they have faded out.
        LaunchedEffect(controls.visible) { if (controls.visible) first.requestFocus() }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FluxButton(
                if (player.playing) "Pause" else "Play", Modifier.focusRequester(first).remembersFocus("play", first = true),
                if (player.playing) Icons.pause else Icons.play, primary = true, onClick = player::togglePlaying,
            )
            if (player.asset?.audioOptions.orEmpty().size > 1) FluxButton("Audio", Modifier.remembersFocus("audio"), Icons.audio) { controls.menu = Controls.Menu.AUDIO }
            if (player.asset?.subtitleOptions.orEmpty().isNotEmpty()) {
                FluxButton("Subtitles", Modifier.remembersFocus("subtitles"), Icons.subtitles) { controls.menu = Controls.Menu.SUBTITLES }
            }
        }
    }

    @Composable
    private fun Menus(player: PlayerSession, controls: Controls) {
        val dismiss = { controls.menu = null }
        when (controls.menu) {
            Controls.Menu.AUDIO -> ChoiceDialog("Audio", player.asset?.audioOptions.orEmpty().map { it.choice() }, player.audioTrack, dismiss) { track ->
                track?.let(player::chooseAudio)
            }
            Controls.Menu.SUBTITLES -> ChoiceDialog(
                "Subtitles", listOf(Choice<Int?>(null, "Off")) + player.asset?.subtitleOptions.orEmpty().map { it.choice() },
                player.subtitleTrack, dismiss, player::chooseSubtitles,
            )
            null -> Unit
        }
    }
}

/** What the remote's keys do while a film plays. */
private class Controls(private val session: PlayerSession, private val scope: CoroutineScope) {
    enum class Menu { AUDIO, SUBTITLES }

    var visible by mutableStateOf(true)
        private set
    var menu by mutableStateOf<Menu?>(null)

    /** Counts key presses, each of which restarts the wait before the controls hide. */
    var lastKey by mutableIntStateOf(0)
        private set

    /** The sum of the skips since the last pause between presses. */
    var skipped by mutableStateOf<Long?>(null)
        private set
    private var forget: Job? = null

    fun show() {
        visible = true
    }

    fun hide() {
        visible = false
    }

    /** Before the focused control sees the key. */
    fun onKey(event: KeyEvent): Boolean {
        val down = event.type == KeyEventType.KeyDown
        if (down) lastKey++
        val repeat = event.nativeKeyEvent.repeatCount
        when (event.key) {
            Key.MediaPlayPause -> if (down && repeat == 0) toggle()
            Key.MediaPlay -> if (down) session.player.play()
            Key.MediaPause, Key.MediaStop -> if (down) session.player.pause()
            Key.MediaRewind -> if (down) skip(-1, repeat)
            Key.MediaFastForward -> if (down) skip(1, repeat)
            else -> return !visible && onHiddenKey(event.key, down, repeat)
        }
        return true
    }

    private fun onHiddenKey(key: Key, down: Boolean, repeat: Int): Boolean {
        when (key) {
            Key.DirectionLeft -> if (down) skip(-1, repeat)
            Key.DirectionRight -> if (down) skip(1, repeat)
            Key.DirectionUp, Key.DirectionDown, Key.Menu -> if (down) visible = true
            // On the way up: the button that gets the focus would take it as a press.
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> if (!down) toggle()
            else -> return false
        }
        return true
    }

    fun onScrubberKey(event: KeyEvent): Boolean {
        val direction = when (event.key) {
            Key.DirectionLeft -> -1
            Key.DirectionRight -> 1
            else -> return false
        }
        if (event.type == KeyEventType.KeyDown) skip(direction, event.nativeKeyEvent.repeatCount)
        return true
    }

    private fun toggle() {
        session.togglePlaying()
        visible = true
    }

    /** Holding the key goes faster and faster, so a film's end is never far. */
    private fun skip(direction: Int, repeat: Int) {
        val step = direction * SKIP_MS * if (repeat < 15) 1 else if (repeat < 40) 3 else 6
        // The position is the target of the last seek, even before the player gets there.
        session.seekTo(session.player.currentPosition + step)
        val before = skipped?.takeIf { it > 0 == step > 0 } ?: 0
        skipped = before + step
        forget?.cancel()
        forget = scope.launch {
            delay(SKIP_PAUSE_MS)
            skipped = null
        }
    }
}
