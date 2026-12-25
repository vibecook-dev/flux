package dev.vibecook.flux.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.vibecook.flux.core.ArtRef
import dev.vibecook.flux.core.FluxApi
import dev.vibecook.flux.core.FluxException
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.caption
import dev.vibecook.flux.core.credit
import dev.vibecook.flux.core.isWatched
import dev.vibecook.flux.core.resumeFraction

/** In the lists in [content], what has the focus sits [lead] from the start, so what comes next is always in sight. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ScrollLead(lead: Dp, content: @Composable () -> Unit) {
    val pixels = with(LocalDensity.current) { lead.toPx() }
    val spec = remember(pixels) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) =
                offset - pixels.coerceAtMost((containerSize - size).coerceAtLeast(0f))
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides spec, content = content)
}

/** Scrolls all of this into view, not just the focused control in it. */
fun Modifier.scrollsAsOne() = this then ScrollsAsOne

private data object ScrollsAsOne : ModifierNodeElement<ScrollsAsOneNode>() {
    override fun create() = ScrollsAsOneNode()

    override fun update(node: ScrollsAsOneNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "scrollsAsOne"
    }
}

private class ScrollsAsOneNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) = bringIntoView()
}

/** [width] in pixels, before the server rounds it up. */
@Composable
fun Artwork(
    api: FluxApi, art: ArtRef?, width: Int, modifier: Modifier = Modifier,
    backdrop: Boolean = false, alignment: Alignment = Alignment.Center,
) {
    val url = remember(api, art, width, backdrop) {
        try {
            art?.let { api.artUrl(it, width, backdrop) }?.toString()
        } catch (_: FluxException) {
            null // An address outside this server. The app never loads those.
        }
    }
    AsyncImage(
        ImageRequest.Builder(LocalContext.current).data(url).crossfade(260).build(),
        contentDescription = null, modifier, contentScale = ContentScale.Crop, alignment = alignment,
    )
}

/** A frame with a title's artwork and what there is to know at a glance. */
@Composable
private fun BoxScope.CardArt(api: FluxApi, item: MediaItem, art: ArtRef?, width: Int) {
    Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Palette.panelHigh, Palette.panel)))) {
        if (art == null) Text(item.title, Modifier.align(Alignment.BottomStart).padding(10.dp), maxLines = 4, style = Type.label)
        Artwork(api, art, width, Modifier.fillMaxSize().alpha(if (item.available) 1f else 0.4f))
    }
    // Frames and generated art must never pass for the real poster.
    if (art?.source == "generated" || art?.source == "frame") {
        Tag(if (art.source == "generated") "AI art" else "Frame", Modifier.align(Alignment.TopStart).padding(6.dp))
    }
    val progress = item.resumeFraction
    when {
        !item.available -> Tag("Offline", Modifier.align(Alignment.BottomStart).padding(6.dp))
        progress != null -> ProgressLine(progress, Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.84f).padding(bottom = 7.dp))
        item.isWatched -> Box(
            Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp).background(Palette.canvas.copy(alpha = 0.8f), CircleShape),
            Alignment.Center,
        ) { Icon(Icons.check, contentDescription = null, Modifier.size(14.dp)) }
    }
}

@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier.height(3.dp).background(Color.White.copy(alpha = 0.3f), CircleShape)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.03f, 1f)).fillMaxHeight().background(Color.White, CircleShape))
    }
}

/** What a screen reader says for a card, which draws some of it as marks. */
private val MediaItem.spoken: String
    get() = listOfNotNull(
        parentTitle.takeIf { it != title }, subtitle.takeIf { parentTitle != null }, title, caption,
        "Watched".takeIf { isWatched && resumeFraction == null },
    ).distinct().joinToString(", ")

@Composable
fun PosterCard(api: FluxApi, item: MediaItem, modifier: Modifier = Modifier, title: String = item.title, onClick: () -> Unit) =
    Card(item, title, item.caption, 2f / 3, modifier, onClick) { CardArt(api, item, item.poster ?: item.backdrop, 320) }

@Composable
fun WideCard(
    api: FluxApi, item: MediaItem, modifier: Modifier = Modifier,
    title: String = item.title, caption: String = item.caption, onClick: () -> Unit,
) = Card(item, title, caption, 16f / 9, modifier, onClick) { CardArt(api, item, item.backdrop ?: item.poster, 480) }

@Composable
private fun Card(
    item: MediaItem, title: String, caption: String, ratio: Float,
    modifier: Modifier, onClick: () -> Unit, art: @Composable BoxScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FocusSurface(
            onClick, modifier.fillMaxWidth().aspectRatio(ratio).semantics { contentDescription = item.spoken },
            RoundedCornerShape(8.dp), content = art,
        )
        Text(title, Modifier.padding(top = 8.dp), style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(caption, color = Palette.textDim, style = Type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A titled row that scrolls sideways. [card] gets the key to remember its focus by. */
@Composable
fun <T> Shelf(
    title: String, entries: List<T>, id: (T) -> Any, state: LazyListState, cardWidth: Dp,
    modifier: Modifier = Modifier, card: @Composable (index: Int, entry: T) -> Unit,
) {
    Column(modifier.scrollsAsOne().padding(bottom = 20.dp)) {
        Heading(title, Modifier.padding(horizontal = Overscan.horizontal))
        ScrollLead(Overscan.horizontal) {
            LazyRow(
                state = state,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                // Room for a card to grow when it has the focus.
                contentPadding = PaddingValues(horizontal = Overscan.horizontal, vertical = 10.dp),
            ) {
                itemsIndexed(entries, key = { _, entry -> id(entry) }) { index, entry ->
                    Box(Modifier.width(cardWidth)) { card(index, entry) }
                }
            }
        }
    }
}
