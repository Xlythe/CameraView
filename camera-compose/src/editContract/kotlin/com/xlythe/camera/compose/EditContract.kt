package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.TimeSource

/**
 * What every platform's [PictureExporter] and [EditedPicture] do, the same on each: a test per
 * platform runs these on its own codecs, Android's through camera-view's editor on a device.
 * Pictures are checked as an app gets them, decoded and turned upright as their [Media] says, at
 * points whose colour the geometry fixes, and their EXIF as the file holds it.
 */
abstract class EditContract {
    /** Runs [test] with this platform's pictures, in a folder of the test's own that goes after. */
    internal abstract fun withPictures(test: suspend EditScene.() -> Unit)

    @Test
    fun everyEditLandsWhereTheGeometrySays() = withPictures {
        val source = write("source.jpg", EditCorpus.JPEG)
        for ((name, edits) in GEOMETRY) {
            val media = export(source, MimeType.JPEG, MediaOrientation.NORMAL, edits, "geometry-$name.jpg")
            assertUpright(media, MediaOrientation.NORMAL, edits, name)
        }
    }

    @Test
    fun everyOrientationComesOutUpright() = withPictures {
        for (orientation in MediaOrientation.entries) {
            val source = write("oriented-${orientation.exifValue}.jpg", EditCorpus.ORIENTED[orientation.ordinal])
            for ((name, edits) in listOf("same" to PictureEdits(), "turned and cropped" to TURNED_AND_CROPPED)) {
                val label = "$orientation, $name"
                val media = export(source, MimeType.JPEG, orientation, edits, "oriented-${orientation.exifValue}-${name.length}.jpg")
                assertUpright(media, orientation, edits, label)
            }
        }
    }

    @Test
    fun turnsAndFlipsAloneKeepEveryPixel() = withPictures {
        val source = write("source.jpg", EditCorpus.JPEG)
        val edits = PictureEdits(rotationDegrees = 90, flippedHorizontally = true)
        val media = export(source, MimeType.JPEG, MediaOrientation.NORMAL, edits, "turned.jpg")
        assertEquals(EditGeometry.combine(MediaOrientation.NORMAL, edits), media.orientation)
        // Turned a quarter clockwise, then mirrored: across the diagonal from the top left.
        assertEquals(MediaOrientation.TRANSPOSE, media.orientation)
        val before = pixels(platform.decode(source, MimeType.JPEG, null))
        val after = pixels(platform.decode(pathOf(media), MimeType.JPEG, null))
        assertEquals(before.width to before.height, after.width to after.height)
        assertTrue(before.argb.contentEquals(after.argb), "The stored pixels changed")
        assertUpright(media, MediaOrientation.NORMAL, edits, "turned and flipped")
    }

    @Test
    fun theColourMatrixRecoloursThePictureAndTheOverlayOnlyWhenAsked() = withPictures {
        val source = write("source.jpg", EditCorpus.JPEG)
        for (filtered in listOf(false, true)) {
            val edits = PictureEdits(
                rotationDegrees = 270,
                crop = Rect(0.1f, 0f, 1f, 0.9f),
                colorMatrix = SWAP_RED_AND_BLUE_AND_LIFT_GREEN,
                overlay = overlay(),
                overlayFiltered = filtered,
            )
            val media = export(source, MimeType.JPEG, MediaOrientation.NORMAL, edits, "colour-$filtered.jpg")
            assertUpright(media, MediaOrientation.NORMAL, edits, "colour, overlay filtered $filtered")
        }
    }

    @Test
    fun thePreviewDrawsWhatTheExportWrites() = withPictures {
        val source = write("source.jpg", EditCorpus.JPEG)
        val stored = platform.decode(source, MimeType.JPEG, null)
        for ((name, edits) in GEOMETRY + ("colour" to PictureEdits(colorMatrix = SWAP_RED_AND_BLUE_AND_LIFT_GREEN, overlay = overlay()))) {
            val preview = pixels(PictureRenderer.render(stored, MediaOrientation.NORMAL, edits, opaque = true))
            val media = export(source, MimeType.JPEG, MediaOrientation.NORMAL, edits, "preview-${name.length}.jpg")
            val exported = upright(media)
            assertEquals(preview.width to preview.height, exported.width to exported.height, name)
            val difference = preview.meanDifference(exported)
            assertTrue(difference < PREVIEW_TOLERANCE, "$name: the preview differs from the export by $difference a channel")
        }
    }

    @Test
    fun exifComesThroughInEveryFormat() = withPictures {
        val formats = platform.formats()
        assertTrue(MimeType.JPEG in formats && MimeType.PNG in formats, "$formats")
        for ((sourceName, bytes, mimeType) in listOf(
            Triple("source.jpg", EditCorpus.JPEG, MimeType.JPEG),
            Triple("source.png", EditCorpus.PNG, MimeType.PNG),
        )) {
            val source = write(sourceName, bytes)
            for (format in formats) {
                val label = "$mimeType to $format"
                val media = export(source, mimeType, MediaOrientation.NORMAL, TURNED_AND_CROPPED, "exif-${sourceName}.${format.extension}", format)
                assertEquals(format, media.mimeType)
                val written = read(pathOf(media))
                val exif = assertNotNull(exifOf(written, format), "$label: no EXIF")
                assertExifKept(exif, label)
                val upright = upright(media)
                val orientation = exif.number(exif.primary, ExifBlock.TAG_ORIENTATION)?.toInt() ?: 1
                assertEquals(media.orientation.exifValue, orientation, "$label: the file's orientation")
                val stored = if (media.orientation.rotationDegrees % 180 == 0) upright.width to upright.height else upright.height to upright.width
                exif.number(exif.exif, ExifBlock.TAG_PIXEL_X_DIMENSION)?.let { assertEquals(stored.first.toLong(), it, "$label: width") }
                exif.number(exif.exif, ExifBlock.TAG_PIXEL_Y_DIMENSION)?.let { assertEquals(stored.second.toLong(), it, "$label: height") }
                exif.thumbnail?.let { thumbnail ->
                    val size = assertNotNull(ExifBlock.jpegSize(thumbnail), "$label: the thumbnail isn't a JPEG")
                    val aspect = size.first / size.second.toFloat()
                    assertTrue(abs(aspect - stored.first / stored.second.toFloat()) < 0.1f, "$label: a ${size.first}x${size.second} thumbnail of a ${stored.first}x${stored.second} picture")
                }
                report("exif $label", "kept ${exif.describe()}")
            }
        }
    }

    @Test
    fun aDamagedPictureFailsAndWritesNothing() = withPictures {
        val garbage = write("garbage.jpg", Random(7).nextBytes(4096))
        val truncated = write("truncated.jpg", EditCorpus.JPEG.copyOf(100))
        for (path in listOf(garbage, truncated)) {
            val target = file("damaged.jpg")
            val failure = assertFailsWith<MediaException> {
                exporter.export(media(path, MimeType.JPEG), TURNED_AND_CROPPED, MediaDestination.File(target))
            }
            assertEquals(MediaFailure.IoError, failure.failure, "$path")
            assertNothingWritten(target)
        }
    }

    @Test
    fun aPictureTooLargeToEditFailsAndWritesNothing() = withPictures {
        // A PNG whose header says it's 50000 pixels square, which no device has the memory to edit.
        val huge = write("huge.png", pngHeader(50_000, 50_000))
        val target = file("huge-edited.jpg")
        val failure = assertFailsWith<MediaException> {
            exporter.export(media(huge, MimeType.PNG), TURNED_AND_CROPPED, MediaDestination.File(target))
        }
        assertEquals(MediaFailure.IoError, failure.failure)
        assertNothingWritten(target)
    }

    @Test
    fun aMissingPictureIsNotFound() = withPictures {
        val target = file("missing-edited.jpg")
        val failure = assertFailsWith<MediaException> {
            exporter.export(media(file("missing.jpg"), MimeType.JPEG), TURNED_AND_CROPPED, MediaDestination.File(target))
        }
        assertEquals(MediaFailure.NotFound, failure.failure)
        assertNothingWritten(target)
    }

    @Test
    fun aFormatThePlatformDoesntWriteIsNotImplemented() = withPictures {
        val source = write("source.jpg", EditCorpus.JPEG)
        val target = file("unwritten.webp")
        val failure = assertFailsWith<MediaException> {
            exporter.export(media(source, MimeType.JPEG), TURNED_AND_CROPPED, MediaDestination.File(target), MimeType("image/x-unwritten"))
        }
        assertEquals(MediaFailure.NotImplemented, failure.failure)
        assertNothingWritten(target)
    }

    @Test
    fun cancellingAnExportWritesNothing() = withPictures {
        val large = largePicture()
        val cancelled = mutableListOf<Long>()
        for (after in CANCEL_AFTER_MILLIS) {
            val target = file("cancelled-$after.jpg")
            val finished = coroutineScope {
                val export = async(start = CoroutineStart.UNDISPATCHED) {
                    exporter.export(media(large, MimeType.JPEG), EVERYTHING, MediaDestination.File(target))
                }
                delay(after)
                export.cancel()
                try {
                    export.await()
                    true
                } catch (e: CancellationException) {
                    false
                }
            }
            // An export that finished before it was cancelled wrote its picture whole.
            if (finished) {
                assertTrue(FileSystem.SYSTEM.exists(target.toPath()), "$after ms: finished, but $target isn't there")
                FileSystem.SYSTEM.delete(target.toPath())
            } else {
                cancelled += after
            }
            assertNothingWritten(target)
        }
        assertTrue(0L in cancelled, "an export cancelled at once finished")
        report("cancelled", "after $cancelled ms of $CANCEL_AFTER_MILLIS")
        // Whatever the platform's encoder was doing when it was cancelled, it leaves nothing later.
        delay(LATE_WRITE_MILLIS)
        for (after in CANCEL_AFTER_MILLIS) assertNothingWritten(file("cancelled-$after.jpg"))
        val left = FileSystem.SYSTEM.list(temporary)
        assertTrue(left.isEmpty(), "$left were left in the temporary folder")
    }

    @Test
    fun aLargePictureExportsAtFullResolution() = withPictures {
        val large = largePicture()
        for ((name, edits) in listOf("turned" to PictureEdits(rotationDegrees = 90), "everything" to EVERYTHING)) {
            val target = file("large-$name.jpg")
            val start = TimeSource.Monotonic.markNow()
            val media = exporter.export(media(large, MimeType.JPEG), edits, MediaDestination.File(target))
            val millis = start.elapsedNow().inWholeMilliseconds
            val size = PictureRenderer.outputSize(platform.storedSize(pathOf(media), MimeType.JPEG), MediaOrientation.NORMAL, PictureEdits())
            val expected = EditGeometry(LARGE_WIDTH, LARGE_HEIGHT, MediaOrientation.NORMAL, edits)
            val upright = if (media.orientation.rotationDegrees % 180 == 0) size.width to size.height else size.height to size.width
            assertEquals(expected.outputWidth to expected.outputHeight, upright, name)
            report("export 12 MP $name", "$millis ms")
        }
    }

    /** Exports [path] with [edits] to a file called [name], and returns what was written. */
    private suspend fun EditScene.export(
        path: String,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        name: String,
        format: MimeType? = null,
    ): Media {
        val target = file(name)
        val media = exporter.export(media(path, mimeType, orientation), edits, MediaDestination.File(target), format)
        assertEquals(target, pathOf(media))
        return media
    }

    /** [media], decoded and turned upright as it says. */
    private suspend fun EditScene.upright(media: Media): Pixels =
        pixels(platform.decode(pathOf(media), media.mimeType, null)).turned(media.orientation)

    /**
     * Checks [media], the export of the blocks stored as [orientation] with [edits], is the size the
     * geometry says and, at every point the geometry fixes, the colour it says.
     */
    private suspend fun EditScene.assertUpright(media: Media, orientation: MediaOrientation, edits: PictureEdits, label: String) {
        val upright = upright(media)
        val transposed = orientation.rotationDegrees % 180 != 0
        val geometry = EditGeometry(
            if (transposed) PATTERN_HEIGHT else PATTERN_WIDTH,
            if (transposed) PATTERN_WIDTH else PATTERN_HEIGHT,
            orientation, edits,
        )
        assertEquals(geometry.outputWidth to geometry.outputHeight, upright.width to upright.height, "$label: size")
        val toUpright = assertNotNull(geometry.uprightToOutput.inverse())
        var checked = 0
        val wrong = mutableListOf<String>()
        for (y in SAMPLE_STEP / 2 until upright.height step SAMPLE_STEP) {
            for (x in SAMPLE_STEP / 2 until upright.width step SAMPLE_STEP) {
                val (u, v) = toUpright.map(x + 0.5, y + 0.5)
                val expected = expectedColour(u, v, edits) ?: continue
                checked++
                val actual = upright[x, y]
                if (!close(expected, actual)) wrong += "($x, $y) from ($u, $v): ${hex(actual)}, not ${hex(expected)}"
            }
        }
        assertTrue(checked > 10, "$label: only $checked points to check")
        assertTrue(wrong.isEmpty(), "$label: ${wrong.size} of $checked points wrong, such as ${wrong.take(4)}")
    }

    /**
     * The colour the edited blocks have at (u, v) of the upright picture, or null where it's too
     * near an edge to say: the block's, recoloured and overlaid as [edits] say, or white outside
     * the picture.
     */
    private fun expectedColour(u: Double, v: Double, edits: PictureEdits): Int? {
        val margin = EDGE_MARGIN.toDouble()
        val outside = u < -margin || v < -margin || u > PATTERN_WIDTH + margin || v > PATTERN_HEIGHT + margin
        if (outside) return WHITE
        if (u < margin || v < margin || u > PATTERN_WIDTH - margin || v > PATTERN_HEIGHT - margin) return null
        val inBlockX = u % BLOCK
        val inBlockY = v % BLOCK
        if (inBlockX < margin || inBlockX > BLOCK - margin || inBlockY < margin || inBlockY > BLOCK - margin) return null
        var colour = BLOCKS[(v / BLOCK).toInt() * 4 + (u / BLOCK).toInt()]
        val matrix = edits.colorMatrix?.values
        if (matrix != null) colour = recolour(colour, matrix)
        if (edits.overlay != null && u > PATTERN_WIDTH / 2.0 + margin) {
            colour = if (edits.overlayFiltered && matrix != null) recolour(OVERLAY, matrix) else OVERLAY
        } else if (edits.overlay != null && u > PATTERN_WIDTH / 2.0 - margin) {
            return null
        }
        return colour
    }

    /** Checks [exif] kept what the corpus's EXIF says. */
    private fun assertExifKept(exif: ExifBlock, label: String) {
        fun text(fields: List<ExifField>, tag: Int) = exif.field(fields, tag)?.let { exif.textOf(it) }
        fun rationals(fields: List<ExifField>, tag: Int): List<Double>? = exif.field(fields, tag)?.let { field ->
            (0 until field.count.toInt()).map { i -> exif.rationalOf(field, i)!!.let { (n, d) -> n.toDouble() / d } }
        }
        assertEquals("CameraView", text(exif.primary, 0x010F), "$label: Make")
        assertEquals("Contract", text(exif.primary, 0x0110), "$label: Model")
        assertEquals("2026:12:15 10:20:30", text(exif.exif, 0x9003), "$label: DateTimeOriginal")
        assertEquals(1.0 / 120, assertNotNull(rationals(exif.exif, 0x829A), "$label: ExposureTime")[0], 1e-6)
        assertEquals(1.8, assertNotNull(rationals(exif.exif, 0x829D), "$label: FNumber")[0], 1e-6)
        assertEquals(100L, exif.number(exif.exif, 0x8827), "$label: ISO")
        assertEquals(4.2, assertNotNull(rationals(exif.exif, 0x920A), "$label: FocalLength")[0], 1e-6)
        // The place it was taken, which an edit never takes away.
        assertEquals("N", text(exif.gps, 0x0001), "$label: GPSLatitudeRef")
        val latitude = assertNotNull(rationals(exif.gps, 0x0002), "$label: GPSLatitude")
        assertEquals(37 + 25 / 60.0 + 19.5 / 3600, latitude[0] + latitude[1] / 60 + latitude[2] / 3600, 1e-5, label)
        assertEquals("W", text(exif.gps, 0x0003), "$label: GPSLongitudeRef")
        val longitude = assertNotNull(rationals(exif.gps, 0x0004), "$label: GPSLongitude")
        assertEquals(122 + 5 / 60.0 + 12.34 / 3600, longitude[0] + longitude[1] / 60 + longitude[2] / 3600, 1e-5, label)
        assertEquals(15.0, assertNotNull(rationals(exif.gps, 0x0006), "$label: GPSAltitude")[0], 1e-6)
    }

    /** The EXIF in [file], a picture of [format]. */
    private fun exifOf(file: ByteArray, format: MimeType): ExifBlock? =
        (if (format == MimeType.HEIC) HeifExif.tiffIn(file) else ExifBlock.tiffIn(file))?.let { ExifBlock.read(it) }

    /** Checks nothing is at [path], nor a part of it beside it. */
    private fun EditScene.assertNothingWritten(path: String) {
        val target = path.toPath()
        assertTrue(!FileSystem.SYSTEM.exists(target), "$path was written")
        val leftovers = FileSystem.SYSTEM.list(target.parent!!).filter { it.name.startsWith(target.name) && it != target }
        assertTrue(leftovers.isEmpty(), "$leftovers were left")
    }

    /**
     * A 4000x3000 JPEG of the blocks, 12 megapixels as a phone's camera takes: the corpus drawn
     * large into a lossless PNG, then exported as a JPEG, once for the whole test.
     */
    private suspend fun EditScene.largePicture(): String {
        val small = pixels(platform.decode(write("source.jpg", EditCorpus.JPEG), MimeType.JPEG, null))
        val png = write("large.png", small.scaledPng(LARGE_WIDTH, LARGE_HEIGHT))
        val target = file("large.jpg")
        exporter.export(media(png, MimeType.PNG), PictureEdits(), MediaDestination.File(target), MimeType.JPEG)
        return target
    }

    /** An overlay with the picture's proportions: clear on its left half, orange on its right. */
    private fun overlay(): ImageBitmap {
        val overlay = ImageBitmap(PATTERN_WIDTH * 2, PATTERN_HEIGHT * 2)
        Canvas(overlay).drawRect(
            Rect(PATTERN_WIDTH.toFloat(), 0f, PATTERN_WIDTH * 2f, PATTERN_HEIGHT * 2f),
            Paint().apply { color = Color(OVERLAY) },
        )
        return overlay
    }

    internal companion object {
        /** The corpus's width. */
        const val PATTERN_WIDTH = 160

        /** The corpus's height. */
        const val PATTERN_HEIGHT = 120

        /** Each block's side. */
        const val BLOCK = 40

        /** The blocks' colours, row by row, as the corpus script draws them. */
        val BLOCKS = intArrayOf(
            0xE62828, 0x28C83C, 0x283CDC, 0xF0DC28,
            0xE6781E, 0x9632C8, 0x1EC8C8, 0xFAFAFA,
            0x141414, 0xF082BE, 0x787878, 0x6E4614,
        ).map { it or 0xFF000000.toInt() }.toIntArray()

        /** Opaque white, where a straightened picture has nothing. */
        val WHITE = 0xFFFFFFFF.toInt()

        /** The overlay's colour. */
        val OVERLAY = 0xFFFF8000.toInt()

        /** How near an edge, in pixels, a point is too near to say its colour. */
        const val EDGE_MARGIN = 5

        /** How far apart the checked points are. */
        const val SAMPLE_STEP = 5

        /** How far a channel may be from what's expected, for JPEG's loss and colour management. */
        const val CHANNEL_TOLERANCE = 40

        /** How far the preview may differ from the export on average, a channel. */
        const val PREVIEW_TOLERANCE = 6.0

        /** The large picture's width. */
        const val LARGE_WIDTH = 4000

        /** The large picture's height. */
        const val LARGE_HEIGHT = 3000

        /** When exports are cancelled, from the moment each starts. */
        val CANCEL_AFTER_MILLIS = listOf(0L, 5L, 20L, 50L, 100L, 200L)

        /** How long an encoder that was cancelled is given to write anything late. */
        const val LATE_WRITE_MILLIS = 1500L

        /** Swaps red and blue, and lifts green by 40. */
        val SWAP_RED_AND_BLUE_AND_LIFT_GREEN = ColorMatrix(
            floatArrayOf(
                0f, 0f, 1f, 0f, 0f,
                0f, 1f, 0f, 0f, 40f,
                1f, 0f, 0f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )

        /** A quarter turn and a crop, which need the picture drawn again. */
        val TURNED_AND_CROPPED = PictureEdits(rotationDegrees = 90, crop = Rect(0.1f, 0.2f, 0.85f, 1f))

        /** Every edit at once. */
        val EVERYTHING = PictureEdits(
            rotationDegrees = 90,
            flippedHorizontally = true,
            straightenDegrees = 4f,
            crop = Rect(0.05f, 0.05f, 0.95f, 0.95f),
            perspective = PerspectiveCorners(Offset(0.05f, 0.1f), Offset(0.95f, 0f), Offset(1f, 1f), Offset(0f, 0.9f)),
            colorMatrix = SWAP_RED_AND_BLUE_AND_LIFT_GREEN,
        )

        /** Each geometric edit, alone and together. */
        val GEOMETRY: List<Pair<String, PictureEdits>> = listOf(
            // Crops that keep every pixel, so that turns and flips are drawn again, not just tagged.
            "nothing" to PictureEdits(crop = Rect(0f, 0f, 0.999f, 1f)),
            "a quarter turn" to PictureEdits(rotationDegrees = 90, crop = Rect(0f, 0f, 1f, 0.999f)),
            "a half turn" to PictureEdits(rotationDegrees = 180, crop = Rect(0f, 0f, 1f, 0.999f)),
            "three quarters" to PictureEdits(rotationDegrees = 270, crop = Rect(0f, 0f, 1f, 0.999f)),
            "flipped across" to PictureEdits(flippedHorizontally = true, crop = Rect(0f, 0f, 1f, 0.999f)),
            "flipped down" to PictureEdits(flippedVertically = true, crop = Rect(0f, 0f, 1f, 0.999f)),
            "cropped" to PictureEdits(crop = Rect(0.125f, 0.25f, 0.875f, 0.75f)),
            "straightened" to PictureEdits(straightenDegrees = 12f),
            "straightened back" to PictureEdits(straightenDegrees = -30f, rotationDegrees = 90),
            "squared up" to PictureEdits(
                perspective = PerspectiveCorners(Offset(0.1f, 0.05f), Offset(0.9f, 0.15f), Offset(0.95f, 0.9f), Offset(0.02f, 0.95f)),
            ),
            "all at once" to EVERYTHING.copy(colorMatrix = null),
        )

        /** [colour] recoloured by a 4x5 [matrix], alpha left alone. */
        fun recolour(colour: Int, matrix: FloatArray): Int {
            val channels = intArrayOf(colour shr 16 and 0xFF, colour shr 8 and 0xFF, colour and 0xFF)
            val out = IntArray(3) { row ->
                (matrix[row * 5] * channels[0] + matrix[row * 5 + 1] * channels[1] + matrix[row * 5 + 2] * channels[2] +
                    matrix[row * 5 + 4]).roundToInt().coerceIn(0, 255)
            }
            return (0xFF shl 24) or (out[0] shl 16) or (out[1] shl 8) or out[2]
        }

        /** Whether two colours are within [CHANNEL_TOLERANCE] in each channel. */
        fun close(a: Int, b: Int): Boolean = (0..2).all { i ->
            abs((a shr (8 * i) and 0xFF) - (b shr (8 * i) and 0xFF)) <= CHANNEL_TOLERANCE
        }

        /** [colour] as hex. */
        fun hex(colour: Int): String = (colour.toLong() and 0xFFFFFFFF).toString(16).padStart(8, '0')
    }
}

/** A platform's pictures, for [EditContract]. */
internal interface EditScene {
    /** The platform's own picture reading and writing. */
    val platform: PicturePlatform

    /** The exporter over [platform]. */
    val exporter: PictureExporter get() = PictureExporter(platform)

    /** The test's own folder. */
    val folder: Path

    /** The temporary folder the platform's [MediaIo] uses, inside [folder]. */
    val temporary: Path

    /** Reports a measurement, such as how long something took, where the test run shows it. */
    fun report(what: String, value: String)

    /** A path for a file called [name] in the test's folder. */
    fun file(name: String): String = (folder / name).toString()

    /** Writes [bytes] to a file called [name] in the test's folder, and returns its path. */
    fun write(name: String, bytes: ByteArray): String {
        val path = folder / name
        FileSystem.SYSTEM.write(path) { write(bytes) }
        return path.toString()
    }

    /** The file at [path], whole. */
    fun read(path: String): ByteArray = FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }

    /** A picture's [Media], as a capture returns it, for the file at [path]. */
    fun media(path: String, mimeType: MimeType, orientation: MediaOrientation = MediaOrientation.NORMAL): Media =
        Media(MediaSource.File(path), mimeType, orientation, release = null)

    /** Where [media] was written. */
    fun pathOf(media: Media): String = (media.source as? MediaSource.File)?.path ?: fail("${media.source} isn't a file")

    /** [picture]'s pixels. */
    fun pixels(picture: ImageBitmap): Pixels {
        val argb = IntArray(picture.width * picture.height)
        picture.readPixels(argb)
        return Pixels(picture.width, picture.height, argb)
    }
}

/** A picture's pixels, as ARGB, row by row. */
internal class Pixels(
    /** The width. */
    val width: Int,
    /** The height. */
    val height: Int,
    /** The pixels. */
    val argb: IntArray,
) {
    /** The pixel at ([x], [y]). */
    operator fun get(x: Int, y: Int): Int = argb[y * width + x]

    /** These pixels turned upright, as [orientation] says. */
    fun turned(orientation: MediaOrientation): Pixels {
        if (orientation == MediaOrientation.NORMAL) return this
        val transposed = orientation.rotationDegrees % 180 != 0
        val outWidth = if (transposed) height else width
        val outHeight = if (transposed) width else height
        val toStored = assertNotNull(EditGeometry.orientationMatrix(width, height, orientation).inverse())
        val out = IntArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                val (u, v) = toStored.map(x + 0.5, y + 0.5)
                out[y * outWidth + x] = this[u.toInt().coerceIn(0, width - 1), v.toInt().coerceIn(0, height - 1)]
            }
        }
        return Pixels(outWidth, outHeight, out)
    }

    /** The mean difference, a channel, between these pixels and [other]'s, which are the same size. */
    fun meanDifference(other: Pixels): Double {
        var total = 0L
        for (i in argb.indices) {
            for (shift in intArrayOf(0, 8, 16)) total += abs((argb[i] shr shift and 0xFF) - (other.argb[i] shr shift and 0xFF))
        }
        return total / (argb.size * 3.0)
    }

    /**
     * These pixels drawn at [outWidth] by [outHeight], nearest first, with a little noise, as a
     * camera's picture has, so that encoding it costs what a photo's does: as an uncompressed,
     * opaque PNG.
     */
    fun scaledPng(outWidth: Int, outHeight: Int): ByteArray {
        val raw = ByteArray(outHeight * (1 + outWidth * 3))
        val noise = Random(3)
        var at = 0
        for (y in 0 until outHeight) {
            raw[at++] = 0
            for (x in 0 until outWidth) {
                val colour = this[x * width / outWidth, y * height / outHeight]
                for (shift in intArrayOf(16, 8, 0)) {
                    raw[at++] = ((colour shr shift and 0xFF) + noise.nextInt(-NOISE, NOISE + 1)).coerceIn(0, 255).toByte()
                }
            }
        }
        return png(outWidth, outHeight, storedZlib(raw))
    }
}

/** How far noise moves a channel either way. */
private const val NOISE = 12

/**
 * A PNG that says it's a picture of a size but holds only its first row, enough for a decoder to
 * read its size and start on its pixels.
 */
internal fun pngHeader(width: Int, height: Int): ByteArray = png(width, height, storedZlib(ByteArray(1 + width * 3)))

/** A PNG of a size, 8-bit RGB, with [zlib] as its pixels. */
private fun png(width: Int, height: Int, zlib: ByteArray): ByteArray {
    val out = okio.Buffer()
    out.write(byteArrayOf(-119, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    fun chunk(type: String, data: ByteArray) {
        val typed = type.encodeToByteArray() + data
        out.writeInt(data.size)
        out.write(typed)
        out.writeInt(ExifBlock.crc32(typed).toInt())
    }
    val header = okio.Buffer().writeInt(width).writeInt(height).writeByte(8).writeByte(2).writeByte(0).writeByte(0).writeByte(0)
    chunk("IHDR", header.readByteArray())
    chunk("IDAT", zlib)
    chunk("IEND", ByteArray(0))
    return out.readByteArray()
}

/** [data] as a zlib stream of stored blocks, which every inflater reads without work. */
private fun storedZlib(data: ByteArray): ByteArray {
    val out = okio.Buffer()
    out.writeByte(0x78).writeByte(0x01)
    var at = 0
    do {
        val length = minOf(0xFFFF, data.size - at)
        val last = at + length == data.size
        out.writeByte(if (last) 1 else 0)
        out.writeShortLe(length).writeShortLe(length.inv() and 0xFFFF)
        out.write(data, at, length)
        at += length
    } while (!last)
    var a = 1L
    var b = 0L
    for (byte in data) {
        a = (a + (byte.toInt() and 0xFF)) % 65521
        b = (b + a) % 65521
    }
    out.writeInt(((b shl 16) or a).toInt())
    return out.readByteArray()
}

/** The EXIF in a HEIF file: its Exif item, found through the meta box's item information and locations. */
internal object HeifExif {
    /** The TIFF structure of [heif]'s Exif item, or null where it has none. */
    fun tiffIn(heif: ByteArray): ByteArray? = runCatching { find(heif) }.getOrNull()

    private fun find(heif: ByteArray): ByteArray? {
        val meta = boxes(heif, 0, heif.size).firstOrNull { it.type == "meta" } ?: return null
        val children = boxes(heif, meta.start + 4, meta.end)
        val iinf = children.firstOrNull { it.type == "iinf" } ?: return null
        val iinfVersion = heif[iinf.start].toInt()
        val entriesAt = iinf.start + 4 + if (iinfVersion == 0) 2 else 4
        val exifId = boxes(heif, entriesAt, iinf.end).filter { it.type == "infe" }.firstNotNullOfOrNull { infe ->
            val version = heif[infe.start].toInt()
            if (version < 2) return@firstNotNullOfOrNull null
            val idSize = if (version == 2) 2 else 4
            val id = number(heif, infe.start + 4, idSize)
            val type = heif.copyOfRange(infe.start + 4 + idSize + 2, infe.start + 4 + idSize + 6).decodeToString()
            if (type == "Exif") id else null
        } ?: return null
        val iloc = children.firstOrNull { it.type == "iloc" } ?: return null
        val idat = children.firstOrNull { it.type == "idat" }
        val version = heif[iloc.start].toInt()
        var at = iloc.start + 4
        val offsetSize = (heif[at].toInt() shr 4) and 0xF
        val lengthSize = heif[at].toInt() and 0xF
        val baseOffsetSize = (heif[at + 1].toInt() shr 4) and 0xF
        val indexSize = if (version == 1 || version == 2) heif[at + 1].toInt() and 0xF else 0
        at += 2
        val itemCount = number(heif, at, if (version < 2) 2 else 4).toInt()
        at += if (version < 2) 2 else 4
        repeat(itemCount) {
            val id = number(heif, at, if (version < 2) 2 else 4)
            at += if (version < 2) 2 else 4
            var method = 0
            if (version == 1 || version == 2) {
                method = number(heif, at, 2).toInt() and 0xF
                at += 2
            }
            at += 2
            val base = number(heif, at, baseOffsetSize)
            at += baseOffsetSize
            val extents = number(heif, at, 2).toInt()
            at += 2
            val data = okio.Buffer()
            repeat(extents) {
                at += indexSize
                val offset = number(heif, at, offsetSize)
                at += offsetSize
                val length = number(heif, at, lengthSize)
                at += lengthSize
                val start = (base + offset + if (method == 1) (idat?.start ?: 0).toLong() else 0L).toInt()
                data.write(heif, start, length.toInt())
            }
            if (id == exifId) {
                val item = data.readByteArray()
                val tiffAt = 4 + number(item, 0, 4).toInt()
                return item.copyOfRange(tiffAt, item.size)
            }
        }
        return null
    }

    /** A box: its type, and where its contents start and end. */
    private class Box(
        /** The four-character type. */
        val type: String,
        /** Where its contents start, after its header. */
        val start: Int,
        /** Where it ends. */
        val end: Int,
    )

    /** The boxes from [start] to [end]. */
    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = ArrayList<Box>()
        var at = start
        while (at + 8 <= end) {
            var size = number(bytes, at, 4)
            val type = bytes.copyOfRange(at + 4, at + 8).decodeToString()
            var header = 8
            if (size == 1L) {
                size = number(bytes, at + 8, 8)
                header = 16
            } else if (size == 0L) {
                size = (end - at).toLong()
            }
            if (size < header || at + size > end) break
            boxes += Box(type, at + header, (at + size).toInt())
            at += size.toInt()
        }
        return boxes
    }

    /** A big-endian number of [size] bytes at [at]. */
    private fun number(bytes: ByteArray, at: Int, size: Int): Long {
        var value = 0L
        for (i in 0 until size) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
        return value
    }
}

/** What an EXIF block holds, for a test's report: how many fields in each IFD, and the thumbnail's size. */
internal fun ExifBlock.describe(): String =
    "${primary.size} main, ${exif.size} Exif, ${gps.size} GPS, ${interop.size} interop fields, " +
        "thumbnail ${thumbnail?.let { ExifBlock.jpegSize(it) }?.let { "${it.first}x${it.second}" } ?: "none"}"

/**
 * A scene in a new folder of the temporary folder's, which [close] deletes, over the platform's
 * pictures that [platformFor] makes with the [MediaIo] it's given, whose temporary files go in a
 * folder of the scene's own.
 */
internal class TestEditScene(
    platformFor: (MediaIo) -> PicturePlatform,
    /** Where the platform's test run shows a measurement. */
    private val reporter: (String) -> Unit,
) : EditScene {
    override val folder: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "edit-contract-${Random.nextLong().toULong()}")
        .also { FileSystem.SYSTEM.createDirectories(it) }

    override val temporary: Path = (folder / "temporary").also { FileSystem.SYSTEM.createDirectories(it) }

    override val platform: PicturePlatform = platformFor(MediaIo(temporaryDirectory = temporary))

    override fun report(what: String, value: String) = reporter("EditContract: $what: $value")

    /**
     * Deletes the folder and everything in it, unless a file called `edit-contract-keep` is in
     * the temporary folder, which keeps every test's files to read with other tools.
     */
    fun close() {
        if (FileSystem.SYSTEM.exists(FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "edit-contract-keep")) {
            reporter("EditContract: kept $folder")
        } else {
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }
}
