@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.NSThread
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * [PlaybackContract] through AVFoundation on the simulator: AVPlayer, AVAssetImageGenerator and
 * ImageIO on the shared corpus. AVPlayer's layer can't be read back, so the frames a player shows
 * are checked through the generator's frames at the same times instead. Videos play without their
 * sound: the test's process on the simulator has none to play to, and AVPlayer fails a file with
 * a sound track there.
 */
class IosPlaybackContractTest : PlaybackContract() {
    override fun withMedia(test: suspend PlaybackScene.() -> Unit) = runBlocking {
        val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "playback-${NSUUID().UUIDString}"
        FileSystem.SYSTEM.createDirectories(folder)
        try {
            object : PlaybackScene {
                override val platform = IosMedia(MediaIo(temporaryDirectory = folder), sound = false)
                override fun file(name: String, bytes: ByteArray): String {
                    val path = folder / name
                    FileSystem.SYSTEM.write(path) { write(bytes) }
                    return path.toString()
                }
                override suspend fun <T> onPlayerThread(block: () -> T): T = block()
                override suspend fun idle(millis: Long) {
                    if (!NSThread.isMainThread) return delay(millis)
                    // The players' notifications and timers run on the main run loop, which the
                    // test, on the main thread, runs while it waits.
                    val end = TimeSource.Monotonic.markNow() + millis.milliseconds
                    while (end.hasNotPassedNow()) {
                        NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.005))
                    }
                }
                override suspend fun show(player: VideoPlayer, size: IntSize) = Unit
                override suspend fun shownFrame(player: VideoPlayer): ImageBitmap? = null
            }.test()
        } finally {
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }
}
