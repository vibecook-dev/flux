package dev.vibecook.flux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.size
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import dev.vibecook.flux.forScreen
import kotlinx.coroutines.delay

/** Something a page fetches. It keeps the last good value when a refresh fails. */
class Loadable<T : Any>(private val fetch: suspend () -> T) {
    var value by mutableStateOf<T?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var loaded: Any? = null

    /** Fetches unless the value is already the one for [revision]. */
    suspend fun load(revision: Any) {
        if (loaded == revision) return
        error = null
        try {
            value = fetch()
            loaded = revision
        } catch (e: Exception) {
            error = e.forScreen ?: throw e
        }
    }
}

/** Shows [loadable], and fetches it again when [revision] changes. */
@Composable
fun <T : Any> Loaded(loadable: Loadable<T>, revision: Any, content: @Composable (T) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val page = LocalPage.current
    LaunchedEffect(loadable, revision, attempt) { loadable.load(revision) }

    val value = loadable.value
    val error = loadable.error
    Box(Modifier.fillMaxSize()) {
        when {
            value != null -> content(value)
            error != null -> Message("Couldn’t load this page", error) {
                FluxButton("Try again", Modifier.remembersFocus("retry", first = true)) {
                    page.opening = true // The button goes, as when a page opens.
                    attempt++
                }
            }
            else -> Spinner(Modifier.align(Alignment.Center))
        }
        if (value != null && error != null) {
            Row(
                Modifier.align(Alignment.BottomEnd).padding(horizontal = Overscan.horizontal, vertical = Overscan.vertical),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Couldn’t refresh", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Palette.textDim)
                FluxButton("Retry", onClick = { attempt++ })
            }
        }
    }
}

@Composable
fun Message(title: String, detail: String, actions: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = Overscan.horizontal, vertical = Overscan.vertical),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = Type.title)
        Text(detail, Modifier.widthIn(max = 520.dp), Palette.textDim, textAlign = TextAlign.Center)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { actions() }
    }
}

/** Appears only when a wait is long enough to notice. */
@Composable
fun Spinner(modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(350)
        visible = true
    }
    if (!visible) return
    val turn by rememberInfiniteTransition(label = "spinner")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "turn")
    Canvas(modifier.size(40.dp).progressSemantics()) {
        val stroke = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
        drawArc(Palette.text.copy(alpha = 0.17f), 0f, 360f, useCenter = false, style = stroke)
        drawArc(Palette.text, turn, 80f, useCenter = false, style = stroke)
    }
}
