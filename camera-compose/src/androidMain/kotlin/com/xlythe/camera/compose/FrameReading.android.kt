package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.FrameReaders
import com.xlythe.view.camera.text.TextRecognizer as CameraViewText

// Android's detectors: the ML Kit barcode scanner and text recognizer camera-view's own scanners
// run, optional as they are there, and camera-view's document finder.

internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    if (FrameReaders.hasBarcodeScanner()) MlKitBarcodes(formats) else null

internal actual fun platformBarcodeAvailability(): Capability<Unit> =
    if (FrameReaders.hasBarcodeScanner()) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

internal actual fun platformTextEngine(script: TextScript): TextEngine? =
    if (FrameReaders.hasTextModel(script.mlKit)) MlKitText(script) else null

internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    if (FrameReaders.hasTextModel(script.mlKit)) Capability.Supported(Unit)
    else Capability.Unavailable(UnavailableReason.ModelMissing)

internal actual fun platformDocumentEngine(): DocumentEngine? = CameraViewDocuments()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)

/** camera-view's script for [this]. */
private val TextScript.mlKit: Int
    get() = when (this) {
        TextScript.LATIN -> CameraViewText.SCRIPT_LATIN
        TextScript.CHINESE -> CameraViewText.SCRIPT_CHINESE
        TextScript.DEVANAGARI -> CameraViewText.SCRIPT_DEVANAGARI
        TextScript.JAPANESE -> CameraViewText.SCRIPT_JAPANESE
        TextScript.KOREAN -> CameraViewText.SCRIPT_KOREAN
    }

/** Corners in [luma]'s pixels, x then y, as fractions of it. */
private fun fractions(corners: FloatArray, luma: UprightLuma): List<Offset> =
    List(corners.size / 2) {
        Offset(corners[2 * it] / luma.width, corners[2 * it + 1] / luma.height)
    }

/** Reads barcodes with ML Kit. */
internal class MlKitBarcodes(formats: Set<BarcodeFormat>) : BarcodeEngine {
    /** The scanner. */
    private val scanner = FrameReaders.Barcodes(mlKitFormats(formats))

    override fun scan(luma: UprightLuma): List<FoundBarcode> =
        scanner.scan(luma.bytes, luma.width, luma.height).mapNotNull { code ->
            val format = formatOf(code.format) ?: return@mapNotNull null
            FoundBarcode(format, code.value, fractions(code.corners, luma))
        }

    override fun close() {
        scanner.close()
    }

    private companion object {
        /** ML Kit's format for [this]. */
        @get:Barcode.Format
        val BarcodeFormat.mlKit: Int
            get() = when (this) {
                BarcodeFormat.AZTEC -> Barcode.Format.AZTEC
                BarcodeFormat.CODABAR -> Barcode.Format.CODABAR
                BarcodeFormat.CODE_39 -> Barcode.Format.CODE_39
                BarcodeFormat.CODE_93 -> Barcode.Format.CODE_93
                BarcodeFormat.CODE_128 -> Barcode.Format.CODE_128
                BarcodeFormat.DATA_MATRIX -> Barcode.Format.DATA_MATRIX
                BarcodeFormat.EAN_8 -> Barcode.Format.EAN_8
                BarcodeFormat.EAN_13 -> Barcode.Format.EAN_13
                BarcodeFormat.ITF -> Barcode.Format.ITF
                BarcodeFormat.PDF_417 -> Barcode.Format.PDF417
                BarcodeFormat.QR_CODE -> Barcode.Format.QR_CODE
                BarcodeFormat.UPC_A -> Barcode.Format.UPC_A
                BarcodeFormat.UPC_E -> Barcode.Format.UPC_E
            }

        /** ML Kit's formats for [formats], one each. */
        @Barcode.Format
        fun mlKitFormats(formats: Set<BarcodeFormat>): IntArray {
            val mlKit = formats.map { it.mlKit }.distinct()
            return IntArray(mlKit.size) { mlKit[it] }
        }

        /** The format ML Kit's [format] is, or null for one we don't read. */
        fun formatOf(format: Int): BarcodeFormat? =
            BarcodeFormat.entries.firstOrNull { it.mlKit == format }
    }
}

/** Reads text with ML Kit, as camera-view's text scanner does. */
internal class MlKitText(script: TextScript) : TextEngine {
    /** The recognizer. */
    private val text = FrameReaders.Text(script.mlKit)

    override fun read(luma: UprightLuma): List<FoundLine> =
        text.read(luma.bytes, luma.width, luma.height).map { line ->
            FoundLine(
                line.text, fractions(line.cornerPoints, luma), line.confidence,
                line.words.map { FoundWord(it.text, fractions(it.cornerPoints, luma), it.confidence) })
        }

    override fun close() {
        text.close()
    }
}

/** Finds documents with camera-view's document finder. */
internal class CameraViewDocuments : DocumentEngine {
    /** The finder. */
    private val documents = FrameReaders.Documents()

    override fun find(luma: UprightLuma): FoundDocument? =
        documents.find(luma.bytes, luma.width, luma.height)?.let {
            FoundDocument(fractions(it.corners, luma), it.confidence)
        }

    override fun close() {}
}
