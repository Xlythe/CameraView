package com.xlythe.camera.compose.web

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.FoundLine
import com.xlythe.camera.compose.FoundWord
import com.xlythe.camera.compose.TextEngine
import com.xlythe.camera.compose.UprightLuma
import kotlinx.coroutines.await
import kotlin.js.Promise

/**
 * Reads text with tesseract.js, the desktop's Tesseract built for WebAssembly, which the page adds
 * on `globalThis.Tesseract`, by a script tag or its bundler, as a desktop app adds Tesseract. Its
 * language data is Tesseract's own, such as tessdata_fast's `eng.traineddata`, named as the
 * portrait models are: in the folder `globalThis['com.xlythe.camera.models']` names, or by its
 * own URL there, which ends in its name. tesseract.js fetches it from that folder, and fetches its
 * worker and core from wherever the page's `Tesseract.createWorker` is told to, jsDelivr by
 * default.
 *
 * tesseract.js reads in a worker and answers later, so the recognizer reads behind the frames.
 */
internal class WebText(
    /** The folder the language data is in. */
    folder: String,
    /** The language data's name, such as `eng`. */
    language: String,
) : TextEngine {
    /** The page's Tesseract worker, once it has loaded its language. */
    private val worker = newWorker(language, folder)

    /** Reads the frames, behind the camera. */
    private val reader = ReadBehind(emptyList(), ::UprightLuma, UprightLuma::copyFrom, ::find)

    override val foundIn: UprightLuma
        get() = reader.foundIn ?: UprightLuma.UNREAD

    override fun read(luma: UprightLuma): List<FoundLine> = reader.read(luma)

    override fun close() {
        reader.close()
        terminate(worker)
    }

    /** The lines in [luma], as Tesseract reads them, with their words. */
    private suspend fun find(luma: UprightLuma): List<FoundLine> {
        val width = luma.width
        val height = luma.height
        if (width == 0 || height == 0) return emptyList()
        val lines = recognize(worker, luma.bytes.toBytesJs(0, width * height), width, height).await<JsArray<JsAny>>()
        return (0 until lines.length).map { index ->
            val line = checkNotNull(lines[index])
            val words = words(line)
            FoundLine(
                text(line), corners(line, width, height), confidence(line).toFloat(),
                (0 until words.length).map { word ->
                    val found = checkNotNull(words[word])
                    FoundWord(text(found), corners(found, width, height), confidence(found).toFloat())
                })
        }
    }

    companion object {
        /** Whether the page has tesseract.js and names [language]'s data by a URL. */
        fun available(language: String): Boolean = hasTesseract() && folder(language) != null

        /** The folder the page's data for [language] is in, or null where it names none. */
        fun folder(language: String): String? = modelFolder("$language.traineddata")

        /** [item]'s corners, as fractions of the [width] by [height] scene, from its box. */
        private fun corners(item: JsAny, width: Int, height: Int): List<Offset> {
            val left = left(item).toFloat() / width
            val top = top(item).toFloat() / height
            val right = right(item).toFloat() / width
            val bottom = bottom(item).toFloat() / height
            return listOf(Offset(left, top), Offset(right, top), Offset(right, bottom), Offset(left, bottom))
        }
    }
}

/** A promise of the page's Tesseract worker. */
internal external interface TesseractJs : JsAny

/** Whether the page has put tesseract.js on `globalThis.Tesseract`. */
private fun hasTesseract(): Boolean = js("""
    typeof globalThis.Tesseract === 'object' && globalThis.Tesseract !== null &&
        typeof globalThis.Tesseract.createWorker === 'function'
""")

/**
 * A worker that reads [language] with the LSTM engine alone, as the desktop does, from the data
 * in [folder], and finds the page's layout itself, as the desktop's PSM_AUTO does. A worker that
 * fails to start fails its reads.
 */
private fun newWorker(language: String, folder: String): TesseractJs = js("""
    new Promise(function (resolve, reject) {
        globalThis.Tesseract.createWorker(language, 1, {
            // In full, as its worker, started from a blob, has no page to resolve it against.
            langPath: new URL(folder + '/', location.href).href,
            gzip: false,
            cacheMethod: 'none',
            // tesseract.js throws its workers' failures on the page unless they're handled.
            errorHandler: function (error) { reject(new Error(String(error))); },
        }).then(function (worker) {
            return worker.setParameters({ tessedit_pageseg_mode: '3' }).then(function () { resolve(worker); });
        }).catch(reject);
    })
""")

/** Ends [worker], once it has started. */
private fun terminate(worker: TesseractJs): Unit = js("""
    worker.then(function (started) { return started.terminate(); }).catch(function () {})
""")

/**
 * The lines [worker] reads in [luma], [width] by [height] bytes of brightness, handed over as a
 * greyscale PGM image: each with its text, confidence from 0 to 100, box in pixels, and words.
 */
private fun recognize(worker: TesseractJs, luma: BytesJs, width: Int, height: Int): Promise<JsArray<JsAny>> = js("""
    (async function () {
        var started = await worker;
        var header = new TextEncoder().encode('P5\n' + width + ' ' + height + '\n255\n');
        var image = new Uint8Array(header.length + width * height);
        image.set(header, 0);
        image.set(luma.subarray(0, width * height), header.length);
        var result = await started.recognize(image, {}, { text: false, blocks: true });
        var lines = [];
        (result.data.blocks || []).forEach(function (block) {
            (block.paragraphs || []).forEach(function (paragraph) {
                (paragraph.lines || []).forEach(function (line) { lines.push(line); });
            });
        });
        return lines;
    })()
""")

/** [item]'s text: a line's or a word's. */
private fun text(item: JsAny): String = js("String(item.text || '')")

/** How sure Tesseract is of [item], from 0 to 1. */
private fun confidence(item: JsAny): Double = js("(item.confidence || 0) / 100")

/** [line]'s words. */
private fun words(line: JsAny): JsArray<JsAny> = js("line.words || []")

/** [item]'s box's left edge, in pixels. */
private fun left(item: JsAny): Double = js("item.bbox.x0")

/** [item]'s box's top edge, in pixels. */
private fun top(item: JsAny): Double = js("item.bbox.y0")

/** [item]'s box's right edge, in pixels. */
private fun right(item: JsAny): Double = js("item.bbox.x1")

/** [item]'s box's bottom edge, in pixels. */
private fun bottom(item: JsAny): Double = js("item.bbox.y1")
