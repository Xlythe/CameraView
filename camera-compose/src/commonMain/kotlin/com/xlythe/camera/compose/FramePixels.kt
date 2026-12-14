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
        when (format) {
            FrameFormat.BGRA_8888 -> {
                val plane = source[0]
                for (y in 0 until targetHeight) {
                    val row = plane.offset + (y * height / targetHeight) * plane.rowStride
                    var out = y * targetWidth * 4
                    for (x in 0 until targetWidth) {
                        val at = row + columns[x] * plane.pixelStride
                        target[out] = plane.bytes[at]
                        target[out + 1] = plane.bytes[at + 1]
                        target[out + 2] = plane.bytes[at + 2]
                        target[out + 3] = OPAQUE
                        out += 4
                    }
                }
            }
            FrameFormat.YUV_420 -> {
                val (luma, u, v) = source
                for (y in 0 until targetHeight) {
                    val sourceY = y * height / targetHeight
                    val lumaRow = luma.offset + sourceY * luma.rowStride
                    val uRow = u.offset + (sourceY / 2) * u.rowStride
                    val vRow = v.offset + (sourceY / 2) * v.rowStride
                    var out = y * targetWidth * 4
                    for (x in 0 until targetWidth) {
                        val sourceX = columns[x]
                        val l = luma.bytes[lumaRow + sourceX * luma.pixelStride].toInt() and 0xFF
                        val cb = (u.bytes[uRow + (sourceX / 2) * u.pixelStride].toInt() and 0xFF) - 128
                        val cr = (v.bytes[vRow + (sourceX / 2) * v.pixelStride].toInt() and 0xFF) - 128
                        // Fixed point at 16 bits: 1.402, 0.344136, 0.714136 and 1.772.
                        val l16 = l shl 16
                        target[out] = clamp((l16 + 116130 * cb + HALF) shr 16)
                        target[out + 1] = clamp((l16 - 22554 * cb - 46802 * cr + HALF) shr 16)
                        target[out + 2] = clamp((l16 + 91881 * cr + HALF) shr 16)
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
        when (format) {
            FrameFormat.YUV_420 -> {
                val (sourceLuma, sourceU, sourceV) = source
                for (y in 0 until targetHeight) {
                    val row = sourceLuma.offset + (y * height / targetHeight) * sourceLuma.rowStride
                    for (x in 0 until targetWidth) {
                        luma[y * targetWidth + x] =
                            sourceLuma.bytes[row + columns[x] * sourceLuma.pixelStride]
                    }
                }
                for (y in 0 until chromaHeight) {
                    val sourceY = (2 * y) * height / targetHeight / 2
                    val uRow = sourceU.offset + sourceY * sourceU.rowStride
                    val vRow = sourceV.offset + sourceY * sourceV.rowStride
                    for (x in 0 until chromaWidth) {
                        val sourceX = columns[2 * x] / 2
                        u[y * chromaWidth + x] = sourceU.bytes[uRow + sourceX * sourceU.pixelStride]
                        v[y * chromaWidth + x] = sourceV.bytes[vRow + sourceX * sourceV.pixelStride]
                    }
                }
            }
            FrameFormat.BGRA_8888 -> {
                val plane = source[0]
                for (y in 0 until targetHeight) {
                    val row = plane.offset + (y * height / targetHeight) * plane.rowStride
                    val chroma = y % 2 == 0
                    for (x in 0 until targetWidth) {
                        val at = row + columns[x] * plane.pixelStride
                        val b = plane.bytes[at].toInt() and 0xFF
                        val g = plane.bytes[at + 1].toInt() and 0xFF
                        val r = plane.bytes[at + 2].toInt() and 0xFF
                        // Fixed point at 16 bits: 0.299, 0.587 and 0.114.
                        luma[y * targetWidth + x] =
                            clamp((19595 * r + 38470 * g + 7471 * b + HALF) shr 16)
                        if (chroma && x % 2 == 0) {
                            val c = (y / 2) * chromaWidth + x / 2
                            // 0.168736, 0.331264 and 0.5; then 0.5, 0.418688 and 0.081312.
                            u[c] = clamp(((-11059 * r - 21709 * g + 32768 * b + HALF) shr 16) + 128)
                            v[c] = clamp(((32768 * r - 27439 * g - 5329 * b + HALF) shr 16) + 128)
                        }
                    }
                }
            }
        }
    }

    /** [value] held to a byte's range, as a byte. */
    private fun clamp(value: Int): Byte = value.coerceIn(0, 255).toByte()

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
     * turned and mirrored as the camera's was and taken at [timestampNanos].
     */
    fun reshape(
        format: FrameFormat,
        source: List<PlaneBytes>,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrored: Boolean,
        timestampNanos: Long,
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
            timestampNanos)
    }
}
