package com.xlythe.compose.camera

import android.os.Looper
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.suggestionFlow
import com.xlythe.view.camera.v2.FakeCamera2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The suggestions Flow: what's in view now, then each change, and nothing once cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuggestionsFlowTest {
    @Test
    fun theFlowStartsWithWhatIsInViewAndFollowsTheListener() {
        val view = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 1920)
        val heard = mutableListOf<List<Suggestion>>()

        val job = CoroutineScope(Dispatchers.Main).launch {
            view.suggestionFlow().collect { heard += it }
        }
        idle()
        assertEquals(listOf(emptyList<Suggestion>()), heard)

        val suggestion = notify(view)
        idle()
        assertEquals(2, heard.size)
        assertEquals(listOf(suggestion), heard[1])

        job.cancel()
        idle()
        val listeners: List<CameraView.SuggestionListener> =
            ReflectionHelpers.getField(view, "mSuggestionListeners")
        assertTrue("a cancelled collector stops listening", listeners.isEmpty())
        view.release()
    }

    /** Has the view's listeners hear a list with one code in it, as a frame would. */
    private fun notify(view: CameraView): Suggestion {
        val tracker: Any = ReflectionHelpers.getField(view, "mSuggestionTracker")
        val finding = ReflectionHelpers.callConstructor(
            Class.forName("com.xlythe.view.camera.FramingAnalysis\$Finding"),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, Suggestion.DOCUMENT),
            ReflectionHelpers.ClassParameter.from(String::class.java, "document"),
            ReflectionHelpers.ClassParameter.from(FloatArray::class.java,
                floatArrayOf(100f, 100f, 300f, 100f, 300f, 300f, 100f, 300f)),
            ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 1f),
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.xlythe.view.camera.Barcode"), null),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType,
                Suggestion.DOCUMENT_PAGE))
        repeat(2) {
            ReflectionHelpers.callInstanceMethod<Boolean>(tracker, "update",
                ReflectionHelpers.ClassParameter.from(List::class.java, listOf(finding)),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1080))
        }
        ReflectionHelpers.callInstanceMethod<Unit>(view, "notifySuggestions")
        return view.suggestions.single()
    }

    private fun idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}
