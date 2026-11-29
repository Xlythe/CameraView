package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import androidx.compose.ui.platform.ComposeView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.HdrDeviceEvidence;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.VideoViewAccess;
import com.xlythe.view.camera.gl.HdrEglSurface;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An HLG video on the HDR surface, inside a view that clips it to a rounded rectangle - by its
 * outline, and by Compose's clip - fades it, turns it and mirrors it: clipped and faded it stays
 * HDR, with the window drawn over the corners; turned or mirrored it stays HDR, drawn through
 * GL, where EGL offers the colour space, and otherwise goes to the TextureView.
 *
 * <p>The window behind is magenta, so a corner that shows magenta is clipped and one that shows
 * the video is not. The compositor's account is logged for each step. The video is pushed to
 * /data/local/tmp/hdr-media/hlg.mp4; without it, or on a display without HDR, this skips.</p>
 */
@RunWith(AndroidJUnit4.class)
public class HdrClipDeviceTest {
    private static final String TAG = "HdrClipDevice";
    private static final String PUSHED = "/data/local/tmp/hdr-media/hlg.mp4";
    private static final int WIDTH = 900;
    private static final int HEIGHT = 1400;
    private static final int LEFT = 90;
    private static final int TOP = 300;
    private static final int RADIUS = 160;
    private static final long TIMEOUT_MILLIS = 15_000;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    private ActivityScenario<ViewerTestActivity> mScenario;
    private File mFile;

    @Before
    public void setUp() throws Exception {
        mScenario = mActivity.getScenario();
        mFile = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir(), "hdr-clip.mp4");
        assumeTrue("the video was not pushed", HdrDeviceEvidence.copyFromShell(PUSHED, mFile));
        AtomicBoolean hdr = new AtomicBoolean();
        mScenario.onActivity(activity -> {
            Display display = activity.getWindow().getDecorView().getDisplay();
            hdr.set(display != null && display.isHdr());
            activity.getRoot().setBackgroundColor(Color.MAGENTA);
        });
        assumeTrue("this display cannot show HDR", hdr.get());
        assumeTrue("no decoder here plays 10-bit HEVC, as the test clips are",
                HdrDeviceEvidence.decodesHevcMain10());
    }

    /** Clipped to a rounded outline, then faded, then turned, then mirrored. */
    @Test
    public void aRoundedClipAndAlphaKeepHdrAndATurnOrMirrorDoesNot() throws Exception {
        AtomicReference<FrameLayout> boxRef = new AtomicReference<>();
        AtomicReference<VideoView> videoRef = new AtomicReference<>();
        mScenario.onActivity(activity -> {
            FrameLayout box = new FrameLayout(activity);
            box.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), RADIUS);
                }
            });
            box.setClipToOutline(true);
            VideoView video = new VideoView(activity);
            box.addView(video, new FrameLayout.LayoutParams(-1, -1));
            activity.getRoot().addView(box, placed());
            video.setFile(mFile);
            boxRef.set(box);
            videoRef.set(video);
        });
        FrameLayout box = boxRef.get();
        VideoView video = videoRef.get();
        assertTrue("the video never reached the HDR surface",
                waitFor(() -> VideoViewAccess.isShowingHdr(video)));
        onMain(video::play);
        SystemClock.sleep(2000);

        int opaque = shows("outline-clip", box, true);
        assertEquals(ActivityInfo.COLOR_MODE_HDR, colorMode());

        // Faded: the SurfaceView takes the alpha, and stays HDR.
        onMain(() -> box.setAlpha(0.5f));
        SystemClock.sleep(1000);
        int faded = shows("outline-clip-alpha", box, Build.VERSION.SDK_INT >= 29);
        if (Build.VERSION.SDK_INT >= 29) {
            SurfaceView surfaceView = VideoViewAccess.hdrSurfaceView(video);
            assertNotNull(surfaceView);
            AtomicReference<Float> alpha = new AtomicReference<>();
            onMain(() -> alpha.set(surfaceView.getAlpha()));
            assertEquals(0.5f, alpha.get(), 1e-4f);
            assertTrue(String.format(Locale.US, "faded, the middle still shows #%08x", faded),
                    faded != opaque);
        }
        onMain(() -> box.setAlpha(1f));

        // Turned: the SurfaceView cannot be, so the video is drawn turned into it through GL
        // where EGL offers HLG, and otherwise goes to the TextureView.
        boolean relays = Build.VERSION.SDK_INT >= 33 && HdrEglSurface.isSupported(HdrEglSurface.HLG);
        Log.i(TAG, "relays a turned video: " + relays);
        onMain(() -> box.setRotation(15f));
        turnedOrMirrored("turned", video, box, relays);
        onMain(() -> box.setRotation(0f));
        assertTrue("the video did not come back to the HDR surface once upright",
                waitFor(() -> VideoViewAccess.isShowingHdr(video)
                        && !VideoViewAccess.isRelayingHdr(video)));

        // Mirrored by a parent: the same.
        onMain(() -> box.setScaleX(-1f));
        turnedOrMirrored("mirrored", video, box, relays);
        onMain(() -> box.setScaleX(1f));
        assertTrue(waitFor(() -> VideoViewAccess.isShowingHdr(video)
                && !VideoViewAccess.isRelayingHdr(video)));

        onMain(() -> box.removeAllViews());
        SystemClock.sleep(800);
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, colorMode());
    }

    /** Clipped by Compose, as Modifier.clip does: HDR, with the corners clipped. */
    @Test
    public void composesClipKeepsHdr() throws Exception {
        AtomicReference<ComposeView> composeRef = new AtomicReference<>();
        AtomicReference<VideoView> videoRef = new AtomicReference<>();
        mScenario.onActivity(activity -> {
            RoundedCompose.alpha.setFloatValue(1f);
            ComposeView compose = new ComposeView(activity);
            VideoView video = new VideoView(activity);
            video.setFile(mFile);
            RoundedCompose.show(compose, video);
            activity.getRoot().addView(compose, placed());
            composeRef.set(compose);
            videoRef.set(video);
        });
        VideoView video = videoRef.get();
        assertTrue("the video never reached the HDR surface",
                waitFor(() -> VideoViewAccess.isShowingHdr(video)));
        onMain(video::play);
        SystemClock.sleep(2000);
        shows("compose-clip", composeRef.get(), true);

        // Faded by Compose's alpha, which the view tree does not see: logged, not required.
        onMain(() -> RoundedCompose.alpha.setFloatValue(0.5f));
        SystemClock.sleep(1000);
        HdrDeviceEvidence.compositor(TAG, "compose-alpha");
        HdrDeviceEvidence.screenshot("clip-compose-alpha");
        Log.i(TAG, "compose-alpha: " + pixels(composeRef.get()));
        onMain(() -> composeRef.get().disposeComposition());
    }

    /**
     * Checks a turned or mirrored video: drawn through GL into an HLG layer where it relays, with
     * the middle showing the video, and otherwise on the TextureView with no HLG layer.
     */
    private void turnedOrMirrored(String label, VideoView video, View box, boolean relays)
            throws Exception {
        if (relays) {
            assertTrue("a " + label + " video was not drawn through GL",
                    waitFor(() -> VideoViewAccess.isRelayingHdr(video)));
        } else {
            assertTrue("a " + label + " video stayed on the HDR surface",
                    waitFor(() -> !VideoViewAccess.isShowingHdr(video)));
        }
        onMain(video::play);
        SystemClock.sleep(1500);
        String dump = HdrDeviceEvidence.compositor(TAG, label);
        // A screenshot only: a turned box reaches past the screen, where pixels cannot be read.
        HdrDeviceEvidence.screenshot("clip-" + label);
        assertEquals("a " + label + " video's HLG layer", relays, HdrDeviceEvidence.showsHdr(dump));
    }

    /**
     * Checks the video is HDR and clipped: an HLG layer composed, the four corners showing the
     * window behind, and the middle showing the video. Returns the middle's colour.
     */
    private int shows(String label, View box, boolean hdr) throws Exception {
        String dump = HdrDeviceEvidence.compositor(TAG, label);
        HdrDeviceEvidence.screenshot("clip-" + label);
        if (hdr) {
            assertTrue(label + ": no HLG layer composed", HdrDeviceEvidence.showsHdr(dump));
        }
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        int[] location = new int[2];
        onMain(() -> box.getLocationOnScreen(location));
        int[][] corners = {{6, 6}, {WIDTH - 7, 6}, {6, HEIGHT - 7}, {WIDTH - 7, HEIGHT - 7}};
        for (int[] corner : corners) {
            int color = screen.getPixel(location[0] + corner[0], location[1] + corner[1]);
            assertEquals(String.format(Locale.US, "%s: the corner at %d,%d shows #%08x, not the"
                            + " window behind", label, corner[0], corner[1], color),
                    Color.MAGENTA, color | 0xFF000000);
        }
        int middle = screen.getPixel(location[0] + WIDTH / 2, location[1] + HEIGHT / 2);
        Log.i(TAG, label + ": " + pixels(box));
        assertTrue(String.format(Locale.US, "%s: the middle shows #%08x, not the video", label,
                middle), (middle | 0xFF000000) != Color.MAGENTA);
        return middle;
    }

    /** The colours at the corners and the middle, for the log. */
    private String pixels(View box) {
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        int[] location = new int[2];
        onMain(() -> box.getLocationOnScreen(location));
        int[][] points = {{6, 6}, {WIDTH - 7, 6}, {6, HEIGHT - 7}, {WIDTH - 7, HEIGHT - 7},
                {WIDTH / 2, HEIGHT / 16}, {WIDTH / 2, HEIGHT / 2}};
        StringBuilder text = new StringBuilder();
        for (int[] point : points) {
            text.append(String.format(Locale.US, " (%d,%d)=#%08x", point[0], point[1],
                    screen.getPixel(location[0] + point[0], location[1] + point[1])));
        }
        return text.toString();
    }

    private static FrameLayout.LayoutParams placed() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(WIDTH, HEIGHT);
        params.leftMargin = LEFT;
        params.topMargin = TOP;
        return params;
    }

    private int colorMode() {
        int[] mode = new int[1];
        mScenario.onActivity(activity -> mode[0] = activity.getWindow().getColorMode());
        return mode[0];
    }

    private void onMain(Runnable runnable) {
        mScenario.onActivity(activity -> runnable.run());
    }

    private interface Condition {
        boolean met();
    }

    private boolean waitFor(Condition condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean met = new AtomicBoolean();
            mScenario.onActivity(activity -> met.set(condition.met()));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
