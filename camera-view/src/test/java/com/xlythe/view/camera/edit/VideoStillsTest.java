package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;

import com.xlythe.view.camera.MediaTags;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowMediaMetadataRetriever;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Stills from videos: which frame is on screen at a moment, and the picture PictureEditor makes
 * of it. A 30 fps video's frames start every 33,333 us.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class VideoStillsTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void theFrameOnScreenIsTheLastToStartAtOrBeforeTheMoment() {
        long[] times = {0, 33_333, 66_666, 100_000};

        assertEquals(33_333, VideoStills.frameShownAt(times, 4, 50_000));
        assertEquals("not the nearer frame after it", 33_333,
                VideoStills.frameShownAt(times, 4, 66_665));
        assertEquals(66_666, VideoStills.frameShownAt(times, 4, 66_666));
        assertEquals("the last frame holds", 100_000,
                VideoStills.frameShownAt(times, 4, 5_000_000));
        assertEquals("only the frames read count", 33_333,
                VideoStills.frameShownAt(times, 2, 5_000_000));
    }

    @Test
    public void beforeEveryFrameTheFirstIsOnScreen() {
        assertEquals(1_000, VideoStills.frameShownAt(new long[] {2_000, 1_000}, 2, 500));
        assertEquals("with no frames, the moment itself", 500,
                VideoStills.frameShownAt(new long[0], 0, 500));
    }

    @Test
    public void framesDecodedOutOfOrderAreTimedByWhenTheyShow() {
        // An I frame, then P and B frames, as an encoder with B frames writes them: in decoding
        // order, with presentation times out of order.
        FakeSamples samples = new FakeSamples(
                0, true, 100, false, 33, false, 66, false,
                200, false, 133, false, 166, false,
                300, true, 233, false, 266, false, 400, false);

        assertEquals(66, VideoStills.frameShownAt(samples, 99));
        assertEquals(133, VideoStills.frameShownAt(samples, 150));
        assertEquals(200, VideoStills.frameShownAt(samples, 210));
        assertEquals("a frame shown before a sync frame but decoded after it",
                266, VideoStills.frameShownAt(samples, 299));
        assertEquals(300, VideoStills.frameShownAt(samples, 300));
        assertEquals(400, VideoStills.frameShownAt(samples, 10_000));
    }

    @Test
    public void aMomentCountsFromTheFirstFrame() {
        // The same video starting a second in, as an edit list can leave it.
        FakeSamples samples = new FakeSamples(
                1_000_000, true, 1_000_100, false, 1_000_033, false, 1_000_066, false,
                1_000_200, true);

        assertEquals(1_000_066, VideoStills.frameShownAt(samples, 99));
        assertEquals(1_000_000, VideoStills.frameShownAt(samples, 0));
    }

    @Test
    public void aVideoWithoutSamplesIsTimedAsAsked() {
        assertEquals(1_234, VideoStills.frameShownAt(new FakeSamples(), 1_234));
    }

    @Test
    public void aStillIsTheFrameAtTheMomentWithTheVideosMetadata() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        // A video that says to turn it a quarter, recorded at a known time on a known device.
        File video = resource("media/chromium_bear_rotate_90.mp4");
        MediaTags videoTags = MediaTags.open(video);
        long recorded = 1_700_000_000_000L;
        videoTags.setCaptureTime(recorded);
        videoTags.setMake("Maker");
        videoTags.save();
        // The retriever hands back frames already turned upright: wide, red left and blue right.
        Bitmap upright = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888);
        upright.eraseColor(Color.RED);
        for (int x = 32; x < 64; x++) {
            for (int y = 0; y < 32; y++) {
                upright.setPixel(x, y, Color.BLUE);
            }
        }
        Bitmap other = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888);
        other.eraseColor(Color.GREEN);
        Uri uri = Uri.fromFile(video);
        ShadowMediaMetadataRetriever.addFrame(context, uri, 1_966_666, other);
        ShadowMediaMetadataRetriever.addFrame(context, uri, 2_000_000, upright);

        File output = new File(folder.getRoot(), "still.jpg");
        new PictureEditor(context, uri, 2_000, output, new PictureEdits.Builder().build())
                .edit(output);

        Bitmap still = BitmapFactory.decodeFile(output.getAbsolutePath());
        assertEquals("not turned again", 64, still.getWidth());
        assertEquals(32, still.getHeight());
        assertColor(Color.RED, still.getPixel(8, 16));
        assertColor(Color.BLUE, still.getPixel(56, 16));
        MediaTags tags = MediaTags.open(output);
        assertEquals(MediaTags.FORMAT_JPEG, tags.getFormat());
        assertEquals(0, tags.getRotation());
        assertEquals("captured at the moment of the frame",
                recorded + 2_000, tags.getCaptureTime());
        assertEquals("Maker", tags.getMake());
        assertEquals("the still's lossless step is cleaned up", 1,
                folder.getRoot().listFiles((dir, name) -> !name.equals(video.getName())).length);
    }

    @Test
    public void aStillTakesTheFormatAskedFor() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        File video = resource("media/chromium_bear_rotate_90.mp4");
        Bitmap frame = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        frame.eraseColor(Color.YELLOW);
        ShadowMediaMetadataRetriever.addFrame(context, Uri.fromFile(video), 0, frame);

        File output = new File(folder.getRoot(), "still.png");
        PictureEditor editor = new PictureEditor(context, Uri.fromFile(video), 0, output,
                new PictureEdits.Builder().build());
        editor.setOutputFormat(PictureEditor.FORMAT_PNG);
        editor.edit(output);

        assertEquals(MediaTags.FORMAT_PNG, MediaTags.open(output).getFormat());
        assertColor(Color.YELLOW, BitmapFactory.decodeFile(output.getAbsolutePath()).getPixel(8, 8));
    }

    @Test
    public void aMomentWithNoFrameFailsTheStill() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        File video = resource("media/chromium_bear_rotate_90.mp4");
        File output = new File(folder.getRoot(), "still.jpg");
        PictureEditor editor = new PictureEditor(context, Uri.fromFile(video), 9_000, output,
                new PictureEdits.Builder().build());

        assertThrows(IOException.class, () -> editor.edit(output));
        assertThrows(IllegalArgumentException.class, () -> new PictureEditor(context,
                Uri.fromFile(video), -1, output, new PictureEdits.Builder().build()));
    }

    private File resource(String name) throws IOException {
        File file = new File(folder.getRoot(), new File(name).getName());
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name);
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        return file;
    }

    private static void assertColor(int expected, int actual) {
        // A JPEG's colours drift a little.
        assertEquals(Color.red(expected), Color.red(actual), 24);
        assertEquals(Color.green(expected), Color.green(actual), 24);
        assertEquals(Color.blue(expected), Color.blue(actual), 24);
    }

    /** Samples given as presentation time and sync pairs, in decoding order. */
    private static final class FakeSamples implements VideoStills.Samples {
        private final long[] mTimes;
        private final boolean[] mSync;
        private int mIndex;

        FakeSamples(Object... pairs) {
            mTimes = new long[pairs.length / 2];
            mSync = new boolean[pairs.length / 2];
            for (int i = 0; i < mTimes.length; i++) {
                mTimes[i] = ((Number) pairs[i * 2]).longValue();
                mSync[i] = (Boolean) pairs[i * 2 + 1];
            }
        }

        @Override
        public void seekTo(long timeUs) {
            // To the last sync sample whose time is at or before the moment, or the first.
            mIndex = 0;
            for (int i = 0; i < mTimes.length; i++) {
                if (mSync[i] && mTimes[i] <= timeUs) {
                    mIndex = i;
                }
            }
        }

        @Override
        public long timeUs() {
            return mIndex < mTimes.length ? mTimes[mIndex] : -1;
        }

        @Override
        public boolean isSync() {
            return mSync[mIndex];
        }

        @Override
        public boolean advance() {
            mIndex++;
            return mIndex < mTimes.length;
        }
    }
}
