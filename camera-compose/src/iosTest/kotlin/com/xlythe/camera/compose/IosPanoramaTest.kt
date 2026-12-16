@file:OptIn(ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.PanoramaStitcher
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import platform.posix.usleep
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A panorama's iOS side: the stitcher reads the frames AVFoundation hands over, two-plane YUV in
 * pixel buffers, with their colours right, and the platform writes the JPEG upright, with its
 * place. No camera runs in the simulator, so [SimulatedCamera] stands in for the session's video
 * data output, streaming one colour: the panorama of a camera that never turned is its frame.
 */
internal class IosPanoramaTest : PlatformTest() {
    @Test
    fun theStitcherReadsTheFramesAvFoundationHandsOver() {
        val camera = SimulatedCamera(640, 480, front = true, orientation = 1L)
        try {
            usleep(200_000u)
            val stitcher = PanoramaStitcher(null, null)
            var progress: PanoramaProgress? = null
            val started = camera.source.start(FrameOptions(FrameFormat.YUV_420)) { frame ->
                progress = stitcher.add(frame)
            }
            usleep(700_000u)
            started.close()
            assertEquals(0f, assertNotNull(progress).sweep)
            val picture = assertNotNull(stitcher.stitch())
            // Upright for an interface held in portrait: taller than wide.
            assertTrue(picture.height > picture.width, "${picture.width}x${picture.height}")
            val middle = picture.pixels[picture.height / 2 * picture.width + picture.width / 2]
            val (r, g, b) = camera.colour
            assertTrue(
                abs(((middle shr 16) and 0xFF) - r) <= 6 && abs(((middle shr 8) and 0xFF) - g) <= 6 &&
                    abs((middle and 0xFF) - b) <= 6,
                "middle ${middle.toUInt().toString(16)} of $r,$g,$b")
        } finally {
            camera.close()
        }
    }

    @Test
    fun aPanoramaIsWrittenUprightWithItsPlace() = runBlocking {
        val folder = NSTemporaryDirectory().toPath() / "pano-${Random.nextLong().toULong()}"
        FileSystem.SYSTEM.createDirectories(folder)
        try {
            val capture = IosCameraCapture(
                null, { null }, { CaptureView(CaptureOrientation(1, false), null, 90, false) },
                io = MediaIo(temporaryDirectory = folder))
            val pixels = IntArray(300 * 100) { if (it % 300 < 150) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }
            val path = (folder / "pano.jpg").toString()
            capture.writePanorama(
                ArgbPicture(300, 100, pixels), path,
                CaptureLocation.Given(GeoLocation(-33.8568, 151.2153)))
            val image = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() })
            assertEquals(300 to 100, image.width to image.height)
            assertEquals(1, (image.properties[PhotoKeys.orientation] as NSNumber).intValue)
            val gps = assertNotNull(image.properties[PhotoKeys.gps] as? Map<*, *>)
            assertEquals("S", gps[PhotoKeys.latitudeRef])
            val exif = assertNotNull(image.properties[PhotoKeys.exif] as? Map<*, *>)
            assertNotNull(exif[PhotoKeys.dateTimeOriginal])
            assertEquals("red", nearestQuadrant(image.upright[50][20]))
            assertEquals("blue", nearestQuadrant(image.upright[50][280]))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }
}
