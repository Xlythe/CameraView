package com.xlythe.camera.compose

/**
 * One plane of a frame held in an array: the same layout as a [FramePlane], from [offset] into
 * [bytes].
 */
internal class PlaneBytes(
    /** The bytes the plane is in. */
    val bytes: ByteArray,
    /** Where the plane's first sample is in [bytes]. */
    val offset: Int,
    /** The bytes from the start of one row to the start of the next. */
    val rowStride: Int,
    /** The bytes from one sample to the next in a row. */
    val pixelStride: Int,
)

/**
 * Turns frames into the layout and size an analyzer asked for, where the platform's camera
 * doesn't stream them that way: YUV into BGRA, BGRA into YUV, and either into fewer pixels.
 * Colours convert as JPEG's full-range BT.601, which phone cameras capture in. Scaling picks the
 * nearest source pixel, which costs one read for each pixel written.
 */
internal object FramePixels {
    /**
     * The size a [width] by [height] frame is scaled to so its longer side is no longer than
     * [maxDimension], keeping its shape; the frame's own size where it already fits or there's
     * no bound. Sizes stay even, as YUV 4:2:0 halves them.
     */
    fun fitted(width: Int, height: Int, maxDimension: Int?): Pair<Int, Int> {
        val longer = maxOf(width, height)
        if (maxDimension == null || longer <= maxDimension) return width to height
        val scaledWidth = (width.toLong() * maxDimension / longer).toInt()
        val scaledHeight = (height.toLong() * maxDimension / longer).toInt()
        return maxOf(2, scaledWidth and 1.inv()) to maxOf(2, scaledHeight and 1.inv())
    }

    /**
     * Writes the [width] by [height] frame in [source], laid out as [format], into [target] as
     * [targetWidth] by [targetHeight] BGRA, rows of four bytes a pixel with no padding.
     */
    fun toBgra(
        format: FrameFormat,
        source: List<PlaneBytes>,
        width: Int,
        height: Int,
        targetWidth: Int,
        targetHeight: Int,
        target: ByteArray,
    ) {
        require(target.size >= targetWidth * targetHeight * 4) { "No room for the frame" }
        val columns = IntArray(targetWidth) { it * width / targetWidth }
        // Locals, not properties, in the loops: each pixel reads them several times.
        val clamp = CLAMP
        when (format) {
            FrameFormat.BGRA_8888 -> {
                val plane = source[0]
                val bytes = plane.bytes
                val offsets = IntArray(targetWidth) { columns[it] * plane.pixelStride }
                for (y in 0 until targetHeight) {
                    val row = plane.offset + (y * height / targetHeight) * plane.rowStride
                    var out = y * targetWidth * 4
                    for (x in 0 until targetWidth) {
                        val at = row + offsets[x]
                        target[out] = bytes[at]
                        target[out + 1] = bytes[at + 1]
                        target[out + 2] = bytes[at + 2]
                        target[out + 3] = OPAQUE
                        out += 4
                    }
                }
            }
            FrameFormat.YUV_420 -> {
                val (luma, u, v) = source
                val lumaBytes = luma.bytes
                val uBytes = u.bytes
                val vBytes = v.bytes
                val lumaOffsets = IntArray(targetWidth) { columns[it] * luma.pixelStride }
                val uOffsets = IntArray(targetWidth) { columns[it] / 2 * u.pixelStride }
                val vOffsets = IntArray(targetWidth) { columns[it] / 2 * v.pixelStride }
                for (y in 0 until targetHeight) {
                    val sourceY = y * height / targetHeight
                    val lumaRow = luma.offset + sourceY * luma.rowStride
                    val uRow = u.offset + (sourceY / 2) * u.rowStride
                    val vRow = v.offset + (sourceY / 2) * v.rowStride
                    var out = y * targetWidth * 4
                    for (x in 0 until targetWidth) {
                        val l16 = (lumaBytes[lumaRow + lumaOffsets[x]].toInt() and 0xFF) shl 16
                        val cb = (uBytes[uRow + uOffsets[x]].toInt() and 0xFF) - 128
                        val cr = (vBytes[vRow + vOffsets[x]].toInt() and 0xFF) - 128
                        // Fixed point at 16 bits: 1.402, 0.344136, 0.714136 and 1.772.
                        target[out] = clamp[((l16 + 116130 * cb + HALF) shr 16) + CLAMP_ZERO]
                        target[out + 1] =
                            clamp[((l16 - 22554 * cb - 46802 * cr + HALF) shr 16) + CLAMP_ZERO]
                        target[out + 2] = clamp[((l16 + 91881 * cr + HALF) shr 16) + CLAMP_ZERO]
                        target[out + 3] = OPAQUE
                        out += 4
                    }
                }
            }
        }
    }

    /**
     * Writes the [width] by [height] frame in [source], laid out as [format], into [luma], [u]
     * and [v] as [targetWidth] by [targetHeight] YUV 4:2:0: three planes with no padding, U and
     * V each half the width and half the height, rounded up. Each U and V sample is the colour of
     * the top left pixel of the four it covers.
     */
    fun toYuv(
        format: FrameFormat,
        source: List<PlaneBytes>,
        width: Int,
        height: Int,
        targetWidth: Int,
        targetHeight: Int,
        luma: ByteArray,
        u: ByteArray,
        v: ByteArray,
    ) {
        val chromaWidth = (targetWidth + 1) / 2
        val chromaHeight = (targetHeight + 1) / 2
        require(luma.size >= targetWidth * targetHeight && u.size >= chromaWidth * chromaHeight &&
            v.size >= chromaWidth * chromaHeight) { "No room for the frame" }
        val columns = IntArray(targetWidth) { it * width / targetWidth }
        // Locals, not properties, in the loops: each pixel reads them several times.
        val clamp = CLAMP
        when (format) {
            FrameFormat.YUV_420 -> {
                val (sourceLuma, sourceU, sourceV) = source
                val lumaBytes = sourceLuma.bytes
                val lumaOffsets = IntArray(targetWidth) { columns[it] * sourceLuma.pixelStride }
                for (y in 0 until targetHeight) {
                    val row = sourceLuma.offset + (y * height / targetHeight) * sourceLuma.rowStride
                    val out = y * targetWidth
                    for (x in 0 until targetWidth) luma[out + x] = lumaBytes[row + lumaOffsets[x]]
                }
                val uBytes = sourceU.bytes
                val vBytes = sourceV.bytes
                val uOffsets = IntArray(chromaWidth) { columns[2 * it] / 2 * sourceU.pixelStride }
                val vOffsets = IntArray(chromaWidth) { columns[2 * it] / 2 * sourceV.pixelStride }
                for (y in 0 until chromaHeight) {
                    val sourceY = (2 * y) * height / targetHeight / 2
                    val uRow = sourceU.offset + sourceY * sourceU.rowStride
                    val vRow = sourceV.offset + sourceY * sourceV.rowStride
                    val out = y * chromaWidth
                    for (x in 0 until chromaWidth) {
                        u[out + x] = uBytes[uRow + uOffsets[x]]
                        v[out + x] = vBytes[vRow + vOffsets[x]]
                    }
                }
            }
            FrameFormat.BGRA_8888 -> {
                val plane = source[0]
                val bytes = plane.bytes
                val offsets = IntArray(targetWidth) { columns[it] * plane.pixelStride }
                for (y in 0 until targetHeight) {
                    val row = plane.offset + (y * height / targetHeight) * plane.rowStride
                    val out = y * targetWidth
                    // Each U and V sample is the colour of its top left pixel: rows and columns
                    // that start a pair.
                    val chromaRow = if (y % 2 == 0) (y / 2) * chromaWidth else -1
                    for (x in 0 until targetWidth) {
                        val at = row + offsets[x]
                        val b = bytes[at].toInt() and 0xFF
                        val g = bytes[at + 1].toInt() and 0xFF
                        val r = bytes[at + 2].toInt() and 0xFF
                        // Fixed point at 16 bits: 0.299, 0.587 and 0.114.
                        luma[out + x] =
                            clamp[((19595 * r + 38470 * g + 7471 * b + HALF) shr 16) + CLAMP_ZERO]
                        if (chromaRow >= 0 && x % 2 == 0) {
                            val c = chromaRow + x / 2
                            // 0.168736, 0.331264 and 0.5; then 0.5, 0.418688 and 0.081312.
                            val cb = (-11059 * r - 21709 * g + 32768 * b + HALF) shr 16
                            val cr = (32768 * r - 27439 * g - 5329 * b + HALF) shr 16
                            u[c] = clamp[cb + CHROMA_ZERO]
                            v[c] = clamp[cr + CHROMA_ZERO]
                        }
                    }
                }
            }
        }
    }

    /** Where 0 is in [CLAMP]: every sum the conversions make lies within 512 of it. */
    private const val CLAMP_ZERO = 512

    /** Where U's and V's 0 is in [CLAMP], as they're stored 128 above it. */
    private const val CHROMA_ZERO = CLAMP_ZERO + 128

    /** Each value from -512 to 511, at its index less [CLAMP_ZERO], held to a byte's range. */
    private val CLAMP = ByteArray(2 * CLAMP_ZERO) { (it - CLAMP_ZERO).coerceIn(0, 255).toByte() }

    /** Half of 16-bit fixed point's one, to round. */
    private const val HALF = 1 shl 15

    /** An alpha of 255. */
    private const val OPAQUE: Byte = -1
}

/**
 * Turns one camera's frames into what [options] ask for, where the platform streams them in
 * another layout or larger, into arrays it reuses from frame to frame. One frame at a time: a
 * frame it made is only valid until the next.
 */
internal class FrameReshaper(
    /** What the analyzer asked for. */
    private val options: FrameOptions,
) {
    /** The BGRA frame's pixels, grown as frames need. */
    private var bgra = ByteArray(0)

    /** The YUV frame's luma, grown as frames need. */
    private var luma = ByteArray(0)

    /** The YUV frame's U, grown as frames need. */
    private var u = ByteArray(0)

    /** The YUV frame's V, grown as frames need. */
    private var v = ByteArray(0)

    /** Whether a [width] by [height] frame in [format] needs converting or scaling. */
    fun needsWork(format: FrameFormat, width: Int, height: Int): Boolean =
        format != options.format ||
            FramePixels.fitted(width, height, options.maxDimension) != (width to height)

    /**
     * The [width] by [height] frame in [source], laid out as [format], as [options] ask for it,
     * turned and mirrored as the camera's was, taken at [timestampNanos] and captured as
     * [details] says.
     */
    fun reshape(
        format: FrameFormat,
        source: List<PlaneBytes>,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrored: Boolean,
        timestampNanos: Long,
        sensorTurn: Int = 0,
        sensorMirrored: Boolean = false,
        details: FrameDetails = FrameDetails.NONE,
    ): CameraFrame {
        val (targetWidth, targetHeight) = FramePixels.fitted(width, height, options.maxDimension)
        val planes = when (options.format) {
            FrameFormat.BGRA_8888 -> {
                val size = targetWidth * targetHeight * 4
                if (bgra.size < size) bgra = ByteArray(size)
                FramePixels.toBgra(format, source, width, height, targetWidth, targetHeight, bgra)
                listOf(FramePlane(targetWidth * 4, 4, ArrayPlaneData(bgra, size)))
            }
            FrameFormat.YUV_420 -> {
                val lumaSize = targetWidth * targetHeight
                val chromaWidth = (targetWidth + 1) / 2
                val chromaSize = chromaWidth * ((targetHeight + 1) / 2)
                if (luma.size < lumaSize) luma = ByteArray(lumaSize)
                if (u.size < chromaSize) u = ByteArray(chromaSize)
                if (v.size < chromaSize) v = ByteArray(chromaSize)
                FramePixels.toYuv(
                    format, source, width, height, targetWidth, targetHeight, luma, u, v)
                listOf(
                    FramePlane(targetWidth, 1, ArrayPlaneData(luma, lumaSize)),
                    FramePlane(chromaWidth, 1, ArrayPlaneData(u, chromaSize)),
                    FramePlane(chromaWidth, 1, ArrayPlaneData(v, chromaSize)),
                )
            }
        }
        return CameraFrame(
            targetWidth, targetHeight, options.format, planes, rotationDegrees, mirrored,
            timestampNanos, sensorTurn, sensorMirrored, details)
    }
}
