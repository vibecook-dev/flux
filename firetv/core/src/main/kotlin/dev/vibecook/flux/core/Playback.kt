package dev.vibecook.flux.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** [startMs] null resumes, zero restarts. Track numbers are the server's track indices. */
data class PlaybackRequest(
    val itemId: Long,
    val assetId: Long? = null,
    val audioTrack: Int? = null,
    val subtitleTrack: Int? = null,
    val startMs: Long? = null,
) {
    fun resumingAt(positionMs: Long?) = if (positionMs == null) this else copy(startMs = positionMs)
}

/**
 * What to ask the server for. A decoder can refuse a stream its own
 * capability list promised, so each failure steps down to a safer route.
 */
enum class Route {
    /** The original file where the TV can open it. */
    ORIGINAL,

    /** The same streams, repackaged by the server. */
    REPACKAGED,

    /** Converted to H.264 and stereo AAC, which every Fire TV decodes. */
    COMPATIBLE;

    /** The next route worth trying after [response] failed to play. */
    fun after(response: PlayResponse): Route? = when (this) {
        ORIGINAL -> if (response.isDirect) REPACKAGED else COMPATIBLE
        REPACKAGED -> COMPATIBLE
        COMPATIBLE -> null
    }
}

@Serializable
data class VideoCap(
    val codec: String,
    /** The names flux gives profiles. Empty means any. */
    val profiles: List<String> = emptyList(),
    val maxBitDepth: Int = 8,
    val maxWidth: Int,
    val maxHeight: Int,
    /** Formats this TV shows as they are. The server tone-maps the rest. */
    val hdr: List<String> = emptyList(),
    val doviProfiles: List<Int> = emptyList(),
)

@Serializable
data class AudioCap(val codec: String, val maxChannels: Int)

/** What this TV and its audio output can play, probed when playback starts. */
data class TvCapabilities(
    val model: String,
    val video: List<VideoCap>,
    val audio: List<AudioCap>,
    val displayHdr: Boolean,
) {
    fun plays(track: MediaTrack) = audio.any { it.codec == track.codec && (track.channels ?: 0) <= it.maxChannels }

    /** Files the server would send as they are, but Media3 plays badly. */
    fun needsRepackaging(probe: MediaProbe): Boolean {
        // The server makes no streams without a picture.
        val video = probe.tracks.firstOrNull { it.kind == "video" } ?: return false
        // Media3 treats every seek in a file without an index as a seek to zero.
        if (!probe.hasIndex) return true
        // Nor does it fall back to HEVC for Dolby Vision profile 7, the one
        // on Blu-rays. The server's repackaging leaves the HDR10 layer.
        return video.hdr?.dovi?.profile == 7 && this.video.none { 7 in it.doviProfiles }
    }
}

@Serializable
class PlayBody private constructor(
    val itemId: Long,
    val assetId: Long?,
    val audioTrack: Int?,
    val subtitleTrack: Int?,
    val startMs: Long?,
    val caps: Capabilities,
) {
    @Serializable
    class Capabilities(
        val client: String,
        val delivery: List<String>,
        val progressiveContainers: List<String>,
        val video: List<VideoCap>,
        val audio: List<AudioCap>,
        val displayHdr: Boolean,
        val subtitles: List<String>,
        val needsDemuxedAudio: Boolean,
    )

    companion object {
        /** [drawsPictures]: the player draws Blu-ray subtitles, which it can only read from the original file. */
        fun of(request: PlaybackRequest, tv: TvCapabilities, route: Route, drawsPictures: Boolean): PlayBody {
            val original = route == Route.ORIGINAL
            val limited = route == Route.COMPATIBLE
            return PlayBody(
                request.itemId, request.assetId, request.audioTrack, request.subtitleTrack, request.startMs,
                Capabilities(
                    // The server's quirks table matches on the first part.
                    client = "android-tv/${tv.model}",
                    delivery = if (original) listOf("progressive_file", "hls_fmp4") else listOf("hls_fmp4"),
                    progressiveContainers = if (original) listOf("mp4", "mov", "matroska", "web_m") else emptyList(),
                    // Offering H.264 would get a copy of the video that just failed.
                    video = if (limited) emptyList() else tv.video,
                    audio = if (limited) listOf(AudioCap("aac", 2)) else tv.audio,
                    displayHdr = tv.displayHdr,
                    subtitles = if (original && drawsPictures) listOf("web_vtt", "pgs") else listOf("web_vtt"),
                    needsDemuxedAudio = false,
                ),
            )
        }
    }
}

@Serializable
data class PlayResponse(
    val sessionId: String,
    val assetId: Long,
    val url: String,
    val startMs: Long,
    val durationMs: Long? = null,
    val plan: Plan,
    val explain: List<String> = emptyList(),
    val audio: List<AudioRendition> = emptyList(),
    val subtitles: List<SubtitleRendition> = emptyList(),
) {
    @Serializable
    data class Plan(
        val delivery: String,
        val video: VideoOp,
        val audio: List<TrackPlan> = emptyList(),
        val subtitles: List<TrackPlan> = emptyList(),
    )

    @Serializable
    data class VideoOp(val op: String, val burnSubtitle: Int? = null)

    @Serializable
    data class TrackPlan(val track: Int, val op: Operation)

    @Serializable
    data class Operation(val op: String)

    @Serializable
    data class AudioRendition(val track: Int, val label: String, val language: String? = null)

    /** A WebVTT file on the server, whatever the text track was before. */
    @Serializable
    data class SubtitleRendition(
        val track: Int,
        val label: String,
        val language: String? = null,
        val url: String,
        val forced: Boolean = false,
    )

    val isDirect: Boolean get() = plan.delivery == "progressive_file"

    val resumeMs: Long
        get() = if (durationMs != null && startMs >= durationMs) 0 else startMs.coerceAtLeast(0)

    /** How the server is serving this, in the web client's words. */
    val label: String
        get() = when {
            isDirect -> "Direct play"
            plan.video.op == "transcode" -> "Transcode"
            plan.audio.any { it.op.op != "copy" } -> "Audio conversion"
            else -> "Direct stream"
        }

    /** The server left [track] for the player to draw, in a stream that can't carry it. */
    fun losesSubtitle(track: Int?): Boolean =
        !isDirect && plan.subtitles.any { it.track == track && it.op.op == "client_render" }
}

/** An opened stream and the file it comes from. */
data class Stream(val response: PlayResponse, val asset: MediaAsset?, val route: Route)

/** Opens [item], a title's full details, on the best route this TV can play. */
suspend fun FluxApi.open(
    request: PlaybackRequest, item: MediaItem, tv: TvCapabilities, route: Route = Route.ORIGINAL,
): Stream {
    fun asset(id: Long?) = item.assets.firstOrNull { it.id == id }
    val expected = asset(request.assetId) ?: item.assets.preferred(tv.displayHdr)
    val tracks = expected?.probe?.tracks.orEmpty().filter { it.kind == "audio" }
    val audio = tracks.firstOrNull { it.index == request.audioTrack }
    // Naming a track that is neither the first nor a default one rules out
    // the original file, and with it TrueHD and DTS. The player can switch to
    // it there, if the TV decodes it.
    val unnamed = route == Route.ORIGINAL && audio != null && audio != tracks.first() && !audio.isDefault && tv.plays(audio)
    val asked = if (unnamed) request.copy(audioTrack = null) else request
    val response = play(PlayBody.of(asked, tv, route, drawsPictures = true))

    // Ask again for the same file and position.
    suspend fun again(from: PlaybackRequest, on: Route): Stream {
        val pinned = from.copy(assetId = response.assetId, startMs = response.startMs)
        return Stream(play(PlayBody.of(pinned, tv, on, drawsPictures = false)), asset(response.assetId), on)
    }
    val probe = asset(response.assetId)?.probe
    val first = Stream(response, asset(response.assetId), route)
    return when {
        response.isDirect && probe != null && tv.needsRepackaging(probe) -> try {
            again(request, Route.REPACKAGED)
        } catch (e: FluxException.Http) {
            // It can't read this file well enough. The TV still might.
            if (e.status != 501) throw e
            first
        }
        // The server puts a named track first, where [TrackMatcher] can't
        // take another one of the same name for it.
        !response.isDirect && unnamed -> again(request, route)
        // Burn the subtitles in, where nothing else can show them.
        response.losesSubtitle(request.subtitleTrack) -> again(asked, route)
        else -> first
    }
}

/** A track as the player lists it. */
data class PlayerTrack(val id: String?, val label: String?, val supported: Boolean)

/** Finds the server's tracks among the player's, which reorders and renames them. */
object TrackMatcher {
    /**
     * The index in [player] of the [wanted] audio track, or of the server's
     * choice. Null means that a new request has to name the track. Every codec
     * in a stream has a default track of its own, so the player would
     * otherwise choose by the TV's language.
     */
    fun audio(stream: Stream, wanted: Int?, player: List<PlayerTrack>): Int? {
        val response = stream.response
        val track = wanted ?: response.plan.audio.firstOrNull()?.track ?: return null
        if (response.isDirect) return original(stream, track, "audio", player)
        // Tracks of different codecs can share a name. Only the one the
        // server put first is sure to be the player's first of that name.
        val taken = if (response.audio.firstOrNull()?.track == track) emptySet() else
            response.audio.filter { it.track != track }.mapTo(HashSet()) { playlistName(it.label) }
        // One rendition per codec, best first.
        val names = response.audio.filter { it.track == track }.map { playlistName(it.label) } - taken
        return names.firstNotNullOfOrNull { name -> index(player) { it.label == name } }
    }

    /** The ID to give a WebVTT file added beside the original file. */
    fun captionId(track: Int) = "flux-captions-$track"

    /** The index in [player] of the chosen subtitles, or null when they are burned in or missing. */
    fun subtitle(stream: Stream, track: Int, player: List<PlayerTrack>): Int? {
        val response = stream.response
        val position = response.subtitles.indexOfFirst { it.track == track }
        return when {
            position < 0 -> if (response.isDirect) original(stream, track, "subtitle", player) else null
            response.isDirect -> index(player) { it.id?.substringAfterLast(':') == captionId(track) }
            else -> captionNames(response)[position].let { name -> index(player) { it.label == name } }
        }
    }

    /** The server's playlist marks repeated names with an apostrophe, and its response doesn't. */
    private fun captionNames(response: PlayResponse): List<String> {
        val taken = mutableSetOf<String>()
        return response.subtitles.map { rendition ->
            var name = rendition.label
            while (!taken.add(name)) name += "'"
            playlistName(name)
        }
    }

    private fun playlistName(label: String) = label.replace('"', '\'').replace('\n', ' ').replace('\r', ' ')

    /** Media3 names a file's tracks by their number in it, after a source prefix ("1:3") when it merged several. */
    private fun original(stream: Stream, track: Int, kind: String, player: List<PlayerTrack>): Int? {
        val tracks = stream.asset?.probe?.tracks.orEmpty()
        val id = tracks.firstOrNull { it.index == track && it.kind == kind }?.id?.toString() ?: return null
        return index(player) { it.id?.substringAfterLast(':') == id }
    }

    private fun index(player: List<PlayerTrack>, matches: (PlayerTrack) -> Boolean): Int? =
        player.indexOfFirst { it.supported && matches(it) }.takeIf { it >= 0 }
}

@Serializable
data class ProgressReport(val positionMs: Long, val paused: Boolean)

/**
 * One ordered writer per player screen, even across session retries. Keeps the
 * newest pending report, including backward seeks. Use it on one thread, the
 * one [scope] runs on. [scope] has to outlive the screen, or closing it drops
 * the last report.
 */
class ProgressWriter(
    private val scope: CoroutineScope,
    private val failureChanged: (Boolean) -> Unit = {},
    private val send: suspend (sessionId: String, report: ProgressReport) -> Unit,
) {
    private class Update(val sessionId: String, val report: ProgressReport)

    private var pending: Update? = null
    private var unsaved: Update? = null
    private var worker: Job? = null
    var positionMs: Long? = null
        private set

    fun record(sessionId: String, timeMs: Long?, paused: Boolean, interrupted: Boolean = false) {
        // A failed player can reset its clock to zero, and zero clears the
        // resume point. Honour deliberate seeks to zero in normal playback.
        if (timeMs != null && timeMs >= 0 && (!interrupted || timeMs > 0)) positionMs = timeMs
        val position = positionMs ?: return
        pending = Update(sessionId, ProgressReport(position, paused))
        flush()
    }

    /** Sends what is waiting, or retries what failed. Null when there is nothing to send. */
    fun flush(): Job? {
        worker?.let { return it }
        unsaved?.let {
            if (pending == null) pending = it
            unsaved = null
            failureChanged(false)
        }
        if (pending == null) return null
        // Lazy: an immediate dispatcher could finish the work before `worker` is set.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) deliver(pending ?: break)
            } finally {
                worker = null
            }
        }
        worker = job
        job.start()
        return job
    }

    private suspend fun deliver(update: Update) {
        pending = null
        try {
            send(update.sessionId, update.report)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (pending == null) {
                unsaved = update
                failureChanged(true)
            }
        }
    }
}
