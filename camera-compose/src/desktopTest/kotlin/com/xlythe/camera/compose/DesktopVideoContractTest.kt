package com.xlythe.camera.compose

import com.xlythe.camera.compose.media.EncoderCatalog
import com.xlythe.camera.compose.media.MediaPipeline
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MediaSample
import com.xlythe.camera.compose.media.isEndOfStream
import com.xlythe.camera.compose.media.runningTimeOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The video edit contract on this machine's GStreamer, checked by GStreamer's own decoders. */
class DesktopVideoContractTest : VideoContract() {
    override fun withVideos(test: suspend VideoScene.() -> Unit) {
        val folder = Files.createTempDirectory("video-contract").toFile()
        try {
            runBlocking { DesktopVideoScene(folder.path, this, DesktopVideos()).test() }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun aMachineWithoutTheEncoderSaysSoAndWritesNothing() {
        val bare = DesktopVideos(catalogOf = { runtime ->
            EncoderCatalog(runtime.platform.os, { it !in ENCODERS }, "a runtime without encoders")
        })
        withVideos {
            val scene = DesktopVideoScene(folder, scope, bare)
            assertEquals(emptySet(), scene.exporter.codecs(), "No codec without an encoder")
            val source = recording("source.mp4")
            val failure = assertFailsWith<MediaException> {
                scene.exporter.export(source, VideoEdits(), destination("nothing.mp4"))
            }
            assertEquals(MediaFailure.NotImplemented, failure.failure)
            assertEquals(listOf("source.mp4"), names())
        }
    }

    @Test
    fun aMachineWithoutAacWritesVideosWithoutSoundOnly() {
        val mute = DesktopVideos(catalogOf = { runtime ->
            EncoderCatalog(runtime.platform.os, { it !in MediaRuntime.aacEncoders(runtime.platform.os) && runtime.hasElement(it) }, "a runtime without AAC")
        })
        withVideos {
            val scene = DesktopVideoScene(folder, scope, mute)
            val source = recording("source.mp4")
            val failure = assertFailsWith<MediaException> {
                scene.exporter.export(source, VideoEdits(), destination("with-sound.mp4"))
            }
            assertEquals(MediaFailure.NotImplemented, failure.failure)
            val media = scene.exporter.export(source, VideoEdits(end = kotlin.time.Duration.parse("1s"), sound = VideoSound(removed = true)), destination("silent.mp4"))
            media.close()
            assertTrue(exists(pathOf("silent.mp4")))
        }
    }

    private companion object {
        /** Every video encoder the desktop may pick. */
        val ENCODERS = setOf("vtenc_h264", "vtenc_h265", "mfh264enc", "mfh265enc", "openh264enc", "vah264enc", "vah265enc")
    }
}

/** Videos on the desktop: exported by [platform], decoded by GStreamer as a player would. */
internal class DesktopVideoScene(
    override val folder: String,
    override val scope: CoroutineScope,
    platform: DesktopVideos,
) : VideoScene() {
    override val exporter = VideoExporter(platform)

    override val platformName: String = System.getProperty("os.name")

    override fun report(line: String) = println("VideoContract: $line")

    override suspend fun decode(
        path: String,
        onFrame: (timeUs: Long, width: Int, height: Int, argb: IntArray) -> Unit,
    ): VideoContract.DecodedSound? {
        val runtime = MediaRuntime.get()
        val hasSound = Mp4Info.read(path)?.audio != null
        val sound = if (hasSound) {
            " d. ! audio/x-raw(ANY) ! queue ! audioconvert ! audioresample ! " +
                "audio/x-raw,format=S16LE,layout=interleaved,channels=1,rate=48000 ! appsink name=audio sync=false"
        } else {
            ""
        }
        val pipeline = runtime.pipeline(
            "filesrc name=src ! decodebin name=d caps=\"video/x-raw(ANY);audio/x-raw(ANY)\" expose-all-streams=false " +
                "d. ! video/x-raw(ANY) ! queue ! videoconvert ! videoflip video-direction=auto ! videoconvert ! " +
                "video/x-raw,format=BGRA ! appsink name=video sync=false$sound",
        )
        try {
            pipeline.set("src", "location", path)
            check(pipeline.play()) { "Can't play $path" }
            val samples = mutableListOf<ShortArray>()
            var soundStartUs = -1L
            val failure = AtomicReference<Throwable?>()
            val soundThread = if (hasSound) {
                thread(name = "contract-sound") {
                    try {
                        pull(runtime, pipeline, "audio") { sample ->
                            if (soundStartUs < 0) soundStartUs = runtime.runningTimeOf(sample) / 1000
                            samples += sample.read { data, size -> data.getShortArray(0, (size / 2).toInt()) }
                        }
                    } catch (e: Throwable) {
                        failure.set(e)
                    }
                }
            } else {
                null
            }
            pull(runtime, pipeline, "video") { sample ->
                val (width, height) = sizeOf(sample.caps)
                val argb = sample.read { data, size ->
                    val bytes = data.getByteArray(0, size.toInt())
                    IntArray(width * height) { i ->
                        val b = bytes[i * 4].toInt() and 0xFF
                        val g = bytes[i * 4 + 1].toInt() and 0xFF
                        val r = bytes[i * 4 + 2].toInt() and 0xFF
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                onFrame(runtime.runningTimeOf(sample) / 1000, width, height, argb)
            }
            soundThread?.join()
            failure.get()?.let { throw it }
            if (!hasSound) return null
            val all = ShortArray(samples.sumOf { it.size })
            var at = 0
            for (chunk in samples) {
                chunk.copyInto(all, at)
                at += chunk.size
            }
            return VideoContract.DecodedSound(48_000, soundStartUs.coerceAtLeast(0), all)
        } finally {
            pipeline.close()
        }
    }

    /** Hands [each] every sample [sink] gives until its end. */
    private fun pull(runtime: MediaRuntime, pipeline: MediaPipeline, sink: String, each: (MediaSample) -> Unit) {
        val appSink = pipeline.appSink(sink)
        while (true) {
            val sample = appSink.pull(100_000_000L)
            if (sample == null) {
                if (runtime.isEndOfStream(pipeline, sink)) return
                continue
            }
            sample.use(each)
        }
    }

    private fun sizeOf(caps: String): Pair<Int, Int> {
        val width = Regex("width=\\(int\\)(\\d+)").find(caps)!!.groupValues[1].toInt()
        val height = Regex("height=\\(int\\)(\\d+)").find(caps)!!.groupValues[1].toInt()
        return width to height
    }
}
