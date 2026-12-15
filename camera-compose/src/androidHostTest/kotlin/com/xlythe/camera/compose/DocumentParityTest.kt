package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.view.camera.FrameReaders
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The document finder that iOS and the desktop share is camera-view's, which Android runs: on
 * the same pages, cards and receipts, the two find the same corners, as sure of each.
 */
class DocumentParityTest : PlatformTest() {
    @Test
    fun theSharedFinderFindsWhatCameraViewsFinds() {
        val shared = PageFinder()
        val cameraView = FrameReaders.Documents()
        val scenes = listOf(ReadingFixtures.PAGE, ReadingFixtures.CARD, ReadingFixtures.RECEIPT)
            .map { ReadingFixtures.document(it) } + ReadingFixtures.Scene(128)
        for ((index, scene) in scenes.withIndex()) {
            for (turn in listOf(0, 90)) {
                val luma = UprightLuma()
                luma.read(ReadingFixtures.frame(scene, turn).frame)
                val ours = shared.find(luma)
                val theirs = cameraView.find(luma.bytes, luma.width, luma.height)
                if (theirs == null) {
                    assertNull(ours, "scene $index turned $turn")
                    continue
                }
                val found = assertNotNull(ours, "scene $index turned $turn")
                val expected = List(4) {
                    Offset(
                        theirs.corners[2 * it] / luma.width, theirs.corners[2 * it + 1] / luma.height)
                }
                for (i in 0 until 4) {
                    assertTrue(
                        abs(expected[i].x - found.corners[i].x) < 1e-4f &&
                            abs(expected[i].y - found.corners[i].y) < 1e-4f,
                        "scene $index turned $turn: ${found.corners}, not $expected")
                }
                assertEquals(theirs.confidence, found.confidence, 1e-4f)
            }
        }
    }
}
