package com.xlythe.camera.compose

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith

/**
 * [EditContract] on a device, through camera-view's editor, the reference the other platforms
 * are held to. What each export costs is logged under [TAG].
 */
@RunWith(AndroidJUnit4::class)
class EditContractDeviceTest : EditContract() {
    override fun withPictures(test: suspend EditScene.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scene = TestEditScene({ AndroidPictures(context, it) }) { Log.i(TAG, "$it (${Build.MODEL}, API ${Build.VERSION.SDK_INT})") }
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }

    private companion object {
        /** The log tag measurements go under. */
        const val TAG = "EditContract"
    }
}
