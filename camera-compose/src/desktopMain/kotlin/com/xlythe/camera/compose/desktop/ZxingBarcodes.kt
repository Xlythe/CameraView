package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Offset
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.ResultPoint
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.detector.FinderPattern
import com.xlythe.camera.compose.BarcodeEngine
import com.xlythe.camera.compose.BarcodeFormat
import com.xlythe.camera.compose.FoundBarcode
import com.xlythe.camera.compose.UprightLuma
import java.util.EnumMap
import kotlin.math.hypot
import com.google.zxing.BarcodeFormat as ZxingFormat

/**
 * Reads barcodes with ZXing, the pure-Java scanner Android's own barcode apps grew from: QR codes
 * with its multi-code QR reader, which finds each code's finder patterns, and the other formats
 * with its multi-code reader over every format asked for.
 *
 * ZXing gives a 2D code's corners, but only three finder centres for a QR code and the ends of
 * the line it read across a 1D code. A QR code's corners are reached from its finder centres by
 * the three and a half modules each lies inside them; a 1D code's line goes to common code,
 * which measures every platform's 1D codes from their bars.
 */
internal class ZxingBarcodes(
    /** The formats to look for. */
    formats: Set<BarcodeFormat>,
) : BarcodeEngine {
    /** The QR reader, where QR codes are asked for. */
    private val qr = if (BarcodeFormat.QR_CODE in formats) QRCodeMultiReader() else null

    /** The formats other than QR asked for, in ZXing's terms. */
    private val others = formats.filter { it != BarcodeFormat.QR_CODE }.map { it.zxing }

    /** Reads the formats other than QR, where any are asked for. */
    private val reader = if (others.isEmpty()) null else MultiFormatReader()

    /** What the readers are told: which formats to look for, and to look hard. */
    private val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.TRY_HARDER, true)
        put(DecodeHintType.POSSIBLE_FORMATS, others)
    }

    /** The QR reader's hints: to look hard. */
    private val qrHints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.TRY_HARDER, true)
    }

    override fun scan(luma: UprightLuma): List<FoundBarcode> {
        val width = luma.width
        val height = luma.height
        val pixels = if (luma.bytes.size == width * height) {
            luma.bytes
        } else {
            luma.bytes.copyOf(width * height)
        }
        val found = ArrayList<FoundBarcode>()
        if (qr != null) {
            for (result in decode { qr.decodeMultiple(bitmap(pixels, width, height), qrHints) }) {
                val corners = qrCorners(result.resultPoints) ?: continue
                found += FoundBarcode(BarcodeFormat.QR_CODE, result.text, corners.fractions(width, height))
            }
        }
        if (reader != null) {
            reader.setHints(hints)
            val multi = GenericMultipleBarcodeReader(reader)
            for (result in decode { multi.decodeMultiple(bitmap(pixels, width, height), hints) }) {
                val format = result.barcodeFormat.ours ?: continue
                val corners = corners(result) ?: continue
                found += FoundBarcode(format, result.text, corners.fractions(width, height))
            }
        }
        return found
    }

    override fun close() {
        reader?.reset()
    }

    /** What [decode] finds, or none where it finds nothing. */
    private fun decode(decode: () -> Array<Result>): List<Result> = try {
        decode().toList()
    } catch (_: NotFoundException) {
        emptyList()
    } catch (_: ReaderException) {
        emptyList()
    }

    /**
     * A 2D code's corners in pixels, from what ZXing gave; for a 1D code, the line it read across
     * it, from one end to the other and back.
     */
    private fun corners(result: Result): List<Offset>? {
        val points = result.resultPoints?.filterNotNull().orEmpty()
        if (result.barcodeFormat.isOneD) {
            if (points.size < 2) return null
            val start = points.first().offset
            val end = points.last().offset
            return listOf(start, end, end, start)
        }
        // A 2D code's points: its corners, and for PDF417 its codewords' corners after them.
        val corners = points.take(4)
        return if (corners.size == 4) corners.map { Offset(it.x, it.y) } else null
    }

    private companion object {
        /** A bitmap of [pixels] for ZXing to read. */
        fun bitmap(pixels: ByteArray, width: Int, height: Int) =
            BinaryBitmap(HybridBinarizer(LumaSource(pixels, width, height)))

        /** Points in pixels as fractions of a [width] by [height] picture. */
        fun List<Offset>.fractions(width: Int, height: Int): List<Offset> =
            map { Offset(it.x / width, it.y / height) }

        /**
         * A QR code's corners, from the centres of its finder patterns, which ZXing gives as
         * bottom left, top left and top right. Each lies three and a half modules in from the
         * code's edges, along both of the code's axes.
         */
        fun qrCorners(points: Array<ResultPoint?>?): List<Offset>? {
            val (bottomLeft, topLeft, topRight) = points?.take(3)?.filterNotNull()
                ?.takeIf { it.size == 3 } ?: return null
            val module = listOf(bottomLeft, topLeft, topRight)
                .mapNotNull { (it as? FinderPattern)?.estimatedModuleSize }
                .average().toFloat()
            val across = unit(topLeft, topRight)
            val down = unit(topLeft, bottomLeft)
            if (module.isNaN() || across == null || down == null) {
                // The finder centres alone: the code less its outer three and a half modules.
                val corner = Offset(
                    topRight.x + bottomLeft.x - topLeft.x, topRight.y + bottomLeft.y - topLeft.y)
                return listOf(topLeft.offset, topRight.offset, corner, bottomLeft.offset)
            }
            val inset = INSET * module
            val outTopLeft = topLeft.offset - (across + down) * inset
            val outTopRight = topRight.offset + (across - down) * inset
            val outBottomLeft = bottomLeft.offset + (down - across) * inset
            val outBottomRight = outTopRight + outBottomLeft - outTopLeft
            return listOf(outTopLeft, outTopRight, outBottomRight, outBottomLeft)
        }

        /** How far, in modules, a finder pattern's centre lies in from the code's edges. */
        const val INSET = 3.5f

        /** The unit vector from [from] to [to], or null where they're the same point. */
        fun unit(from: ResultPoint, to: ResultPoint): Offset? {
            val dx = to.x - from.x
            val dy = to.y - from.y
            val length = hypot(dx, dy)
            return if (length == 0f) null else Offset(dx / length, dy / length)
        }

        /** The point as an Offset. */
        val ResultPoint.offset: Offset
            get() = Offset(x, y)

        /** Whether ZXing reads the format as a row of bars. */
        val ZxingFormat.isOneD: Boolean
            get() = this != ZxingFormat.QR_CODE && this != ZxingFormat.DATA_MATRIX &&
                this != ZxingFormat.AZTEC && this != ZxingFormat.PDF_417 &&
                this != ZxingFormat.MAXICODE

        /** The format in ZXing's terms. */
        val BarcodeFormat.zxing: ZxingFormat
            get() = when (this) {
                BarcodeFormat.AZTEC -> ZxingFormat.AZTEC
                BarcodeFormat.CODABAR -> ZxingFormat.CODABAR
                BarcodeFormat.CODE_39 -> ZxingFormat.CODE_39
                BarcodeFormat.CODE_93 -> ZxingFormat.CODE_93
                BarcodeFormat.CODE_128 -> ZxingFormat.CODE_128
                BarcodeFormat.DATA_MATRIX -> ZxingFormat.DATA_MATRIX
                BarcodeFormat.EAN_8 -> ZxingFormat.EAN_8
                BarcodeFormat.EAN_13 -> ZxingFormat.EAN_13
                BarcodeFormat.ITF -> ZxingFormat.ITF
                BarcodeFormat.PDF_417 -> ZxingFormat.PDF_417
                BarcodeFormat.QR_CODE -> ZxingFormat.QR_CODE
                BarcodeFormat.UPC_A -> ZxingFormat.UPC_A
                BarcodeFormat.UPC_E -> ZxingFormat.UPC_E
            }

        /** ZXing's format in ours, or null for one we don't read. */
        val ZxingFormat.ours: BarcodeFormat?
            get() = BarcodeFormat.entries.firstOrNull { it.zxing == this }
    }
}

/**
 * A brightness image for ZXing, a byte a pixel: a [width] by [height] window at [left], [top]
 * of [pixels], which crops, as ZXing does to look for more codes beside one found, and turns, so
 * it can read a 1D code whose bars run across the frame.
 */
private class LumaSource(
    /** The pixels, [rowWidth] a row. */
    private val pixels: ByteArray,
    /** How many pixels each row of [pixels] has. */
    private val rowWidth: Int,
    /** The window's left edge in [pixels]. */
    private val left: Int,
    /** The window's top edge in [pixels]. */
    private val top: Int,
    width: Int,
    height: Int,
) : LuminanceSource(width, height) {
    /** The whole of [pixels], [width] by [height]. */
    constructor(pixels: ByteArray, width: Int, height: Int) :
        this(pixels, width, 0, 0, width, height)

    override fun getRow(y: Int, row: ByteArray?): ByteArray {
        val out = if (row != null && row.size >= width) row else ByteArray(width)
        val start = (top + y) * rowWidth + left
        pixels.copyInto(out, 0, start, start + width)
        return out
    }

    override fun getMatrix(): ByteArray {
        if (left == 0 && top == 0 && width == rowWidth && pixels.size == width * height) {
            return pixels
        }
        val matrix = ByteArray(width * height)
        for (y in 0 until height) {
            val start = (top + y) * rowWidth + left
            pixels.copyInto(matrix, y * width, start, start + width)
        }
        return matrix
    }

    override fun isCropSupported(): Boolean = true

    override fun crop(left: Int, top: Int, width: Int, height: Int): LuminanceSource =
        LumaSource(pixels, rowWidth, this.left + left, this.top + top, width, height)

    override fun isRotateSupported(): Boolean = true

    override fun rotateCounterClockwise(): LuminanceSource {
        val window = matrix
        val turned = ByteArray(width * height)
        // The top right corner becomes the top left; the turned image is [height] wide.
        for (y in 0 until height) {
            for (x in 0 until width) turned[(width - 1 - x) * height + y] = window[y * width + x]
        }
        return LumaSource(turned, height, width)
    }
}
