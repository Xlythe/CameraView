@file:OptIn(ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import platform.posix.usleep
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the iOS frame path costs a 720p camera at 30 fps in each layout, as the frames reach an
 * analyzer that does nothing: how many of the camera's frames it keeps up with, and the thread time
 * each takes, lock to unlock. Printed, for the numbers; keeping up is checked.
 */
internal class IosFrameCostTest : PlatformTest() {
    @Test
    fun aCameraAt720pKeepsUpInEveryLayout() {
        val modes = listOf(
            FrameOptions(FrameFormat.YUV_420),
            FrameOptions(FrameFormat.BGRA_8888),
            FrameOptions(FrameFormat.YUV_420, maxDimension = 640),
            FrameOptions(FrameFormat.BGRA_8888, maxDimension = 640),
        )
        for (options in modes) {
            val camera = SimulatedCamera(1280, 720, front = false, orientation = 1L)
            try {
                usleep(200_000u)
                val started = camera.source.start(options) { frame -> frame.planes.first().size }
                usleep(500_000u)
                val handed = camera.handed.load()
                val streamed = camera.streamed
                val nanos = camera.handingNanos.load()
                usleep(SECONDS * 1_000_000u)
                val frames = camera.handed.load() - handed
                val streamedNow = camera.streamed - streamed
                val cost = (camera.handingNanos.load() - nanos) / frames.coerceAtLeast(1) / 1000
                started.close()
                println("iOS frames 1280x720 $options: $frames of $streamedNow frames in $SECONDS s, $cost µs each")
                assertTrue(frames >= streamedNow * 9 / 10, "$options: $frames of $streamedNow frames")
            } finally {
                camera.close()
            }
        }
    }

    private companion object {
        /** How long each layout streams for. */
        const val SECONDS = 3u
    }
}
