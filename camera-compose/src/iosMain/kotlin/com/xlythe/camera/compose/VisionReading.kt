@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreGraphics.CGPoint
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddressOfPlane
import platform.CoreVideo.CVPixelBufferGetBytesPerRowOfPlane
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.Foundation.NSError
import platform.Foundation.NSMakeRange
import platform.Foundation.NSProcessInfo
import platform.posix.memcpy
import platform.posix.memset
import platform.Vision.VNBarcodeObservation
import platform.Vision.VNBarcodeSymbologyAztec
import platform.Vision.VNBarcodeSymbologyCodabar
import platform.Vision.VNBarcodeSymbologyCode128
import platform.Vision.VNBarcodeSymbologyCode39
import platform.Vision.VNBarcodeSymbologyCode39Checksum
import platform.Vision.VNBarcodeSymbologyCode39FullASCII
import platform.Vision.VNBarcodeSymbologyCode39FullASCIIChecksum
import platform.Vision.VNBarcodeSymbologyCode93
import platform.Vision.VNBarcodeSymbologyCode93i
import platform.Vision.VNBarcodeSymbologyDataMatrix
import platform.Vision.VNBarcodeSymbologyEAN13
import platform.Vision.VNBarcodeSymbologyEAN8
import platform.Vision.VNBarcodeSymbologyI2of5
import platform.Vision.VNBarcodeSymbologyI2of5Checksum
import platform.Vision.VNBarcodeSymbologyITF14
import platform.Vision.VNBarcodeSymbologyPDF417
import platform.Vision.VNBarcodeSymbologyQR
import platform.Vision.VNBarcodeSymbologyUPCE
import platform.Vision.VNDetectBarcodesRequest
import platform.Vision.VNDetectBarcodesRequestRevision2
import platform.Vision.VNDetectRectanglesRequest
import platform.Vision.VNImageBasedRequest
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation
import platform.Vision.VNRectangleObservation
import platform.Vision.VNRequest
import platform.Vision.VNRequestTextRecognitionLevelAccurate
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// iOS's detectors: Vision's barcode, text and document requests, which run on the device and
// need nothing an app adds.

internal actual fun platformBarcodeEngine(formats: Set<BarcodeFormat>): BarcodeEngine? =
    VisionBarcodes(formats)

internal actual fun platformBarcodeAvailability(): Capability<Unit> = Capability.Supported(Unit)

internal actual fun platformTextEngine(script: TextScript): TextEngine? =
    if (readsScript(script)) VisionText(script) else null

// Vision's languages come with the OS, so one it lacks is one no app can add.
internal actual fun platformTextAvailability(script: TextScript): Capability<Unit> =
    if (readsScript(script)) Capability.Supported(Unit) else Capability.Unsupported

internal actual fun platformDocumentEngine(): DocumentEngine? = VisionDocuments()

internal actual fun platformDocumentAvailability(): Capability<Unit> = Capability.Supported(Unit)

/** Whether this OS's Vision reads [script]. */
private fun readsScript(script: TextScript): Boolean {
    val supported = VNRecognizeTextRequest().apply {
        recognitionLevel = VNRequestTextRecognitionLevelAccurate
    }.supportedRecognitionLanguagesAndReturnError(null).orEmpty()
    return visionLanguages(script).first() in supported
}

/** The languages Vision reads [script] in, the one that decides whether it can first. */
internal fun visionLanguages(script: TextScript): List<String> = when (script) {
    TextScript.LATIN -> listOf("en-US", "fr-FR", "it-IT", "de-DE", "es-ES", "pt-BR")
    TextScript.CHINESE -> listOf("zh-Hans", "zh-Hant")
    TextScript.DEVANAGARI -> listOf("hi-IN")
    TextScript.JAPANESE -> listOf("ja-JP")
    TextScript.KOREAN -> listOf("ko-KR")
}

/**
 * What every Vision detector shares: the frame's brightness in a pixel buffer Vision reads, as
 * a camera's full-range YUV with grey chroma, kept from frame to frame, and the request under
 * way, which [cancel] cancels.
 */
internal abstract class VisionEngine : FrameEngine {
    /** The pixel buffer, once made, and its size. */
    private var pixels: CVPixelBufferRef? = null
    private var pixelsWidth = 0
    private var pixelsHeight = 0

    /** The request under way, for [cancel]. */
    private val running = AtomicReference<VNRequest?>(null)

    /** Runs [request] on [luma], and returns its results, or none where Vision fails it. */
    protected fun perform(request: VNImageBasedRequest, luma: UprightLuma): List<*> {
        val buffer = fill(luma)
        val handler = VNImageRequestHandler(cVPixelBuffer = buffer, options = emptyMap<Any?, Any?>())
        running.store(request)
        try {
            val done = memScoped {
                val error = alloc<ObjCObjectVar<NSError?>>()
                handler.performRequests(listOf(request), error.ptr)
            }
            return if (done) request.results.orEmpty() else emptyList<Any>()
        } finally {
            running.store(null)
        }
    }

    override fun cancel() {
        running.load()?.cancel()
    }

    override fun close() {
        pixels?.let { CVPixelBufferRelease(it) }
        pixels = null
    }

    /** [luma] in the pixel buffer, which is made again where the size changed. */
    private fun fill(luma: UprightLuma): CVPixelBufferRef {
        val width = luma.width
        val height = luma.height
        var buffer = pixels
        if (buffer == null || width != pixelsWidth || height != pixelsHeight) {
            buffer?.let { CVPixelBufferRelease(it) }
            buffer = memScoped {
                val out = alloc<CVPixelBufferRefVar>()
                check(CVPixelBufferCreate(kCFAllocatorDefault, width.convert(), height.convert(),
                    kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, null, out.ptr) == 0) {
                    "No pixel buffer for Vision"
                }
                out.value!!
            }
            pixels = buffer
            pixelsWidth = width
            pixelsHeight = height
        }
        CVPixelBufferLockBaseAddress(buffer, 0u)
        try {
            val lumaBase = CVPixelBufferGetBaseAddressOfPlane(buffer, 0u)!!.reinterpret<
                kotlinx.cinterop.ByteVar>()
            val lumaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0u).toInt()
            luma.bytes.usePinned { pinned ->
                for (y in 0 until height) {
                    memcpy(lumaBase + y * lumaStride, pinned.addressOf(y * width), width.convert())
                }
            }
            val chroma = CVPixelBufferGetBaseAddressOfPlane(buffer, 1u)!!
            val chromaStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1u).toInt()
            memset(chroma, 128, (chromaStride * ((height + 1) / 2)).convert())
        } finally {
            CVPixelBufferUnlockBaseAddress(buffer, 0u)
        }
        return buffer
    }

    protected companion object {
        /**
         * A rectangle observation's corners, as fractions of the frame from its top left: Vision
         * gives them from the bottom left.
         */
        fun VNRectangleObservation.corners(): List<Offset> =
            listOf(topLeft, topRight, bottomRight, bottomLeft).map { it.fromTop() }

        /** A Vision point, from the bottom left, as a fraction of the frame from its top left. */
        fun CValue<CGPoint>.fromTop(): Offset =
            useContents { Offset(x.toFloat(), 1f - y.toFloat()) }
    }
}

/** Reads barcodes with Vision. */
internal class VisionBarcodes(
    /** The formats to look for. */
    private val formats: Set<BarcodeFormat>,
) : VisionEngine(), BarcodeEngine {
    /** Vision's symbologies for [formats]. */
    private val symbologies = formats.flatMap { it.symbologies }.distinct()

    override fun scan(luma: UprightLuma): List<FoundBarcode> {
        val request = VNDetectBarcodesRequest().apply {
            symbologies = this@VisionBarcodes.symbologies
            if (inSimulator) revision = VNDetectBarcodesRequestRevision2
        }
        return perform(request, luma).filterIsInstance<VNBarcodeObservation>().mapNotNull {
            val value = it.payloadStringValue ?: return@mapNotNull null
            val format = formatOf(it.symbology) ?: return@mapNotNull null
            FoundBarcode(format, value, it.corners())
        }
    }

    private companion object {
        /**
         * Whether this runs in the simulator, which has none of the learnt models Vision's newer
         * barcode revisions read by, so finds nothing with them: there it reads with revision
         * 2, the last that finds codes by their bars.
         */
        val inSimulator: Boolean =
            NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] != null

        /** Vision's symbologies for the format: UPC-A is read as the EAN-13 it is. */
        val BarcodeFormat.symbologies: List<String?>
            get() = when (this) {
                BarcodeFormat.AZTEC -> listOf(VNBarcodeSymbologyAztec)
                BarcodeFormat.CODABAR -> listOf(VNBarcodeSymbologyCodabar)
                BarcodeFormat.CODE_39 -> listOf(
                    VNBarcodeSymbologyCode39, VNBarcodeSymbologyCode39Checksum,
                    VNBarcodeSymbologyCode39FullASCII, VNBarcodeSymbologyCode39FullASCIIChecksum)
                BarcodeFormat.CODE_93 -> listOf(VNBarcodeSymbologyCode93, VNBarcodeSymbologyCode93i)
                BarcodeFormat.CODE_128 -> listOf(VNBarcodeSymbologyCode128)
                BarcodeFormat.DATA_MATRIX -> listOf(VNBarcodeSymbologyDataMatrix)
                BarcodeFormat.EAN_8 -> listOf(VNBarcodeSymbologyEAN8)
                BarcodeFormat.EAN_13, BarcodeFormat.UPC_A -> listOf(VNBarcodeSymbologyEAN13)
                BarcodeFormat.ITF -> listOf(
                    VNBarcodeSymbologyI2of5, VNBarcodeSymbologyI2of5Checksum,
                    VNBarcodeSymbologyITF14)
                BarcodeFormat.PDF_417 -> listOf(VNBarcodeSymbologyPDF417)
                BarcodeFormat.QR_CODE -> listOf(VNBarcodeSymbologyQR)
                BarcodeFormat.UPC_E -> listOf(VNBarcodeSymbologyUPCE)
            }

        /** The format a Vision symbology is, or null for one we don't read. */
        fun formatOf(symbology: String?): BarcodeFormat? = BarcodeFormat.entries.firstOrNull {
            it != BarcodeFormat.UPC_A && symbology in it.symbologies
        }
    }
}

/** Reads text with Vision, in [script]'s languages, as accurately as it reads. */
internal class VisionText(
    /** The script to read. */
    private val script: TextScript,
) : VisionEngine(), TextEngine {
    override fun read(luma: UprightLuma): List<FoundLine> {
        val request = VNRecognizeTextRequest().apply {
            recognitionLevel = VNRequestTextRecognitionLevelAccurate
            recognitionLanguages = visionLanguages(script)
            // Text as it's written, as the other platforms read it, rather than as a dictionary
            // would have it.
            usesLanguageCorrection = false
        }
        return perform(request, luma).filterIsInstance<VNRecognizedTextObservation>().mapNotNull {
            val candidate = it.topCandidates(1u).firstOrNull() as? VNRecognizedText
                ?: return@mapNotNull null
            FoundLine(candidate.string, it.corners(), candidate.confidence, words(candidate))
        }
    }

    /** The line's words, each boxed where Vision says it is; rated as the line, as Vision rates. */
    private fun words(line: VNRecognizedText): List<FoundWord> {
        val text = line.string
        return WORD.findAll(text).mapNotNull { match ->
            val box = line.boundingBoxForRange(
                NSMakeRange(match.range.first.convert(), match.value.length.convert()), null)
                ?: return@mapNotNull null
            FoundWord(match.value, box.corners(), line.confidence)
        }.toList()
    }

    private companion object {
        /** A word: a run of anything but spaces. */
        val WORD = Regex("\\S+")
    }
}

/**
 * Finds documents with Vision's rectangle detection, which finds a page, a card or a receipt by
 * its edges, as camera-view's finder does on Android, on every iOS version and in the simulator.
 * Vision's document segmentation finds pages by what it learnt they look like, which the
 * simulator can't run, so it isn't used.
 */
internal class VisionDocuments : VisionEngine(), DocumentEngine {
    override fun find(luma: UprightLuma): FoundDocument? {
        val request = VNDetectRectanglesRequest().apply {
            maximumObservations = 1u
            minimumAspectRatio = MIN_ASPECT
            minimumSize = MIN_SIZE
        }
        val found = perform(request, luma).filterIsInstance<VNRectangleObservation>()
            .maxByOrNull { it.confidence } ?: return null
        return FoundDocument(found.corners(), found.confidence)
    }

    private companion object {
        /** The thinnest document looked for, a long receipt: its short side over its long one. */
        const val MIN_ASPECT = 0.1f

        /** The smallest document looked for: its long side over the frame's short one. */
        const val MIN_SIZE = 0.2f
    }
}
