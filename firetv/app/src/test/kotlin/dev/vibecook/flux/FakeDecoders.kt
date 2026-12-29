package dev.vibecook.flux

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.rules.ExternalResource
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList

/**
 * Gives the player decoders for H.264, AAC and AC-3, which Robolectric has
 * none of. They keep a film's time, but show nothing and play silence.
 */
class FakeDecoders : ExternalResource() {
    override fun before() {
        val video = MediaFormat.createVideoFormat("video/avc", 3840, 2160)
        val profiles = listOf(CodecProfileLevel.AVCProfileBaseline, CodecProfileLevel.AVCProfileMain, CodecProfileLevel.AVCProfileHigh).map {
            CodecProfileLevel().apply { profile = it; level = CodecProfileLevel.AVCLevel51 }
        }
        add(
            "video/avc", ShadowMediaCodec.CodecConfig(1_000_000, 1_000_000) { input, output -> output.put(input) },
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(video).setProfileLevels(profiles.toTypedArray())
                .setColorFormats(intArrayOf(CodecCapabilities.COLOR_FormatYUV420Flexible)).build(),
        )
        audio("audio/mp4a-latm", samples = 1024, channels = 2)
        audio("audio/ac3", samples = 1536, channels = 6)
        forgetDecoders()
    }

    override fun after() {
        ShadowMediaCodecList.reset()
        ShadowMediaCodec.clearCodecs()
        forgetDecoders()
    }

    private fun audio(mime: String, samples: Int, channels: Int) {
        val silence = ByteArray(samples * channels * Short.SIZE_BYTES)
        val format = MediaFormat.createAudioFormat(mime, 48_000, channels)
        add(
            mime, ShadowMediaCodec.CodecConfig(32_768, silence.size) { input, output ->
                input.position(input.limit())
                output.put(silence)
            },
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(format).build(),
        )
    }

    private fun add(mime: String, config: ShadowMediaCodec.CodecConfig, capabilities: CodecCapabilities) {
        val name = "fake.${mime.substringAfter('/')}"
        ShadowMediaCodec.addDecoder(name, config)
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName(name).setIsHardwareAccelerated(true).setCapabilities(capabilities).build(),
        )
    }

    @OptIn(UnstableApi::class)
    private fun forgetDecoders() = MediaCodecUtil.clearDecoderInfoCache()
}
