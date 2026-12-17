package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.FileSystem
import okio.Path

internal actual val platformFileSystem: FileSystem
    get() = FileSystem.SYSTEM

internal actual val platformTemporaryDirectory: Path
    get() = FileSystem.SYSTEM_TEMPORARY_DIRECTORY

internal actual val ioDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO
