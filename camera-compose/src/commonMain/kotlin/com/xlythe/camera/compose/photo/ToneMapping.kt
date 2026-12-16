package com.xlythe.camera.compose.photo

import com.xlythe.camera.compose.PhotoMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Brightens a dark picture for night, lifts the shadows of a contrasty or dim one for HDR, and
 * tells the two kinds of scene apart for auto. A port of camera-view's own.
 *
 * Both work on the brightness alone and scale each pixel's red, green and blue together, so
 * colours keep their hue. A channel pushed past white is pulled back towards the pixel's own
 * brightness rather than clipped, which would shift the hue of a bright colour.
 */
internal object ToneMapping {
    /** The mean brightness, out of 1 as stored, that night brings a dark picture up towards. */
    const val NIGHT_TARGET = 0.42f

    /** The most night multiplies the darkest tones by. */
    const val MAX_NIGHT_GAIN = 5f

    /** Below this mean brightness, out of 1 as stored, auto takes a scene to be dark. */
    const val DARK_SCENE = 0.2f

    /**
     * Above this share of the picture, both clipped highlights and deep shadows make auto take a
     * scene to be one that HDR helps.
     */
    const val CLIPPED_SHARE = 0.03f

    /** Above this range of lighting, in stops, auto takes a scene to be one that HDR helps. */
    const val CONTRASTY_STOPS = 6f

    /** The range of lighting, in stops, that HDR brings a scene's down to. */
    const val HDR_TARGET_STOPS = 4.5f

    /**
     * The least HDR keeps of the difference in stops between two levels of lighting, so a scene
     * never goes flat.
     */
    const val MIN_COMPRESSION = 0.55f

    /**
     * The brightness, out of 1 as stored, at and above which HDR leaves the lighting as it was
     * taken. A scene whose brightest few percent are brighter still keeps those where they are
     * instead: HDR only ever lifts, since the frames are exposed as one picture would be and
     * their lost highlights are lost in every frame alike.
     */
    const val HDR_WHITE = 0.9f

    /**
     * The brightness, out of 1 as stored, that HDR brings a dim scene's middle tones up towards,
     * as a camera's own HDR brightens a dim room.
     */
    const val HDR_KEY = 0.35f

    /** The most HDR lifts a contrasty scene's darkest lighting by, in stops. */
    const val MAX_CONTRAST_LIFT = 3f

    /**
     * The most HDR lifts a dim scene's darkest lighting by, in stops: less than a contrasty
     * one's, since a dim scene's frames are noisier, and night is the mode that brightens one all
     * the way.
     */
    const val MAX_DIM_LIFT = 2f

    /** The longest side of the copy HDR measures the lighting on, in pixels. */
    const val LIGHTING_SIDE = 256

    /** How far the lighting is spread, in the lighting copy's pixels. */
    private const val LIGHTING_SPREAD = 3f

    /**
     * How different in stops two pixels' brightness can be and still share their lighting. An
     * edge brighter than this on one side keeps its contrast, rather than glowing.
     */
    private const val LIGHTING_EDGE_STOPS = 1f

    /** The gamma a stored value is raised to for the light it stands for, near enough. */
    private const val GAMMA = 2.2

    /**
     * The darkest light measured, so a black pixel has a finite number of stops: below the light
     * the darkest stored value but black stands for.
     */
    private const val DARKEST = 1 / 262144.0

    /** How many entries [storedValue] has for each stop. */
    private const val STEPS_PER_STOP = 64

    /** The darkest stop [storedValue] covers. */
    private const val LOWEST_STOP = -18

    /** The stops of light below white each stored value stands for. */
    private val STOPS = FloatArray(256) { v ->
        log2(max(DARKEST, (v / 255.0).pow(GAMMA))).toFloat()
    }

    /** The stored value for each step of light from [LOWEST_STOP] up to two stops over. */
    private val STORED = FloatArray((2 - LOWEST_STOP) * STEPS_PER_STOP + 1) { i ->
        val stops = LOWEST_STOP + i / STEPS_PER_STOP.toDouble()
        (255 * 2.0.pow(stops).pow(1 / GAMMA)).toFloat()
    }

    /** What a picture's brightness says about its scene. */
    class Scene(
        /** The mean brightness, out of 1 as stored. */
        val mean: Float,
        /** The share of pixels at or near white. */
        val highlights: Float,
        /** The share of pixels at or near black. */
        val shadows: Float,
        /** The range of lighting between the darkest and brightest few percent, in stops. */
        val stops: Float,
    ) {
        override fun toString(): String =
            "mean $mean, highlights $highlights, shadows $shadows, $stops stops"
    }

    /** Measures a reduced grey copy of a picture. */
    fun measure(luma: StackedFrames.Luma): Scene {
        val count = luma.width * luma.height
        if (count == 0) return Scene(0f, 0f, 0f, 0f)
        val histogram = IntArray(256)
        var sum = 0L
        for (i in 0 until count) {
            val value = luma.values[i]
            histogram[value]++
            sum += value
        }
        var highlights = 0
        for (v in 250 until 256) highlights += histogram[v]
        var shadows = 0
        for (v in 0..20) shadows += histogram[v]
        val dark = percentile(histogram, count, 0.02f)
        val bright = percentile(histogram, count, 0.98f)
        val stops = STOPS[max(bright, 1)] - STOPS[max(dark, 1)]
        return Scene(
            sum / (255f * count), highlights / count.toFloat(), shadows / count.toFloat(), stops)
    }

    /** The value below which a share of the pixels lie. */
    private fun percentile(histogram: IntArray, count: Int, share: Float): Int {
        val wanted = ceil(share * count.toDouble()).toLong()
        var seen = 0L
        for (v in histogram.indices) {
            seen += histogram[v]
            if (seen >= wanted) return v
        }
        return histogram.size - 1
    }

    /**
     * The mode auto takes a scene in: night for a dark one, HDR for one whose highlights and
     * shadows are both lost, or one with a wide range of light, and otherwise none, which still
     * has the frames averaged.
     */
    fun chooseForAuto(scene: Scene): PhotoMode? = when {
        scene.mean < DARK_SCENE -> PhotoMode.NIGHT
        (scene.highlights > CLIPPED_SHARE && scene.shadows > CLIPPED_SHARE) ||
            scene.stops > CONTRASTY_STOPS -> PhotoMode.HDR
        else -> null
    }

    /**
     * How much night lifts a scene's darkest tones: enough to bring its mean up to
     * [NIGHT_TARGET], between 1 and [MAX_NIGHT_GAIN].
     */
    fun nightGain(scene: Scene): Float {
        // The curve's slope at black is the gain, and at the mean it is less, so the gain is
        // chosen for the curve to carry the mean to the target.
        val mean = max(scene.mean, 1 / 255f)
        if (mean >= NIGHT_TARGET) return 1f
        val gain = NIGHT_TARGET * (1 - mean) / (mean * (1 - NIGHT_TARGET))
        return max(1f, min(MAX_NIGHT_GAIN, gain))
    }

    /**
     * Night's curve: steep in the shadows, flattening towards white, which it never passes, so
     * highlights already there stay.
     */
    fun nightCurve(value: Float, gain: Float): Float = value * gain / (1 + (gain - 1) * value)

    /** Brightens packed ARGB pixels in place along [nightCurve]. */
    fun brighten(argb: IntArray, offset: Int, count: Int, gain: Float) {
        if (gain <= 1f) return
        val scale = FloatArray(256)
        for (v in 1 until 256) scale[v] = 255 * nightCurve(v / 255f, gain) / v
        // Black has no colour to scale; its lift is grey.
        val lifted = 255 * nightCurve(1 / 255f, gain)
        for (i in offset until offset + count) {
            val luma = StackedFrames.luma(argb[i])
            argb[i] = if (luma == 0) grey(argb[i], lifted) else scale(argb[i], scale[luma], luma)
        }
    }

    /**
     * Evens out the lighting of a picture, for HDR: its dark parts brought up towards its bright
     * ones, with the detail on top of each kept.
     *
     * The lighting is measured on a reduced copy, smoothed only between pixels of similar
     * brightness, so a hard edge between light and shade keeps its contrast instead of getting a
     * glow along it. Each full-size pixel is then multiplied by its lighting's lift: the most,
     * [shadowLift], at the darkest lighting, falling in stops to none at the bright end. Nothing
     * is ever darkened, so the picture is never darker than its frames.
     *
     * The lift is what it takes to bring a contrasty scene's range down to [HDR_TARGET_STOPS],
     * or a dim scene's middle tones up towards [HDR_KEY], whichever is more, each up to its most:
     * [MAX_CONTRAST_LIFT] and [MAX_DIM_LIFT].
     *
     * @param reduced a reduced grey copy of the picture, at least [LIGHTING_SIDE] on its longer
     *  side or as large as the picture is
     */
    class LocalToneMap(reduced: StackedFrames.Luma) {
        /** The width of the lighting copy. */
        private val width: Int

        /** The height of the lighting copy. */
        private val height: Int

        /** The lighting of each of the copy's pixels, in stops. */
        private val lighting: FloatArray

        /** The lighting at and above which nothing is lifted, in stops: see [HDR_WHITE]. */
        private val brightEnd: Float

        /** The lighting at and below which the whole lift applies, in stops. */
        private val darkEnd: Float

        /** How many stops the darkest lighting is lifted by: 0 for a scene left as it is. */
        val shadowLift: Float

        init {
            var small = reduced
            while (max(small.width, small.height) >= 2 * LIGHTING_SIDE) {
                small = StackedFrames.half(small)
            }
            width = small.width
            height = small.height
            val stops = FloatArray(width * height) { STOPS[small.values[it]] }
            lighting = smooth(stops, width, height)
            val sorted = lighting.copyOf().also { it.sort() }
            val low = sorted[(0.02f * (sorted.size - 1)).toInt()]
            val middle = sorted[(sorted.size - 1) / 2]
            val high = sorted[(0.98f * (sorted.size - 1)).toInt()]
            brightEnd = max(high, storedStops(HDR_WHITE))
            darkEnd = min(low, brightEnd - 1)
            val contrasty = min(MAX_CONTRAST_LIFT, high - low - HDR_TARGET_STOPS)
            val dim = min(MAX_DIM_LIFT, storedStops(HDR_KEY) - middle)
            val lift = max(0f, max(contrasty, dim))
            // The lift falls by this much over the lighting's span, which is what the difference
            // between two levels of lighting loses, so it is held to MIN_COMPRESSION.
            shadowLift = min(lift, (1 - MIN_COMPRESSION) * (brightEnd - darkEnd))
        }

        /** How many stops lighting of the given stops is lifted by, never less than 0. */
        fun lift(lighting: Float): Float = when {
            lighting >= brightEnd -> 0f
            lighting <= darkEnd -> shadowLift
            else -> shadowLift * (brightEnd - lighting) / (brightEnd - darkEnd)
        }

        /**
         * Tone-maps rows of the full-size picture in place.
         *
         * @param argb the rows, packed ARGB, [width] to a row
         * @param top the first row's place in the whole picture
         * @param height the whole picture's height
         */
        fun apply(argb: IntArray, width: Int, top: Int, rows: Int, height: Int) {
            if (shadowLift <= 0) return
            val scaleX = this.width / width.toFloat()
            val scaleY = this.height / height.toFloat()
            for (row in 0 until rows) {
                val sy = (top + row + 0.5f) * scaleY - 0.5f
                for (x in 0 until width) {
                    val i = row * width + x
                    val pixel = argb[i]
                    val luma = StackedFrames.luma(pixel)
                    val lighting = sample((x + 0.5f) * scaleX - 0.5f, sy)
                    val stored = storedValue(STOPS[luma] + lift(lighting))
                    argb[i] = if (luma == 0) grey(pixel, stored) else scale(pixel, stored / luma, luma)
                }
            }
        }

        /** The lighting at a point of the copy, between its pixels. */
        private fun sample(x: Float, y: Float): Float {
            val cx = max(0f, min(width - 1f, x))
            val cy = max(0f, min(height - 1f, y))
            val x0 = cx.toInt()
            val y0 = cy.toInt()
            val x1 = min(width - 1, x0 + 1)
            val y1 = min(height - 1, y0 + 1)
            val fx = cx - x0
            val fy = cy - y0
            val top = lighting[y0 * width + x0] * (1 - fx) + lighting[y0 * width + x1] * fx
            val bottom = lighting[y1 * width + x0] * (1 - fx) + lighting[y1 * width + x1] * fx
            return top * (1 - fy) + bottom * fy
        }
    }

    /**
     * Spreads each pixel's light over its neighbours of similar brightness: a bilateral filter,
     * whose weights fall off with distance and with difference in stops.
     */
    private fun smooth(stops: FloatArray, width: Int, height: Int): FloatArray {
        val radius = ceil(2 * LIGHTING_SPREAD).toInt()
        // In double, then held to float, as camera-view's Java works it out.
        val spatial = FloatArray(radius + 1) { d ->
            exp((-(d * d) / (2 * LIGHTING_SPREAD * LIGHTING_SPREAD)).toDouble()).toFloat()
        }
        val out = FloatArray(stops.size)
        // The weight by difference in stops, looked up in steps of a sixty-fourth of a stop,
        // since it is asked of every pair of neighbours.
        val edge = 2 * LIGHTING_EDGE_STOPS * LIGHTING_EDGE_STOPS
        val similar = FloatArray((-LOWEST_STOP + 2) * STEPS_PER_STOP + 1) { i ->
            val difference = i / STEPS_PER_STOP.toFloat()
            exp((-difference * difference / edge).toDouble()).toFloat()
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val centre = stops[y * width + x]
                var sum = 0f
                var weights = 0f
                for (ny in max(0, y - radius)..min(height - 1, y + radius)) {
                    val wy = spatial[abs(ny - y)]
                    for (nx in max(0, x - radius)..min(width - 1, x + radius)) {
                        val value = stops[ny * width + nx]
                        val step = min(
                            similar.size - 1, (abs(value - centre) * STEPS_PER_STOP + 0.5f).toInt())
                        val weight = wy * spatial[abs(nx - x)] * similar[step]
                        sum += weight * value
                        weights += weight
                    }
                }
                out[y * width + x] = sum / weights
            }
        }
        return out
    }

    /** The stored value, out of 255 and possibly past it, for a light in stops below white. */
    fun storedValue(stops: Float): Float {
        val position = (stops - LOWEST_STOP) * STEPS_PER_STOP
        if (position <= 0) return STORED[0]
        if (position >= STORED.size - 1) return STORED[STORED.size - 1]
        val below = position.toInt()
        val fraction = position - below
        return STORED[below] * (1 - fraction) + STORED[below + 1] * fraction
    }

    /** The light a stored brightness, out of 1, stands for, in stops below white. */
    private fun storedStops(stored: Float): Float = (GAMMA * log2(stored.toDouble())).toFloat()

    /** The light a stored value stands for, in stops below white. */
    fun stops(stored: Int): Float = STOPS[stored.coerceIn(0, 255)]

    /**
     * Scales a pixel's channels together to a new brightness, pulling any channel past white
     * back towards the pixel's grey so the hue holds.
     *
     * @param factor what the brightness is multiplied by
     * @param luma the pixel's brightness now, above 0
     */
    private fun scale(pixel: Int, factor: Float, luma: Int): Int {
        val target = min(255f, luma * factor)
        var r = ((pixel shr 16) and 0xFF) * factor
        var g = ((pixel shr 8) and 0xFF) * factor
        var b = (pixel and 0xFF) * factor
        val max = max(r, max(g, b))
        if (max > 255f) {
            // Moves each channel towards the target grey by the share that brings the largest
            // back to white.
            val share = if (max - target <= 0) 1f else (255f - target) / (max - target)
            r = target + (r - target) * share
            g = target + (g - target) * share
            b = target + (b - target) * share
        }
        return (pixel and ALPHA) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
    }

    /** A black pixel brought up to a grey of the given brightness. */
    private fun grey(pixel: Int, value: Float): Int {
        val v = channel(value)
        return (pixel and ALPHA) or (v shl 16) or (v shl 8) or v
    }

    /** A channel's value, rounded and held to 0 to 255. */
    private fun channel(value: Float): Int = value.roundToInt().coerceIn(0, 255)

    /** The base-2 logarithm. */
    private fun log2(value: Double): Double = ln(value) / ln(2.0)

    /** A packed pixel's alpha. */
    private const val ALPHA = 0xFF000000.toInt()
}
