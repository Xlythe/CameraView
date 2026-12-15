package com.xlythe.camera.compose

import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.SystemClock
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.xlythe.view.camera.VideoView
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [PlaybackContract] on a device: camera-view's VideoView, shown in an activity as the viewer
 * shows it, MediaMetadataRetriever and BitmapFactory on the shared corpus. The frame a player
 * shows is read back from its TextureView. Sound plays at volume 0.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackContractDeviceTest : PlaybackContract() {
    /** What runs the test. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The running test's name, for its numbers. */
    @get:Rule
    val name = TestName()

    override fun withMedia(test: suspend PlaybackScene.() -> Unit) {
        val folder = File(instrumentation.targetContext.cacheDir, "playback-contract")
        folder.deleteRecursively()
        folder.mkdirs()
        try {
            ActivityScenario.launch(PlaybackActivity::class.java).use { scenario ->
                var activity: PlaybackActivity? = null
                scenario.onActivity { activity = it }
                val host = checkNotNull(activity)
                val media = AndroidMedia(host)
                val started = System.nanoTime()
                runBlocking {
                    object : PlaybackScene {
                        override val platform = media
                        override fun file(name: String, bytes: ByteArray): String =
                            File(folder, name).apply { writeBytes(bytes) }.path
                        override suspend fun <T> onPlayerThread(block: () -> T): T =
                            withContext(Dispatchers.Main) { block() }
                        override suspend fun idle(millis: Long) = delay(millis)
                        override suspend fun show(player: VideoPlayer, size: IntSize) =
                            withContext(Dispatchers.Main) {
                                player.volume = 0f
                                host.hosted = player to size
                            }
                        override suspend fun shownFrame(player: VideoPlayer): ImageBitmap? =
                            withContext(Dispatchers.Main) {
                                val view = (player as AndroidVideoPlayer).view
                                val texture = (0 until view.childCount).map(view::getChildAt)
                                    .filterIsInstance<TextureView>().firstOrNull()
                                texture?.bitmap?.asImageBitmap()
                            }
                    }.test()
                }
                Log.i(TAG, "playback sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} " +
                    "test=${name.methodName} ms=${(System.nanoTime() - started) / 1_000_000}")
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    private companion object {
        /** The log tag the numbers go under. */
        const val TAG = "PlaybackContract"
    }
}

/**
 * The viewer on a device, as an app composes it: its video placed as the scale says, and a tap
 * reaching the app rather than the player.
 */
@RunWith(AndroidJUnit4::class)
class MediaViewerDeviceTest {
    /** What runs the test. */
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun theVideoIsPlacedByTheScaleAndATapReachesTheApp() {
        val folder = File(instrumentation.targetContext.cacheDir, "media-viewer")
        folder.deleteRecursively()
        folder.mkdirs()
        val clip = File(folder, "barcode.mp4").apply {
            writeBytes(Base64.decode(PlaybackCorpus.BARCODE_30FPS.filterNot { it.isWhitespace() }))
        }
        val media = Media(MediaSource.File(clip.path), MimeType.MP4, MediaOrientation.NORMAL, null)
        val state = PlaybackState(playing = false, volume = 0f)
        var taps = 0
        try {
            ActivityScenario.launch(PlaybackActivity::class.java).use { scenario ->
                scenario.onActivity {
                    it.content = { MediaViewer(media, Modifier.fillMaxSize().clickable { taps++ }, state) }
                }
                val deadline = System.currentTimeMillis() + 10_000
                while (onMain { state.status } == PlaybackStatus.Loading && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                assertEquals(PlaybackStatus.Ready, onMain { state.status })
                instrumentation.waitForIdleSync()

                var root: View? = null
                scenario.onActivity { root = it.window.decorView }
                val window = checkNotNull(root)
                val video = onMain { window.findVideo() }
                assertNotNull(video, "the viewer shows the video in a VideoView")
                val (windowWidth, windowHeight) = onMain { window.width to window.height }
                // The view is placed in the frame after the one that heard the video's size.
                var size = onMain { video.width to video.height }
                val placed = System.currentTimeMillis() + 5_000
                while (abs(size.first * 3 - size.second * 4) > 8 && System.currentTimeMillis() < placed) {
                    Thread.sleep(16)
                    size = onMain { video.width to video.height }
                }
                val (width, height) = size
                assertTrue(abs(width * 3 - height * 4) <= 8, "${width}x$height keeps 4:3")
                assertTrue(width == windowWidth || height == windowHeight, "fits ${windowWidth}x$windowHeight: ${width}x$height")

                val now = SystemClock.uptimeMillis()
                val x = windowWidth / 2f
                val y = windowHeight / 2f
                instrumentation.sendPointerSync(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0))
                instrumentation.sendPointerSync(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0))
                instrumentation.waitForIdleSync()
                assertEquals(1, taps, "the app heard the tap")
                assertFalse(onMain { state.isPlaying }, "the player didn't take it as play")
                assertFalse(onMain { video.isPlaying })
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    /** [read]'s result, on the main thread. */
    private fun <T> onMain(read: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(read) }
        return checkNotNull(result).getOrThrow()
    }

    /** The first VideoView in this tree, or null. */
    private fun View.findVideo(): VideoView? {
        if (this is VideoView) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findVideo()?.let { return it }
        return null
    }
}

/**
 * Shows what a test hands it: a player at exactly the size it says, in pixels, or content of its
 * own.
 */
class PlaybackActivity : ComponentActivity() {
    /** The player shown and its size, or null. */
    internal var hosted: Pair<VideoPlayer, IntSize>? by mutableStateOf(null)

    /** Content to show instead, or null. */
    internal var content: (@Composable () -> Unit)? by mutableStateOf(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Box(Modifier.fillMaxSize()) {
                content?.invoke()
                hosted?.let { (player, size) ->
                    // Each player is a piece of composition of its own, which leaves with it.
                    key(player) {
                        Box(
                            Modifier.layout { measurable, _ ->
                                val placeable = measurable.measure(Constraints.fixed(size.width, size.height))
                                layout(size.width, size.height) { placeable.place(0, 0) }
                            },
                        ) {
                            player.Content(IntRect(0, 0, size.width, size.height), Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}
