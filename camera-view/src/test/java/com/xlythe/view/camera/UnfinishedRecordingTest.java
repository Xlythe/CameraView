package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.legacy.LegacyCameraModule;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * A recording is reported as a success only with a file a player can open: one whose recorder
 * never wrote its movie header, as MediaRecorder on Android 9 did when mediaserver died at a
 * duration limit, is reported as a failure.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 37})
public class UnfinishedRecordingTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void aRecorderFileWithItsMovieHeaderIsFinished() throws IOException {
        assertFalse(VideoFormats.isUnfinished(resource("chromium_bear_rotate_90.mp4")));
        assertFalse("whether the header comes first or last",
                VideoFormats.isUnfinished(resource("androidx_h265_bframes.mp4")));
        assertFalse("a 3GP is the same container",
                VideoFormats.isUnfinished(resource("androidx_bbb_176x144_h263.3gp")));
    }

    @Test
    public void aFileWithoutItsMovieHeaderIsUnfinished() throws IOException {
        assertTrue(VideoFormats.isUnfinished(withoutMovieHeader(
                resource("chromium_bear_rotate_90.mp4"))));
        assertTrue("however little was written after the file type",
                VideoFormats.isUnfinished(write("started.mp4", box("ftyp", new byte[8]))));
    }

    /**
     * MediaRecorder writes its media box's size only as it stops, so a file it never finished
     * has a media box that runs past the end of the file, or to it with a size of 0.
     */
    @Test
    public void aFileWhoseMediaRunsPastItsEndIsUnfinished() throws IOException {
        byte[] header = box("ftyp", new byte[8]);
        byte[] media = box("mdat", new byte[64]);
        // The media box claims more than the file holds.
        media[3] = (byte) 200;
        assertTrue(VideoFormats.isUnfinished(write("past.mp4", header, media)));
        // Or says it runs to the end, where no movie header can follow.
        media[3] = 0;
        assertTrue(VideoFormats.isUnfinished(write("to-end.mp4", header, media)));
        // Or has a 64-bit size that was never filled in.
        media[3] = 1;
        assertTrue(VideoFormats.isUnfinished(write("large.mp4", header, media)));
    }

    /** A file that never started as an MP4 or 3GP isn't one this can judge. */
    @Test
    public void aFileThatIsNotAMovieIsNotJudged() throws IOException {
        assertFalse(VideoFormats.isUnfinished(write("empty.mp4")));
        assertFalse(VideoFormats.isUnfinished(new File(folder.getRoot(), "missing.mp4")));
        assertFalse(VideoFormats.isUnfinished(write("zeros.mp4", new byte[16])));
        assertFalse(VideoFormats.isUnfinished(
                write("text.mp4", "not a movie".getBytes("UTF-8"))));
    }

    /** Every backend reports a recording through the same confirmation, which checks the file. */
    @Test
    public void anUnfinishedRecordingIsReportedAsAFailure() throws IOException {
        List<String> heard = new ArrayList<>();
        CameraView cameraView = cameraView(heard);
        File unfinished = withoutMovieHeader(resource("chromium_bear_rotate_90.mp4"));

        new LegacyCameraModule(cameraView).showVideoConfirmation(unfinished);
        awaitHandOff(heard);

        assertEquals("failure", heard.get(0));
    }

    /** And a finished one as a success, with its file. */
    @Test
    public void aFinishedRecordingIsReportedAsASuccess() throws IOException {
        List<String> heard = new ArrayList<>();
        CameraView cameraView = cameraView(heard);
        File finished = resource("chromium_bear_rotate_90.mp4");

        new LegacyCameraModule(cameraView).showVideoConfirmation(finished);
        awaitHandOff(heard);

        assertEquals("captured " + finished.getName(), heard.get(0));
    }

    /** A view whose video listener notes what it heard. */
    private static CameraView cameraView(List<String> heard) {
        CameraView cameraView = new CameraView(ApplicationProvider.getApplicationContext());
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override
            public void onVideoConfirmation() {}

            @Override
            public void onVideoCaptured(File file) {
                heard.add("captured " + file.getName());
            }

            @Override
            public void onFailure() {
                heard.add("failure");
            }
        });
        return cameraView;
    }

    /** A copy of a movie with every top-level box but its movie header. */
    private File withoutMovieHeader(File movie) throws IOException {
        byte[] bytes = read(movie);
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        int at = 0;
        while (at + 8 <= bytes.length) {
            int size = (int) Bytes.u32(bytes, at);
            if (!"moov".equals(Bytes.fourCc(bytes, at + 4))) {
                kept.write(bytes, at, size);
            }
            at += size;
        }
        return write("unfinished-" + movie.getName(), kept.toByteArray());
    }

    /** A box of a type holding these bytes. */
    private static byte[] box(String type, byte[] contents) {
        byte[] box = new byte[8 + contents.length];
        int size = box.length;
        box[0] = (byte) (size >>> 24);
        box[1] = (byte) (size >>> 16);
        box[2] = (byte) (size >>> 8);
        box[3] = (byte) size;
        System.arraycopy(Bytes.fourCc(type), 0, box, 4, 4);
        System.arraycopy(contents, 0, box, 8, contents.length);
        return box;
    }

    private File write(String name, byte[]... parts) throws IOException {
        File file = new File(folder.getRoot(), name);
        try (OutputStream out = new FileOutputStream(file)) {
            for (byte[] part : parts) {
                out.write(part);
            }
        }
        return file;
    }

    private static byte[] read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private File resource(String name) throws IOException {
        File file = new File(folder.getRoot(), name);
        try (InputStream in = UnfinishedRecordingTest.class.getResourceAsStream("/media/" + name);
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        return file;
    }

    /** Waits for the listener to hear, as the writes before it finish off the main thread. */
    private static void awaitHandOff(List<?> heard) {
        long until = System.currentTimeMillis() + 10_000;
        while (heard.isEmpty() && System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
        }
        assertEquals("heard once", 1, heard.size());
    }
}
