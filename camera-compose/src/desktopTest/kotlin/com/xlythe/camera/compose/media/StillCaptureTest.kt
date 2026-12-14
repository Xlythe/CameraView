package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.FolderLibrary
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MediaSource
import com.xlythe.camera.compose.MimeType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pictures from frames, through the machine's GStreamer: JVM-made frames for exact geometry, and
 * `videotestsrc` as a live camera. Every picture is decoded by the JDK's own ImageIO, which
 * shares nothing with the encoders. No camera is opened.
 */
class StillCaptureTest {
    /** Folders the test made, deleted after it. */
    private val made = mutableListOf<File>()

    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @AfterTest
    fun deleteWhatWasMade() {
        made.forEach {
            runCatching { makeWritable(it) }
            it.deleteRecursively()
        }
    }

    @Test
    fun everyTurnAndMirrorShowsAsThePreviewDoesInJpegAndPng() {
        val width = 320
        val height = 240
        val frame = syntheticFrame(runtime, width, height, "BGRA", quadrants(width, height))
        StillEncoder(runtime).use { encoder ->
            frame.use {
                for (format in listOf(StillFormat.JPEG, StillFormat.PNG)) {
                    for (orientation in StillOrientation.entries) {
                        for (rotation in listOf(0, 90, 180, 270)) {
                            for (mirrored in listOf(false, true)) {
                                val geometry = CaptureGeometry(rotation, mirrored)
                                val still = encoder.encode(
                                    frame, format, geometry, orientation, metadata())
                                val label = "$format $orientation $rotation mirrored=$mirrored"
                                checkShown(still, format, geometry, width, height, label)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun aCropKeepsOnlyWhatThePreviewShows() {
        val width = 320
        val height = 240
        val crop = CropRect(40, 30, 200, 150)
        val frame = syntheticFrame(runtime, width, height, "BGRA", quadrants(width, height))
        StillEncoder(runtime).use { encoder ->
            frame.use {
                for (format in listOf(StillFormat.JPEG, StillFormat.PNG)) {
                    val geometry = CaptureGeometry(90, mirrored = true, crop = crop)
                    val still = encoder.encode(
                        frame, format, geometry, StillOrientation.UPRIGHT, metadata())
                    assertEquals(150, still.width)
                    assertEquals(200, still.height)
                    val shown = decodeShown(still.bytes, format)
                    val error = meanError(shown) { x, y ->
                        val (cx, cy) = sourceOf(x, y, 150, 200, geometry)
                        quadrantColour(cx + crop.left, cy + crop.top, width, height)
                    }
                    assertTrue(error < tolerance(format), "$format crop: mean error $error")
                }
            }
        }
    }

    @Test
    fun aPictureOfTheLiveCameraIsItsNewestFrameWrittenWhole() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        SyntheticCamera(runtime, hub, width = 1280, height = 720).use { camera ->
            StillEncoder(runtime).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo())
                hub.awaitNewest(5_000)!!.close()
                val asked = runtime.clockNanos()
                val target = File(folder, "picture.jpg")

                val result = capture.capture(MediaDestination.File(target.path))

                // The newest frame, captured within a couple of frames of the call.
                val age = (asked - result.captureNanos) / NANOS_PER_MILLI
                assertTrue(age in -5..80, "the frame was ${age} ms old")
                assertEquals(1280, result.width)
                assertEquals(720, result.height)
                assertEquals(MimeType.JPEG, result.media.mimeType)
                assertEquals(MediaOrientation.NORMAL, result.media.orientation)
                assertEquals(target.path, (result.media.source as MediaSource.File).path)
                val bytes = target.readBytes()
                val image = ImageIO.read(ByteArrayInputStream(bytes))
                assertEquals(1280, image.width)
                assertEquals(720, image.height)
                val tags = ExifReader.read(ExifReader.fromJpeg(bytes).first)
                assertEquals("1", tags[0x0112])
                assertEquals("1280", tags[0xA002])
                assertEquals("720", tags[0xA003])
                assertEquals(listOf("picture.jpg"), folder.list()!!.toList(), "no .part file left")
                assertTrue(camera.delivered > 0)
                println("A 1280x720 picture of the live camera took ${result.encodeNanos / 1000} µs to encode")
            }
        }
    }

    @Test
    fun picturesGoToTheLibraryMemoryAndTemporaryFiles() = runBlocking {
        val hub = FrameHub(runtime)
        val pictures = tempDir()
        val library = FolderLibrary(
            FileSystem.SYSTEM,
            folderFor = { File(pictures, "Pictures").path.toPath() },
            nameFor = { "IMG_test" },
        )
        SyntheticCamera(runtime, hub).use {
            StillEncoder(runtime).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo(library = library))

                val first = capture.capture(MediaDestination.Library, StillRequest(StillFormat.PNG))
                val second = capture.capture(MediaDestination.Library, StillRequest(StillFormat.PNG))
                val inMemory = capture.capture(MediaDestination.Memory)
                val temporary = capture.capture(MediaDestination.Temporary)

                val names = File(pictures, "Pictures").list()!!.sorted()
                assertEquals(listOf("IMG_test-1.png", "IMG_test.png"), names)
                val reference = (first.media.source as MediaSource.Library).reference.value
                assertEquals(File(pictures, "Pictures/IMG_test.png").path, File(reference).path)
                assertEquals(640, ImageIO.read(File(reference)).width)
                second.media.close()
                val bytes = (inMemory.media.source as MediaSource.Memory).bytes
                assertEquals(360, ImageIO.read(ByteArrayInputStream(bytes)).height)
                val file = File((temporary.media.source as MediaSource.File).path)
                assertTrue(file.isFile)
                temporary.media.close()
                assertTrue(!file.exists(), "closing a temporary picture deletes it")
            }
        }
    }

    @Test
    fun aReadOnlyFolderFailsAsAccessDeniedAndLeavesNothing() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        SyntheticCamera(runtime, hub).use {
            StillEncoder(runtime).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo())
                makeReadOnly(folder)
                if (canWriteIn(folder)) {
                    println("Skipped: this user writes into read-only folders (root?)")
                    return@runBlocking
                }

                val failure = assertFailsWith<MediaException> {
                    capture.capture(MediaDestination.File(File(folder, "picture.jpg").path))
                }

                assertEquals(MediaFailure.AccessDenied, failure.failure)
                makeWritable(folder)
                assertEquals(emptyList(), folder.list()!!.toList())
            }
        }
    }

    @Test
    fun aCancelledPictureLeavesNothing() = runBlocking {
        val folder = tempDir()
        val target = File(folder, "picture.jpg")
        StillEncoder(runtime).use { encoder ->
            // A camera that never gives a frame, as one that's still opening doesn't.
            val waiting = CompletableDeferred<CameraFrame?>()
            val capture = StillCapture(runtime, { _ -> waiting.await() }, encoder, MediaIo())

            val taking = async { capture.capture(MediaDestination.File(target.path)) }
            delay(200)
            taking.cancel()

            assertFailsWith<CancellationException> { taking.await() }
            assertEquals(emptyList(), folder.list()!!.toList())
        }
    }

    @Test
    fun aCameraWithNoFrameFailsAndLeavesNothing() = runBlocking {
        val folder = tempDir()
        StillEncoder(runtime).use { encoder ->
            val capture = StillCapture(runtime, FrameHub(runtime), encoder, MediaIo(), timeoutMillis = 200)

            assertFailsWith<IllegalStateException> {
                capture.capture(MediaDestination.File(File(folder, "picture.jpg").path))
            }
            assertEquals(emptyList(), folder.list()!!.toList())
        }
    }

    @Test
    fun aFormatTheMachineCantEncodeFailsBeforeAnythingIsWritten() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        val target = File(folder, "picture")
        SyntheticCamera(runtime, hub).use {
            val withoutJpeg = EncoderCatalog(
                runtime.platform.os, { it != "jpegenc" && runtime.hasElement(it) }, "a test")
            StillEncoder(runtime, withoutJpeg).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo())

                val missing = assertFailsWith<CaptureUnsupportedException> {
                    capture.capture(MediaDestination.File(target.path))
                }
                val heic = assertFailsWith<CaptureUnsupportedException> {
                    capture.capture(MediaDestination.File(target.path), StillRequest(StillFormat.HEIC))
                }

                assertEquals(listOf("jpegenc"), assertIs<EncoderSupport.Unsupported>(missing.support).missing)
                assertEquals(EncoderSupport.NotImplemented, heic.support)
                assertEquals(emptyList(), folder.list()!!.toList())
                // PNG still works without the JPEG encoder.
                capture.capture(MediaDestination.File(target.path), StillRequest(StillFormat.PNG))
                assertTrue(target.isFile)
            }
        }
    }

    @Test
    fun aBurstTakesEachNewFrameOnceAndKeepsEachPictureWhole() = runBlocking {
        val hub = FrameHub(runtime)
        SyntheticCamera(runtime, hub, width = 1280, height = 720).use {
            StillEncoder(runtime).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo())
                val started = System.nanoTime()
                val pictures = capture.burst(10).toList()
                val took = (System.nanoTime() - started) / NANOS_PER_MILLI

                assertEquals(10, pictures.size)
                val times = pictures.map { it.captureNanos }
                times.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "a later frame each time") }
                pictures.forEach {
                    assertEquals(1280, ImageIO.read(ByteArrayInputStream(it.still.bytes)).width)
                }
                val gaps = times.zipWithNext().map { (a, b) -> (b - a) / NANOS_PER_MILLI }
                val warm = pictures.drop(1).map { it.still.encodeNanos }.average() / 1000
                println("A burst of ten 1280x720 JPEGs in $took ms, frames apart by $gaps ms: " +
                    "${pictures.first().still.encodeNanos / 1000} µs to encode the first, ${warm.toLong()} µs each after")
                // Once the first has built the encoder, each is of the next frame or the one after.
                assertTrue(gaps.drop(1).max() < 100, "a frame or two apart: $gaps")
            }
        }
    }

    @Test
    fun aPictureIntoAPathIsWholeOrNotThere() = runBlocking {
        val hub = FrameHub(runtime)
        val folder = tempDir()
        val target = File(folder, "given.png")
        SyntheticCamera(runtime, hub).use {
            StillEncoder(runtime).use { encoder ->
                val capture = StillCapture(runtime, hub, encoder, MediaIo())

                val taken = capture.captureTo(target.path, StillRequest(StillFormat.PNG))

                assertContentEquals(taken.still.bytes, target.readBytes())
                assertEquals(640, ImageIO.read(target).width)
                val missing = File(folder, "missing/given.jpg")
                assertFailsWith<java.io.IOException> { capture.captureTo(missing.path) }
                assertTrue(!missing.exists())
            }
        }
    }

    /**
     * Decodes [still], turns it upright as its EXIF says, and checks every pixel against where
     * [geometry] puts the quadrants of a [width] x [height] frame, and that a different turn or
     * mirror wouldn't match as well.
     */
    private fun checkShown(
        still: EncodedStill,
        format: StillFormat,
        geometry: CaptureGeometry,
        width: Int,
        height: Int,
        label: String,
    ) {
        val (uprightWidth, uprightHeight) = geometry.uprightSize(CropRect(0, 0, width, height))
        val shown = decodeShown(still.bytes, format)
        assertEquals(uprightWidth, shown.width, label)
        assertEquals(uprightHeight, shown.height, label)
        val tags = when (format) {
            StillFormat.JPEG -> ExifReader.read(ExifReader.fromJpeg(still.bytes).first)
            else -> ExifReader.read(ExifReader.fromPng(still.bytes).first)
        }
        assertEquals("${still.orientation.ordinal + 1}", tags[0x0112], label)
        assertEquals("${still.width}", tags[0xA002], label)
        assertEquals("${still.height}", tags[0xA003], label)
        val error = meanError(shown) { x, y ->
            val (cx, cy) = sourceOf(x, y, uprightWidth, uprightHeight, geometry)
            quadrantColour(cx, cy, width, height)
        }
        assertTrue(error < tolerance(format), "$label: mean error $error")
        val wrong = CaptureGeometry(geometry.rotationDegrees, !geometry.mirrored)
        val wrongError = meanError(shown) { x, y ->
            val (cx, cy) = sourceOf(x, y, uprightWidth, uprightHeight, wrong)
            quadrantColour(cx, cy, width, height)
        }
        assertTrue(wrongError > 40, "$label: the opposite mirror matches too well ($wrongError)")
    }

    /** [bytes] decoded by ImageIO and turned upright as their EXIF orientation says. */
    private fun decodeShown(bytes: ByteArray, format: StillFormat): BufferedImage {
        val stored = ImageIO.read(ByteArrayInputStream(bytes))
        val tiff = if (format == StillFormat.JPEG) ExifReader.fromJpeg(bytes).first else ExifReader.fromPng(bytes).first
        val orientation = MediaOrientation.entries[ExifReader.read(tiff).getValue(0x0112).toInt() - 1]
        val turned = orientation.rotationDegrees % 180 != 0
        val width = if (turned) stored.height else stored.width
        val height = if (turned) stored.width else stored.height
        val shown = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val geometry = CaptureGeometry(orientation.rotationDegrees, orientation.isMirrored)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (sx, sy) = sourceOf(x, y, width, height, geometry)
                shown.setRGB(x, y, stored.getRGB(sx, sy))
            }
        }
        return shown
    }

    /** The mean absolute difference per channel between [image] and [expected], 0 to 255. */
    private fun meanError(image: BufferedImage, expected: (Int, Int) -> Triple<Int, Int, Int>): Double {
        var total = 0L
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                val rgb = image.getRGB(x, y)
                val (r, g, b) = expected(x, y)
                total += abs((rgb shr 16 and 0xFF) - r) + abs((rgb shr 8 and 0xFF) - g) + abs((rgb and 0xFF) - b)
            }
        }
        return total.toDouble() / (image.width * image.height * 3)
    }

    /** How far each format may stray: PNG is lossless; JPEG's 4:2:0 chroma blurs the edges. */
    private fun tolerance(format: StillFormat): Double = if (format == StillFormat.PNG) 0.5 else 6.0

    private fun metadata() = StillMetadata(Instant.parse("2026-12-14T06:30:15Z"))

    private fun tempDir(): File = Files.createTempDirectory("still-capture-test").toFile().also { made += it }

    /** Takes the right to add files away from [folder]: by mode on POSIX, by an ACL on Windows. */
    private fun makeReadOnly(folder: File) {
        val view = Files.getFileAttributeView(folder.toPath(), AclFileAttributeView::class.java)
        if (view == null) {
            folder.setWritable(false)
            return
        }
        val user = FileSystems.getDefault().userPrincipalLookupService
            .lookupPrincipalByName(System.getProperty("user.name"))
        val deny = AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(user)
            .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.WRITE_DATA,
                AclEntryPermission.ADD_SUBDIRECTORY, AclEntryPermission.APPEND_DATA)
            .build()
        view.acl = listOf(deny) + view.acl
    }

    private fun makeWritable(folder: File) {
        val view = Files.getFileAttributeView(folder.toPath(), AclFileAttributeView::class.java)
        if (view == null) {
            folder.setWritable(true)
            return
        }
        view.acl = view.acl.filterNot { it.type() == AclEntryType.DENY }
    }

    private fun canWriteIn(folder: File): Boolean = runCatching {
        File(folder, "probe").also { it.writeBytes(byteArrayOf(1)) }.delete()
    }.getOrDefault(false)
}
