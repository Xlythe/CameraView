package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * Reads the text in the camera's frames, with the platform's own recognizer: ML Kit's on
 * Android, Vision's on iOS, Tesseract's on the desktop. Each reads text of one [TextScript], in
 * lines of words, and gives where each is in the frame.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread, and
 * holds the platform's recognizer from the first frame until it's closed:
 *
 * ```
 * if (TextRecognizer.availability(TextScript.LATIN) is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         TextRecognizer(TextScript.LATIN).use { recognizer ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 1280)) { frame ->
 *                 text = recognizer.recognize(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * A script's model is on the device where [availability] says so, and recognition then works
 * offline. Where it's missing, the app adds it: on Android, ML Kit's text recognition for the
 * script; on the desktop, Tesseract's runtime and its data for the script's languages.
 *
 * @param script The script to read. A recognizer reads one, and misreads text in others.
 */
public class TextRecognizer(
    /** The script it reads. */
    public val script: TextScript = TextScript.LATIN,
) : AutoCloseable {
    /** The platform's recognizer. */
    private val gate = EngineGate { platformTextEngine(script) }

    /** What the frame's brightness is read into. */
    private val luma = UprightLuma()

    /**
     * The text in [frame], which has to be inside the analyzer call that received it; none once
     * this is closed. It blocks until the platform's recognizer is done, and the first call also
     * waits for the recognizer to load. In a browser, whose one thread can't wait, it hands the
     * frame to the recognizer and returns what it last read, which may be in an earlier frame:
     * compare [RecognizedText.timestampNanos] with the frame's to tell. Until the recognizer has
     * read its first frame, it reads none, at [Long.MIN_VALUE].
     *
     * @throws IllegalStateException where [script] can't be read here, as [availability] says,
     *     or where another call is reading: a recognizer reads one frame at a time.
     */
    public fun recognize(frame: CameraFrame): RecognizedText = gate.read(RecognizedText.EMPTY, {
        throw IllegalStateException(
            cantRunMessage("$script text recognition", availability(script)))
    }) {
        luma.read(frame)
        val lines = it.read(luma)
        // Where the recognizer reads behind the frames, what it read is in the frame it last read.
        val source = it.foundIn ?: luma
        RecognizedText(lines.mapNotNull { line -> line.inFrame(source) }, source.timestampNanos)
    }

    /**
     * Lets the platform's recognizer go: at once, or as a reading under way on another thread
     * ends, which is asked to end early. Reading afterwards finds nothing.
     */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "TextRecognizer($script)"

    public companion object {
        /**
         * Whether [script] can be read here: [Capability.Supported] where its model is on the
         * device; [Capability.Unsupported] where the OS reads text but not in this script, as
         * Vision on an older iOS may not; or [Capability.Unavailable] for
         * [UnavailableReason.ModelMissing] where the app hasn't added the script's model: on
         * Android, ML Kit's text recognition for it; on the desktop, Tesseract's runtime and
         * its data. It looks only on the device: it never downloads a model.
         */
        public fun availability(script: TextScript): Capability<Unit> =
            platformTextAvailability(script)
    }
}

/** A writing system a [TextRecognizer] reads. */
public enum class TextScript {
    /** The Latin alphabet: English, French, German, Spanish and the other languages it writes. */
    LATIN,

    /** Chinese characters, simplified and traditional. */
    CHINESE,

    /** Devanagari: Hindi, Marathi, Nepali and Sanskrit. */
    DEVANAGARI,

    /** Japanese: kana and kanji. */
    JAPANESE,

    /** Korean: Hangul. */
    KOREAN,
}

/**
 * The text read in a frame: its lines, in the order the platform's recognizer reads them, which
 * is top to bottom for text that's upright.
 *
 * Two are equal where their lines are, whichever frames they're read in.
 */
public class RecognizedText internal constructor(
    /** The lines. */
    public val lines: List<TextLine>,
    /**
     * The [CameraFrame.timestampNanos] of the frame it's read in: the frame handed to
     * [TextRecognizer.recognize], except in a browser, where it may be an earlier one, or
     * [Long.MIN_VALUE] before the first is read. [Long.MIN_VALUE] too for what a closed
     * recognizer reads.
     */
    public val timestampNanos: Long,
) {
    /** All the text: the lines, one after another, a line break between each. */
    public val text: String
        get() = lines.joinToString("\n") { it.text }

    override fun equals(other: Any?): Boolean = other is RecognizedText && other.lines == lines

    override fun hashCode(): Int = lines.hashCode()

    override fun toString(): String = "RecognizedText($lines, in $timestampNanos)"

    internal companion object {
        /** No text, in no frame. */
        val EMPTY = RecognizedText(emptyList(), Long.MIN_VALUE)
    }
}

/**
 * A line of text read in a frame.
 *
 * [corners] are in frame coordinates, as a [ViewfinderScope] maps them onto the viewfinder with
 * `toView`. They're the four corners of the box around the line's ink, clockwise as the scene
 * reads, from the one nearest the top left of the scene, which for upright text is where it
 * starts.
 */
public class TextLine internal constructor(
    /** The line's text, its words a space apart. */
    public val text: String,
    /** Its four corners, in frame coordinates. */
    public val corners: List<Offset>,
    /** How sure the recognizer is of the line, from 0 to 1. */
    public val confidence: Float,
    /** Its words, in reading order. */
    public val words: List<TextWord>,
) {
    /** The smallest rectangle, in frame coordinates, that holds its corners. */
    public val bounds: Rect
        get() = boundsOf(corners)

    override fun equals(other: Any?): Boolean = other is TextLine && other.text == text &&
        other.corners == corners && other.confidence == confidence && other.words == words

    override fun hashCode(): Int =
        ((text.hashCode() * 31 + corners.hashCode()) * 31 + confidence.hashCode()) * 31 +
            words.hashCode()

    override fun toString(): String = "TextLine($text, at $corners)"
}

/**
 * A word read in a frame: a run of characters between spaces. [corners] are as a [TextLine]'s.
 */
public class TextWord internal constructor(
    /** The word. */
    public val text: String,
    /** Its four corners, in frame coordinates. */
    public val corners: List<Offset>,
    /**
     * How sure the recognizer is of the word, from 0 to 1: its line's, where the platform's
     * recognizer rates only lines, as Vision's does.
     */
    public val confidence: Float,
) {
    /** The smallest rectangle, in frame coordinates, that holds its corners. */
    public val bounds: Rect
        get() = boundsOf(corners)

    override fun equals(other: Any?): Boolean = other is TextWord && other.text == text &&
        other.corners == corners && other.confidence == confidence

    override fun hashCode(): Int =
        (text.hashCode() * 31 + corners.hashCode()) * 31 + confidence.hashCode()

    override fun toString(): String = "TextWord($text, at $corners)"
}

/** A line a platform's recognizer read, its corners as fractions of the upright scene. */
internal class FoundLine(
    /** The line's text. */
    val text: String,
    /** Its corners in the upright scene, as fractions of its width and height, in any order. */
    val corners: List<Offset>,
    /** How sure the recognizer is, from 0 to 1. */
    val confidence: Float,
    /** Its words. */
    val words: List<FoundWord>,
)

/** A word a platform's recognizer read, as a [FoundLine]'s. */
internal class FoundWord(
    /** The word. */
    val text: String,
    /** Its corners in the upright scene, as fractions of its width and height, in any order. */
    val corners: List<Offset>,
    /** How sure the recognizer is, from 0 to 1. */
    val confidence: Float,
)

/** Reads text in a [UprightLuma]. */
internal interface TextEngine : FrameEngine {
    /** The lines in [luma], with their words. */
    fun read(luma: UprightLuma): List<FoundLine>
}

/**
 * The language data Tesseract reads the script with, by its name, where Tesseract reads text: on
 * the desktop and in a browser.
 */
internal val TextScript.tesseractLanguage: String
    get() = when (this) {
        TextScript.LATIN -> "eng"
        TextScript.CHINESE -> "chi_sim"
        TextScript.DEVANAGARI -> "hin"
        TextScript.JAPANESE -> "jpn"
        TextScript.KOREAN -> "kor"
    }

/** This platform's recognizer of [script], or null where its model isn't on the device. */
internal expect fun platformTextEngine(script: TextScript): TextEngine?

/** Whether this platform can read [script]. */
internal expect fun platformTextAvailability(script: TextScript): Capability<Unit>

/**
 * The line in the coordinates of [frame], the frame it was read in, its text and its words'
 * trimmed and its spaces single, or null where it has no text.
 */
internal fun FoundLine.inFrame(frame: UprightLuma): TextLine? {
    val words = words.mapNotNull { word ->
        val text = word.text.trim()
        if (text.isEmpty()) null else TextWord(
            text, frame.sceneCornersToFrame(word.corners), word.confidence.coerceIn(0f, 1f))
    }
    val text = text.trim().split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
    if (text.isEmpty()) return null
    return TextLine(
        text, frame.sceneCornersToFrame(corners), confidence.coerceIn(0f, 1f), words)
}

/** Runs of whitespace, which a line's words are told apart by. */
private val WHITESPACE = Regex("\\s+")
