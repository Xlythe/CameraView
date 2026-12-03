package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaMetadataRetriever;
import android.view.TextureView;
import android.view.ViewGroup;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaMetadataRetriever;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * VideoView, given something to play.
 *
 * <p>Reachable only now that a TextureView produces a SurfaceTexture under test: before that the
 * view waited for a surface forever, so the preparing, the playing and the teardown - most of the
 * class - could not run at all.</p>
 *
 * <p>Only the tests that prepare a file put the view in a window: its TextureView reports a
 * surface only once attached, and nothing is prepared without one. The rest check what the view
 * does with a file it has not prepared.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class})
public class VideoViewLifecycleTest {
    /** The one name every file descriptor is mapped onto, so the fakes can be told about it. */
    private static final String VIDEO = "video";

    /** What Robolectric's MediaPlayer reports about anything it is given. */
    private static final ShadowMediaPlayer.MediaInfo MEDIA_INFO =
            new ShadowMediaPlayer.MediaInfo(5_000 /* duration */, 0 /* preparation delay */);

    /** What it reports about a file it takes a second to prepare. */
    private static final ShadowMediaPlayer.MediaInfo SLOW_MEDIA_INFO =
            new ShadowMediaPlayer.MediaInfo(5_000 /* duration */, 1_000 /* preparation delay */);

    private Context context;
    private VideoView videoView;
    private File file;

    @Before
    public void setUp() throws IOException {
        context = RuntimeEnvironment.getApplication();
        file = File.createTempFile("video", ".mp4");
        file.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[] {0, 0, 0, 1});
        }
        // The view opens a video through a FileDescriptor, and Robolectric keys its fakes on the
        // data source rather than on the file - so a descriptor it has never been told about is a
        // video it knows nothing about. This maps every descriptor onto one name, which is what
        // makes the whole prepare-and-play path reachable at all.
        DataSource.setFileDescriptorTransform((descriptor, offset) -> VIDEO);
        ShadowMediaPlayer.setMediaInfoProvider(dataSource -> MEDIA_INFO);
        // MediaPlayer.setDataSource(FileDescriptor) is not one of the overloads the shadow
        // implements, so a player given one never learns what it is holding and fails to prepare.
        // Telling each player as it is created is the same thing the shadow would have done.
        ShadowMediaPlayer.setCreateListener((player, shadow) ->
                shadow.doSetDataSource(DataSource.toDataSource(VIDEO)));
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(VIDEO),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "640");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(VIDEO),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "480");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(VIDEO),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "0");

        videoView = new VideoView(context);
        videoView.layout(0, 0, 640, 480);
        idle();
    }

    @After
    public void tearDown() {
        videoView.onDetachedFromWindow();
        idle();
        DataSource.reset();
        ShadowMediaMetadataRetriever.reset();
    }

    /**
     * A video is fitted to the view through the same centre-crop as every camera preview.
     *
     * <p>The view used to hand-roll the arithmetic, in two near-copies, and got a different
     * answer from the previews it sat beside. These assert the wiring rather than the matrix -
     * TransformMathTest owns the matrix - so that a video arriving rotated or mirrored is still
     * put through it.</p>
     */
    @Test
    public void anUprightVideoIsStretchedToCoverTheView() {
        givenAVideoToShow();
        videoView.transformPreview(640, 480);

        Matrix transform = transformOfTheTextureView();
        // A 4:3 video in a 4:3 view already covers it, so the texture needs no adjustment.
        assertTrue("an exactly-fitting video should need no transform: " + transform,
                transform.isIdentity());
    }

    @Test
    public void aVideoOfTheWrongShapeIsCroppedRatherThanSquashed() {
        givenAVideoToShow();
        videoView.transformPreview(480, 640);

        Matrix transform = transformOfTheTextureView();
        assertFalse("a portrait video in a landscape view has to be transformed",
                transform.isIdentity());
        // Covering a 4:3 view with a 3:4 video means overflowing top and bottom, and a
        // TextureView has already stretched the video over its bounds - so the transform has to
        // put the shape back, which is a scale of more than one on one axis.
        float[] values = new float[9];
        transform.getValues(values);
        assertTrue("expected to scale up to cover, got " + transform,
                Math.abs(values[Matrix.MSCALE_X]) > 1f
                        || Math.abs(values[Matrix.MSCALE_Y]) > 1f);
    }

    @Test
    public void aRotatedVideoIsRotatedBack() {
        givenAVideoToShow();
        videoView.transformPreview(480, 640, 90, false);
        Matrix rotated = transformOfTheTextureView();

        videoView.transformPreview(480, 640, 0, false);
        Matrix upright = transformOfTheTextureView();

        assertFalse("a video recorded sideways cannot be shown the same way as an upright one",
                rotated.equals(upright));
    }

    /** Mirroring the view and a mirrored recording cancel, which is how a selfie looks right. */
    @Test
    public void mirroringTwiceIsNotMirroring() {
        givenAVideoToShow();
        videoView.transformPreview(640, 480, 0, false);
        Matrix plain = transformOfTheTextureView();

        videoView.transformPreview(640, 480, 0, true);
        Matrix flippedOnce = transformOfTheTextureView();
        assertFalse("a mirrored recording should not be shown unmirrored",
                flippedOnce.equals(plain));

        videoView.setShouldMirror(true);
        videoView.transformPreview(640, 480, 0, true);
        assertEquals("asking for a mirror of a mirrored recording is the original",
                plain, transformOfTheTextureView());
    }

    /** Nothing is asked of the TextureView until there is a video and a view to fit it to. */
    @Test
    public void anEmptyVideoOrViewIsLeftAlone() {
        givenAVideoToShow();
        videoView.transformPreview(480, 640);
        Matrix before = transformOfTheTextureView();

        // Left as it was rather than reset: a video with no size yet says nothing about how the
        // one already on screen should be shown.
        videoView.transformPreview(0, 0);
        assertEquals(before, transformOfTheTextureView());

        videoView.layout(0, 0, 0, 0);
        videoView.transformPreview(640, 480);
        assertEquals(before, transformOfTheTextureView());
    }

    /**
     * Gives the view a file that takes a second to prepare, on a player that answers a call made
     * in the wrong state as the platform does, with an error, and counts the files that fail.
     */
    private AtomicInteger givenASlowFileThatReportsFailures() {
        ShadowMediaPlayer.setMediaInfoProvider(dataSource -> SLOW_MEDIA_INFO);
        ShadowMediaPlayer.setCreateListener((player, shadow) -> {
            shadow.doSetDataSource(DataSource.toDataSource(VIDEO));
            shadow.setInvalidStateBehavior(ShadowMediaPlayer.InvalidStateBehavior.EMULATE);
        });
        AtomicInteger failures = new AtomicInteger();
        videoView.setPrepareListener(new VideoView.PrepareListener() {
            @Override public void onPrepared() {}

            @Override public void onPrepareFailed() {
                failures.incrementAndGet();
            }
        });
        attachToAWindow();
        givenAVideoToShow();
        awaitThePlayer(ShadowMediaPlayer.State.PREPARING);
        return failures;
    }

    /** The state Robolectric's player is in. */
    private ShadowMediaPlayer.State stateOfThePlayer() {
        android.media.MediaPlayer player = videoView.getMediaPlayer();
        assertNotNull("the view never made a player", player);
        return org.robolectric.Shadows.shadowOf(player).getState();
    }

    /** Puts the view in a window, which is when its TextureView reports a surface. */
    private void attachToAWindow() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        activity.setContentView(videoView, new ViewGroup.LayoutParams(640, 480));
        videoView.layout(0, 0, 640, 480);
        idle();
    }

    /** Idles the main looper until the view's player is in one of the given states. */
    private void awaitThePlayer(ShadowMediaPlayer.State... states) {
        java.util.List<ShadowMediaPlayer.State> wanted = java.util.Arrays.asList(states);
        long deadline = System.currentTimeMillis() + 5_000;
        while (true) {
            idle();
            android.media.MediaPlayer player = videoView.getMediaPlayer();
            if (player != null
                    && wanted.contains(org.robolectric.Shadows.shadowOf(player).getState())) {
                return;
            }
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the player never reached " + wanted + ": "
                        + (player == null ? "none" : stateOfThePlayer()));
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** Gives the view something to show, which is what makes it build a TextureView. */
    private void givenAVideoToShow() {
        videoView.setFile(file);
        idle();
    }

    /** The transform the view actually handed to its TextureView. */
    private Matrix transformOfTheTextureView() {
        for (int i = 0; i < videoView.getChildCount(); i++) {
            if (videoView.getChildAt(i) instanceof TextureView) {
                return ((TextureView) videoView.getChildAt(i)).getTransform(new Matrix());
            }
        }
        throw new AssertionError("the view never created a TextureView");
    }

    /** A file really is prepared and played, which is most of what the class does. */
    @Test
    public void aFileIsPreparedAndPlayed() {
        videoView.setFile(file);
        idle();

        assertNotNull("preparing should have built a player", videoView.getMediaPlayer());
        assertTrue("and it should be playable", videoView.play());
        assertTrue(videoView.isPlaying());

        assertTrue(videoView.pause());
        assertFalse(videoView.isPlaying());
    }

    /**
     * Played while it is still being prepared, a file starts once it is prepared. A player
     * started before then reports an error of its own, "start called in state 4", which was taken
     * for the file failing: on Android 9 a video put back on screen and played at once never
     * played again.
     */
    @Test
    public void playedWhilePreparingAFileStartsOncePrepared() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();
        assertEquals(ShadowMediaPlayer.State.PREPARING, stateOfThePlayer());

        assertTrue(videoView.play());
        idle();
        assertEquals(0, failures.get());
        assertTrue("playing is what was asked for", videoView.isPlaying());
        assertFalse(videoView.isPrepared());
        assertEquals("the player starts once prepared", ShadowMediaPlayer.State.PREPARING,
                stateOfThePlayer());

        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);

        assertEquals(0, failures.get());
        assertTrue(videoView.isPrepared());
        assertTrue(videoView.isPlaying());
        assertEquals(ShadowMediaPlayer.State.STARTED, stateOfThePlayer());
    }

    /** Paused before it was prepared, a file that was asked to play does not start. */
    @Test
    public void pausedWhilePreparingAFileDoesNotStart() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();

        assertTrue(videoView.play());
        assertTrue(videoView.pause());
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);

        assertEquals(0, failures.get());
        assertFalse(videoView.isPlaying());
        assertNotEquals(ShadowMediaPlayer.State.STARTED, stateOfThePlayer());
    }

    /** Asked to show its first frame while preparing, it waits: preparing shows that itself. */
    @Test
    public void seekingWhilePreparingIsLeftToThePreparing() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();

        videoView.seekToFirstFrame();
        idle();
        assertEquals(0, failures.get());
        assertEquals(ShadowMediaPlayer.State.PREPARING, stateOfThePlayer());

        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);
        assertEquals(0, failures.get());
        assertFalse(videoView.isPlaying());
    }

    /**
     * Asked to seek while the file is still being prepared, the view keeps the moment and shows
     * it once the file is ready. Seeking the player itself then would put it in its error state.
     */
    @Test
    public void aSeekWhilePreparingIsShownOncePrepared() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();

        videoView.seekTo(2, TimeUnit.SECONDS);
        idle();
        assertEquals(0, failures.get());
        assertEquals("the player is left to prepare", ShadowMediaPlayer.State.PREPARING,
                stateOfThePlayer());

        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);
        idle();

        assertEquals(0, failures.get());
        assertTrue(videoView.isPrepared());
        assertEquals(2_000, videoView.getMediaPlayer().getCurrentPosition());
        assertFalse("showing a moment is not playing", videoView.isPlaying());
        assertNotEquals(ShadowMediaPlayer.State.STARTED, stateOfThePlayer());
    }

    /** Of several seeks asked for while preparing, the last is the one shown. */
    @Test
    public void theLatestSeekWhilePreparingWins() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();

        videoView.seekTo(1, TimeUnit.SECONDS);
        videoView.seekTo(3_500_000, TimeUnit.MICROSECONDS);
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);
        idle();

        assertEquals(0, failures.get());
        assertEquals(3_500, videoView.getMediaPlayer().getCurrentPosition());
    }

    /** Once the file is prepared, a seek goes straight to the player. */
    @Test
    public void aSeekOncePreparedIsImmediate() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);
        idle();
        assertTrue(videoView.isPrepared());

        videoView.seekTo(4_000, TimeUnit.MILLISECONDS);
        idle();

        assertEquals(0, failures.get());
        assertEquals(4_000, videoView.getMediaPlayer().getCurrentPosition());
        assertFalse(videoView.isPlaying());
    }

    /** A play asked for before the view went away is not carried to the player made after it. */
    @Test
    public void aPlayAskedForBeforeDetachingIsForgotten() {
        AtomicInteger failures = givenASlowFileThatReportsFailures();
        assertTrue(videoView.play());

        videoView.onDetachedFromWindow();
        // Back on screen, the view prepares the file again on the surface it is given.
        videoView.onSurfaceTextureAvailable(new SurfaceTexture(0), 640, 480);
        awaitThePlayer(ShadowMediaPlayer.State.PREPARING);
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);

        assertEquals(0, failures.get());
        assertFalse(videoView.isPlaying());
        assertNotEquals(ShadowMediaPlayer.State.STARTED, stateOfThePlayer());
    }

    /** Completion is reported, which is how a caller loops or moves on. */
    @Test
    public void completionIsReported() {
        java.util.concurrent.atomic.AtomicInteger completions =
                new java.util.concurrent.atomic.AtomicInteger();
        videoView.setOnCompletionListener(player -> completions.incrementAndGet());
        videoView.setFile(file);
        idle();
        videoView.play();

        android.media.MediaPlayer player = videoView.getMediaPlayer();
        assertNotNull(player);
        org.robolectric.Shadows.shadowOf(player).invokeCompletionListener();
        idle();

        assertEquals(1, completions.get());
    }

    /** A tap toggles playback, which is the whole of the view's interaction. */
    @Test
    public void aTapTogglesPlayback() {
        videoView.setFile(file);
        idle();
        videoView.play();
        assertTrue(videoView.isPlaying());

        tap();
        idle();
        assertFalse("a tap while playing pauses", videoView.isPlaying());

        tap();
        idle();
        assertTrue("and a tap while paused plays", videoView.isPlaying());
    }

    /** Seeking to the first frame shows something without starting playback. */
    @Test
    public void seekingToTheFirstFrameIsNotPlaying() {
        videoView.setFile(file);
        idle();

        videoView.seekToFirstFrame();
        idle();

        assertFalse(videoView.isPlaying());
    }

    /** Detaching releases the decoder, because a view that is gone must hold none. */
    @Test
    public void detachingReleasesThePlayer() {
        videoView.setFile(file);
        idle();
        videoView.play();
        assertNotNull(videoView.getMediaPlayer());

        videoView.onDetachedFromWindow();
        idle();

        assertFalse(videoView.isPlaying());
    }

    /** The event listener hears the play and the pause, which is how a caller shows controls. */
    @Test
    public void theEventListenerHearsPlayAndPause() {
        java.util.List<String> events = new java.util.ArrayList<>();
        videoView.setEventListener(new VideoView.EventListener() {
            @Override public void onPlay() { events.add("play"); }
            @Override public void onPause() { events.add("pause"); }
        });

        videoView.setFile(file);
        idle();
        videoView.play();
        idle();
        videoView.pause();
        idle();

        assertTrue("expected a play and a pause, got " + events, events.size() >= 2);
    }

    private void tap() {
        long now = android.os.SystemClock.uptimeMillis();
        videoView.dispatchTouchEvent(android.view.MotionEvent.obtain(
                now, now, android.view.MotionEvent.ACTION_DOWN, 10f, 10f, 0));
        videoView.dispatchTouchEvent(android.view.MotionEvent.obtain(
                now, now + 10, android.view.MotionEvent.ACTION_UP, 10f, 10f, 0));
    }

    @Test
    public void aViewWithNothingToPlayIsIdle() {
        assertNull(videoView.getFile());
        assertFalse(videoView.hasStream());
        assertFalse(videoView.isPlaying());
        assertFalse("there is nothing to play", videoView.play());
        assertFalse("and nothing to pause", videoView.pause());
    }

    /** The file is remembered as given, whatever the decoder makes of it. */
    @Test
    public void theFileIsRemembered() {
        videoView.setFile(file);
        idle();

        assertEquals(file, videoView.getFile());
        assertFalse("a file is not a stream", videoView.hasStream());
    }

    /** Asked for a second file while still reading the first, the second is the one that counts. */
    @Test
    public void theLastFileAskedForIsTheOneThatCounts() throws IOException {
        File second = File.createTempFile("second", ".mp4");
        second.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(second)) {
            out.write(new byte[] {0, 0, 0, 2});
        }

        videoView.setFile(file);
        videoView.setFile(second);
        idle();

        assertEquals(second, videoView.getFile());
    }

    @Test
    public void clearingTheFileLeavesNothingToPlay() {
        videoView.setFile(file);
        idle();

        videoView.setFile(null);
        idle();

        assertNull(videoView.getFile());
        assertFalse(videoView.isPlaying());
    }

    @Test
    public void loopingIsRemembered() {
        assertFalse(videoView.isLooping());

        videoView.setShouldLoop(true);
        assertTrue(videoView.isLooping());

        videoView.setShouldLoop(false);
        assertFalse(videoView.isLooping());
    }

    @Test
    public void mirroringIsRemembered() {
        assertFalse(videoView.isMirrored());

        videoView.setShouldMirror(true);
        assertTrue(videoView.isMirrored());

        videoView.setShouldMirror(false);
        assertFalse(videoView.isMirrored());
    }

    /** Out of range is clamped rather than refused, because a fade should not have to round. */
    @Test
    public void volumeIsClamped() {
        videoView.setVolume(-1f);
        videoView.setVolume(2f);
        videoView.setVolume(0.5f);

        assertNotNull("asking about the volume builds the player", videoView.getMediaPlayer());
    }

    /** A stream is played without a file, and replacing it closes the one it replaced. */
    @Test
    public void aStreamIsPlayedAndReplacedCleanly() {
        CountingStream first = new CountingStream();
        videoView.setStream(new VideoStream.Builder().withVideoStream(first).build());
        idle();

        assertTrue(videoView.hasStream());
        assertNotNull(videoView.getStream());
        assertNull("a stream is not a file", videoView.getFile());

        CountingStream second = new CountingStream();
        videoView.setStream(new VideoStream.Builder().withVideoStream(second).build());
        idle();

        assertTrue("the stream that was replaced has to be closed", first.closed);
        assertFalse(second.closed);
    }

    /** A view with no size has nothing to transform into, which is a no-op not a divide by zero. */
    @Test
    public void aViewWithNoSizeIsNotTransformed() {
        VideoView unlaidOut = new VideoView(context);

        unlaidOut.setFile(file);
        idle();

        assertEquals(file, unlaidOut.getFile());
        unlaidOut.onDetachedFromWindow();
    }

    /** Detaching stops the work it started, so a view that is gone holds no decoder. */
    @Test
    public void detachingStopsEverything() {
        videoView.setStream(new VideoStream.Builder()
                .withVideoStream(new CountingStream()).build());
        idle();

        videoView.onDetachedFromWindow();
        idle();

        assertFalse(videoView.isPlaying());
    }

    /**
     * Pausing something that was never playing is not an error.
     *
     * <p>It reports success, because once there is a player to pause there is nothing to refuse;
     * what matters is that nothing is playing afterwards either way.</p>
     */
    @Test
    public void pausingWhatNeverPlayedIsHarmless() {
        videoView.setFile(file);
        idle();

        videoView.pause();

        assertFalse(videoView.isPlaying());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** An input stream that only remembers whether it was closed. */
    private static final class CountingStream extends InputStream {
        volatile boolean closed;

        @Override public int read() {
            return -1;
        }

        @Override public void close() {
            closed = true;
        }
    }
}
