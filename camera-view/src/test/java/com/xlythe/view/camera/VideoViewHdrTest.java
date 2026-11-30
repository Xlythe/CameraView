package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Display;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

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

import java.time.Duration;

/**
 * An HDR video in VideoView: from Android 14, on a display that can show HDR, it plays on the
 * TextureView as it always has, with the window in HDR colour mode, which is what shows it as HDR
 * there. Everywhere else it plays exactly as before, tone-mapped.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = ShadowAvailableTextureView.class)
public class VideoViewHdrTest {
    /** An HLG video. */
    private static final Uri HLG = Uri.parse("content://media/external/video/media/1");
    /** An SDR video. */
    private static final Uri SDR = Uri.parse("content://media/external/video/media/2");

    private Activity activity;
    private VideoView videoView;
    private DataSource hlgSource;
    private DataSource sdrSource;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        hlgSource = DataSource.toDataSource(activity, HLG);
        sdrSource = DataSource.toDataSource(activity, SDR);
        ShadowMediaPlayer.setMediaInfoProvider(
                dataSource -> new ShadowMediaPlayer.MediaInfo(5_000 /* duration */, 0 /* delay */));
        describe(hlgSource, "7" /* MediaFormat.COLOR_TRANSFER_HLG */);
        describe(sdrSource, "3" /* MediaFormat.COLOR_TRANSFER_SDR_VIDEO */);

        videoView = new VideoView(activity);
        activity.setContentView(videoView, new ViewGroup.LayoutParams(1080, 1920));
        videoView.layout(0, 0, 1080, 1920);
        idle();
    }

    @After
    public void tearDown() {
        DataSource.reset();
        ShadowMediaMetadataRetriever.reset();
    }

    @Test
    public void anHdrVideoOnAnHdrDisplayPutsTheWindowInHdr() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);

        assertTrue(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
        assertTrue(videoView.play());
        assertTrue(videoView.isPlaying());
    }

    /** The video never leaves the TextureView: there is no other surface to move it to. */
    @Test
    public void itPlaysOnTheTextureView() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);

        assertEquals(View.VISIBLE, textureView().getVisibility());
        assertNoSurfaceView(videoView);
    }

    /**
     * Turned, mirrored, or asked to mirror itself, the view is drawn by the TextureView as it
     * always was, so the video stays HDR, with the same player.
     */
    @Test
    public void aTurnOrAMirrorKeepsHdr() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setShouldMirror(true);
        videoView.setUri(HLG);
        MediaPlayer player = awaitPlayerFor(hlgSource);
        assertTrue(videoView.isShowingHdr());

        View parent = (View) videoView.getParent();
        parent.setRotation(30f);
        parent.setScaleX(-1f);
        videoView.getViewTreeObserver().dispatchOnPreDraw();
        settle();
        assertTrue(videoView.isShowingHdr());
        assertSame("not prepared again", player, videoView.getMediaPlayer());
    }

    /**
     * Faded, the video shows tone-mapped, as before HDR, since an HDR window blends a fade
     * differently; the player carries on, and HDR comes back once it is opaque.
     */
    @Test
    public void aFadeShowsItAsBeforeWhileItLasts() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        MediaPlayer player = awaitPlayerFor(hlgSource);

        videoView.setAlpha(0.5f);
        videoView.getViewTreeObserver().dispatchOnPreDraw();
        assertFalse(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());

        videoView.setAlpha(1f);
        videoView.getViewTreeObserver().dispatchOnPreDraw();
        assertTrue(videoView.isShowingHdr());
        assertSame("not prepared again", player, videoView.getMediaPlayer());
    }

    @Test
    public void anSdrDisplayLeavesTheWindowAlone() throws InterruptedException {
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);

        assertFalse(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
    }

    @Test
    public void anSdrVideoLeavesTheWindowAlone() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(SDR);
        awaitPlayerFor(sdrSource);

        assertFalse(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
    }

    /** Before Android 14 a TextureView tone-maps an HDR video, so nothing changes there. */
    @Test
    @Config(sdk = 33)
    public void beforeAndroid14NothingChanges() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);

        assertFalse(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
        assertEquals(View.VISIBLE, textureView().getVisibility());
        assertNoSurfaceView(videoView);
    }

    /** The window is not left in HDR on behalf of a view that has gone. */
    @Test
    public void leavingTheWindowPutsItBack() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());

        activity.setContentView(new FrameLayout(activity));
        idle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
        assertFalse(videoView.isShowingHdr());
    }

    /** The window goes back once the next video is SDR. */
    @Test
    public void anSdrVideoAfterAnHdrOnePutsTheWindowBack() throws InterruptedException {
        makeTheDisplayHdr();
        videoView.setUri(HLG);
        awaitPlayerFor(hlgSource);

        videoView.setUri(SDR);
        awaitPlayerFor(sdrSource);
        settle();
        assertFalse(videoView.isShowingHdr());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
    }

    private static void assertNoSurfaceView(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            assertFalse("a SurfaceView in " + group, child instanceof SurfaceView);
            if (child instanceof ViewGroup) {
                assertNoSurfaceView((ViewGroup) child);
            }
        }
    }

    private static void describe(DataSource source, String transfer) {
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "1920");
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "1080");
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "0");
        ShadowMediaMetadataRetriever.addMetadata(source,
                MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER, transfer);
    }

    private void makeTheDisplayHdr() {
        Display display = videoView.getDisplay();
        Shadows.shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(),
                1000f, 500f, 0.0005f, Display.HdrCapabilities.HDR_TYPE_HLG,
                Display.HdrCapabilities.HDR_TYPE_HDR10);
    }

    private TextureView textureView() {
        for (int i = 0; i < videoView.getChildCount(); i++) {
            if (videoView.getChildAt(i) instanceof TextureView) {
                return (TextureView) videoView.getChildAt(i);
            }
        }
        throw new AssertionError("the view never created a TextureView");
    }

    /** Runs the main looper until a player holds the source, since metadata is read off it. */
    private MediaPlayer awaitPlayerFor(DataSource expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            idle();
            MediaPlayer player = videoView.getMediaPlayer();
            if (expected.equals(Shadows.shadowOf(player).getDataSource())) {
                idle();
                assertNotNull(player);
                return player;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("no player was given " + expected);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    private static void settle() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
    }
}
