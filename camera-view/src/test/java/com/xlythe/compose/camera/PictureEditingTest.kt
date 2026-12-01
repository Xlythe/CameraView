package com.xlythe.compose.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import com.xlythe.view.camera.MediaTags
import com.xlythe.view.camera.edit.PictureEdits
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever

/** The suspending still from a video, which runs PictureEditor on its own thread. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class PictureEditingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aStillFromAVideoIsWrittenAsAJpeg() {
        val context = RuntimeEnvironment.getApplication()
        val video = video()
        val frame = Bitmap.createBitmap(24, 12, Bitmap.Config.ARGB_8888)
        frame.eraseColor(Color.MAGENTA)
        ShadowMediaMetadataRetriever.addFrame(context, Uri.fromFile(video), 500_000, frame)
        val output = File(folder.root, "still.jpg")

        val written = await(CoroutineScope(Dispatchers.Main).async {
            editVideoFrame(context, Uri.fromFile(video), 500, output, PictureEdits.Builder().build())
        })

        assertEquals(output, written)
        assertEquals(MediaTags.FORMAT_JPEG, MediaTags.open(output).format)
        val still = BitmapFactory.decodeFile(output.absolutePath)
        assertEquals(24, still.width)
        assertEquals(Color.red(Color.MAGENTA).toFloat(), Color.red(still.getPixel(12, 6)).toFloat(), 24f)
        assertEquals(Color.blue(Color.MAGENTA).toFloat(), Color.blue(still.getPixel(12, 6)).toFloat(), 24f)
    }

    @Test
    fun aMomentWithNoFrameThrows() {
        val context = RuntimeEnvironment.getApplication()
        val video = video()
        val output = File(folder.root, "still.jpg")

        val result = CoroutineScope(Dispatchers.Main).async {
            editVideoFrame(context, Uri.fromFile(video), 7_000, output, PictureEdits.Builder().build())
        }
        try {
            await(result)
        } catch (expected: IOException) {
            assertTrue(!output.exists())
            return
        }
        throw AssertionError("Expected the still to fail")
    }

    private fun video(): File {
        val file = File(folder.root, "video.mp4")
        javaClass.classLoader!!.getResourceAsStream("media/chromium_bear_rotate_90.mp4").use { input ->
            file.outputStream().use { output -> input!!.copyTo(output) }
        }
        return file
    }

    /** Runs the main looper until the edit, which reports on it, is done. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> await(deferred: Deferred<T>): T {
        val until = System.currentTimeMillis() + 10_000
        while (!deferred.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        val error = deferred.getCompletionExceptionOrNull()
        if (error != null) {
            throw error
        }
        return deferred.getCompleted()
    }
}
