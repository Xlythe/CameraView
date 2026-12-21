package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.WebCameraProvider
import com.xlythe.camera.compose.web.WebPreview
import com.xlythe.camera.compose.web.addPart
import com.xlythe.camera.compose.web.blobUrl
import com.xlythe.camera.compose.web.newParts
import com.xlythe.camera.compose.web.revokeUrl
import com.xlythe.camera.compose.web.runsTwoCameras
import com.xlythe.camera.compose.web.toByteArray
import com.xlythe.camera.compose.web.toBytesJs
import com.xlythe.camera.compose.web.videoFrameOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A second camera drawn as the session's inset in a browser: a look paints the open camera solid
 * red, so the inset is wherever the picture isn't red, in the preview, a picture and a recording.
 * Chrome's fake devices are two cameras that stream at once; a browser with one lists none.
 */
class WebInsetTest {
    @Test
    fun theInsetIsDrawnWhereItsSetInThePreviewAndEveryCapture() = runTest(timeout = 120.seconds) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val provider = WebCameraProvider(scope)
            val session = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            try {
                assertEquals(PermissionStatus.GRANTED, session.requestPermission(Permission.CAMERA))
                val cameras = session.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }
                val open = assertIs<CameraSessionState.Open>(session.open(cameras.first().id))
                val listed = open.capabilities.recordingInset
                println("web-inset cameras=${cameras.size} listed=$listed twoAtOnce=${runsTwoCameras()}")
                if (cameras.size < 2 || !runsTwoCameras()) {
                    assertEquals(Capability.Unsupported, listed)
                    return@withContext
                }
                val second = cameras[1].id
                assertEquals(listOf(second), assertIs<Capability.Supported<List<CameraId>>>(listed).value)
                session.setLook(Look(lut = ColorLut.parseCube(RED_CUBE)))
                // The open camera itself isn't listed, and draws nothing.
                session.setRecordingInset(RecordingInset(cameras.first().id, BOUNDS))
                delay(SETTLE_MILLIS)
                val alone = previewPixels(session)
                report("self", alone)
                assertEquals(0f, alone.notRed(Rect(0f, 0f, 1f, 1f)), "no inset of the open camera")

                session.setRecordingInset(RecordingInset(second, BOUNDS))
                delay(SETTLE_MILLIS)
                val preview = previewPixels(session)
                session.setPictureFormat(PictureFormat.PNG)
                val picture = pixelsOf(assertIs<MediaSource.Memory>(
                    session.takePicture(MediaDestination.Memory, PictureOptions(quality = CaptureQuality.MAX)).source).bytes)
                val recording = session.startRecording(MediaDestination.Memory, RecordingOptions(audio = false))
                delay(RECORD_MILLIS)
                val video = recordingPixels(assertIs<MediaSource.Memory>(recording.stop().source).bytes)
                for ((what, pixels) in listOf("preview" to preview, "picture" to picture, "recording" to video)) {
                    report(what, pixels)
                    assertTrue(pixels.notRed(inner(BOUNDS)) > 0.95f, "$what: the inset fills its bounds")
                    assertTrue(pixels.notRed(OUTSIDE) < 0.02f, "$what: nothing of it outside them")
                    val area = BOUNDS.width * BOUNDS.height
                    assertTrue(abs(pixels.notRed(Rect(0f, 0f, 1f, 1f)) - area) < 0.01f, "$what: it covers its bounds' area")
                }

                session.setRecordingInset(null)
                delay(SETTLE_MILLIS)
                val cleared = previewPixels(session)
                report("cleared", cleared)
                assertEquals(0f, cleared.notRed(Rect(0f, 0f, 1f, 1f)), "the inset comes off")
            } finally {
                session.close()
                scope.cancel()
            }
        }
    }

    private companion object {
        /** Where the inset goes, as the device test sets it. */
        val BOUNDS = Rect(0.55f, 0.6f, 0.95f, 0.9f)

        /** A band of the frame well outside the inset. */
        val OUTSIDE = Rect(0.05f, 0.05f, 0.45f, 0.5f)

        /** How long the effects and the second camera take to reach the frames. */
        const val SETTLE_MILLIS = 1_500L

        /** How long the recording records. */
        const val RECORD_MILLIS = 1_500L

        /** A table that makes every colour red. */
        const val RED_CUBE = "LUT_3D_SIZE 2\n" + "1 0 0\n" + "1 0 0\n" + "1 0 0\n" + "1 0 0\n" +
            "1 0 0\n" + "1 0 0\n" + "1 0 0\n" + "1 0 0\n"

        /** [bounds] pulled in by a twentieth of their size on each side, clear of the edge's blend. */
        fun inner(bounds: Rect): Rect = Rect(
            bounds.left + bounds.width / 20, bounds.top + bounds.height / 20,
            bounds.right - bounds.width / 20, bounds.bottom - bounds.height / 20)

        /** What the preview shows now. */
        fun previewPixels(session: CameraSession): Pixels {
            val preview = assertIs<WebPreview>(session.preview.value)
            val (width, height, rgba) = assertNotNull(preview.shownRgba(), "a frame shown")
            // The frame comes before the preview's mirroring, as a front camera's is, so it's
            // mirrored here to be what the viewfinder shows, where the bounds are.
            return Pixels(width, height, IntArray(width * height) {
                val x = if (preview.mirrored) width - 1 - it % width else it % width
                val at = (it / width * width + x) * 4
                (0xFF shl 24) or ((rgba[at].toInt() and 0xFF) shl 16) or
                    ((rgba[at + 1].toInt() and 0xFF) shl 8) or (rgba[at + 2].toInt() and 0xFF)
            })
        }

        /** The pixels of a PNG, as Skia decodes it. */
        fun pixelsOf(bytes: ByteArray): Pixels {
            val type = if (bytes.size > 1 && bytes[0] == 0x89.toByte()) MimeType.PNG else MimeType.JPEG
            val image = WebPictures.decodePicture(bytes, type)
            val argb = IntArray(image.width * image.height)
            image.readPixels(argb)
            return Pixels(image.width, image.height, argb)
        }

        /** The frame in the middle of the recording [bytes] holds, as the browser plays it. */
        suspend fun recordingPixels(bytes: ByteArray): Pixels {
            val parts = newParts()
            addPart(parts, bytes.toBytesJs())
            val webm = bytes.size > 4 && bytes.copyOf(4).contentEquals(byteArrayOf(0x1A, 0x45, -33, -93))
            val url = blobUrl(parts, if (webm) "video/webm" else "video/mp4")
            try {
                val frame = assertNotNull(videoFrameOf(url, RECORD_MILLIS / 2.0, 0, 0).await<BytesJs?>(), "a frame")
                return pixelsOf(frame.toByteArray())
            } finally {
                revokeUrl(url)
            }
        }

        /** The share of the pixels in [fractions] of these that aren't red. */
        fun Pixels.notRed(fractions: Rect): Float {
            var count = 0
            var total = 0
            for (y in (fractions.top * height).toInt() until (fractions.bottom * height).toInt()) {
                for (x in (fractions.left * width).toInt() until (fractions.right * width).toInt()) {
                    val pixel = this[x, y]
                    val red = pixel shr 16 and 0xFF
                    val green = pixel shr 8 and 0xFF
                    val blue = pixel and 0xFF
                    if (!(red > 200 && green < 60 && blue < 60)) count++
                    total++
                }
            }
            return if (total == 0) 0f else count / total.toFloat()
        }

        /** Says what was measured of [pixels], as numbers. */
        fun report(what: String, pixels: Pixels) {
            println("web-inset of=$what size=${pixels.width}x${pixels.height} " +
                "insideNotRed=${pixels.notRed(inner(BOUNDS))} outsideNotRed=${pixels.notRed(OUTSIDE)} " +
                "frameNotRed=${pixels.notRed(Rect(0f, 0f, 1f, 1f))}")
        }
    }
}
