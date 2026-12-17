package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraSession
import com.xlythe.camera.compose.CameraSessionState
import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.LookContract
import com.xlythe.camera.compose.LookScene
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.PersonOnTheLeft
import com.xlythe.camera.compose.Pixels
import com.xlythe.camera.compose.media.AudioInput
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.Mp4Reader
import com.xlythe.camera.compose.media.PipelineEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The shared look contract on the desktop: the provider's own open of a GStreamer test pattern
 * as the camera, an orange ball moving over blue, its own preview frames, and pictures and recordings decoded by Skia and by
 * FFmpeg's decoders. The background's segmenter is a stand-in that says where the person is.
 */
class DesktopLookContractTest : LookContract() {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    override fun withLookCamera(test: suspend LookScene.() -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("looks")
        val os = runtime.platform.os
        val record = TestPatternDevices.record(
            os, 1, TestPatternDevices.rawCaps(640 to 480, format = "BGRA"), facing = CameraFacing.FRONT)
        val devices =
            TestPatternDevices(runtime, mapOf(record to "videotestsrc is-live=true pattern=ball foreground-color=0xffe0a040 background-color=0xff2060c0"))
        val io = MediaIo(temporaryDirectory = folder.toOkioPath())
        // The segmenter's people, once the test says where they are.
        var person: MatteEngine? = null
        val provider = DesktopCameraProvider(
            GrantedSystem(os), devices, GstStreamFactory(runtime, devices),
            captures = { preview -> DesktopCameraCapture(runtime, preview, { TONE }, io) },
            mattes = { person },
            matteAvailability = { Capability.Supported(Unit) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cameraSession = CameraSession(provider, scope, io = io)
        try {
            val open = assertIs<CameraSessionState.Open>(
                cameraSession.open(provider.cameras.value.single().id))
            object : LookScene {
                override val session = cameraSession
                override val capabilities = open.capabilities
                override fun file(name: String): String = folder.resolve(name).toString()
                override suspend fun stream(millis: Long) = delay(millis)

                override suspend fun previewPixels(): Pixels {
                    val preview = assertIs<DesktopPreview>(cameraSession.preview.value)
                    val frame = assertNotNull(preview.frames.current(), "a frame shown")
                    val stored = pixelsOf(frame.image)
                    // As the viewfinder draws it: mirrored, where the preview is.
                    if (!preview.mirrored) return stored
                    return Pixels(stored.width, stored.height, IntArray(stored.argb.size) {
                        val y = it / stored.width
                        stored.argb[y * stored.width + stored.width - 1 - it % stored.width]
                    })
                }

                override fun picturePixels(path: String): Pixels =
                    Image.makeFromEncoded(File(path).readBytes()).use(::pixelsOf)

                override suspend fun recordingPixels(path: String): Pixels = middleFrame(File(path))

                override fun findPersonOnTheLeft() {
                    person = PersonOnTheLeft()
                }

                override fun report(test: String, vararg fields: Pair<String, Any?>) {
                    println("look-contract platform=desktop test=$test " +
                        fields.joinToString(" ") { (name, value) -> "$name=$value" })
                }
            }.test()
        } finally {
            cameraSession.close()
            scope.cancel()
            provider.close()
            folder.toFile().deleteRecursively()
        }
    }

    /**
     * The frame in the middle of [file]'s video, through FFmpeg's decoders, which every test
     * machine has.
     */
    private fun middleFrame(file: File): Pixels {
        val decoder = when (Mp4Reader(file).tracks.single { it.handler == "vide" }.sampleEntries.first()) {
            "avc1" -> "h264parse ! avdec_h264"
            else -> "h265parse ! avdec_h265"
        }
        runtime.pipeline(
            "filesrc name=file ! qtdemux ! $decoder ! videoconvert ! " +
                "video/x-raw,format=BGRA ! appsink name=out sync=false",
        ).use { pipeline ->
            pipeline.set("file", "location", file.path)
            check(pipeline.play())
            val sink = pipeline.appSink("out")
            val frames = mutableListOf<Pixels>()
            while (true) {
                val sample = sink.pull(5_000_000_000L) ?: break
                sample.use { frames += bgraPixels(it.caps, it.read { data, length -> data.getByteArray(0, length.toInt()) }) }
            }
            assertEquals(PipelineEnd.EndOfStream, pipeline.awaitEnd(5_000_000_000L), "decoding ${file.name}")
            return frames[frames.size / 2]
        }
    }

    private companion object {
        /** The sound in place of a microphone's. */
        val TONE = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")

        /** [image]'s pixels. */
        fun pixelsOf(image: Image): Pixels {
            Bitmap().use { bitmap ->
                bitmap.allocPixels(ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
                check(image.readPixels(bitmap, 0, 0)) { "Couldn't read the image" }
                val bytes = assertNotNull(bitmap.readPixels())
                return Pixels(image.width, image.height, IntArray(image.width * image.height) { argbAt(bytes, it * 4) })
            }
        }

        /** A BGRA frame's pixels, as its [caps] size it. */
        fun bgraPixels(caps: String, bytes: ByteArray): Pixels {
            val width = Regex("width=\\(int\\)(\\d+)").find(caps)!!.groupValues[1].toInt()
            val height = Regex("height=\\(int\\)(\\d+)").find(caps)!!.groupValues[1].toInt()
            val stride = bytes.size / height
            return Pixels(width, height, IntArray(width * height) { argbAt(bytes, (it / width) * stride + (it % width) * 4) })
        }

        /** The BGRA pixel at [at] of [bytes], as ARGB. */
        fun argbAt(bytes: ByteArray, at: Int): Int =
            (0xFF shl 24) or ((bytes[at + 2].toInt() and 0xFF) shl 16) or
                ((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at].toInt() and 0xFF)
    }
}
