package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * Finds barcodes in the camera's frames, with the platform's own scanner: ML Kit's on Android,
 * Vision's on iOS, ZXing's on the desktop. All three read the same formats and give the same
 * results for the same code, so an app scans alike everywhere.
 *
 * It reads a frame from inside [CameraSession.analyzeFrames]'s analyzer, on that thread, and
 * holds the platform's scanner from the first frame until it's closed:
 *
 * ```
 * if (BarcodeScanner.availability is Capability.Supported) {
 *     LaunchedEffect(session) {
 *         BarcodeScanner(setOf(BarcodeFormat.QR_CODE)).use { scanner ->
 *             session.analyzeFrames(FrameOptions(maxDimension = 1280)) { frame ->
 *                 barcodes = scanner.scan(frame)
 *             }
 *         }
 *     }
 * }
 * ```
 *
 * Scanning works offline: every platform's scanner and its model are on the device, where
 * [availability] says so.
 *
 * @param formats The formats to look for. Fewer formats scan faster and find fewer false codes.
 */
public class BarcodeScanner(
    formats: Set<BarcodeFormat> = BarcodeFormat.entries.toSet(),
) : AutoCloseable {
    /** The formats it looks for. */
    public val formats: Set<BarcodeFormat> = formats.toSet()

    init {
        require(formats.isNotEmpty()) { "A scanner looks for at least one format" }
    }

    /**
     * The platform's scanner, which looks for [scanned]: UPC-A wherever EAN-13 is asked for, as
     * some platforms read one as the other.
     */
    private val gate = EngineGate { platformBarcodeEngine(scanned(this.formats)) }

    /** What the frame's brightness is read into. */
    private val luma = UprightLuma()

    /**
     * The barcodes in [frame], which has to be inside the analyzer call that received it; none
     * once this is closed. It blocks until the platform's scanner is done, and the first call
     * also waits for the scanner to load. In a browser, whose one thread can't wait, it hands the
     * frame to the scanner and returns what it last found, which may be in an earlier frame:
     * compare each [Barcode.timestampNanos] with the frame's to tell. Until the scanner has read
     * its first frame, it finds none.
     *
     * @throws IllegalStateException where the scanner can't run here, as [availability] says,
     *     or where another call is scanning: a scanner reads one frame at a time.
     */
    public fun scan(frame: CameraFrame): List<Barcode> = gate.read(emptyList(), {
        throw IllegalStateException(cantRunMessage("Barcode scanning", availability))
    }) {
        luma.read(frame)
        val found = it.scan(luma)
        // Where the scanner reads behind the frames, what it found is in the frame it last read.
        val source = it.foundIn ?: luma
        found.map { code -> BarcodeBars.measured(code, source) }.withoutRepeats()
            .mapNotNull { code -> code.asRequested(formats, source) }
    }

    /**
     * Lets the platform's scanner go: at once, or as a scan under way on another thread ends,
     * which is asked to end early. Scanning afterwards finds nothing.
     */
    override fun close() {
        gate.close()
    }

    override fun toString(): String = "BarcodeScanner($formats)"

    public companion object {
        /**
         * Whether barcodes can be scanned here: [Capability.Supported] where they can, or
         * [Capability.Unavailable] for [UnavailableReason.ModelMissing] where the app hasn't
         * added the scanner: an Android app built without ML Kit's barcode scanning, or a page in
         * a browser without a `BarcodeDetector` where the app hasn't added one.
         */
        public val availability: Capability<Unit>
            get() = platformBarcodeAvailability()
    }
}

/** A barcode's symbology. */
public enum class BarcodeFormat {
    /** Aztec, a square 2D code around a bull's-eye. */
    AZTEC,

    /** Codabar, a 1D code of digits and a few symbols, used by libraries and blood banks. */
    CODABAR,

    /** Code 39, a 1D code of capitals, digits and a few symbols. */
    CODE_39,

    /** Code 93, a denser 1D successor to Code 39. */
    CODE_93,

    /** Code 128, a dense 1D code of all ASCII, as on shipping labels. */
    CODE_128,

    /** Data Matrix, a square or oblong 2D code of small parts. */
    DATA_MATRIX,

    /** EAN-8, an 8-digit retail 1D code. */
    EAN_8,

    /** EAN-13, the 13-digit retail 1D code. */
    EAN_13,

    /** ITF, Interleaved 2 of 5, a 1D code of digit pairs, as on cartons. */
    ITF,

    /** PDF417, a stacked 2D code, as on boarding passes and ID cards. */
    PDF_417,

    /** QR Code. */
    QR_CODE,

    /** UPC-A, the 12-digit retail 1D code of North America: an EAN-13 starting with 0. */
    UPC_A,

    /** UPC-E, the 8-digit short form of UPC-A. */
    UPC_E,
}

/**
 * A barcode found in a frame.
 *
 * [corners] are in frame coordinates, as a [ViewfinderScope] maps them onto the viewfinder with
 * `toView`: from (0, 0) at the top left of the camera's frame, before it's turned upright or
 * mirrored, to (1, 1) at its bottom right. They're the code's four corners, clockwise as the
 * scene reads, from the one nearest the top left of the scene: the same on every platform, so
 * an overlay draws the same outline. Where a platform's scanner finds only the line across a 1D
 * code, the corners are of the bars' height it reads above and below it.
 *
 * Two barcodes are equal where their format, value and corners are, whichever frames they're in.
 */
public class Barcode internal constructor(
    /** The symbology. */
    public val format: BarcodeFormat,
    /** What the code says, as text. */
    public val value: String,
    /** Its four corners, in frame coordinates. */
    public val corners: List<Offset>,
    /**
     * The [CameraFrame.timestampNanos] of the frame it's found in: the frame handed to
     * [BarcodeScanner.scan], except in a browser, where it may be an earlier one.
     */
    public val timestampNanos: Long,
) {
    /** The smallest rectangle, in frame coordinates, that holds its corners. */
    public val bounds: Rect
        get() = boundsOf(corners)

    override fun equals(other: Any?): Boolean = other is Barcode && other.format == format &&
        other.value == value && other.corners == corners

    override fun hashCode(): Int = (format.hashCode() * 31 + value.hashCode()) * 31 +
        corners.hashCode()

    override fun toString(): String = "Barcode($format, $value, at $corners, in $timestampNanos)"
}

/** A barcode a platform's scanner found, with its corners as fractions of the upright scene. */
internal class FoundBarcode(
    /** The symbology, as the platform read it. */
    val format: BarcodeFormat,
    /** What the code says. */
    val value: String,
    /** Its corners in the upright scene, as fractions of its width and height, in any order. */
    val corners: List<Offset>,
)

/** Reads barcodes in a [UprightLuma]. */
internal interface BarcodeEngine : FrameEngine {
    /** The barcodes in [luma]. */
    fun scan(luma: UprightLuma): List<FoundBarcode>
}

/** This platform's barcode scanner, which looks for [formats], or null where it has none. */
internal expect fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine?

/** Whether this platform has a barcode scanner. */
internal expect fun platformBarcodeAvailability(): Capability<Unit>

/**
 * [this] with each code once: a scanner that reads a code along several lines may find it more
 * than once, and the same value in overlapping places is one code, kept where it's largest.
 */
internal fun List<FoundBarcode>.withoutRepeats(): List<FoundBarcode> {
    val kept = mutableListOf<FoundBarcode>()
    for (found in sortedByDescending { boundsOf(it.corners).let { box -> box.width * box.height } }) {
        val bounds = boundsOf(found.corners)
        val repeat = kept.any {
            it.format == found.format && it.value == found.value &&
                boundsOf(it.corners).overlaps(bounds)
        }
        if (!repeat) kept += found
    }
    return kept
}

/** What a platform's scanner looks for, to find [formats]. */
internal fun scanned(formats: Set<BarcodeFormat>): Set<BarcodeFormat> =
    if (BarcodeFormat.UPC_A in formats) formats + BarcodeFormat.EAN_13 else formats

/**
 * The barcode as an app that asked for [formats] gets it, in the coordinates of [frame], the
 * frame it was found in, or null where it's of a format not asked for.
 *
 * Platforms disagree on UPC-A, which is an EAN-13 starting with 0: some read it as UPC-A's 12
 * digits, others as EAN-13's 13. Each comes out as UPC-A where UPC-A was asked for, and as
 * EAN-13 where only EAN-13 was, so the same code reads the same everywhere.
 */
internal fun FoundBarcode.asRequested(formats: Set<BarcodeFormat>, frame: UprightLuma): Barcode? {
    var format = format
    var value = value
    if (format == BarcodeFormat.EAN_13 && value.length == 13 && value[0] == '0' &&
        BarcodeFormat.UPC_A in formats) {
        format = BarcodeFormat.UPC_A
        value = value.substring(1)
    } else if (format == BarcodeFormat.UPC_A && BarcodeFormat.UPC_A !in formats &&
        BarcodeFormat.EAN_13 in formats) {
        format = BarcodeFormat.EAN_13
        value = "0$value"
    }
    if (format !in formats) return null
    return Barcode(format, value, frame.sceneCornersToFrame(corners), frame.timestampNanos)
}
