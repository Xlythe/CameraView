package com.xlythe.camera.compose.media

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertNull

/** The hub a camera's frames pass through to its captures, with `videotestsrc` as a live camera. */
class FrameHubTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun aFrameThatComesAfterTheCameraClosedIsNotKept() = runBlocking {
        val hub = FrameHub(runtime)
        SyntheticCamera(runtime, hub).use { camera ->
            hub.awaitNewest(TIMEOUT_MILLIS)!!.close()
            // The camera closes its captures first, while its stream still hands frames over.
            hub.clear()
            val atClear = camera.delivered
            withTimeout(TIMEOUT_MILLIS) {
                while (camera.delivered < atClear + FRAMES_AFTER) delay(POLL_MILLIS)
            }

            val kept = hub.newest()
            kept?.close()
            assertNull(kept, "a frame that came after the camera closed was kept, and its buffer with it")
        }
    }

    private companion object {
        /** How long a frame may take to come. */
        const val TIMEOUT_MILLIS = 5_000L

        /** How many frames come after the camera closed before the hub is looked at. */
        const val FRAMES_AFTER = 2

        /** How often the frames delivered are counted. */
        const val POLL_MILLIS = 10L
    }
}
