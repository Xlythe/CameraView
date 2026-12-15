package com.xlythe.view.camera.edit;

import android.graphics.RectF;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.Composition;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.MediaTestFiles;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Covers what the editor does around an export, with an exporter that reports whatever the test
 * asks it to. The export itself is media3's, and {@link TransformerExporter} says what of it a
 * unit test can reach.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@OptIn(markerClass = UnstableApi.class)
public class VideoEditorTest {

    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private final FakeExporter exporter = new FakeExporter();
    private final RecordingListener listener = new RecordingListener();

    private File input;
    private File output;

    @Before
    public void setup() throws IOException {
        input = folder.newFile("recording.mp4");
        output = new File(folder.getRoot(), "clip.mp4");
    }

    @Test
    public void startingAnEditorExportsToTheOutputFile() {
        VideoEditor editor = newEditor(new VideoEdits.Builder().setRotationDegrees(90).build());

        editor.start();

        assertEquals(1, exporter.startCount);
        assertNotNull(exporter.composition);
        assertEquals(output.getAbsolutePath(), exporter.outputPath);
        assertTrue(editor.isRunning());
    }

    @Test
    public void aFinishedExportReportsTheOutputOnTheMainThread() {
        VideoEditor editor = newEditor();
        editor.start();

        exporter.callback.onCompleted(null);

        // The result is posted rather than handed back on whichever thread the export ended on.
        assertTrue(listener.edited.isEmpty());
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.edited.size());
        assertSame(output, listener.edited.get(0));
        assertEquals(0, listener.failures);
        assertFalse(editor.isRunning());
    }

    /** The listener hears the codec the export wrote the video in, by its MIME type. */
    @Test
    public void progressIsTheExportsWhileItRuns() {
        VideoEditor editor = newEditor();
        exporter.progress = 40;
        assertEquals("not started", VideoEditor.PROGRESS_UNKNOWN, editor.getProgress());

        editor.start();
        assertEquals(40, editor.getProgress());

        exporter.callback.onCompleted(null);
        ShadowLooper.shadowMainLooper().idle();
        assertEquals("finished", VideoEditor.PROGRESS_UNKNOWN, editor.getProgress());
    }

    @Test
    public void aCancelledExportSaysNoMoreProgress() {
        VideoEditor editor = newEditor();
        exporter.progress = 40;
        editor.start();

        editor.cancel();

        assertEquals(VideoEditor.PROGRESS_UNKNOWN, editor.getProgress());
    }

    @Test
    public void aFinishedExportSaysWhichCodecItWrote() {
        VideoEditor editor = newEditor(new VideoEdits.Builder()
                .setVideoCodec(CameraView.VideoCodec.AV1)
                .build());
        editor.start();

        // The device had no AV1 encoder, and media3 fell back to HEVC.
        exporter.callback.onCompleted("video/hevc");
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(Collections.singletonList(CameraView.VideoCodec.HEVC), listener.codecs);
        assertSame("the old method still hears of it", output, listener.edited.get(0));
    }

    /** A video in none of the codecs CameraView names is reported with none. */
    @Test
    public void anUnnamedCodecIsReportedAsNone() {
        VideoEditor editor = newEditor();
        editor.start();

        exporter.callback.onCompleted("video/x-vnd.on2.vp9");
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(1, listener.codecs.size());
        assertNull(listener.codecs.get(0));
    }

    /** A listener written before the codec was reported hears of the file as it always has. */
    @Test
    public void anOldListenerHearsOfTheFile() {
        List<File> heard = new ArrayList<>();
        VideoEditor editor = newEditor();
        editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
            @Override
            public void onVideoEdited(File file) {
                heard.add(file);
            }

            @Override
            public void onFailure() {}
        });
        editor.start();

        exporter.callback.onCompleted("video/avc");
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(Collections.singletonList(output), heard);
    }

    @Test
    public void aFailedExportReportsAFailure() {
        VideoEditor editor = newEditor();
        editor.start();

        IOException reason = new IOException("no encoder");
        exporter.callback.onFailed(reason);

        assertEquals(0, listener.failures);
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.failures);
        assertEquals(Collections.singletonList(reason), listener.reasons);
        assertTrue(listener.edited.isEmpty());
        assertFalse(editor.isRunning());
    }

    /** A listener written before failures said why hears of them as it always has. */
    @Test
    public void anOldListenerHearsOfAFailure() {
        int[] failures = new int[1];
        VideoEditor editor = newEditor();
        editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
            @Override
            public void onVideoEdited(File file) {}

            @Override
            public void onFailure() {
                failures[0]++;
            }
        });
        editor.start();

        exporter.callback.onFailed(new IOException("no encoder"));
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(1, failures[0]);
    }

    @Test
    public void anInputThatIsNotThereFailsWithoutAnExport() {
        VideoEditor editor = new VideoEditor(
                new File(folder.getRoot(), "never-recorded.mp4"),
                output,
                new VideoEdits.Builder().build(),
                exporter);
        editor.setOnVideoEditedListener(listener);

        editor.start();

        assertEquals(0, exporter.startCount);
        assertFalse(editor.isRunning());
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.failures);
        assertTrue(listener.reasons.get(0) instanceof FileNotFoundException);
    }

    @Test
    public void aClipThatIsNotThereFailsWithoutAnExport() {
        VideoEditor editor = newEditor(new VideoEdits.Builder()
                .addClip(new File(folder.getRoot(), "never-recorded.mp4"), 0, 1_000)
                .build());

        editor.start();

        assertEquals(0, exporter.startCount);
        assertFalse(editor.isRunning());
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.failures);
    }

    @Test
    public void aCrossfadeThatCannotTimeItsClipsFailsWithoutAnExport() throws IOException {
        File second = folder.newFile("second.mp4");
        VideoEditor editor = new VideoEditor(RuntimeEnvironment.getApplication(), input, output,
                new VideoEdits.Builder().addClip(second, 0, VideoEdits.UNSET_TIME_MS)
                        .setCrossfadeMs(500).build(),
                exporter, file -> {
                    throw new IOException("not a video");
                });
        editor.setOnVideoEditedListener(listener);

        editor.start();

        assertEquals(0, exporter.startCount);
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.failures);
    }

    @Test
    public void theRecordingsAreReadOffTheMainThreadBeforeTheExportStarts() throws Exception {
        File second = folder.newFile("second.mp4");
        List<Runnable> queued = new ArrayList<>();
        List<Thread> readers = Collections.synchronizedList(new ArrayList<>());
        VideoEditor editor = new VideoEditor(RuntimeEnvironment.getApplication(), input, output,
                new VideoEdits.Builder().addClip(second, 0, VideoEdits.UNSET_TIME_MS)
                        .setCrossfadeMs(500).build(),
                exporter, file -> {
                    readers.add(Thread.currentThread());
                    return 4_000_000;
                }, queued::add);

        editor.start();
        assertTrue("nothing is read on the main thread", readers.isEmpty());
        assertEquals(0, exporter.startCount);

        Thread worker = new Thread(queued.get(0));
        worker.start();
        worker.join();
        assertEquals(2, readers.size());
        for (Thread reader : readers) {
            assertSame(worker, reader);
        }
        assertEquals("the export starts on the main thread", 0, exporter.startCount);
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, exporter.startCount);
    }

    @Test
    public void aCancelWhileTheRecordingsAreReadStartsNothing() throws IOException {
        List<Runnable> queued = new ArrayList<>();
        VideoEditor editor = new VideoEditor(RuntimeEnvironment.getApplication(), input, output,
                new VideoEdits.Builder().setTimeRangeMs(1_000, 2_000).build(), exporter,
                file -> 4_000_000, queued::add);
        editor.setOnVideoEditedListener(listener);

        editor.start();
        editor.cancel();
        queued.get(0).run();
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(0, exporter.startCount);
        assertFalse(editor.isRunning());
        assertTrue(listener.edited.isEmpty());
        assertEquals(0, listener.failures);
    }

    @Test
    public void aCrossfadeReadsTheLengthOfAClipThatRunsToItsEnd() throws IOException {
        File second = folder.newFile("second.mp4");
        List<File> read = new ArrayList<>();
        VideoEditor editor = new VideoEditor(RuntimeEnvironment.getApplication(), input, output,
                new VideoEdits.Builder().setTimeRangeMs(0, 2_000)
                        .addClip(second, 0, VideoEdits.UNSET_TIME_MS)
                        .setCrossfadeMs(500).build(),
                exporter, file -> {
                    read.add(file);
                    return 3_000_000;
                });

        editor.start();

        assertEquals(1, exporter.startCount);
        assertEquals(Collections.singletonList(second), read);
        assertEquals(2, exporter.composition.sequences.size());
    }

    @Test
    public void theLengthOfAFileThatIsNotAVideoCannotBeRead() throws IOException {
        File notAVideo = folder.newFile("empty.mp4");
        VideoEditor editor = new VideoEditor(input, output, new VideoEdits.Builder()
                .addClip(notAVideo, 0, VideoEdits.UNSET_TIME_MS)
                .setCrossfadeMs(500)
                .build(), exporter);
        editor.setOnVideoEditedListener(listener);

        editor.start();

        assertEquals(0, exporter.startCount);
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(1, listener.failures);
    }

    @Test
    public void anEditorRunsOnce() {
        VideoEditor editor = newEditor();

        editor.start();
        editor.start();

        assertEquals(1, exporter.startCount);
    }

    @Test
    public void aCancelledExportReportsNothing() {
        VideoEditor editor = newEditor();
        editor.start();

        editor.cancel();
        assertEquals(1, exporter.cancelCount);
        assertFalse(editor.isRunning());

        // media3 can still finish, or fail, an export that was cancelled a moment earlier.
        exporter.callback.onCompleted(null);
        exporter.callback.onFailed(new IOException("cancelled"));
        ShadowLooper.shadowMainLooper().idle();

        assertTrue(listener.edited.isEmpty());
        assertEquals(0, listener.failures);
    }

    @Test
    public void cancellingAnEditorThatIsNotRunningIsHarmless() {
        VideoEditor editor = newEditor();

        editor.cancel();
        assertEquals(0, exporter.cancelCount);

        editor.start();
        exporter.callback.onCompleted(null);
        ShadowLooper.shadowMainLooper().idle();
        editor.cancel();
        assertEquals(0, exporter.cancelCount);
    }

    @Test
    public void aResultWithNothingListeningIsDropped() {
        VideoEditor finished = newEditor();
        finished.setOnVideoEditedListener(null);
        finished.start();
        exporter.callback.onCompleted(null);
        ShadowLooper.shadowMainLooper().idle();
        assertFalse(finished.isRunning());

        VideoEditor failed = newEditor();
        failed.setOnVideoEditedListener(null);
        failed.start();
        exporter.callback.onFailed(new IOException("no encoder"));
        ShadowLooper.shadowMainLooper().idle();
        assertFalse(failed.isRunning());
    }

    @Test
    public void thePublicConstructorBuildsAnEditorOverMedia3() {
        // The constructor the library hands out, with the real exporter behind it. Starting it
        // would need a codec, so this goes as far as building one and no further.
        VideoEditor editor = new VideoEditor(
                RuntimeEnvironment.getApplication(), input, output,
                new VideoEdits.Builder().setTimeRangeMs(0, 1_000).build());

        assertFalse(editor.isRunning());
        assertNull(editor.getOnVideoEditedListener());
    }

    @Test
    public void theListenerCanBeReadBack() {
        VideoEditor editor = newEditor();

        assertSame(listener, editor.getOnVideoEditedListener());
        editor.setOnVideoEditedListener(null);
        assertNull(editor.getOnVideoEditedListener());
    }

    @Test
    public void aFinishedExportGetsBackTheRecordingsSphericalBoxes() throws IOException {
        byte[] recording = resource("chromium_spherical.mp4");
        Files.write(input.toPath(), recording);
        // What media3's muxer writes: the same video, without st3d and sv3d.
        Files.write(output.toPath(), MediaTestFiles.withoutVideoBoxes(recording, "st3d", "sv3d"));
        VideoEditor editor = newEditor(new VideoEdits.Builder().setTimeRangeMs(0, 500).build());
        editor.start();

        exporter.callback.onCompleted(null);
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(1, listener.edited.size());
        MediaTags.SphericalVideo sphere = MediaTags.open(output).getSphericalVideo();
        assertNotNull(sphere);
        assertEquals(MediaTags.SphericalVideo.PROJECTION_EQUIRECTANGULAR, sphere.getProjection());
    }

    @Test
    public void aCroppedExportIsNoLongerSpherical() throws IOException {
        byte[] recording = resource("chromium_spherical.mp4");
        Files.write(input.toPath(), recording);
        Files.write(output.toPath(), MediaTestFiles.withoutVideoBoxes(recording, "st3d", "sv3d"));
        VideoEditor editor = newEditor(new VideoEdits.Builder()
                .setCrop(new RectF(0.25f, 0.25f, 0.75f, 0.75f)).build());
        editor.start();

        exporter.callback.onCompleted(null);
        ShadowLooper.shadowMainLooper().idle();

        assertEquals(1, listener.edited.size());
        assertNull(MediaTags.open(output).getSphericalVideo());
    }

    @Test
    public void anExportCancelledWhileItsBoxesAreCopiedReportsNothing() throws IOException {
        List<Runnable> background = new ArrayList<>();
        VideoEditor editor = new VideoEditor(input, output, new VideoEdits.Builder().build(),
                exporter, background::add);
        editor.setOnVideoEditedListener(listener);
        editor.start();

        exporter.callback.onCompleted(null);
        assertTrue(editor.isRunning());
        editor.cancel();
        background.get(0).run();
        ShadowLooper.shadowMainLooper().idle();

        assertTrue(listener.edited.isEmpty());
        assertEquals(0, listener.failures);
    }

    @Test
    public void onlyAnEditThatKeepsTheWholeFrameUprightKeepsItsGeometry() {
        assertTrue(VideoEditor.keepsGeometry(new VideoEdits.Builder().build()));
        assertTrue(VideoEditor.keepsGeometry(new VideoEdits.Builder()
                .setTimeRangeMs(1000, 2000).setOutputHeight(720).setScale(0.5f, 0.5f).build()));
        assertTrue(VideoEditor.keepsGeometry(new VideoEdits.Builder()
                .setRotationDegrees(360).build()));
        assertFalse(VideoEditor.keepsGeometry(new VideoEdits.Builder()
                .setRotationDegrees(90).build()));
        assertFalse(VideoEditor.keepsGeometry(new VideoEdits.Builder()
                .setCrop(new RectF(0, 0, 0.5f, 1)).build()));
        // A steadied frame is turned and cropped.
        assertFalse(VideoEditor.keepsGeometry(new VideoEdits.Builder()
                .setStabilized(true).build()));
    }

    @Test
    public void aDescriptionThatCannotBeCopiedLeavesTheExportAsItIs() throws IOException {
        Files.write(input.toPath(), new byte[] {1, 2, 3});
        byte[] exported = resource("androidx_h265_bframes.mp4");
        Files.write(output.toPath(), exported);

        VideoEditor.describePicture(input, output, new VideoEdits.Builder().build());

        assertArrayEquals(exported, Files.readAllBytes(output.toPath()));
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = VideoEditorTest.class.getResourceAsStream("/media/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private VideoEditor newEditor() {
        return newEditor(new VideoEdits.Builder().build());
    }

    private VideoEditor newEditor(VideoEdits edits) {
        VideoEditor editor = new VideoEditor(input, output, edits, exporter);
        editor.setOnVideoEditedListener(listener);
        return editor;
    }

    private static class FakeExporter implements VideoEditor.Exporter {
        @Nullable Composition composition;
        @Nullable String outputPath;
        @Nullable Callback callback;
        int startCount;
        int cancelCount;
        /** What the export says of its progress. */
        int progress = VideoEditor.PROGRESS_UNKNOWN;

        @Override
        public void setCallback(@NonNull Callback callback) {
            this.callback = callback;
        }

        @Override
        public void start(@NonNull Composition composition, @NonNull String outputPath) {
            this.composition = composition;
            this.outputPath = outputPath;
            startCount++;
        }

        @Override
        public void cancel() {
            cancelCount++;
        }

        @Override
        public int getProgress() {
            return progress;
        }
    }

    private static class RecordingListener implements VideoEditor.OnVideoEditedListener {
        final List<File> edited = new ArrayList<>();
        /** The codec each edited file was reported with. */
        final List<CameraView.VideoCodec> codecs = new ArrayList<>();
        int failures;
        /** Why each failure failed. */
        final List<Exception> reasons = new ArrayList<>();

        @Override
        public void onVideoEdited(@NonNull File file, @Nullable CameraView.VideoCodec codec) {
            codecs.add(codec);
            VideoEditor.OnVideoEditedListener.super.onVideoEdited(file, codec);
        }

        @Override
        public void onVideoEdited(File file) {
            edited.add(file);
        }

        @Override
        public void onFailure(@NonNull Exception exception) {
            reasons.add(exception);
            VideoEditor.OnVideoEditedListener.super.onFailure(exception);
        }

        @Override
        public void onFailure() {
            failures++;
        }
    }
}
