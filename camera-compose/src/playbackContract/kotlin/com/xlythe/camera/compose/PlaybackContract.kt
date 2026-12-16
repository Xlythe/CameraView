package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.channels.Channel
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One platform's media, for [PlaybackContract] to play the shared corpus with. The platform's test
 * makes it: GStreamer on the desktop, AVFoundation on iOS, camera-view's player on Android.
 */
internal interface PlaybackScene {
    /** The platform's media. */
    val platform: MediaPlatform

    /** Writes [bytes] to a new file of the test's called [name], and returns its path. */
    fun file(name: String, bytes: ByteArray): String

    /** Runs [block] on the thread the platform's players live on. */
    suspend fun <T> onPlayerThread(block: () -> T): T

    /** Lets [millis] pass with the platform's main loop running, so its players can say things. */
    suspend fun idle(millis: Long)

    /**
     * Shows [player] at [size] pixels where its platform plays only what's on screen, and moves
     * it to a new size when called again.
     */
    suspend fun show(player: VideoPlayer, size: IntSize)

    /** The frame [player] shows now, or null on a platform whose frames can't be read back. */
    suspend fun shownFrame(player: VideoPlayer): ImageBitmap?

    /**
     * How many frames later than the one sought a paused seek close to a clip's end may show: 0,
     * except where the platform's decoder is known to push frames out of order as it drains.
     */
    val drainSlackFrames: Int get() = 0
}

/**
 * What every platform's playback does with the same files: the shared corpus, two-second barcoded
 * clips whose frames say their own numbers, played to the end, sought and paused, and grabbed as
 * thumbnails; a picture decoded as stored; corrupt and missing files failing as such; and players
 * closed at any point. A test per platform runs these with the platform's own media.
 */
abstract class PlaybackContract {
    /** Runs [test] with this platform's media, and deletes what it made. */
    internal abstract fun withMedia(test: suspend PlaybackScene.() -> Unit)

    @Test
    fun aFrameIsTheOneShowingAtItsTime() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        for (frame in listOf(0, 15, 37, 59)) {
            // A quarter of the way into the frame's thirtieth of a second, where the frame
            // showing and the frame nearest agree: Android's retriever and player take the
            // nearest, the others the one showing.
            val at = ((frame + 0.25) / 30).seconds
            val image = platform.videoFrame(clip, at, IntSize(320, 240))
            assertEquals(IntSize(320, 240), IntSize(image.width, image.height))
            assertEquals(frame, barcode(image), "the frame at $at")
        }
        val past = platform.videoFrame(clip, 10.seconds, IntSize(320, 240))
        assertEquals(59, barcode(past), "a time past the end shows the last frame")
    }

    @Test
    fun aFrameIsDecodedNoLargerThanCoversItsSpace() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        val small = platform.videoFrame(clip, 0.5.seconds, IntSize(80, 40))
        assertTrue(small.width >= 80 && small.height >= 40, "${small.width}x${small.height} covers 80x40")
        assertTrue(small.width <= 160, "${small.width}x${small.height} is scaled down")
        assertTrue(abs(small.width * 3 - small.height * 4) <= 4, "${small.width}x${small.height} keeps 4:3")
    }

    @Test
    fun aVariableFrameRateClipsFramesAreFoundByTime() = withMedia {
        val clip = file("vfr.mp4", corpus(PlaybackCorpus.BARCODE_VFR))
        // 30 a second for the first second, then 10 a second.
        assertEquals(15, barcode(platform.videoFrame(clip, (15.25 / 30).seconds, IntSize(320, 240))))
        assertEquals(35, barcode(platform.videoFrame(clip, 1.52.seconds, IntSize(320, 240))))
        assertEquals(39, barcode(platform.videoFrame(clip, 1.92.seconds, IntSize(320, 240))))
    }

    @Test
    fun aVideoStoredSidewaysIsShownUpright() = withMedia {
        val clip = file("rotated.mp4", corpus(PlaybackCorpus.BARCODE_ROTATED))
        val image = platform.videoFrame(clip, (17.25 / 30).seconds, IntSize(240, 320))
        assertEquals(IntSize(240, 320), IntSize(image.width, image.height), "upright")
        assertEquals(17, barcode(image, turned = true))
        val player = open(clip)
        val ready = player.ready()
        assertEquals(IntSize(240, 320), ready.size)
        player.close()
    }

    @Test
    fun aPictureIsDecodedAsStoredAndTheViewerTurnsIt() = withMedia {
        val path = file("quadrant.jpg", corpus(PlaybackCorpus.QUADRANT_JPEG))
        val stored = platform.picture(path, MimeType.JPEG, IntSize(160, 120))
        assertEquals(IntSize(160, 120), IntSize(stored.width, stored.height), "as stored, Exif aside")
        assertTrue(isRed(stored.pixel(20, 15)), "the red quarter is top left as stored")
        assertTrue(isDark(stored.pixel(140, 100)))

        val media = Media(MediaSource.File(path), MimeType.JPEG, MediaOrientation.ROTATE_90, null)
        val upright = decodeUpright(platform, media, IntSize(120, 160))
        assertEquals(IntSize(120, 160), IntSize(upright.width, upright.height))
        assertTrue(isRed(upright.pixel(100, 20)), "a quarter turn clockwise puts it top right")
        assertTrue(isDark(upright.pixel(20, 20)))

        val small = platform.picture(path, MimeType.JPEG, IntSize(40, 30))
        assertTrue(small.width in 40..160 && small.height in 30..120, "${small.width}x${small.height}")
    }

    @Test
    fun aVideoPlaysToItsEndAndStopsThere() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        val player = open(clip)
        val ready = player.ready()
        assertEquals(IntSize(320, 240), ready.size)
        assertTrue(abs(ready.duration.inWholeMilliseconds - 2_000) <= 70, "length ${ready.duration}")
        val started = TimeSource.Monotonic.markNow()
        onPlayerThread { player.player.play() }
        player.await<VideoEvent.Ended>(8.seconds)
        val took = started.elapsedNow()
        assertTrue(took >= 1.5.seconds, "played in real time: $took")
        val end = onPlayerThread { player.player.position }
        assertTrue(abs((end - ready.duration).inWholeMilliseconds) <= 100, "ends at $end of ${ready.duration}")
        shownFrame(player.player)?.let { assertEquals(59, barcode(it), "the last frame stays") }
        player.close()
    }

    @Test
    fun aVideoSeeksWhilePausedAndPausesWhilePlaying() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        val player = open(clip)
        player.ready()
        onPlayerThread { player.player.seekTo((37.25 / 30).seconds) }
        val sought = waitFor("the seek lands") {
            onPlayerThread { player.player.position }.takeIf { abs(it.inWholeMilliseconds - 1_242) <= 40 }
        }
        awaitFrame(player.player, 37, "the frame sought at $sought")

        onPlayerThread { player.player.play() }
        idle(400)
        onPlayerThread { player.player.pause() }
        idle(150)
        val paused = onPlayerThread { player.player.position }
        idle(400)
        val later = onPlayerThread { player.player.position }
        assertTrue(paused > 1.3.seconds, "played on from the seek: $paused")
        assertTrue(abs((later - paused).inWholeMilliseconds) <= 20, "held while paused: $paused, then $later")
        shownFrame(player.player)?.let { frame ->
            val expected = (paused.inWholeMilliseconds * 30 / 1000).toInt()
            assertTrue(abs(barcode(frame) - expected) <= 2, "showing frame ${barcode(frame)} at $paused")
        }
        player.close()
    }

    @Test
    fun aVariableFrameRateClipPlaysToItsEnd() = withMedia {
        val clip = file("vfr.mp4", corpus(PlaybackCorpus.BARCODE_VFR))
        val player = open(clip)
        val ready = player.ready()
        assertTrue(abs(ready.duration.inWholeMilliseconds - 2_000) <= 110, "length ${ready.duration}")
        onPlayerThread { player.player.seekTo(1.52.seconds) }
        waitFor("the seek lands") {
            onPlayerThread { player.player.position }.takeIf { abs(it.inWholeMilliseconds - 1_520) <= 60 }
        }
        // Frame 35 is a B-frame four frames from the end, decoded after frame 37, so the seek's
        // preroll comes as the decoder drains.
        awaitFrame(player.player, 35, "the frame at 1.52 s", slack = drainSlackFrames)
        onPlayerThread { player.player.play() }
        player.await<VideoEvent.Ended>(6.seconds)
        player.close()
    }

    @Test
    fun aVideoLoopsWhenAskedTo() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        val player = open(clip)
        player.ready()
        onPlayerThread {
            player.player.looping = true
            player.player.seekTo(1.8.seconds)
            player.player.play()
        }
        waitFor("it starts again", 5.seconds) {
            onPlayerThread { player.player.position }.takeIf { it in 50.milliseconds..1.seconds }
        }
        assertTrue(player.events.none { it is VideoEvent.Ended }, "${player.events}")
        player.close()
    }

    @Test
    fun corruptFilesFail() = withMedia {
        val junk = Random(626).nextBytes(8_192)
        val video = file("junk.mp4", junk)
        val player = open(video)
        assertEquals(MediaFailure.IoError, player.await<VideoEvent.Failed>(10.seconds).failure)
        player.close()
        assertEquals(
            MediaFailure.IoError,
            assertFailsWith<MediaException> { platform.videoFrame(video, Duration.ZERO, IntSize(64, 48)) }.failure)
        val picture = file("junk.jpg", junk)
        assertFailsWith<MediaException> { platform.picture(picture, MimeType.JPEG, IntSize(64, 48)) }

        // Cut short: what the file has may play, and then it ends or fails, but it never hangs.
        val whole = corpus(PlaybackCorpus.BARCODE_30FPS)
        val cut = open(file("cut.mp4", whole.copyOf(whole.size / 2)))
        val first = cut.await<VideoEvent>(10.seconds)
        if (first is VideoEvent.Ready) {
            onPlayerThread { cut.player.play() }
            val last = cut.await<VideoEvent>(10.seconds) { it is VideoEvent.Ended || it is VideoEvent.Failed }
            assertTrue(last is VideoEvent.Ended || last is VideoEvent.Failed, "$last")
        } else {
            assertIs<VideoEvent.Failed>(first)
        }
        cut.close()
    }

    @Test
    fun missingFilesAreNotFound() = withMedia {
        val missing = file("present.mp4", ByteArray(0)).replace("present.mp4", "missing.mp4")
        val player = open(missing)
        assertEquals(MediaFailure.NotFound, player.await<VideoEvent.Failed>(10.seconds).failure)
        player.close()
        assertEquals(
            MediaFailure.NotFound,
            assertFailsWith<MediaException> { platform.videoFrame(missing, Duration.ZERO, IntSize(64, 48)) }.failure)
        assertEquals(
            MediaFailure.NotFound,
            assertFailsWith<MediaException> { platform.picture(missing, MimeType.JPEG, IntSize(64, 48)) }.failure)
    }

    @Test
    fun playersCloseAtAnyPointAndSayNothingAfter() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        // As soon as they're opened, before they're ready.
        repeat(5) { open(clip).close() }
        // While playing.
        val player = open(clip)
        player.ready()
        onPlayerThread { player.player.play() }
        idle(300)
        player.close()
        val heard = player.events.size
        idle(500)
        assertEquals(heard, player.events.size, "nothing after closing: ${player.events}")
        // And one more plays all the same.
        val again = open(clip)
        again.ready()
        again.close()
    }

    @Test
    fun aVideoResizedWhileSeekingKeepsPlaying() = withMedia {
        val clip = file("barcode.mp4", corpus(PlaybackCorpus.BARCODE_30FPS))
        val player = open(clip)
        player.ready()
        onPlayerThread { player.player.play() }
        for (step in 1..6) {
            show(player.player, IntSize(160 + step * 40, 120 + step * 30))
            onPlayerThread { player.player.seekTo((step * 200).milliseconds) }
            idle(60)
        }
        show(player.player, IntSize(320, 240))
        player.await<VideoEvent.Ended>(8.seconds)
        assertTrue(player.events.none { it is VideoEvent.Failed }, "${player.events}")
        player.close()
    }

    /** An open player, and what it has said. */
    internal class Opened(
        /** The scene it plays in. */
        val scene: PlaybackScene,
        /** The player. */
        val player: VideoPlayer,
        /** What it says, as it says it. */
        private val said: Channel<VideoEvent>,
    ) {
        /** What it has said, as read so far. */
        val events = mutableListOf<VideoEvent>()

        /** Waits up to [timeout] for its next event of type [T] that [accept] takes. */
        suspend inline fun <reified T : VideoEvent> await(
            timeout: Duration,
            crossinline accept: (T) -> Boolean = { true },
        ): T {
            val start = TimeSource.Monotonic.markNow()
            var checked = 0
            while (start.elapsedNow() < timeout) {
                drain()
                while (checked < events.size) {
                    val event = events[checked++]
                    if (event is T && accept(event)) return event
                }
                scene.idle(10)
            }
            fail("no ${T::class.simpleName} in $timeout: $events")
        }

        /** Waits for it to be ready to play. */
        suspend fun ready(): VideoEvent.Ready {
            val event = await<VideoEvent>(10.seconds) { it is VideoEvent.Ready || it is VideoEvent.Failed }
            return assertIs<VideoEvent.Ready>(event, "ready, not $event")
        }

        /** Moves what it said into [events]. */
        fun drain() {
            while (true) events += said.tryReceive().getOrNull() ?: return
        }

        /** Closes it, on its thread. */
        suspend fun close() {
            scene.onPlayerThread { player.close() }
            drain()
        }
    }

    /** Opens [path] and shows it at its stored size. */
    private suspend fun PlaybackScene.open(path: String): Opened {
        val said = Channel<VideoEvent>(Channel.UNLIMITED)
        val player = onPlayerThread { platform.openVideo(path) { said.trySend(it) } }
        show(player, IntSize(320, 240))
        return Opened(this, player, said)
    }

    /**
     * Waits for [player] to show frame [number], where the platform can read its frames back: a
     * seek lands before its frame is decoded.
     */
    private suspend fun PlaybackScene.awaitFrame(player: VideoPlayer, number: Int, what: String, slack: Int = 0) {
        if (shownFrame(player) == null) return
        var last: Int? = null
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < 3.seconds) {
            last = shownFrame(player)?.let { runCatching { barcode(it) }.getOrNull() }
            if (last == number) return
            idle(10)
        }
        if (last != null && last in number..number + slack) return
        fail("$what: showing frame $last, not $number")
    }

    /** Waits up to [timeout] for [read] to give a value. */
    private suspend fun <T : Any> PlaybackScene.waitFor(what: String, timeout: Duration = 5.seconds, read: suspend () -> T?): T {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < timeout) {
            read()?.let { return it }
            idle(10)
        }
        fail("$what didn't happen in $timeout")
    }

    /** A corpus file's bytes. */
    private fun corpus(base64: String): ByteArray = Base64.decode(base64.filterNot { it.isWhitespace() })

    /** The ARGB pixel at [x], [y]. */
    private fun ImageBitmap.pixel(x: Int, y: Int): Int = IntArray(1).also { readPixels(it, x, y, 1, 1) }[0]

    /** Whether [argb] is clearly red, as a JPEG keeps red. */
    private fun isRed(argb: Int) = red(argb) > 180 && green(argb) < 80 && blue(argb) < 80

    /** Whether [argb] is near black. */
    private fun isDark(argb: Int) = red(argb) < 60 && green(argb) < 60 && blue(argb) < 60

    private fun red(argb: Int) = (argb shr 16) and 0xFF

    private fun green(argb: Int) = (argb shr 8) and 0xFF

    private fun blue(argb: Int) = argb and 0xFF

    /**
     * The number a barcode frame shows: its eight columns read across the middle, or, for a frame
     * [turned] a quarter clockwise, its eight rows read down the middle.
     */
    private fun barcode(image: ImageBitmap, turned: Boolean = false): Int {
        val bits = (0 until 8).map { column ->
            val along = (column * 40 + 20) / 320.0
            val argb = if (turned) {
                image.pixel(image.width / 2, (along * image.height).toInt())
            } else {
                image.pixel((along * image.width).toInt(), image.height / 2)
            }
            green(argb) > 128
        }
        assertTrue(bits[0], "a barcode frame starts with a white column: $bits")
        return (1 until 8).sumOf { if (bits[it]) 1 shl (it - 1) else 0 }
    }
}
