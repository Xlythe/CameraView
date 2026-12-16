package com.xlythe.sample.multiplatform

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.xlythe.camera.compose.CameraInfo
import com.xlythe.camera.compose.rememberCameraSession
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
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.fail

/**
 * The desktop app on this machine's own cameras, through the library's own provider. On a
 * machine with none, such as a build machine, the app shows that there's none. Rendered
 * offscreen, and in a real window where there's a display to put one on. A machine that lists a
 * camera skips these rather than open it.
 *
 * On macOS, the app's first request for the camera shows the system's prompt on the terminal's
 * behalf, which a test can't answer, so these run there only with -Psample.macos=true.
 */
@OptIn(ExperimentalTestApi::class)
class CameraAppDesktopTest {
    @BeforeTest
    fun onlyWhereNoCameraOpensAndNoPromptShows() {
        val mac = System.getProperty("os.name").startsWith("Mac")
        assumeTrue(
            "On macOS the app would show the system's camera prompt",
            !mac || System.getProperty("sample.macos") == "true",
        )
        assumeTrue("This machine lists a camera, which the app would open", camerasListed().isEmpty())
    }

    @Test
    fun theAppShowsThatThereIsNoCamera() = runComposeUiTest {
        setContent { CameraApp() }
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            onAllNodesWithContentDescription(NO_CAMERA).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * The controls right to left at twice the text size, with no camera: each reads aloud by its
     * description or label, the grid switch sits at the start, now the right, and the shutter,
     * the record button and every setting and photo mode wait for a camera, disabled. Saved as a
     * PNG in the folder -Psample.screenshots names.
     */
    @Test
    fun theControlsReadAloudAndWaitForACameraRightToLeftInLargeText() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) { CameraApp() }
        }
        waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            onAllNodesWithContentDescription(NO_CAMERA).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithContentDescription("Take a picture").assertIsNotEnabled()
        onNodeWithContentDescription("Start recording").assertIsNotEnabled()
        val grid = onNodeWithContentDescription("Show the grid").assertHasClickAction().fetchSemanticsNode()
        val width = onRoot().fetchSemanticsNode().size.width
        assertTrue(grid.boundsInRoot.left > width / 2, "the grid switch starts on the right")

        onNodeWithContentDescription("Settings").performClick()
        // Past the sheet's slide in, so the picture shows where it settles.
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        for (label in listOf("Torch", "Focus lock", "Exposure lock", "Record sound")) {
            onNode(hasText(label) and isToggleable()).assertIsNotEnabled()
        }
        for (mode in listOf("Auto", "HDR", "Night", "Portrait")) {
            onNode(hasText(mode) and hasClickAction()).assertIsNotEnabled()
        }
        System.getProperty("sample.screenshots")?.let { folder ->
            val shots = File(folder).apply { mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shots, "settings-rtl-large-text.png"))
        }
    }

    /**
     * The app in a window on screen, drawn by the window's own Skia layer, which is what this
     * reads back: with -Psample.window=true where there's a display, and saved as a PNG in the
     * folder -Psample.screenshots names.
     */
    @Test
    fun theAppShowsThatThereIsNoCameraInAWindow() {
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
            renderUntil(screenshot) { showsBadge(it) }.close()
            // The badge fades in, so the picture is taken once it has.
            Thread.sleep(SETTLE_MILLIS)
            val shown = renderUntil(screenshot) { showsBadge(it) }
            System.getProperty("sample.screenshots")?.let { folder ->
                val os = System.getProperty("os.name").substringBefore(' ').lowercase()
                val name = "desktop-$os-no-camera.png"
                val png = assertNotNull(shown.encodeToData(EncodedImageFormat.PNG)).bytes
                File(folder).apply { mkdirs() }.resolve(name).writeBytes(png)
            }
            shown.close()
        } finally {
            SwingUtilities.invokeAndWait { window.dispose() }
        }
    }

    /**
     * The cameras the library lists on this machine, as an app's session lists them: read from
     * a session that opens nothing.
     */
    private fun camerasListed(): List<CameraInfo> {
        var listed: List<CameraInfo> = emptyList()
        val scene = ImageComposeScene(1, 1, Density(1f)) {
            val cameras by rememberCameraSession().cameras.collectAsState()
            SideEffect { listed = cameras }
        }
        try {
            scene.render()
            // Long enough for a device monitor that's asked rather than told, as on macOS.
            Thread.sleep(LISTING_MILLIS)
            Snapshot.sendApplyNotifications()
            scene.render()
        } finally {
            scene.close()
        }
        return listed
    }

    /** Whether [image] shows the badge's light icon at its middle, where the app centres it. */
    private fun showsBadge(image: Image): Boolean {
        val half = BADGE_ICON_PIXELS / 2
        for (y in image.height / 2 - half until image.height / 2 + half step 2) {
            for (x in image.width / 2 - half until image.width / 2 + half step 2) {
                val color = image.pixel(x, y)
                if (listOf(16, 8, 0).all { (color ushr it and 0xff) > 0xc0 }) return true
            }
        }
        return false
    }

    /** Renders with [render] until [done] says what it drew is ready, and returns that image. */
    private fun renderUntil(render: () -> Image?, done: (Image) -> Boolean): Image {
        val deadline = System.nanoTime() + TIMEOUT_MILLIS * 1_000_000L
        while (System.nanoTime() < deadline) {
            Snapshot.sendApplyNotifications()
            val image = render()
            if (image != null) {
                if (done(image)) return image
                image.close()
            }
            Thread.sleep(50)
        }
        fail("The app never showed that there's no camera")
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
        /** What screen readers read for the app's badge when the system lists no camera. */
        const val NO_CAMERA = "No camera"

        /** The window's size: the app's own default. */
        const val WIDTH = 960

        /** The window's height. */
        const val HEIGHT = 600

        /** The badge's icon, 56 dp, at the window's density of 1 or 2. */
        const val BADGE_ICON_PIXELS = 56

        /** How long the app has to show that there's no camera. */
        const val TIMEOUT_MILLIS = 15_000L

        /** How long the camera list has to settle before it's read. */
        const val LISTING_MILLIS = 1_500L

        /** How long the badge takes to fade in: its crossfade, with room. */
        const val SETTLE_MILLIS = 1_000L
    }
}
