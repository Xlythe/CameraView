package com.xlythe.camera.compose

import kotlin.math.roundToInt

/**
 * The size an export writes and what of each recording fills it. Every recording is turned by
 * its file's turn and the edit's together, then cropped by the edit's fractions, in even pixels.
 * The size is the first recording's crop, or that scaled to the edit's height; a recording of
 * another shape is fitted inside it.
 */
internal class VideoGeometry(
    /** The edited video's width, in pixels. */
    val width: Int,
    /** Its height, in pixels. */
    val height: Int,
    /** Each recording's turn and crop, in the order they play. */
    val parts: List<Part>,
) {
    /** One recording's turn and crop. */
    class Part(
        /** The clockwise turn from how it's stored to how it's edited, in degrees. */
        val turn: Int,
        /** Its stored width, in pixels. */
        val storedWidth: Int,
        /** Its stored height, in pixels. */
        val storedHeight: Int,
        /** The pixels cropped from each side of the turned frame: left, top, right, bottom. */
        val crop: IntArray,
    ) {
        /** Its width once turned, in pixels. */
        val turnedWidth: Int get() = if (turn % 180 == 0) storedWidth else storedHeight

        /** Its height once turned, in pixels. */
        val turnedHeight: Int get() = if (turn % 180 == 0) storedHeight else storedWidth

        /** Its width once cropped, in pixels. */
        val croppedWidth: Int get() = turnedWidth - crop[0] - crop[2]

        /** Its height once cropped, in pixels. */
        val croppedHeight: Int get() = turnedHeight - crop[1] - crop[3]
    }

    companion object {
        /** The geometry of [edits] on recordings whose video tracks are [videos]. */
        fun of(edits: VideoEdits, videos: List<Mp4Info.Track>): VideoGeometry {
            var size: Pair<Int, Int>? = null
            val parts = videos.map { video ->
                val turn = (video.rotationDegrees + edits.rotationDegrees) % 360
                val turnedWidth = if (turn % 180 == 0) video.storedWidth else video.storedHeight
                val turnedHeight = if (turn % 180 == 0) video.storedHeight else video.storedWidth
                val crop = edits.crop
                val left = if (crop == null) 0 else even(crop.left * turnedWidth)
                val top = if (crop == null) 0 else even(crop.top * turnedHeight)
                val right = if (crop == null) 0 else turnedWidth - even(crop.right * turnedWidth)
                val bottom = if (crop == null) 0 else turnedHeight - even(crop.bottom * turnedHeight)
                if (size == null) {
                    val croppedWidth = (turnedWidth - left - right).coerceAtLeast(2) and 1.inv()
                    val croppedHeight = (turnedHeight - top - bottom).coerceAtLeast(2) and 1.inv()
                    val wanted = edits.height
                    size = if (wanted == null) {
                        croppedWidth to croppedHeight
                    } else {
                        even(croppedWidth.toFloat() * wanted / croppedHeight).coerceAtLeast(2) to even(wanted.toFloat())
                    }
                }
                Part(
                    turn, video.storedWidth, video.storedHeight,
                    intArrayOf(left, top, right.coerceAtLeast(0), bottom.coerceAtLeast(0)),
                )
            }
            val (width, height) = size ?: (2 to 2)
            return VideoGeometry(width, height, parts)
        }

        /** The frame rate an export of [video] is written at most: its own, else 30. */
        fun framesPerSecond(video: Mp4Info.Track): Int =
            video.framesPerSecond.roundToInt().takeIf { it in 1..240 } ?: DEFAULT_FPS

        /** How long [info]'s video plays, in microseconds: its track as edited, else the movie. */
        fun playLengthUs(info: Mp4Info): Long {
            val video = info.video
            val edited = video?.edits?.filter { it.mediaTime >= 0 }?.sumOf { it.duration }
            return when {
                edited != null && edited > 0 && info.timescale > 0 -> edited * 1_000_000 / info.timescale
                video != null && video.durationUs > 0 -> video.durationUs
                else -> info.durationUs
            }
        }

        private fun even(value: Float): Int = (value / 2).roundToInt() * 2

        /** The rate assumed where a file says none. */
        private const val DEFAULT_FPS = 30
    }
}
