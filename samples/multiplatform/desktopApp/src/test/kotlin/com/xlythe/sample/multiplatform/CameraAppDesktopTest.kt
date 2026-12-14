package com.xlythe.sample.multiplatform

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.Density
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skiko.SkiaLayer
import org.junit.Assume.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.io.File
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop app on GStreamer test patterns, which the library lists in place of the machine's
 * cameras when asked: the whole app, session and stream are the real ones, and no camera is
 * opened. Rendered offscreen, and in a real window where there's a display to put one on.
 */
class CameraAppDesktopTest {
    @BeforeTest
    fun listTestPatterns() {
        // A laptop's camera facing the user, then one plugged in.
        System.setProperty(PATTERNS, "smpte,ball")
    }

    @AfterTest
    fun clearTestPatterns() {
        System.clearProperty(PATTERNS)
    }

    @Test
    fun theAppShowsTheFirstCameraFullScreen() {
        val scene = ImageComposeScene(WIDTH, HEIGHT, Density(1f)) { CameraApp() }
        try {
            val shown = renderUntil({ scene.render(System.nanoTime()) }) { isCameraFrame(it) }
            shown.close()
        } finally {
            scene.close()
        }
    }

    /**
     * The app in a window on screen, drawn by the window's own Skia layer, which is what this
     * reads back: with -Psample.window=true where there's a display, and saved as a PNG in the
     * folder -Psample.screenshots names.
     */
    @Test
    fun theAppShowsTheFirstCameraInAWindow() {
        assumeTrue("Needs a display", System.getProperty("sample.window") == "true")
        lateinit var window: ComposeWindow
        SwingUtilities.invokeAndWait {
            window = ComposeWindow()
            window.title = "Camera"
            window.size = Dimension(WIDTH, HEIGHT)
            window.setContent { CameraApp() }
            window.isVisible = true
        }
        try {
            val layer = assertNotNull(skiaLayerIn(window), "The window has no Skia layer")
            val screenshot = { onEdt { layer.screenshot() }?.let(::imageOf) }
            renderUntil(screenshot) { isCameraFrame(it) }.close()
            // The first frames draw while the session still opens; once it says Open, the
            // spinner fades out over the frame, so the picture is taken after that.
            Thread.sleep(SETTLE_MILLIS)
            val shown = renderUntil(screenshot) { isCameraFrame(it) }
            System.getProperty("sample.screenshots")?.let { folder ->
                val os = System.getProperty("os.name").substringBefore(' ').lowercase()
                val name = "desktop-$os.png"
                val png = assertNotNull(shown.encodeToData(EncodedImageFormat.PNG)).bytes
                File(folder).apply { mkdirs() }.resolve(name).writeBytes(png)
            }
            shown.close()
        } finally {
            SwingUtilities.invokeAndWait { window.dispose() }
        }
    }

    /** Whether [image] shows SMPTE's bars at its middle, as the first camera streams them. */
    private fun isCameraFrame(image: Image): Boolean {
        val middle = image.pixel(image.width / 2, image.height / 3)
        // Not the app's black, nor a dimmed or blank frame: a bright bar.
        return listOf(16, 8, 0).maxOf { middle ushr it and 0xff } > 0xa0
    }

    /** Renders with [render] until [done] says what it drew is ready, and returns that image. */
    private fun renderUntil(render: () -> Image?, done: (Image) -> Boolean): Image {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            Snapshot.sendApplyNotifications()
            val image = render()
            if (image != null) {
                if (done(image)) return image
                image.close()
            }
            Thread.sleep(50)
        }
        fail("The camera never showed")
    }

    /** The Skia layer that draws [component], wherever it sits in the window. */
    private fun skiaLayerIn(component: Component): SkiaLayer? = when (component) {
        is SkiaLayer -> component
        is Container -> component.components.firstNotNullOfOrNull { skiaLayerIn(it) }
        else -> null
    }

    /** [block]'s result, run on Swing's thread, where the window's layer is read. */
    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    /** An image of [bitmap]'s pixels, which lets the bitmap go. */
    private fun imageOf(bitmap: Bitmap): Image =
        try {
            Image.makeFromBitmap(bitmap.apply { setImmutable() })
        } finally {
            bitmap.close()
        }

    /** [image]'s pixel at ([x], [y]) as ARGB. */
    private fun Image.pixel(x: Int, y: Int): Int {
        val bitmap = Bitmap()
        try {
            bitmap.allocPixels(ImageInfo(1, 1, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
            check(readPixels(bitmap, x, y)) { "Couldn't read ($x, $y)" }
            return bitmap.getColor(0, 0)
        } finally {
            bitmap.close()
        }
    }

    private companion object {
        /** The library's switch for test patterns. */
        const val PATTERNS = "com.xlythe.camera.desktop.testPatterns"

        /** The window's size: the app's own default. */
        const val WIDTH = 960

        /** The window's height. */
        const val HEIGHT = 600

        /** How long the overlay takes to settle once the session opens: its fade, with room. */
        const val SETTLE_MILLIS = 1_000L
    }
}
