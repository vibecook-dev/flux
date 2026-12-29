package dev.vibecook.flux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.MediaItem
import kotlinx.coroutines.delay

class SearchPage(private val session: Session) : Page() {
    private inner class Results(val term: String) {
        val grid = LazyGridState()
        val items = Loadable<List<MediaItem>> {
            delay(300) // Until the typing pauses: the next letter cancels this.
            session.api.search(term)
        }
    }

    private var text by mutableStateOf("")
    private var results by mutableStateOf<Results?>(null)

    @Composable
    override fun Content() {
        Column(Modifier.fillMaxSize().padding(top = TOP_BAR + 12.dp)) {
            Box(Modifier.padding(horizontal = Overscan.horizontal)) {
                FluxTextField(
                    text, ::type, "Search all libraries", Modifier.fillMaxWidth().remembersFocus("field", first = true),
                    imeAction = ImeAction.Search,
                )
            }
            Box(Modifier.fillMaxSize()) {
                val shown = results
                if (shown == null) {
                    Message("Search", "Press the center button to type a title, a show or a person.")
                } else {
                    Loaded(shown.items, session.revision) { items -> Grid(shown, items) }
                }
            }
        }
    }

    private fun type(value: String) {
        text = value
        val term = value.trim()
        if (term != results?.term) results = if (term.isEmpty()) null else Results(term)
    }

    @Composable
    private fun Grid(shown: Results, items: List<MediaItem>) {
        if (items.isEmpty()) {
            Message("No results", "Nothing in your libraries matches “${shown.term}”.")
            return
        }
        ScrollLead(40.dp) {
            LazyVerticalGrid(
                GridCells.Fixed(6), Modifier.fillMaxSize(), shown.grid,
                contentPadding = PaddingValues(Overscan.horizontal, 20.dp, Overscan.horizontal, Overscan.vertical),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    val title = listOfNotNull(item.parentTitle.takeIf { it != item.title }, item.title).joinToString(": ")
                    PosterCard(session.api, item, Modifier.remembersFocus("item/${item.id}"), title) {
                        session.navigator.open(ItemPage(session, item))
                    }
                }
            }
        }
    }
}
