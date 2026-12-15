package com.xlythe.camera.compose

import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory
import platform.Photos.PHPhotosErrorNotEnoughSpace
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Photos as a fake: it holds what's added in memory, and fails as [failAdd] or [failRead] say.
 * Like Photos, it copies the file when it's added.
 */
internal class FakePhotoLibrary(
    /** What the app may do now. */
    var access: LibraryAccess,
) : PhotoLibrarySystem {
    /** An item added: the file it came from, its bytes, and whether it's a video. */
    class Item(
        /** The file it was added from. */
        val path: String,
        /** Its bytes, as they were when added. */
        val bytes: ByteArray,
        /** Whether it was added as a video. */
        val video: Boolean,
    )

    /** What's been added, by identifier. */
    val items = mutableMapOf<String, Item>()

    /** How many times [add] was called, granted or not. */
    var adds = 0

    /** An error code to fail the next adds with, or null to add. */
    var failAdd: Long? = null

    override fun addOnlyAccess(): LibraryAccess = access

    override fun add(path: String, video: Boolean, done: (String?, Long?) -> Unit) {
        adds++
        failAdd?.let {
            done(null, it)
            return
        }
        val identifier = "item-${items.size}/L0/001"
        items[identifier] = Item(path, FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }, video)
        done(identifier, null)
    }

    override fun read(identifier: String, chunk: (ByteArray) -> Unit, done: (Long?) -> Unit) {
        val item = items[identifier]
        if (item == null) {
            done(PhotoLibrarySystem.NOT_FOUND)
            return
        }
        // In two chunks, as PhotoKit hands a resource over in pieces.
        val half = item.bytes.size / 2
        chunk(item.bytes.copyOfRange(0, half))
        chunk(item.bytes.copyOfRange(half, item.bytes.size))
        done(null)
    }
}

class PhotosLibraryTest {
    /** A directory of this test's own, deleted after it. */
    private val directory: Path =
        (NSTemporaryDirectory() + "photos-${Random.nextLong().toULong()}").toPath().also {
            FileSystem.SYSTEM.createDirectories(it)
        }

    @AfterTest
    fun deleteDirectory() {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }

    /** A file of [bytes] in the test's directory. */
    private fun file(name: String, bytes: ByteArray): String {
        val path = directory / name
        FileSystem.SYSTEM.write(path) { write(bytes) }
        return path.toString()
    }

    @Test
    fun withoutAccessNothingIsAddedAndNobodyIsAsked() = runTest {
        val path = file("picture.jpg", byteArrayOf(1, 2, 3))
        for (access in listOf(LibraryAccess.NOT_DETERMINED, LibraryAccess.DENIED, LibraryAccess.RESTRICTED)) {
            val photos = FakePhotoLibrary(access)
            val library = PhotosLibrary(photos)
            assertEquals(access, library.access)

            val failure = assertFailsWith<MediaException> { library.add(path, MimeType.JPEG) }

            assertEquals(MediaFailure.AccessDenied, failure.failure, "$access")
            // Photos asks the user itself when performChanges runs, so it never does.
            assertEquals(0, photos.adds, "$access")
        }
    }

    @Test
    fun withAddOnlyOrFullAccessPicturesAndVideosAreAddedAndReadBack() = runTest {
        for (access in listOf(LibraryAccess.AUTHORIZED, LibraryAccess.LIMITED)) {
            val photos = FakePhotoLibrary(access)
            val library = PhotosLibrary(photos)
            val picture = library.add(file("a.jpg", byteArrayOf(1, 2, 3, 4, 5)), MimeType.JPEG)
            val video = library.add(file("b.mp4", byteArrayOf(9, 8, 7)), MimeType.MP4)

            assertEquals(false, photos.items.getValue(picture.value).video)
            assertEquals(true, photos.items.getValue(video.value).video)
            val read = mutableListOf<Byte>()
            library.read(picture) { read += it.toList() }
            assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), read.toByteArray())
        }
    }

    @Test
    fun photosErrorsBecomeMediaFailures() = runTest {
        val photos = FakePhotoLibrary(LibraryAccess.AUTHORIZED).apply { failAdd = PHPhotosErrorNotEnoughSpace }
        val library = PhotosLibrary(photos)
        assertEquals(
            MediaFailure.StorageFull,
            assertFailsWith<MediaException> { library.add(file("c.jpg", byteArrayOf(1)), MimeType.JPEG) }.failure,
        )
        photos.failAdd = 1L
        assertEquals(
            MediaFailure.IoError,
            assertFailsWith<MediaException> { library.add(file("d.jpg", byteArrayOf(1)), MimeType.JPEG) }.failure,
        )
        assertEquals(
            MediaFailure.NotFound,
            assertFailsWith<MediaException> { library.read(LibraryReference("missing")) {} }.failure,
        )
    }

    @Test
    fun photoKitsAccessIsReadWithoutAPrompt() = runTest {
        // The test runner has never been granted Photos, and reading the status never asks.
        val access = PhKitPhotoLibrary.addOnlyAccess()
        val library = PhotosLibrary(PhKitPhotoLibrary)
        assertEquals(access, library.access)
        if (access != LibraryAccess.AUTHORIZED && access != LibraryAccess.LIMITED) {
            val failure = assertFailsWith<MediaException> {
                library.add(file("e.jpg", byteArrayOf(1)), MimeType.JPEG)
            }
            assertEquals(MediaFailure.AccessDenied, failure.failure)
        }
        println("PHOTOS add-only access in the test runner: $access")
        assertTrue(access in LibraryAccess.entries)
    }
}
