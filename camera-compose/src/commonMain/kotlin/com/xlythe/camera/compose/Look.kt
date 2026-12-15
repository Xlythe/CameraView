package com.xlythe.camera.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ColorMatrix

/**
 * A colour grade for the camera's frames, which [CameraSession.setLook] draws into the preview,
 * the pictures and the recordings alike, so a capture looks as the preview did.
 *
 * The grade is the [colorMatrix], then the [lut], each optional, mixed with the original colours
 * by the [intensity]. It means the same on every platform: each colour goes through the matrix,
 * held to the range a channel has, then through the table, held to it again, and the whole is
 * baked into one table of 33 samples a side, read between its samples, as camera-view's looks are.
 */
@Immutable
public class Look(
    /**
     * The first step, as Compose's 4x5 [ColorMatrix] recolours, with offsets from 0 to 255. Its
     * red, green and blue rows apply; alpha is left as it is, so its row and the alpha column are
     * ignored. Null for none.
     */
    colorMatrix: ColorMatrix? = null,
    /** The second step, after the matrix, or null for none. */
    public val lut: ColorLut? = null,
    /**
     * How much of the grade applies, from none at 0 to all of it at 1, so a slider can take a look
     * from the camera's own colours to the full grade.
     */
    public val intensity: Float = 1f,
) {
    /** The colour matrix's own copy, so a matrix changed after this is made changes nothing. */
    private val colorValues: FloatArray? = colorMatrix?.values?.copyOf()

    /** The colour matrix, or null for none. Each read is a copy of its own. */
    public val colorMatrix: ColorMatrix? get() = colorValues?.let { ColorMatrix(it.copyOf()) }

    init {
        require(colorValues == null || colorValues.size == MATRIX_SIZE) { "A colour matrix is 20 values" }
        require(colorValues == null || colorValues.all { it.isFinite() }) { "A colour matrix is finite" }
        require(intensity in 0f..1f) { "Intensity is from 0 to 1, not $intensity" }
    }

    /** Whether the look changes any colour: something to grade with, at some intensity. */
    internal val grades: Boolean get() = intensity > 0f && (colorValues != null || lut != null)

    /**
     * A colour through the matrix and the table, before the intensity, as camera-view grades
     * it: red, green and blue from 0 to 1, each held to that range after each step.
     */
    internal fun grade(rgb: FloatArray): FloatArray {
        var out = rgb.copyOf()
        val m = colorValues
        if (m != null) {
            out = FloatArray(3) { row ->
                clamp01(m[row * 5] * rgb[0] + m[row * 5 + 1] * rgb[1] + m[row * 5 + 2] * rgb[2] + m[row * 5 + 4] / 255f)
            }
        }
        if (lut != null) out = lut.apply(out)
        for (channel in 0 until 3) out[channel] = clamp01(out[channel])
        return out
    }

    /** The matrix's values, in Compose's order, or null; not a copy, so never changed. */
    internal val matrixValues: FloatArray? get() = colorValues

    /** This look with some of it changed. */
    public fun copy(
        colorMatrix: ColorMatrix? = this.colorMatrix,
        lut: ColorLut? = this.lut,
        intensity: Float = this.intensity,
    ): Look = Look(colorMatrix, lut, intensity)

    override fun equals(other: Any?): Boolean =
        other is Look && colorValues.contentEquals(other.colorValues) && lut == other.lut &&
            intensity == other.intensity

    override fun hashCode(): Int =
        (colorValues.contentHashCode() * 31 + lut.hashCode()) * 31 + intensity.hashCode()

    override fun toString(): String =
        "Look(colorMatrix=${colorValues?.contentToString()}, lut=$lut, intensity=$intensity)"
}

/** Compose's colour matrix: four rows of five. */
private const val MATRIX_SIZE = 20

/**
 * A colour lookup table, read from a `.cube` file: the format colourists grade with and export
 * from DaVinci Resolve, Premiere, Photoshop and most LUT packs. Use one in a [Look].
 *
 * A 3D table maps every colour to another by a lattice of samples, read between them, which is how
 * a film emulation or a cinematic grade is shipped. A 1D table maps each channel on its own, like a
 * curve. A file may hold either, or a 1D table that shapes the input before a 3D one.
 */
@Immutable
public class ColorLut internal constructor(
    /** The file's `TITLE`, or null where it gives none. */
    internal val title: String?,
    /** The input red, green and blue that map to each table's first sample. */
    private val domainMin: FloatArray,
    /** The input red, green and blue that map to each table's last sample. */
    private val domainMax: FloatArray,
    /** The range the 3D table reads after a 1D table, as min then max, or null for 0 to 1. */
    private val inputRange3d: FloatArray?,
    /** The 1D table's samples along its side, or 0 for none. */
    private val size1d: Int,
    /** The 1D table: red, green and blue for each sample. */
    private val table1d: FloatArray,
    /** The 3D table's samples along each side, or 0 for none. */
    private val size3d: Int,
    /** The 3D table: red, green and blue for each sample, red changing fastest, then green. */
    private val table3d: FloatArray,
) {
    /**
     * A colour through the 1D table, if there is one, then the 3D table, if there is one, each
     * read between its samples and held to its ends. Red, green and blue from 0 to 1 in, and as
     * the table gives them out, which a grade is free to put outside that range.
     */
    internal fun apply(rgb: FloatArray): FloatArray {
        var out = FloatArray(3) { (rgb[it] - domainMin[it]) / (domainMax[it] - domainMin[it]) }
        if (size1d > 0) {
            for (channel in 0 until 3) out[channel] = lookUp1d(channel, out[channel])
            if (size3d > 0) {
                val min = inputRange3d?.get(0) ?: 0f
                val max = inputRange3d?.get(1) ?: 1f
                for (channel in 0 until 3) out[channel] = (out[channel] - min) / (max - min)
            }
        }
        if (size3d > 0) {
            val graded = FloatArray(3)
            trilinear(table3d, size3d, out[0], out[1], out[2], graded)
            out = graded
        }
        return out
    }

    /**
     * The table as a `.cube` file says it, every keyword and sample, so another reader of the
     * format reads the same table back: each number written as the shortest text that reads back
     * to it.
     */
    internal fun toCube(): String = buildString {
        if (title != null) append("TITLE \"").append(title).append("\"\n")
        append("DOMAIN_MIN ").append(domainMin.joinToString(" ")).append('\n')
        append("DOMAIN_MAX ").append(domainMax.joinToString(" ")).append('\n')
        if (size1d > 0) append("LUT_1D_SIZE ").append(size1d).append('\n')
        if (size3d > 0) append("LUT_3D_SIZE ").append(size3d).append('\n')
        if (inputRange3d != null) append("LUT_3D_INPUT_RANGE ").append(inputRange3d.joinToString(" ")).append('\n')
        for (table in listOf(table1d, table3d)) {
            for (i in table.indices step 3) {
                append(table[i]).append(' ').append(table[i + 1]).append(' ').append(table[i + 2]).append('\n')
            }
        }
    }

    /** One channel through the 1D table, held to its ends and linear between samples. */
    private fun lookUp1d(channel: Int, position: Float): Float {
        val at = clamp01(position) * (size1d - 1)
        val below = minOf(at.toInt(), size1d - 2)
        val fraction = at - below
        val low = table1d[below * 3 + channel]
        val high = table1d[(below + 1) * 3 + channel]
        return low + (high - low) * fraction
    }

    override fun equals(other: Any?): Boolean =
        other is ColorLut && title == other.title && domainMin.contentEquals(other.domainMin) &&
            domainMax.contentEquals(other.domainMax) && inputRange3d.contentEquals(other.inputRange3d) &&
            size1d == other.size1d && table1d.contentEquals(other.table1d) &&
            size3d == other.size3d && table3d.contentEquals(other.table3d)

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + domainMin.contentHashCode()
        result = 31 * result + domainMax.contentHashCode()
        result = 31 * result + inputRange3d.contentHashCode()
        result = 31 * result + size1d
        result = 31 * result + table1d.contentHashCode()
        result = 31 * result + size3d
        result = 31 * result + table3d.contentHashCode()
        return result
    }

    override fun toString(): String = "ColorLut(title=$title, 1d=$size1d, 3d=$size3d)"

    public companion object {
        /** The most samples a 1D table may have, from the specification. */
        private const val MAX_1D_SIZE = 65536

        /** The most samples a 3D table may have along each side, from the specification. */
        private const val MAX_3D_SIZE = 256

        /**
         * Reads a `.cube` file's text. Every keyword of the Adobe Cube LUT Specification 1.0 is
         * read: `TITLE`, `DOMAIN_MIN`, `DOMAIN_MAX`, `LUT_1D_SIZE` and `LUT_3D_SIZE`; and
         * Resolve's `LUT_1D_INPUT_RANGE` and `LUT_3D_INPUT_RANGE`. Colours outside the domain are
         * held to its edge. It reads what camera-view's `ColorLut.fromCube` reads, and refuses
         * what that refuses.
         *
         * @throws IllegalArgumentException where [text] isn't a cube file: a keyword with the
         *  wrong arguments, a size the specification doesn't allow, a table with the wrong
         *  number of samples, or no table at all.
         */
        public fun parseCube(text: String): ColorLut {
            var title: String? = null
            var domainMin = floatArrayOf(0f, 0f, 0f)
            var domainMax = floatArrayOf(1f, 1f, 1f)
            var inputRange1d: FloatArray? = null
            var inputRange3d: FloatArray? = null
            var size1d = 0
            var size3d = 0
            val samples = ArrayList<Float>()
            var count = 0
            for ((index, line) in text.lineSequence().withIndex()) {
                val number = index + 1
                var trimmed = line.trim()
                if (number == 1 && trimmed.startsWith('\uFEFF')) trimmed = trimmed.substring(1).trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val words = trimmed.split(WHITESPACE)
                val keyword = words[0]
                if (keyword[0].isLetter()) {
                    require(count == 0) { "Line $number: $keyword after the table has started" }
                    when (keyword) {
                        "TITLE" -> title = titleOf(trimmed, number)
                        "DOMAIN_MIN" -> domainMin = floats(words, 3, number, 1)
                        "DOMAIN_MAX" -> domainMax = floats(words, 3, number, 1)
                        "LUT_1D_SIZE" -> size1d = size(words, 2, MAX_1D_SIZE, number)
                        "LUT_3D_SIZE" -> size3d = size(words, 2, MAX_3D_SIZE, number)
                        "LUT_1D_INPUT_RANGE" -> inputRange1d = floats(words, 2, number, 1)
                        "LUT_3D_INPUT_RANGE" -> inputRange3d = floats(words, 2, number, 1)
                        else -> throw IllegalArgumentException("Line $number: unknown keyword $keyword")
                    }
                    continue
                }
                for (value in floats(words, 3, number, 0)) samples += value
                count++
            }
            require(size1d != 0 || size3d != 0) { "A cube file names LUT_1D_SIZE or LUT_3D_SIZE" }
            val expected = size1d + size3d * size3d * size3d
            require(count == expected) { "Expected $expected samples, found $count" }
            // Resolve's input range applies to every channel; the domain names one per channel.
            val range1d = inputRange1d
            val range3d = inputRange3d
            if (range1d != null) {
                domainMin = floatArrayOf(range1d[0], range1d[0], range1d[0])
                domainMax = floatArrayOf(range1d[1], range1d[1], range1d[1])
            } else if (range3d != null && size1d == 0) {
                domainMin = floatArrayOf(range3d[0], range3d[0], range3d[0])
                domainMax = floatArrayOf(range3d[1], range3d[1], range3d[1])
                inputRange3d = null
            }
            for (channel in 0 until 3) {
                require(domainMax[channel] > domainMin[channel]) {
                    "The domain is empty: ${domainMin.contentToString()} to ${domainMax.contentToString()}"
                }
            }
            val kept3d = inputRange3d
            require(kept3d == null || kept3d[1] > kept3d[0]) {
                "The 3D input range is empty: ${kept3d.contentToString()}"
            }
            val all = samples.toFloatArray()
            return ColorLut(
                title, domainMin, domainMax, kept3d,
                size1d, all.copyOfRange(0, size1d * 3),
                size3d, all.copyOfRange(size1d * 3, all.size),
            )
        }

        /** Runs of spaces and tabs, which separate a line's words. */
        private val WHITESPACE = Regex("\\s+")

        /** A `TITLE` line's quoted title. */
        private fun titleOf(line: String, number: Int): String {
            val open = line.indexOf('"')
            val close = line.lastIndexOf('"')
            require(open >= 0 && close > open) { "Line $number: a TITLE is quoted" }
            return line.substring(open + 1, close)
        }

        /** The [count] numbers on a line, after [skip] words. */
        private fun floats(words: List<String>, count: Int, number: Int, skip: Int): FloatArray {
            require(words.size == count + skip) { "Line $number: expected $count numbers" }
            return FloatArray(count) {
                val word = words[it + skip]
                val value = word.toFloatOrNull()
                    ?: throw IllegalArgumentException("Line $number: not a number: $word")
                require(value.isFinite()) { "Line $number: not a finite number" }
                value
            }
        }

        /** A size keyword's one size, from [min] to [max]. */
        private fun size(words: List<String>, min: Int, max: Int, number: Int): Int {
            require(words.size == 2) { "Line $number: ${words[0]} takes one size" }
            val size = words[1].toIntOrNull()
                ?: throw IllegalArgumentException("Line $number: not a size: ${words[1]}")
            require(size in min..max) { "Line $number: ${words[0]} is $min to $max, not $size" }
            return size
        }
    }
}

/**
 * A [Look]'s grade baked into one table of [SIZE] samples a side, red, green and blue for each,
 * red changing fastest, then green: each sample the colour at that point of the lattice graded and
 * mixed back towards itself by the intensity, as camera-view bakes its looks. Every platform draws
 * a look by reading this table between its samples.
 */
internal class LookTable private constructor(
    /** The samples. */
    val values: FloatArray,
) {
    /** [rgb], red, green and blue from 0 to 1, through the table, into [out]. */
    fun apply(r: Float, g: Float, b: Float, out: FloatArray) = trilinear(values, SIZE, r, g, b, out)

    companion object {
        /** Samples along each side: the size LUT packs ship, and camera-view's. */
        const val SIZE = 33

        /** [look] baked, or null where it changes no colour. */
        fun of(look: Look?): LookTable? {
            if (look == null || !look.grades) return null
            val values = FloatArray(SIZE * SIZE * SIZE * 3)
            val step = 1f / (SIZE - 1)
            val input = FloatArray(3)
            for (blue in 0 until SIZE) {
                for (green in 0 until SIZE) {
                    for (red in 0 until SIZE) {
                        input[0] = red * step
                        input[1] = green * step
                        input[2] = blue * step
                        val graded = look.grade(input)
                        val at = ((blue * SIZE + green) * SIZE + red) * 3
                        for (channel in 0 until 3) {
                            values[at + channel] = clamp01(
                                input[channel] + (graded[channel] - input[channel]) * look.intensity)
                        }
                    }
                }
            }
            return LookTable(values)
        }
    }
}

/**
 * A colour through a 3D [table] of [size] samples a side, red changing fastest, then green, held
 * to its sides and trilinear between samples, into [out].
 */
internal fun trilinear(table: FloatArray, size: Int, red: Float, green: Float, blue: Float, out: FloatArray) {
    val r = clamp01(red) * (size - 1)
    val g = clamp01(green) * (size - 1)
    val b = clamp01(blue) * (size - 1)
    val r0 = minOf(r.toInt(), size - 2)
    val g0 = minOf(g.toInt(), size - 2)
    val b0 = minOf(b.toInt(), size - 2)
    val fr = r - r0
    val fg = g - g0
    val fb = b - b0
    for (channel in 0 until 3) {
        val c000 = table[((b0 * size + g0) * size + r0) * 3 + channel]
        val c100 = table[((b0 * size + g0) * size + r0 + 1) * 3 + channel]
        val c010 = table[((b0 * size + g0 + 1) * size + r0) * 3 + channel]
        val c110 = table[((b0 * size + g0 + 1) * size + r0 + 1) * 3 + channel]
        val c001 = table[(((b0 + 1) * size + g0) * size + r0) * 3 + channel]
        val c101 = table[(((b0 + 1) * size + g0) * size + r0 + 1) * 3 + channel]
        val c011 = table[(((b0 + 1) * size + g0 + 1) * size + r0) * 3 + channel]
        val c111 = table[(((b0 + 1) * size + g0 + 1) * size + r0 + 1) * 3 + channel]
        val c00 = c000 + (c100 - c000) * fr
        val c10 = c010 + (c110 - c010) * fr
        val c01 = c001 + (c101 - c001) * fr
        val c11 = c011 + (c111 - c011) * fr
        val c0 = c00 + (c10 - c00) * fg
        val c1 = c01 + (c11 - c01) * fg
        out[channel] = c0 + (c1 - c0) * fb
    }
}

/** [value] held to 0 to 1. */
private fun clamp01(value: Float): Float = maxOf(0f, minOf(1f, value))
