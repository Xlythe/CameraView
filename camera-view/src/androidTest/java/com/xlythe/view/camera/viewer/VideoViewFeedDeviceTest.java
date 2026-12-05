package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.ext.junit.rules.ActivityScenarioRule;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.VideoView;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * VideoView playing feeds over the network with the device's real players: a live RTSP camera and
 * a progressive MP4 over HTTP on the platform's, and live and recorded HLS playlists and DASH
 * manifests through media3, whose HLS and DASH modules this test app includes.
 *
 * <p>Each feed's uri is an instrumentation argument ({@code rtspLive}, {@code hlsLive},
 * {@code hlsVod}, {@code dashLive}, {@code dashVod}, {@code httpMp4}); without it, that test
 * skips, so it runs only where a server is up. Frames seen are saved under the test app's
 * external files, in feed-proof, named by the device's wall clock in milliseconds.</p>
 */
@RunWith(AndroidJUnit4.class)
public class VideoViewFeedDeviceTest {
    private static final String TAG = "VideoViewFeed";

    /** Long enough for an emulator's player to connect, buffer and prepare. */
    private static final long PREPARE_SECONDS = 45;

    /** How long a recording's first frame is given to arrive once it is prepared. */
    private static final long FIRST_FRAME_MILLIS = 5_000;

    /** How long a feed is watched to see it move. */
    private static final long WATCH_MILLIS = 3_000;

    @Rule
    public final ActivityScenarioRule<ViewerTestActivity> mActivity =
            new ActivityScenarioRule<>(ViewerTestActivity.class);

    /** The view under test, in the activity. */
    @Nullable private VideoView mView;

    @After
    public void tearDown() {
        onMain(() -> {
            if (mView != null && mView.getParent() != null) {
                mView.pause();
                ((ViewGroup) mView.getParent()).removeView(mView);
            }
        });
    }

    /** A live camera over RTSP shows nothing before play, then plays from now. */
    @Test
    public void aLiveRtspCameraPlays() throws Exception {
        Uri uri = feed("rtspLive");
        assertTrue(prepare(uri));
        save("rtsp-before-play", frame());
        assertFalse("a live feed is not started to show a first frame", isPlaying());

        play();
        assertMoves("rtsp", WATCH_MILLIS);
    }

    /** A live HLS playlist, which has no end, plays from now once asked. */
    @Test
    public void aLiveHlsPlaylistPlays() throws Exception {
        Uri uri = feed("hlsLive");
        assertTrue(prepare(uri));
        assertFalse(isPlaying());
        play();
        assertMoves("hls-live", WATCH_MILLIS);
    }

    /** An HLS recording, with an end, shows its first frame before it plays, as a file does. */
    @Test
    public void anHlsRecordingShowsItsFirstFrameThenPlays() throws Exception {
        Uri uri = feed("hlsVod");
        assertTrue(prepare(uri));
        Bitmap first = awaitPicture();
        save("hls-vod-first-frame", first);
        assertTrue("the first frame is shown before play", hasPicture(first));
        play();
        assertMoves("hls-vod", WATCH_MILLIS);
    }

    /** A live DASH manifest, which the platform's player can't play, plays through media3. */
    @Test
    public void aLiveDashManifestPlays() throws Exception {
        Uri uri = feed("dashLive");
        assertTrue(prepare(uri));
        assertFalse(isPlaying());
        play();
        assertMoves("dash-live", WATCH_MILLIS);
    }

    /** A DASH recording shows its first frame before it plays, then plays, through media3. */
    @Test
    public void aDashRecordingShowsItsFirstFrameThenPlays() throws Exception {
        Uri uri = feed("dashVod");
        assertTrue(prepare(uri));
        Bitmap first = awaitPicture();
        save("dash-vod-first-frame", first);
        assertTrue("the first frame is shown before play", hasPicture(first));
        play();
        assertMoves("dash-vod", WATCH_MILLIS);
    }

    /** A progressive MP4 over HTTP shows its first frame and plays. */
    @Test
    public void anMp4OverHttpShowsItsFirstFrameThenPlays() throws Exception {
        Uri uri = feed("httpMp4");
        assertTrue(prepare(uri));
        Bitmap first = awaitPicture();
        save("http-mp4-first-frame", first);
        assertTrue("the first frame is shown before play", hasPicture(first));
        play();
        assertMoves("http-mp4", WATCH_MILLIS);
    }

    /** A live feed paused and played again goes on from now, and survives being reattached. */
    @Test
    public void aLiveFeedPausesResumesAndReattaches() throws Exception {
        Uri uri = feed("rtspLive");
        assertTrue(prepare(uri));
        play();
        assertMoves("rtsp-first", WATCH_MILLIS);

        onMain(() -> mView.pause());
        SystemClock.sleep(500);
        Bitmap paused = frame();
        SystemClock.sleep(1_500);
        assertFalse("a paused feed holds its frame", differs(paused, frame()));
        play();
        assertMoves("rtsp-resumed", WATCH_MILLIS);

        // Taken off the screen and put back, as a list recycles it: the feed is prepared again.
        CountDownLatch prepared = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean();
        onMain(() -> {
            ViewGroup parent = (ViewGroup) mView.getParent();
            parent.removeView(mView);
            mView.setPrepareListener(listener(prepared, ok));
            parent.addView(mView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        });
        assertTrue("prepared again once reattached",
                prepared.await(PREPARE_SECONDS, TimeUnit.SECONDS));
        assertTrue(ok.get());
        play();
        assertMoves("rtsp-reattached", WATCH_MILLIS);
    }

    @NonNull
    private static Uri feed(@NonNull String name) {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String value = arguments.getString(name);
        assumeTrue("no " + name + " feed given", value != null && !value.isEmpty());
        return Uri.parse(value);
    }

    /** Puts a new view on screen with the uri and waits for it to prepare. */
    private boolean prepare(@NonNull Uri uri) throws InterruptedException {
        CountDownLatch prepared = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean();
        long start = SystemClock.elapsedRealtime();
        mActivity.getScenario().onActivity(activity -> {
            mView = new VideoView(activity);
            mView.setPrepareListener(listener(prepared, ok));
            mView.setUri(uri);
            activity.getRoot().addView(mView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        });
        boolean done = prepared.await(PREPARE_SECONDS, TimeUnit.SECONDS);
        Log.i(TAG, String.format(Locale.US, "%s prepared=%b ok=%b in %d ms", uri, done, ok.get(),
                SystemClock.elapsedRealtime() - start));
        return done && ok.get();
    }

    @NonNull
    private static VideoView.PrepareListener listener(@NonNull CountDownLatch prepared,
            @NonNull AtomicBoolean ok) {
        return new VideoView.PrepareListener() {
            @Override public void onPrepared() {
                ok.set(true);
                prepared.countDown();
            }

            @Override public void onPrepareFailed() {
                prepared.countDown();
            }
        };
    }

    private void play() {
        onMain(() -> assertTrue(mView.play()));
    }

    private boolean isPlaying() {
        AtomicBoolean playing = new AtomicBoolean();
        onMain(() -> playing.set(mView.isPlaying()));
        return playing.get();
    }

    /** Watches the view for a while: its picture changes, and a frame is saved every second. */
    private void assertMoves(@NonNull String label, long millis) throws IOException {
        long end = SystemClock.elapsedRealtime() + millis;
        int changes = 0;
        int frames = 0;
        Bitmap last = null;
        while (SystemClock.elapsedRealtime() < end) {
            Bitmap now = frame();
            if (last != null && differs(last, now)) {
                changes++;
            }
            if (frames % 4 == 0) {
                save(label, now);
            }
            frames++;
            last = now;
            SystemClock.sleep(250);
        }
        Log.i(TAG, String.format(Locale.US, "%s: %d of %d looks changed; playing=%b", label,
                changes, frames - 1, isPlaying()));
        assertNotNull(last);
        assertTrue(label + " shows a picture", hasPicture(last));
        assertTrue(label + " moves", changes >= (frames - 1) / 2);
        assertTrue(label + " plays", isPlaying());
    }

    /**
     * The view's frame once it shows a picture, or the last looked at. A recording over the
     * network is prepared before its first frame arrives, which seeking then fetches.
     */
    @NonNull
    private Bitmap awaitPicture() {
        long start = SystemClock.elapsedRealtime();
        Bitmap bitmap = frame();
        while (!hasPicture(bitmap) && SystemClock.elapsedRealtime() - start < FIRST_FRAME_MILLIS) {
            SystemClock.sleep(100);
            bitmap = frame();
        }
        Log.i(TAG, "first frame " + (hasPicture(bitmap) ? "shown" : "not shown") + " after "
                + (SystemClock.elapsedRealtime() - start) + " ms");
        return bitmap;
    }

    @NonNull
    private Bitmap frame() {
        AtomicReference<Bitmap> bitmap = new AtomicReference<>();
        onMain(() -> bitmap.set(textureOf(mView).getBitmap()));
        assertNotNull(bitmap.get());
        return bitmap.get();
    }

    @Nullable
    private static TextureView findTexture(@NonNull ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof TextureView) {
                return (TextureView) child;
            }
            if (child instanceof ViewGroup) {
                TextureView inner = findTexture((ViewGroup) child);
                if (inner != null) {
                    return inner;
                }
            }
        }
        return null;
    }

    @NonNull
    private static TextureView textureOf(@NonNull ViewGroup group) {
        TextureView texture = findTexture(group);
        assertNotNull("no TextureView in " + group, texture);
        return texture;
    }

    /** Whether a frame has a picture in it, rather than the blank of nothing drawn. */
    private static boolean hasPicture(@NonNull Bitmap bitmap) {
        int lit = 0;
        int samples = 0;
        for (int y = 0; y < bitmap.getHeight(); y += 16) {
            for (int x = 0; x < bitmap.getWidth(); x += 16) {
                int c = bitmap.getPixel(x, y);
                int sum = ((c >> 16) & 0xFF) + ((c >> 8) & 0xFF) + (c & 0xFF);
                if (sum > 60) {
                    lit++;
                }
                samples++;
            }
        }
        return lit > samples / 10;
    }

    /** Whether two frames differ by more than a codec's noise. */
    private static boolean differs(@NonNull Bitmap a, @NonNull Bitmap b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) {
            return true;
        }
        long total = 0;
        int samples = 0;
        for (int y = 0; y < a.getHeight(); y += 8) {
            for (int x = 0; x < a.getWidth(); x += 8) {
                int p = a.getPixel(x, y);
                int q = b.getPixel(x, y);
                total += Math.abs(((p >> 16) & 0xFF) - ((q >> 16) & 0xFF))
                        + Math.abs(((p >> 8) & 0xFF) - ((q >> 8) & 0xFF))
                        + Math.abs((p & 0xFF) - (q & 0xFF));
                samples++;
            }
        }
        return total / (double) samples > 1.5;
    }

    private static void save(@NonNull String label, @NonNull Bitmap bitmap) throws IOException {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "feed-proof");
        assertTrue(directory.isDirectory() || directory.mkdirs());
        File file = new File(directory, label + "-" + System.currentTimeMillis() + ".png");
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static void onMain(@NonNull Runnable runnable) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(runnable);
    }
}
