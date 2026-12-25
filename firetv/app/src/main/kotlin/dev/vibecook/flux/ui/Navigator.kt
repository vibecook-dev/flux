package dev.vibecook.flux.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import dev.vibecook.flux.Session

/**
 * A screen, with everything it needs to look the same after a visit to
 * another one: what it loaded, how far it scrolled and what had the focus.
 */
abstract class Page {
    internal var focusedKey: String? = null

    /** Nothing on the screen has the focus: the page has just opened, or the focused control went away. */
    internal var seeksFocus by mutableStateOf(true)

    /** Nothing has had the focus since the page opened. For a moment, Android must not choose what gets it. */
    internal var opening by mutableStateOf(true)

    /** Content has moved under the tab bar, which then hides it. */
    open val scrolled: Boolean get() = false

    /** Scrolls back to the control marked `first`, which isn't there to take the focus while it is out of sight. */
    internal open suspend fun toStart() = Unit

    @Composable
    abstract fun Content()
}

enum class Tab(val title: String) { HOME("Home"), LIBRARY("Library"), SEARCH("Search"), SERVER("Server") }

/** The stack of open pages. A tab replaces the whole stack, except for Home at the bottom. */
class Navigator(session: Session) {
    private val tabs: Map<Tab, Page> = mapOf(
        Tab.HOME to HomePage(session),
        Tab.LIBRARY to LibrariesPage(session),
        Tab.SEARCH to SearchPage(session),
        Tab.SERVER to ServerPage(session),
    )
    private val stack = mutableStateListOf(tabs.getValue(Tab.HOME))

    val current: Page get() = stack.last()

    /** Null on a page that was opened from another one, which has no tab bar. */
    val tab: Tab? get() = tabs.entries.firstOrNull { it.value === current }?.key

    fun open(page: Page) {
        stack += page
    }

    fun select(tab: Tab) {
        stack.removeRange(1, stack.size)
        if (tab != Tab.HOME) stack += tabs.getValue(tab)
    }

    /** False when there is nothing left to go back to. */
    fun back(): Boolean {
        if (stack.size == 1) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}

internal val LocalPage = staticCompositionLocalOf<Page> { error("Not on a page") }

@Composable
fun PageHost(page: Page, content: @Composable BoxScope.() -> Unit = { page.Content() }) {
    DisposableEffect(page) {
        onDispose {
            page.seeksFocus = true
            page.opening = true
        }
    }
    // When the focused control goes with its page, Android at once picks another
    // from what is laid out by then. That is never what a list still has to
    // show, so in the first frames only the page itself decides.
    LaunchedEffect(page, page.opening) {
        if (!page.opening) return@LaunchedEffect
        repeat(10) { withFrameNanos { } }
        page.opening = false
    }
    LaunchedEffect(page, page.seeksFocus) {
        // The control that should get the focus is gone, for example after a refresh.
        if (!page.seeksFocus) return@LaunchedEffect
        repeat(10) { withFrameNanos { } }
        page.toStart()
    }
    val refuseAndroid = Modifier.focusProperties {
        onEnter = { if (page.opening && requestedFocusDirection != FocusDirection.Enter) cancelFocusChange() }
    }
    CompositionLocalProvider(LocalPage provides page) {
        Box(Modifier.fillMaxSize().then(refuseAndroid).focusGroup(), content = content)
    }
}

/**
 * Gives the control the focus when its page opens again after it was left
 * from here. [first] marks the control for a page that opens the first time,
 * or whose last control is gone.
 */
@Composable
fun Modifier.remembersFocus(key: String, first: Boolean = false): Modifier {
    val page = LocalPage.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(page.seeksFocus, key, first) {
        if (!page.seeksFocus) return@LaunchedEffect
        if (page.focusedKey != key) {
            if (!first) return@LaunchedEffect
            // Time for the remembered control to appear and take the focus.
            repeat(3) { withFrameNanos { } }
        }
        if (page.seeksFocus) requester.requestFocus()
    }
    return this.focusRequester(requester).onFocusChanged {
        if (it.isFocused) {
            page.focusedKey = key
            page.seeksFocus = false
            page.opening = false
        }
    }
}
