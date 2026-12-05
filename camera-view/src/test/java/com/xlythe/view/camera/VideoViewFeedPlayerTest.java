package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Matrix;
import android.net.Uri;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * VideoView playing a feed through a player of its own, as it plays HLS and DASH through media3
 * where the app includes media3's modules: the player takes the platform player's place, and
 * play, pause, seeking, the volume and the listeners behave as they do for a file.
 *
 * <p>The feed player is a fake that records what it is asked and answers as the test says.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class})
public class VideoViewFeedPlayerTest {
    /** A DASH recording, with an end. */
    private static final Uri MANIFEST = Uri.parse("https://example.com/vod/manifest.mpd");
    /** A live HLS playlist. */
    private static final Uri PLAYLIST = Uri.parse("https://example.com/live/index.m3u8");

    private Activity activity;
    private VideoView videoView;
    private final List<FakeFeed> feeds = new ArrayList<>();
    private final AtomicBoolean prepared = new AtomicBoolean();
    private final AtomicBoolean failed = new AtomicBoolean();

    /** A feed player that records what it is asked. */
    private static final class FakeFeed implements FeedPlayer {
        final Uri uri;
        Surface surface;
        Listener listener;
        boolean playing;
        boolean released;
        boolean looping;
        float volume = -1;
        long position;
        long duration;
        final List<Long> seeks = new ArrayList<>();

        FakeFeed(Uri uri) {
            this.uri = uri;
        }

        @Override
        public void prepare(@NonNull Surface surface, @NonNull Listener listener) {
            this.surface = surface;
            this.listener = listener;
        }

        @Override
        public void play() {
            playing = true;
        }

        @Override
        public void pause() {
            playing = false;
        }

        @Override
        public void seekTo(long positionMs) {
            seeks.add(positionMs);
            position = positionMs;
        }

        @Override
        public long getPosition() {
            return position;
        }

        @Override
        public long getDuration() {
            return duration;
        }

        @Override
        public void setVolume(float volume) {
            this.volume = volume;
        }

        @Override
        public void setLooping(boolean looping) {
            this.looping = looping;
        }

        @Override
        public void release() {
            released = true;
        }
    }

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        // What the platform's player is given here, it plays as a 5 s recording.
        ShadowMediaPlayer.setMediaInfoProvider(
                dataSource -> new ShadowMediaPlayer.MediaInfo(5_000 /* duration */, 0 /* delay */));
        videoView = new VideoView(activity);
        videoView.setFeedPlayerFactory((context, uri) -> {
            if (!uri.getPath().endsWith(".mpd") && !uri.getPath().endsWith(".m3u8")) {
                return null;
            }
            FakeFeed feed = new FakeFeed(uri);
            feeds.add(feed);
            return feed;
        });
        activity.setContentView(videoView, new ViewGroup.LayoutParams(640, 480));
        videoView.layout(0, 0, 640, 480);
        videoView.setPrepareListener(new VideoView.PrepareListener() {
            @Override
            public void onPrepared() {
                prepared.set(true);
            }

            @Override
            public void onPrepareFailed() {
                failed.set(true);
            }
        });
        idle();
    }

    @After
    public void tearDown() {
        DataSource.reset();
    }

    @Test
    public void aFeedItsPlayerTakesIsPreparedThereAndNotOnThePlatformPlayer() {
        videoView.setUri(MANIFEST);
        idle();

        FakeFeed feed = feeds.get(0);
        assertEquals(MANIFEST, feed.uri);
        assertNotNull("drawn into the view's own surface", feed.surface);
        assertNull("the platform's player is never given the feed",
                Shadows.shadowOf(videoView.getMediaPlayer()).getDataSource());
        assertFalse(prepared.get());

        feed.listener.onPrepared(false);
        assertTrue(prepared.get());
        assertTrue(videoView.isPrepared());
        assertFalse("ready, a recording waits to be played", feed.playing);
    }

    @Test
    public void aFeedWithoutAPlayerOfItsOwnGoesToThePlatformPlayer() {
        Uri camera = Uri.parse("rtsp://192.0.2.10:554/stream1");
        videoView.setUri(camera);
        idle();

        assertTrue(feeds.isEmpty());
        assertEquals(DataSource.toDataSource(activity, camera),
                Shadows.shadowOf(videoView.getMediaPlayer()).getDataSource());
    }

    @Test
    public void playPauseAndSeekReachTheFeedPlayer() {
        FakeFeed feed = preparedFeed(MANIFEST, false);
        feed.duration = 60_000;

        assertTrue(videoView.play());
        assertTrue(feed.playing);
        assertTrue(videoView.isPlaying());

        videoView.seekTo(12, TimeUnit.SECONDS);
        assertEquals(Long.valueOf(12_000), feed.seeks.get(feed.seeks.size() - 1));
        assertEquals(12_000, videoView.getPositionMillis());
        assertEquals(60_000, videoView.getDurationMillis());

        assertTrue(videoView.pause());
        assertFalse(feed.playing);
        assertFalse(videoView.isPlaying());

        videoView.seekToFirstFrame();
        assertEquals(Long.valueOf(0), feed.seeks.get(feed.seeks.size() - 1));
    }

    @Test
    public void aFeedAskedToPlayAndSeekBeforeItIsReadyDoesSoOnceItIs() {
        videoView.setUri(MANIFEST);
        idle();
        FakeFeed feed = feeds.get(0);
        videoView.seekTo(3, TimeUnit.SECONDS);
        assertTrue(videoView.play());
        assertFalse("not ready yet", feed.playing);
        assertTrue(feed.seeks.isEmpty());

        feed.listener.onPrepared(false);

        assertEquals(Long.valueOf(3_000), feed.seeks.get(0));
        assertTrue(feed.playing);
    }

    @Test
    public void aLiveFeedHasNoStartToSeekTo() {
        FakeFeed feed = preparedFeed(PLAYLIST, true);

        videoView.seekToFirstFrame();
        assertTrue("a live feed has only now", feed.seeks.isEmpty());
        assertEquals(0, videoView.getDurationMillis());

        assertTrue(videoView.play());
        assertTrue(feed.playing);
    }

    @Test
    public void theVolumeLoopingAndMuteReachTheFeedPlayer() {
        videoView.setVolume(0.5f);
        videoView.setShouldLoop(true);
        FakeFeed feed = preparedFeed(MANIFEST, false);
        assertEquals("asked before the feed, applied as it starts", 0.5f, feed.volume, 0);
        assertTrue(feed.looping);

        videoView.setVolume(0.25f);
        assertEquals(0.25f, feed.volume, 0);
        videoView.setShouldLoop(false);
        assertFalse(feed.looping);

        videoView.onKeyDown(android.view.KeyEvent.KEYCODE_M,
                new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_M));
        assertEquals("muted", 0f, feed.volume, 0);
    }

    @Test
    public void theSkipKeysMoveTheFeedWithinItsLength() {
        FakeFeed feed = preparedFeed(MANIFEST, false);
        feed.duration = 20_000;
        feed.position = 15_000;

        videoView.onKeyDown(android.view.KeyEvent.KEYCODE_L,
                new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_L));

        assertEquals("ten seconds on, held at the end", 20_000, feed.position);
    }

    @Test
    public void theFeedIsFittedToTheViewOnceItsPlayerKnowsItsSize() {
        FakeFeed feed = preparedFeed(MANIFEST, false);
        assertTrue("nothing is known of the size yet", transformOfTheTextureView().isIdentity());

        feed.listener.onVideoSizeChanged(480, 640);

        assertFalse("a portrait feed in a landscape view has to be transformed",
                transformOfTheTextureView().isIdentity());
    }

    @Test
    public void aFeedThatFailsIsReportedAndStopsPlaying() {
        videoView.setUri(MANIFEST);
        idle();
        videoView.play();
        FakeFeed feed = feeds.get(0);

        feed.listener.onError();

        assertTrue(failed.get());
        assertFalse(videoView.isPlaying());
    }

    @Test
    public void theEndOfAFeedIsReported() {
        FakeFeed feed = preparedFeed(MANIFEST, false);
        AtomicInteger completions = new AtomicInteger();
        videoView.setOnCompletionListener(player -> completions.incrementAndGet());
        videoView.play();

        feed.listener.onCompletion();

        assertEquals(1, completions.get());
        assertFalse(videoView.isPlaying());
    }

    @Test
    public void anotherUriOrTheViewGoingAwayReleasesTheFeedPlayer() {
        FakeFeed first = preparedFeed(MANIFEST, false);

        videoView.setUri(PLAYLIST);
        idle();
        assertTrue(first.released);
        FakeFeed second = feeds.get(1);
        assertFalse(second.released);

        // A late answer from the released player changes nothing.
        prepared.set(false);
        first.listener.onPrepared(false);
        assertFalse(prepared.get());

        ((ViewGroup) videoView.getParent()).removeView(videoView);
        assertTrue(second.released);
    }

    @Test
    public void onlyTheFeedsItPlaysGoToTheFeedPlayer() {
        videoView.setUri(Uri.parse("https://example.com/clips/recording.mp4"));
        idle();
        assertTrue("a progressive file plays on the platform's player", feeds.isEmpty());
    }

    /** Sets a feed and has its player say it is ready. */
    private FakeFeed preparedFeed(Uri uri, boolean live) {
        videoView.setUri(uri);
        idle();
        FakeFeed feed = feeds.get(feeds.size() - 1);
        feed.listener.onPrepared(live);
        assertTrue(prepared.get());
        return feed;
    }

    private Matrix transformOfTheTextureView() {
        for (int i = 0; i < videoView.getChildCount(); i++) {
            if (videoView.getChildAt(i) instanceof TextureView) {
                return ((TextureView) videoView.getChildAt(i)).getTransform(new Matrix());
            }
        }
        throw new AssertionError("the view never created a TextureView");
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
