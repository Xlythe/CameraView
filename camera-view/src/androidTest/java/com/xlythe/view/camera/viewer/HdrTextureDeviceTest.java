package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.compose.ui.platform.ComposeView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.HdrDeviceEvidence;
import com.xlythe.view.camera.VideoView;
import com.xlythe.view.camera.VideoViewAccess;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An HLG video on the TextureView in an HDR window, under everything an app does to a view: a
 * rounded clip, by its outline and by Compose; a fade, a turn and a mirror, by View properties and
 * by Compose's graphicsLayer; a translucent window; View.draw and getBitmap. Each behaves as it did
 * before HDR, and the video stays HDR throughout.
 *
 * <p>HDR is measured in a copy of the window read back in linear extended range, against a white
 * view in the same copy: in an HDR window SDR white reads below 1, and HDR content above it. The
 * window behind is magenta, so a corner that reads magenta is clipped. The video is pushed to
 * /data/local/tmp/hdr-media/hlg.mp4; without it, before Android 14, or on a display without HDR,
 * this skips.</p>
 */
@RunWith(AndroidJUnit4.class)
public class HdrTextureDeviceTest {
    private static final String TAG = "HdrTextureDevice";
    private static final String PUSHED = "/data/local/tmp/hdr-media/hlg.mp4";
    private static final int WIDTH = 900;
    private static final int HEIGHT = 1400;
    private static final int LEFT = 90;
    private static final int TOP = 300;
    private static final int RADIUS = 160;
    /** The white view's side, and its distance from the top of the window's content. */
    private static final int WHITE = 120;
    /** How far above SDR white the video's brightest part has to read to count as HDR. */
    private static final float HDR_OVER_WHITE = 1.2f;
    private static final long TIMEOUT_MILLIS = 15_000;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    private ActivityScenario<ViewerTestActivity> mScenario;
    private File mFile;
    private View mWhite;

    @Before
    public void setUp() throws Exception {
        assumeTrue("a TextureView shows HDR from Android 14", Build.VERSION.SDK_INT >= 34);
        mScenario = mActivity.getScenario();
        mFile = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir(), "hdr-texture.mp4");
        assumeTrue("the video was not pushed", HdrDeviceEvidence.copyFromShell(PUSHED, mFile));
        AtomicBoolean hdr = new AtomicBoolean();
        mScenario.onActivity(activity -> {
            Display display = activity.getWindow().getDecorView().getDisplay();
            hdr.set(display != null && display.isHdr());
            activity.getRoot().setBackgroundColor(Color.MAGENTA);
            mWhite = new View(activity);
            mWhite.setBackgroundColor(Color.WHITE);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(WHITE, WHITE);
            params.leftMargin = LEFT;
            params.topMargin = WHITE;
            activity.getRoot().addView(mWhite, params);
        });
        assumeTrue("this display cannot show HDR", hdr.get());
        assumeTrue("no decoder here plays 10-bit HEVC, as the test clips are",
                HdrDeviceEvidence.decodesHevcMain10());
    }

    /**
     * Clipped to a rounded outline, then faded, turned and mirrored by View properties: each shows
     * as it always has, and HDR. getBitmap gets the frame, View.draw what it always did, and the
     * video plays at its own rate.
     */
    @Test
    public void viewsDrawAnHdrVideoAsTheyAlwaysHave() throws Exception {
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
            video.setShouldLoop(true);
            video.setFile(mFile);
            box.addView(video, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            activity.getRoot().addView(box, placed());
            boxRef.set(box);
            videoRef.set(video);
        });
        FrameLayout box = boxRef.get();
        VideoView video = videoRef.get();
        assertTrue("the video never went HDR", waitFor(() -> VideoViewAccess.isShowingHdr(video)));
        onMain(video::play);
        SystemClock.sleep(2_000);

        // The rate the TextureView is handed frames at, while HDR.
        TextureView texture = textureOf(video);
        AtomicInteger frames = new AtomicInteger();
        onMain(() -> countFrames(texture, frames));
        SystemClock.sleep(500);
        int before = frames.get();
        long since = SystemClock.elapsedRealtime();
        SystemClock.sleep(3_000);
        float rate = (frames.get() - before) * 1000f / (SystemClock.elapsedRealtime() - since);
        Log.i(TAG, String.format(Locale.US, "frames: %.1f a second", rate));
        assertTrue("the video played at " + rate + " frames a second", rate > 20f);

        Reading clipped = read("view-clip", box);
        clipped.assertHdr();
        clipped.assertCornersShowBehind();

        onMain(() -> box.setAlpha(0.5f));
        SystemClock.sleep(1_000);
        Reading faded = read("view-alpha", box);
        faded.assertFadedFrom(clipped);
        faded.assertCornersShowBehind();
        onMain(() -> box.setAlpha(1f));

        onMain(() -> box.setRotation(15f));
        SystemClock.sleep(1_000);
        Reading turned = read("view-turn", box);
        turned.assertHdr();
        turned.assertCornersShowBehind();
        onMain(() -> box.setRotation(0f));

        onMain(video::pause);
        SystemClock.sleep(1_000);
        Reading upright = read("view-paused", box);
        onMain(() -> box.setScaleX(-1f));
        SystemClock.sleep(1_000);
        Reading mirrored = read("view-mirror", box);
        mirrored.assertMirrorOf(upright);
        onMain(() -> box.setScaleX(1f));

        // getBitmap reads the frame the TextureView holds, which is the video's.
        AtomicReference<Bitmap> frame = new AtomicReference<>();
        onMain(() -> frame.set(texture.getBitmap()));
        assertNotNull("getBitmap gave nothing", frame.get());
        assertTrue("getBitmap gave a blank frame", varies(frame.get()));

        // View.draw on a software canvas, as view-screenshot libraries do: a TextureView draws
        // only in hardware, so the video is left out, as it always has been.
        AtomicReference<Bitmap> drawn = new AtomicReference<>();
        onMain(() -> {
            Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            box.draw(new Canvas(bitmap));
            drawn.set(bitmap);
        });
        Log.i(TAG, String.format(Locale.US, "View.draw: the middle is #%08x",
                drawn.get().getPixel(WIDTH / 2, HEIGHT / 2)));
        mScenario.onActivity(activity -> activity.getRoot().removeView(box));
        SystemClock.sleep(1_000);
        mScenario.onActivity(activity -> assertEquals(
                "the window stayed in HDR after the video went",
                ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode()));
    }

    /**
     * Clipped, faded, turned and mirrored by Compose's graphicsLayer, which never reaches the
     * View tree: the composition draws the TextureView as it always has, and it stays HDR.
     */
    @Test
    public void composeDrawsAnHdrVideoAsItAlwaysHas() throws Exception {
        AtomicReference<ComposeView> composeRef = new AtomicReference<>();
        AtomicReference<VideoView> videoRef = new AtomicReference<>();
        mScenario.onActivity(activity -> {
            RoundedCompose.alpha.setFloatValue(1f);
            RoundedCompose.rotation.setFloatValue(0f);
            RoundedCompose.scaleX.setFloatValue(1f);
            ComposeView compose = new ComposeView(activity);
            VideoView video = new VideoView(activity);
            video.setShouldLoop(true);
            video.setFile(mFile);
            RoundedCompose.show(compose, video);
            activity.getRoot().addView(compose, placed());
            composeRef.set(compose);
            videoRef.set(video);
        });
        ComposeView compose = composeRef.get();
        VideoView video = videoRef.get();
        assertTrue("the video never went HDR", waitFor(() -> VideoViewAccess.isShowingHdr(video)));
        onMain(video::play);
        SystemClock.sleep(2_000);

        Reading clipped = read("compose-clip", compose);
        clipped.assertHdr();
        clipped.assertCornersShowBehind();

        onMain(() -> RoundedCompose.alpha.setFloatValue(0.5f));
        SystemClock.sleep(1_000);
        Reading faded = read("compose-alpha", compose);
        faded.assertFadedFrom(clipped);
        faded.assertCornersShowBehind();
        onMain(() -> RoundedCompose.alpha.setFloatValue(1f));

        onMain(() -> RoundedCompose.rotation.setFloatValue(15f));
        SystemClock.sleep(1_000);
        Reading turned = read("compose-turn", compose);
        turned.assertHdr();
        turned.assertCornersShowBehind();
        onMain(() -> RoundedCompose.rotation.setFloatValue(0f));

        onMain(video::pause);
        SystemClock.sleep(1_000);
        Reading upright = read("compose-paused", compose);
        onMain(() -> RoundedCompose.scaleX.setFloatValue(-1f));
        SystemClock.sleep(1_000);
        Reading mirrored = read("compose-mirror", compose);
        mirrored.assertMirrorOf(upright);
        onMain(() -> {
            RoundedCompose.scaleX.setFloatValue(1f);
            compose.disposeComposition();
        });
    }

    /**
     * In a translucent window with no background, what is behind the window shows around the
     * video and through it where it is faded: the window's own pixels are see-through there, as
     * they always were.
     */
    @Test
    public void aTranslucentWindowShowsWhatIsBehindIt() throws Exception {
        AtomicReference<FrameLayout> boxRef = new AtomicReference<>();
        AtomicReference<VideoView> videoRef = new AtomicReference<>();
        mScenario.onActivity(activity -> {
            Window window = activity.getWindow();
            window.setFormat(PixelFormat.TRANSLUCENT);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            activity.getRoot().setBackgroundColor(Color.TRANSPARENT);
            FrameLayout box = new FrameLayout(activity);
            VideoView video = new VideoView(activity);
            video.setShouldLoop(true);
            video.setFile(mFile);
            box.addView(video, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            activity.getRoot().addView(box, placed());
            boxRef.set(box);
            videoRef.set(video);
        });
        FrameLayout box = boxRef.get();
        VideoView video = videoRef.get();
        assertTrue("the video never went HDR", waitFor(() -> VideoViewAccess.isShowingHdr(video)));
        onMain(video::play);
        SystemClock.sleep(2_000);

        Reading opaque = read("translucent", box);
        opaque.assertHdr();
        float outside = opaque.alphaAt(opaque.mBox.left - 40, opaque.mBox.centerY());
        float inside = opaque.alphaAt(opaque.mBox.centerX(), opaque.mBox.centerY());
        Log.i(TAG, String.format(Locale.US, "translucent: alpha %.3f beside, %.3f on the video",
                outside, inside));
        assertTrue("the window is not see-through beside the video: " + outside, outside < 0.05f);
        assertTrue("the video is not opaque: " + inside, inside > 0.95f);

        onMain(() -> box.setAlpha(0.5f));
        SystemClock.sleep(1_000);
        Reading faded = read("translucent-alpha", box);
        float through = faded.alphaAt(faded.mBox.centerX(), faded.mBox.centerY());
        Log.i(TAG, String.format(Locale.US, "translucent-alpha: alpha %.3f on the video", through));
        assertEquals("what is behind does not show through the faded video", 0.5f, through, 0.1f);
    }

    /** What one copy of the window shows: the video's part of it, and the white view's. */
    private final class Reading {
        private final String mLabel;
        private final Bitmap mCopy;
        /** Where the video's box is, in window coordinates. */
        private final Rect mBox;
        /** SDR white, as this copy reads it. */
        private final float mWhite;
        /** The brightest channel inside the box's rounded corners. */
        private final float mPeak;

        Reading(String label, Bitmap copy, Rect box, Rect white) {
            mLabel = label;
            mCopy = copy;
            mBox = box;
            Rect whiteInside = new Rect(white);
            whiteInside.inset(WHITE / 4, WHITE / 4);
            mWhite = HdrDeviceEvidence.peak(copy, whiteInside);
            Rect inside = new Rect(box);
            inside.inset(RADIUS, RADIUS);
            mPeak = HdrDeviceEvidence.peak(copy, inside);
        }

        /** The video reads brighter than SDR white. */
        void assertHdr() {
            assertTrue(String.format(Locale.US, "%s: the video peaks at %.3f against SDR white"
                            + " at %.3f, which is not HDR", mLabel, mPeak, mWhite),
                    mPeak > HDR_OVER_WHITE * mWhite);
        }

        /** Faded to about half of what another copy read, as a TextureView fades. */
        void assertFadedFrom(Reading opaque) {
            float share = mPeak / opaque.mPeak;
            Log.i(TAG, String.format(Locale.US, "%s: %.2f of %s", mLabel, share, opaque.mLabel));
            assertTrue(String.format(Locale.US, "%s: the video reads %.2f of what it did opaque,"
                    + " so it was not faded", mLabel, share), share > 0.2f && share < 0.8f);
        }

        /** Each corner of the box reads magenta: the window behind, clipped round the video. */
        void assertCornersShowBehind() {
            int[][] corners = {{mBox.left + 8, mBox.top + 8}, {mBox.right - 9, mBox.top + 8},
                    {mBox.left + 8, mBox.bottom - 9}, {mBox.right - 9, mBox.bottom - 9}};
            for (int[] corner : corners) {
                float[] rgba = HdrDeviceEvidence.pixel(mCopy, corner[0], corner[1]);
                assertTrue(String.format(Locale.US, "%s: the corner at %d,%d reads %.3f,%.3f,%.3f,"
                                + " not the magenta behind", mLabel, corner[0], corner[1],
                                rgba[0], rgba[1], rgba[2]),
                        rgba[0] > 0.7f * mWhite && rgba[2] > 0.7f * mWhite
                                && rgba[1] < 0.15f * mWhite);
            }
        }

        /** The middle row reads as another copy's, reversed: the video was mirrored. */
        void assertMirrorOf(Reading upright) {
            float[] mine = row();
            float[] theirs = upright.row();
            float reversed = 0f;
            float same = 0f;
            for (int i = 0; i < mine.length; i++) {
                reversed += Math.abs(mine[i] - theirs[mine.length - 1 - i]);
                same += Math.abs(mine[i] - theirs[i]);
            }
            Log.i(TAG, String.format(Locale.US, "%s: differs from %s by %.3f reversed, %.3f as is",
                    mLabel, upright.mLabel, reversed, same));
            if (same <= 0.5f) {
                Log.w(TAG, mLabel + ": the paused frame is the same both ways round");
                return;
            }
            assertTrue(mLabel + ": not the mirror of " + upright.mLabel, reversed < same / 2f);
        }

        float alphaAt(int x, int y) {
            return HdrDeviceEvidence.pixel(mCopy, x, y)[3];
        }

        /** Brightness along the box's middle row, inside its corners. */
        private float[] row() {
            int samples = 64;
            float[] row = new float[samples];
            int left = mBox.left + RADIUS;
            int span = mBox.width() - 2 * RADIUS;
            for (int i = 0; i < samples; i++) {
                int x = left + Math.round(span * (i + 0.5f) / samples);
                float[] rgba = HdrDeviceEvidence.pixel(mCopy, x, mBox.centerY());
                row[i] = rgba[0] + rgba[1] + rgba[2];
            }
            return row;
        }
    }

    /** Copies the window, logging what it shows and what the display is doing. */
    private Reading read(String label, View box) throws Exception {
        AtomicReference<Window> window = new AtomicReference<>();
        Rect boxRect = new Rect();
        Rect whiteRect = new Rect();
        int[] size = new int[2];
        AtomicReference<String> display = new AtomicReference<>();
        mScenario.onActivity(activity -> {
            window.set(activity.getWindow());
            View decor = activity.getWindow().getDecorView();
            size[0] = decor.getWidth();
            size[1] = decor.getHeight();
            boxRect.set(inWindow(box));
            whiteRect.set(inWindow(mWhite));
            Display d = decor.getDisplay();
            display.set(String.format(Locale.US, "colour mode %d, hdrSdrRatio %.3f",
                    activity.getWindow().getColorMode(), d.getHdrSdrRatio()));
        });
        Bitmap copy = HdrDeviceEvidence.readWindow(window.get(), size[0], size[1]);
        Reading reading = new Reading(label, copy, boxRect, whiteRect);
        Log.i(TAG, String.format(Locale.US, "%s: video peak %.3f, SDR white %.3f, %.2f times;"
                + " %s", label, reading.mPeak, reading.mWhite, reading.mPeak / reading.mWhite,
                display.get()));
        HdrDeviceEvidence.screenshot("texture-" + label);
        return reading;
    }

    /** Where a view's untransformed bounds are in its window. */
    private static Rect inWindow(View view) {
        int[] location = new int[2];
        View parent = (View) view.getParent();
        parent.getLocationInWindow(location);
        return new Rect(location[0] + view.getLeft(), location[1] + view.getTop(),
                location[0] + view.getRight(), location[1] + view.getBottom());
    }

    /** Counts the frames a TextureView is handed, still telling its own listener of each. */
    private static void countFrames(TextureView texture, AtomicInteger frames) {
        TextureView.SurfaceTextureListener own = texture.getSurfaceTextureListener();
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width,
                    int height) {
                own.onSurfaceTextureAvailable(surface, width, height);
            }

            @Override
            public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width,
                    int height) {
                own.onSurfaceTextureSizeChanged(surface, width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
                return own.onSurfaceTextureDestroyed(surface);
            }

            @Override
            public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
                frames.incrementAndGet();
                own.onSurfaceTextureUpdated(surface);
            }
        });
    }

    private static TextureView textureOf(VideoView video) {
        for (int i = 0; i < video.getChildCount(); i++) {
            if (video.getChildAt(i) instanceof TextureView) {
                return (TextureView) video.getChildAt(i);
            }
        }
        throw new AssertionError("the video has no TextureView");
    }

    /** Whether a bitmap holds more than one colour, sampled on a grid. */
    private static boolean varies(Bitmap bitmap) {
        int first = bitmap.getPixel(0, 0);
        for (int y = 0; y < bitmap.getHeight(); y += bitmap.getHeight() / 16 + 1) {
            for (int x = 0; x < bitmap.getWidth(); x += bitmap.getWidth() / 16 + 1) {
                if (bitmap.getPixel(x, y) != first) {
                    return true;
                }
            }
        }
        return false;
    }

    private static FrameLayout.LayoutParams placed() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(WIDTH, HEIGHT);
        params.leftMargin = LEFT;
        params.topMargin = TOP;
        return params;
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
