package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

/**
 * The page's files, in memory for as long as the page is open: a browser gives a page no file
 * system of its own, so captures are written here and leave through a [MediaDestination].
 */
internal actual val platformFileSystem: FileSystem by lazy {
    FakeFileSystem().apply {
        emulateUnix()
        createDirectories(TEMPORARY)
    }
}

internal actual val platformTemporaryDirectory: Path
    get() = TEMPORARY

/** The page's one thread: nothing in the browser blocks it. */
internal actual val ioDispatcher: CoroutineDispatcher
    get() = Dispatchers.Default

/** Where [platformTemporaryDirectory] is. */
private val TEMPORARY: Path = "/tmp".toPath()
