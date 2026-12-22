package com.xlythe.camera.compose.web

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.BarcodeEngine
import com.xlythe.camera.compose.BarcodeFormat
import com.xlythe.camera.compose.FoundBarcode
import com.xlythe.camera.compose.UprightLuma
import kotlinx.coroutines.await
import kotlin.js.Promise

/**
 * Reads barcodes with the page's `BarcodeDetector`: the browser's own where it has one, as Chrome
 * does on macOS, Android and ChromeOS, or the one the app puts on `globalThis`, as the
 * `barcode-detector` package's polyfill does where the browser has none. The library names no
 * package of its own, as it names no runtime for faces.
 *
 * A browser's detector answers later, so the scanner reads behind the frames.
 */
internal class WebBarcodes(
    /** The formats to look for. */
    formats: Set<BarcodeFormat>,
) : BarcodeEngine {
    /** The page's detector, made for the formats it can read of those asked for. */
    private val detector = newDetector(formats.joinToString(",") { it.web })

    /** Reads the frames, behind the camera. */
    private val reader = ReadBehind(emptyList(), ::UprightLuma, UprightLuma::copyFrom, ::find)

    override val foundIn: UprightLuma
        get() = reader.foundIn ?: UprightLuma.UNREAD

    override fun scan(luma: UprightLuma): List<FoundBarcode> = reader.read(luma)

    override fun close() {
        reader.close()
    }

    /** The barcodes in [luma], as the page's detector finds them. */
    private suspend fun find(luma: UprightLuma): List<FoundBarcode> {
        val width = luma.width
        val height = luma.height
        if (width == 0 || height == 0) return emptyList()
        val codes = detect(detector, luma.bytes.toBytesJs(0, width * height), width, height).await<JsArray<JsAny>>()
        return (0 until codes.length).mapNotNull { index ->
            val code = checkNotNull(codes[index])
            val format = formatOf(formatName(code)) ?: return@mapNotNull null
            val corners = (0 until cornerCount(code)).map { corner ->
                Offset(cornerX(code, corner).toFloat() / width, cornerY(code, corner).toFloat() / height)
            }
            if (corners.size < 2) null else FoundBarcode(format, rawValue(code), corners)
        }
    }

    companion object {
        /** Whether the page has a `BarcodeDetector`, its own or one the app added. */
        fun available(): Boolean = hasDetector()

        /** The format [name] stands for in the Shape Detection API, or null for one we don't have. */
        private fun formatOf(name: String): BarcodeFormat? = BarcodeFormat.entries.firstOrNull { it.web == name }

        /** The format's name in the Shape Detection API. */
        private val BarcodeFormat.web: String
            get() = when (this) {
                BarcodeFormat.AZTEC -> "aztec"
                BarcodeFormat.CODABAR -> "codabar"
                BarcodeFormat.CODE_39 -> "code_39"
                BarcodeFormat.CODE_93 -> "code_93"
                BarcodeFormat.CODE_128 -> "code_128"
                BarcodeFormat.DATA_MATRIX -> "data_matrix"
                BarcodeFormat.EAN_8 -> "ean_8"
                BarcodeFormat.EAN_13 -> "ean_13"
                BarcodeFormat.ITF -> "itf"
                BarcodeFormat.PDF_417 -> "pdf417"
                BarcodeFormat.QR_CODE -> "qr_code"
                BarcodeFormat.UPC_A -> "upc_a"
                BarcodeFormat.UPC_E -> "upc_e"
            }
    }
}

/** A promise of the page's detector, or of null, made for those of [formats] it reads. */
internal external interface DetectorJs : JsAny

/** Whether the page has a `BarcodeDetector`. */
private fun hasDetector(): Boolean = js("typeof globalThis.BarcodeDetector === 'function'")

/**
 * A detector for those of [formats], comma-separated names, that the page's detector reads, or
 * null where it reads none of them: a detector refuses a format it doesn't know.
 */
private fun newDetector(formats: String): DetectorJs = js("""
    (async function () {
        var Detector = globalThis.BarcodeDetector;
        var asked = formats.split(',');
        var known = await Detector.getSupportedFormats();
        var readable = asked.filter(function (format) { return known.indexOf(format) >= 0; });
        return readable.length ? new Detector({ formats: readable }) : null;
    })()
""")

/**
 * The barcodes [detector] finds in [luma], [width] by [height] bytes of brightness: an array of
 * what the page's detector gives, each with its format, raw value and corners in pixels.
 */
private fun detect(detector: DetectorJs, luma: BytesJs, width: Int, height: Int): Promise<JsArray<JsAny>> = js("""
    (async function () {
        var made = await detector;
        if (!made) return [];
        var pixels = new Uint8ClampedArray(width * height * 4);
        for (var i = 0, j = 0; i < width * height; i++, j += 4) {
            var value = luma[i];
            pixels[j] = value;
            pixels[j + 1] = value;
            pixels[j + 2] = value;
            pixels[j + 3] = 255;
        }
        return await made.detect(new ImageData(pixels, width, height));
    })()
""")

/** [code]'s format, as the Shape Detection API names it. */
private fun formatName(code: JsAny): String = js("String(code.format)")

/** What [code] says. */
private fun rawValue(code: JsAny): String = js("String(code.rawValue)")

/** How many corners the detector gave for [code]. */
private fun cornerCount(code: JsAny): Int = js("(code.cornerPoints || []).length")

/** [code]'s corner [index]'s x, in pixels. */
private fun cornerX(code: JsAny, index: Int): Double = js("code.cornerPoints[index].x")

/** [code]'s corner [index]'s y, in pixels. */
private fun cornerY(code: JsAny, index: Int): Double = js("code.cornerPoints[index].y")
