package com.xlythe.camera.compose

import kotlin.math.roundToLong

/** A run of a sound buffer's samples that's in a recording, and where in the file it goes. */
internal data class AudioPiece(
    /** The run's first sample frame in the buffer. */
    val first: Int,
    /** How many sample frames it holds. */
    val count: Int,
    /** Where it starts in the file, as a sample frame of the sound. */
    val fileFrame: Long,
    /** Its timestamp in the file. */
    val timestampNanos: Long,
    /** Its duration, which ends exactly where the next piece that follows on begins. */
    val durationNanos: Long,
)

/**
 * Turns capture times, on the capture session's clock both the camera and the microphone run on,
 * into a recording's timestamps, so that a frame and a sound captured at the same moment land at
 * the same moment in the file. Zero is the first frame captured after [requestedAt]; time spent
 * paused is cut out, so the file plays on without a gap where the pause was; and both streams'
 * timestamps only ever go up.
 *
 * Every time here is in nanoseconds. Not thread-safe: the recording calls it under its own lock.
 */
internal class RecordingTimeline(
    /** When the recording was asked to start: frames captured before then aren't in it. */
    private val requestedAt: Long,
    /**
     * How many times slower than it happened the video plays: above 1 for slow motion, whose
     * frames are spread out that much. Sound isn't slowed; a slowed recording has none.
     */
    private val slowdown: Double = 1.0,
    /**
     * The steady rate the video's frames are stamped at, or null to stamp each when it was
     * captured. Each frame then takes the next whole frame's time it's nearest, and one that
     * would take a time already taken is left out, so a faster camera is held to the rate.
     */
    frameRate: Int? = null,
) {
    /** How far apart the frames are stamped, or 0 where each is stamped when captured. */
    private val frameInterval: Long = frameRate?.let { NANOS_PER_SECOND / it } ?: 0

    /** The last frame's place in the steady rate's run of frames, or -1 before the first. */
    private var lastSlot = -1L

    /** When the first frame in the recording was captured, which is its zero; -1 until then. */
    var startedAt: Long = -1
        private set

    /** The pauses that have ended, each as when it began and when it ended. */
    private val pauses = mutableListOf<LongRange>()

    /** When the pause under way began, or -1 when there's none. */
    private var pausedAt = -1L

    /** When the recording was asked to stop: nothing captured from then on is in it. */
    var stoppedAt: Long = Long.MAX_VALUE
        private set

    /** The last frame's timestamp, or -1 before the first. */
    var lastVideo: Long = -1
        private set

    /** Where the sound recorded so far ends, as a sample frame in the file, or -1 before any. */
    private var audioEndFrame = -1L

    /** The sound's sample rate, from its first buffer. */
    private var audioRate = 0

    /** Where the sound recorded so far ends, as a timestamp, or -1 before any. */
    val audioEnd: Long
        get() = if (audioEndFrame < 0) -1 else nanosAt(audioEndFrame)

    /** Whether a pause is under way. */
    val isPaused: Boolean
        get() = pausedAt >= 0

    /** Whether the recording has been asked to stop. */
    val isStopped: Boolean
        get() = stoppedAt != Long.MAX_VALUE

    /** Pauses at [now]. False where it's already paused or stopped. */
    fun pause(now: Long): Boolean {
        if (isPaused || isStopped) return false
        pausedAt = maxOf(now, requestedAt)
        return true
    }

    /** Resumes at [now]. False where it isn't paused, or has stopped. */
    fun resume(now: Long): Boolean {
        if (!isPaused || isStopped) return false
        pauses += pausedAt..maxOf(now, pausedAt)
        pausedAt = -1
        return true
    }

    /** Stops at [now], or where a pause under way began. False where it has already stopped. */
    fun stop(now: Long): Boolean {
        if (isStopped) return false
        stoppedAt = if (isPaused) pausedAt else maxOf(now, requestedAt)
        return true
    }

    /**
     * The timestamp for a frame captured at [captureNanos], or null when the frame isn't in the
     * recording: captured before it started, while paused or after it stopped, or not after the
     * last frame. The first frame in it is its zero.
     */
    fun video(captureNanos: Long): Long? {
        if (captureNanos < requestedAt || captureNanos >= stoppedAt || isPausedAt(captureNanos)) {
            return null
        }
        if (startedAt < 0) startedAt = captureNanos
        var timestamp = ((captureNanos - startedAt - pausedBefore(captureNanos)) * slowdown).toLong()
        if (frameInterval > 0) {
            val slot = (timestamp + frameInterval / 2) / frameInterval
            if (slot <= lastSlot) return null
            lastSlot = slot
            timestamp = slot * frameInterval
        }
        if (timestamp <= lastVideo) return null
        lastVideo = timestamp
        return timestamp
    }

    /**
     * The runs of a sound buffer of [frames] sample frames at [rate], captured from
     * [captureNanos], that are in the recording, and where each goes: each sample is in it unless
     * captured before the first frame, while paused or after the recording stopped, so the sound
     * is cut to the sample where the video is cut to the frame, and the sound either side of a
     * pause joins without a gap.
     *
     * Each goes [leadFrames] earlier than it was captured, for an encoder whose decoders play that
     * many samples of priming before the first sound; what that puts before zero is left out.
     * AVAssetWriter writes an edit list past its AAC encoder's priming, so on iOS it's 0. A
     * run that would overlap the sound already recorded starts where that ends, and one within
     * [JOIN_FRAMES] of it follows on exactly, so rounding never leaves a gap or an overlap; a
     * larger gap, as dropped buffers leave, stays.
     */
    fun audio(captureNanos: Long, frames: Int, rate: Int, leadFrames: Int = 0): List<AudioPiece> {
        if (startedAt < 0 || frames <= 0) return emptyList()
        if (audioRate == 0) audioRate = rate
        require(rate == audioRate) { "The sound changed rate from $audioRate to $rate" }
        val pieces = mutableListOf<AudioPiece>()
        var runStart = -1
        for (index in 0..frames) {
            val inside = index < frames && records(captureNanos + index * NANOS_PER_SECOND / rate)
            if (inside && runStart < 0) runStart = index
            if (!inside && runStart >= 0) {
                place(captureNanos, runStart, index - runStart, leadFrames)?.let(pieces::add)
                runStart = -1
            }
        }
        return pieces
    }

    /** Places the run of [count] sample frames from [first], or null where none of it's left. */
    private fun place(captureNanos: Long, first: Int, count: Int, leadFrames: Int): AudioPiece? {
        val captured = captureNanos + first * NANOS_PER_SECOND / audioRate
        val fileNanos = captured - startedAt - pausedBefore(captured)
        var frame = (fileNanos.toDouble() * audioRate / NANOS_PER_SECOND).roundToLong() - leadFrames
        var skipped = 0L
        if (frame < 0) {
            skipped = -frame
            frame = 0
        }
        if (audioEndFrame >= 0) {
            if (frame < audioEndFrame) {
                skipped += audioEndFrame - frame
                frame = audioEndFrame
            } else if (frame - audioEndFrame <= JOIN_FRAMES) {
                frame = audioEndFrame
            }
        }
        if (skipped >= count) return null
        val kept = (count - skipped).toInt()
        audioEndFrame = frame + kept
        val timestamp = nanosAt(frame)
        return AudioPiece(first + skipped.toInt(), kept, frame, timestamp, nanosAt(audioEndFrame) - timestamp)
    }

    /** Whether something captured at [captureNanos] is in the recording, as far as it's known. */
    private fun records(captureNanos: Long): Boolean =
        captureNanos >= startedAt && captureNanos < stoppedAt && !isPausedAt(captureNanos)

    /** The timestamp of sample frame [frame] in the file. */
    private fun nanosAt(frame: Long): Long = frame * NANOS_PER_SECOND / audioRate

    /** How much has been recorded, as far as the stream furthest along has got. */
    fun recordedNanos(frameNanos: Long): Long =
        maxOf(if (lastVideo < 0) 0 else lastVideo + frameNanos, audioEnd, 0)

    /** Whether [captureNanos] falls in a pause, ended or under way. */
    private fun isPausedAt(captureNanos: Long): Boolean =
        (isPaused && captureNanos >= pausedAt) || pauses.any { captureNanos in it.first until it.last }

    /** How long the recording spent paused, after it started, before [captureNanos]. */
    private fun pausedBefore(captureNanos: Long): Long = pauses.sumOf {
        if (it.last <= captureNanos) maxOf(0, it.last - maxOf(it.first, startedAt)) else 0
    }

    private companion object {
        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L

        /**
         * How far apart, in sample frames, the sound already recorded and the next run may be and
         * still be joined: capture times rounded to the nanosecond and then to the sample.
         */
        const val JOIN_FRAMES = 2L
    }
}
