package com.xlythe.camera.compose

/**
 * Where each recording of an edit plays in the edited video, as camera-view's editor lays them
 * out: one after another at the edit's speed, each starting a crossfade before the one before it
 * ends. A crossfade longer than half the shortest part is shortened to that, so that no part fades
 * in and out at once.
 */
internal class VideoTimeline(
    /** Each recording's part, in the order they play. */
    val parts: List<Placed>,
    /** How long each crossfade lasts, in microseconds, once shortened to fit. */
    val crossfadeUs: Long,
    /** How much faster than recorded the parts play. */
    val speed: Double,
) {
    /** How long the edited video lasts, in microseconds. */
    val lengthUs: Long get() = parts.lastOrNull()?.let { it.outputStartUs + it.lengthUs } ?: 0

    /** A part of a recording, and where it plays. */
    class Placed(
        /** Where the part starts in its recording, in microseconds. */
        val startUs: Long,
        /** Where it ends in its recording, in microseconds. */
        val endUs: Long,
        /** Where it starts in the edited video, in microseconds. */
        val outputStartUs: Long,
        /** How long it plays in the edited video, in microseconds. */
        val lengthUs: Long,
    )

    companion object {
        /**
         * Lays out [job]'s recordings, which last [durationsUs] each. A part that ends after its
         * recording does is cut to the recording's end.
         *
         * @throws IllegalArgumentException where a part starts at or after its recording's end
         */
        fun of(job: VideoJob, durationsUs: List<Long>): VideoTimeline {
            require(durationsUs.size == job.recordings.size) { "A duration for each recording" }
            val speed = job.edits.speed.toDouble()
            val spans = job.recordings.mapIndexed { i, part ->
                val start = part.start.inWholeMicroseconds
                val end = minOf(part.end?.inWholeMicroseconds ?: Long.MAX_VALUE, durationsUs[i])
                require(start < end) { "Recording ${i + 1} lasts ${durationsUs[i]} us, so it can't start at $start us" }
                start to end
            }
            val lengths = spans.map { (start, end) -> ((end - start) / speed).toLong() }
            var crossfade = if (spans.size > 1) job.edits.crossfade.inWholeMicroseconds else 0
            for (length in lengths) crossfade = minOf(crossfade, length / 2)
            var at = 0L
            val parts = spans.mapIndexed { i, (start, end) ->
                Placed(start, end, at, lengths[i]).also { at += lengths[i] - crossfade }
            }
            return VideoTimeline(parts, crossfade, speed)
        }
    }
}
