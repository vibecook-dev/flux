package dev.vibecook.flux.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import dev.vibecook.flux.AppModel
import dev.vibecook.flux.Session

val LocalModel = staticCompositionLocalOf<AppModel> { error("No app model") }

/** The height that the tab bar covers on the pages below it. */
val TOP_BAR = 76.dp

@Composable
fun FluxApp(model: AppModel, onExit: () -> Unit) = FluxTheme {
    CompositionLocalProvider(LocalModel provides model) {
        val session = model.session
        val connect = remember { ConnectPage(model) }
        val page = session?.navigator?.current ?: connect
        Box(Modifier.fillMaxSize().background(Palette.canvas).onFocusChanged { if (!it.hasFocus) page.seeksFocus = true }) {
            when {
                session != null -> key(session) { SessionScreen(session, onExit) }
                model.restoring -> Restoring(model, page)
                else -> PageHost(page)
            }
        }
    }
}

@Composable
private fun Restoring(model: AppModel, page: Page) {
    PageHost(page) {
        Spinner(Modifier.align(Alignment.Center))
        FluxButton(
            "Cancel", Modifier.align(Alignment.BottomCenter).padding(bottom = 60.dp).remembersFocus("cancel", first = true),
            onClick = model::cancel,
        )
    }
}

@Composable
private fun SessionScreen(session: Session, onExit: () -> Unit) {
    val navigator = session.navigator
    val page = navigator.current
    BackHandler { if (!navigator.back()) onExit() }
    key(page) { PageHost(page) }
    navigator.tab?.let { TabBar(it, page, navigator::select) }
}

@Composable
private fun TabBar(selected: Tab, page: Page, onSelect: (Tab) -> Unit) {
    val requesters = remember { Tab.entries.associateWith { FocusRequester() } }
    val cover = if (page.scrolled) Brush.verticalGradient(0.85f to Palette.canvas, 1f to Color.Transparent) else
        Brush.verticalGradient(0f to Palette.canvas.copy(alpha = 0.8f), 1f to Color.Transparent)
    Row(
        Modifier.fillMaxWidth().height(TOP_BAR).background(cover)
            .padding(horizontal = Overscan.horizontal).padding(top = 18.dp)
            // The page lies under the bar, where Compose doesn't look for it.
            .onKeyEvent {
                val leaves = it.key == Key.DirectionDown && it.type == KeyEventType.KeyDown
                if (leaves) page.seeksFocus = true
                leaves
            }
            .focusProperties {
                onEnter = {
                    if (requestedFocusDirection == FocusDirection.Up) {
                        requesters.getValue(selected).requestFocus()
                    } else {
                        // Android looks for a new place when the focused control is gone.
                        page.seeksFocus = true
                        cancelFocusChange()
                    }
                }
            }
            .focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.mark, contentDescription = "Flux", Modifier.padding(end = 16.dp).size(26.dp, 20.dp))
        for (tab in Tab.entries) {
            FocusSurface(
                { onSelect(tab) },
                Modifier.focusRequester(requesters.getValue(tab))
                    // Whoever is on the bar stays there when the page has loaded.
                    .onFocusChanged { if (it.isFocused) page.seeksFocus = false }
                    .semantics { this.selected = tab == selected },
                CircleShape,
                color = if (tab == selected) Palette.panelHigh else Color.Transparent,
                contentColor = if (tab == selected) Palette.text else Palette.textDim,
                role = Role.Tab,
            ) { Text(tab.title, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = Type.label) }
        }
    }
}
