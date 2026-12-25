package dev.vibecook.flux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.FolderEntry
import dev.vibecook.flux.core.FolderRef
import dev.vibecook.flux.core.Library
import dev.vibecook.flux.core.LibraryListing
import dev.vibecook.flux.forScreen

class LibrariesPage(private val session: Session) : Page() {
    private val libraries = Loadable { session.api.libraries() }
    private val grid = LazyGridState()

    override val scrolled get() = grid.canScrollBackward

    override suspend fun toStart() = grid.scrollToItem(0)

    @Composable
    override fun Content() = Loaded(libraries, session.catalogRevision to LocalModel.current.visits) { loaded ->
        if (loaded.isEmpty()) {
            Message("No libraries yet", "Add a library on your server, then refresh.") {
                FluxButton("Refresh", Modifier.remembersFocus("refresh", first = true), onClick = session::refresh)
            }
            return@Loaded
        }
        ScrollLead(TOP_BAR + 12.dp) {
            LazyVerticalGrid(
                GridCells.Fixed(3), Modifier.fillMaxSize(), grid,
                contentPadding = PaddingValues(Overscan.horizontal, TOP_BAR + 12.dp, Overscan.horizontal, Overscan.vertical),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(loaded, key = { _, library -> library.id }) { index, library ->
                    FocusSurface(
                        { session.navigator.open(ListingPage(session, library)) },
                        Modifier.fillMaxWidth().height(112.dp).remembersFocus("library/${library.id}", first = index == 0),
                    ) {
                        Column(Modifier.fillMaxSize().padding(18.dp), Arrangement.SpaceBetween) {
                            Icon(if (library.kind == "shows") Icons.tv else if (library.kind == "videos") Icons.folder else Icons.film, contentDescription = null)
                            Column {
                                Text(library.name, style = Type.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(library.status, color = Palette.textDim, style = Type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }

    private val Library.status: String
        get() {
            val count = if (itemCount == 1) "1 title" else "$itemCount titles"
            val state = when {
                roots.isNotEmpty() && roots.none { it.available } -> "Offline"
                scan.state == "scanning" -> "Scanning"
                scan.state == "error" -> "Scan failed"
                roots.any { !it.available } -> "Partly offline"
                else -> null
            }
            return listOfNotNull(count, state).joinToString(" · ")
        }
}

/** What a listing shows. A change starts a new listing, because a cursor belongs to one order and filter. */
private data class Query(val folders: Boolean, val order: String, val filter: String?)

/** A library's titles, or one folder of a library of videos. */
class ListingPage(
    private val session: Session, private val library: Library, private val folder: FolderRef? = null, order: String = "title",
) : Page() {
    private var query by mutableStateOf(Query(folders = library.kind == "videos", order, filter = null))
    private var results by mutableStateOf(Results(query))
    private val columns = if (library.kind == "videos") 4 else 6

    override suspend fun toStart() = results.grid.scrollToItem(0)

    private inner class Results(val query: Query) {
        val grid = LazyGridState()
        var listing by mutableStateOf(LibraryListing())
        var folders by mutableStateOf(emptyList<FolderEntry>())
        var moreError by mutableStateOf<String?>(null)
        var attempt by mutableIntStateOf(0)

        /** The last change to watch states that the listing reflects. */
        private var watchRevision = 0

        val isEmpty get() = listing.items.isEmpty() && folders.isEmpty()

        /** Replaces the listing only when the new one is as long, so a refresh keeps the place. */
        val first = Loadable {
            watchRevision = session.revision
            var fresh = LibraryListing()
            do {
                val page = page(fresh.cursor)
                fresh = fresh.append(page.items, page.cursor)
            } while (fresh.cursor != null && fresh.items.size < listing.items.size)
            listing = fresh
        }

        private suspend fun page(cursor: String?): LibraryListing {
            if (!query.folders) {
                val page = session.api.items(library.id, query.order, query.filter, cursor)
                return LibraryListing(page.items, page.next)
            }
            val page = session.api.folders(library.id, folder?.folder.orEmpty(), query.order, cursor)
            // Every page repeats the folders.
            if (cursor == null) folders = page.folders
            return LibraryListing(page.items, page.next)
        }

        suspend fun more() {
            moreError = null
            try {
                val cursor = listing.cursor
                val page = page(cursor)
                // A refresh may have replaced the listing in the meantime.
                if (listing.cursor == cursor) listing = listing.append(page.items, page.cursor)
            } catch (e: Exception) {
                moreError = e.forScreen ?: throw e
            }
        }

        /** Updates single titles in place, so the grid keeps its position after playback. */
        suspend fun refreshWatched() {
            val revision = session.revision
            for (item in listing.items.filter { session.changes.needsRefresh(it, watchRevision) }) {
                try {
                    val detail = session.api.item(item.id)
                    listing = listing.updateWatchState(detail)
                } catch (e: Exception) {
                    if (e.forScreen == null) throw e
                    return // Tries again after the next change.
                }
            }
            watchRevision = revision
        }
    }

    private fun show(changed: Query) {
        if (changed == query) return
        query = changed
        results = Results(changed)
    }

    @Composable
    override fun Content() {
        Column(Modifier.fillMaxSize()) {
            Header()
            // Watching a title moves it in or out of these.
            val followsWatching = query.filter == "unwatched" || query.filter == "in_progress"
            val shown = results
            Loaded(shown.first, if (followsWatching) session.revision else session.catalogRevision) {
                LaunchedEffect(shown, session.revision) { if (!followsWatching) shown.refreshWatched() }
                if (shown.isEmpty) {
                    Message(if (query.filter == null) "No titles yet" else "No matching titles", "Choose another filter, or refresh from the Server page.")
                } else {
                    Grid(shown)
                }
            }
        }
    }

    @Composable
    private fun Header() {
        var choosing by remember { mutableStateOf<String?>(null) }
        val nothing = results.first.value != null && results.isEmpty // Then this row has the only buttons.
        Row(
            Modifier.fillMaxWidth().padding(start = Overscan.horizontal, end = Overscan.horizontal, top = Overscan.vertical, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(folder?.name ?: library.name, Modifier.weight(1f), style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (library.kind == "videos" && folder == null) {
                FluxButton(if (query.folders) "All videos" else "Folders", Modifier.remembersFocus("mode")) {
                    show(Query(!query.folders, "title", null))
                }
            }
            if (!query.folders) {
                FluxButton("Show: ${FILTERS.first { it.value == query.filter }.title}", Modifier.remembersFocus("filter")) { choosing = "filter" }
            }
            FluxButton("Sort: ${orders().first { it.value == query.order }.title}", Modifier.remembersFocus("order", first = nothing)) { choosing = "order" }
        }
        when (choosing) {
            "filter" -> ChoiceDialog("Show", FILTERS, query.filter, { choosing = null }) { show(query.copy(filter = it)) }
            "order" -> ChoiceDialog("Sort by", orders(), query.order, { choosing = null }) { show(query.copy(order = it)) }
        }
    }

    private fun orders() = if (query.folders) FOLDER_ORDERS else ORDERS

    @Composable
    private fun Grid(shown: Results) {
        ScrollLead(40.dp) {
            LazyVerticalGrid(
                GridCells.Fixed(columns), Modifier.fillMaxSize(), shown.grid,
                contentPadding = PaddingValues(Overscan.horizontal, 12.dp, Overscan.horizontal, Overscan.vertical),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(shown.folders, key = { _, entry -> "folder/${entry.folder}" }) { index, entry ->
                    Folder(entry, Modifier.remembersFocus("folder/${entry.folder}", first = index == 0))
                }
                itemsIndexed(shown.listing.items, key = { _, item -> item.id }) { index, item ->
                    val focus = Modifier.remembersFocus("item/${item.id}", first = index == 0 && shown.folders.isEmpty())
                    val open = { session.navigator.open(ItemPage(session, item)) }
                    if (library.kind == "videos") WideCard(session.api, item, focus, onClick = open) else PosterCard(session.api, item, focus, onClick = open)
                }
                val cursor = shown.listing.cursor
                if (cursor != null) {
                    item(key = "more", span = { GridItemSpan(maxLineSpan) }) {
                        LaunchedEffect(cursor, shown.attempt) { shown.more() }
                        Box(Modifier.fillMaxWidth().height(64.dp), Alignment.Center) {
                            if (shown.moreError == null) {
                                Spinner()
                            } else {
                                FluxButton("Retry loading more", Modifier.remembersFocus("more")) { shown.attempt++ }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Folder(entry: FolderEntry, modifier: Modifier) {
        FocusSurface(
            { session.navigator.open(ListingPage(session, library, FolderRef(entry.folder, entry.name), query.order)) },
            modifier.fillMaxWidth().height(112.dp),
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), Arrangement.SpaceBetween) {
                Icon(Icons.folder, contentDescription = null, Modifier.size(24.dp))
                Column {
                    Text(entry.name, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (entry.itemCount == 1) "1 video" else "${entry.itemCount} videos", color = Palette.textDim, style = Type.caption)
                }
            }
        }
    }

    private companion object {
        val FILTERS = listOf(
            Choice(null, "All"), Choice("unwatched", "Unwatched"), Choice("in_progress", "In progress"),
            Choice("4k", "4K"), Choice("hdr", "HDR"),
        )
        val BY_TITLE = listOf(Choice("title", "Title, A to Z"), Choice("-title", "Title, Z to A"))
        val BY_LENGTH = listOf(Choice("-duration", "Longest"), Choice("duration", "Shortest"))
        val ORDERS = BY_TITLE + listOf(
            Choice("-added", "Recently added"), Choice("added", "First added"),
            Choice("-year", "Newest"), Choice("year", "Oldest"),
        ) + BY_LENGTH
        val FOLDER_ORDERS = BY_TITLE + listOf(Choice("-date", "Newest"), Choice("date", "Oldest")) + BY_LENGTH
    }
}
