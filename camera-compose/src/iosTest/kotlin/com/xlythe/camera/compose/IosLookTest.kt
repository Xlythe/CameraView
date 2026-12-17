@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVAssetReader
import platform.AVFoundation.AVAssetReaderTrackOutput
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.AVURLAssetOverrideMIMETypeKey
import platform.AVFoundation.tracksWithMediaType
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreGraphics.CGImageRelease
import platform.CoreMedia.CMSampleBufferGetDuration
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How Core Image draws a look on iOS: to the shared table's level, give or take the GPU's
 * reading between samples; turned and mirrored as the preview is; into a recording's frame
 * without changing its size, format or timing; and into a picture without losing its metadata.
 */
class IosLookTest {
    @Test
    fun coreImageGradesEachColourAsTheSharedTableDoes() {
        if (!drawsHere("coreImage")) return
        for (look in LOOKS) {
            val drawn = assertNotNull(CoreImageEffects.of(look))
            val table = assertNotNull(LookTable.of(look))
            SampleBuffer.adopt(syntheticVideoBuffer(SIDE * SIDE, SIDE, 0L, FRAME) { x, y -> spectrum(x, y) }).use { frame ->
                val source = assertNotNull(CMSampleBufferGetImageBuffer(frame.ref))
                val graded = assertNotNull(drawn.drawnPixels(source, null, PixelPool()))
                try {
                    val pixels = pixelsOf(graded)
                    val out = FloatArray(3)
                    var worst = 0
                    for (y in 0 until SIDE) for (x in 0 until SIDE * SIDE) {
                        val rgb = spectrum(x, y)
                        table.apply(
                            (rgb shr 16 and 0xFF) / 255f, (rgb shr 8 and 0xFF) / 255f, (rgb and 0xFF) / 255f, out)
                        val pixel = pixels.argb[y * pixels.width + x]
                        val got = intArrayOf(pixel shr 16 and 0xFF, pixel shr 8 and 0xFF, pixel and 0xFF)
                        for (channel in 0 until 3) {
                            worst = maxOf(worst, abs(got[channel] - (out[channel] * 255f).roundToInt()))
                        }
                    }
                    println("look-ios coreImage look=$look worstLevels=$worst")
                    assertTrue(worst <= TABLE_LEVELS, "$look: every colour within $TABLE_LEVELS levels, not $worst")
                } finally {
                    CVPixelBufferRelease(graded)
                }
            }
        }
    }

    /**
     * A second camera's frame goes over the look, as it is, into the inset's bounds of what the
     * viewfinder shows, in the preview and in a recording's frame alike: a look that paints the
     * frame red leaves the blue inset blue, at the lower right quarter, and nowhere else.
     */
    @Test
    fun anInsetGoesOverTheLookWhereTheViewfinderShowsIt() {
        if (!drawsHere("inset")) return
        val red = Look(ColorMatrix(floatArrayOf(
            0f, 0f, 0f, 0f, 255f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )))
        val inset = IosInsetPictures(Rect(0.5f, 0.5f, 1f, 1f), front = false, orientation = standing(INTERFACE_LANDSCAPE_HOME_RIGHT))
        SampleBuffer.adopt(syntheticVideoBuffer(40, 30, 0, FRAME) { _, _ -> 0x0000FF }).use { second ->
            inset.offer(assertNotNull(CMSampleBufferGetImageBuffer(second.ref)))
            val drawn = assertNotNull(CoreImageEffects.of(red)).withInset(inset)
            SampleBuffer.adopt(syntheticVideoBuffer(64, 48, 0, FRAME) { x, y -> quadrantColour(x, y, 64, 48) }).use { frame ->
                val source = assertNotNull(CMSampleBufferGetImageBuffer(frame.ref))
                val pool = PixelPool()
                for ((what, output) in listOf(
                    "preview" to drawn.drawnShown(source, 0, false, null, pool),
                    "recording" to drawn.drawnPixels(source, null, pool),
                )) {
                    val buffer = assertNotNull(output, what)
                    try {
                        val pixels = pixelsOf(buffer)
                        fun at(x: Int, y: Int) = pixels.argb[y * pixels.width + x] and 0xFFFFFF
                        for ((x, y) in listOf(34 to 26, 56 to 40, 62 to 46)) {
                            assertTrue(isBlue(at(x, y)), "$what inset at $x,$y: ${at(x, y).toString(16)}")
                        }
                        for ((x, y) in listOf(2 to 2, 29 to 40, 56 to 21, 30 to 22)) {
                            assertTrue(isRed(at(x, y)), "$what look at $x,$y: ${at(x, y).toString(16)}")
                        }
                    } finally {
                        CVPixelBufferRelease(buffer)
                    }
                }
            }
        }
    }

    /**
     * In each of the four ways the interface stands, the inset shows the second camera as its own
     * preview would, back or front: turned upright and, for the front camera, mirrored. Drawn to
     * fill a frame of its upright shape, its corners are the second camera's preview's.
     */
    @Test
    fun anInsetIsUprightInEachOrientationAsItsOwnPreviewWouldBe() {
        if (!drawsHere("inset orientation")) return
        for (orientation in listOf(
            INTERFACE_PORTRAIT, INTERFACE_PORTRAIT_UPSIDE_DOWN,
            INTERFACE_LANDSCAPE_HOME_RIGHT, INTERFACE_LANDSCAPE_HOME_LEFT,
        )) {
            for (front in listOf(false, true)) {
                val turn = iosFrameTurn(orientation, front)
                val (width, height) = if (turn % 180 == 0) 64 to 48 else 48 to 64
                val inset = IosInsetPictures(Rect(0f, 0f, 1f, 1f), front, standing(orientation))
                SampleBuffer.adopt(syntheticVideoBuffer(64, 48, 0, FRAME) { x, y -> quadrantColour(x, y, 64, 48) }).use { second ->
                    val secondFrame = assertNotNull(CMSampleBufferGetImageBuffer(second.ref))
                    inset.offer(secondFrame)
                    val pool = PixelPool()
                    val own = assertNotNull(CoreImageEffects.none().drawnShown(secondFrame, turn, front, null, pool))
                    SampleBuffer.adopt(syntheticVideoBuffer(width, height, 0, FRAME) { _, _ -> 0x808080 }).use { open ->
                        val openFrame = assertNotNull(CMSampleBufferGetImageBuffer(open.ref))
                        val drawn = assertNotNull(
                            CoreImageEffects.none().withInset(inset).drawnShown(openFrame, 0, false, null, pool))
                        try {
                            assertEquals(cornersOf(own), cornersOf(drawn), "orientation $orientation, front $front")
                        } finally {
                            CVPixelBufferRelease(drawn)
                            CVPixelBufferRelease(own)
                        }
                    }
                }
            }
        }
    }

    /** The colours at [buffer]'s corners, as [corners] names them. */
    private fun cornersOf(buffer: CVPixelBufferRef): List<String> {
        val pixels = pixelsOf(buffer)
        return corners(Array(pixels.height) { y -> IntArray(pixels.width) { x -> pixels.argb[y * pixels.width + x] and 0xFFFFFF } })
    }

    /** An interface that stands in [orientation], a UIInterfaceOrientation, and never turns. */
    private fun standing(orientation: Long) = object : InterfaceOrientation {
        override val value: Long = orientation

        override fun follow() = AutoCloseable {}
    }

    /** Whether [rgb] is all but pure blue. */
    private fun isBlue(rgb: Int) = rgb shr 16 and 0xFF < 40 && rgb shr 8 and 0xFF < 40 && rgb and 0xFF > 215

    /** Whether [rgb] is all but pure red. */
    private fun isRed(rgb: Int) = rgb shr 16 and 0xFF > 215 && rgb shr 8 and 0xFF < 40 && rgb and 0xFF < 40

    @Test
    fun aShownFrameIsTurnedAndThenMirroredAsThePreviewIs() {
        if (!drawsHere("shown")) return
        val drawn = assertNotNull(CoreImageEffects.of(Look(ColorMatrix().apply { setToScale(0.98f, 0.98f, 0.98f, 1f) })))
        // Red, green, blue and white from the top left clockwise, read as corners top left, top
        // right, bottom left and bottom right.
        val expected = mapOf(
            (0 to false) to listOf("red", "green", "white", "blue"),
            (90 to false) to listOf("white", "red", "blue", "green"),
            (180 to false) to listOf("blue", "white", "green", "red"),
            (270 to false) to listOf("green", "blue", "red", "white"),
            (0 to true) to listOf("green", "red", "blue", "white"),
            (90 to true) to listOf("red", "white", "green", "blue"),
            (180 to true) to listOf("white", "blue", "red", "green"),
            (270 to true) to listOf("blue", "green", "white", "red"),
        )
        SampleBuffer.adopt(syntheticVideoBuffer(64, 48, 0, FRAME) { x, y -> quadrantColour(x, y, 64, 48) }).use { frame ->
            val source = assertNotNull(CMSampleBufferGetImageBuffer(frame.ref))
            for ((placement, corners) in expected) {
                val (turn, mirror) = placement
                val shown = assertNotNull(drawn.drawnShown(source, turn, mirror, null, PixelPool()))
                try {
                    val pixels = pixelsOf(shown)
                    val (width, height) = if (turn % 180 == 0) 64 to 48 else 48 to 64
                    assertEquals(width to height, pixels.width to pixels.height, "$placement's size")
                    val rows = Array(pixels.height) { y -> IntArray(pixels.width) { x -> pixels.argb[y * pixels.width + x] and 0xFFFFFF } }
                    assertEquals(corners, corners(rows), "turned $turn, mirrored $mirror")
                } finally {
                    CVPixelBufferRelease(shown)
                }
            }
        }
    }

    @Test
    fun aGradedFrameKeepsItsSizeFormatAndTiming() {
        if (!drawsHere("frame")) return
        val drawn = assertNotNull(CoreImageEffects.of(LOOKS.first()))
        val frames = listOf(
            syntheticVideoBuffer(64, 48, 1_234_567_890L, FRAME) { x, y -> spectrum(x, y) },
            synthetic420Buffer(64, 48, 1_234_567_890L, FRAME) { _, _ -> Triple(120, 100, 160) },
        )
        for (made in frames) {
            SampleBuffer.adopt(made).use { frame ->
                val graded = assertNotNull(frame.drawn(drawn, null, PixelPool()))
                graded.use {
                    val source = assertNotNull(CMSampleBufferGetImageBuffer(frame.ref))
                    val pixels = assertNotNull(CMSampleBufferGetImageBuffer(graded.ref))
                    assertEquals(CVPixelBufferGetPixelFormatType(source), CVPixelBufferGetPixelFormatType(pixels))
                    assertEquals(64 to 48, graded.width to graded.height)
                    assertEquals(frame.ptsNanos, graded.ptsNanos)
                    assertEquals(frame.durationNanos, graded.durationNanos)
                }
            }
        }
    }

    @Test
    fun aGradedPictureKeepsItsMetadata() {
        if (!drawsHere("picture")) return
        val image = quadrantImage(64, 48)
        val bytes = encodeImage(
            image, PhotoCodec.JPEG,
            mapOf<Any?, Any?>(
                PhotoKeys.orientation to NSNumber(int = 6),
                "{Exif}" to mapOf<Any?, Any?>("LensModel" to "Fake back camera"),
            ))
        CGImageRelease(image)
        val look = Look(lut = ColorLut.parseCube("LUT_3D_SIZE 2\n" + "0.2 0.6 0.9\n".repeat(8)))
        val graded = assertNotNull(reshapedPicture(bytes.toNSData(), null, null, CoreImageEffects.of(look)))
        val read = readImage(graded.toByteArray())
        assertEquals("public.jpeg", read.type)
        assertEquals(64 to 48, read.width to read.height)
        assertEquals(6, (read.properties["Orientation"] as NSNumber).intValue)
        assertEquals("Fake back camera", (read.properties["{Exif}"] as Map<*, *>)["LensModel"])
        val middle = read.upright[read.upright.size / 2][read.upright[0].size / 2]
        val off = maxOf(
            abs((middle shr 16 and 0xFF) - 51), abs((middle shr 8 and 0xFF) - 153), abs((middle and 0xFF) - 230))
        assertTrue(off <= 6, "the picture is the look's colour, not ${middle.toString(16)}")
    }

    @Test
    fun aLookThatGradesNothingIsNotDrawn() {
        assertNull(CoreImageEffects.of(null))
        assertNull(CoreImageEffects.of(Look()))
        assertNull(CoreImageEffects.of(Look(ColorMatrix(), intensity = 0f)))
    }

    @Test
    fun aPictureWithNothingToChangeIsTheCamerasOwnFile() {
        val image = quadrantImage(64, 48)
        val same = encodeImage(image, PhotoCodec.JPEG, emptyMap()).toNSData()
        CGImageRelease(image)
        assertTrue(reshapedPicture(same, null, null, null) === same)
    }

    private companion object {
        /** Each side of the colour cube [spectrum] lays out, in steps. */
        const val SIDE = 32

        /** How far Core Image may land from the table's level: its GPU reads between samples in less than a float's precision. */
        const val TABLE_LEVELS = 2

        /** A frame's length at 30 frames a second. */
        const val FRAME = 1_000_000_000L / 30

        /** Looks of each kind: a matrix with offsets, a table that bends, both at part strength. */
        val LOOKS = listOf(
            Look(ColorMatrix(floatArrayOf(
                1.1f, 0.05f, 0f, 0f, 12f,
                0f, 1f, 0.05f, 0f, 4f,
                0.05f, 0f, 0.85f, 0f, -10f,
                0f, 0f, 0f, 1f, 0f,
            ))),
            Look(lut = ColorLut.parseCube(swapCube())),
            Look(ColorMatrix().apply { setToSaturation(0.4f) }, ColorLut.parseCube(swapCube()), intensity = 0.8f),
        )

        /** A 2x2x2 table that swaps red and blue. */
        fun swapCube(): String = "LUT_3D_SIZE 2\n" + buildString {
            for (b in 0..1) for (g in 0..1) for (r in 0..1) append("$b $g $r\n")
        }

        /**
         * A colour of a cube of colours laid out flat: red across each [SIDE]-wide block, green
         * down, and blue from block to block, each in [SIDE] steps from 0 to 255.
         */
        fun spectrum(x: Int, y: Int): Int {
            val step = 255f / (SIDE - 1)
            val red = ((x % SIDE) * step).roundToInt()
            val green = (y % SIDE * step).roundToInt()
            val blue = ((x / SIDE) * step).roundToInt()
            return (red shl 16) or (green shl 8) or blue
        }
    }
}

/**
 * Whether Core Image draws here, which a simulator run on its own can't, having no GPU: where it
 * can't, says so for [test], whose checks of what it draws stop there.
 */
internal fun drawsHere(test: String): Boolean {
    if (CoreImageEffects.available) return true
    println(
        "look-ios skipped test=$test: no Core Image context in a simulator without a GPU; " +
            "-Pcameraview.ios.simulator=<booted simulator> runs it")
    return false
}

/** [buffer]'s pixels, a BGRA frame's, as ARGB. */
internal fun pixelsOf(buffer: CVPixelBufferRef): Pixels {
    check(CVPixelBufferGetPixelFormatType(buffer) == kCVPixelFormatType_32BGRA) { "a BGRA frame" }
    val width = CVPixelBufferGetWidth(buffer).toInt()
    val height = CVPixelBufferGetHeight(buffer).toInt()
    CVPixelBufferLockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
    try {
        val base = CVPixelBufferGetBaseAddress(buffer)!!.reinterpret<UByteVar>()
        val stride = CVPixelBufferGetBytesPerRow(buffer).toInt()
        return Pixels(width, height, IntArray(width * height) {
            val at = (it / width) * stride + (it % width) * 4
            (0xFF shl 24) or (base[at + 2].toInt() shl 16) or (base[at + 1].toInt() shl 8) or base[at].toInt()
        })
    } finally {
        CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
    }
}

/**
 * The frame in the middle of the movie at [path], a QuickTime movie whatever it's called, as
 * AVFoundation's reader decodes it.
 */
internal fun middleFrameOf(path: String): Pixels = memScoped {
    val asset = AVURLAsset(
        NSURL.fileURLWithPath(path), mapOf<Any?, Any?>(AVURLAssetOverrideMIMETypeKey to "video/quicktime"))
    val track = asset.tracksWithMediaType(AVMediaTypeVideo!!).firstOrNull() as? AVAssetTrack
        ?: error("no video in $path")
    val error = alloc<ObjCObjectVar<NSError?>>()
    val reader = AVAssetReader(asset, error.ptr)
    // A Core Foundation string, which a Kotlin map holds as a pointer unless it's bridged.
    val formatKey = CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey)) as String
    val output = AVAssetReaderTrackOutput(
        track, mapOf<Any?, Any?>(formatKey to NSNumber(unsignedInt = kCVPixelFormatType_32BGRA)))
    reader.addOutput(output)
    check(reader.startReading()) { "AVFoundation can't read $path: ${reader.error}" }
    val frames = mutableListOf<Pixels>()
    while (true) {
        val sample = output.copyNextSampleBuffer() ?: break
        try {
            CMSampleBufferGetImageBuffer(sample)?.let { frames += pixelsOf(it) }
        } finally {
            CFRelease(sample)
        }
    }
    check(frames.isNotEmpty()) { "no frame in $path" }
    frames[frames.size / 2]
}
