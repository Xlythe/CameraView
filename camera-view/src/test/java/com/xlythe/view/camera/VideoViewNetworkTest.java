package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Matrix;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.TextureView;
import android.view.ViewGroup;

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
import org.robolectric.shadows.ShadowMediaMetadataRetriever;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * VideoView playing a feed over the network: an IP camera's RTSP stream, or a file or HLS
 * playlist over HTTP, through the platform's player.
 *
 * <p>The player is Robolectric's stand-in, told how long each source is: a live feed has no
 * duration. The retriever is made to fail on the feeds, as a real one does on RTSP and on a live
 * playlist, which is what used to stop a feed from ever playing.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class})
public class VideoViewNetworkTest {
    /** An IP camera, live. */
    private static final Uri CAMERA = Uri.parse("rtsp://192.0.2.10:554/stream1");
    /** A recording served over HTTPS, with an end. */
    private static final Uri RECORDING = Uri.parse("https://example.com/clips/recording.mp4");
    /** A live HLS playlist. */
    private static final Uri PLAYLIST = Uri.parse("https://example.com/live/index.m3u8");

    private Activity activity;
    private VideoView videoView;
    private final AtomicBoolean prepared = new AtomicBoolean();
    private final AtomicBoolean failed = new AtomicBoolean();

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        ShadowMediaPlayer.setMediaInfoProvider(dataSource -> {
            boolean live = dataSource.equals(DataSource.toDataSource(activity, CAMERA))
                    || dataSource.equals(DataSource.toDataSource(activity, PLAYLIST));
            return new ShadowMediaPlayer.MediaInfo(live ? -1 : 5_000 /* duration */,
                    0 /* delay */);
        });
        for (Uri uri : new Uri[] {CAMERA, RECORDING, PLAYLIST}) {
            ShadowMediaMetadataRetriever.addException(DataSource.toDataSource(activity, uri),
                    new IllegalArgumentException("the retriever cannot open " + uri));
        }

        videoView = new VideoView(activity);
        // The platform player's path, as it plays every feed where media3's modules are missing.
        // These tests include them; VideoViewFeedPlayerTest covers a feed through media3.
        videoView.setFeedPlayerFactory((context, uri) -> null);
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
        ShadowMediaMetadataRetriever.reset();
    }

    @Test
    public void networkSchemesAreKnownWhateverTheirCase() {
        assertTrue(VideoView.isNetworkUri(CAMERA));
        assertTrue(VideoView.isNetworkUri(RECORDING));
        assertTrue(VideoView.isNetworkUri(Uri.parse("http://example.com/a.mp4")));
        assertTrue(VideoView.isNetworkUri(Uri.parse("RTSP://192.0.2.10/live")));
        assertFalse(VideoView.isNetworkUri(Uri.parse("content://media/external/video/media/1")));
        assertFalse(VideoView.isNetworkUri(Uri.parse("file:///sdcard/a.mp4")));
        assertFalse(VideoView.isNetworkUri(Uri.parse("/sdcard/a.mp4")));
        assertFalse(VideoView.isNetworkUri(null));
    }

    @Test
    public void anRtspCameraPlaysThoughNothingCanReadItAhead() {
        videoView.setUri(CAMERA);
        idle();

        assertFalse("the retriever's failure no longer fails the feed", failed.get());
        assertTrue(prepared.get());
        MediaPlayer player = videoView.getMediaPlayer();
        assertEquals(DataSource.toDataSource(activity, CAMERA),
                Shadows.shadowOf(player).getDataSource());

        assertTrue(videoView.play());
        // Before the looper runs on: the stand-in player has no live feeds, and ends a source with
        // no duration as soon as it is given the chance.
        assertTrue(videoView.isPlaying());
        assertTrue(player.isPlaying());
    }

    @Test
    public void aLiveFeedIsNotStartedToShowAFirstFrame() {
        videoView.setUri(CAMERA);
        idle();

        MediaPlayer player = videoView.getMediaPlayer();
        assertFalse("a live feed plays only once asked to", player.isPlaying());
        assertEquals("and is never sought, since it has only now",
                -1, Shadows.shadowOf(player).getPendingSeek());

        videoView.seekToFirstFrame();
        idle();
        assertFalse(player.isPlaying());
    }

    @Test
    public void aLiveFeedAskedToPlayBeforeItIsReadyPlaysOnceItIs() {
        videoView.setUri(PLAYLIST);
        assertTrue(videoView.play());
        assertFalse("the player is still preparing", prepared.get());
        runUntilPrepared();

        assertTrue("started as it was prepared", videoView.getMediaPlayer().isPlaying());
    }

    /**
     * Runs the main looper one task at a time until the player is prepared, and no further: the
     * stand-in player ends a source with no duration as soon as the looper runs on.
     */
    private void runUntilPrepared() {
        for (int i = 0; i < 100 && !prepared.get(); i++) {
            ShadowLooper.shadowMainLooper().runOneTask();
        }
        assertTrue(prepared.get());
    }

    @Test
    public void aRecordingOverTheNetworkShowsItsFirstFrameAsAFileDoes() {
        videoView.setUri(RECORDING);
        idle();

        assertTrue(prepared.get());
        MediaPlayer player = videoView.getMediaPlayer();
        assertFalse("paused on its first frame", videoView.isPlaying());
        assertEquals("it has an end, so it has a start to seek to",
                5_000, player.getDuration());
    }

    @Test
    public void theFeedIsFittedToTheViewOnceThePlayerKnowsItsSize() {
        videoView.setUri(CAMERA);
        idle();
        assertTrue("nothing is known of the size yet", transformOfTheTextureView().isIdentity());

        // A portrait feed in a landscape view, as the player reports once it has read it.
        MediaPlayer.OnVideoSizeChangedListener listener = ReflectionHelpers.getField(
                videoView.getMediaPlayer(), "mOnVideoSizeChangedListener");
        listener.onVideoSizeChanged(videoView.getMediaPlayer(), 480, 640);

        assertFalse("a portrait feed in a landscape view has to be transformed",
                transformOfTheTextureView().isIdentity());
    }

    @Test
    public void aFileStillReadsItsSizeAhead() {
        Uri content = Uri.parse("content://media/external/video/media/1");
        DataSource source = DataSource.toDataSource(activity, content);
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "480");
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "640");
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "0");

        videoView.setUri(content);
        awaitPrepared();

        assertFalse(transformOfTheTextureView().isIdentity());
        assertTrue("its size is the container's, so the player's report is not listened for",
                ReflectionHelpers.getField(videoView.getMediaPlayer(),
                        "mOnVideoSizeChangedListener") == null);
    }

    /** Runs the main looper until the file is prepared, since its metadata is read off it. */
    private void awaitPrepared() {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!prepared.get() && !failed.get() && System.currentTimeMillis() < deadline) {
            idle();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        assertTrue(prepared.get());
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
