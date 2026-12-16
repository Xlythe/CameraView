package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.CameraFrame
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.PanoramaProgress
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Stitches a panorama from a camera's frames as it turns on the spot, from the pictures alone, so
 * it runs the same on every platform: a webcam has no sensor to say where it points.
 *
 * Each frame is seen upright, as the viewfinder shows it, and projected onto a cylinder around
 * the camera, on which turning the camera only slides the picture along. A frame is placed by
 * matching it against the last frame kept, first small and near where the turn so far predicts,
 * then larger. A frame is kept once the camera has turned a fifth of a frame past the last one, and
 * the panorama takes from each kept frame the strip around its middle, where the lens is
 * sharpest and the projection does least, blended into its neighbours' across each seam. Each
 * kept frame's brightness is matched to the one before, as the camera's exposure follows the
 * scene. The first sizeable turn, across or up and down, sets which way the panorama runs.
 *
 * Frames come one at a time, from one thread at a time; [stitch] comes after the last.
 */
internal class PanoramaStitcher(
    /**
     * The angle of view across the longer side of the frames, in degrees, or null where the
     * platform doesn't know it, which takes a webcam's usual.
     */
    fieldOfView: Float?,
    /** The most lines the panorama keeps across the turn, or null for as many as the frames have. */
    private val maxLines: Int?,
) {
    /** The angle of view across the frames' longer side, in radians. */
    private val angle: Double =
        (fieldOfView?.takeIf { it in MIN_FIELD_OF_VIEW..MAX_FIELD_OF_VIEW } ?: DEFAULT_FIELD_OF_VIEW) *
            PI / 180.0

    /** The first frame's upright width, which every frame is expected to keep. */
    private var width = 0

    /** The first frame's upright height. */
    private var height = 0

    /** The focal length, in the frames' pixels. */
    private var focal = 0.0

    /** Which way the panorama runs, once a turn has said; null until then. */
    private var axis: Axis? = null

    /** Whether the turn runs towards larger coordinates along [axis], 1, or smaller, -1. */
    private var sign = 1

    /** How many of the panorama's pixels to one of the frames' along each side. */
    private var scale = 1.0

    /** How far a frame reaches either side of its middle along the turn, on the cylinder. */
    private var halfExtent = 0.0

    /** Half the frames' extent across the turn, on the cylinder. */
    private var halfCross = 0.0

    /** The longest the panorama runs along the turn, on the cylinder, in the frames' pixels. */
    private var maxLength = 0.0

    /** The last frame kept, which new frames are matched against. */
    private var reference: Kept? = null

    /** Where the latest frame lies across from [reference], in the frames' pixels. */
    private var lastX = 0.0

    /** And down. */
    private var lastY = 0.0

    /** Where the frame before it lay across from [reference]. */
    private var previousX = 0.0

    /** And down. */
    private var previousY = 0.0

    /** Whether the latest frame was matched; the next is then searched for near it. */
    private var tracking = false

    /** When each of the latest matched frames was taken, a ring of [SPEED_FRAMES]. */
    private val recentNanos = LongArray(SPEED_FRAMES)

    /** Where each lay across, from the first frame's middle, as [recentNanos] says. */
    private val recentX = DoubleArray(SPEED_FRAMES)

    /** And down. */
    private val recentY = DoubleArray(SPEED_FRAMES)

    /** How many frames [recentNanos] holds, which counts on past its size. */
    private var recentCount = 0

    /** How fast the camera turned as of the latest frame matched, in radians a second. */
    private var speed = 0.0

    /** The panorama's strips, drawn as each seam after them became known. */
    private val strips = mutableListOf<Strip>()

    /** Where the seam before [reference]'s strip lies, along the turn, or null before the second. */
    private var seamBefore: Double? = null

    /** The farthest the turn has come, as a share of [maxLength]. */
    private var sweep = 0f

    /** Whether the panorama is as long as it may be. */
    var complete: Boolean = false
        private set

    /** The newest frame's pixels, whose arrays the next frame reuses unless they're kept. */
    private var incoming: Pixels? = null

    /**
     * The newest frame matched past [reference] but not kept, which the panorama ends with
     * unless a later frame is kept; null where there's none.
     */
    private var pending: Pixels? = null

    /** Where [pending] lies against [reference]. */
    private var pendingMatch: Match? = null


    /**
     * Takes [frame], a YUV frame of the camera's, and returns how far the panorama has come with
     * it. A frame of another layout or size than the first is passed over.
     */
    fun add(frame: CameraFrame): PanoramaProgress {
        if (complete || frame.format != FrameFormat.YUV_420) return progress(tooFast = false, offLine = false)
        val pixels = copy(frame)
        val layout = pixels.layout
        val ref = reference
        if (ref == null) {
            begin(layout)
            reference = keep(pixels, PanoramaLevels.coarse(pixels, null, focal), 0.0, 0.0, 1.0)
            remember(frame.timestampNanos, 0.0, 0.0)
            return progress(tooFast = false, offLine = false)
        }
        if (layout.width != width || layout.height != height) return progress(tooFast = false, offLine = false)
        val coarse = PanoramaLevels.coarse(pixels, axis, focal)
        val match = track(ref, coarse)
        if (match == null) {
            // Lost: blurred by a turn that was speeding up, or a view with nothing to follow,
            // such as a blank wall, which turning slower doesn't help.
            tracking = false
            recentCount = 0
            return progress(tooFast = speed > LOST_SHARE * MAX_TURN_RADIANS_PER_SECOND, offLine = false)
        }
        previousX = if (tracking) lastX else match.x
        previousY = if (tracking) lastY else match.y
        lastX = match.x
        lastY = match.y
        tracking = true
        val tooFast = remember(frame.timestampNanos, ref.x + match.x, ref.y + match.y)
        val axis = axis ?: return choose(ref, match)
        val along = sign * (if (axis == Axis.ACROSS) match.x else match.y)
        val across = if (axis == Axis.ACROSS) ref.y + match.y else ref.x + match.x
        val offLine = abs(across) > OFF_LINE * 2 * halfCross
        val onLine = abs(across) <= MAX_OFF_LINE * 2 * halfCross
        val reach = 2 * halfExtent
        val keep = along >= KEEP_STEP * reach && onLine && (!tooFast || along >= MAX_STEP * reach)
        if (keep) {
            val refined = refine(ref, match, coarse, pixels)
            if (refined != null) {
                accept(ref, refined, pixels)
                return progress(tooFast, offLine)
            }
        }
        note(ref, along)
        if (along > 0 && onLine && !tooFast) {
            // Held, so a turn that ends here reaches this frame; the one held before goes back to
            // be written over.
            incoming = pending
            pending = pixels
            pendingMatch = match
        }
        return progress(tooFast, offLine)
    }

    /**
     * Copies [frame]'s planes into [incoming]'s arrays, where they fit, and returns them with
     * where its pixels lie upright.
     */
    private fun copy(frame: CameraFrame): Pixels {
        val planes = frame.planes
        val reused = incoming
        val luma = reused?.luma?.takeIf { it.size >= planes[0].size } ?: ByteArray(planes[0].size)
        val u = reused?.u?.takeIf { it.size >= planes[1].size } ?: ByteArray(planes[1].size)
        val v = reused?.v?.takeIf { it.size >= planes[2].size } ?: ByteArray(planes[2].size)
        planes[0].copyTo(luma)
        planes[1].copyTo(u)
        planes[2].copyTo(v)
        val chromaWidth = (frame.width + 1) / 2
        val chromaHeight = (frame.height + 1) / 2
        val pixels = Pixels(
            luma, u, v,
            UprightLayout.of(
                frame.width, frame.height, planes[0].rowStride, planes[0].pixelStride,
                frame.rotationDegrees, frame.mirrored),
            UprightLayout.of(
                chromaWidth, chromaHeight, planes[1].rowStride, planes[1].pixelStride,
                frame.rotationDegrees, frame.mirrored),
            UprightLayout.of(
                chromaWidth, chromaHeight, planes[2].rowStride, planes[2].pixelStride,
                frame.rotationDegrees, frame.mirrored))
        incoming = pixels
        return pixels
    }

    /**
     * Records that the frame taken at [nanos] lay at [x], [y] from the first frame's middle, and
     * returns whether the camera turns too fast, over the last few frames' worth.
     */
    private fun remember(nanos: Long, x: Double, y: Double): Boolean {
        val at = recentCount % SPEED_FRAMES
        recentNanos[at] = nanos
        recentX[at] = x
        recentY[at] = y
        recentCount++
        if (recentCount < 2) return false
        val oldest = if (recentCount > SPEED_FRAMES) recentCount % SPEED_FRAMES else 0
        val elapsed = (nanos - recentNanos[oldest]) / 1e9
        if (elapsed < MIN_SPEED_SECONDS) return false
        val dx = x - recentX[oldest]
        val dy = y - recentY[oldest]
        val moved = when (axis) {
            Axis.ACROSS -> abs(dx)
            Axis.DOWN -> abs(dy)
            null -> sqrt(dx * dx + dy * dy)
        }
        speed = moved / focal / elapsed
        return speed > MAX_TURN_RADIANS_PER_SECOND
    }

    /** Takes the first frame's size and works out what follows from it. */
    private fun begin(layout: UprightLayout) {
        width = layout.width
        height = layout.height
        focal = max(width, height) / 2.0 / tan(angle / 2)
    }

    /**
     * Sets which way the panorama runs once [match], against the first frame, has turned far
     * enough one way; until then, the panorama hasn't started.
     */
    private fun choose(first: Kept, match: Match): PanoramaProgress {
        val acrossShare = abs(match.x) / width
        val downShare = abs(match.y) / height
        val chosen = when {
            acrossShare >= LOCK_SHARE && acrossShare >= 2 * downShare -> Axis.ACROSS
            downShare >= LOCK_SHARE && downShare >= 2 * acrossShare -> Axis.DOWN
            else -> return progress(tooFast = false, offLine = false)
        }
        axis = chosen
        sign = if ((if (chosen == Axis.ACROSS) match.x else match.y) >= 0) 1 else -1
        val along = if (chosen == Axis.ACROSS) width else height
        val crossing = if (chosen == Axis.ACROSS) height else width
        halfExtent = focal * atan(along / 2.0 / focal)
        halfCross = crossing / 2.0
        scale = min(1.0, (maxLines ?: crossing).toDouble() / crossing)
        maxLength = min(2 * PI * focal, MAX_SIDE / scale)
        // The first frame is matched on the cylinder from now on, as every later one is.
        first.project(chosen, focal)
        return progress(tooFast = false, offLine = false)
    }

    /** Matches [coarse], the newest frame's small levels, against [reference]. */
    private fun track(reference: Kept, coarse: PanoramaLevels): Match? {
        val tiny = PanoramaLevels.TINY
        val factor = PanoramaLevels.FACTORS[tiny].toDouble()
        // Where this frame should be, if the camera turns on as it did.
        val predictedX = if (tracking) 2 * lastX - previousX else lastX
        val predictedY = if (tracking) 2 * lastY - previousY else lastY
        val refTiny = reference.census(tiny)
        val curTiny = coarse.census(tiny)
        // The window reaches further along the turn than across it, once it's known.
        val down = axis == Axis.DOWN
        val alongRadius = max(2, ((if (down) curTiny.height else curTiny.width) * WINDOW_ALONG).roundToInt())
        val acrossRadius = max(2, ((if (down) curTiny.width else curTiny.height) * WINDOW_ACROSS).roundToInt())
        var found = PanoramaSearch.window(
            refTiny, curTiny,
            (predictedX / factor).roundToInt(), (predictedY / factor).roundToInt(),
            if (down) acrossRadius else alongRadius, if (down) alongRadius else acrossRadius,
            step = 1, distinct = true)
        if (found == null || found.onEdge) {
            // Lost, or turned more than the window: look everywhere the frames overlap enough,
            // every other pixel.
            found = PanoramaSearch.window(
                refTiny, curTiny, 0, 0,
                (curTiny.width * (if (down) FULL_SEARCH_ACROSS else FULL_SEARCH_ALONG)).roundToInt(),
                (curTiny.height * (if (down) FULL_SEARCH_ALONG else FULL_SEARCH_ACROSS)).roundToInt(),
                step = 2, distinct = true)
        }
        if (found == null || found.onEdge) return null
        // Two levels up, a pixel either way on each.
        var dx = found.dx
        var dy = found.dy
        for (level in intArrayOf(PanoramaLevels.SMALL, PanoramaLevels.MEDIUM)) {
            val near = PanoramaSearch.window(
                reference.census(level), coarse.census(level), dx * 2, dy * 2, 1, 1,
                step = 1, distinct = false) ?: return null
            dx = near.dx
            dy = near.dy
        }
        val medium = PanoramaLevels.FACTORS[PanoramaLevels.MEDIUM].toDouble()
        return Match(dx * medium, dy * medium)
    }

    /**
     * [match] refined to a fraction of a pixel on the frame's larger levels, with the gain that
     * makes its brightness the reference's, or null where the larger levels disagree.
     */
    private fun refine(reference: Kept, match: Match, levels: PanoramaLevels, pixels: Pixels): Refined? {
        levels.addLarge(pixels)
        val medium = PanoramaLevels.FACTORS[PanoramaLevels.MEDIUM]
        val large = PanoramaLevels.LARGE
        val found = PanoramaSearch.window(
            reference.census(large), levels.census(large),
            (match.x / medium).roundToInt() * 2, (match.y / medium).roundToInt() * 2,
            REFINE_RADIUS, REFINE_RADIUS, step = 1, distinct = false) ?: return null
        val sub = PanoramaSearch.subPixel(reference.luma(large), levels.luma(large), found.dx, found.dy)
            ?: return null
        val factor = PanoramaLevels.FACTORS[large].toDouble()
        return Refined((found.dx + sub.x) * factor, (found.dy + sub.y) * factor, sub.gain, levels)
    }

    /**
     * Keeps the frame matched at [refined] against [previous]: draws [previous]'s strip up to the
     * seam halfway between the two, and blended across it.
     */
    private fun accept(previous: Kept, refined: Refined, pixels: Pixels) {
        val axis = checkNotNull(axis)
        val gain = (previous.gain * refined.gain).coerceIn(MIN_GAIN, MAX_GAIN)
        val kept = keep(pixels, refined.levels, previous.x + refined.x, previous.y + refined.y, gain)
        // The frame held before this one lies behind it now.
        pending = null
        pendingMatch = null
        val seam = (previous.along(axis, sign) + kept.along(axis, sign)) / 2
        val start = seamBefore?.let { it + blend() } ?: (previous.along(axis, sign) - halfExtent)
        val end = min(seam + blend(), lengthEnd())
        if (end > start) strips += draw(previous, kept, start, end, seam)
        seamBefore = seam
        reference = kept
        lastX -= refined.x
        lastY -= refined.y
        previousX -= refined.x
        previousY -= refined.y
        note(kept, 0.0)
        if (kept.along(axis, sign) + halfExtent >= lengthEnd()) complete = true
    }

    /** Records how far along the turn has come: [along] past [reference]. */
    private fun note(reference: Kept, along: Double) {
        val axis = axis ?: return
        val first = start()
        val travelled = reference.along(axis, sign) + along - (first + halfExtent)
        val room = maxLength - 2 * halfExtent
        val share = if (room <= 0) 1f else (travelled / room).toFloat().coerceIn(0f, 1f)
        sweep = max(sweep, share)
    }

    /** Where the panorama starts along the turn: the first frame's far edge. */
    private fun start(): Double = -halfExtent

    /** Where the panorama ends along the turn at the longest. */
    private fun lengthEnd(): Double = start() + maxLength

    /** How far a seam's blend reaches either side of it, along the turn, in the frames' pixels. */
    private fun blend(): Double = BLEND_SHARE * 2 * halfExtent

    /** How far the panorama has come, with what the newest frame says of the turn. */
    private fun progress(tooFast: Boolean, offLine: Boolean) = PanoramaProgress(sweep, tooFast, offLine)

    /** Keeps [pixels], with their [levels], for their strip, placed at [x], [y] against the first. */
    private fun keep(pixels: Pixels, levels: PanoramaLevels, x: Double, y: Double, gain: Double): Kept {
        levels.addLarge(pixels)
        // The kept frame owns its arrays now.
        if (incoming === pixels) incoming = null
        return Kept(pixels, levels, x, y, gain)
    }

    /**
     * Draws the panorama from [start] to [end] along the turn from [kept], blended into [next]
     * across [seam], where there's a next.
     */
    private fun draw(kept: Kept, next: Kept?, start: Double, end: Double, seam: Double?): Strip {
        val axis = checkNotNull(axis)
        val rows = rows()
        // Columns from the panorama's own origin, in its pixels, which tile exactly from strip
        // to strip whichever way the turn runs.
        val from = if (sign > 0) column(start) else column(-end)
        val until = if (sign > 0) column(end) else column(-start)
        val columns = max(0, until - from)
        val pixels = IntArray(rows * columns)
        val band = blend()
        val top = -halfCross
        val keptSampler = Sampler(kept, axis, focal)
        val nextSampler = next?.let { Sampler(it, axis, focal) }
        for (c in 0 until columns) {
            val along = (from + c + 0.5) / scale
            val t = sign * along
            val weight = if (nextSampler != null && seam != null) {
                ((t - (seam - band)) / (2 * band)).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            keptSampler.column(along)
            nextSampler?.column(along)
            var at = c
            for (r in 0 until rows) {
                val across = top + (r + 0.5) / scale
                val pixel = when {
                    nextSampler == null || weight <= 0.0 -> keptSampler.sample(across)
                    weight >= 1.0 -> nextSampler.sample(across)
                    else -> mix(keptSampler.sample(across), nextSampler.sample(across), weight)
                }
                pixels[at] = pixel
                at += columns
            }
        }
        return Strip(from, columns, pixels)
    }

    /** The panorama's column at [along] on the cylinder, its pixel edges on the frames'. */
    private fun column(along: Double): Int = floor(along * scale + 0.5).toInt()

    /** How many rows the panorama has across the turn before it's cropped to what every strip covers. */
    private fun rows(): Int = max(1, (2 * halfCross * scale).roundToInt())

    /**
     * The panorama of everything kept, upright as the viewfinder showed it, cropped to the part
     * every strip covers; or null where no frame came.
     */
    fun stitch(): ArgbPicture? {
        val held = pending
        val heldMatch = pendingMatch
        val before = reference
        if (held != null && heldMatch != null && before != null && axis != null && !complete) {
            // The turn ended past the last frame kept: the panorama reaches the frame it ended on.
            val refined = refine(before, heldMatch, PanoramaLevels.coarse(held, axis, focal), held)
            if (refined != null) accept(before, refined, held)
        }
        pending = null
        pendingMatch = null
        val last = reference ?: return null
        if (axis == null) {
            // The camera never turned: the panorama is its first frame, as a turn's would be.
            axis = Axis.ACROSS
            halfExtent = focal * atan(width / 2.0 / focal)
            halfCross = height / 2.0
            scale = min(1.0, (maxLines ?: height).toDouble() / height)
            maxLength = min(2 * PI * focal, MAX_SIDE / scale)
        }
        val axis = checkNotNull(axis)
        val start = seamBefore?.let { it + blend() } ?: (last.along(axis, sign) - halfExtent)
        val end = min(last.along(axis, sign) + halfExtent, lengthEnd())
        if (end > start) strips += draw(last, null, start, end, null)
        val first = strips.minOf { it.from }
        val until = strips.maxOf { it.from + it.columns }
        val columns = until - first
        val rows = rows()
        if (columns <= 0) return null
        val canvas = IntArray(rows * columns)
        for (strip in strips) {
            for (r in 0 until rows) {
                strip.pixels.copyInto(
                    canvas, r * columns + strip.from - first, r * strip.columns,
                    (r + 1) * strip.columns)
            }
        }
        strips.clear()
        val crop = Crop.of(canvas, columns, rows) ?: return null
        val cropped = IntArray(crop.width * crop.height)
        for (r in 0 until crop.height) {
            canvas.copyInto(
                cropped, r * crop.width, (crop.top + r) * columns + crop.left,
                (crop.top + r) * columns + crop.left + crop.width)
        }
        if (axis == Axis.ACROSS) return ArgbPicture(crop.width, crop.height, cropped)
        // A turn up or down runs down the picture.
        val turned = IntArray(cropped.size)
        for (r in 0 until crop.height) {
            for (c in 0 until crop.width) turned[c * crop.height + r] = cropped[r * crop.width + c]
        }
        return ArgbPicture(crop.height, crop.width, turned)
    }

    /** Which way the panorama runs, upright. */
    internal enum class Axis {
        /** Left and right: the camera turns about an upright axis. */
        ACROSS,

        /** Up and down. */
        DOWN,
    }

    /** Where a frame lies against the reference, in the frames' pixels. */
    private class Match(
        /** Across. */
        val x: Double,
        /** Down. */
        val y: Double,
    )

    /** A match refined to a fraction of a pixel. */
    private class Refined(
        /** Across, in the frames' pixels. */
        val x: Double,
        /** Down. */
        val y: Double,
        /** The gain that brings the frame's brightness to the reference's. */
        val gain: Double,
        /** The frame's levels, for matching the next against. */
        val levels: PanoramaLevels,
    )

    /** A part of the panorama, drawn: [columns] wide from [from], as tall as the panorama. */
    private class Strip(
        /** Its first column, from the panorama's origin, which may be before it. */
        val from: Int,
        /** How many columns it has. */
        val columns: Int,
        /** Its ARGB pixels, [columns] to a row; 0 where no frame covered. */
        val pixels: IntArray,
    )

    /** A frame's YUV planes, copied out of it, and where its pixels lie in them upright. */
    private class Pixels(
        /** The luma plane's bytes. */
        val luma: ByteArray,
        /** The U plane's bytes. */
        val u: ByteArray,
        /** The V plane's bytes. */
        val v: ByteArray,
        /** Where its luma lies in [luma], upright. */
        val layout: UprightLayout,
        /** Where its U samples lie in [u], upright. */
        val uLayout: UprightLayout,
        /** Where its V samples lie in [v], upright. */
        val vLayout: UprightLayout,
    ) : PanoramaLevels.Luma {
        override val bytes: ByteArray
            get() = luma

        override val upright: UprightLayout
            get() = layout
    }

    /** A frame kept for its strip, and to match the next against. */
    private class Kept(
        /** Its pixels. */
        val pixels: Pixels,
        /** Its luma in levels, for matching; projected once the panorama's axis is known. */
        var levels: PanoramaLevels,
        /** Across from the first frame's middle, on the cylinder, in the frames' pixels. */
        val x: Double,
        /** Down from the first frame's middle. */
        val y: Double,
        /** What its brightness is multiplied by to match the first frame's. */
        val gain: Double,
    ) {
        /** Projects its levels onto the cylinder for [axis]. */
        fun project(axis: Axis, focal: Double) {
            levels = levels.projected(axis, focal)
        }

        /** Its census at [level]. */
        fun census(level: Int): LumaPlane = levels.census(level)

        /** Its luma at [level]. */
        fun luma(level: Int): LumaPlane = levels.luma(level)

        /** Where its middle lies along the turn, which runs [sign] along [axis]. */
        fun along(axis: Axis, sign: Int): Double = sign * (if (axis == Axis.ACROSS) x else y)
    }

    /** Samples a kept frame's colours on the cylinder, a column at a time. */
    private class Sampler(
        /** The frame. */
        private val kept: Kept,
        /** Which way the panorama runs. */
        private val axis: Axis,
        /** The focal length, in the frames' pixels. */
        private val focal: Double,
    ) {
        /** The frame's pixels. */
        private val pixels = kept.pixels

        /** The frame's middle across, upright. */
        private val centreX = (pixels.layout.width - 1) / 2.0

        /** And down. */
        private val centreY = (pixels.layout.height - 1) / 2.0

        /** How far along the turn the column lies from the frame's middle, in the frame. */
        private var alongOffset = 0.0

        /** How much the column stretches across the turn, back into the frame. */
        private var stretch = 1.0

        /** Where the frame's middle lies across the turn. */
        private val acrossMiddle = if (axis == Axis.ACROSS) kept.y else kept.x

        /** Gain in 8.8 fixed point. */
        private val gain = (kept.gain * 256).roundToInt()

        /** Moves to the column at [along] on the cylinder. */
        fun column(along: Double) {
            val theta = (along - (if (axis == Axis.ACROSS) kept.x else kept.y)) / focal
            if (abs(theta) >= PI / 2 - 0.01) {
                alongOffset = Double.MAX_VALUE
                return
            }
            alongOffset = focal * tan(theta)
            stretch = 1 / cos(theta)
        }

        /** The ARGB colour at [across] in the current column, or 0 where the frame doesn't reach. */
        fun sample(across: Double): Int {
            if (alongOffset == Double.MAX_VALUE) return 0
            val crossOffset = (across - acrossMiddle) * stretch
            val x: Double
            val y: Double
            if (axis == Axis.ACROSS) {
                x = centreX + alongOffset
                y = centreY + crossOffset
            } else {
                x = centreX + crossOffset
                y = centreY + alongOffset
            }
            val layout = pixels.layout
            if (x < 0 || y < 0 || x > layout.width - 1 || y > layout.height - 1) return 0
            val x0 = min(x.toInt(), layout.width - 2)
            val y0 = min(y.toInt(), layout.height - 2)
            val fx = ((x - x0) * 256).toInt()
            val fy = ((y - y0) * 256).toInt()
            val at = layout.base + x0 * layout.stepX + y0 * layout.stepY
            val bytes = pixels.luma
            val a = bytes[at].toInt() and 0xFF
            val b = bytes[at + layout.stepX].toInt() and 0xFF
            val c = bytes[at + layout.stepY].toInt() and 0xFF
            val d = bytes[at + layout.stepX + layout.stepY].toInt() and 0xFF
            val top = a * (256 - fx) + b * fx
            val bottom = c * (256 - fx) + d * fx
            val luma = (top * (256 - fy) + bottom * fy + (1 shl 15)) shr 16
            val uLayout = pixels.uLayout
            val vLayout = pixels.vLayout
            val cx = min((x + 0.5).toInt() / 2, uLayout.width - 1)
            val cy = min((y + 0.5).toInt() / 2, uLayout.height - 1)
            val cb = (pixels.u[uLayout.base + cx * uLayout.stepX + cy * uLayout.stepY].toInt() and 0xFF) - 128
            val cr = (pixels.v[vLayout.base + cx * vLayout.stepX + cy * vLayout.stepY].toInt() and 0xFF) - 128
            // JPEG's full-range BT.601, as cameras capture, in 16-bit fixed point.
            val l16 = luma shl 16
            val red = clamp((((l16 + 91881 * cr + HALF) shr 16) * gain + 128) shr 8)
            val green = clamp((((l16 - 22554 * cb - 46802 * cr + HALF) shr 16) * gain + 128) shr 8)
            val blue = clamp((((l16 + 116130 * cb + HALF) shr 16) * gain + 128) shr 8)
            return OPAQUE or (red shl 16) or (green shl 8) or blue
        }
    }

    /** The part of a drawn panorama every strip covers. */
    private class Crop(
        /** Its first column. */
        val left: Int,
        /** Its first row. */
        val top: Int,
        /** How many columns it keeps. */
        val width: Int,
        /** How many rows it keeps. */
        val height: Int,
    ) {
        companion object {
            /**
             * The largest band of rows through the middle that every column between the first
             * and last frame's middles fills, then as far out from there as columns fill that band.
             */
            fun of(pixels: IntArray, columns: Int, rows: Int): Crop? {
                // The rows each column fills, from the middle out.
                val middle = rows / 2
                val tops = IntArray(columns)
                val bottoms = IntArray(columns)
                for (c in 0 until columns) {
                    if (pixels[middle * columns + c] == 0) {
                        tops[c] = rows
                        bottoms[c] = -1
                        continue
                    }
                    var top = middle
                    while (top > 0 && pixels[(top - 1) * columns + c] != 0) top--
                    var bottom = middle
                    while (bottom < rows - 1 && pixels[(bottom + 1) * columns + c] != 0) bottom++
                    tops[c] = top
                    bottoms[c] = bottom
                }
                // The longest run of columns that fill the middle row.
                var first = 0
                var last = -1
                var runStart = -1
                for (c in 0..columns) {
                    val fills = c < columns && bottoms[c] >= tops[c]
                    if (fills && runStart < 0) runStart = c
                    if (!fills && runStart >= 0) {
                        if (c - 1 - runStart > last - first) {
                            first = runStart
                            last = c - 1
                        }
                        runStart = -1
                    }
                }
                if (last < first) return null
                // Trims whichever end gives the larger rectangle, down to one column, and keeps the
                // largest found: the ends curve away where the cylinder passes the frames' corners,
                // and a drift off the line narrows the band one way.
                val highest = RangeExtreme(tops, first, last, largest = true)
                val lowest = RangeExtreme(bottoms, first, last, largest = false)
                fun area(from: Int, to: Int): Long =
                    (to - from + 1).toLong() * max(0, lowest.of(from, to) - highest.of(from, to) + 1)
                var left = first
                var right = last
                var best = Crop(left, highest.of(left, right), right - left + 1,
                    lowest.of(left, right) - highest.of(left, right) + 1)
                var bestArea = area(left, right)
                while (left < right) {
                    if (area(left + 1, right) >= area(left, right - 1)) left++ else right--
                    val area = area(left, right)
                    if (area > bestArea) {
                        bestArea = area
                        val top = highest.of(left, right)
                        best = Crop(left, top, right - left + 1, lowest.of(left, right) - top + 1)
                    }
                }
                return best
            }
        }
    }

    /** The largest or smallest of [values] over any range from [first] to [last], at once. */
    private class RangeExtreme(values: IntArray, private val first: Int, last: Int, private val largest: Boolean) {
        /** Each power of two's extremes: row k holds the extreme of 2^k values from each index. */
        private val table: Array<IntArray>

        init {
            val count = last - first + 1
            val rows = mutableListOf(IntArray(count) { values[first + it] })
            var span = 1
            while (span * 2 <= count) {
                val previous = rows.last()
                rows += IntArray(count - span * 2 + 1) { pick(previous[it], previous[it + span]) }
                span *= 2
            }
            table = rows.toTypedArray()
        }

        /** The extreme from [from] to [to], both included. */
        fun of(from: Int, to: Int): Int {
            val length = to - from + 1
            var k = 0
            while (2 shl k <= length) k++
            val row = table[k]
            return pick(row[from - first], row[to - first - (1 shl k) + 1])
        }

        /** The more extreme of [a] and [b]. */
        private fun pick(a: Int, b: Int): Int = if (largest == (a > b)) a else b
    }

    internal companion object {
        /** A webcam's usual angle of view across its longer side, in degrees. */
        const val DEFAULT_FIELD_OF_VIEW = 60f

        /** The narrowest angle of view taken as given. */
        private const val MIN_FIELD_OF_VIEW = 10f

        /** The widest. */
        private const val MAX_FIELD_OF_VIEW = 170f

        /**
         * The fastest the camera may turn and its frames be kept, in radians a second: 45 degrees
         * a second, as camera-view's sweep allows, past which a frame smears.
         */
        val MAX_TURN_RADIANS_PER_SECOND = 45 * PI / 180

        /** How many of the latest frames the turn's speed is measured over. */
        const val SPEED_FRAMES = 8

        /** A frame lost while the turn ran past this share of the fastest is lost to the speed. */
        const val LOST_SHARE = 0.6

        /** The least time the turn's speed is measured over, in seconds. */
        const val MIN_SPEED_SECONDS = 0.1

        /** A frame is kept once the camera has turned this share of a frame past the last. */
        const val KEEP_STEP = 0.2

        /**
         * A frame this far past the last is kept even while the camera turns too fast, so the
         * next can still be matched against it.
         */
        const val MAX_STEP = 0.4

        /** How far across the turn, as a share of the frame, is off the line it started on. */
        const val OFF_LINE = 0.1

        /** Past this share of the frame off the line, frames aren't kept until it comes back. */
        const val MAX_OFF_LINE = 0.2

        /** A turn of this share of the frame one way, twice the other, says which way it runs. */
        const val LOCK_SHARE = 0.08

        /** How far either side of a seam the two strips blend, as a share of a frame's reach. */
        const val BLEND_SHARE = 0.03

        /** The longest a panorama may be, in its pixels. */
        const val MAX_SIDE = 8192.0

        /** How far a frame is looked for around where it's predicted, as a share of the frame. */
        const val WINDOW_ALONG = 0.15

        /** And across. */
        const val WINDOW_ACROSS = 0.1

        /** How far a lost frame is looked for along the turn, as a share of the frame either way. */
        const val FULL_SEARCH_ALONG = 0.7

        /** And across it. */
        const val FULL_SEARCH_ACROSS = 0.35

        /** How far a match is refined either way on each larger level, in its pixels. */
        const val REFINE_RADIUS = 2

        /** The least gain a frame is brightened by. */
        const val MIN_GAIN = 0.5

        /** The most. */
        const val MAX_GAIN = 2.0

        /** Half of 16-bit fixed point's one. */
        private const val HALF = 1 shl 15

        /** An opaque alpha. */
        private const val OPAQUE = -0x1000000

        /** [value] held to a byte. */
        private fun clamp(value: Int): Int = if (value < 0) 0 else if (value > 255) 255 else value

        /** [a] and [b] mixed, [weight] of [b]; where either is missing, the other. */
        private fun mix(a: Int, b: Int, weight: Double): Int {
            if (a == 0) return b
            if (b == 0) return a
            val w = (weight * 256).toInt()
            val red = (((a shr 16) and 0xFF) * (256 - w) + ((b shr 16) and 0xFF) * w + 128) shr 8
            val green = (((a shr 8) and 0xFF) * (256 - w) + ((b shr 8) and 0xFF) * w + 128) shr 8
            val blue = ((a and 0xFF) * (256 - w) + (b and 0xFF) * w + 128) shr 8
            return OPAQUE or (red shl 16) or (green shl 8) or blue
        }
    }
}

/**
 * Where an upright frame's pixels lie in a plane: pixel x, y of a [width] by [height] frame is at
 * [base] + x × [stepX] + y × [stepY], however the plane is turned and mirrored.
 */
internal class UprightLayout(
    /** The upright width. */
    val width: Int,
    /** The upright height. */
    val height: Int,
    /** Where the upright top left pixel is. */
    val base: Int,
    /** From one pixel to the next across. */
    val stepX: Int,
    /** From one pixel to the next down. */
    val stepY: Int,
) {
    companion object {
        /**
         * The layout of a plane [planeWidth] by [planeHeight] samples, its rows [rowStride] bytes
         * apart and its samples [pixelStride], turned clockwise by [rotation] and then mirrored
         * where [mirrored] says to stand upright, as a [CameraFrame] says.
         */
        fun of(
            planeWidth: Int,
            planeHeight: Int,
            rowStride: Int,
            pixelStride: Int,
            rotation: Int,
            mirrored: Boolean,
        ): UprightLayout {
            val turn = ((rotation % 360 + 360) % 360 + 45) / 90 % 4 * 90
            val turned = turn == 90 || turn == 270
            val width = if (turned) planeHeight else planeWidth
            val height = if (turned) planeWidth else planeHeight
            var base: Int
            var stepX: Int
            val stepY: Int
            when (turn) {
                90 -> {
                    base = (planeHeight - 1) * rowStride
                    stepX = -rowStride
                    stepY = pixelStride
                }
                180 -> {
                    base = (planeHeight - 1) * rowStride + (planeWidth - 1) * pixelStride
                    stepX = -pixelStride
                    stepY = -rowStride
                }
                270 -> {
                    base = (planeWidth - 1) * pixelStride
                    stepX = rowStride
                    stepY = -pixelStride
                }
                else -> {
                    base = 0
                    stepX = pixelStride
                    stepY = rowStride
                }
            }
            if (mirrored) {
                base += (width - 1) * stepX
                stepX = -stepX
            }
            return UprightLayout(width, height, base, stepX, stepY)
        }
    }
}

/** A frame's luma, or its census, at one size: [width] by [height], -1 where nothing is. */
internal class LumaPlane(
    /** How many values a row has. */
    val width: Int,
    /** How many rows it has. */
    val height: Int,
    /** The values, row by row. */
    val values: ShortArray,
)

/**
 * A frame's luma at several sizes, upright, and projected onto the cylinder once the panorama's
 * axis is known, with each size's census: each pixel's brighter neighbours as eight bits, which
 * match whatever the exposure, as the camera's follows the scene.
 */
internal class PanoramaLevels private constructor(
    /** The planar luma at each level that was made, upright; null for the others. */
    private val planar: Array<LumaPlane?>,
    /** The axis the levels are projected for, or null for none. */
    private val axis: PanoramaStitcher.Axis?,
    /** The focal length in the frames' pixels. */
    private val focal: Double,
) {
    /** Each level's luma, projected, made as asked. */
    private val projected = arrayOfNulls<LumaPlane>(planar.size)

    /** Each level's census, made as asked. */
    private val censuses = arrayOfNulls<LumaPlane>(planar.size)

    /** The projected luma at [level]. */
    fun luma(level: Int): LumaPlane = projected[level] ?: project(checkNotNull(planar[level]), FACTORS[level])
        .also { projected[level] = it }

    /** The census at [level]. */
    fun census(level: Int): LumaPlane = censuses[level] ?: census(luma(level)).also { censuses[level] = it }

    /** These levels projected for [axis]. */
    fun projected(axis: PanoramaStitcher.Axis, focal: Double): PanoramaLevels = PanoramaLevels(planar, axis, focal)

    /** Adds the largest level, which only kept frames need, from [frame]'s luma, once. */
    fun addLarge(frame: Luma) {
        if (planar[LARGE] == null) planar[LARGE] = halveFrame(frame.bytes, frame.upright)
    }

    /** A frame's luma, upright. */
    interface Luma {
        /** The luma plane's bytes. */
        val bytes: ByteArray

        /** Where its pixels lie in [bytes], upright. */
        val upright: UprightLayout
    }

    /** [plane], at 1 / [factor] of the frame's size, on the cylinder for [axis]. */
    private fun project(plane: LumaPlane, factor: Int): LumaPlane {
        val axis = axis ?: return plane
        val f = focal / factor
        val w = plane.width
        val h = plane.height
        val source = plane.values
        val centreX = (w - 1) / 2.0
        val centreY = (h - 1) / 2.0
        val outW: Int
        val outH: Int
        if (axis == PanoramaStitcher.Axis.ACROSS) {
            outW = max(2, 2 * floor(f * atan(w / 2.0 / f)).toInt())
            outH = h
        } else {
            outW = w
            outH = max(2, 2 * floor(f * atan(h / 2.0 / f)).toInt())
        }
        val out = ShortArray(outW * outH)
        val outCentreX = (outW - 1) / 2.0
        val outCentreY = (outH - 1) / 2.0
        val alongCount = if (axis == PanoramaStitcher.Axis.ACROSS) outW else outH
        val offsets = DoubleArray(alongCount)
        val stretches = DoubleArray(alongCount)
        for (i in 0 until alongCount) {
            val theta = (i - (if (axis == PanoramaStitcher.Axis.ACROSS) outCentreX else outCentreY)) / f
            offsets[i] = f * tan(theta)
            stretches[i] = 1 / cos(theta)
        }
        for (j in 0 until outH) {
            for (i in 0 until outW) {
                val x: Double
                val y: Double
                if (axis == PanoramaStitcher.Axis.ACROSS) {
                    x = centreX + offsets[i]
                    y = centreY + (j - outCentreY) * stretches[i]
                } else {
                    x = centreX + (i - outCentreX) * stretches[j]
                    y = centreY + offsets[j]
                }
                out[j * outW + i] = if (x < 0 || y < 0 || x > w - 1 || y > h - 1) {
                    -1
                } else {
                    val x0 = min(x.toInt(), w - 2)
                    val y0 = min(y.toInt(), h - 2)
                    val fx = x - x0
                    val fy = y - y0
                    val at = y0 * w + x0
                    val top = source[at] * (1 - fx) + source[at + 1] * fx
                    val bottom = source[at + w] * (1 - fx) + source[at + w + 1] * fx
                    (top * (1 - fy) + bottom * fy + 0.5).toInt().toShort()
                }
            }
        }
        return LumaPlane(outW, outH, out)
    }

    companion object {
        /** The level of a half-size frame. */
        const val LARGE = 0

        /** A quarter, which every frame is placed on. */
        const val MEDIUM = 1

        /** An eighth. */
        const val SMALL = 2

        /** A sixteenth, which every frame is looked for on. */
        const val TINY = 3

        /** How much smaller than the frame each level is. */
        val FACTORS = intArrayOf(2, 4, 8, 16)

        /** How much brighter a neighbour must be to count, out of 255, above the sensor's noise. */
        private const val CENSUS_THRESHOLD = 2

        /**
         * The three smaller levels of [frame], every frame's: the medium from a sparse sample, and
         * each smaller the mean of four of the one before. [addLarge] adds the largest.
         */
        fun coarse(frame: Luma, axis: PanoramaStitcher.Axis?, focal: Double): PanoramaLevels {
            val medium = sparse(frame.bytes, frame.upright, FACTORS[MEDIUM])
            val small = halve(medium)
            return PanoramaLevels(arrayOf(null, medium, small, halve(small)), axis, focal)
        }

        /** The frame at half size, each pixel the mean of the four it covers. */
        private fun halveFrame(luma: ByteArray, layout: UprightLayout): LumaPlane {
            val w = layout.width / 2
            val h = layout.height / 2
            val out = ShortArray(w * h)
            val sx = layout.stepX
            val sy = layout.stepY
            for (j in 0 until h) {
                var at = layout.base + 2 * j * sy
                var o = j * w
                for (i in 0 until w) {
                    val sum = (luma[at].toInt() and 0xFF) + (luma[at + sx].toInt() and 0xFF) +
                        (luma[at + sy].toInt() and 0xFF) + (luma[at + sx + sy].toInt() and 0xFF)
                    out[o++] = ((sum + 2) shr 2).toShort()
                    at += 2 * sx
                }
            }
            return LumaPlane(w, h, out)
        }

        /**
         * The frame at 1 / [factor] of its size, each pixel the mean of the four in the middle of
         * the square it covers: far fewer reads than a mean of the square, for every frame.
         */
        private fun sparse(luma: ByteArray, layout: UprightLayout, factor: Int): LumaPlane {
            val w = layout.width / factor
            val h = layout.height / factor
            val out = ShortArray(w * h)
            val sx = layout.stepX
            val sy = layout.stepY
            val inset = factor / 2 - 1
            for (j in 0 until h) {
                var at = layout.base + (j * factor + inset) * sy + inset * sx
                var o = j * w
                for (i in 0 until w) {
                    val sum = (luma[at].toInt() and 0xFF) + (luma[at + sx].toInt() and 0xFF) +
                        (luma[at + sy].toInt() and 0xFF) + (luma[at + sx + sy].toInt() and 0xFF)
                    out[o++] = ((sum + 2) shr 2).toShort()
                    at += factor * sx
                }
            }
            return LumaPlane(w, h, out)
        }

        /** [plane] at half size, each pixel the mean of the four it covers. */
        private fun halve(plane: LumaPlane): LumaPlane {
            val w = plane.width / 2
            val h = plane.height / 2
            val source = plane.values
            val out = ShortArray(w * h)
            for (j in 0 until h) {
                for (i in 0 until w) {
                    val at = 2 * j * plane.width + 2 * i
                    out[j * w + i] = ((source[at] + source[at + 1] + source[at + plane.width] +
                        source[at + plane.width + 1] + 2) shr 2).toShort()
                }
            }
            return LumaPlane(w, h, out)
        }

        /** [plane]'s census: -1 at its edge and wherever a neighbour is missing. */
        private fun census(plane: LumaPlane): LumaPlane {
            val w = plane.width
            val h = plane.height
            val source = plane.values
            val out = ShortArray(w * h) { -1 }
            for (j in 1 until h - 1) {
                for (i in 1 until w - 1) {
                    val at = j * w + i
                    val centre = source[at].toInt()
                    if (centre < 0) continue
                    var bits = 0
                    var missing = false
                    for (n in 0 until 8) {
                        val value = source[at + NEIGHBOUR_Y[n] * w + NEIGHBOUR_X[n]].toInt()
                        if (value < 0) {
                            missing = true
                            break
                        }
                        if (value - centre > CENSUS_THRESHOLD) bits = bits or (1 shl n)
                    }
                    if (!missing) out[at] = bits.toShort()
                }
            }
            return LumaPlane(w, h, out)
        }

        /** Each neighbour's offset across. */
        private val NEIGHBOUR_X = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)

        /** Each neighbour's offset down. */
        private val NEIGHBOUR_Y = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
    }
}

/** Finds where one frame lies against another. */
internal object PanoramaSearch {
    /** Where a search found a frame. */
    class Found(
        /** Across, in the level's pixels. */
        val dx: Int,
        /** Down. */
        val dy: Int,
        /** Whether it was at the edge of the window, so it may lie beyond it. */
        val onEdge: Boolean,
    )

    /** A fraction of a pixel, and the gain between the two frames there. */
    class Sub(
        /** Across, a fraction of a pixel either way. */
        val x: Double,
        /** Down. */
        val y: Double,
        /** What the frame's brightness is multiplied by to match the reference's. */
        val gain: Double,
    )

    /**
     * Where [current] lies against [reference], within [radiusX] and [radiusY] of [centreX],
     * [centreY], each a shift that puts current's pixel x, y on reference's x + dx, y + dy,
     * comparing every [step]th pixel; or null where nothing matches, or where [distinct] asks for
     * a shift that stands out from the rest of the window and none does, as on a blank wall.
     */
    fun window(
        reference: LumaPlane,
        current: LumaPlane,
        centreX: Int,
        centreY: Int,
        radiusX: Int,
        radiusY: Int,
        step: Int,
        distinct: Boolean,
    ): Found? {
        var best = Float.MAX_VALUE
        var bestX = 0
        var bestY = 0
        var total = 0.0
        var counted = 0
        val minimum = max(16, current.width * current.height / (step * step) / MIN_OVERLAP_SHARE)
        for (dy in centreY - radiusY..centreY + radiusY) {
            for (dx in centreX - radiusX..centreX + radiusX) {
                val cost = cost(reference, current, dx, dy, step, minimum)
                if (cost == Float.MAX_VALUE) continue
                total += cost
                counted++
                if (cost < best) {
                    best = cost
                    bestX = dx
                    bestY = dy
                }
            }
        }
        if (counted == 0) return null
        val mean = total / counted
        if (distinct && best > DISTINCT * mean) return null
        if (best > MAX_BITS) return null
        val onEdge = (radiusX > 1 && abs(bestX - centreX) == radiusX) ||
            (radiusY > 1 && abs(bestY - centreY) == radiusY)
        return Found(bestX, bestY, onEdge)
    }

    /** The mean census bits that differ where [current] lies at [dx], [dy] on [reference]. */
    private fun cost(reference: LumaPlane, current: LumaPlane, dx: Int, dy: Int, step: Int, minimum: Int): Float {
        val x0 = max(1, 1 - dx)
        val x1 = min(current.width - 1, reference.width - 1 - dx)
        val y0 = max(1, 1 - dy)
        val y1 = min(current.height - 1, reference.height - 1 - dy)
        if (x1 <= x0 || y1 <= y0) return Float.MAX_VALUE
        val cur = current.values
        val ref = reference.values
        val curW = current.width
        val refW = reference.width
        val bits = BITS
        var sum = 0
        var count = 0
        var y = y0
        while (y < y1) {
            var ci = y * curW + x0
            var ri = (y + dy) * refW + x0 + dx
            var x = x0
            while (x < x1) {
                val a = cur[ci].toInt()
                val b = ref[ri].toInt()
                if (a >= 0 && b >= 0) {
                    sum += bits[a xor b]
                    count++
                }
                ci += step
                ri += step
                x += step
            }
            y += step
        }
        return if (count < minimum) Float.MAX_VALUE else sum.toFloat() / count
    }

    /**
     * The fraction of a pixel either way from [dx], [dy] where [current]'s luma best fits
     * [reference]'s, brightened by the gain that matches their means where they overlap; null
     * where they hardly overlap.
     */
    fun subPixel(reference: LumaPlane, current: LumaPlane, dx: Int, dy: Int): Sub? {
        val means = means(reference, current, dx, dy) ?: return null
        val gain = if (means.second > 0) means.first / means.second else 1.0
        val centre = squares(reference, current, dx, dy, gain)
        val left = squares(reference, current, dx - 1, dy, gain)
        val right = squares(reference, current, dx + 1, dy, gain)
        val up = squares(reference, current, dx, dy - 1, gain)
        val down = squares(reference, current, dx, dy + 1, gain)
        return Sub(vertex(left, centre, right), vertex(up, centre, down), gain)
    }

    /** Where a parabola through three costs a pixel apart is lowest, from the middle one. */
    private fun vertex(before: Double, at: Double, after: Double): Double {
        val curve = before - 2 * at + after
        if (curve <= 0 || before.isNaN() || after.isNaN()) return 0.0
        return ((before - after) / (2 * curve)).coerceIn(-0.5, 0.5)
    }

    /** The means of [reference]'s and [current]'s luma where they overlap at [dx], [dy]. */
    private fun means(reference: LumaPlane, current: LumaPlane, dx: Int, dy: Int): Pair<Double, Double>? {
        var a = 0L
        var b = 0L
        var count = 0
        overlap(reference, current, dx, dy) { r, c ->
            a += r
            b += c
            count++
        }
        if (count < 64) return null
        return a.toDouble() / count to b.toDouble() / count
    }

    /** The mean squared difference where [current], times [gain], lies at [dx], [dy]. */
    private fun squares(reference: LumaPlane, current: LumaPlane, dx: Int, dy: Int, gain: Double): Double {
        var sum = 0.0
        var count = 0
        overlap(reference, current, dx, dy) { r, c ->
            val d = r - c * gain
            sum += d * d
            count++
        }
        return if (count == 0) Double.NaN else sum / count
    }

    /** Hands [each] the two luma values of every pixel where both frames have one. */
    private inline fun overlap(
        reference: LumaPlane,
        current: LumaPlane,
        dx: Int,
        dy: Int,
        each: (Int, Int) -> Unit,
    ) {
        val x0 = max(0, -dx)
        val x1 = min(current.width, reference.width - dx)
        val y0 = max(0, -dy)
        val y1 = min(current.height, reference.height - dy)
        for (y in y0 until y1) {
            var ci = y * current.width + x0
            var ri = (y + dy) * reference.width + x0 + dx
            for (x in x0 until x1) {
                val c = current.values[ci].toInt()
                val r = reference.values[ri].toInt()
                if (c >= 0 && r >= 0) each(r, c)
                ci++
                ri++
            }
        }
    }

    /** At least one pixel in this many of the frame must overlap for a shift to count. */
    private const val MIN_OVERLAP_SHARE = 4

    /** The best shift's cost must be at most this share of the mean to stand out. */
    private const val DISTINCT = 0.75f

    /** Past this many differing bits of eight on average, nothing matched. */
    private const val MAX_BITS = 3.5f

    /** How many bits each byte has set. */
    private val BITS = IntArray(256) { value ->
        var count = 0
        var rest = value
        while (rest != 0) {
            count += rest and 1
            rest = rest shr 1
        }
        count
    }
}
