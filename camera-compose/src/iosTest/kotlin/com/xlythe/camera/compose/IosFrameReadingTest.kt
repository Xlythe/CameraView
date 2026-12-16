@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVReturnSuccess
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The reading contract on Vision, in the simulator, which reads barcodes, text and documents as
 * a phone does, without a camera.
 */
class IosFrameReadingTest : FrameReadingContract() {
    override val latinTextAvailable: Boolean =
        TextRecognizer.availability(TextScript.LATIN) is Capability.Supported

    // The simulators the tests run on, iOS 26 and 27, have Vision read every script.
    override val someScriptIsMissing: Boolean = false

    override val platform: String = "ios-simulator"

    // Vision's languages come with the OS: one it lacks, no app can add.
    override val missingScript: Capability<Unit> = Capability.Unsupported

    @Test
    fun aRecordingsTurnedFramesGiveTheSensorsCoordinates() {
        // A recording turns and mirrors a front camera's frames as its preview showed them, in
        // portrait; the codes are still placed in the sensor's frame, as the overlay maps them.
        val scene = ReadingFixtures.barcodes()
        val sensor = ReadingFixtures.frame(scene, 90)
        for (mirrored in listOf(false, true)) {
            val found = readTurned(scene, mirrored)
            val qr = assertNotNull(found.firstOrNull { it.format == BarcodeFormat.QR_CODE }, "$found")
            val wanted = ReadingFixtures.qrCorners.map(sensor::toFrame)
            for (i in wanted.indices) {
                assertTrue(
                    abs(wanted[i].x - qr.corners[i].x) < 0.02f &&
                        abs(wanted[i].y - qr.corners[i].y) < 0.02f,
                    "mirrored $mirrored: ${qr.corners}, not $wanted")
            }
        }
    }

    /**
     * The barcodes found in [scene] handed over as a recording in portrait turns a front
     * camera's frames: upright, and a mirror image where it's [mirrored].
     */
    private fun readTurned(scene: ReadingFixtures.Scene, mirrored: Boolean): List<Barcode> {
        val output = TurnedOutput()
        val frames = IosFrames(
            SerialQueue { it() }, { output }, { true },
            object : InterfaceOrientation {
                override val value = INTERFACE_PORTRAIT

                override fun follow() = AutoCloseable {}
            })
        val found = mutableListOf<Barcode>()
        BarcodeScanner().use { scanner ->
            val started = frames.start(FrameOptions(format = FrameFormat.BGRA_8888)) { frame ->
                assertEquals(0, frame.rotationDegrees)
                found += scanner.scan(frame)
            }
            val pixels = bgraOf(scene, mirrored)
            try {
                assertNotNull(output.listener).onFrame(
                    pixels, 0L, CaptureOrientation(INTERFACE_PORTRAIT, mirrored),
                    FrameDetails.NONE)
            } finally {
                CVPixelBufferRelease(pixels)
                started.close()
            }
        }
        return found
    }

    /** [scene] as a BGRA pixel buffer, mirrored left to right where it's [mirrored]. */
    private fun bgraOf(scene: ReadingFixtures.Scene, mirrored: Boolean): CVPixelBufferRef {
        val width = ReadingFixtures.WIDTH
        val height = ReadingFixtures.HEIGHT
        val pixels = memScoped {
            val out = alloc<CVPixelBufferRefVar>()
            check(CVPixelBufferCreate(kCFAllocatorDefault, width.convert(), height.convert(),
                kCVPixelFormatType_32BGRA, null, out.ptr) == kCVReturnSuccess)
            out.value!!
        }
        CVPixelBufferLockBaseAddress(pixels, 0u)
        try {
            val base = CVPixelBufferGetBaseAddress(pixels)!!.reinterpret<ByteVar>()
            val stride = CVPixelBufferGetBytesPerRow(pixels).toInt()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val sx = if (mirrored) width - 1 - x else x
                    val value = scene.luma[y * width + sx]
                    val at = y * stride + x * 4
                    base[at] = value
                    base[at + 1] = value
                    base[at + 2] = value
                    base[at + 3] = -1
                }
            }
        } finally {
            CVPixelBufferUnlockBaseAddress(pixels, 0u)
        }
        return pixels
    }

    private companion object {
        /** UIInterfaceOrientationPortrait, and AVCaptureVideoOrientationPortrait. */
        const val INTERFACE_PORTRAIT = 1L
    }
}

/** A video data output whose frames the test hands over itself. */
private class TurnedOutput : FrameOutput {
    /** Who takes the frames, once started. */
    var listener: FrameListener? = null

    override fun start(pixelFormat: UInt, listener: FrameListener): Boolean {
        this.listener = listener
        return true
    }

    override fun stop() {
        listener = null
    }
}
