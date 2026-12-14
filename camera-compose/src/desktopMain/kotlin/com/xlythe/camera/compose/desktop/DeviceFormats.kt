package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.Resolution

/** A frame rate as GStreamer writes it: a fraction, such as 30000/1001. */
internal data class FrameRate(
    /** The numerator. */
    val numerator: Int,
    /** The denominator, never 0. */
    val denominator: Int,
) : Comparable<FrameRate> {
    /** Frames per second. */
    val fps: Float
        get() = numerator.toFloat() / denominator

    override fun compareTo(other: FrameRate): Int =
        (numerator.toLong() * other.denominator).compareTo(other.numerator.toLong() * denominator)

    /** As GStreamer writes it. */
    override fun toString(): String = "$numerator/$denominator"

    companion object {
        /** The rate [text] writes, such as `30/1`, or null where it isn't a fraction. */
        fun parse(text: String): FrameRate? {
            val parts = text.trim().split('/')
            if (parts.size != 2) return null
            val numerator = parts[0].trim().toIntOrNull() ?: return null
            val denominator = parts[1].trim().toIntOrNull() ?: return null
            return if (denominator > 0 && numerator >= 0) FrameRate(numerator, denominator) else null
        }
    }
}

/** The frame rates one caps structure streams a size at. */
internal sealed interface RateOption {
    /** Exactly [rate]. */
    data class Fixed(
        /** The rate. */
        val rate: FrameRate,
    ) : RateOption

    /** Any rate from [min] to [max], which the camera picks within as light allows. */
    data class Variable(
        /** The lowest rate; 0 where the camera may wait as long as it likes for a frame. */
        val min: FrameRate,
        /** The highest rate. */
        val max: FrameRate,
    ) : RateOption

    /** As a [CameraFormat] lists it, in frames per second. */
    val range: ClosedFloatingPointRange<Float>
        get() = when (this) {
            is Fixed -> rate.fps..rate.fps
            is Variable -> min.fps..max.fps
        }

    /** The fastest rate it allows, which a stream of this option runs at. */
    val fastest: FrameRate
        get() = when (this) {
            is Fixed -> rate
            is Variable -> max
        }
}

/**
 * One way a device streams one size: raw frames in [format], or JPEG ([format] null), at any of
 * [rates]. Each becomes the caps a camera pipeline asks its source for.
 */
internal data class StreamOption(
    /** `video/x-raw` or `image/jpeg`. */
    val media: String,
    /** The raw pixel format, such as NV12, or null for JPEG. */
    val format: String?,
    /** The frame's width. */
    val width: Int,
    /** The frame's height. */
    val height: Int,
    /** The frame rates this streams at. */
    val rates: List<RateOption>,
) {
    /** The caps a source is held to for this option at [rate], in GStreamer's syntax. */
    fun capsAt(rate: FrameRate): String = buildString {
        append(media)
        if (format != null) append(",format=").append(format)
        append(",width=").append(width).append(",height=").append(height)
        append(",framerate=").append(rate)
    }

    /** Whether it streams at [rate]. */
    fun streams(rate: FrameRate): Boolean = rates.any {
        when (it) {
            is RateOption.Fixed -> it.rate.compareTo(rate) == 0
            is RateOption.Variable -> rate >= it.min && rate <= it.max
        }
    }
}

/** What the session can open a device in, and how each choice is asked of its source. */
internal class DeviceFormats(
    /** Every way the device streams, as its caps say. */
    val options: List<StreamOption>,
) {
    /**
     * The formats to list: one per size, largest first, with every rate any of its pixel formats
     * reach, fastest first. A size reached only through a format this library can't read, such
     * as H.264 or GPU memory, isn't listed.
     */
    val formats: List<CameraFormat> = options
        .groupBy { it.width to it.height }
        .map { (size, options) ->
            CameraFormat(
                Resolution(size.first, size.second),
                options.flatMap { it.rates }
                    .map { it.range }
                    .distinct()
                    .sortedWith(
                        compareByDescending<ClosedFloatingPointRange<Float>> { it.endInclusive }
                            .thenByDescending { it.start }))
        }
        .sortedWith(
            compareByDescending<CameraFormat> { it.resolution.width.toLong() * it.resolution.height }
                .thenByDescending { it.resolution.width })

    /**
     * The format a camera opens in when the app names none: the largest up to 1920x1080 that
     * runs at 30 fps or faster, as a webcam's preview usually is; failing that, the fastest, and
     * the largest of those.
     */
    fun default(): CameraFormat? {
        val smooth = formats.filter {
            it.resolution.width.toLong() * it.resolution.height <= FULL_HD_AREA &&
                fastest(it) >= SMOOTH_FPS
        }
        return smooth.firstOrNull() ?: formats.maxWithOrNull(
            compareBy<CameraFormat> { fastest(it) }
                .thenBy { it.resolution.width.toLong() * it.resolution.height })
    }

    /**
     * The caps the source is asked for to stream [format]: at its fastest rate, in raw frames
     * where a raw format streams at that rate, preferring the formats that convert cheapest,
     * and as JPEG otherwise, as a webcam's larger sizes often are only. Null where [format]
     * isn't one of [formats].
     */
    fun streamCaps(format: CameraFormat): StreamChoice? {
        if (format !in formats) return null
        val candidates = options.filter {
            it.width == format.resolution.width && it.height == format.resolution.height
        }
        val rate = candidates.flatMap { it.rates }.map { it.fastest }.maxOrNull() ?: return null
        val option = candidates.filter { it.streams(rate) }
            .minByOrNull { preference(it) } ?: return null
        return StreamChoice(option, rate)
    }

    companion object {
        /** 1920x1080, the largest default. */
        private const val FULL_HD_AREA = 1920L * 1080

        /** The rate a default format reaches, allowing for 29.97. */
        private const val SMOOTH_FPS = 29.9f

        /**
         * The raw formats in the order they're picked, cheapest to draw first: the preview's own
         * layout, which needs no conversion and which macOS converts to in hardware; then layouts
         * that only swap channels; then the YUV layouts webcams stream, which convert per pixel.
         */
        private val RAW_PREFERENCE = listOf(
            "BGRA", "BGRx", "RGBA", "RGBx", "NV12", "YUY2", "UYVY", "I420", "YV12", "NV21", "RGB",
            "BGR")

        /** The fastest rate [format] lists. */
        private fun fastest(format: CameraFormat): Float =
            format.frameRates.maxOfOrNull { it.endInclusive } ?: 0f

        /** How strongly [option] is preferred: lower first. JPEG comes after any raw format. */
        private fun preference(option: StreamOption): Int = when (option.media) {
            RAW -> RAW_PREFERENCE.indexOf(option.format).let { if (it < 0) RAW_PREFERENCE.size else it }
            else -> RAW_PREFERENCE.size + 1
        }

        /** Raw video, in system memory. */
        const val RAW = "video/x-raw"

        /** Motion JPEG, which most USB webcams stream their larger sizes in. */
        const val JPEG = "image/jpeg"

        /**
         * Sizes listed for a device that takes a range of them, such as a virtual camera: the
         * common ones, from 4K down, that fall inside its range.
         */
        private val STANDARD_SIZES = listOf(
            3840 to 2160, 2560 to 1440, 1920 to 1080, 1600 to 1200, 1280 to 960, 1280 to 720,
            1024 to 768, 800 to 600, 640 to 480, 640 to 360, 320 to 240)

        /** What [caps], a device's caps string, can be streamed in. */
        fun of(caps: String): DeviceFormats = DeviceFormats(
            CapsParser.parse(caps).flatMap(::optionsOf)
                .groupBy { Triple(it.media, it.format, it.width to it.height) }
                .map { (_, same) -> same.first().copy(rates = same.flatMap { it.rates }.distinct()) })

        /** The options one structure describes: none for a type or memory that can't be read. */
        private fun optionsOf(structure: CapsStructure): List<StreamOption> {
            if (structure.name != RAW && structure.name != JPEG) return emptyList()
            val features = structure.features
            if (features != null && features != "memory:SystemMemory") return emptyList()
            val formats = when (structure.name) {
                RAW -> strings(structure.fields["format"] ?: return emptyList())
                else -> listOf(null)
            }
            val rates = rates(structure.fields["framerate"] ?: return emptyList())
            if (rates.isEmpty()) return emptyList()
            val sizes = sizes(structure.fields["width"], structure.fields["height"])
            return formats.flatMap { format ->
                sizes.map { (width, height) ->
                    StreamOption(structure.name, format, width, height, rates)
                }
            }
        }

        /** The strings a field takes. */
        private fun strings(value: CapsValue): List<String> = when (value) {
            is CapsValue.Scalar -> listOf(value.text)
            is CapsValue.Choice -> value.values.flatMap(::strings)
            else -> emptyList()
        }

        /** The whole numbers a field takes, or the span it covers as (min, max, step). */
        private fun ints(value: CapsValue?): IntChoice? = when (value) {
            is CapsValue.Scalar -> value.text.toIntOrNull()?.let { IntChoice.Values(listOf(it)) }
            is CapsValue.Choice -> IntChoice.Values(value.values.mapNotNull {
                (it as? CapsValue.Scalar)?.text?.toIntOrNull()
            })
            is CapsValue.Span -> {
                val min = (value.min as? CapsValue.Scalar)?.text?.toIntOrNull()
                val max = (value.max as? CapsValue.Scalar)?.text?.toIntOrNull()
                val step = (value.step as? CapsValue.Scalar)?.text?.toIntOrNull() ?: 1
                if (min != null && max != null) IntChoice.Range(min, max, step) else null
            }
            else -> null
        }

        /** The sizes a structure's width and height take together. */
        private fun sizes(width: CapsValue?, height: CapsValue?): List<Pair<Int, Int>> {
            val widths = ints(width) ?: return emptyList()
            val heights = ints(height) ?: return emptyList()
            if (widths is IntChoice.Values && heights is IntChoice.Values) {
                return widths.values.flatMap { w -> heights.values.map { h -> w to h } }
                    .filter { (w, h) -> w > 0 && h > 0 }
            }
            return STANDARD_SIZES.filter { (w, h) -> widths.contains(w) && heights.contains(h) }
        }

        /** The rates a framerate field takes. A lone 0/1, a rate the source doesn't know, is none. */
        private fun rates(value: CapsValue): List<RateOption> = when (value) {
            is CapsValue.Scalar -> listOfNotNull(
                FrameRate.parse(value.text)?.takeIf { it.numerator > 0 }?.let(RateOption::Fixed))
            is CapsValue.Choice -> value.values.flatMap(::rates)
            is CapsValue.Span -> {
                val min = (value.min as? CapsValue.Scalar)?.let { FrameRate.parse(it.text) }
                val max = (value.max as? CapsValue.Scalar)?.let { FrameRate.parse(it.text) }
                when {
                    min == null || max == null || max.numerator == 0 -> emptyList()
                    min.compareTo(max) == 0 -> listOf(RateOption.Fixed(max))
                    else -> listOf(RateOption.Variable(min, max))
                }
            }
            else -> emptyList()
        }
    }

    /** Whole numbers a width or height takes. */
    private sealed interface IntChoice {
        /** Whether it takes [value]. */
        fun contains(value: Int): Boolean

        /** These values. */
        data class Values(
            /** The values. */
            val values: List<Int>,
        ) : IntChoice {
            override fun contains(value: Int): Boolean = value in values
        }

        /** Every [step]th value from [min] to [max]. */
        data class Range(
            /** The lowest. */
            val min: Int,
            /** The highest. */
            val max: Int,
            /** The step. */
            val step: Int,
        ) : IntChoice {
            override fun contains(value: Int): Boolean =
                value in min..max && (step <= 1 || (value - min) % step == 0)
        }
    }
}

/** What a camera pipeline asks its source for: [option] at [rate]. */
internal data class StreamChoice(
    /** The way the device streams the size. */
    val option: StreamOption,
    /** The rate it runs at. */
    val rate: FrameRate,
) {
    /** The caps the source is held to. */
    val caps: String
        get() = option.capsAt(rate)
}
