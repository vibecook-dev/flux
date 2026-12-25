package dev.vibecook.flux.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem as PlayerItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import dev.vibecook.flux.core.FluxApi
import dev.vibecook.flux.core.MediaAsset
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.PlaybackRequest
import dev.vibecook.flux.core.PlayerTrack
import dev.vibecook.flux.core.ProgressWriter
import dev.vibecook.flux.core.Route
import dev.vibecook.flux.core.Stream
import dev.vibecook.flux.core.TrackMatcher
import dev.vibecook.flux.core.open
import dev.vibecook.flux.forScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val SKIP_MS = 10_000L

/**
 * Plays one title for one visit to the player: opens a stream, steps down
 * to a safer one when it fails, and reports the position. Main thread only.
 */
@OptIn(UnstableApi::class)
class PlayerSession(
    context: Context,
    private val api: FluxApi,
    private val summary: MediaItem,
    private var request: PlaybackRequest,
    private val writer: ProgressWriter,
    private val scope: CoroutineScope,
) : Player.Listener {
    sealed interface State {
        data object Opening : State

        data object Playing : State

        data object Ended : State

        class Failed(val message: String) : State
    }

    var state by mutableStateOf<State>(State.Opening)
        private set
    var stream by mutableStateOf<Stream?>(null)
        private set

    /** Not paused. True while it buffers, too. */
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set

    /** The server's numbers of the tracks in use. */
    var audioTrack by mutableStateOf<Int?>(null)
        private set
    var subtitleTrack by mutableStateOf<Int?>(null)
        private set

    val asset: MediaAsset? get() = stream?.asset
    val durationMs: Long
        get() = stream?.response?.durationMs ?: player.duration.takeIf { it != C.TIME_UNSET } ?: 0

    private val context = context.applicationContext
    private val audioAttributes =
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()

    val player: ExoPlayer = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
        .setMediaSourceFactory(
            // The server can take a while to convert the first segment. Media
            // needs no device key, so none is sent.
            DefaultMediaSourceFactory(DefaultHttpDataSource.Factory().setReadTimeoutMs(30_000)),
        )
        .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
        .setHandleAudioBecomingNoisy(true)
        .setSeekBackIncrementMs(SKIP_MS)
        .setSeekForwardIncrementMs(SKIP_MS)
        .build()

    /**
     * For Alexa's "pause" and "rewind", which don't arrive as keys. Only while
     * the app is in front, or "play" would start the film behind the launcher.
     */
    private var mediaSession: MediaSession? = null
    private var inFront = false
    private var closed = false

    private var details: MediaItem? = null
    private var opening: Job? = null
    private var ticker: Job? = null
    private var captions: Job? = null

    /** The stream reached its start position. A report before that could erase the resume point. */
    private var started = false
    private var tracksChosen = false

    /** Null until the user decides: then a forced track shows by itself. */
    private var wantsSubtitles: Boolean? = if (request.subtitleTrack != null) true else null

    /** A stream the server has dropped is worth asking for once more, not forever. */
    private var renewed = false

    init {
        player.addListener(this)
        // Kept from one stream to the next: a film that was paused, or left
        // while it opened, stays paused.
        player.playWhenReady = true
        open(Route.ORIGINAL)
    }

    /** Starts again where playback stopped. */
    fun retry() {
        renewed = false
        player.play()
        open(Route.ORIGINAL)
    }

    fun watchAgain() {
        if (state != State.Ended) return
        player.seekTo(0)
        player.prepare() // Does nothing unless the app was in the background since the end.
        player.play()
    }

    fun togglePlaying() = if (player.playWhenReady) player.pause() else player.play()

    fun seekTo(positionMs: Long) {
        // Short of the end: only watching gets there.
        val last = (durationMs - 1_000).takeIf { it > 0 } ?: Long.MAX_VALUE
        player.seekTo(positionMs.coerceIn(0, last))
    }

    fun chooseAudio(track: Int) {
        if (track == audioTrack) return
        request = request.copy(audioTrack = track)
        if (!selectAudio(track)) open(stream?.route ?: Route.ORIGINAL)
    }

    fun chooseSubtitles(track: Int?) {
        if (track == subtitleTrack) return
        val burned = stream?.response?.plan?.video?.burnSubtitle
        request = request.copy(subtitleTrack = track)
        wantsSubtitles = track != null
        if (burned != null || !selectSubtitles(track)) open(stream?.route ?: Route.ORIGINAL)
    }

    /** The app is in the background: give the decoders back and keep the place. */
    fun suspend() {
        inFront = false
        player.pause()
        player.stop()
        endSession()
    }

    fun resume() {
        if (closed) return
        inFront = true
        if (mediaSession == null) mediaSession = MediaSession.Builder(context, player).build()
        // Also a stream that opened in the meantime.
        val waiting = state == State.Playing || state == State.Opening
        if (waiting && player.mediaItemCount > 0 && player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun endSession() {
        mediaSession?.release()
        mediaSession = null
    }

    /** Reports the last position. The writer sends it after this session is gone. */
    fun close() {
        closed = true
        opening?.cancel()
        captions?.cancel()
        report(paused = true)
        started = false
        ticker?.cancel()
        player.pause()
        // One more "ready" would start the reports again.
        player.removeListener(this)
        endSession()
    }

    fun release() {
        close()
        player.release()
    }

    private fun open(route: Route) {
        report(paused = true)
        opening?.cancel()
        captions?.cancel()
        ticker?.cancel()
        started = false
        tracksChosen = false
        stream = null
        state = State.Opening
        player.stop()
        player.clearMediaItems()
        opening = scope.launch {
            try {
                val item = details ?: api.item(summary.id).also { details = it }
                val tv = withContext(Dispatchers.Default) { context.probeTv(audioAttributes) }
                val opened = api.open(request.resumingAt(writer.positionMs), item, tv, route)
                stream = opened
                // Until onTracksChanged has matched the server's tracks to the player's.
                player.trackSelectionParameters = TrackSelectionParameters.Builder()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                player.setMediaItem(playerItem(opened), opened.response.resumeMs)
                if (inFront) player.prepare()
            } catch (e: Exception) {
                fail(e.forScreen ?: throw e)
            }
        }
    }

    private fun playerItem(stream: Stream): PlayerItem {
        val response = stream.response
        val item = PlayerItem.Builder().setUri(api.resourceUrl(response.url).toString()).setMediaMetadata(
            MediaMetadata.Builder().setTitle(summary.title).setArtist(summary.parentTitle).build(),
        )
        if (response.isDirect) {
            item.setSubtitleConfigurations(
                response.subtitles.map {
                    PlayerItem.SubtitleConfiguration.Builder(api.resourceUrl(it.url).toString().toUri())
                        .setMimeType(MimeTypes.TEXT_VTT).setId(TrackMatcher.captionId(it.track))
                        .setLanguage(it.language).setLabel(it.label).build()
                },
            )
        } else {
            item.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return item.build()
    }

    override fun onTracksChanged(tracks: Tracks) {
        val stream = stream ?: return
        if (tracks.isEmpty || tracksChosen) return
        tracksChosen = true
        // ExoPlayer plays on without a track it can't decode, and says nothing.
        val unplayable = listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO).any { tracks.containsType(it) && !tracks.isTypeSupported(it, true) }
        if (unplayable) {
            stepDown("This Fire TV can’t play this title.")
            return
        }
        if (!selectAudio(request.audioTrack) && request.audioTrack != null) {
            stepDown("This audio track isn’t available. Choose another one.")
            return
        }
        val response = stream.response
        val burned = response.plan.video.burnSubtitle
        val wanted = request.subtitleTrack
            ?: response.subtitles.firstOrNull { it.forced }?.track?.takeIf { wantsSubtitles == null }
        when {
            burned != null -> subtitleTrack = burned
            !selectSubtitles(wanted) && request.subtitleTrack != null ->
                fail("This subtitle track isn’t available. Choose another track or turn subtitles off.")
        }
    }

    /** False when this stream doesn't have the track. */
    private fun selectAudio(track: Int?): Boolean {
        val stream = stream ?: return false
        val tracks = tracks(C.TRACK_TYPE_AUDIO)
        val index = TrackMatcher.audio(stream, track, tracks.map { it.second }) ?: return false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(tracks[index].first).build()
        audioTrack = track ?: stream.response.plan.audio.firstOrNull()?.track
        return true
    }

    private fun selectSubtitles(track: Int?): Boolean {
        val stream = stream ?: return false
        val tracks = tracks(C.TRACK_TYPE_TEXT)
        val chosen = track?.let {
            tracks[TrackMatcher.subtitle(stream, it, tracks.map { found -> found.second }) ?: return false].first
        }
        captions?.cancel()
        subtitleTrack = track
        val file = stream.response.subtitles.firstOrNull { stream.response.isDirect && it.track == track }
        if (file == null) {
            showSubtitles(chosen)
            return true
        }
        // ExoPlayer loads no more of the film until it has all of a subtitle
        // file, which the server may first have to collect from the film. So
        // the film plays on without subtitles until the server has the file.
        showSubtitles(null)
        captions = scope.launch {
            try {
                api.awaitCaptions(file.url)
                showSubtitles(chosen)
            } catch (e: Exception) {
                if (e.forScreen == null) throw e
                subtitleTrack = null
            }
        }
        return true
    }

    private fun showSubtitles(track: TrackSelectionOverride?) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, track == null)
            .apply { if (track != null) setOverrideForType(track) }
            .build()
    }

    private fun tracks(type: Int): List<Pair<TrackSelectionOverride, PlayerTrack>> =
        player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
            List(group.length) { index ->
                val format = group.getTrackFormat(index)
                TrackSelectionOverride(group.mediaTrackGroup, index) to
                    PlayerTrack(format.id, format.label, group.isTrackSupported(index, true))
            }
        }

    override fun onPlaybackStateChanged(playbackState: Int) {
        buffering = playbackState == Player.STATE_BUFFERING
        when (playbackState) {
            Player.STATE_READY -> if (!started) {
                started = true
                state = State.Playing
                report()
                ticker = scope.launch {
                    while (true) {
                        delay(10_000)
                        if (!player.isPlaying) continue
                        renewed = false
                        report()
                    }
                }
            }
            Player.STATE_ENDED -> if (started) {
                state = State.Ended
                report()
            }
            Player.STATE_BUFFERING, Player.STATE_IDLE -> Unit
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        playing = playWhenReady
        if (!playWhenReady) report()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK) return
        // The remote's Play button does this too, without the "Finished" screen.
        if (state == State.Ended) state = State.Playing
        report()
    }

    override fun onPlayerError(error: PlaybackException) {
        record(paused = true, interrupted = true)
        started = false
        when {
            // The server forgets a stream after a while, or when it restarts.
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !renewed -> {
                renewed = true
                open(stream?.route ?: Route.ORIGINAL)
            }
            error.errorCode in 2000..2999 -> fail("The stream was interrupted. Check the server and the network, then try again.")
            else -> stepDown("This Fire TV couldn’t play the title. (${error.errorCodeName})")
        }
    }

    private fun stepDown(message: String) {
        val next = stream?.let { it.route.after(it.response) }
        if (next == null) fail(message) else open(next)
    }

    private fun fail(message: String) {
        started = false
        ticker?.cancel()
        player.stop()
        state = State.Failed(message)
    }

    private fun report(paused: Boolean = !player.playWhenReady || state == State.Ended) {
        if (started) record(paused, interrupted = false)
    }

    private fun record(paused: Boolean, interrupted: Boolean) {
        val response = stream?.response ?: return
        val position = if (state == State.Ended) durationMs else player.currentPosition
        writer.record(response.sessionId, position, paused, interrupted)
    }
}
