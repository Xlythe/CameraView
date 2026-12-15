package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSink
import okio.FileNotFoundException
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import okio.buffer
import kotlin.random.Random

/**
 * Writes media to a [MediaDestination] and reads it from a [MediaSource], the same way on every
 * platform, so that each platform brings only what's its own: its encoders and its [library].
 *
 * Every write cleans up after itself. A write that fails or is cancelled deletes the files it
 * made, adds nothing to the library and returns nothing, and its error comes out as a
 * [MediaException], or as the cancellation it was.
 */
internal class MediaIo(
    /** The file system files are written to and read from: the platform's, except in tests. */
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
    /** Where temporary files go. */
    private val temporaryDirectory: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY,
    /** The platform's shared library, or null where the library doesn't reach it yet. */
    private val library: MediaLibrary? = null,
    /** Where blocking file calls run. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Writes the bytes [produce] hands its writer to [destination], for an encoder that makes
     * them in order, such as a picture's. [totalBytes], where known, is what [onProgress]
     * counts towards.
     */
    suspend fun write(
        destination: MediaDestination,
        mimeType: MimeType,
        orientation: MediaOrientation,
        totalBytes: Long? = null,
        onProgress: (MediaProgress) -> Unit = {},
        produce: suspend (MediaWriter) -> Unit,
    ): Media = mappingErrors {
        val progress = Progress(totalBytes, onProgress)
        when (destination) {
            is MediaDestination.File -> {
                val target = destination.path.toPath()
                val part = partFileFor(target)
                writeNewFile(part, progress, produce)
                moveIntoPlace(part, target)
                Media(MediaSource.File(destination.path), mimeType, orientation, release = null)
            }
            MediaDestination.Temporary -> {
                val file = temporaryFile(mimeType)
                writeNewFile(file, progress, produce)
                temporaryMedia(file, mimeType, orientation)
            }
            MediaDestination.Memory -> {
                val buffer = Buffer()
                produce(MediaWriter { bytes, offset, length ->
                    buffer.write(bytes, offset, length)
                    progress.add(length)
                })
                Media(MediaSource.Memory(buffer.readByteArray()), mimeType, orientation, null)
            }
            is MediaDestination.Stream -> {
                produce(MediaWriter { bytes, offset, length ->
                    destination.sink.write(bytes.copyOfRange(offset, offset + length))
                    progress.add(length)
                })
                Media(source = null, mimeType, orientation, release = null)
            }
            MediaDestination.Library -> {
                val library = requireLibrary()
                val file = temporaryFile(mimeType)
                try {
                    writeNewFile(file, progress, produce)
                    addToLibrary(library, file, mimeType, orientation)
                } finally {
                    delete(file)
                }
            }
        }
    }

    /**
     * Has [produce] write a file at the path it's given, and puts that file at [destination], for
     * a muxer that writes its own file and seeks back through it, as a video's does. Where the
     * destination isn't a file, the path is a temporary one, and [onProgress] counts the copy
     * from it.
     */
    suspend fun writeFile(
        destination: MediaDestination,
        mimeType: MimeType,
        orientation: MediaOrientation,
        onProgress: (MediaProgress) -> Unit = {},
        produce: suspend (path: String) -> Unit,
    ): Media = writeFile(destination, mimeType, onProgress) { path ->
        produce(path)
        orientation
    }

    /**
     * [writeFile], for a producer that learns how its media turns upright only once it has
     * written it, as a camera does: [produce] returns that.
     */
    suspend fun writeFile(
        destination: MediaDestination,
        mimeType: MimeType,
        onProgress: (MediaProgress) -> Unit = {},
        produce: suspend (path: String) -> MediaOrientation,
    ): Media = mappingErrors {
        when (destination) {
            is MediaDestination.File -> {
                val target = destination.path.toPath()
                val part = partFileFor(target)
                val orientation = deletingOnFailure(part) {
                    produce(part.toString()).also { moveIntoPlace(part, target) }
                }
                Media(MediaSource.File(destination.path), mimeType, orientation, release = null)
            }
            MediaDestination.Temporary -> {
                val file = temporaryFile(mimeType)
                val orientation = deletingOnFailure(file) { produce(file.toString()) }
                temporaryMedia(file, mimeType, orientation)
            }
            MediaDestination.Library -> {
                val library = requireLibrary()
                val file = temporaryFile(mimeType)
                try {
                    val orientation = produce(file.toString())
                    addToLibrary(library, file, mimeType, orientation)
                } finally {
                    delete(file)
                }
            }
            MediaDestination.Memory, is MediaDestination.Stream -> {
                val file = temporaryFile(mimeType)
                try {
                    val orientation = produce(file.toString())
                    copy(MediaSource.File(file.toString()), destination, mimeType, orientation, onProgress)
                } finally {
                    delete(file)
                }
            }
        }
    }

    /** How large the file at [path] is now, in bytes, or null where there's none. */
    suspend fun sizeOf(path: String): Long? =
        withContext(io) { runCatching { fileSystem.metadataOrNull(path.toPath())?.size }.getOrNull() }

    /**
     * A new, empty folder in the temporary folder, for files a platform writes before they're
     * moved where they go.
     */
    suspend fun temporaryFolder(): String = mappingErrors {
        val folder = temporaryDirectory / "camera-${randomName()}"
        withContext(io) { fileSystem.createDirectory(folder, mustCreate = true) }
        folder.toString()
    }

    /**
     * Deletes the folder at [path] and everything in it. Not suspending, so it still runs in a
     * coroutine that's been cancelled, and best effort, as it runs only to clean up.
     */
    fun deleteFolder(path: String) {
        runCatching { fileSystem.deleteRecursively(path.toPath(), mustExist = false) }
    }

    /** Copies the file at [from] into a new file at [to]. */
    suspend fun copyFile(from: String, to: String): Unit = mappingErrors {
        withContext(io) { fileSystem.copy(from.toPath(), to.toPath()) }
    }

    /** Deletes the file at [path], if it's there, as cleanup does. */
    fun deleteFile(path: String) {
        delete(path.toPath())
    }

    /** Hands the bytes of [source] to [consume], in order. */
    suspend fun read(source: MediaSource, consume: suspend (ByteArray) -> Unit): Unit = mappingErrors {
        when (source) {
            is MediaSource.File -> readFile(fileSystem, source.path.toPath(), io, consume)
            is MediaSource.Memory -> consume(source.bytes.copyOf())
            is MediaSource.Stream -> source.chunks.collect { consume(it) }
            is MediaSource.Library -> requireLibrary().read(source.reference, consume)
        }
    }

    /** Copies [source] to [destination]. */
    suspend fun copy(
        source: MediaSource,
        destination: MediaDestination,
        mimeType: MimeType,
        orientation: MediaOrientation,
        onProgress: (MediaProgress) -> Unit = {},
    ): Media = write(destination, mimeType, orientation, sizeOf(source), onProgress) { writer ->
        read(source) { chunk -> writer.write(chunk, 0, chunk.size) }
    }

    /**
     * [source] as a file, for a reader that seeks, such as a video player or an editor. A file is
     * read where it is; anything else is copied to a temporary file, which closing the returned
     * [Media] deletes.
     */
    suspend fun asFile(source: MediaSource, mimeType: MimeType, orientation: MediaOrientation): Media =
        when (source) {
            is MediaSource.File -> Media(source, mimeType, orientation, release = null)
            else -> copy(source, MediaDestination.Temporary, mimeType, orientation)
        }

    /** The size of [source] in bytes, where it's known before reading it. */
    private suspend fun sizeOf(source: MediaSource): Long? = when (source) {
        is MediaSource.File ->
            withContext(io) { fileSystem.metadataOrNull(source.path.toPath())?.size }
        is MediaSource.Memory -> source.bytes.size.toLong()
        is MediaSource.Stream, is MediaSource.Library -> null
    }

    /** Writes what [produce] hands its writer to a new file at [path], deleting it on failure. */
    private suspend fun writeNewFile(
        path: Path,
        progress: Progress,
        produce: suspend (MediaWriter) -> Unit,
    ) {
        val sink: BufferedSink = withContext(io) { fileSystem.sink(path, mustCreate = true).buffer() }
        deletingOnFailure(path, closing = sink) {
            produce(MediaWriter { bytes, offset, length ->
                withContext(io) { sink.write(bytes, offset, length) }
                progress.add(length)
            })
            // Closing flushes the last bytes, so a full disk can still fail it.
            withContext(io) { sink.close() }
        }
    }

    /** Runs [block], and if it fails or is cancelled, closes [closing] and deletes [path]. */
    private inline fun <T> deletingOnFailure(path: Path, closing: BufferedSink? = null, block: () -> T): T =
        try {
            block()
        } catch (t: Throwable) {
            closing?.let { runCatching { it.close() } }
            delete(path)
            throw t
        }

    /** Moves a finished [part] file over [target], in one step, so [target] is never partial. */
    private suspend fun moveIntoPlace(part: Path, target: Path) {
        deletingOnFailure(part) { withContext(io) { fileSystem.atomicMove(part, target) } }
    }

    private suspend fun addToLibrary(
        library: MediaLibrary,
        file: Path,
        mimeType: MimeType,
        orientation: MediaOrientation,
    ): Media = Media(
        MediaSource.Library(library.add(file.toString(), mimeType)), mimeType, orientation, null)

    private fun temporaryMedia(file: Path, mimeType: MimeType, orientation: MediaOrientation) =
        Media(MediaSource.File(file.toString()), mimeType, orientation, release = { delete(file) })

    private fun requireLibrary(): MediaLibrary =
        library ?: throw MediaException(MediaFailure.NotImplemented)

    /**
     * A new file beside [target] to write into before it's moved into place. Beside it, so the
     * move stays on one file system and can be a rename; named at random, so writes to one
     * target can't meet.
     */
    private fun partFileFor(target: Path): Path {
        val name = "${target.name}.${randomName()}.part"
        return target.parent?.div(name) ?: name.toPath()
    }

    private fun temporaryFile(mimeType: MimeType): Path =
        temporaryDirectory / "camera-${randomName()}.${mimeType.extension}"

    /**
     * Deletes [path], if it's there. Not suspending, so it still runs in a coroutine that's
     * been cancelled, and best effort, as it runs only to clean up.
     */
    private fun delete(path: Path) {
        runCatching { fileSystem.delete(path, mustExist = false) }
    }

    /** Runs [block], turning an I/O error into a [MediaException] that says what kind it was. */
    private inline fun <T> mappingErrors(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw MediaException(e.toMediaFailure(), e)
        }

    /** Counts the bytes written and reports each step to [onProgress]. */
    private class Progress(
        /** What the count goes towards, where it's known. */
        private val totalBytes: Long?,
        /** Where each step goes. */
        private val onProgress: (MediaProgress) -> Unit,
    ) {
        /** The bytes written so far. */
        private var written = 0L

        fun add(bytes: Int) {
            written += bytes
            onProgress(MediaProgress(written, totalBytes))
        }
    }

    private companion object {
        fun randomName(): String = Random.nextLong().toULong().toString(16)
    }
}

/** How much a read of a file takes at once. */
private const val CHUNK_BYTES = 64 * 1024

/** Hands the bytes of the file at [path] to [consume], in order, reading on [io]. */
internal suspend fun readFile(
    fileSystem: FileSystem,
    path: Path,
    io: CoroutineDispatcher,
    consume: suspend (ByteArray) -> Unit,
) {
    val file = withContext(io) { fileSystem.source(path).buffer() }
    try {
        while (true) {
            val chunk = withContext(io) {
                val buffer = ByteArray(CHUNK_BYTES)
                val read = file.read(buffer)
                if (read < 0) null else buffer.copyOf(read)
            } ?: break
            consume(chunk)
        }
    } finally {
        file.close()
    }
}

/**
 * Takes the bytes of a write, in order, one call at a time. The bytes are copied before it
 * returns, so the caller may reuse its array.
 */
internal fun interface MediaWriter {
    /** Writes [length] bytes of [bytes] from [offset]. */
    suspend fun write(bytes: ByteArray, offset: Int, length: Int)
}

/** A platform's shared photo and video library, which each platform's implementation provides. */
internal interface MediaLibrary {
    /**
     * Adds a copy of the file at [path], of type [mimeType], to the library, and names the new
     * item. The file stays the caller's.
     */
    suspend fun add(path: String, mimeType: MimeType): LibraryReference

    /** Hands the bytes of [reference] to [consume], in order. */
    suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit)
}

/** The file name extension for media of this type, for the files the library names. */
internal val MimeType.extension: String
    get() = when (this) {
        MimeType.JPEG -> "jpg"
        MimeType.HEIC -> "heic"
        MimeType.DNG -> "dng"
        MimeType.MP4 -> "mp4"
        MimeType.QUICKTIME -> "mov"
        // The desktop's lossless pictures, which no shared constant names yet.
        MimeType("image/png") -> "png"
        else -> "bin"
    }

/** The EXIF orientation tag's value for this orientation, 1 to 8. */
internal val MediaOrientation.exifValue: Int
    get() = ordinal + 1

/**
 * What kind of failure this was. The platforms say so only in their messages, so this reads
 * them: POSIX's on Android, iOS, macOS and Linux, and Windows' in English. Anything else is an
 * [MediaFailure.IoError].
 */
internal fun IOException.toMediaFailure(): MediaFailure {
    val text = message.orEmpty().lowercase()
    val type = this::class.simpleName.orEmpty()
    return when {
        "no space left" in text || "not enough space" in text -> MediaFailure.StorageFull
        "permission denied" in text || "read-only file system" in text ||
            "access is denied" in text || "operation not permitted" in text ||
            type == "AccessDeniedException" -> MediaFailure.AccessDenied
        this is FileNotFoundException || "no such file" in text ||
            "cannot find the path" in text || "cannot find the file" in text ||
            type == "NoSuchFileException" -> MediaFailure.NotFound
        else -> MediaFailure.IoError
    }
}
