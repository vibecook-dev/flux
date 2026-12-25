package dev.vibecook.flux.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.Featured
import dev.vibecook.flux.core.Home
import dev.vibecook.flux.core.Library
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.PlaybackRequest
import dev.vibecook.flux.core.canPlay
import dev.vibecook.flux.core.caption
import dev.vibecook.flux.core.credit
import dev.vibecook.flux.core.featured
import dev.vibecook.flux.core.metadataLine
import dev.vibecook.flux.core.playTitle
import dev.vibecook.flux.core.remaining
import dev.vibecook.flux.core.resumeFraction
import dev.vibecook.flux.forScreen
import dev.vibecook.flux.player.PlayerPage
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

class HomePage(private val session: Session) : Page() {
    private class Loaded(val home: Home, val libraries: List<Library>)

    private class Row(val key: String, val title: String, val items: List<MediaItem>, val library: Library?, val wide: Boolean)

    private val content = Loadable {
        coroutineScope {
            // Only names the shelves, so Home can do without it.
            val libraries = async {
                try {
                    session.api.libraries()
                } catch (e: Exception) {
                    if (e.forScreen == null) throw e
                    emptyList()
                }
            }
            Loaded(session.api.home(), libraries.await())
        }
    }
    private val list = LazyListState()
    private val shelves = mutableMapOf<String, LazyListState>()

    override val scrolled get() = list.canScrollBackward

    override suspend fun toStart() = list.scrollToItem(0)

    @Composable
    override fun Content() = Loaded(content, session.revision to LocalModel.current.visits) { loaded ->
        val featured = loaded.home.featured
        if (featured == null) {
            Message("No titles yet", "Add a library or finish a scan on your server, then refresh.") {
                FluxButton("Refresh", Modifier.remembersFocus("refresh", first = true), onClick = session::refresh)
            }
            return@Loaded
        }
        ScrollLead(TOP_BAR) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = Overscan.vertical)) {
                item(key = "featured") { Feature(featured) }
                items(rows(loaded, featured), key = { it.key }) { Shelf(it) }
            }
        }
    }

    private fun rows(loaded: Loaded, featured: Featured): List<Row> = buildList {
        val home = loaded.home
        add(Row("continue", "Continue watching", home.continueWatching.filter { it.id != featured.item.id }, null, wide = true))
        if (home.rows.size > 1) {
            home.rows.forEachIndexed { index, row ->
                val library = loaded.libraries.firstOrNull { it.id == row.libraryId }
                add(Row(row.libraryId?.let { "library-$it" } ?: "row-$index", library?.name ?: row.title, row.items, library, library?.kind == "videos"))
            }
        } else {
            add(Row("recent", "Recently added", home.recentlyAdded, null, wide = false))
        }
    }.filter { it.items.isNotEmpty() }

    @Composable
    private fun Shelf(row: Row) {
        val state = shelves.getOrPut(row.key) { LazyListState() }
        Shelf(row.title, row.items, { it.id }, state, if (row.wide) 208.dp else 124.dp) { _, item ->
            val focus = Modifier.remembersFocus("${row.key}/${item.id}")
            val open = { session.navigator.open(ItemPage(session, item)) }
            if (row.wide) {
                val parent = item.parentTitle
                // The episode's own number is in its subtitle.
                val caption = listOfNotNull(item.subtitle.takeIf { parent != null }, item.remaining ?: item.caption)
                WideCard(session.api, item, focus, parent ?: item.title, caption.distinct().joinToString(" · "), open)
            } else {
                PosterCard(session.api, item, focus, onClick = open)
            }
        }
    }

    @Composable
    private fun Feature(featured: Featured) {
        val item = featured.item
        val art = item.backdrop ?: item.poster
        Box(Modifier.fillMaxWidth().height(380.dp).scrollsAsOne()) {
            Artwork(session.api, art, 1280, Modifier.fillMaxSize(), backdrop = true, alignment = Alignment.TopCenter)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Palette.canvas.copy(alpha = 0.92f), 0.75f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Palette.canvas)))
            Column(
                Modifier.align(Alignment.BottomStart).padding(horizontal = Overscan.horizontal, vertical = 24.dp).widthIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(featured.heading, color = Palette.textDim, style = Type.label)
                item.parentTitle?.takeIf { it != item.title }?.let { Text(it, style = Type.heading) }
                Text(item.title, Modifier.semantics { heading() }, style = Type.hero, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(item.metadataLine, color = Palette.textDim)
                item.resumeFraction?.let { ProgressLine(it, Modifier.padding(vertical = 4.dp).width(260.dp)) }
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (item.canPlay) {
                        FluxButton(item.playTitle, Modifier.remembersFocus("play", first = true), Icons.play, primary = true) {
                            session.navigator.open(PlayerPage(session, item, PlaybackRequest(item.id)))
                        }
                    }
                    FluxButton("Details", Modifier.remembersFocus("details", first = !item.canPlay)) {
                        session.navigator.open(ItemPage(session, item))
                    }
                }
            }
            art?.credit?.let {
                Text(
                    it, Modifier.align(Alignment.BottomEnd).padding(horizontal = Overscan.horizontal, vertical = 24.dp),
                    color = Palette.textDim, style = Type.caption,
                )
            }
        }
    }
}
