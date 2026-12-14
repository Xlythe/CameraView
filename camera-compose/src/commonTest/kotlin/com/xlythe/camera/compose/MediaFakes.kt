package com.xlythe.camera.compose

import okio.Buffer
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.Sink
import okio.Timeout

/** A shared library that keeps what's added to it in memory. */
internal class FakeMediaLibrary : MediaLibrary {
    /** Each item added, by reference, with its type and bytes. */
    val items = mutableMapOf<LibraryReference, Pair<MimeType, ByteArray>>()

    override suspend fun add(path: String, mimeType: MimeType): LibraryReference {
        val reference = LibraryReference("fake://${items.size}")
        items[reference] = mimeType to FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }
        return reference
    }

    override suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit) {
        val (_, bytes) = items[reference] ?: throw MediaException(MediaFailure.NotFound)
        consume(bytes.copyOf())
    }
}

/**
 * The real file system on a disk that fills up after [capacity] bytes: a write that doesn't fit
 * writes what does and then fails as a full disk does, leaving a partial file behind.
 */
internal class FullDiskFileSystem(
    /** The bytes there's room for, across every file. */
    private val capacity: Long,
) : ForwardingFileSystem(FileSystem.SYSTEM) {
    /** The bytes written so far. */
    private var used = 0L

    override fun sink(file: Path, mustCreate: Boolean): Sink {
        val delegate = super.sink(file, mustCreate)
        return object : Sink {
            override fun write(source: Buffer, byteCount: Long) {
                val fits = minOf(byteCount, capacity - used)
                if (fits > 0) {
                    delegate.write(source, fits)
                    used += fits
                }
                if (fits < byteCount) throw IOException("No space left on device")
            }

            override fun flush() = delegate.flush()

            override fun timeout(): Timeout = delegate.timeout()

            override fun close() = delegate.close()
        }
    }
}
