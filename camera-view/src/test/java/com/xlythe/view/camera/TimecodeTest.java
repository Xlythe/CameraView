package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A recording's timecode: the frames since midnight its first frame was taken at, in a QuickTime
 * timecode track written into real recordings from the corpus, read back, and laid out as ffmpeg
 * and editors read it.
 */
@RunWith(RobolectricTestRunner.class)
public class TimecodeTest {
    @Rule public final TemporaryFolder mFolder = new TemporaryFolder();

    @Test
    public void aTimeOfDayCountsInFrames() {
        // 13:45:10.500 at 30 frames a second is 13:45:10, frame 15.
        long millis = ((13 * 60 + 45) * 60 + 10) * 1000L + 500;
        long frames = TimecodeTrack.framesSinceMidnight(millis, 30);
        assertEquals(((13 * 60 + 45) * 60 + 10) * 30L + 15, frames);
        assertEquals("13:45:10:15", TimecodeTrack.format(frames, 30));
        assertEquals("00:00:00:00", TimecodeTrack.format(
                TimecodeTrack.framesSinceMidnight(0, 24), 24));
        // A day later is the same time of day.
        assertEquals(frames, TimecodeTrack.framesSinceMidnight(millis + 24L * 3600 * 1000, 30));
        assertEquals("23:59:59:23", TimecodeTrack.format(
                TimecodeTrack.framesSinceMidnight(24L * 3600 * 1000 - 1, 24), 24));
    }

    /** The time of day is the device's own, counted from its local midnight. */
    @Test
    public void theTimeOfDayIsLocal() {
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+02:00"));
            // 22:30 UTC is 00:30 the next day two hours east.
            long wall = 22 * 3600 * 1000L + 30 * 60 * 1000L;
            assertEquals(30 * 60 * 1000L, VideoFormats.millisOfDay(wall));
        } finally {
            TimeZone.setDefault(before);
        }
    }

    /**
     * The sample entry is the QuickTime layout ffmpeg reads: six reserved bytes and the data
     * reference, a reserved word, the flags, the time scale, a frame's duration and the frames
     * in a second.
     */
    @Test
    public void theSampleEntryIsLaidOutAsQuickTimeSays() {
        byte[] entry = TimecodeTrack.sampleEntry(25);
        assertEquals(34, entry.length);
        assertEquals(34, Bytes.u32(entry, 0));
        assertEquals("tmcd", Bytes.fourCc(entry, 4));
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, 0, 0, 1}, Arrays.copyOfRange(entry, 8, 16));
        assertEquals("no flags: not drop-frame", 0, Bytes.u32(entry, 20));
        assertEquals(25_000, Bytes.u32(entry, 24));
        assertEquals(1_000, Bytes.u32(entry, 28));
        assertEquals(25, entry[32]);
    }

    /**
     * A timecode written into a recording reads back, the recording's own samples stay where
     * they were, and the video track refers to the timecode track.
     */
    @Test
    public void aRecordingKeepsItsTimecodeAndItsFrames() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        List<byte[]> before = mdats(video);
        MediaTags tags = MediaTags.open(video);
        int[] size = tags.getVideoSize();
        assertNull(Mp4Container.timecode(video));

        long frames = TimecodeTrack.framesSinceMidnight(
                ((9 * 60 + 41) * 60 + 7) * 1000L + 250, 30);
        assertTrue(Mp4Container.addTimecode(video, 30, frames));

        assertArrayEquals(new long[] {30, frames}, Mp4Container.timecode(video));
        List<byte[]> after = mdats(video);
        assertEquals(2, after.size());
        assertArrayEquals(before.get(0), after.get(0));
        assertArrayEquals(TimecodeTrack.sample(frames),
                Arrays.copyOfRange(after.get(1), 8, 12));
        // The movie still reads as it did.
        assertArrayEquals(size, MediaTags.open(video).getVideoSize());

        byte[] bytes = Files.readAllBytes(video.toPath());
        IsoBoxes.Box moov = IsoBoxes.find(IsoBoxes.children(bytes, 0, bytes.length), "moov");
        assertNotNull(moov);
        List<IsoBoxes.Box> tracks = new ArrayList<>();
        for (IsoBoxes.Box child : IsoBoxes.children(bytes, moov, 0)) {
            if ("trak".equals(child.type)) {
                tracks.add(child);
            }
        }
        IsoBoxes.Box timecode = tracks.get(tracks.size() - 1);
        IsoBoxes.Box hdlr = IsoBoxes.path(bytes, timecode, "mdia", "hdlr");
        assertNotNull(hdlr);
        assertEquals("tmcd", Bytes.fourCc(bytes, (int) hdlr.data() + 8));
        IsoBoxes.Box tkhd = IsoBoxes.find(IsoBoxes.children(bytes, timecode, 0), "tkhd");
        assertNotNull(tkhd);
        long trackId = Bytes.u32(bytes, (int) tkhd.data() + 20);
        IsoBoxes.Box reference = IsoBoxes.path(bytes, tracks.get(0), "tref", "tmcd");
        assertNotNull("the video track refers to the timecode", reference);
        assertEquals(trackId, Bytes.u32(bytes, (int) reference.data()));
        IsoBoxes.Box mvhd = IsoBoxes.find(IsoBoxes.children(bytes, moov, 0), "mvhd");
        assertNotNull(mvhd);
        int next = (int) mvhd.data() + (bytes[(int) mvhd.data()] == 1 ? 108 : 96);
        assertEquals("the movie's next track number moves past it", trackId + 1,
                Bytes.u32(bytes, next));

        // A recording has one timecode.
        assertFalse(Mp4Container.addTimecode(video, 30, frames + 1));
        assertArrayEquals(new long[] {30, frames}, Mp4Container.timecode(video));
    }

    /** A recording's own frame rate, for a timecode at the camera's own, rounds to a whole one. */
    @Test
    public void aRecordingsFrameRateIsReadFromItsFrames() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        long[] times = Mp4Container.videoFrameTimesUs(video);
        assertNotNull(times);
        int rate = VideoFormats.fileFrameRate(video);
        double measured = (times.length - 1) * 1e6 / (times[times.length - 1] - times[0]);
        assertEquals(Math.round(measured), rate);
        assertTrue(rate > 0);

        long started = ((10 * 60 + 2) * 60 + 3) * 1000L;
        VideoFormats.writeTimecodeQuietly(video, 0, started);
        assertArrayEquals(new long[] {rate, TimecodeTrack.framesSinceMidnight(started, rate)},
                Mp4Container.timecode(video));
    }

    /**
     * A recording made with the timecode on carries the time of day its recorder started, written
     * once it finishes and before the view hears of it; one made with it off carries none.
     */
    @Test
    @Config(sdk = 37, shadows = {ShadowAvailableTextureView.class},
            qualifiers = "w360dp-h800dp-xxxhdpi")
    public void aFinishedRecordingIsGivenItsTimecode() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.TestCameraView cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        Camera2Module module = new Camera2Module(cameraView);
        try {
            File untimed = copy("androidx_h265_bframes.mp4");
            module.onRecorderStarted();
            module.showVideoConfirmation(untimed);
            awaitWriter();
            assertNull(Mp4Container.timecode(untimed));

            File timed = mFolder.newFile("timed.mp4");
            Files.write(timed.toPath(), corpus("androidx_h265_bframes.mp4"));
            module.setTimecodeEnabled(true);
            module.setVideoFrameRate(25);
            long before = VideoFormats.millisOfDay(System.currentTimeMillis());
            module.onRecorderStarted();
            long after = VideoFormats.millisOfDay(System.currentTimeMillis());
            module.showVideoConfirmation(timed);
            awaitWriter();
            long[] timecode = Mp4Container.timecode(timed);
            assertNotNull(timecode);
            assertEquals(25, timecode[0]);
            assertTrue(timecode[1] >= TimecodeTrack.framesSinceMidnight(before, 25));
            assertTrue(timecode[1] <= TimecodeTrack.framesSinceMidnight(after, 25));
        } finally {
            module.close();
            cameraView.release();
        }
    }

    /** Waits for the recording writer, which writes on its own thread and then posts to this one. */
    private static void awaitWriter() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        ICameraModule.afterWriter(written::countDown);
        assertTrue(written.await(5, TimeUnit.SECONDS));
        FakeCamera2.idleMainLooper();
    }

    /** A file that isn't an MP4 is left as it is. */
    @Test
    public void aFileThatIsNotAnMp4IsLeftAlone() throws IOException {
        File webm = copy("chromium_bear-av1.webm");
        byte[] before = Files.readAllBytes(webm.toPath());
        VideoFormats.writeTimecodeQuietly(webm, 30, 1000);
        assertArrayEquals(before, Files.readAllBytes(webm.toPath()));
    }

    private static byte[] corpus(String name) throws IOException {
        try (InputStream in = TimecodeTest.class.getResourceAsStream("/media/" + name)) {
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

    private File copy(String name) throws IOException {
        File file = mFolder.newFile(name);
        Files.write(file.toPath(), corpus(name));
        return file;
    }

    /** A file's top-level mdat boxes, as they are. */
    private static List<byte[]> mdats(File file) throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        List<byte[]> mdats = new ArrayList<>();
        for (IsoBoxes.Box box : IsoBoxes.children(bytes, 0, bytes.length)) {
            if ("mdat".equals(box.type)) {
                mdats.add(Arrays.copyOfRange(bytes, (int) box.offset, (int) box.end()));
            }
        }
        return mdats;
    }
}
