package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset

/**
 * Tells the people in the camera's frames from what's behind them, with the platform's own
 * segmenter: ML Kit's selfie segmenter on Android, Vision's person segmentation on iOS,
 * PP-HumanSeg through ONNX Runtime on the desktop. The [PersonMatte] it gives covers the frame,
 * so a point of the viewfinder, mapped with [ViewfinderScope.toFrame], reads how sure it is of
 * a person there.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread, and
 * holds the platform's segmenter from the first frame until it's closed:
 *
 * ```
 * if (PersonSegmenter.availability is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         PersonSegmenter().use { segmenter ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 640)) { frame ->
 *                 matte = segmenter.segment(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * Each platform's segmenter is made for live frames: quick, and coarser at the edges than one
 * for still photos.
 */
public class PersonSegmenter : AutoCloseable {
    /** The platform's segmenter. */
    private val gate = PortraitGate { platformMatteEngine() }

    /** What the frame's colour is read into. */
    private val image = UprightImage()

    /**
     * The matte of [frame], which has to be inside the analyzer call that received it; an empty
     * one, no person anywhere, once this is closed. It blocks until the platform's segmenter is
     * done, and the first call also waits for the segmenter to load. In a browser, whose one
     * thread can't wait, it hands the frame to the segmenter and returns the last matte it made,
     * which may be of an earlier frame: compare [PersonMatte.timestampNanos] with the frame's to
     * tell. Until the segmenter has read its first frame, its matte is empty, 0 by 0, at
     * [Long.MIN_VALUE].
     *
     * @throws IllegalStateException where the segmenter can't run here, as [availability] says,
     *     or where another call is reading: a segmenter reads one frame at a time.
     */
    public fun segment(frame: CameraFrame): PersonMatte {
        val timestamp = frame.timestampNanos
        return gate.read(PersonMatte(timestamp, 0, 0, FloatArray(0)), {
            cantRunMessage("Person segmentation", availability)
        }) { engine ->
            image.read(frame)
            val found = engine.segment(image)
            val source = engine.foundIn ?: image
            PersonMatte.unturned(source.timestampNanos, found, source.turn)
        }
    }

    /** Closes the platform's segmenter, at once or as a call under way returns. */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "PersonSegmenter"

    public companion object {
        /**
         * Whether people can be told from their background here: [Capability.Supported] where
         * they can; [Capability.Unsupported] on iOS before 15, which has no person segmentation,
         * and in the iOS simulator, which runs it without its model's engine; or
         * [Capability.Unavailable] for [UnavailableReason.ModelMissing] where the app hasn't the
         * segmenter: on Android, ML Kit's selfie segmentation, which camera-view brings; on the
         * desktop, ONNX Runtime and PP-HumanSeg's model.
         */
        public val availability: Capability<Unit>
            get() = platformMatteAvailability()
    }
}

/**
 * How sure a segmenter is of a person at each point of one frame: a grid of [width] columns and
 * [height] rows over the frame's buffer, as frame coordinates are, from 0, background, to 1, a
 * person. It's coarser than the frame, so a point reads the cell it falls in.
 */
public class PersonMatte internal constructor(
    /** The [CameraFrame.timestampNanos] of the frame it was made from. */
    public val timestampNanos: Long,
    /** The grid's columns, across the frame's width. */
    public val width: Int,
    /** The grid's rows, down the frame's height. */
    public val height: Int,
    /** Each cell's value, row by row. */
    private val values: FloatArray,
) {
    /** The value of the cell at [column] and [row], from 0, background, to 1, a person. */
    public operator fun get(column: Int, row: Int): Float {
        require(column in 0 until width && row in 0 until height) {
            "No cell at $column, $row of $width by $height"
        }
        return values[row * width + column]
    }

    /**
     * How sure the segmenter is of a person at [framePoint], in frame coordinates: the value of
     * the cell it falls in, or 0 outside the frame.
     */
    public fun confidenceAt(framePoint: Offset): Float {
        if (width == 0 || height == 0) return 0f
        if (framePoint.x !in 0f..1f || framePoint.y !in 0f..1f) return 0f
        val column = (framePoint.x * width).toInt().coerceAtMost(width - 1)
        val row = (framePoint.y * height).toInt().coerceAtMost(height - 1)
        return values[row * width + column]
    }

    override fun toString(): String = "PersonMatte(at $timestampNanos, ${width}x$height)"

    internal companion object {
        /**
         * The matte of a frame that turns clockwise by [rotationDegrees] to be upright, from
         * [found] over the upright picture.
         */
        fun unturned(timestampNanos: Long, found: FoundMatte, rotationDegrees: Int): PersonMatte {
            val turn = ((rotationDegrees % 360) + 360) % 360
            val uprightWidth = found.width
            val uprightHeight = found.height
            val quarter = turn == 90 || turn == 270
            val width = if (quarter) uprightHeight else uprightWidth
            val height = if (quarter) uprightWidth else uprightHeight
            val upright = found.values
            val values = FloatArray(width * height)
            for (row in 0 until height) {
                for (column in 0 until width) {
                    // The upright cell that turning the frame clockwise takes this one to.
                    val at = when (turn) {
                        90 -> column * uprightWidth + (uprightWidth - 1 - row)
                        180 ->
                            (uprightHeight - 1 - row) * uprightWidth + (uprightWidth - 1 - column)
                        270 -> (uprightHeight - 1 - column) * uprightWidth + row
                        else -> row * uprightWidth + column
                    }
                    values[row * width + column] = upright[at].coerceIn(0f, 1f)
                }
            }
            return PersonMatte(timestampNanos, width, height, values)
        }
    }
}
