package com.xlythe.camera.compose.media

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.LocalMediaPlatform
import com.xlythe.camera.compose.Media
import com.xlythe.camera.compose.MediaDestination
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaIo
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MediaSource
import com.xlythe.camera.compose.MediaThumbnail
import com.xlythe.camera.compose.MediaViewer
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.PlaybackContract
import com.xlythe.camera.compose.PlaybackCorpus
import com.xlythe.camera.compose.PlaybackScene
import com.xlythe.camera.compose.PlaybackState
import com.xlythe.camera.compose.PlaybackStatus
import com.xlythe.camera.compose.VideoEvent
import com.xlythe.camera.compose.VideoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** [PlaybackContract] through GStreamer, its sound going nowhere, as the test machines have no sound card. */
class DesktopPlaybackContractTest : PlaybackContract() {
    override fun withMedia(test: suspend PlaybackScene.() -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("playback-contract").toFile()
        try {
            object : PlaybackScene {
                override val platform = DesktopMedia(audioSink = SILENT)
                override fun file(name: String, bytes: ByteArray): String =
                    File(folder, name).also { it.writeBytes(bytes) }.path
                override suspend fun <T> onPlayerThread(block: () -> T): T = block()
                override suspend fun idle(millis: Long) = delay(millis)
                override suspend fun show(player: VideoPlayer, size: IntSize) = Unit
                override suspend fun shownFrame(player: VideoPlayer): ImageBitmap? =
                    (player as DesktopVideoPlayer).frames.let { queue ->
                        synchronized(queue) { queue.current()?.image?.copy() }
                    }

                // GStreamer's VideoToolbox decoder, which decodebin picks on macOS, lets its output
                // run ahead of the frames VideoToolbox is still decoding as it drains at the end of
                // a stream, so a paused seek there can show a later frame. The decoder base class
                // gives that frame the earliest pending timestamp, so nothing after the decoder can
                // tell (#777). Two frames cover 37 for 35, the only miss seen.
                override val drainSlackFrames = if (decodesWithVideoToolbox()) 2 else 0
            }.test()
        } finally {
            folder.deleteRecursively()
        }
    }

    private companion object {
        /** GStreamer's hardware VideoToolbox decoder, which decodebin ranks first on macOS. */
        const val VIDEOTOOLBOX_DECODER = "vtdec_hw"

        /** Whether decodebin decodes H.264 with VideoToolbox here: on macOS, where it's installed. */
        fun decodesWithVideoToolbox(): Boolean =
            DesktopPlatform.current()?.os == DesktopOs.MACOS && MediaRuntime.get().hasElement(VIDEOTOOLBOX_DECODER)
    }
}

/**
 * Desktop playback beyond the contract: a recording made from `videotestsrc` and `audiotestsrc`
 * by the desktop's own recorder played back, the viewer drawing the frame it was sought to, and
 * what each step costs. No camera or microphone is opened.
 */
@OptIn(ExperimentalTestApi::class)
class DesktopPlaybackTest {
    /** Folders the test made, deleted after it. */
    private val made = mutableListOf<File>()

    /** The runtime. */
    private val runtime = MediaRuntime.get()

    @AfterTest
    fun deleteWhatWasMade() {
        made.forEach { it.deleteRecursively() }
    }

    @Test
    fun aRecordingFromTheTestSourcesPlaysBackWhole() = runBlocking {
        val folder = tempDir()
        val target = File(folder, "recorded.mp4")
        val hub = FrameHub(runtime)
        SyntheticCamera(runtime, hub, width = 640, height = 360, pattern = "ball").use {
            val recording = VideoRecorder(runtime, hub, MediaIo()).start(
                MediaDestination.File(target.path),
                RecordingRequest(audio = AudioInput("audiotestsrc is-live=true wave=sine samplesperbuffer=480")),
                this,
            )
            recording.awaitStarted()
            delay(2_000)
            recording.stop()
            recording.await()
        }
        val recorded = Mp4Reader(target).tracks.single { it.handler == "vide" }
        val recordedSeconds = recorded.duration.toDouble() / recorded.timescale

        val media = DesktopMedia(audioSink = SILENT)
        val said = Channel<VideoEvent>(Channel.UNLIMITED)
        val opening = TimeSource.Monotonic.markNow()
        val player = media.openVideo(target.path) { said.trySend(it) }
        try {
            val ready = assertIs<VideoEvent.Ready>(withTimeout(10_000) { said.receive() })
            val openMillis = opening.elapsedNow().inWholeMilliseconds
            assertEquals(IntSize(640, 360), ready.size)
            assertTrue(abs(ready.duration.inWholeMilliseconds / 1000.0 - recordedSeconds) < 0.1,
                "plays for ${ready.duration}, recorded ${recordedSeconds}s")
            player.play()
            val playing = TimeSource.Monotonic.markNow()
            assertEquals(VideoEvent.Ended, withTimeout(10_000) { said.receive() })
            val playedSeconds = playing.elapsedNow().inWholeMilliseconds / 1000.0
            assertTrue(abs(playedSeconds - recordedSeconds) < 0.5, "played in ${playedSeconds}s")
            val frames = (player as DesktopVideoPlayer).frames.stats.received.get()
            assertTrue(frames >= recorded.samples - 2, "showed $frames of ${recorded.samples} frames")
            println("A ${recordedSeconds}s 640x360 recording: open ${openMillis} ms, " +
                "played in ${playedSeconds}s, $frames of ${recorded.samples} frames shown")
        } finally {
            player.close()
        }

        val thumbnailStart = TimeSource.Monotonic.markNow()
        val frame = media.videoFrame(target.path, 1.seconds, IntSize(160, 90))
        val thumbnailMillis = thumbnailStart.elapsedNow().inWholeMilliseconds
        assertEquals(IntSize(160, 90), IntSize(frame.width, frame.height))
        println("A 160x90 thumbnail of it: $thumbnailMillis ms")
    }

    @Test
    fun theViewerDrawsTheFrameItWasSoughtToAndTheThumbnailMatchesIt() = runComposeUiTest {
        val folder = tempDir()
        val clip = File(folder, "barcode.mp4").apply { writeBytes(corpus(PlaybackCorpus.BARCODE_30FPS)) }
        val media = Media(MediaSource.File(clip.path), MimeType.MP4, MediaOrientation.NORMAL, null)
        val platform = DesktopMedia(audioSink = SILENT)
        val state = PlaybackState(playing = false)
        setContent {
            CompositionLocalProvider(LocalMediaPlatform provides platform) {
                MediaViewer(media, Modifier.pixels(IntSize(320, 240)).testTag(VIEWER), state)
            }
        }
        waitUntil(timeoutMillis = 10_000) { state.status != PlaybackStatus.Loading }
        assertEquals(PlaybackStatus.Ready, state.status)
        state.seekTo((37.25 / 30).seconds)
        waitUntil(timeoutMillis = 5_000) {
            runCatching { barcode(onNodeWithTag(VIEWER).captureToImage()) }.getOrNull() == 37
        }

        val thumbnail = runBlocking { platform.videoFrame(clip.path, (37.25 / 30).seconds, IntSize(320, 240)) }
        assertEquals(37, barcode(thumbnail))
    }

    @Test
    fun aThumbnailOfAMissingFileShowsNothingAndAViewerSaysWhy() = runComposeUiTest {
        val missing = Media(MediaSource.File(File(tempDir(), "missing.mp4").path), MimeType.MP4, MediaOrientation.NORMAL, null)
        val platform = DesktopMedia(audioSink = SILENT)
        val state = PlaybackState()
        setContent {
            CompositionLocalProvider(LocalMediaPlatform provides platform) {
                MediaViewer(missing, Modifier.pixels(IntSize(160, 120)), state)
                MediaThumbnail(missing, Modifier.pixels(IntSize(80, 60)))
            }
        }
        waitUntil(timeoutMillis = 10_000) { state.status != PlaybackStatus.Loading }
        assertEquals(PlaybackStatus.Failed(MediaFailure.NotFound), state.status)
    }

    @Test
    fun whatEachStepCosts() = runBlocking {
        val folder = tempDir()
        val clip = File(folder, "barcode.mp4").apply { writeBytes(corpus(PlaybackCorpus.BARCODE_30FPS)) }
        val picture = File(folder, "quadrant.jpg").apply { writeBytes(corpus(PlaybackCorpus.QUADRANT_JPEG)) }
        val media = DesktopMedia(audioSink = SILENT)
        // Once first, so the runtime and its plugins are loaded before anything is timed.
        media.videoFrame(clip.path, 0.seconds, IntSize(320, 240))
        val frames = (1..5).map { timed { media.videoFrame(clip.path, (it * 0.3).seconds, IntSize(320, 240)) } }
        val pictures = (1..5).map { timed { media.picture(picture.path, MimeType.JPEG, IntSize(160, 120)) } }
        // Opening to the first frame, and closing, which the viewer does off the main thread.
        val players = (1..5).map {
            val ready = CompletableDeferred<Unit>()
            lateinit var player: VideoPlayer
            val open = timed {
                player = media.openVideo(clip.path) { if (it is VideoEvent.Ready) ready.complete(Unit) }
                withTimeout(10_000) { ready.await() }
            }
            open to timed { player.release() }
        }
        println("Desktop playback costs on ${System.getProperty("os.name")} ${System.getProperty("os.arch")}: " +
            "a 320x240 frame at a time ${frames.sorted()[2]} ms (median of 5), " +
            "a 160x120 JPEG ${pictures.sorted()[2]} ms, " +
            "a player's open ${players.map { it.first }.sorted()[2]} ms and close ${players.map { it.second }.sorted()[2]} ms")
    }

    /** How long [block] took, in milliseconds. */
    private suspend fun timed(block: suspend () -> Unit): Long {
        val start = TimeSource.Monotonic.markNow()
        block()
        return start.elapsedNow().inWholeMilliseconds
    }

    private fun tempDir(): File = Files.createTempDirectory("desktop-playback-test").toFile().also { made += it }
}

/** The viewer's test tag. */
private const val VIEWER = "viewer"

/** Where the tests' sound goes: nowhere, at the clock's pace, as a sound card would take it. */
private const val SILENT = "fakesink sync=true"

/** A corpus file's bytes. */
private fun corpus(base64: String): ByteArray = Base64.decode(base64.filterNot { it.isWhitespace() })

/** A copy of this image that nothing else closes. */
private fun Image.copy(): ImageBitmap {
    val bitmap = Bitmap()
    bitmap.allocPixels(imageInfo)
    check(readPixels(bitmap)) { "Skia couldn't copy the frame" }
    return Image.makeFromBitmap(bitmap).toComposeImageBitmap()
}

/** The number a barcode frame shows: its eight columns read across the middle. */
private fun barcode(image: ImageBitmap): Int {
    val row = IntArray(image.width)
    image.readPixels(row, 0, image.height / 2, image.width, 1)
    val bits = (0 until 8).map { column -> ((row[(column * 40 + 20) * image.width / 320] shr 8) and 0xFF) > 128 }
    check(bits[0]) { "Not a barcode frame: $bits" }
    return (1 until 8).sumOf { if (bits[it]) 1 shl (it - 1) else 0 }
}

/** Exactly [size] pixels. */
@Composable
private fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
    requiredSize(size.width.toDp(), size.height.toDp())
}
