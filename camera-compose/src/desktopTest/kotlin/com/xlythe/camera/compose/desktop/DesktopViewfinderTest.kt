package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.media.MediaRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Image
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The whole desktop path but the camera's own element: a session opens a test-pattern camera
 * through the provider, the stream runs on the machine's GStreamer, and a [Viewfinder] shows it,
 * rendered by Compose as a window would. No camera is opened.
 */
class DesktopViewfinderTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @Test
    fun aSessionShowsTheCameraInAViewfinderMirroredOnlyForAFrontCamera() = runBlocking {
        for (facing in listOf(CameraFacing.EXTERNAL, CameraFacing.FRONT)) {
            val os = runtime.platform.os
            val record = TestPatternDevices.record(
                os, 1, TestPatternDevices.rawCaps(640 to 480, format = "BGRA"), facing = facing)
            // SMPTE bars: white at the left of the frame, blue at the right.
            val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true pattern=smpte"))
            val provider = DesktopCameraProvider(GrantedSystem(os), devices, GstStreamFactory(runtime, devices))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = CameraSession(provider, scope)
            val scene = ImageComposeScene(320, 240, Density(1f)) {
                Viewfinder(session, Modifier.fillMaxSize())
            }
            try {
                assertIs<CameraSessionState.Open>(session.open(provider.cameras.value.single().id))

                val shown = renderUntil(scene) { it.pixel(10, 60) != 0 }
                val left = shown.pixel(10, 60)
                val right = shown.pixel(310, 60)
                shown.close()

                val mirrored = facing == CameraFacing.FRONT
                assertTrue(if (mirrored) isBlue(left) else isWhite(left), "$facing left ${argb(left)}")
                assertTrue(if (mirrored) isWhite(right) else isBlue(right), "$facing right ${argb(right)}")
            } finally {
                scene.close()
                session.close()
                scope.cancel()
                provider.close()
            }
        }
    }

    /** Renders [scene] until [done] says what it drew is ready, and returns that image. */
    private fun renderUntil(scene: ImageComposeScene, done: (Image) -> Boolean): Image {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            Snapshot.sendApplyNotifications()
            val image = scene.render(System.nanoTime())
            if (done(image)) return image
            image.close()
            Thread.sleep(20)
        }
        fail("Nothing was drawn")
    }

    private companion object {
        /** Whether ARGB [color] is SMPTE's white bar, 75% or full. */
        fun isWhite(color: Int): Boolean =
            listOf(16, 8, 0).all { (color ushr it and 0xff) > 0xb0 } && color ushr 24 == 0xff

        /** Whether ARGB [color] is SMPTE's blue bar. */
        fun isBlue(color: Int): Boolean =
            (color and 0xff) > 0xb0 && (color ushr 16 and 0xff) < 0x30 && (color ushr 8 and 0xff) < 0x30
    }
}
