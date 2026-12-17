package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineDispatcher
import okio.FileSystem
import okio.Path

/**
 * The file system media is written to and read from: the system's own, except in the browser,
 * which has none an app can write to, and keeps the files in memory instead.
 */
internal expect val platformFileSystem: FileSystem

/** Where temporary files go on [platformFileSystem]. */
internal expect val platformTemporaryDirectory: Path

/**
 * Where blocking file calls run: a pool of their own, except in the browser, where nothing
 * blocks and every call runs on the page's one thread.
 */
internal expect val ioDispatcher: CoroutineDispatcher
