package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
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
import com.xlythe.camera.compose.LocalCameraProvider
import com.xlythe.camera.compose.Viewfinder
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.rememberCameraSession
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Image
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [rememberCameraSession] with no provider given, as an app calls it: the session runs on the
 * desktop provider over this machine's GStreamer device monitor, which lists only the machine's
 * own cameras. A test pattern reaches a session only through the internal provider seam. No
 * camera is opened.
 */
class PlatformCameraProviderDesktopTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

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
    fun theDesktopProviderListsOnlyTheMachinesOwnCameras() {
        var session: CameraSession? = null
        val scene = ImageComposeScene(64, 64, Density(1f)) {
            val remembered = rememberCameraSession()
            SideEffect { session = remembered }
        }
        val os = runtime.platform.os
        val system = DesktopSystem.of(os)
        // A monitor of the test's own, made as the provider makes its.
        val monitor = GstDeviceSource(
            runtime, polling = os == DesktopOs.MACOS, facingOf = system::facing)
        try {
            scene.render()
            val remembered = assertNotNull(session)
            val provider = assertIs<DesktopCameraProvider>(remembered.provider)
            // Every camera it lists is a device the OS's device monitor reports.
            assertIs<GstDeviceSource>(provider.devices)

            val machines = CameraSelection.select(os, system.sandboxed, monitor.records.value)
                .map { it.info }
            awaitTrue { remembered.cameras.value == machines }
            println("$os: rememberCameraSession() lists ${remembered.cameras.value.size} cameras " +
                "${remembered.cameras.value.map { it.name }}, the device monitor " +
                "${monitor.records.value.size} video sources")
            System.getProperty(EXPECTED_CAMERAS)?.toInt()?.let {
                assertEquals(it, remembered.cameras.value.size, "${remembered.cameras.value}")
            }
        } finally {
            monitor.close()
            scene.close()
        }
    }

    @Test
    fun aTestPatternReachesARememberedSessionOnlyThroughTheProviderSeam() {
        val os = runtime.platform.os
        val record = TestPatternDevices.record(
            os, 1, TestPatternDevices.rawCaps(1280 to 720, format = "BGRA"),
            facing = CameraFacing.FRONT)
        // SMPTE bars: white at the left of the frame, blue at the right.
        val devices = TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true pattern=smpte"))
        val patterns = DesktopCameraProvider(GrantedSystem(os), devices, GstStreamFactory(runtime, devices))
        var session: CameraSession? = null
        // The frame's shape, 16:9, so none of it is cropped.
        val scene = ImageComposeScene(320, 180, Density(1f)) {
            CompositionLocalProvider(LocalCameraProvider provides patterns) {
                val remembered = rememberCameraSession()
                SideEffect { session = remembered }
                Viewfinder(remembered, Modifier.fillMaxSize())
            }
        }
        try {
            scene.render()
            val remembered = assertNotNull(session)
            assertSame(patterns, remembered.provider)
            val camera = remembered.cameras.value.single()
            assertIs<CameraSessionState.Open>(runBlocking { remembered.open(camera.id) })

            // Mirrored, for a camera facing the user.
            val shown = renderUntil(scene) { it.pixel(10, 60) != 0 }
            val left = shown.pixel(10, 60)
            val right = shown.pixel(310, 60)
            shown.close()
            assertTrue(isBlue(left), "left ${argb(left)}")
            assertTrue(isWhite(right), "right ${argb(right)}")
        } finally {
            scene.close()
            patterns.close()
        }
        // The call has left, and the session with it.
        assertIs<CameraSessionState.Closed>(assertNotNull(session).state.value)
    }

    /** Waits up to 10 seconds for [condition]. */
    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("Timed out")
            Thread.sleep(20)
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
        /** How many cameras a machine expects to list, where its run names it. */
        const val EXPECTED_CAMERAS = "cameraview.desktop.expectedCameras"

        /** Whether ARGB [color] is SMPTE's white bar, 75% or full. */
        fun isWhite(color: Int): Boolean =
            listOf(16, 8, 0).all { (color ushr it and 0xff) > 0xb0 } && color ushr 24 == 0xff

        /** Whether ARGB [color] is SMPTE's blue bar. */
        fun isBlue(color: Int): Boolean =
            (color and 0xff) > 0xb0 && (color ushr 16 and 0xff) < 0x30 &&
                (color ushr 8 and 0xff) < 0x30
    }
}
