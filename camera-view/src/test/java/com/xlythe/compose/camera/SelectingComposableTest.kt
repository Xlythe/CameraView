package com.xlythe.compose.camera

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Constraints
import com.xlythe.view.camera.edit.ObjectSelectorForTests
import com.xlythe.view.camera.edit.Selection
import com.xlythe.view.camera.edit.SelectionView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The object selection overlay, composed: the picture's size and the selection reach the view,
 * and a tap on it comes back in the picture's pixels.
 */
@RunWith(RobolectricTestRunner::class)
// Composed at API 34, as the camera composable's tests are, since Compose's own view reaches for
// an InputManager that newer levels no longer have.
@Config(sdk = [34])
class SelectingComposableTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aTapComesBackInThePicturesPixelsAndASelectionIsShown() {
        val taps = mutableListOf<Pair<Float, Float>>()
        val selection = mutableStateOf<Selection?>(null)
        var view: SelectionView? = null
        compose.setContent {
            // 200 by 200 pixels, over a 100 by 100 picture: twice its size.
            ObjectSelection(
                modifier = Modifier.layout { measurable, _ ->
                    val placeable = measurable.measure(Constraints.fixed(200, 200))
                    layout(200, 200) { placeable.place(0, 0) }
                },
                canvasWidth = 100f,
                canvasHeight = 100f,
                selection = selection.value,
                onTap = { x, y -> taps.add(x to y) },
                onView = { view = it },
            )
        }
        compose.waitForIdle()
        val selectionView = requireNotNull(view)
        assertNull(selectionView.selection)

        val now = SystemClock.uptimeMillis()
        selectionView.dispatchTouchEvent(
            MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 50f, 80f, 0))
        selectionView.dispatchTouchEvent(
            MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, 50f, 80f, 0))
        compose.waitForIdle()
        assertEquals(listOf(25f to 40f), taps)

        val picked = loopAroundTheLeftHalf()
        selection.value = picked
        compose.waitForIdle()
        assertSame(picked, selectionView.selection)
    }

    /** A selection made with nothing found in the picture, so the loop itself. */
    private fun loopAroundTheLeftHalf(): Selection {
        val picture = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val selection = ObjectSelectorForTests.blank(picture)
            .selectWithin(floatArrayOf(0f, 0f, 50f, 0f, 50f, 100f, 0f, 100f))
        assertNotNull(selection)
        return selection!!
    }
}
