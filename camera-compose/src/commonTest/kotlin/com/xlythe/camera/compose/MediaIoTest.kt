package com.xlythe.camera.compose

import com.xlythe.camera.compose.MediaFixtures.JPEG
import com.xlythe.camera.compose.MediaFixtures.MP4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.FileNotFoundException
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import okio.use
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MediaIoTest {
    private val files = FileSystem.SYSTEM

    /** A folder of the test's own, for the files it names. */
    private val folder: Path = newFolder()

    /** A folder of the test's own, for the temporary files the library makes. */
    private val temporary: Path = newFolder()

    private val library = FakeMediaLibrary()

    private val media = MediaIo(temporaryDirectory = temporary, library = library)

    @AfterTest
    fun deleteFolders() {
        files.deleteRecursively(folder)
        files.deleteRecursively(temporary)
    }

    private fun newFolder(): Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-test-${Random.nextLong().toULong()}")
            .also { FileSystem.SYSTEM.createDirectories(it, mustCreate = true) }

    /** Whether the tests run on Windows, whose files differ from the others' when they're open. */
    private val isWindows = Path.DIRECTORY_SEPARATOR == "\\"

    private fun contentsOf(path: Path): ByteArray = files.read(path) { readByteArray() }

    private fun namesIn(path: Path): List<String> = files.list(path).map { it.name }.sorted()

    /** All of [source]'s bytes, as [MediaIo.read] hands them over. */
    private suspend fun readAll(source: MediaSource?): ByteArray {
        val buffer = Buffer()
        media.read(source ?: error("no source")) { buffer.write(it) }
        return buffer.readByteArray()
    }

    /** Hands [bytes] to [writer] in [pieces] calls. */
    private suspend fun writeInPieces(writer: MediaWriter, bytes: ByteArray, pieces: Int = 3) {
        val size = (bytes.size + pieces - 1) / pieces
        for (start in bytes.indices step size) {
            writer.write(bytes, start, minOf(size, bytes.size - start))
        }
    }

    /**
     * Writes [MP4] to [path] as a muxer does: a placeholder header first, then the rest, then
     * back to the start to fill the header in, which only a file that can be sought allows.
     */
    private fun muxInto(path: String) {
        val file = path.toPath()
        files.write(file) {
            write(ByteArray(8))
            write(MP4, 8, MP4.size - 8)
        }
        files.openReadWrite(file).use { it.write(0, MP4, 0, 8) }
    }

    @Test
    fun aPhotoRoundTripsThroughMemory() = runTest {
        val written = media.write(MediaDestination.Memory, MimeType.JPEG, MediaOrientation.ROTATE_90) {
            writeInPieces(it, JPEG)
        }

        val source = assertIs<MediaSource.Memory>(written.source)
        assertContentEquals(JPEG, source.bytes)
        assertEquals(MimeType.JPEG, written.mimeType)
        assertEquals(MediaOrientation.ROTATE_90, written.orientation)
        assertContentEquals(JPEG, readAll(source))
    }

    @Test
    fun aPhotoRoundTripsThroughAFileAndReplacesTheOneThere() = runTest {
        val photo = folder / "photo.jpg"
        files.write(photo) { writeUtf8("an older photo") }

        val written = media.write(
            MediaDestination.File(photo.toString()), MimeType.JPEG, MediaOrientation.NORMAL,
        ) { writeInPieces(it, JPEG) }

        assertEquals(photo.toString(), assertIs<MediaSource.File>(written.source).path)
        assertContentEquals(JPEG, contentsOf(photo))
        assertEquals(listOf("photo.jpg"), namesIn(folder), "the file written beside it is gone")
        assertContentEquals(JPEG, readAll(written.source))
    }

    @Test
    fun aVideoRoundTripsThroughAFileAndMemory() = runTest {
        val clip = folder / "clip.mp4"

        val inFile = media.writeFile(
            MediaDestination.File(clip.toString()), MimeType.MP4, MediaOrientation.ROTATE_270,
        ) { path -> muxInto(path) }

        assertContentEquals(MP4, contentsOf(clip))
        assertEquals(listOf("clip.mp4"), namesIn(folder))
        assertEquals(MediaOrientation.ROTATE_270, inFile.orientation)

        val inMemory = media.copy(
            inFile.source!!, MediaDestination.Memory, inFile.mimeType, inFile.orientation)
        assertContentEquals(MP4, assertIs<MediaSource.Memory>(inMemory.source).bytes)
        assertContentEquals(MP4, readAll(inMemory.source))

        val muxedToMemory = media.writeFile(
            MediaDestination.Memory, MimeType.MP4, MediaOrientation.NORMAL,
        ) { path -> muxInto(path) }
        assertContentEquals(MP4, assertIs<MediaSource.Memory>(muxedToMemory.source).bytes)
        assertEquals(emptyList(), namesIn(temporary), "the file it was muxed into is gone")
    }

    @Test
    fun aMuxReplacesTheFileThere() = runTest {
        val clip = folder / "clip.mp4"
        files.write(clip) { writeUtf8("an older clip") }

        media.writeFile(MediaDestination.File(clip.toString()), MimeType.MP4, MediaOrientation.NORMAL) {
            path -> muxInto(path)
        }

        assertContentEquals(MP4, contentsOf(clip))
        assertEquals(listOf("clip.mp4"), namesIn(folder))
    }

    @Test
    fun aFileBeingReadIsReplacedWholeOrNotAtAll() = runTest {
        val photo = folder / "photo.jpg"
        files.write(photo) { writeUtf8("an older photo") }

        val result = files.source(photo).buffer().use { reader ->
            val result = runCatching {
                media.write(MediaDestination.File(photo.toString()), MimeType.JPEG, MediaOrientation.NORMAL) {
                    writeInPieces(it, JPEG)
                }
            }
            assertEquals("an older photo", reader.readUtf8(), "the reader reads the older photo whole")
            result
        }

        if (isWindows) {
            // Windows doesn't replace a file that's open without sharing its deletion, which is
            // how the JVM opens a file to read it.
            val failed = assertIs<MediaException>(result.exceptionOrNull())
            assertEquals(MediaFailure.AccessDenied, failed.failure)
            assertEquals("an older photo", files.read(photo) { readUtf8() })
        } else {
            result.getOrThrow()
            assertContentEquals(JPEG, contentsOf(photo))
        }
        assertEquals(listOf("photo.jpg"), namesIn(folder))
    }

    @Test
    fun aVideoToAStreamIsMuxedIntoATemporaryFileAndStreamed() = runTest {
        val streamed = Buffer()
        val progress = mutableListOf<MediaProgress>()

        val written = media.writeFile(
            MediaDestination.Stream { streamed.write(it) },
            MimeType.MP4, MediaOrientation.NORMAL, onProgress = { progress += it },
        ) { path -> muxInto(path) }

        assertNull(written.source)
        assertContentEquals(MP4, streamed.readByteArray())
        assertEquals(MediaProgress(MP4.size.toLong(), MP4.size.toLong()), progress.last())
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun aPhotoToAStreamGoesStraightThroughInOrder() = runTest {
        val chunks = mutableListOf<ByteArray>()

        media.write(MediaDestination.Stream { chunks += it }, MimeType.JPEG, MediaOrientation.NORMAL) {
            writeInPieces(it, JPEG, pieces = 4)
        }

        assertEquals(4, chunks.size)
        assertContentEquals(JPEG, chunks.reduce { a, b -> a + b })
        assertEquals(emptyList(), namesIn(temporary), "nothing is staged for bytes in order")
    }

    @Test
    fun temporaryMediaIsTheLibrarysUntilClosed() = runTest {
        val written = media.write(MediaDestination.Temporary, MimeType.JPEG, MediaOrientation.NORMAL) {
            writeInPieces(it, JPEG)
        }
        val file = assertIs<MediaSource.File>(written.source).path.toPath()

        assertEquals(temporary, file.parent)
        assertTrue(file.name.endsWith(".jpg"))
        assertContentEquals(JPEG, contentsOf(file))

        written.close()
        assertFalse(files.exists(file))
        written.close()
    }

    @Test
    fun theLibraryGetsOnlyAFinishedCopy() = runTest {
        val written = media.write(MediaDestination.Library, MimeType.JPEG, MediaOrientation.NORMAL) {
            writeInPieces(it, JPEG)
        }

        val reference = assertIs<MediaSource.Library>(written.source).reference
        assertEquals(MimeType.JPEG, library.items.getValue(reference).first)
        assertContentEquals(JPEG, readAll(written.source))
        assertEquals(emptyList(), namesIn(temporary))

        val video = media.writeFile(MediaDestination.Library, MimeType.MP4, MediaOrientation.NORMAL) {
            path -> muxInto(path)
        }
        assertContentEquals(MP4, readAll(video.source))
        assertEquals(2, library.items.size)
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun withNoLibraryOnThePlatformItIsNotImplemented() = runTest {
        val noLibrary = MediaIo(temporaryDirectory = temporary, library = null)
        var produced = false

        val write = assertFailsWith<MediaException> {
            noLibrary.write(MediaDestination.Library, MimeType.JPEG, MediaOrientation.NORMAL) {
                produced = true
            }
        }
        val read = assertFailsWith<MediaException> {
            noLibrary.read(MediaSource.Library(LibraryReference("anything"))) {}
        }

        assertEquals(MediaFailure.NotImplemented, write.failure)
        assertEquals(MediaFailure.NotImplemented, read.failure)
        assertFalse(produced, "nothing is encoded for a write that can't land")
        assertEquals(emptyList(), namesIn(temporary))
    }

    /**
     * Starts writing [JPEG] to [destination], cancels the write after its first piece, and
     * returns once the write has wound up.
     */
    private suspend fun TestScope.cancelAfterTheFirstPiece(destination: MediaDestination) {
        val started = CompletableDeferred<Unit>()
        val job = launch {
            media.write(destination, MimeType.JPEG, MediaOrientation.NORMAL) { writer ->
                writer.write(JPEG, 0, 100)
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        started.await()
        job.cancelAndJoin()
    }

    @Test
    fun cancellingAWriteToAFileLeavesTheFileThereAndNothingElse() = runTest {
        val photo = folder / "photo.jpg"
        files.write(photo) { writeUtf8("an older photo") }

        cancelAfterTheFirstPiece(MediaDestination.File(photo.toString()))

        assertEquals("an older photo", files.read(photo) { readUtf8() })
        assertEquals(listOf("photo.jpg"), namesIn(folder))
    }

    @Test
    fun cancellingAWriteToAFileThatWasNotThereLeavesNothing() = runTest {
        cancelAfterTheFirstPiece(MediaDestination.File((folder / "photo.jpg").toString()))

        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun cancellingAWriteAnywhereElseLeavesNothingBehind() = runTest {
        val streamed = Buffer()

        cancelAfterTheFirstPiece(MediaDestination.Temporary)
        cancelAfterTheFirstPiece(MediaDestination.Library)
        cancelAfterTheFirstPiece(MediaDestination.Memory)
        cancelAfterTheFirstPiece(MediaDestination.Stream { streamed.write(it) })

        assertEquals(emptyList(), namesIn(temporary))
        assertTrue(library.items.isEmpty())
        assertEquals(100L, streamed.size, "the stream got only what was written before the cancel")
    }

    @Test
    fun cancellingAMuxLeavesNothingBehind() = runTest {
        val clip = folder / "clip.mp4"
        val started = CompletableDeferred<Unit>()
        val job = launch {
            media.writeFile(MediaDestination.File(clip.toString()), MimeType.MP4, MediaOrientation.NORMAL) {
                path ->
                // Cancelled with its file still open, which it closes as it unwinds.
                files.sink(path.toPath()).buffer().use { file ->
                    file.write(MP4, 0, 100)
                    file.flush()
                    started.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
            }
        }
        started.await()
        job.cancelAndJoin()

        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun aFullDiskFailsTheWriteAndDeletesWhatItWrote() = runTest {
        val disk = MediaIo(FullDiskFileSystem(capacity = 4096), temporary, library)
        val clip = folder / "clip.mp4"
        files.write(clip) { writeUtf8("an older clip") }

        val toFile = assertFailsWith<MediaException> {
            disk.write(MediaDestination.File(clip.toString()), MimeType.MP4, MediaOrientation.NORMAL) {
                writeInPieces(it, MP4)
            }
        }
        val toTemporary = assertFailsWith<MediaException> {
            disk.write(MediaDestination.Temporary, MimeType.MP4, MediaOrientation.NORMAL) {
                writeInPieces(it, MP4)
            }
        }

        assertEquals(MediaFailure.StorageFull, toFile.failure)
        assertIs<IOException>(toFile.cause)
        assertEquals(MediaFailure.StorageFull, toTemporary.failure)
        assertEquals("an older clip", files.read(clip) { readUtf8() })
        assertEquals(listOf("clip.mp4"), namesIn(folder), "the partial file is deleted")
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun aDiskThatFillsOnTheLastFlushStillFailsTheWrite() = runTest {
        // Room for the first 8 KiB the buffer writes, but not for the few bytes closing flushes.
        val disk = MediaIo(FullDiskFileSystem(capacity = 8195), temporary, library)

        val failed = assertFailsWith<MediaException> {
            disk.write(MediaDestination.File((folder / "clip.mp4").toString()), MimeType.MP4,
                MediaOrientation.NORMAL) { it.write(MP4, 0, MP4.size) }
        }

        assertEquals(MediaFailure.StorageFull, failed.failure)
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun aFolderThatIsNotThereIsNotFoundAndGetsNothing() = runTest {
        val missing = folder / "missing" / "photo.jpg"
        var produced = false

        val failed = assertFailsWith<MediaException> {
            media.write(MediaDestination.File(missing.toString()), MimeType.JPEG, MediaOrientation.NORMAL) {
                produced = true
            }
        }

        assertEquals(MediaFailure.NotFound, failed.failure)
        assertFalse(produced)
        assertEquals(emptyList(), namesIn(folder))
    }

    @Test
    fun readingAFileThatIsNotThereIsNotFound() = runTest {
        val failed = assertFailsWith<MediaException> {
            media.read(MediaSource.File((folder / "none.jpg").toString())) {}
        }

        assertEquals(MediaFailure.NotFound, failed.failure)
    }

    @Test
    fun aStreamIsCopiedToAFileToBeSoughtAndAFileIsReadWhereItIs() = runTest {
        val streamed = MediaSource.Stream(flowOf(MP4.copyOfRange(0, 4000), MP4.copyOfRange(4000, MP4.size)))

        val staged = media.asFile(streamed, MimeType.MP4, MediaOrientation.NORMAL)
        val file = assertIs<MediaSource.File>(staged.source).path.toPath()
        assertContentEquals(MP4, contentsOf(file))
        staged.close()
        assertFalse(files.exists(file))

        val clip = folder / "clip.mp4"
        files.write(clip) { write(MP4) }
        val original = MediaSource.File(clip.toString())
        val asIs = media.asFile(original, MimeType.MP4, MediaOrientation.NORMAL)
        assertSame(original, asIs.source)
        asIs.close()
        assertTrue(files.exists(clip), "a file the app owns stays")
    }

    @Test
    fun progressCountsUpToTheSize() = runTest {
        val progress = mutableListOf<MediaProgress>()

        media.copy(MediaSource.Memory(MP4), MediaDestination.File((folder / "clip.mp4").toString()),
            MimeType.MP4, MediaOrientation.NORMAL, onProgress = { progress += it })

        assertTrue(progress.isNotEmpty())
        assertTrue(progress.all { it.totalBytes == MP4.size.toLong() })
        assertEquals(progress.map { it.bytesWritten }.sorted(), progress.map { it.bytesWritten })
        assertEquals(MP4.size.toLong(), progress.last().bytesWritten)
    }

    @Test
    fun platformErrorsMapToFailures() {
        fun failureFor(message: String) = IOException(message).toMediaFailure()

        assertEquals(MediaFailure.StorageFull, failureFor("No space left on device"))
        assertEquals(MediaFailure.StorageFull, failureFor("write failed: ENOSPC (No space left on device)"))
        assertEquals(MediaFailure.StorageFull, failureFor("There is not enough space on the disk"))
        assertEquals(MediaFailure.AccessDenied, failureFor("/x: open failed: EACCES (Permission denied)"))
        assertEquals(MediaFailure.AccessDenied, failureFor("/x: open failed: EROFS (Read-only file system)"))
        assertEquals(MediaFailure.AccessDenied, failureFor("C:\\x (Access is denied)"))
        assertEquals(MediaFailure.AccessDenied, FileNotFoundException("/x (Permission denied)").toMediaFailure())
        assertEquals(MediaFailure.NotFound, FileNotFoundException("/x (No such file or directory)").toMediaFailure())
        assertEquals(MediaFailure.NotFound, failureFor("The system cannot find the path specified"))
        assertEquals(MediaFailure.IoError, failureFor("Broken pipe"))
    }

    @Test
    fun orientationsTurnPixelsAsExifSays() {
        // Where the stored picture's first pixel, and the one after it in its first row, end up
        // in a 4 x 2 picture, as EXIF describes each value: which side row 0 and column 0 are on.
        val expected = mapOf(
            1 to listOf(0 to 0, 1 to 0), // row 0 at the top, column 0 at the left
            2 to listOf(3 to 0, 2 to 0), // top, right
            3 to listOf(3 to 1, 2 to 1), // bottom, right
            4 to listOf(0 to 1, 1 to 1), // bottom, left
            5 to listOf(0 to 0, 0 to 1), // left, top
            6 to listOf(1 to 0, 1 to 1), // right, top
            7 to listOf(1 to 3, 1 to 2), // right, bottom
            8 to listOf(0 to 3, 0 to 2), // left, bottom
        )
        for (orientation in MediaOrientation.entries) {
            fun upright(x: Int, y: Int): Pair<Int, Int> {
                var width = 4
                var height = 2
                var point = x to y
                repeat(orientation.rotationDegrees / 90) {
                    point = (height - 1 - point.second) to point.first
                    width = height.also { height = width }
                }
                return if (orientation.isMirrored) (width - 1 - point.first) to point.second else point
            }
            assertEquals(
                expected.getValue(orientation.exifValue), listOf(upright(0, 0), upright(1, 0)),
                "$orientation")
        }
    }
}
