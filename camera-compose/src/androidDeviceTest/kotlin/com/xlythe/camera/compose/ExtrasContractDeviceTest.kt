package com.xlythe.camera.compose

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xlythe.view.camera.MediaTags
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

/**
 * [ExtrasContract] on a device, through camera-view's editor: Android's own decoder reads the gain
 * maps back, from Android 14, and camera-view's metadata reader finds the clips. What each export
 * costs is logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class ExtrasContractDeviceTest : ExtrasContract() {
    override fun withExtras(test: suspend ExtrasScene.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scene = TestExtrasScene(
            TestEditScene({ AndroidPictures(context, it) }) { Log.i(TAG, "$it (${Build.MODEL}, API ${Build.VERSION.SDK_INT})") },
            readsGainMaps = Build.VERSION.SDK_INT >= 34,
            // camera-view writes a HEIF in standard range: Android's HEIF encoder takes no gain map.
            heifKeepsGainMap = false,
            // camera-view turns a clip by writing its header again, which can change its length.
            exactClips = false,
            // This test's readers, not the scene's own, which call these.
            gainMaps = { path -> this@ExtrasContractDeviceTest.gainMapOf(path) },
            clips = { path -> this@ExtrasContractDeviceTest.clipOf(path) },
        )
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }

    /** The gain map Android decodes from the picture at [path], as grey or colour pixels. */
    private fun gainMapOf(path: String): Pixels? {
        if (Build.VERSION.SDK_INT < 34) return null
        val contents = BitmapFactory.decodeFile(path)?.gainmap?.gainmapContents ?: return null
        val argb = IntArray(contents.width * contents.height)
        contents.getPixels(argb, 0, contents.width, 0, 0, contents.width, contents.height)
        if (contents.config == Bitmap.Config.ALPHA_8) {
            for (i in argb.indices) {
                val v = argb[i] ushr 24
                argb[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return Pixels(contents.width, contents.height, argb)
    }

    /** The motion photo's clip camera-view finds in the picture at [path]. */
    private fun clipOf(path: String): ByteArray? {
        val motion = MediaTags.open(File(path)).motionPhoto ?: return null
        return RandomAccessFile(path, "r").use { file ->
            ByteArray(motion.videoLength.toInt()).also {
                file.seek(motion.videoOffset)
                file.readFully(it)
            }
        }
    }

    private companion object {
        /** The log tag measurements go under. */
        const val TAG = "ExtrasContract"
    }
}
