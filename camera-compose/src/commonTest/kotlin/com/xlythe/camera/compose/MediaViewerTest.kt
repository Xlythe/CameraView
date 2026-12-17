package com.xlythe.camera.compose

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.withContext

/**
 * The viewer and the thumbnail composed as an app composes them, over a fake platform: what each
 * asks the platform for, what the playback state says, and when players open and close.
 */
@OptIn(ExperimentalTestApi::class)
class MediaViewerTest : PlatformTest() {
    /** The test's own folder for temporary copies, emptied as it ends. */
    private val folder = platformTemporaryDirectory / "media-viewer-test-${kotlin.random.Random.nextLong()}"

    /** The fake platform. */
    private val platform = FakeMediaPlatform(folder).also { platformFileSystem.createDirectories(folder) }

    @AfterTest
    fun deleteCopies() {
        platformFileSystem.deleteRecursively(folder)
    }

    @Test
    fun aPictureIsDecodedUprightForTheViewerAndAgainOnlyAsItGrows() = runComposeUiTest {
        val state = PlaybackState()
        var size by mutableStateOf(IntSize(300, 200))
        val picture = Media(MediaSource.File("picture.jpg"), MimeType.JPEG, MediaOrientation.ROTATE_90, null)
        setContent {
            Platform { MediaViewer(picture, Modifier.pixels(size), state) }
        }
        waitForIdle()
        assertEquals(listOf("picture.jpg" to IntSize(200, 300)), platform.pictureRequests, "stored pixels lie across")
        assertEquals(PlaybackStatus.Ready, state.status)
        assertFalse(state.isPlaying)

        size = IntSize(600, 400)
        waitForIdle()
        size = IntSize(100, 100)
        waitForIdle()
        assertEquals(listOf(IntSize(200, 300), IntSize(400, 600)), platform.pictureRequests.map { it.second })
    }

    @Test
    fun aPictureThatCantBeDecodedFails() = runComposeUiTest {
        platform.pictures = { _, _ -> throw MediaException(MediaFailure.IoError) }
        val state = PlaybackState()
        setContent {
            Platform {
                MediaViewer(Media(MediaSource.File("junk.jpg"), MimeType.JPEG, MediaOrientation.NORMAL, null), Modifier.pixels(IntSize(100, 100)), state)
            }
        }
        waitForIdle()
        assertEquals(PlaybackStatus.Failed(MediaFailure.IoError), state.status)
    }

    @Test
    fun aVideoIsPlayedThroughTheStateAndPlacedByTheScale() = runComposeUiTest {
        val state = PlaybackState(playing = false)
        var scale by mutableStateOf(ContentScale.Fit)
        val clip = video("clip.mp4")
        setContent {
            Platform { MediaViewer(clip, Modifier.pixels(IntSize(400, 400)), state, scale) }
        }
        waitForIdle()
        val player = platform.players.single()
        assertEquals("clip.mp4", player.path)
        assertEquals(PlaybackStatus.Loading, state.status)

        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        waitForIdle()
        assertEquals(PlaybackStatus.Ready, state.status)
        assertEquals(2.seconds, state.duration)
        assertFalse("play" in player.commands, "waits to be played")
        assertEquals(IntRect(0, 50, 400, 350), player.placements.last())
        scale = ContentScale.Crop
        waitForIdle()
        assertEquals(IntRect(-66, 0, 467, 400), player.placements.last())

        // Playing, the position is read each frame, so the test steps the frames itself.
        mainClock.autoAdvance = false
        state.play()
        assertEquals("play", player.commands.last())
        waitForIdle()
        player.at = 1.seconds
        repeat(3) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        assertEquals(1.seconds, state.position, "read as it plays")
        state.pause()
        assertEquals("pause", player.commands.last())
        repeat(3) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        mainClock.autoAdvance = true
        waitForIdle()

        player.say(VideoEvent.Ended)
        waitForIdle()
        assertEquals(PlaybackStatus.Ended, state.status)
        assertEquals(2.seconds, state.position)
    }

    @Test
    fun seekingWhileResizingKeepsOnePlayerAndItsPlace() = runComposeUiTest {
        val state = PlaybackState(playing = false)
        var size by mutableStateOf(IntSize(400, 300))
        val clip = video("clip.mp4")
        setContent {
            Platform { MediaViewer(clip, Modifier.pixels(size), state) }
        }
        waitForIdle()
        val player = platform.players.single()
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        waitForIdle()
        for (step in 1..10) {
            size = IntSize(400 + step * 40, 300 + step * 10)
            state.seekTo((step * 150).milliseconds)
            waitForIdle()
        }
        assertEquals(1, platform.players.size, "opened once")
        assertFalse(player.closed)
        assertEquals("seek 1.5s", player.commands.last())
        assertEquals(1.5.seconds, state.position)
        // 800x400 fits a 4:3 video 533 wide, centred.
        assertEquals(IntRect(134, 0, 667, 400), player.placements.last())
    }

    @Test
    fun leavingTheCompositionClosesThePlayerAndItsTemporaryCopy() = runComposeUiTest {
        val state = PlaybackState()
        var shown by mutableStateOf(true)
        val inMemory = Media(MediaSource.Memory(ByteArray(64) { it.toByte() }), MimeType.MP4, MediaOrientation.NORMAL, null)
        setContent {
            Platform {
                if (shown) MediaViewer(inMemory, Modifier.pixels(IntSize(100, 100)), state)
            }
        }
        // Copied off the main thread.
        awaitUntil { platform.players.isNotEmpty() }
        val player = platform.players.single()
        assertEquals(1, platformFileSystem.list(folder).size, "copied to a file to play")
        assertTrue(player.path.startsWith(folder.toString()))

        shown = false
        awaitUntil { platformFileSystem.list(folder).isEmpty() }
        assertTrue(player.closed)
        assertEquals(emptyList(), platformFileSystem.list(folder), "the copy is deleted")
        player.say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        waitForIdle()
        assertEquals(PlaybackStatus.Loading, state.status, "a closed video is no longer heard")
    }

    @Test
    fun otherMediaClosesTheLastVideoAndOpensItsOwn() = runComposeUiTest {
        val state = PlaybackState(playing = false)
        var media by mutableStateOf(video("first.mp4"))
        setContent {
            Platform { MediaViewer(media, Modifier.pixels(IntSize(100, 100)), state) }
        }
        waitForIdle()
        platform.players.single().say(VideoEvent.Ready(2.seconds, IntSize(320, 240)))
        waitForIdle()
        media = video("second.mp4")
        waitForIdle()
        assertEquals(listOf("first.mp4", "second.mp4"), platform.players.map { it.path })
        assertTrue(platform.players[0].closed)
        assertFalse(platform.players[1].closed)
        assertEquals(PlaybackStatus.Loading, state.status, "the new video isn't open yet")
    }

    @Test
    fun mediaWithNothingToReadIsNotFound() = runComposeUiTest {
        val state = PlaybackState()
        setContent {
            Platform {
                MediaViewer(Media(null, MimeType.MP4, MediaOrientation.NORMAL, null), Modifier.pixels(IntSize(100, 100)), state)
            }
        }
        waitForIdle()
        assertEquals(PlaybackStatus.Failed(MediaFailure.NotFound), state.status)
        assertTrue(platform.players.isEmpty())
    }

    @Test
    fun aThumbnailDecodesOnlyWhatItsSpaceNeeds() = runComposeUiTest {
        var shown: ImageBitmap? = null
        platform.pictures = { _, size -> ImageBitmap(size.width, size.height).also { shown = it } }
        val clip = video("clip.mp4")
        setContent {
            Platform {
                MediaThumbnail(clip, Modifier.pixels(IntSize(120, 90)), position = 1.5.seconds)
                MediaThumbnail(
                    Media(MediaSource.File("picture.jpg"), MimeType.JPEG, MediaOrientation.ROTATE_270, null),
                    Modifier.pixels(IntSize(64, 48)))
            }
        }
        waitForIdle()
        assertEquals(listOf(Triple("clip.mp4", 1.5.seconds, IntSize(120, 90))), platform.frameRequests)
        assertEquals(listOf("picture.jpg" to IntSize(48, 64)), platform.pictureRequests)
        assertIs<ImageBitmap>(shown)
        assertTrue(platform.players.isEmpty(), "a thumbnail plays nothing")
    }

    @Test
    fun aThumbnailThatCantBeDecodedShowsNothing() = runComposeUiTest {
        platform.frames = { _, _, _ -> throw MediaException(MediaFailure.IoError) }
        setContent {
            Platform { MediaThumbnail(video("junk.mp4"), Modifier.pixels(IntSize(120, 90))) }
        }
        waitForIdle()
        assertEquals(1, platform.frameRequests.size)
    }

    /** A video file at [path]. */
    private fun video(path: String) = Media(MediaSource.File(path), MimeType.MP4, MediaOrientation.NORMAL, null)

    /**
     * Waits for [condition] as [ComposeUiTest.waitUntil] does, but suspends between checks, so
     * work the code under test sent off the test's thread can run. In a browser that work waits
     * for the page's one thread, which waitUntil's loop holds until it times out.
     */
    private suspend fun ComposeUiTest.awaitUntil(condition: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            check(start.elapsedNow() < 5.seconds) { "timed out" }
            waitForIdle()
            // An empty hop through the IO dispatcher lets everything already queued there run.
            withContext(ioDispatcher) {}
        }
    }

    /** Shows [content] over the fake platform. */
    @Composable
    private fun Platform(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalMediaPlatform provides platform, content = content)
    }
}

/** Exactly [size] pixels. */
@Composable
private fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
    requiredSize(size.width.toDp(), size.height.toDp())
}
