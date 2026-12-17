package com.xlythe.sample.multiplatform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The app on the library's test cameras, as each launcher runs it when asked, where there's no
 * camera: a live viewfinder, a picture, a recording, and the recording played back. On the
 * desktop through GStreamer, and in the iOS simulator through AVFoundation as far as the
 * recording: a video shows there in a UIKit view, which a test without a window can't host.
 * Screens are saved as PNGs in the folder -Psample.screenshots names.
 */
@OptIn(ExperimentalTestApi::class)
class TestCamerasAppTest {
    @Test
    fun theTestCamerasStreamTakeAPictureRecordAndPlayBack() = runComposeUiTest {
        setContent { CameraApp(testCameras = true) }
        waitUntilShown(hasContentDescription("Take a picture") and isEnabled())

        // Live: the bars have moved between two looks a third of a second apart.
        val first = onRoot().captureToImage()
        wait(LOOK_APART)
        val second = onRoot().captureToImage()
        assertFalse(first.samePixels(second), "the viewfinder moves")
        assertTrue(colourful(second), "the viewfinder shows the bars")
        saveScreen(second, "1-viewfinder")

        onNodeWithContentDescription("Take a picture").performClick()
        waitUntilShown(hasContentDescription("Show the last capture"))
        saveScreen(onRoot().captureToImage(), "2-picture-taken")

        onNodeWithContentDescription("Start recording").performClick()
        waitUntilShown(hasContentDescription("Stop recording"))
        wait(RECORDING)
        saveScreen(onRoot().captureToImage(), "3-recording")
        // Once stopped, the recording shows as the last capture, a video.
        if (!showsVideoInTests) return@runComposeUiTest
        onNodeWithContentDescription("Stop recording").performClick()
        waitUntilShown(hasContentDescription("Start recording") and isEnabled())

        // The last capture is the recording now, which plays once through, for about as long
        // as it recorded, and stops at its last frame. The test's queries wait while it plays.
        onNodeWithContentDescription("Show the last capture").performClick()
        waitUntilShown(hasContentDescription("Play") or hasContentDescription("Pause"))
        if (onAllNodes(hasContentDescription("Play")).fetchSemanticsNodes().isNotEmpty()) {
            onNodeWithContentDescription("Play").performClick()
        }
        waitUntilShown(hasContentDescription("Pause"))
        val started = TimeSource.Monotonic.markNow()
        waitUntilShown(hasContentDescription("Play"))
        val played = started.elapsedNow()
        println("SAMPLE playback: played for $played")
        assertTrue(played >= RECORDING / 2, "it played for $played")
        val last = onRoot().captureToImage()
        assertTrue(colourful(last), "the recording shows the bars")
        saveScreen(last, "4-played")
    }

    /** Waits for a node [matcher] matches. */
    private fun ComposeUiTest.waitUntilShown(matcher: SemanticsMatcher) {
        waitUntil(timeoutMillis = TIMEOUT.inWholeMilliseconds) {
            onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Lets [time] pass on the wall clock, which the cameras and the media run on. */
    private fun ComposeUiTest.wait(time: Duration) {
        val start = TimeSource.Monotonic.markNow()
        waitUntil(timeoutMillis = (time + TIMEOUT).inWholeMilliseconds) { start.elapsedNow() >= time }
    }

    /** Whether [image] has a saturated colour at many of its pixels, as the bars do. */
    private fun colourful(image: ImageBitmap): Boolean {
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        val saturated = pixels.count { pixel ->
            val r = pixel ushr 16 and 0xff
            val g = pixel ushr 8 and 0xff
            val b = pixel and 0xff
            maxOf(r, g, b) - minOf(r, g, b) > 0x80
        }
        return saturated > pixels.size / 10
    }

    /** Whether two pictures have the same pixels. */
    private fun ImageBitmap.samePixels(other: ImageBitmap): Boolean {
        if (width != other.width || height != other.height) return false
        val mine = IntArray(width * height).also { readPixels(it) }
        val theirs = IntArray(width * height).also { other.readPixels(it) }
        return mine.contentEquals(theirs)
    }

    private companion object {
        /** How long each step has to show. */
        val TIMEOUT = 20.seconds

        /** How far apart the two looks at the viewfinder are. */
        val LOOK_APART = 350.milliseconds

        /** How long the recording runs. */
        val RECORDING = 2.seconds
    }
}

/** Saves [image] as a PNG called [name] in the folder -Psample.screenshots names, if any. */
internal expect fun saveScreen(image: ImageBitmap, name: String)

/** Whether a video shows in a test's composition, which has no window. */
internal expect val showsVideoInTests: Boolean
