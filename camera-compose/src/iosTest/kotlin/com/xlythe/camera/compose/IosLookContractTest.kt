@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import com.xlythe.camera.compose.Devices.wide
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.CoreVideo.CVPixelBufferRelease
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The shared look contract on iOS: the provider's own open and the session's own commands, a
 * camera whose session streams a picture of four colours live through its one video data
 * output, Core Image grading the frames the preview shows and the recording takes, and a
 * stand-in photo pipeline that encodes the same picture with ImageIO for Core Image to grade.
 * The preview is read as the look's layer was last given it, and the recording through
 * AVFoundation's own reader. Where Core Image can't draw, the camera says it draws no look.
 */
class IosLookContractTest : LookContract() {
    @Test
    fun aLookAndOverlaysAreSupportedWhereCoreImageDraws() = withCamera { _, capabilities, _, _ ->
        val expected = if (CoreImageEffects.available) Capability.Supported(Unit) else Capability.Unsupported
        assertEquals(expected, capabilities.look)
        assertEquals(expected, capabilities.overlays)
    }

    @Test
    fun aLookTakesTheFramesOnlyWhileItsSetAndTheCameraIsOpen() = withCamera { session, _, _, output ->
        val look = Look(lut = ColorLut.parseCube("LUT_3D_SIZE 2\n" + "0.2 0.6 0.9\n".repeat(8)))
        assertFalse(output.isAdded, "no frames are taken before a look is set")
        session.setLook(look)
        delay(SETTLE_MILLIS)
        // Where Core Image can't draw, the look is drawn nowhere and takes no frames.
        assertEquals(CoreImageEffects.available, output.isAdded, "the frames are taken while a look is drawn")
        session.setLook(null)
        delay(SETTLE_MILLIS)
        assertFalse(output.isAdded, "the frames are let go once the look is")
        session.setLook(look)
        delay(SETTLE_MILLIS)
        session.close()
        delay(SETTLE_MILLIS)
        assertFalse(output.isAdded, "the frames are let go once the camera closes")
        val preview = assertIs<IosCameraPreview?>(session.preview.value)
        assertNull(preview?.effectsFrame(), "the last graded frame is let go")
    }

    @Test
    fun overlaysTakeTheFramesOnlyWhileTheyreSet() = withCamera { session, _, _, output ->
        val overlay = CameraOverlay(ImageBitmap(4, 4), Rect(0.1f, 0.1f, 0.4f, 0.4f))
        session.setOverlays(listOf(overlay))
        delay(SETTLE_MILLIS)
        assertEquals(CoreImageEffects.available, output.isAdded, "the frames are taken while overlays are drawn")
        // A look that grades nothing leaves the overlays drawn.
        session.setLook(Look(intensity = 0f))
        delay(SETTLE_MILLIS)
        assertEquals(CoreImageEffects.available, output.isAdded, "the overlays stay drawn without a grade")
        session.setOverlays(emptyList())
        delay(SETTLE_MILLIS)
        assertFalse(output.isAdded, "the frames are let go once nothing is drawn")
    }

    @Test
    fun aBackgroundTakesTheFramesOnlyWhileItsSet() = withCamera { session, capabilities, _, output ->
        val expected = if (CoreImageEffects.available) Capability.Supported(Unit) else Capability.Unsupported
        assertEquals(expected, capabilities.background)
        session.setBackground(CameraBackground.color(Color.Green))
        delay(SETTLE_MILLIS)
        assertEquals(CoreImageEffects.available, output.isAdded, "the frames are taken while a background is drawn")
        session.setBackground(null)
        delay(SETTLE_MILLIS)
        assertFalse(output.isAdded, "the frames are let go once it's off")
    }

    override fun withLookCamera(test: suspend LookScene.() -> Unit) {
        if (!drawsHere("contract")) return
        withCamera { cameraSession, cameraCapabilities, folder, _ ->
            object : LookScene {
                override val session = cameraSession
                override val capabilities = cameraCapabilities
                override fun file(name: String): String = (folder / name).toString()
                override suspend fun stream(millis: Long) = delay(millis)

                override suspend fun previewPixels(): Pixels {
                    val preview = assertIs<IosCameraPreview>(cameraSession.preview.value)
                    // Without a look or overlays, AVFoundation's own layer shows the camera's
                    // frames as they are.
                    if (cameraSession.look.value == null && cameraSession.overlays.value.isEmpty() &&
                        cameraSession.background.value == null
                    ) {
                        return scene()
                    }
                    val frame = assertNotNull(preview.effectsFrame(), "a drawn frame shown")
                    try {
                        return pixelsOf(frame)
                    } finally {
                        CVPixelBufferRelease(frame)
                    }
                }

                override fun picturePixels(path: String): Pixels {
                    val rows = readImage(FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }).upright
                    val width = rows[0].size
                    return Pixels(width, rows.size, IntArray(rows.size * width) {
                        OPAQUE or rows[it / width][it % width]
                    })
                }

                override suspend fun recordingPixels(path: String): Pixels = middleFrameOf(path)

                // The camera's segmenter is a stand-in that always finds the person there.
                override fun findPersonOnTheLeft() {}

                override fun report(test: String, vararg fields: Pair<String, Any?>) {
                    println(
                        "look-contract platform=ios test=$test " +
                            fields.joinToString(" ") { (name, value) -> "$name=$value" })
                }
            }.test()
        }
    }

    /**
     * Opens the camera, whose frames stream for as long as [test] runs, and runs [test] with its
     * session, what it can do, the folder its files go in and its session's video data output.
     */
    private fun withCamera(
        test: suspend (CameraSession, CameraCapabilities, Path, FakeVideoDataOutput) -> Unit,
    ) = runBlocking {
        val folder = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "looks-${NSUUID().UUIDString}"
        FileSystem.SYSTEM.createDirectories(folder)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val output = FakeVideoDataOutput()
        val streaming = output.streamLive(scope, WIDTH, HEIGHT, Stamps()) { x, y ->
            quadrantColour(x, y, WIDTH, HEIGHT)
        }
        val system = FakeCaptureSystem(listOf(wide)).apply {
            nextVideo = { SharedVideoOutput(output, dispatchQueue("test.analysis")) }
        }
        val provider = IosCameraProvider(
            system,
            queue = { it() },
            main = { it() },
            library = null,
            newCapture = { control, view ->
                IosCameraCapture(
                    FakePhotoOutput(width = WIDTH, height = HEIGHT), control::recordingOutputs, view,
                    hasMicrophone = false, io = MediaIo(temporaryDirectory = folder))
            },
            // A test binary has no app whose interface UIKit could read.
            interfaceOrientation = object : InterfaceOrientation {
                override val value = PORTRAIT

                override fun follow() = AutoCloseable {}
            },
            // The simulator has no Vision segmenter; the person is where the test says.
            mattes = { PersonOnTheLeft() },
            matteAvailability = { Capability.Supported(Unit) },
        ).also { it.watch() }
        val session = CameraSession(provider, scope, io = MediaIo(temporaryDirectory = folder))
        try {
            val open = assertIs<CameraSessionState.Open>(session.open(provider.cameras.value.first().id))
            test(session, open.capabilities, folder, output)
        } finally {
            session.close()
            streaming.cancel()
            scope.cancel()
            FileSystem.SYSTEM.deleteRecursively(folder)
        }
    }

    private companion object {
        /** The frames' width. */
        const val WIDTH = 320

        /** The frames' height. */
        const val HEIGHT = 240

        /** How long a change takes to reach the camera's session, at most. */
        const val SETTLE_MILLIS = 300L

        /** UIInterfaceOrientationPortrait. */
        const val PORTRAIT = 1L

        /** An opaque alpha, as ARGB. */
        const val OPAQUE = 0xFF shl 24

        /** The camera's frame as it streams it. */
        fun scene() = Pixels(WIDTH, HEIGHT, IntArray(WIDTH * HEIGHT) {
            OPAQUE or quadrantColour(it % WIDTH, it / WIDTH, WIDTH, HEIGHT)
        })
    }
}
