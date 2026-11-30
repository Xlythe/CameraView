package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.ViewGroup;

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
import java.util.concurrent.TimeUnit;

/** The keys a video answers while it has focus, and the media keys its session hears. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class VideoViewKeysTest {
    /** The name Robolectric's fakes know the video by. */
    private static final String VIDEO = "video";

    /** A minute long, so that skipping either way has room. */
    private static final ShadowMediaPlayer.MediaInfo MEDIA_INFO =
            new ShadowMediaPlayer.MediaInfo(60_000 /* duration */, 0 /* preparation delay */);

    private VideoView videoView;

    @Before
    public void setUp() throws IOException {
        File file = File.createTempFile("video", ".mp4");
        file.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[] {0, 0, 0, 1});
        }
        // As VideoViewLifecycleTest arranges: every descriptor is the one video the fakes know.
        DataSource.setFileDescriptorTransform((descriptor, offset) -> VIDEO);
        ShadowMediaPlayer.setMediaInfoProvider(dataSource -> MEDIA_INFO);
        ShadowMediaPlayer.setCreateListener((player, shadow) ->
                shadow.doSetDataSource(DataSource.toDataSource(VIDEO)));
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(VIDEO),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "640");
        ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(VIDEO),
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "480");

        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        videoView = new VideoView(activity);
        activity.setContentView(videoView, new ViewGroup.LayoutParams(640, 480));
        videoView.layout(0, 0, 640, 480);
        videoView.setFile(file);
        // A TextureView has no surface without a hardware layer, so the view is told it has one.
        videoView.onSurfaceTextureAvailable(new SurfaceTexture(0), 640, 480);
        // The container is read on a thread of its own, and the player prepares on the looper's
        // clock, so both real time and the looper's have to pass.
        long deadline = System.currentTimeMillis() + 5_000;
        while (!videoView.isPrepared() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
            SystemClock.sleep(10);
        }
        assertTrue("the video is prepared", videoView.isPrepared());
    }

    @After
    public void tearDown() {
        DataSource.reset();
        ShadowMediaMetadataRetriever.reset();
    }

    /** Focused, the view hears the keys the window dispatches to it. */
    @Test
    public void aFocusedViewHearsItsKeys() {
        assertTrue(videoView.isFocusable());
        videoView.setFocusableInTouchMode(true);
        assertTrue(videoView.requestFocus());
        long now = SystemClock.uptimeMillis();

        assertTrue(videoView.dispatchKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, 0)));

        assertTrue(videoView.isPlaying());
    }

    /** Space and K play and pause, as do the media play/pause key and a headset's button. */
    @Test
    public void spaceAndKPlayAndPause() {
        press(KeyEvent.KEYCODE_SPACE);
        assertTrue(videoView.isPlaying());
        press(KeyEvent.KEYCODE_K);
        assertFalse(videoView.isPlaying());
        press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        assertTrue(videoView.isPlaying());
        press(KeyEvent.KEYCODE_HEADSETHOOK);
        assertFalse(videoView.isPlaying());
    }

    /** A toggle held down does not flicker between playing and paused. */
    @Test
    public void aHeldToggleCountsOnce() {
        long now = SystemClock.uptimeMillis();
        videoView.onKeyDown(KeyEvent.KEYCODE_SPACE, new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SPACE, 0));
        videoView.onKeyDown(KeyEvent.KEYCODE_SPACE, new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SPACE, 1));
        videoView.onKeyUp(KeyEvent.KEYCODE_SPACE, new KeyEvent(now, now, KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SPACE, 0));

        assertTrue(videoView.isPlaying());
    }

    /** The media play and pause keys do only what they say. */
    @Test
    public void theMediaKeysDoWhatTheySay() {
        press(KeyEvent.KEYCODE_MEDIA_PLAY);
        press(KeyEvent.KEYCODE_MEDIA_PLAY);
        assertTrue(videoView.isPlaying());
        press(KeyEvent.KEYCODE_MEDIA_PAUSE);
        assertFalse(videoView.isPlaying());
    }

    /** L and J skip ten seconds, the arrows five, and nothing skips past either end. */
    @Test
    public void lJAndTheArrowsSkip() {
        MediaPlayer player = videoView.getMediaPlayer();
        assertNotNull(player);
        player.seekTo(20_000);
        idle();

        press(KeyEvent.KEYCODE_L);
        assertEquals(30_000, position(player));
        press(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertEquals(35_000, position(player));
        press(KeyEvent.KEYCODE_J);
        assertEquals(25_000, position(player));
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertEquals(20_000, position(player));
        press(KeyEvent.KEYCODE_MEDIA_REWIND);
        press(KeyEvent.KEYCODE_MEDIA_REWIND);
        press(KeyEvent.KEYCODE_MEDIA_REWIND);
        assertEquals("never before the start", 0, position(player));
    }

    /** M silences the video and brings the sound back. */
    @Test
    public void mMutes() {
        press(KeyEvent.KEYCODE_M);
        assertTrue(videoView.isMuted());
        press(KeyEvent.KEYCODE_M);
        assertFalse(videoView.isMuted());
    }

    /** Keys a video does not answer are left for focus to move and the app to hear. */
    @Test
    public void otherKeysPassThrough() {
        long now = SystemClock.uptimeMillis();
        assertFalse(videoView.onKeyDown(KeyEvent.KEYCODE_A, new KeyEvent(now, now,
                KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0)));
        assertFalse(videoView.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, new KeyEvent(now, now,
                KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0)));
    }

    /**
     * A media session claims the media keys from the first play, so a headset or a remote reaches
     * the video whether it has focus or not, and it lets them go when the view is detached.
     */
    @Test
    public void aSessionHearsTheMediaKeysOnceItPlays() {
        assertNull("nothing claims the keys before a play", videoView.getPlaybackSession());

        videoView.play();
        PlaybackSession session = videoView.getPlaybackSession();
        assertNotNull(session);
        assertTrue(session.isActive());

        session.getCallback().onPause();
        assertFalse(videoView.isPlaying());
        session.getCallback().onPlay();
        assertTrue(videoView.isPlaying());

        videoView.onDetachedFromWindow();
        assertNull("detached, it lets the keys go", videoView.getPlaybackSession());
    }

    /** A camera's confirmation playback is not a media player, so it never claims the keys. */
    @Test
    public void aSessionCanBeTurnedOff() {
        videoView.setPlaybackSessionEnabled(false);

        videoView.play();

        assertNull(videoView.getPlaybackSession());
    }

    /** Presses and lets go of a key, as a keyboard or remote does. */
    private void press(int keyCode) {
        long now = SystemClock.uptimeMillis();
        assertTrue("the video answers " + KeyEvent.keyCodeToString(keyCode),
                videoView.onKeyDown(keyCode,
                        new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)));
        assertTrue(videoView.onKeyUp(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)));
        idle();
    }

    private static int position(MediaPlayer player) {
        idle();
        return player.getCurrentPosition();
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
