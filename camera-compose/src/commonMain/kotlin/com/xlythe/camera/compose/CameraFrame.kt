package com.xlythe.camera.compose

/**
 * One frame from the open camera, handed to the analyzer of [CameraSession.analyzeFrames].
 *
 * A frame is the platform's own buffer wherever it can be, so it is only valid inside the
 * analyzer call that received it: reading its planes after that call returns throws. Copy what
 * has to outlive the call with [FramePlane.copyTo].
 *
 * [width] and [height] are the buffer's, before any turn. To see the frame as the viewfinder
 * shows it, turn it clockwise by [rotationDegrees], then mirror it left to right where
 * [mirrored] says, as the viewfinder does with the same camera's preview.
 */
public class CameraFrame internal constructor(
    /** The buffer's width in pixels. */
    public val width: Int,
    /** The buffer's height in pixels. */
    public val height: Int,
    /** How the pixels are laid out in [planes]. */
    public val format: FrameFormat,
    /** The pixels: one plane for [FrameFormat.BGRA_8888], three for [FrameFormat.YUV_420]. */
    planes: List<FramePlane>,
    /** The clockwise turn, a multiple of 90, that makes the buffer upright. */
    public val rotationDegrees: Int,
    /** Whether the viewfinder shows the frame mirrored, as it does a front camera's. */
    public val mirrored: Boolean,
    /**
     * When the frame was captured, in nanoseconds on the platform's monotonic clock: it grows
     * from frame to frame while a camera stays open, and means nothing across platforms or
     * against the wall clock.
     */
    public val timestampNanos: Long,
    /**
     * The clockwise turn a platform gave the sensor's pixels to make this frame's, where it turned
     * them before handing the frame over, as iOS does while a recording shares the frames.
     */
    internal val sensorTurn: Int = 0,
    /**
     * Whether a platform mirrored the sensor's pixels, after [sensorTurn], to make this frame's,
     * so they're a mirror image of the scene.
     */
    internal val sensorMirrored: Boolean = false,
) {
    /** The planes, until the analyzer call returns. */
    private val heldPlanes: List<FramePlane> = planes

    /** False once the analyzer call that received the frame has returned. */
    private var valid = true

    /**
     * The pixels: for [FrameFormat.YUV_420], Y then U then V, each a quarter of Y's samples, in
     * whatever strides the platform has them; for [FrameFormat.BGRA_8888], one plane of four
     * bytes a pixel.
     */
    public val planes: List<FramePlane>
        get() {
            check(valid) { "A frame is only valid inside the analyzer call that received it" }
            return heldPlanes
        }

    /** Ends the frame's life, once its analyzer call has returned. */
    internal fun invalidate() {
        valid = false
        for (plane in heldPlanes) plane.invalidate()
    }

    override fun toString(): String =
        "CameraFrame(${width}x$height $format, turn $rotationDegrees, " +
            "mirrored $mirrored, at $timestampNanos)"
}

/** How a frame's pixels are laid out. */
public enum class FrameFormat {
    /**
     * 8-bit YUV 4:2:0 in three planes, Y at full size and U and V at half the width and half
     * the height, as cameras capture and most detectors take. U and V may be interleaved in one
     * buffer, which a [FramePlane.pixelStride] of 2 says.
     */
    YUV_420,

    /** 8-bit blue, green, red and alpha, four bytes a pixel in one plane, alpha opaque. */
    BGRA_8888,
}

/**
 * One plane of a frame's pixels: rows [rowStride] bytes apart, the samples in each row
 * [pixelStride] bytes apart. Rows may end in padding, so a row's bytes can't be assumed to be
 * the samples alone.
 */
public class FramePlane internal constructor(
    /** The bytes from the start of one row to the start of the next. */
    public val rowStride: Int,
    /** The bytes from one sample to the next in a row. */
    public val pixelStride: Int,
    /** The plane's bytes, which only the frame's analyzer call may read. */
    private val data: PlaneData,
) {
    /** False once the frame's analyzer call has returned. */
    private var valid = true

    /**
     * The plane's length in bytes, from its first sample to its last: every row but the last in
     * full, and the last up to its last sample.
     */
    public val size: Int
        get() = data.size

    /**
     * Copies the plane's [size] bytes, padding included, into [destination] from
     * [destinationOffset], and returns how many it copied.
     */
    public fun copyTo(destination: ByteArray, destinationOffset: Int = 0): Int {
        check(valid) { "A frame is only valid inside the analyzer call that received it" }
        require(destinationOffset >= 0 && destination.size - destinationOffset >= size) {
            "A plane of $size bytes doesn't fit ${destination.size - destinationOffset}"
        }
        data.copyTo(destination, destinationOffset)
        return size
    }

    /** Ends the plane's life with its frame's. */
    internal fun invalidate() {
        valid = false
    }
}

/**
 * The bytes behind a [FramePlane]: the platform's own buffer, or an array of the library's where
 * the frame was converted.
 */
internal interface PlaneData {
    /** How many bytes the plane has. */
    val size: Int

    /** Copies all [size] bytes into [destination] from [offset]. */
    fun copyTo(destination: ByteArray, offset: Int)
}

/** A plane's bytes in an array of the library's. */
internal class ArrayPlaneData(
    /** The bytes. */
    private val bytes: ByteArray,
    /** How many of [bytes], from the start, are the plane's. */
    override val size: Int = bytes.size,
) : PlaneData {
    override fun copyTo(destination: ByteArray, offset: Int) {
        bytes.copyInto(destination, offset, 0, size)
    }
}

/**
 * What [CameraSession.analyzeFrames] asks of the camera's frames.
 *
 * With a [maxDimension], the platform streams the largest frames it has whose longer side is no
 * longer, and where it has none that small, scales its frames down to fit; frames are often
 * smaller than asked for. Detection costs grow with pixels, and most detectors do as well with
 * far fewer than a preview has.
 */
public class FrameOptions(
    /** The pixel layout the analyzer wants. */
    public val format: FrameFormat = FrameFormat.YUV_420,
    /** The longest a frame's longer side may be, in pixels, or null for the preview's size. */
    public val maxDimension: Int? = null,
) {
    init {
        require(maxDimension == null || maxDimension > 0) { "A frame needs pixels: $maxDimension" }
    }

    override fun equals(other: Any?): Boolean =
        other is FrameOptions && other.format == format && other.maxDimension == maxDimension

    override fun hashCode(): Int = format.hashCode() * 31 + (maxDimension ?: 0)

    override fun toString(): String = "FrameOptions($format, at most $maxDimension)"
}
