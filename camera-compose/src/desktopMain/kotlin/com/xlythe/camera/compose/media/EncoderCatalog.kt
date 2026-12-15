package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.MimeType

/** Whether this machine's media runtime can encode something. */
internal sealed interface EncoderSupport {
    /** It can, with [elements], the first being the encoder. */
    data class Supported(
        /** The elements that do it, encoder first. */
        val elements: List<String>,
    ) : EncoderSupport

    /** The runtime lacks [missing], so it can't. [message] says what provides them. */
    data class Unsupported(
        /** The elements it lacks; where any one of several would do, they're joined with "or". */
        val missing: List<String>,
        /** What's missing and what provides it on this OS. */
        val message: String,
    ) : EncoderSupport

    /** The library doesn't encode this on the desktop yet, whatever the machine has. */
    data object NotImplemented : EncoderSupport
}

/** A picture format. */
internal enum class StillFormat(
    /** Its MIME type. */
    val mimeType: MimeType,
) {
    /** JPEG, through libjpeg-turbo, with EXIF in an APP1 segment. */
    JPEG(MimeType.JPEG),

    /** PNG, through libpng, with EXIF in an eXIf chunk. Lossless, and large. */
    PNG(MimeType("image/png")),

    /** HEIF, which no desktop runtime encodes as a picture yet (#619). */
    HEIC(MimeType.HEIC),
}

/** A video codec, recorded into MP4. */
internal enum class VideoCodec(
    /** The parser that readies the encoder's stream for the muxer. */
    val parser: String,
    /** The parser's output as mp4mux takes it: parameter sets in the sample entry, whole frames. */
    val muxCaps: String,
) {
    /** H.264, which every desktop plays. */
    H264("h264parse", "video/x-h264,stream-format=avc,alignment=au"),

    /** HEVC, about half H.264's size for the same quality, where the machine encodes it. */
    HEVC("h265parse", "video/x-h265,stream-format=hvc1,alignment=au"),
}

/** A video encoder a recording may use, and the codec it makes. */
internal data class VideoEncoderChoice(
    /** The encoder element. */
    val element: String,
    /** What it encodes. */
    val codec: VideoCodec,
)

/**
 * Which encoders this machine's runtime has, picked in the order [MediaRuntime] prefers: the
 * OS's own first, never a GPL one. Asked before anything is opened or written, so a capture the
 * machine can't make fails at once and says why, rather than partway through a file.
 */
internal class EncoderCatalog(
    /** The OS, which decides the encoders and the advice. */
    private val os: DesktopOs,
    /** Whether the runtime has an element factory; replaced in tests to take encoders away. */
    private val hasElement: (String) -> Boolean,
    /** The runtime's version and where it came from, for messages. */
    private val runtimeName: String,
) {
    constructor(runtime: MediaRuntime) : this(
        runtime.platform.os,
        runtime::hasElement,
        "GStreamer ${runtime.version} from ${runtime.location.description}",
    )

    /** Whether pictures in [format] can be encoded. */
    fun still(format: StillFormat): EncoderSupport = when (format) {
        StillFormat.JPEG -> need("JPEG pictures", STILL_ELEMENTS + "jpegenc")
        StillFormat.PNG -> need("PNG pictures", STILL_ELEMENTS + "pngenc")
        StillFormat.HEIC -> EncoderSupport.NotImplemented
    }

    /**
     * Whether frames are converted and turned on the GPU, through Direct3D 11, rather than in
     * software: on Windows, where GStreamer's software conversion of a 1080p frame takes longer
     * than the frame lasts on an ARM64 machine.
     */
    val direct3d: Boolean
        get() = os == DesktopOs.WINDOWS && D3D11_ELEMENTS.all(hasElement)

    /** Whether video in [codec] can be recorded into MP4. */
    fun video(codec: VideoCodec): EncoderSupport {
        val encoders = videoEncoders(codec)
        val encoder = encoders.firstOrNull(hasElement)
        val support = need("${codec.label} video", VIDEO_ELEMENTS + codec.parser)
        return when {
            encoder == null -> unsupported(
                "${codec.label} video",
                listOf(encoders.joinToString(" or ")) +
                    ((support as? EncoderSupport.Unsupported)?.missing ?: emptyList()),
            )
            support is EncoderSupport.Supported -> EncoderSupport.Supported(listOf(encoder) + support.elements)
            else -> support
        }
    }

    /**
     * The encoders a recording of [codec] may use, in the order it tries them: the machine's
     * encoders of [codec], then, for another codec, its H.264 ones, which every desktop plays. A
     * recording whose encoder fails before any video is in its file goes on with the next.
     */
    fun videoChoices(codec: VideoCodec): List<VideoEncoderChoice> {
        val fallback = if (codec != VideoCodec.H264 && video(VideoCodec.H264) is EncoderSupport.Supported) {
            listOf(VideoCodec.H264)
        } else {
            emptyList()
        }
        return (listOf(codec) + fallback).flatMap { each ->
            videoEncoders(each).filter(hasElement).map { VideoEncoderChoice(it, each) }
        }
    }

    /** Whether sound can be recorded as AAC. */
    fun audio(): EncoderSupport {
        val encoders = MediaRuntime.aacEncoders(os)
        val encoder = encoders.firstOrNull(hasElement)
        val support = need("AAC sound", AUDIO_ELEMENTS)
        return when {
            encoder == null -> unsupported(
                "AAC sound",
                listOf(encoders.joinToString(" or ")) +
                    ((support as? EncoderSupport.Unsupported)?.missing ?: emptyList()),
            )
            support is EncoderSupport.Supported -> EncoderSupport.Supported(listOf(encoder) + support.elements)
            else -> support
        }
    }

    /** The source element for the OS's default microphone, or null where the runtime has none. */
    fun microphone(): String? = microphoneSources(os).firstOrNull(hasElement)

    /** [codec]'s encoders on this OS, in the order they're picked. */
    fun videoEncoders(codec: VideoCodec): List<String> = when (codec) {
        VideoCodec.H264 -> MediaRuntime.h264Encoders(os)
        // x265enc is never picked: it's GPL. Linux encodes HEVC only on VA-API hardware.
        VideoCodec.HEVC -> when (os) {
            DesktopOs.MACOS -> listOf("vtenc_h265")
            DesktopOs.WINDOWS -> listOf("mfh265enc")
            DesktopOs.LINUX -> listOf("vah265enc")
        }
    }

    private fun need(what: String, elements: List<String>): EncoderSupport {
        val missing = elements.filterNot(hasElement)
        return if (missing.isEmpty()) EncoderSupport.Supported(elements) else unsupported(what, missing)
    }

    private fun unsupported(what: String, missing: List<String>) = EncoderSupport.Unsupported(
        missing,
        "$what needs ${missing.joinToString()}, which $runtimeName lacks. ${advice(missing)}",
    )

    /** What provides [missing] on this OS. */
    private fun advice(missing: List<String>): String = when (os) {
        DesktopOs.LINUX -> {
            val packages = missing.flatMap { it.split(" or ") }.mapNotNull(LINUX_PACKAGES::get).distinct()
            if (packages.isEmpty()) {
                "The distribution's GStreamer packages provide them."
            } else {
                "On Debian and Ubuntu, ${packages.joinToString()} provide them."
            }
        }
        DesktopOs.MACOS, DesktopOs.WINDOWS ->
            "GStreamer's runtime from https://gstreamer.freedesktop.org/download/ includes " +
                "every one the OS can run; a bundled runtime has to keep the plugins that " +
                "provide them, and an OS encoder needs the OS to have that codec."
    }

    /** How messages name [this]. */
    private val VideoCodec.label: String
        get() = when (this) {
            VideoCodec.H264 -> "H.264"
            VideoCodec.HEVC -> "HEVC"
        }

    companion object {
        /** What every picture needs: frames in, a crop, a turn, a conversion, and bytes out. */
        val STILL_ELEMENTS: List<String> =
            listOf("appsrc", "appsink", "videoconvert", "videocrop", "videoflip")

        /** What every recording's video needs besides its encoder and parser. */
        val VIDEO_ELEMENTS: List<String> =
            listOf("appsrc", "queue", "videoconvert", "videocrop", "videoflip", "mp4mux", "filesink")

        /** What converting, cropping and turning frames on the GPU needs. */
        val D3D11_ELEMENTS: List<String> = listOf("d3d11upload", "d3d11convert", "d3d11download")

        /** What a recording's sound needs besides its encoder. */
        val AUDIO_ELEMENTS: List<String> = listOf("audioconvert", "audioresample", "aacparse")

        /**
         * The samples [encoder] puts before the sound it's given, which decoders play as the
         * file's first sound: AAC's one-frame overlap, and AudioToolbox's further priming. mp4mux
         * writes no edit list to skip them, so a recording starts its sound this much earlier.
         * Media Foundation's encoder drops its own priming, and VisualOn's adds more. Each encoder
         * a test machine has is measured against this by decoding what it encodes.
         */
        fun aacPrimingSamples(encoder: String): Int = when (encoder) {
            "atenc" -> 2112
            "mfaacenc" -> 0
            "voaacenc" -> 1600
            else -> 1024
        }

        /** The OS's microphone sources, in the order they're picked. */
        fun microphoneSources(os: DesktopOs): List<String> = when (os) {
            DesktopOs.MACOS -> listOf("osxaudiosrc")
            DesktopOs.WINDOWS -> listOf("wasapi2src", "wasapisrc")
            DesktopOs.LINUX -> listOf("pulsesrc", "pipewiresrc", "alsasrc")
        }

        /** The Debian and Ubuntu package with each element. */
        private val LINUX_PACKAGES = mapOf(
            "jpegenc" to "gstreamer1.0-plugins-good",
            "pngenc" to "gstreamer1.0-plugins-good",
            "videocrop" to "gstreamer1.0-plugins-good",
            "videoflip" to "gstreamer1.0-plugins-good",
            "mp4mux" to "gstreamer1.0-plugins-good",
            "aacparse" to "gstreamer1.0-plugins-good",
            "pulsesrc" to "gstreamer1.0-pulseaudio",
            "h264parse" to "gstreamer1.0-plugins-bad",
            "h265parse" to "gstreamer1.0-plugins-bad",
            "openh264enc" to "gstreamer1.0-plugins-bad",
            "vah264enc" to "gstreamer1.0-plugins-bad",
            "vah265enc" to "gstreamer1.0-plugins-bad",
            "avenc_aac" to "gstreamer1.0-libav",
        )
    }
}
