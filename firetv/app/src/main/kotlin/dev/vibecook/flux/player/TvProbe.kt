package dev.vibecook.flux.player

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.Build
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import dev.vibecook.flux.core.AudioCap
import dev.vibecook.flux.core.TvCapabilities
import dev.vibecook.flux.core.VideoCap

private fun Context.hdrTypes(): Set<Int> {
    val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return emptySet()
    val types = if (Build.VERSION.SDK_INT >= 34) {
        display.mode.supportedHdrTypes
    } else {
        @Suppress("DEPRECATION") display.hdrCapabilities?.supportedHdrTypes
    }
    return types?.toSet().orEmpty()
}

fun Context.showsHdr() = hdrTypes().isNotEmpty()

/**
 * What this device, its screen and its audio output play right now. Asked
 * before each play, because an HDMI input or a sound setting changes the
 * answer. Not for the main thread: the first query of the decoders is slow.
 */
@OptIn(UnstableApi::class)
fun Context.probeTv(audioAttributes: AudioAttributes): TvCapabilities {
    val hdr = hdrTypes()
    return TvCapabilities(
        model = Build.MODEL.filter { it.isLetterOrDigit() || it in "-_" }.ifEmpty { "unknown" },
        video = videoCaps(hdr),
        audio = audioCaps(AudioCapabilities.getCapabilities(this, audioAttributes, /* routedDevice = */ null, emptyList())),
        displayHdr = hdr.isNotEmpty(),
    )
}

// Older versions report none of the newer profiles.
@SuppressLint("InlinedApi")
@OptIn(UnstableApi::class)
private fun videoCaps(hdr: Set<Int>): List<VideoCap> = buildList {
    val formats = buildList {
        if (Display.HdrCapabilities.HDR_TYPE_HDR10 in hdr) add("hdr10")
        if (Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in hdr) add("hdr10_plus")
        if (Display.HdrCapabilities.HDR_TYPE_HLG in hdr) add("hlg")
    }

    fun add(codec: String, mime: String, eight: List<String>, ten: String? = null, tenBit: Set<Int> = emptySet(), dovi: List<Int> = emptyList()) {
        val decoders = decoders(mime)
        // A software decoder claims sizes that it can't play in time. An
        // emulator has nothing else, so H.264 is always accepted.
        val decoder = decoders.firstOrNull { it.hardwareAccelerated } ?: decoders.firstOrNull().takeIf { codec == "h264" } ?: return
        val size = SIZES.firstOrNull { (width, height) -> decoder.isVideoSizeAndRateSupported(width, height, 24.0) } ?: return
        val ten10 = ten != null && decoder.profileLevels.any { it.profile in tenBit }
        add(
            VideoCap(
                codec, if (ten10) eight + ten else eight, if (ten10) 10 else 8, size.first, size.second,
                hdr = if (!ten10) emptyList() else if (dovi.isEmpty()) formats else formats + "dolby_vision", doviProfiles = dovi,
            ),
        )
    }

    // Plain Baseline is left out: hardware decoders refuse its rare slice groups.
    add("h264", MimeTypes.VIDEO_H264, listOf("Constrained Baseline", "Main", "High"))
    add(
        "hevc", MimeTypes.VIDEO_H265, listOf("Main"), "Main 10",
        setOf(CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10, CodecProfileLevel.HEVCProfileMain10HDR10Plus),
        dolbyVision(hdr),
    )
    add(
        "av1", MimeTypes.VIDEO_AV1, listOf("Main"), "Main",
        setOf(CodecProfileLevel.AV1ProfileMain10, CodecProfileLevel.AV1ProfileMain10HDR10, CodecProfileLevel.AV1ProfileMain10HDR10Plus),
    )
    add(
        "vp9", MimeTypes.VIDEO_VP9, listOf("Profile 0"), "Profile 2",
        setOf(CodecProfileLevel.VP9Profile2, CodecProfileLevel.VP9Profile2HDR, CodecProfileLevel.VP9Profile2HDR10Plus),
    )
}

/**
 * The HEVC profiles only, which are the ones in films. Without a Dolby
 * Vision screen, profile 8 still plays as HDR10 and 5 needs the server.
 */
@SuppressLint("InlinedApi")
@OptIn(UnstableApi::class)
private fun dolbyVision(hdr: Set<Int>): List<Int> {
    if (Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION !in hdr) return emptyList()
    val profiles = decoders(MimeTypes.VIDEO_DOLBY_VISION).flatMap { it.profileLevels.toList() }.mapTo(HashSet()) { it.profile }
    return listOf(5 to CodecProfileLevel.DolbyVisionProfileDvheStn, 8 to CodecProfileLevel.DolbyVisionProfileDvheSt)
        .filter { it.second in profiles }.map { it.first }
}

@OptIn(UnstableApi::class)
private fun audioCaps(output: AudioCapabilities): List<AudioCap> {
    fun plays(mime: String, vararg encodings: Int) = encodings.any(output::supportsEncoding) || decoders(mime).isNotEmpty()
    return buildList {
        add(AudioCap("aac", 8))
        add(AudioCap("pcm", 8))
        if (plays(MimeTypes.AUDIO_AC3, C.ENCODING_AC3)) add(AudioCap("ac3", 6))
        if (plays(MimeTypes.AUDIO_E_AC3, C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC)) add(AudioCap("eac3", 8))
        if (plays(MimeTypes.AUDIO_TRUEHD, C.ENCODING_DOLBY_TRUEHD)) add(AudioCap("true_hd", 8))
        if (plays(MimeTypes.AUDIO_DTS, C.ENCODING_DTS)) add(AudioCap("dts", 8))
        if (plays(MimeTypes.AUDIO_FLAC)) add(AudioCap("flac", 8))
        if (plays(MimeTypes.AUDIO_OPUS)) add(AudioCap("opus", 8))
        if (plays(MimeTypes.AUDIO_VORBIS)) add(AudioCap("vorbis", 8))
        if (plays(MimeTypes.AUDIO_MPEG)) add(AudioCap("mp3", 2))
    }
}

@OptIn(UnstableApi::class)
private fun decoders(mime: String): List<MediaCodecInfo> = try {
    MediaCodecUtil.getDecoderInfos(mime, /* secure = */ false, /* tunneling = */ false)
} catch (_: MediaCodecUtil.DecoderQueryException) {
    emptyList()
}

private val SIZES = listOf(4096 to 2160, 3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)
