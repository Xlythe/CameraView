package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.random.Random

/**
 * A shared library that is folders, as it is on the desktop, where a camera app's pictures and
 * videos go in the user's own Pictures and Videos folders. The platform says which folders and
 * what to call each item; this keeps every item whole and never overwrites one already there,
 * though another app saving the same name in the same instant could. A [LibraryReference] here
 * is the item's path.
 */
internal class FolderLibrary(
    /** The file system the folders are on. */
    private val fileSystem: FileSystem,
    /** The folder media of a type goes in, made if it's not there. */
    private val folderFor: (MimeType) -> Path,
    /** The name for a new item of a type, without its extension, such as one from the time. */
    private val nameFor: (MimeType) -> String,
    /** Where blocking file calls run. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : MediaLibrary {
    /** Held while an item's name is picked and taken, so two items can't pick the same one. */
    private val naming = Mutex()

    override suspend fun add(path: String, mimeType: MimeType): LibraryReference {
        val folder = folderFor(mimeType)
        // Copied beside the item and moved into place, so the item is never partial.
        val part = folder / "${Random.nextLong().toULong().toString(16)}.part"
        try {
            withContext(io) {
                fileSystem.createDirectories(folder)
                fileSystem.copy(path.toPath(), part)
            }
            val item = naming.withLock {
                withContext(io) {
                    val item = freeName(folder, nameFor(mimeType), mimeType.extension)
                    fileSystem.atomicMove(part, item)
                    item
                }
            }
            return LibraryReference(item.toString())
        } catch (t: Throwable) {
            runCatching { fileSystem.delete(part, mustExist = false) }
            throw t
        }
    }

    override suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit) =
        readFile(fileSystem, reference.value.toPath(), io, consume)

    /** [name] in [folder], or [name] with a number after it where that's taken. */
    private fun freeName(folder: Path, name: String, extension: String): Path {
        var number = 0
        while (true) {
            val item = folder / (if (number == 0) "$name.$extension" else "$name-$number.$extension")
            if (!fileSystem.exists(item)) return item
            number++
        }
    }
}
