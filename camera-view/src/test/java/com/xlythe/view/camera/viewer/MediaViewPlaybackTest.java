package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.xlythe.view.camera.MediaTestFiles;
import com.xlythe.view.camera.PlaybackSession;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.shadows.ShadowMediaExtractor;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What a {@link MediaListener} hears of playback: each start, pause and end once, whatever made
 * it, for every kind of media that plays. Every TextureView here has a surface, as on a device, so
 * videos and clips really are prepared and played.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, shadows = {ShadowAvailableTextureView.class})
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class MediaViewPlaybackTest {
    /** What Robolectric's extractor knows every file here as. */
    private static final String SOURCE = "media-view-playback-test";

    /** How long every file here plays for, in milliseconds. */
    private static final int DURATION = 4000;

    /** A frame's time and more, in milliseconds. */
    private static final int FRAME = 50;

    /** The view under test, in a window. */
    private MediaView mView;

    /** What the listener heard, in order, since it was last checked. */
    private final List<String> mHeard = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowMediaCodecList.reset();
        ShadowMediaExtractor.reset();
        ShadowMediaPlayer.resetStaticState();
        // Every file here is the one source, with a track the H.264 decoder below takes.
        DataSource.setFileDescriptorTransform((descriptor, offset) -> SOURCE);
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(SOURCE),
                MediaFormat.createVideoFormat("video/avc", 64, 48), new byte[0]);
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.avc.decoder")
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createVideoFormat("video/avc", 64, 48))
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[0])
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible})
                        .build())
                .build());
        ShadowMediaPlayer.setMediaInfoProvider(
                source -> new ShadowMediaPlayer.MediaInfo(DURATION, 0));
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        mView = new MediaView(activity);
        mView.setExecutor(Runnable::run);
        mView.setMediaListener(new MediaListener() {
            @Override
            public void onMediaLoaded(int type) {
                mHeard.add(loaded(type));
            }

            @Override
            public void onMediaFailed() {
                mHeard.add("failed");
            }

            @Override
            public void onPlaybackStarted() {
                mHeard.add("started");
            }

            @Override
            public void onPlaybackPaused() {
                mHeard.add("paused");
            }

            @Override
            public void onPlaybackEnded() {
                mHeard.add("ended");
            }
        });
        FrameLayout root = new FrameLayout(activity);
        root.addView(mView, new ViewGroup.LayoutParams(400, 300));
        activity.setContentView(root);
        mView.layout(0, 0, 400, 300);
    }

    @After
    public void tearDown() {
        mView.setFile(null);
        ShadowLooper.idleMainLooper();
        ShadowMediaCodecList.reset();
        ShadowMediaExtractor.reset();
        DataSource.reset();
        ShadowChoreographer.setPaused(false);
    }

    /** A tap, play() and pause(), and the playback keys each start or pause a video once. */
    @Test
    public void aVideoReportsEachStartAndPauseOnce() throws IOException {
        showAndAwait(MediaTestFiles.movie(), ".mp4", MediaView.VIDEO);

        tap();
        assertHeard("started");
        tap();
        assertHeard("paused");

        mView.play();
        mView.play();
        settle();
        assertHeard("started");
        mView.pause();
        mView.pause();
        settle();
        assertHeard("paused");

        assertTrue(pressKey(KeyEvent.KEYCODE_HEADSETHOOK));
        settle();
        assertHeard("started");
        assertTrue(pressKey(KeyEvent.KEYCODE_MEDIA_PAUSE));
        settle();
        assertHeard("paused");
    }

    /** A video that plays to its end reports its end, not a pause; played again, it starts. */
    @Test
    public void aVideoReportsItsEnd() throws IOException {
        showAndAwait(MediaTestFiles.movie(), ".mp4", MediaView.VIDEO);
        mView.play();
        playOut();
        assertHeard("started", "ended");
        assertFalse(mView.isPlaying());

        mView.play();
        settle();
        assertHeard("started");
    }

    /** A looping video starts once and never ends. */
    @Test
    public void aLoopingVideoNeverEnds() throws IOException {
        mView.setLooping(true);
        showAndAwait(MediaTestFiles.movie(), ".mp4", MediaView.VIDEO);
        mView.play();
        playOut();
        playOut();
        assertHeard("started");
        assertTrue(mView.isPlaying());
    }

    /**
     * A playing video reports a pause when its view leaves the window and when another file takes
     * its place; that file starts afresh, and reports a pause when it is taken away.
     */
    @Test
    public void aVideoThatGoesAwayReportsAPause() throws IOException {
        showAndAwait(MediaTestFiles.movie(), ".mp4", MediaView.VIDEO);
        mView.play();
        settle();
        assertHeard("started");
        ViewGroup parent = (ViewGroup) mView.getParent();
        parent.removeView(mView);
        settle();
        assertHeard("paused");
        parent.addView(mView);
        mView.layout(0, 0, 400, 300);
        settle();
        assertHeard();

        // Put back, it prepares again, and starts once it has.
        mView.play();
        awaitHeard("started");
        assertHeard("started");
        showAndAwait(MediaTestFiles.mp3WithCover(null), ".mp3", MediaView.AUDIO, "paused");
        mView.play();
        assertHeard("started");
        mView.setFile(null);
        assertHeard("paused");
    }

    /**
     * A recording reports each start and pause once, from a tap, play() and pause(), its
     * playback keys and its media session; then its end, and a pause as its view leaves.
     */
    @Test
    public void aRecordingReportsEachCause() throws IOException {
        showAndAwait(MediaTestFiles.mp3WithCover(null), ".mp3", MediaView.AUDIO);

        tap();
        assertHeard("started");
        tap();
        assertHeard("paused");
        assertTrue(mView.play());
        assertTrue(mView.pause());
        assertFalse(mView.pause());
        assertHeard("started", "paused");

        assertTrue(pressKey(KeyEvent.KEYCODE_HEADSETHOOK));
        assertTrue(pressKey(KeyEvent.KEYCODE_MEDIA_PAUSE));
        assertHeard("started", "paused");
        PlaybackSession session = mView.getPlaybackSession();
        session.getCallback().onPlay();
        session.getCallback().onPause();
        session.getCallback().onPause();
        assertHeard("started", "paused");

        mView.play();
        playOut();
        assertHeard("started", "ended");
        assertTrue("played again from the start", mView.play());
        assertHeard("started");
        ((ViewGroup) mView.getParent()).removeView(mView);
        assertHeard("paused");
    }

    /** What can no longer play reports a pause, then that it failed. */
    @Test
    public void whatCanNoLongerPlayReportsAPauseThenItsFailure() throws IOException {
        ShadowMediaPlayer[] created = new ShadowMediaPlayer[1];
        ShadowMediaPlayer.setCreateListener((player, shadow) -> created[0] = shadow);
        showAndAwait(MediaTestFiles.mp3WithCover(null), ".mp3", MediaView.AUDIO);
        mView.play();
        assertHeard("started");
        created[0].invokeErrorListener(1, Integer.MIN_VALUE);
        assertHeard("paused", "failed");
    }

    /** A 360° video reports its starts, pauses and end like any other. */
    @Test
    public void aSphericalVideoReportsEachCause() throws IOException {
        show(MediaTestFiles.sphericalMovie(), ".mp4");
        assertEquals(MediaView.SPHERICAL_VIDEO, mView.getMediaType());
        // Prepared once the sphere has a surface for it, which its GL thread would make.
        ((PhotosphereView) mView.getContentView()).getRenderer()
                .offerVideoTexture(new SurfaceTexture(0));
        settle();
        assertHeard(loaded(MediaView.SPHERICAL_VIDEO));
        holdFrames();

        assertTrue(mView.play());
        assertTrue(mView.pause());
        assertTrue(pressKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertHeard("started", "paused", "started");
        playOut();
        assertHeard("ended");
        assertTrue(mView.play());
        ((ViewGroup) mView.getParent()).removeView(mView);
        assertHeard("started", "paused");
    }

    /**
     * An animation starts by itself once it is reported loaded, and reports each pause and start
     * after: a tap, play() and pause(), and its view leaving the window and coming back. One that
     * loops forever never ends.
     */
    @Test
    public void anAnimationReportsItsOwnStartAndNeverEndsWhenItLoops() throws IOException {
        show(ApngDecoderTest.apng(4, 4, 0, null,
                new ApngDecoderTest.FrameSpec(0, 0, 4, 4, Color.RED, 1, 10, 0, 0),
                new ApngDecoderTest.FrameSpec(0, 0, 4, 4, Color.BLUE, 1, 10, 0, 0)), ".png");
        assertHeard(loaded(MediaView.ANIMATION), "started");

        tap();
        assertHeard("paused");
        tap();
        assertHeard("started");
        assertFalse(mView.play());
        assertTrue(mView.pause());
        assertTrue(mView.play());
        assertHeard("paused", "started");

        ViewGroup parent = (ViewGroup) mView.getParent();
        parent.removeView(mView);
        parent.addView(mView);
        assertHeard("paused", "started");

        playOut();
        playOut();
        assertHeard();
        assertTrue(mView.isPlaying());
        mView.setFile(null);
        assertHeard("paused");
    }

    /** An animated PNG that plays twice ends after the second; played again, it starts over. */
    @Test
    public void anAnimationThatPlaysASetNumberOfTimesEnds() throws IOException {
        // Two frames of 100 ms, played twice.
        show(ApngDecoderTest.apng(4, 4, 2, null,
                new ApngDecoderTest.FrameSpec(0, 0, 4, 4, Color.RED, 1, 10, 0, 0),
                new ApngDecoderTest.FrameSpec(0, 0, 4, 4, Color.BLUE, 1, 10, 0, 0)), ".png");
        assertHeard(loaded(MediaView.ANIMATION), "started");

        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);
        assertHeard("ended");
        assertFalse(mView.isPlaying());
        assertFalse("an end is not also a pause", mView.pause());

        assertTrue(mView.play());
        assertHeard("started");
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS);
        assertHeard();
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        assertHeard("ended");

        // An animation that has ended stays ended when its view comes back.
        ViewGroup parent = (ViewGroup) mView.getParent();
        parent.removeView(mView);
        parent.addView(mView);
        assertHeard();
    }

    /** A GIF loops forever, so it starts and never ends. */
    @Test
    public void aGifNeverEnds() throws IOException {
        show(GifTestFiles.everyDisposal(), ".gif");
        assertHeard(loaded(MediaView.ANIMATION), "started");
        playOut();
        assertHeard();
    }

    /**
     * A motion photo's still plays nothing; its clip starts once held, and reports a pause when
     * it is let go, or its end, and not also a pause, when it plays to the end while held.
     */
    @Test
    public void aMotionPhotosClipReportsItsStartPauseAndEnd() throws IOException {
        byte[] clip = MediaTestFiles.mp4Clip(500);
        byte[] motion = MediaTestFiles.concat(
                MediaViewTest.jpeg(64, 48, MediaTestFiles.motionPhotoXmp(clip.length)), clip);
        show(motion, ".jpg");
        awaitHeard(loaded(MediaView.MOTION_PHOTO));
        assertHeard(loaded(MediaView.MOTION_PHOTO));
        awaitPlaced((LargeImageView) mView.getContentView());
        holdFrames();
        tap();
        assertHeard();

        long down = press();
        assertHeard("started");
        lift(down);
        assertHeard("paused");

        down = press();
        assertHeard("started");
        playOut();
        assertHeard("ended");
        lift(down);
        assertHeard();
    }

    // ---------- Helpers ----------

    /** What the listener hears when a file of a type loads. */
    private static String loaded(@MediaView.MediaType int type) {
        return "loaded " + type;
    }

    /** Checks what the listener heard since the last check, in order, and forgets it. */
    private void assertHeard(String... expected) {
        assertEquals(Arrays.asList(expected), new ArrayList<>(mHeard));
        mHeard.clear();
    }

    /** Waits, for up to five seconds, for the listener to hear something. */
    private void awaitHeard(String event) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!mHeard.contains(event)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("never heard " + event + ", only " + mHeard);
            }
            settle();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** Waits for a picture, which opens on a thread of its own, to be laid out and placed. */
    private static void awaitPlaced(LargeImageView view) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!view.mViewport.isReady()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the picture was never placed");
            }
            settle();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /**
     * Shows a file, and runs frames again for a frame's time, as laying it out needs them: a frame
     * that was due while they were held runs only once the clock passes it.
     */
    private void show(byte[] bytes, String suffix) throws IOException {
        File file = File.createTempFile("playback", suffix);
        file.deleteOnExit();
        Files.write(file.toPath(), bytes);
        mView.setFile(file);
        ShadowChoreographer.setPaused(false);
        ShadowLooper.idleMainLooper(FRAME, TimeUnit.MILLISECONDS);
    }

    /**
     * Shows a file and waits for it to load as a type, which a video does once prepared on a
     * thread of its own; checks that only what is expected came first.
     */
    private void showAndAwait(byte[] bytes, String suffix, @MediaView.MediaType int type,
            String... before) throws IOException {
        show(bytes, suffix);
        awaitHeard(loaded(type));
        String[] expected = Arrays.copyOf(before, before.length + 1);
        expected[before.length] = loaded(type);
        assertHeard(expected);
        holdFrames();
    }

    /**
     * From here, frames run only as the clock is moved on. While something plays, MediaView's
     * progress bar steps on each frame, and Robolectric otherwise runs frames as soon as the main
     * thread idles, moving its clock on each time, so whatever plays would play to its end the
     * first time anything is run.
     */
    private static void holdFrames() {
        ShadowChoreographer.setPaused(true);
    }

    /** Runs what is due on the main thread. */
    private static void settle() {
        ShadowLooper.idleMainLooper();
    }

    /** Lets whatever plays run well past its end. */
    private static void playOut() {
        ShadowLooper.idleMainLooper(DURATION + 1000, TimeUnit.MILLISECONDS);
    }

    /** A tap in the middle of the view, waited on until it can't be a double tap. */
    private void tap() {
        long now = SystemClock.uptimeMillis();
        mView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200, 150,
                0));
        mView.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, 200,
                150, 0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getDoubleTapTimeout() + 100,
                TimeUnit.MILLISECONDS);
    }

    /**
     * A finger held on the middle of the view past a long press, and long enough after it for a
     * clip to be laid out and prepared; still down. Returns when it went down.
     */
    private long press() {
        long down = SystemClock.uptimeMillis();
        mView.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, 200, 150,
                0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getLongPressTimeout() + 300,
                TimeUnit.MILLISECONDS);
        return down;
    }

    /**
     * Lifts the finger {@link #press()} put down, and waits until the next touch can't make a
     * double tap.
     */
    private void lift(long down) {
        mView.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, 200, 150, 0));
        ShadowLooper.idleMainLooper(ViewConfiguration.getDoubleTapTimeout() + 100,
                TimeUnit.MILLISECONDS);
    }

    /** Presses and lets go of a key, returning whether the view answered it. */
    private boolean pressKey(int keyCode) {
        long now = SystemClock.uptimeMillis();
        boolean down = mView.onKeyDown(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        boolean up = mView.onKeyUp(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        return down && up;
    }
}
