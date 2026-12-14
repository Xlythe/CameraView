package com.xlythe.camera.compose

import com.xlythe.camera.compose.MediaFixtures.JPEG
import com.xlythe.camera.compose.MediaFixtures.MP4
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class FolderLibraryTest {
    private val files = FileSystem.SYSTEM

    /** The user's folders, a fresh one per test. */
    private val home: Path =
        (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "camera-compose-test-${Random.nextLong().toULong()}")
            .also { files.createDirectories(it, mustCreate = true) }

    private val temporary: Path = (home / "tmp").also { files.createDirectories(it) }

    private val library = FolderLibrary(
        files,
        folderFor = { if (it == MimeType.MP4) home / "Videos" else home / "Pictures" },
        nameFor = { "IMG_20261213_153000" },
    )

    private val media = MediaIo(temporaryDirectory = temporary, library = library)

    @AfterTest
    fun deleteFolders() {
        files.deleteRecursively(home)
    }

    private fun namesIn(path: Path): List<String> = files.list(path).map { it.name }.sorted()

    @Test
    fun picturesAndVideosGoInTheirFoldersAndNothingIsOverwritten() = runTest {
        files.createDirectories(home / "Pictures")
        files.write(home / "Pictures" / "IMG_20261213_153000.jpg") { writeUtf8("the user's own") }

        val photo = media.write(MediaDestination.Library, MimeType.JPEG, MediaOrientation.NORMAL) {
            it.write(JPEG, 0, JPEG.size)
        }
        val video = media.writeFile(MediaDestination.Library, MimeType.MP4, MediaOrientation.NORMAL) {
            files.write(it.toPath()) { write(MP4) }
        }

        assertEquals(
            listOf("IMG_20261213_153000-1.jpg", "IMG_20261213_153000.jpg"), namesIn(home / "Pictures"))
        assertEquals("the user's own", files.read(home / "Pictures" / "IMG_20261213_153000.jpg") { readUtf8() })
        assertEquals(listOf("IMG_20261213_153000.mp4"), namesIn(home / "Videos"))
        assertEquals(
            (home / "Pictures" / "IMG_20261213_153000-1.jpg").toString(),
            assertIs<MediaSource.Library>(photo.source).reference.value)
        val read = Buffer()
        media.read(video.source!!) { read.write(it) }
        assertContentEquals(MP4, read.readByteArray())
        assertEquals(emptyList(), namesIn(temporary))
    }

    @Test
    fun itemsAddedAtOnceTakeNamesOfTheirOwn() = runTest {
        val added = List(5) {
            async {
                media.write(MediaDestination.Library, MimeType.JPEG, MediaOrientation.NORMAL) {
                    it.write(JPEG, 0, JPEG.size)
                }
            }
        }.awaitAll()

        assertEquals(5, added.map { (it.source as MediaSource.Library).reference }.toSet().size)
        assertEquals(5, namesIn(home / "Pictures").size)
    }

    @Test
    fun aFailedAddLeavesNothingInTheFolder() = runTest {
        assertFailsWith<IOException> {
            library.add((home / "missing.jpg").toString(), MimeType.JPEG)
        }

        assertEquals(emptyList(), namesIn(home / "Pictures"))
    }
}
