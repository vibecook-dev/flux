package dev.vibecook.flux.core

import java.util.Locale
import kotlin.math.roundToLong

data class Featured(val item: MediaItem, val heading: String)

val Home.featured: Featured?
    get() {
        continueWatching.firstOrNull { it.canPlay }?.let {
            return Featured(it, if (it.resumeFraction == null) "Up next" else "Continue watching")
        }
        recentlyAdded.firstOrNull { it.available }?.let { return Featured(it, "Recently added") }
        return (continueWatching.firstOrNull() ?: recentlyAdded.firstOrNull())?.let { Featured(it, "Source offline") }
    }

val ArtRef.credit: String?
    get() = when (source) {
        "generated" -> if (generator.isNullOrEmpty()) "AI-generated" else "AI-generated · $generator"
        "frame" -> "Frame"
        "custom", "provider" -> attribution
        else -> null
    }

object MediaTime {
    fun runtime(ms: Long?): String? {
        if (ms == null || ms <= 0) return null
        if (ms < 59_500) return "${(ms / 1000.0).roundToLong().coerceAtLeast(1)}s"
        val minutes = (ms / 60_000.0).roundToLong()
        return when {
            minutes < 60 -> "${minutes}m"
            minutes % 60 == 0L -> "${minutes / 60}h"
            else -> "${minutes / 60}h ${minutes % 60}m"
        }
    }

    fun clock(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        val mmss = String.format(Locale.ROOT, "%02d:%02d", seconds / 60 % 60, seconds % 60)
        return if (seconds < 3600) mmss else "${seconds / 3600}:$mmss"
    }
}

val MediaItem.isSeries: Boolean get() = kind == "season" || kind == "show"
val MediaItem.canPlay: Boolean get() = available && !isSeries
val MediaItem.isWatched: Boolean get() = if (isSeries) unwatchedCount == 0 else progress?.watched == true

/** A rewatch can keep its watched flag while having a valid resume point. */
val MediaItem.resumeFraction: Float?
    get() = progress?.takeIf { it.durationMs > 0 && it.positionMs > 0 && it.positionMs < it.durationMs }
        ?.let { (it.positionMs.toDouble() / it.durationMs).toFloat() }

val MediaItem.remaining: String?
    get() = progress?.takeIf { resumeFraction != null }
        ?.let { MediaTime.runtime(it.durationMs - it.positionMs) }?.let { "$it left" }

val MediaItem.playTitle: String
    get() = when {
        resumeFraction != null -> "Resume"
        isWatched -> "Play again"
        else -> "Play"
    }

val MediaItem.caption: String
    get() {
        if (!available) return "Offline"
        remaining?.let { return it }
        val unwatched = unwatchedCount ?: 0
        if (isSeries && unwatched > 0) return "$unwatched unwatched"
        return subtitle ?: year?.toString() ?: MediaTime.runtime(durationMs)
            ?: kind.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }

val MediaItem.metadataLine: String
    get() = listOf(
        subtitle.takeIf { it != title }, year?.toString(), MediaTime.runtime(durationMs ?: runtimeMs),
        badges.take(2).joinToString(" · "),
    ).filterNot { it.isNullOrEmpty() }.joinToString("  ·  ")

/** An audio or subtitle track in a menu. [index] is the server's track index. */
data class TrackChoice(val index: Int, val title: String, val burnedIn: Boolean)

private val pictureSubtitles = setOf("pgs", "vob_sub", "dvb_sub")

/** Files say "fra" or "deu", which not every Java knows by name. */
private val shortCodes by lazy { Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).isO3Language } }

private fun trackChoice(
    index: Int, language: String?, title: String?, codec: String, channels: Int?, forced: Boolean, sdh: Boolean,
): TrackChoice {
    val name = language?.takeUnless { it.isEmpty() || it == "und" }?.let { code ->
        Locale.forLanguageTag(shortCodes[code] ?: code).displayLanguage.ifEmpty { code }
    }
    val parts = listOf(name, title.takeIf { it != name }).filterNot { it.isNullOrEmpty() }
        .ifEmpty { listOf("Track ${index + 1}") } + listOfNotNull(
        codec.replace('_', ' ').uppercase(Locale.ROOT),
        channels?.let { "$it ch" },
        if (forced) "Forced" else null,
        if (sdh) "SDH" else null,
    )
    return TrackChoice(index, parts.joinToString(" · "), codec in pictureSubtitles)
}

private fun MediaAsset.options(kind: String) = probe?.tracks.orEmpty().filter { it.kind == kind }.map {
    trackChoice(it.index, it.language, it.title, it.codec, it.channels, it.forced, it.hearingImpaired)
}

val MediaAsset.audioOptions: List<TrackChoice> get() = options("audio")

val MediaAsset.subtitleOptions: List<TrackChoice>
    get() = options("subtitle") + subtitleFiles.map {
        trackChoice(it.track, it.language, it.title, it.codec, null, it.forced, it.hearingImpaired)
    }

val MediaAsset.versionLabel: String
    get() = listOf(edition, label, container.replace('_', ' ').uppercase(Locale.ROOT))
        .filterNot { it.isNullOrEmpty() }.joinToString(" · ")

/** The version the server picks by itself, so the track menus describe that file (flux-server's `best_asset`). */
fun List<MediaAsset>.preferred(displayHdr: Boolean): MediaAsset? {
    val first = firstOrNull { it.available } ?: return null
    if (displayHdr || first.isSdr) return first
    return firstOrNull { it.available && it.edition == first.edition && it.isSdr } ?: first
}

private val MediaAsset.isSdr get() = hdr == null || hdr == "sdr"
