package com.xlythe.camera.compose.media

import com.sun.jna.Memory
import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.LookTable
import java.nio.ByteBuffer
import java.util.stream.IntStream

/**
 * A [LookTable] ready to grade BGRA frames on the CPU, across every core: each pixel read through
 * the table between its samples exactly as [LookTable.apply] reads it, and rounded to the nearest
 * level, so a graded frame is the table's answer to the last bit.
 */
internal class FrameGrade(table: LookTable) {
    /** The table's samples. */
    private val values = table.values

    /**
     * For each level of red, red's part of where the sample at or below a pixel starts in the
     * table; the pixel's own is the sum of its red's, green's and blue's parts.
     */
    private val offsetRed = IntArray(LEVELS)

    /** Green's part of a pixel's corner, for each level. */
    private val offsetGreen = IntArray(LEVELS)

    /** Blue's part of a pixel's corner, for each level. */
    private val offsetBlue = IntArray(LEVELS)

    /** For each level, how far past its sample it lies, towards the next, as [LookTable] reads. */
    private val fraction = FloatArray(LEVELS)

    /** Each core's row of bytes, read from the frame in one go and written back in one. */
    private val rows = ThreadLocal<ByteArray>()

    init {
        val last = LookTable.SIZE - 1
        for (level in 0 until LEVELS) {
            val at = (level / 255f) * last
            val below = minOf(at.toInt(), last - 1)
            offsetRed[level] = below * STEP_RED
            offsetGreen[level] = below * STEP_GREEN
            offsetBlue[level] = below * STEP_BLUE
            fraction[level] = at - below
        }
    }

    /**
     * Grades [height] rows of [width] BGRA pixels, [stride] bytes apart, from [source] into
     * [target], which may be the same. Alpha is copied as it is. The rows are shared out among
     * the cores.
     */
    fun grade(source: ByteBuffer, target: ByteBuffer, stride: Int, width: Int, height: Int) {
        val bands = minOf(height, BANDS_PER_CORE * Runtime.getRuntime().availableProcessors())
        IntStream.range(0, bands).parallel().forEach { band ->
            val length = width * BYTES_PER_PIXEL
            val row = rows.get()?.takeIf { it.size >= length } ?: ByteArray(length).also(rows::set)
            val from = height * band / bands
            val to = height * (band + 1) / bands
            for (y in from until to) {
                source.get(y * stride, row, 0, length)
                gradeRow(row, width)
                target.put(y * stride, row, 0, length)
            }
        }
    }

    /** Grades the [width] BGRA pixels of [row] in place. */
    fun gradeRow(row: ByteArray, width: Int) {
        val v = values
        val green = STEP_GREEN
        val blue = STEP_BLUE
        var at = 0
        for (x in 0 until width) {
            val b = row[at].toInt() and 0xFF
            val g = row[at + 1].toInt() and 0xFF
            val r = row[at + 2].toInt() and 0xFF
            val fr = fraction[r]
            val fg = fraction[g]
            val fb = fraction[b]
            val base = offsetRed[r] + offsetGreen[g] + offsetBlue[b]
            // Red, green and blue, each read between the eight samples around the pixel, as
            // [trilinear] reads them, and written where BGRA keeps them.
            for (channel in 0 until 3) {
                val i = base + channel
                val c000 = v[i]
                val c100 = v[i + STEP_RED]
                val c010 = v[i + green]
                val c110 = v[i + green + STEP_RED]
                val c001 = v[i + blue]
                val c101 = v[i + blue + STEP_RED]
                val c011 = v[i + blue + green]
                val c111 = v[i + blue + green + STEP_RED]
                val c00 = c000 + (c100 - c000) * fr
                val c10 = c010 + (c110 - c010) * fr
                val c01 = c001 + (c101 - c001) * fr
                val c11 = c011 + (c111 - c011) * fr
                val c0 = c00 + (c10 - c00) * fg
                val c1 = c01 + (c11 - c01) * fg
                row[at + 2 - channel] = toLevel(c0 + (c1 - c0) * fb)
            }
            at += BYTES_PER_PIXEL
        }
    }

    companion object {
        /** The levels an 8-bit channel takes. */
        const val LEVELS = 256

        /** Bytes in a BGRA pixel. */
        const val BYTES_PER_PIXEL = 4

        /** Bands of rows for each core, so a core that's busy elsewhere holds up only a few. */
        private const val BANDS_PER_CORE = 4

        /** How far apart samples a red level apart are in the table. */
        private const val STEP_RED = 3

        /** How far apart samples a green level apart are. */
        private const val STEP_GREEN = LookTable.SIZE * 3

        /** How far apart samples a blue level apart are. */
        private const val STEP_BLUE = LookTable.SIZE * LookTable.SIZE * 3

        /** A channel from 0 to 1 as the nearest 8-bit level. */
        fun toLevel(value: Float): Byte = (value * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
    }
}

/**
 * Bakes the look a stream is asked for, once for each look, on the thread that grades its
 * frames.
 */
internal class FrameGrader {
    /** The look last baked. */
    private var bakedFor: Look? = null

    /** What it baked to, or null where it grades nothing. */
    private var grade: FrameGrade? = null

    /** The grade for [look], or null where it changes no colour. */
    fun gradeFor(look: Look?): FrameGrade? {
        if (look !== bakedFor) {
            bakedFor = look
            grade = LookTable.of(look)?.let(::FrameGrade)
        }
        return grade
    }
}

/**
 * A new sample of [sample]'s frame, [width] by [height] BGRA pixels: with a background drawn
 * behind the people by [background] where there's one, which takes the frame's bytes, the new
 * buffer's and the stride; then graded by [grade] where there's one; and then with each of
 * [overlays] drawn over it where its placement puts it, in the frame's pixels: the order every
 * platform draws them in. Its own buffer, with the caps, segment and timestamps of [sample],
 * which stays the caller's. The caller closes the new sample.
 */
internal fun MediaRuntime.graded(
    sample: MediaSample,
    grade: FrameGrade?,
    overlays: List<Pair<PreparedOverlay, Affine>>,
    width: Int,
    height: Int,
    background: ((ByteBuffer, ByteBuffer, Int) -> Unit)? = null,
): MediaSample =
    sample.read { data, length ->
        val stride = (length / height).toInt()
        check(stride >= width * FrameGrade.BYTES_PER_PIXEL) { "A ${width}x$height frame of $length bytes" }
        val original = gst.gst_sample_get_buffer(sample.checkOpen())
            ?: throw IllegalStateException("The sample has no buffer")
        val buffer = gst.gst_buffer_new_allocate(null, length, null)
            ?: throw OutOfMemoryError("GStreamer couldn't allocate $length bytes")
        try {
            val info = Memory(GstConstants.MAP_INFO_SIZE)
            check(gst.gst_buffer_map(buffer, info, GstConstants.MAP_WRITE)) { "GStreamer couldn't map a new buffer" }
            try {
                val target = info.getPointer(GstConstants.MAP_INFO_DATA_OFFSET).getByteBuffer(0, length)
                val source = data.getByteBuffer(0, length)
                if (background != null) {
                    background(source, target, stride)
                    grade?.grade(target, target, stride, width, height)
                } else if (grade != null) {
                    grade.grade(source, target, stride, width, height)
                } else {
                    target.put(0, source, 0, length.toInt())
                }
                for ((overlay, placement) in overlays) overlay.draw(target, stride, width, height, placement)
            } finally {
                gst.gst_buffer_unmap(buffer, info)
            }
            for (offset in listOf(
                GstConstants.BUFFER_PTS_OFFSET, GstConstants.BUFFER_DTS_OFFSET, GstConstants.BUFFER_DURATION_OFFSET,
            )) {
                buffer.setLong(offset, original.getLong(offset))
            }
            val made = capture.gst.gst_sample_new(
                buffer, gst.gst_sample_get_caps(sample.checkOpen()),
                capture.gst.gst_sample_get_segment(sample.checkOpen()), null)
                ?: throw OutOfMemoryError("GStreamer couldn't make a sample")
            MediaSample(this, made)
        } finally {
            // The new sample holds its own reference.
            gst.gst_mini_object_unref(buffer)
        }
    }
