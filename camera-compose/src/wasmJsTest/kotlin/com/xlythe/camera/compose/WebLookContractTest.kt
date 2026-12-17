package com.xlythe.camera.compose

import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.WebCameraProvider
import com.xlythe.camera.compose.web.WebPreview
import com.xlythe.camera.compose.web.addPart
import com.xlythe.camera.compose.web.blobUrl
import com.xlythe.camera.compose.web.newParts
import com.xlythe.camera.compose.web.revokeUrl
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
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * The shared look contract in a browser: a camera whose stream is an orange ball moving over
 * blue, as the desktop's test pattern is, drawn on a canvas in place of the browser's fake
 * camera, whose colour drifts in Firefox; the preview as the effects' canvas or the video shows
 * it, pictures decoded by Skia and recordings by the browser's own player. The background's
 * segmenter is a stand-in that says where the person is.
 */
class WebLookContractTest : LookContract() {
    override fun withLookCamera(test: suspend LookScene.() -> Unit): TestResult = runTest(timeout = 180.seconds) {
        withContext(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            // The segmenter's people, once the test says where they are.
            var person: MatteEngine? = null
            val provider = WebCameraProvider(
                scope, mattes = { person }, matteAvailability = { Capability.Supported(Unit) })
            val cameraSession = CameraSession(provider, scope, PermissionPrompt { provider.request(it) })
            val folder = "/look-contract-${counter++}"
            platformFileSystem.createDirectories(folder.toPath())
            val steady = canvasCamera(CanvasPattern.BALL, 1280, 720)
            try {
                assertEquals(PermissionStatus.GRANTED, cameraSession.requestPermission(Permission.CAMERA))
                val camera = cameraSession.cameras.first { list -> list.isNotEmpty() && list.all { it.name != null } }.first()
                val open = assertIs<CameraSessionState.Open>(cameraSession.open(camera.id))
                object : LookScene {
                    override val session = cameraSession
                    override val capabilities = open.capabilities
                    override fun file(name: String): String = "$folder/$name"
                    override suspend fun stream(millis: Long) = delay(millis)

                    override suspend fun previewPixels(): Pixels {
                        val preview = assertIs<WebPreview>(cameraSession.preview.value)
                        val (width, height, rgba) = assertNotNull(preview.shownRgba(), "a frame shown")
                        // As the viewfinder shows it: mirrored, where the preview is.
                        return Pixels(width, height, IntArray(width * height) {
                            val y = it / width
                            val x = if (preview.mirrored) width - 1 - it % width else it % width
                            argbOfRgba(rgba, (y * width + x) * 4)
                        })
                    }

                    override fun picturePixels(path: String): Pixels {
                        val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
                        return pixelsOf(bytes)
                    }

                    override suspend fun recordingPixels(path: String): Pixels {
                        val bytes = platformFileSystem.read(path.toPath()) { readByteArray() }
                        val parts = newParts()
                        addPart(parts, bytes.toBytesJs())
                        val webm = bytes.size > 4 && bytes.copyOf(4).contentEquals(byteArrayOf(0x1A, 0x45, -33, -93))
                        val url = blobUrl(parts, if (webm) "video/webm" else "video/mp4")
                        try {
                            // The contract records for a second and a half.
                            val frame = assertNotNull(
                                videoFrameOf(url, MIDDLE_MILLIS, 0, 0).await<BytesJs?>(), "a frame of the recording")
                            return pixelsOf(frame.toByteArray())
                        } finally {
                            revokeUrl(url)
                        }
                    }

                    override fun findPersonOnTheLeft() {
                        person = PersonOnTheLeft()
                    }

                    override fun report(test: String, vararg fields: Pair<String, Any?>) {
                        println("look-contract platform=web test=$test " +
                            fields.joinToString(" ") { (name, value) -> "$name=$value" })
                    }
                }.test()
            } finally {
                cameraSession.close()
                scope.cancel()
                endCanvasCamera(steady)
                platformFileSystem.deleteRecursively(folder.toPath())
            }
        }
    }

    private companion object {
        /** Numbers each test's folder. */
        var counter = 0

        /** Where in a recording its middle frame is read, in milliseconds. */
        const val MIDDLE_MILLIS = 750.0

        /** The pixels of a JPEG or PNG, as Skia decodes it. */
        fun pixelsOf(bytes: ByteArray): Pixels {
            val type = if (bytes.size > 1 && bytes[0] == 0x89.toByte()) MimeType.PNG else MimeType.JPEG
            val image = WebPictures.decodePicture(bytes, type)
            val argb = IntArray(image.width * image.height)
            image.readPixels(argb)
            return Pixels(image.width, image.height, argb)
        }

        /** The RGBA pixel at [at] of [bytes], as opaque ARGB. */
        fun argbOfRgba(bytes: ByteArray, at: Int): Int =
            (0xFF shl 24) or ((bytes[at].toInt() and 0xFF) shl 16) or
                ((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at + 2].toInt() and 0xFF)
    }
}
