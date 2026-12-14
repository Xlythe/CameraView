package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Image
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [rememberCameraSession] with no provider given, as an app calls it: the session runs on the
 * desktop provider over this machine's GStreamer, with test patterns standing in for cameras
 * where a test names them. No camera is opened.
 */
class PlatformCameraProviderDesktopTest {
    @AfterTest
    fun clearPatterns() {
        System.clearProperty(PatternDevices.PROPERTY)
    }

    @Test
    fun aRememberedSessionRunsOnTheDesktopProviderAndKeepsIt() {
        val sessions = mutableListOf<CameraSession>()
        var round by mutableStateOf(0)
        val scene = ImageComposeScene(64, 64, Density(1f)) {
            // Read, so each round recomposes the call.
            round.let { }
            val session = rememberCameraSession()
            SideEffect { sessions += session }
        }
        try {
            scene.render()
            round++
            Snapshot.sendApplyNotifications()
            scene.render()

            assertTrue(sessions.size >= 2, "Composed ${sessions.size} times")
            assertSame(sessions.first(), sessions.last())
            val provider = assertIs<DesktopCameraProvider>(sessions.last().provider)
            assertSame(provider.cameras, sessions.last().cameras)
        } finally {
            scene.close()
        }
    }

    @Test
    fun aTestPatternStreamsThroughARememberedSessionIntoTheViewfinder() {
        System.setProperty(PatternDevices.PROPERTY, "smpte")
        var session: CameraSession? = null
        // The frame's shape, 16:9, so none of it is cropped.
        val scene = ImageComposeScene(320, 180, Density(1f)) {
            val remembered = rememberCameraSession()
            SideEffect { session = remembered }
            Viewfinder(remembered, Modifier.fillMaxSize())
        }
        try {
            scene.render()
            val remembered = assertNotNull(session)
            // The pattern in place of the machine's cameras, which aren't listed.
            val camera = remembered.cameras.value.single()
            assertEquals("Test pattern (smpte)", camera.name)
            assertEquals(CameraFacing.FRONT, camera.facing)

            val opened = runBlocking { remembered.open(camera.id) }
            assertIs<CameraSessionState.Open>(opened)
            assertEquals(1920, opened.format.resolution.width)

            // SMPTE bars: white at the left of the frame and blue at the right, mirrored for a
            // camera facing the user.
            val shown = renderUntil(scene) { it.pixel(10, 60) != 0 }
            val left = shown.pixel(10, 60)
            val right = shown.pixel(310, 60)
            shown.close()
            assertTrue(isBlue(left), "left ${argb(left)}")
            assertTrue(isWhite(right), "right ${argb(right)}")
        } finally {
            scene.close()
        }
        // The call has left, and the session with it.
        assertIs<CameraSessionState.Closed>(assertNotNull(session).state.value)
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
            (color and 0xff) > 0xb0 && (color ushr 16 and 0xff) < 0x30 &&
                (color ushr 8 and 0xff) < 0x30
    }
}
