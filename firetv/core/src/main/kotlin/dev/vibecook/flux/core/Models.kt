package dev.vibecook.flux.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Flux v1 uses 64-bit identifiers and millisecond positions. Field names are
// snake_case on the wire (see `wire`).

@Serializable
data class ServerInfo(
    val name: String,
    val version: String,
    val path: String,
    val you: ServerIdentity? = null,
    val tailnetName: String? = null,
    val httpsUrl: String? = null,
)

@Serializable
data class ServerIdentity(val loginName: String, val displayName: String, val role: String)

@Serializable
data class Library(
    val id: Long,
    val name: String,
    val kind: String,
    val itemCount: Int,
    val roots: List<RootStatus>,
    val scan: ScanStatus,
)

@Serializable
data class RootStatus(val path: String, val available: Boolean, val lastSeen: Long? = null)

@Serializable
data class ScanStatus(
    val state: String,
    val filesSeen: Int,
    val filesTotal: Int? = null,
    val filesProbed: Int,
    val lastError: String? = null,
    val dirsUnavailable: Int,
)

@Serializable
data class Home(val continueWatching: List<MediaItem>, val recentlyAdded: List<MediaItem>, val rows: List<HomeRow>)

@Serializable
data class HomeRow(val title: String, val libraryId: Long? = null, val items: List<MediaItem>)

@Serializable
data class ItemPage(val items: List<MediaItem>, val next: String? = null, val total: Int? = null)

@Serializable
data class FolderPage(
    val at: FolderRef,
    val parents: List<FolderRef>,
    val folders: List<FolderEntry>,
    val items: List<MediaItem>,
    val next: String? = null,
    val total: Int,
)

@Serializable
data class FolderRef(val folder: String, val name: String)

@Serializable
data class FolderEntry(val folder: String, val name: String, val itemCount: Int)

@Serializable
data class ArtRef(
    val url: String,
    val width: Int? = null,
    val height: Int? = null,
    val source: String,
    val attribution: String? = null,
    val generator: String? = null,
)

@Serializable
data class MediaProgress(val positionMs: Long, val durationMs: Long, val watched: Boolean, val updatedAt: Long)

/** Lists omit the detail-only fields, from [overview] on. */
@Serializable
data class MediaItem(
    val id: Long,
    val kind: String,
    val title: String,
    val parentTitle: String? = null,
    val year: Int? = null,
    val subtitle: String? = null,
    val poster: ArtRef? = null,
    val backdrop: ArtRef? = null,
    val progress: MediaProgress? = null,
    val badges: List<String>,
    val childCount: Int? = null,
    val unwatchedCount: Int? = null,
    val available: Boolean,
    val addedAt: Long,
    val durationMs: Long? = null,
    val overview: String? = null,
    val runtimeMs: Long? = null,
    val showId: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumbers: List<Int> = emptyList(),
    val genres: List<String> = emptyList(),
    val assets: List<MediaAsset> = emptyList(),
)

@Serializable
data class MediaAsset(
    val id: Long,
    val path: String,
    val size: Long,
    val container: String,
    val durationMs: Long? = null,
    val edition: String? = null,
    val label: String,
    val hdr: String? = null,
    val available: Boolean,
    val probe: MediaProbe? = null,
    val subtitleFiles: List<SubtitleFile> = emptyList(),
)

@Serializable
data class MediaProbe(val tracks: List<MediaTrack>, val chapters: List<MediaChapter>, val hasIndex: Boolean = true)

@Serializable
data class MediaTrack(
    /** The number the server's play requests take. */
    val index: Int,
    /** The number in the file, which is how a player names the track. */
    val id: Long? = null,
    val kind: String,
    val codec: String,
    val channels: Int? = null,
    val language: String? = null,
    val title: String? = null,
    @SerialName("default") val isDefault: Boolean,
    val forced: Boolean,
    val hearingImpaired: Boolean,
    val hdr: TrackHdr? = null,
)

@Serializable
data class TrackHdr(val format: String, val dovi: DolbyVision? = null)

@Serializable
data class DolbyVision(val profile: Int)

@Serializable
data class MediaChapter(val startMs: Long, val endMs: Long? = null, val title: String? = null)

@Serializable
data class SubtitleFile(
    val track: Int,
    val path: String,
    val codec: String,
    val language: String? = null,
    val title: String? = null,
    val forced: Boolean,
    val hearingImpaired: Boolean,
)
