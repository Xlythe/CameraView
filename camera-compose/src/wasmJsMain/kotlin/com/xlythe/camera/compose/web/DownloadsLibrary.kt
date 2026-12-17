package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.LibraryReference
import com.xlythe.camera.compose.MediaLibrary
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.extension
import com.xlythe.camera.compose.platformFileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.random.Random

/**
 * The browser's shared library: its downloads, where a page saves a file the user keeps. Each
 * item is saved as a download and kept in the page's files too, which is where it's read back
 * from for as long as the page is open, as a page can't read its downloads.
 */
internal class DownloadsLibrary : MediaLibrary {
    override suspend fun add(path: String, mimeType: MimeType): LibraryReference {
        val name = "${NAME_PREFIX}${Random.nextLong().toULong().toString(16)}.${extensionOf(mimeType)}"
        val kept = FOLDER / name
        platformFileSystem.createDirectories(FOLDER)
        platformFileSystem.copy(path.toPath(), kept)
        val parts = newParts()
        platformFileSystem.source(kept).buffer().use { source ->
            val chunk = ByteArray(CHUNK_BYTES)
            while (true) {
                val read = source.read(chunk, 0, chunk.size)
                if (read < 0) break
                addPart(parts, chunk.toBytesJs(0, read))
            }
        }
        download(parts, mimeType.value, name)
        return LibraryReference(kept.toString())
    }

    override suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit) {
        platformFileSystem.source(reference.value.toPath()).buffer().use { source ->
            val chunk = ByteArray(CHUNK_BYTES)
            while (true) {
                val read = source.read(chunk, 0, chunk.size)
                if (read < 0) break
                consume(chunk.copyOf(read))
            }
        }
    }

    private companion object {
        /** Where the page keeps what it saved. */
        val FOLDER: Path = "/library".toPath()

        /** What each saved file's name starts with, before a random part. */
        const val NAME_PREFIX = "camera-"

        /** The bytes copied at a time. */
        const val CHUNK_BYTES = 1 shl 20

        /** A file name's extension for [mimeType], WebM's included. */
        fun extensionOf(mimeType: MimeType): String =
            if (mimeType.value == "video/webm") "webm" else mimeType.extension
    }
}
