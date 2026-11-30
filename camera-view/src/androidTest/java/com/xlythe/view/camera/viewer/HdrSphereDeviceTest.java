package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.HdrDeviceEvidence;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.gl.HdrEglSurface;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A 360° HLG or PQ video in MediaView, drawn in HDR where the display shows HDR: into the
 * TextureView's texture through a 10-bit window surface in HLG or PQ, the window in HDR colour
 * mode, reading brighter than SDR white, looking around by drag and by heading, and turned; in
 * SDR while faded; and on a display without HDR, in SDR throughout.
 *
 * <p>The clips are the test assets hdr360/*-equirect.mp4 (see {@code HdrYuvDeviceTest}), made 360°
 * here by {@link SphericalMp4Writer}. Ahead is red, to the right green, behind blue, to the left
 * yellow, with white above and near-black below, so a turn or a mirror shows.</p>
 *
 * <p>A screenshot cannot show HDR, so brightness is read in a copy of the window, against a white
 * view in the same copy; the screenshots show what is where.</p>
 */
@RunWith(AndroidJUnit4.class)
public class HdrSphereDeviceTest {
    private static final String TAG = "HdrSphereDevice";

    /** How long a step is given. */
    private static final long TIMEOUT_MILLIS = 15_000;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    private Context mContext;
    private ActivityScenario<ViewerTestActivity> mScenario;
    private File mDirectory;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mScenario = mActivity.getScenario();
        mDirectory = new File(mContext.getCacheDir(), "hdr-sphere");
        assertTrue(mDirectory.isDirectory() || mDirectory.mkdirs());
        assumeTrue("no decoder here plays 10-bit HEVC, as the test clips are",
                HdrDeviceEvidence.decodesHevcMain10());
    }

    @Test
    public void anHlg360VideoIsDrawnInHdr() throws Exception {
        drawsInHdr("hlg", HdrEglSurface.HLG, MediaTags.TRANSFER_HLG);
    }

    @Test
    public void aPq360VideoIsDrawnInHdr() throws Exception {
        drawsInHdr("pq", HdrEglSurface.PQ, MediaTags.TRANSFER_PQ);
    }

    /**
     * Looks slowly all the way round and up and down, for a screen recording taken alongside;
     * HDR has to hold throughout.
     */
    @Test
    public void lookAroundForTheRecording() throws Exception {
        File video = spherical("hlg");
        MediaView view = show(video);
        PhotosphereView sphere = sphereOf(view);
        boolean hdr = isHdrDisplay();
        if (hdr) {
            assertTrue("the sphere never went HDR", waitFor(() -> isHdr(sphere)));
        }
        for (int step = 0; step <= 72; step++) {
            double heading = step * 5;
            double pitch = 40 * Math.sin(step / 72.0 * 4 * Math.PI);
            onMain(() -> sphere.lookAt(heading, pitch));
            SystemClock.sleep(110);
            if (hdr && step % 12 == 0) {
                AtomicBoolean still = new AtomicBoolean();
                onMain(() -> still.set(isHdr(sphere)));
                assertTrue("HDR let go at heading " + heading, still.get());
            }
        }
        drag(sphere, -400);
        SystemClock.sleep(1000);
        remove(view);
    }

    private void drawsInHdr(String name, @HdrEglSurface.ColorSpace int colorSpace,
            @MediaTags.Transfer int transfer) throws Exception {
        File video = spherical(name);
        MediaTags tags = MediaTags.open(video);
        assertNotNull("the writer's metadata is not read", tags.getSphericalVideo());
        assertEquals(transfer, tags.getVideoTransfer());

        MediaView view = show(video);
        PhotosphereView sphere = sphereOf(view);
        logWindow(name + "-before");

        if (!isHdrDisplay()) {
            SystemClock.sleep(1500);
            onMain(() -> {
                assertEquals(HdrEglSurface.NONE, sphere.getHdrMode());
                assertFalse(sphere.getHdrStreams().isShowing());
                logWindow(name + "-sdr-display");
            });
            HdrDeviceEvidence.compositor(TAG, name + "-sdr-display");
            expect(sphere, 0, 0, 'R', name + "-sdr-display-ahead");
            expect(sphere, 90, 0, 'G', name + "-sdr-display-right");
            remove(view);
            return;
        }

        View white = addWhite();
        assertTrue(name + " never went HDR", waitFor(() -> isHdr(sphere)));
        onMain(() -> assertEquals(colorSpace, sphere.getHdrMode()));
        SystemClock.sleep(1500);
        AtomicInteger mode = new AtomicInteger();
        onMain(() -> {
            mode.set(activity().getWindow().getColorMode());
            logWindow(name + "-hdr");
        });
        assertEquals(ActivityInfo.COLOR_MODE_HDR, mode.get());

        // Looking around: the colours are where they belong, and it stays HDR.
        expect(sphere, 0, 0, 'R', name + "-hdr-ahead");
        expect(sphere, 90, 0, 'G', name + "-hdr-right");
        expect(sphere, 180, 0, 'B', name + "-hdr-behind");
        expect(sphere, -90, 0, 'Y', name + "-hdr-left");
        expect(sphere, 0, 70, 'W', name + "-hdr-up");
        onMain(() -> assertTrue(isHdr(sphere)));
        assertBrighterThanWhite(name + "-hdr-up", sphere, white);

        // A drag turns it, as on the TextureView.
        onMain(() -> sphere.lookAt(0, 0));
        double before = heading(sphere);
        drag(sphere, -300);
        double after = heading(sphere);
        Log.i(TAG, name + ": a drag turned the heading from " + before + " to " + after);
        assertNotEquals(before, after, 1);
        onMain(() -> assertTrue(isHdr(sphere)));

        // The gyroscope steering too; the phone is still, so only that nothing breaks is seen.
        onMain(() -> view.setGyroscopeEnabled(true));
        SystemClock.sleep(1000);
        onMain(() -> {
            assertTrue(sphere.isGyroscopeEnabled());
            assertTrue(isHdr(sphere));
        });
        HdrDeviceEvidence.screenshot("sphere-" + name + "-hdr-gyroscope");
        onMain(() -> view.setGyroscopeEnabled(false));

        // Turned a little: the TextureView draws it turned, and it stays HDR.
        onMain(() -> view.setRotation(5f));
        SystemClock.sleep(1000);
        onMain(() -> assertTrue(name + " left HDR when turned", isHdr(sphere)));
        expect(sphere, 0, 70, 'W', name + "-turned-up");
        assertBrighterThanWhite(name + "-turned-up", sphere, white);
        onMain(() -> view.setRotation(0f));

        // Faded: the sphere is drawn in SDR, as before HDR, and in HDR again once opaque. The
        // window itself stays in HDR, as MediaView holds it for HDR media, as it did before.
        onMain(() -> view.setAlpha(0.5f));
        assertTrue(name + " stayed HDR while faded", waitFor(() -> !isHdr(sphere)));
        HdrDeviceEvidence.screenshot("sphere-" + name + "-faded");
        onMain(() -> view.setAlpha(1f));
        assertTrue(name + " did not go HDR again", waitFor(() -> isHdr(sphere)));
        SystemClock.sleep(1000);
        remove(white);

        remove(view);
        SystemClock.sleep(800);
        onMain(() -> {
            logWindow(name + "-removed");
            assertEquals("the window stayed in HDR after the sphere went",
                    ActivityInfo.COLOR_MODE_DEFAULT, activity().getWindow().getColorMode());
        });
        HdrDeviceEvidence.compositor(TAG, name + "-removed");
    }

    /** Whether the sphere is drawn in HDR now, with the window in HDR colour mode. */
    private static boolean isHdr(PhotosphereView sphere) {
        return sphere.getHdrMode() != HdrEglSurface.NONE && sphere.getHdrStreams().isShowing();
    }

    /** A small white view, over the sphere and clear of the bars, for SDR white to read as. */
    private View addWhite() {
        AtomicReference<View> white = new AtomicReference<>();
        onMain(() -> {
            View view = new View(activity());
            view.setBackgroundColor(android.graphics.Color.WHITE);
            view.setTranslationZ(100f);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(120, 120);
            params.leftMargin = 120;
            params.topMargin = 400;
            activity().getRoot().addView(view, params);
            white.set(view);
        });
        return white.get();
    }

    /**
     * The middle of the sphere reads brighter than the white view in a copy of the window: HDR,
     * since an HDR window reads SDR white below the display's full range.
     */
    private void assertBrighterThanWhite(String label, View sphere, View white) throws Exception {
        AtomicReference<android.view.Window> window = new AtomicReference<>();
        android.graphics.Rect middle = new android.graphics.Rect();
        android.graphics.Rect whiteRect = new android.graphics.Rect();
        int[] size = new int[2];
        onMain(() -> {
            window.set(activity().getWindow());
            View decor = activity().getWindow().getDecorView();
            size[0] = decor.getWidth();
            size[1] = decor.getHeight();
            int[] at = new int[2];
            sphere.getLocationInWindow(at);
            int cx = at[0] + sphere.getWidth() / 2;
            int cy = at[1] + sphere.getHeight() / 2;
            middle.set(cx - 60, cy - 60, cx + 60, cy + 60);
            white.getLocationInWindow(at);
            whiteRect.set(at[0] + 30, at[1] + 30, at[0] + 90, at[1] + 90);
        });
        Bitmap copy = HdrDeviceEvidence.readWindow(window.get(), size[0], size[1]);
        float peak = HdrDeviceEvidence.peak(copy, middle);
        float sdrWhite = HdrDeviceEvidence.peak(copy, whiteRect);
        Log.i(TAG, String.format(java.util.Locale.US, "%s: the sphere peaks at %.3f, SDR white"
                + " at %.3f, %.2f times", label, peak, sdrWhite, peak / sdrWhite));
        // SDR never reads above SDR white. The HLG clip's white sits just above HLG's
        // reference white, so the margin is small.
        assertTrue(String.format(java.util.Locale.US, "%s: the sphere peaks at %.3f against SDR"
                + " white at %.3f, which is not HDR", label, peak, sdrWhite),
                peak > 1.1f * sdrWhite);
    }

    /** The asset made 360° by the writer, in the cache. */
    private File spherical(String name) throws IOException {
        Context test = InstrumentationRegistry.getInstrumentation().getContext();
        byte[] plain;
        try (InputStream in = test.getAssets().open("hdr360/" + name + "-equirect.mp4")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            plain = out.toByteArray();
        }
        File file = new File(mDirectory, name + "-360.mp4");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(SphericalMp4Writer.addEquirectangular(plain));
        }
        return file;
    }

    private MediaView show(File file) throws InterruptedException {
        AtomicReference<MediaView> created = new AtomicReference<>();
        onMain(() -> {
            MediaView view = new MediaView(activity());
            activity().getRoot().addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            view.setFile(file);
            created.set(view);
        });
        MediaView view = created.get();
        assertTrue(file.getName() + " did not show as a 360° video", waitFor(() ->
                view.getMediaType() == MediaView.SPHERICAL_VIDEO
                        && view.getContentView() instanceof PhotosphereView));
        assertTrue(file.getName() + " never played", waitFor(() -> {
            if (!view.isPlaying()) {
                view.play();
            }
            return view.isPlaying();
        }));
        return view;
    }

    private PhotosphereView sphereOf(MediaView view) {
        AtomicReference<PhotosphereView> sphere = new AtomicReference<>();
        onMain(() -> sphere.set((PhotosphereView) view.getContentView()));
        return sphere.get();
    }

    /** Points the sphere and checks the colour in the middle of the screen. */
    private void expect(PhotosphereView sphere, double heading, double pitch, char hue,
            String label) throws IOException {
        onMain(() -> sphere.lookAt(heading, pitch));
        SystemClock.sleep(600);
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        int[] location = new int[2];
        AtomicInteger width = new AtomicInteger();
        AtomicInteger height = new AtomicInteger();
        onMain(() -> {
            sphere.getLocationOnScreen(location);
            width.set(sphere.getWidth());
            height.set(sphere.getHeight());
        });
        HdrDeviceEvidence.screenshot("sphere-" + label);
        int color = screen.getPixel(location[0] + width.get() / 2,
                location[1] + height.get() / 2);
        Log.i(TAG, label + ": looking at " + heading + ", " + pitch + " shows #"
                + Integer.toHexString(color));
        assertEquals("Looking at " + heading + ", " + pitch, hue, ViewerDeviceTest.hue(color));
    }

    /** Drags across the sphere, from its middle, by a distance. */
    private void drag(View view, int dx) {
        int[] location = new int[2];
        AtomicInteger width = new AtomicInteger();
        AtomicInteger height = new AtomicInteger();
        onMain(() -> {
            view.getLocationOnScreen(location);
            width.set(view.getWidth());
            height.set(view.getHeight());
        });
        float x = location[0] + width.get() / 2f;
        float y = location[1] + height.get() / 2f;
        long down = SystemClock.uptimeMillis();
        inject(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0));
        for (int i = 1; i <= 10; i++) {
            inject(MotionEvent.obtain(down, down + i * 16, MotionEvent.ACTION_MOVE,
                    x + dx * i / 10f, y, 0));
        }
        inject(MotionEvent.obtain(down, down + 200, MotionEvent.ACTION_UP, x + dx, y, 0));
        SystemClock.sleep(500);
    }

    private static void inject(MotionEvent event) {
        InstrumentationRegistry.getInstrumentation().getUiAutomation().injectInputEvent(event,
                true);
        event.recycle();
    }

    private boolean isHdrDisplay() {
        AtomicBoolean hdr = new AtomicBoolean();
        onMain(() -> {
            Display display = activity().getWindow().getDecorView().getDisplay();
            hdr.set(display != null && display.isHdr());
        });
        return hdr.get();
    }

    private void remove(View view) {
        onMain(() -> activity().getRoot().removeView(view));
    }

    private void logWindow(String label) {
        Display display = activity().getWindow().getDecorView().getDisplay();
        Log.i(TAG, label + ": windowColorMode=" + activity().getWindow().getColorMode()
                + " hdrSdrRatio=" + (Build.VERSION.SDK_INT >= 34 && display != null
                        ? display.getHdrSdrRatio() : -1f));
    }

    private ViewerTestActivity activity() {
        AtomicReference<ViewerTestActivity> activity = new AtomicReference<>();
        mScenario.onActivity(activity::set);
        return activity.get();
    }

    private void onMain(Runnable runnable) {
        mScenario.onActivity(activity -> runnable.run());
    }

    private double heading(PhotosphereView sphere) {
        double[] value = new double[1];
        mScenario.onActivity(activity -> value[0] = sphere.getHeading());
        return value[0];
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
