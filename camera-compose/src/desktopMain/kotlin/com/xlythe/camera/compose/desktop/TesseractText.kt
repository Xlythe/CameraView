package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.FoundLine
import com.xlythe.camera.compose.FoundWord
import com.xlythe.camera.compose.TextEngine
import com.xlythe.camera.compose.UprightLuma
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.tesseract.CANCEL_FUNC
import org.bytedeco.tesseract.ETEXT_DESC
import org.bytedeco.tesseract.ResultIterator
import org.bytedeco.tesseract.TessBaseAPI
import org.bytedeco.tesseract.global.tesseract.PSM_AUTO
import org.bytedeco.tesseract.global.tesseract.RIL_TEXTLINE
import org.bytedeco.tesseract.global.tesseract.RIL_WORD
import org.bytedeco.tesseract.global.tesseract.TessDeleteText
import org.bytedeco.tesseract.global.tesseract.TessResultIteratorDelete

/**
 * Reads text with Tesseract through JavaCPP's binding: one recognizer, its language data loaded
 * once, which reads a frame's brightness as it stands and is asked to stop early through the
 * progress monitor it checks as it reads.
 */
internal class TesseractText private constructor(
    /** The recognizer, with its language loaded. */
    private val api: TessBaseAPI,
) : TextEngine {
    /** Whether a read under way is to stop, which Tesseract asks as it reads. */
    @Volatile
    private var cancelled = false

    /** Tells Tesseract whether to stop. */
    private val cancel = object : CANCEL_FUNC() {
        override fun call(cancelThis: Pointer?, words: Int): Boolean = cancelled
    }

    /** What Tesseract reports its progress to, and asks whether to stop. */
    private val monitor = ETEXT_DESC().cancel(cancel)

    override fun read(luma: UprightLuma): List<FoundLine> {
        cancelled = false
        val width = luma.width
        val height = luma.height
        api.SetImage(luma.bytes, width, height, 1, width)
        // A camera's frame states no resolution; this is what Tesseract assumes of a screenshot.
        api.SetSourceResolution(SOURCE_DPI)
        try {
            if (api.Recognize(monitor) != 0 || cancelled) return emptyList()
            val iterator = api.GetIterator() ?: return emptyList()
            try {
                return lines(iterator, width, height)
            } finally {
                // The caller owns the iterator, which JavaCPP doesn't free.
                TessResultIteratorDelete(iterator)
            }
        } finally {
            api.Clear()
        }
    }

    override fun cancel() {
        cancelled = true
    }

    override fun close() {
        api.End()
        api.deallocate()
        monitor.deallocate()
        cancel.deallocate()
    }

    /** The lines [iterator] read, their words in each, in pixels as fractions of the frame. */
    private fun lines(iterator: ResultIterator, width: Int, height: Int): List<FoundLine> {
        val lines = ArrayList<FoundLine>()
        var text: String? = null
        var corners: List<Offset> = emptyList()
        var confidence = 0f
        var words = ArrayList<FoundWord>()
        fun endLine() {
            val line = text
            if (line != null && words.isNotEmpty()) {
                lines += FoundLine(line, corners, confidence, words)
            }
        }
        iterator.Begin()
        do {
            if (iterator.IsAtBeginningOf(RIL_TEXTLINE)) {
                endLine()
                text = iterator.text(RIL_TEXTLINE)
                corners = iterator.corners(RIL_TEXTLINE, width, height) ?: emptyList()
                confidence = iterator.Confidence(RIL_TEXTLINE) / 100f
                words = ArrayList()
            }
            val word = iterator.text(RIL_WORD)
            val wordCorners = iterator.corners(RIL_WORD, width, height)
            if (word != null && wordCorners != null) {
                words += FoundWord(word, wordCorners, iterator.Confidence(RIL_WORD) / 100f)
            }
        } while (iterator.Next(RIL_WORD))
        endLine()
        return lines
    }

    companion object {
        /** The resolution frames are read at, in dots per inch. */
        private const val SOURCE_DPI = 70

        /** A recognizer of [language], its data in [dataFolder], or null where it won't load. */
        fun open(dataFolder: String, language: String): TesseractText? {
            val api = TessBaseAPI()
            if (api.Init(dataFolder, language) != 0) {
                api.deallocate()
                return null
            }
            api.SetPageSegMode(PSM_AUTO)
            return TesseractText(api)
        }

        /** The text at [level] where the iterator stands, or null where there's none. */
        private fun ResultIterator.text(level: Int): String? {
            val pointer: BytePointer = GetUTF8Text(level) ?: return null
            try {
                return pointer.getString(Charsets.UTF_8)
            } finally {
                TessDeleteText(pointer)
            }
        }

        /**
         * The corners of the box at [level] where the iterator stands, as fractions of a frame
         * [width] by [height], or null where there's none.
         */
        private fun ResultIterator.corners(level: Int, width: Int, height: Int): List<Offset>? {
            val left = IntArray(1)
            val top = IntArray(1)
            val right = IntArray(1)
            val bottom = IntArray(1)
            if (!BoundingBox(level, left, top, right, bottom)) return null
            val l = left[0] / width.toFloat()
            val t = top[0] / height.toFloat()
            val r = right[0] / width.toFloat()
            val b = bottom[0] / height.toFloat()
            return listOf(Offset(l, t), Offset(r, t), Offset(r, b), Offset(l, b))
        }
    }
}
