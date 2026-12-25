package dev.vibecook.flux.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.MediaAsset
import dev.vibecook.flux.core.MediaChapter
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.MediaTime
import dev.vibecook.flux.core.PlaybackRequest
import dev.vibecook.flux.core.TrackChoice
import dev.vibecook.flux.core.audioOptions
import dev.vibecook.flux.core.canPlay
import dev.vibecook.flux.core.credit
import dev.vibecook.flux.core.isSeries
import dev.vibecook.flux.core.isWatched
import dev.vibecook.flux.core.metadataLine
import dev.vibecook.flux.core.playTitle
import dev.vibecook.flux.core.preferred
import dev.vibecook.flux.core.resumeFraction
import dev.vibecook.flux.core.subtitleOptions
import dev.vibecook.flux.core.versionLabel
import dev.vibecook.flux.forScreen
import dev.vibecook.flux.player.PlayerPage
import dev.vibecook.flux.player.showsHdr
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A film, show, season, episode or video. [summary] shows until the details arrive. */
class ItemPage(private val session: Session, private val summary: MediaItem) : Page() {
    private class Details(val item: MediaItem, val children: List<MediaItem>)

    private val details = Loadable {
        coroutineScope {
            val children = async { session.api.children(summary.id) }
            Details(session.api.item(summary.id), children.await())
        }
    }
    private val list = LazyListState()
    private val chapters = LazyListState()
    private val children = LazyListState()

    /** Null leaves the choice to the server. */
    private var version by mutableStateOf<Long?>(null)
    private var audio by mutableStateOf<Int?>(null)
    private var subtitles by mutableStateOf<Int?>(null)
    private var choosing by mutableStateOf<Setting?>(null)

    private var saving = false
    private var saveError by mutableStateOf<String?>(null)

    private enum class Setting { VERSION, AUDIO, SUBTITLES, WATCHED }

    @Composable
    override fun Content() {
        Backdrop(details.value?.item ?: summary)
        Loaded(details, session.revision) { loaded ->
            val item = loaded.item
            val asset = item.assets.firstOrNull { it.id == version } ?: item.assets.preferred(LocalContext.current.showsHdr())
            ScrollLead(Overscan.vertical) {
                LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = Overscan.vertical)) {
                    item(key = "about") { About(item, asset) }
                    val marks = asset?.probe?.chapters.orEmpty()
                    if (item.canPlay && marks.size > 1) item(key = "chapters") { Chapters(item, marks) }
                    if (loaded.children.isNotEmpty()) item(key = "children") { Children(item, loaded.children) }
                }
            }
            choosing?.let { Dialogs(it, item, asset) }
        }
    }

    @Composable
    private fun Backdrop(item: MediaItem) {
        Artwork(
            session.api, item.backdrop ?: item.poster, 1280, Modifier.fillMaxSize(),
            backdrop = true, alignment = Alignment.TopCenter,
        )
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Palette.canvas.copy(alpha = 0.95f), 0.85f to Palette.canvas.copy(alpha = 0.3f))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.3f to Color.Transparent, 1f to Palette.canvas)))
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun About(item: MediaItem, asset: MediaAsset?) {
        Column(
            Modifier.scrollsAsOne().fillMaxWidth().heightIn(min = 400.dp)
                .padding(start = Overscan.horizontal, end = Overscan.horizontal, top = Overscan.vertical, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
        ) {
            item.parentTitle?.takeIf { it != item.title }?.let { Text(it, style = Type.heading) }
            Text(
                item.title, Modifier.widthIn(max = 640.dp).semantics { heading() },
                style = Type.hero, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            val facts = listOf(item.metadataLine, item.genres.take(3).joinToString(", ")).filter { it.isNotEmpty() }
            if (facts.isNotEmpty()) Text(facts.joinToString("  ·  "), color = Palette.textDim)
            item.resumeFraction?.let { ProgressLine(it, Modifier.padding(vertical = 4.dp).width(260.dp)) }
            item.overview?.let {
                Text(it, Modifier.widthIn(max = 600.dp), maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
            if (!item.available) {
                Text("Offline. This file’s drive isn’t responding. The title plays again when the drive is back.", color = Palette.warning)
            }
            FlowRow(
                Modifier.padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { Actions(item, asset) }
            saveError?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Palette.warning) }
            listOfNotNull(item.poster?.credit, item.backdrop?.credit).distinct().takeIf { it.isNotEmpty() }?.let {
                Text("Artwork: ${it.joinToString(", ")}", color = Palette.textDim, style = Type.caption)
            }
        }
    }

    @Composable
    private fun Actions(item: MediaItem, asset: MediaAsset?) {
        val scope = rememberCoroutineScope()
        val playable = item.canPlay && asset?.available != false
        if (!item.isSeries) {
            if (playable) {
                FluxButton(item.playTitle, Modifier.remembersFocus("play", first = true), Icons.play, primary = true) { play(item, null) }
                if (item.resumeFraction != null) {
                    FluxButton("From the start", Modifier.remembersFocus("restart"), Icons.restart) { play(item, 0) }
                }
            }
            if (item.assets.size > 1) {
                FluxButton("Version: ${asset?.versionLabel.orEmpty()}", Modifier.widthIn(max = 260.dp).remembersFocus("version")) { choosing = Setting.VERSION }
            }
            val audioOptions = asset?.audioOptions.orEmpty()
            if (audioOptions.size > 1) {
                val chosen = audioOptions.firstOrNull { it.index == audio }?.title ?: "Automatic"
                FluxButton("Audio: $chosen", Modifier.widthIn(max = 260.dp).remembersFocus("audio"), Icons.audio) { choosing = Setting.AUDIO }
            }
            val subtitleOptions = asset?.subtitleOptions.orEmpty()
            if (subtitleOptions.isNotEmpty()) {
                val chosen = subtitleOptions.firstOrNull { it.index == subtitles }?.title ?: "Automatic"
                FluxButton("Subtitles: $chosen", Modifier.widthIn(max = 260.dp).remembersFocus("subtitles"), Icons.subtitles) { choosing = Setting.SUBTITLES }
            }
        }
        FluxButton(
            if (item.isWatched) "Mark unwatched" else "Mark watched",
            // The first control on a page without a Play button.
            Modifier.remembersFocus("watched", first = !playable), Icons.check,
        ) {
            if (item.isSeries) choosing = Setting.WATCHED else scope.launch { markWatched(item) }
        }
        val show = item.showId
        if (show != null && item.kind == "episode") {
            FluxButton("Go to show", Modifier.remembersFocus("show")) {
                scope.launch { openShow(show) }
            }
        }
    }

    @Composable
    private fun Chapters(item: MediaItem, marks: List<MediaChapter>) {
        Shelf("Chapters", marks.withIndex().toList(), { it.index }, chapters, 180.dp) { _, (index, mark) ->
            FocusSurface({ play(item, mark.startMs) }, Modifier.fillMaxWidth().remembersFocus("chapter/$index")) {
                Column(Modifier.padding(14.dp)) {
                    Text(mark.title ?: "Chapter ${index + 1}", style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(MediaTime.clock(mark.startMs), color = Palette.textDim, style = Type.caption)
                }
            }
        }
    }

    @Composable
    private fun Children(item: MediaItem, entries: List<MediaItem>) {
        val title = when (item.kind) {
            "show" -> "Seasons"
            "season" -> "Episodes"
            else -> "Extras"
        }
        val posters = item.kind == "show"
        Shelf(title, entries, { it.id }, children, if (posters) 124.dp else 208.dp) { _, child ->
            val focus = Modifier.remembersFocus("child/${child.id}")
            val open = { session.navigator.open(ItemPage(session, child)) }
            if (posters) PosterCard(session.api, child, focus, onClick = open) else WideCard(session.api, child, focus, onClick = open)
        }
    }

    @Composable
    private fun Dialogs(setting: Setting, item: MediaItem, asset: MediaAsset?) {
        val scope = rememberCoroutineScope()
        val dismiss = { choosing = null }
        when (setting) {
            Setting.VERSION -> ChoiceDialog(
                "Version", item.assets.map { Choice(it.id, it.versionLabel, if (it.available) null else "Offline") }, asset?.id, dismiss,
            ) {
                // Track numbers belong to one file.
                if (it != asset?.id) {
                    audio = null
                    subtitles = null
                }
                version = it
            }
            Setting.AUDIO -> ChoiceDialog(
                "Audio", listOf(Choice<Int?>(null, "Automatic")) + asset?.audioOptions.orEmpty().map { it.choice() }, audio, dismiss,
            ) { audio = it }
            Setting.SUBTITLES -> ChoiceDialog(
                "Subtitles",
                listOf(Choice<Int?>(null, "Automatic", "Only forced subtitles")) + asset?.subtitleOptions.orEmpty().map { it.choice() },
                subtitles, dismiss,
            ) { subtitles = it }
            Setting.WATCHED -> ConfirmDialog(
                if (item.isWatched) "Mark all episodes unwatched?" else "Mark all episodes watched?",
                listOf("This changes the watch history for every episode of ${item.title}."),
                if (item.isWatched) "Mark unwatched" else "Mark watched", dismiss,
            ) {
                dismiss()
                scope.launch { markWatched(item) }
            }
        }
    }

    private fun play(item: MediaItem, startMs: Long?) =
        session.navigator.open(PlayerPage(session, item, PlaybackRequest(item.id, version, audio, subtitles, startMs)))

    private suspend fun markWatched(item: MediaItem) = saves {
        session.api.markWatched(item.id, !item.isWatched)
        session.recordWatch(item)
    }

    private suspend fun openShow(id: Long) = saves { session.navigator.open(ItemPage(session, session.api.item(id))) }

    private suspend fun saves(action: suspend () -> Unit) {
        // Not a disabled button: that would lose the focus.
        if (saving) return
        saving = true
        saveError = null
        try {
            action()
        } catch (e: Exception) {
            saveError = e.forScreen ?: throw e
        } finally {
            saving = false
        }
    }
}

fun TrackChoice.choice(): Choice<Int?> = Choice(index, title)
