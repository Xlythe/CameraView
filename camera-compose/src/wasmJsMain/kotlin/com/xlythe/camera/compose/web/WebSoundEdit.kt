package com.xlythe.camera.compose.web

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong

/**
 * Sound played [speed] times as fast at the same pitch, by waveform-similarity overlap-add
 * (WSOLA): windows of the input, each moved a little from where the speed puts it to where it
 * best continues the window before, are added together a fixed hop apart. Sound goes in and
 * comes out as interleaved floats in [channels], a run at a time.
 */
internal class TimeStretch(
    /** How much faster than recorded it plays. */
    private val speed: Double,
    /** The channels. */
    private val channels: Int,
) {
    /** The input not yet passed, interleaved. */
    private var input = FloatArray(WINDOW * channels * 4)

    /** How many frames of [input] are filled. */
    private var inputFrames = 0

    /** The input frame [input] starts at. */
    private var inputBase = 0L

    /** How many input frames have come in all. */
    private var received = 0L

    /** Whether the input has ended. */
    private var ended = false

    /** The windows added so far, not yet passed on: a window's worth. */
    private val sum = FloatArray(WINDOW * channels)

    /** The output ready to be taken, interleaved, and how many frames of it there are. */
    private var output = FloatArray(HOP * channels * 4)
    private var outputFrames = 0

    /** How many output frames have been made in all. */
    private var made = 0L

    /** The next window's number. */
    private var step = 0L

    /** Where the window before started, in input frames, or -1 before the first. */
    private var previous = -1L

    /** Adds [samples], interleaved, to the input. */
    fun push(samples: FloatArray) {
        val frames = samples.size / channels
        if (frames == 0) return
        ensureInput(inputFrames + frames)
        samples.copyInto(input, inputFrames * channels)
        inputFrames += frames
        received += frames
    }

    /** Says the input has ended. */
    fun end() {
        ended = true
    }

    /** Whether everything that will come out has been taken. */
    val done: Boolean get() = ended && outputFrames == 0 && made >= total()

    /**
     * Takes up to [frames] frames of output into [into] from [offset], interleaved, and returns
     * how many it took: fewer where it needs more input first.
     */
    fun pull(into: FloatArray, offset: Int, frames: Int): Int {
        if (speed == 1.0) return pass(into, offset, frames)
        while (outputFrames < frames && makeStep()) Unit
        val taken = minOf(frames, outputFrames)
        output.copyInto(into, offset * channels, 0, taken * channels)
        output.copyInto(output, 0, taken * channels, outputFrames * channels)
        outputFrames -= taken
        return taken
    }

    /** At its own speed, the input passed on as it is. */
    private fun pass(into: FloatArray, offset: Int, frames: Int): Int {
        val taken = minOf(frames, inputFrames)
        input.copyInto(into, offset * channels, 0, taken * channels)
        input.copyInto(input, 0, taken * channels, inputFrames * channels)
        inputFrames -= taken
        inputBase += taken
        made += taken
        if (ended && inputFrames == 0) outputFrames = 0
        return taken
    }

    /** How many output frames the input makes at the speed. */
    private fun total(): Long = if (speed == 1.0) received else (received / speed).roundToLong()

    /** Adds the next window, if the input reaches far enough; false where it doesn't, or it's done. */
    private fun makeStep(): Boolean {
        if (ended && made >= total()) return false
        val nominal = (step * HOP * speed).roundToLong()
        val from = maxOf(0L, nominal - TOLERANCE)
        val to = nominal + TOLERANCE
        val natural = if (previous < 0) 0L else previous + HOP
        val needed = maxOf(to, natural) + WINDOW
        if (!ended && inputBase + inputFrames < needed) return false
        val start = if (previous < 0) nominal else bestStart(from, to, natural)
        for (i in 0 until WINDOW) {
            val weight = HANN[i]
            val at = start + i - inputBase
            for (c in 0 until channels) {
                val x = if (at >= 0 && at < inputFrames) input[(at * channels + c).toInt()] else 0f
                sum[i * channels + c] += x * weight
            }
        }
        // The first hop is finished: no later window reaches it.
        val keep = minOf(HOP.toLong(), total() - made).toInt().coerceAtLeast(0)
        ensureOutput(outputFrames + keep)
        sum.copyInto(output, outputFrames * channels, 0, keep * channels)
        outputFrames += keep
        made += keep
        sum.copyInto(sum, 0, HOP * channels, WINDOW * channels)
        sum.fill(0f, (WINDOW - HOP) * channels)
        previous = start
        step++
        // Input no window will read again goes.
        val nextFrom = minOf(maxOf(0L, (step * HOP * speed).roundToLong() - TOLERANCE), previous + HOP)
        val drop = (nextFrom - inputBase).coerceIn(0L, inputFrames.toLong()).toInt()
        if (drop > 0) {
            input.copyInto(input, 0, drop * channels, inputFrames * channels)
            inputFrames -= drop
            inputBase += drop
        }
        return true
    }

    /** Where from [from] to [to] a window best continues the one at [natural], by correlation. */
    private fun bestStart(from: Long, to: Long, natural: Long): Long {
        var best = from
        var bestScore = Double.NEGATIVE_INFINITY
        var candidate = from
        while (candidate <= to) {
            var score = 0.0
            var i = 0
            while (i < WINDOW) {
                val a = candidate + i - inputBase
                val b = natural + i - inputBase
                if (a >= 0 && a < inputFrames && b >= 0 && b < inputFrames) {
                    score += input[(a * channels).toInt()] * input[(b * channels).toInt()]
                }
                i += CORRELATION_STRIDE
            }
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
            candidate += SEARCH_STRIDE
        }
        return best
    }

    private fun ensureInput(frames: Int) {
        if (frames * channels > input.size) input = input.copyOf(maxOf(frames * channels, input.size * 2))
    }

    private fun ensureOutput(frames: Int) {
        if (frames * channels > output.size) output = output.copyOf(maxOf(frames * channels, output.size * 2))
    }

    private companion object {
        /** A window's length in frames: about 21 ms at 48 kHz. */
        const val WINDOW = 1024

        /** The output hop, half a window, so the windows' weights add to one. */
        const val HOP = WINDOW / 2

        /** How far from where the speed puts it a window may move, in frames: about 5 ms. */
        const val TOLERANCE = 256

        /** Every how many frames the correlation reads, and every how many it searches. */
        const val CORRELATION_STRIDE = 4
        const val SEARCH_STRIDE = 2

        /** A periodic Hann window. */
        val HANN = FloatArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / WINDOW)).toFloat() }
    }
}

/** Sound at [from] samples a second made [to], by straight lines between samples, a run at a time. */
internal class Resampler(
    /** The input's rate. */
    private val from: Int,
    /** The output's rate. */
    private val to: Int,
    /** The channels, interleaved. */
    private val channels: Int,
) {
    /** Where the next output sample falls, in input frames from the start of the next run. */
    private var position = 0.0

    /** The last input frame of the run before, which the next run's first output may lean on. */
    private var last: FloatArray? = null

    /** [samples], interleaved at [from], at [to]. */
    fun process(samples: FloatArray): FloatArray {
        if (from == to) return samples
        val frames = samples.size / channels
        if (frames == 0) return samples
        val step = from.toDouble() / to
        val before = last
        // Input frame -1 is the last run's last frame, where there is one.
        fun at(frame: Int, channel: Int): Float =
            if (frame < 0) before?.get(channel) ?: samples[channel] else samples[frame * channels + channel]
        var out = FloatArray(((frames / step).toInt() + 2) * channels)
        var count = 0
        var p = position
        while (p <= frames - 1) {
            val i = kotlin.math.floor(p).toInt()
            val f = (p - i).toFloat()
            if ((count + 1) * channels > out.size) out = out.copyOf(out.size * 2)
            for (c in 0 until channels) {
                val a = at(i, c)
                val b = if (i + 1 < frames) at(i + 1, c) else a
                out[count * channels + c] = a + (b - a) * f
            }
            count++
            p += step
        }
        position = p - frames
        last = FloatArray(channels) { samples[(frames - 1) * channels + it] }
        return out.copyOf(count * channels)
    }
}
