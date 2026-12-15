package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.TextEngine
import com.xlythe.camera.compose.TextScript
import java.io.File

/**
 * Tesseract, the desktop's text recognizer, which an app adds: its runtime, through JavaCPP's
 * build of it (`org.bytedeco:tesseract` with the natives for each OS the app runs on), and the
 * data for the languages it reads (`eng.traineddata` and the like, from the tessdata
 * repositories). Without either, text can't be read, and [isAvailable] says so.
 *
 * Nothing here names Tesseract's classes, which the app may leave out: [TesseractText] does,
 * and is only loaded once the runtime is known to be there.
 */
internal object Tesseract {
    /** A class of the runtime's, which is only there where the app added it. */
    private const val RUNTIME_CLASS = "org.bytedeco.tesseract.TessBaseAPI"

    /**
     * A folder of language data named for a test machine or an app's own install, which is
     * looked in first.
     */
    private const val DATA_PROPERTY = "com.xlythe.camera.tessdata"

    /** Whether the runtime, and its natives for this machine, load. */
    private val runtimeLoads: Boolean by lazy {
        try {
            // Initializing the class loads its natives, which fails where they're missing.
            Class.forName(RUNTIME_CLASS, true, Tesseract::class.java.classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Whether [script] can be read here: the runtime loads and its language data is found. */
    fun isAvailable(script: TextScript): Boolean =
        runtimeLoads && dataFolder(language(script)) != null

    /** A recognizer of [script], or null where it can't be read here. */
    fun open(script: TextScript): TextEngine? {
        val language = language(script)
        val folder = dataFolder(language) ?: return null
        if (!runtimeLoads) return null
        return TesseractText.open(folder.path, language)
    }

    /** The language data Tesseract reads [script] with. */
    fun language(script: TextScript): String = when (script) {
        TextScript.LATIN -> "eng"
        TextScript.CHINESE -> "chi_sim"
        TextScript.DEVANAGARI -> "hin"
        TextScript.JAPANESE -> "jpn"
        TextScript.KOREAN -> "kor"
    }

    /**
     * The first folder that holds [language]'s data: the one named by the system property
     * [DATA_PROPERTY], then Tesseract's own TESSDATA_PREFIX, then where each OS's packages of
     * Tesseract put it.
     */
    private fun dataFolder(language: String): File? {
        val candidates = listOfNotNull(
            System.getProperty(DATA_PROPERTY),
            System.getenv("TESSDATA_PREFIX"),
            System.getenv("TESSDATA_PREFIX")?.let { "$it/tessdata" },
            "/usr/share/tesseract-ocr/5/tessdata",
            "/usr/share/tesseract-ocr/4.00/tessdata",
            "/usr/share/tessdata",
            "/opt/homebrew/share/tessdata",
            "/usr/local/share/tessdata",
            "C:\\Program Files\\Tesseract-OCR\\tessdata",
        )
        return candidates.map(::File).firstOrNull { File(it, "$language.traineddata").isFile }
    }
}
