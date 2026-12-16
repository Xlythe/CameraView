package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertTrue

/** Where camera-view's outputs put an overlay: on the part of each the view shows. */
@RunWith(AndroidJUnit4::class)
@Config(minSdk = 21)
class CameraViewOverlayTest {
    @Test
    fun aWiderOutputShowsItsMiddleAcross() {
        // A 9:16 preview in a narrower view, as camera-view fills its view.
        assertNear(Rect(0.1f, 0f, 0.9f, 1f), shownPart(720, 1280, 0.45f))
    }

    @Test
    fun aTallerOutputShowsItsMiddleDown() {
        assertNear(Rect(0f, 1f / 6f, 1f, 5f / 6f), shownPart(1200, 1200, 1.5f))
    }

    @Test
    fun anOutputCutToTheViewShowsAllOfIt() {
        // A capture, which camera-view cuts to what the view shows.
        assertNear(Rect(0f, 0f, 1f, 1f), shownPart(576, 1280, 0.45f))
    }

    @Test
    fun aViewNotYetLaidOutShowsAllOfIt() {
        assertNear(Rect(0f, 0f, 1f, 1f), shownPart(720, 1280, 0f))
    }

    private fun assertNear(expected: Rect, actual: Rect) {
        val off = maxOf(
            abs(expected.left - actual.left), abs(expected.top - actual.top),
            abs(expected.right - actual.right), abs(expected.bottom - actual.bottom))
        assertTrue(off < 1e-4f, "$expected, not $actual")
    }
}
