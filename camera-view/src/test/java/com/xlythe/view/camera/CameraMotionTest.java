package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * The camera's motion, recorded with a video as Google's Camera Motion Metadata track: each
 * sample type laid out as the spec says, readings turned into the camera's axes, and the track
 * written into real recordings from the corpus and read back through MediaTags.
 */
@RunWith(RobolectricTestRunner.class)
public class CameraMotionTest {
    @Rule public final TemporaryFolder mFolder = new TemporaryFolder();

    private static byte[] corpus(String name) throws IOException {
        try (InputStream in = CameraMotionTest.class.getResourceAsStream("/media/" + name)) {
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

    // ---------- Samples ----------

    @Test
    public void everyTypeIsLaidOutAsTheSpecSays() {
        double[][] values = {
                {0.5, -0.25, 0.125},
                {16_000_000, 33_000},
                {1.5, -2.5, 0.0625},
                {0, 9.8125, -0.5},
                {10, 20, -30},
                {47.6205, -122.3493, 158.5},
                {1_400_000_000.5, 3, 47.6205, -122.3493, 158.5, 4.5, 6.25, 1, -1, 0.5, 0.25},
                {20, -40.5, 12}};
        int[] sizes = {16, 12, 16, 16, 16, 28, 60, 16};
        for (int type = 0; type < values.length; type++) {
            byte[] sample = CameraMotionTrack.encode(type, values[type]);
            assertEquals(sizes[type], sample.length);
            // Little-endian: reserved, then the type.
            assertEquals(0, Bytes.u16le(sample, 0));
            assertEquals(type, Bytes.u16le(sample, 2));
            MediaTags.MotionSample decoded = CameraMotionTrack.decode(sample, 1234);
            assertNotNull(decoded);
            assertEquals(type, decoded.getType());
            assertEquals(1234, decoded.getTime(TimeUnit.MICROSECONDS));
            assertArrayEquals("type " + type, values[type], decoded.getValues(), 1e-9);
        }
        // A gyroscope's z, as a little-endian float after the header.
        byte[] gyro = CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_GYROSCOPE,
                new double[] {0, 0, 1});
        assertEquals(Float.floatToIntBits(1f), (int) Bytes.u32le(gyro, 12));
        // A GPS fix's type is a 32-bit integer between the time and the latitude.
        byte[] gps = CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_GPS, values[6]);
        assertEquals(3, Bytes.u32le(gps, 12));
    }

    @Test
    public void samplesThatCannotBeReadAreNotSamples() {
        assertNull(CameraMotionTrack.decode(new byte[3], 0));
        byte[] unknown = new byte[16];
        unknown[2] = 8;
        assertNull(CameraMotionTrack.decode(unknown, 0));
        byte[] shortGyro = Arrays.copyOf(CameraMotionTrack.encode(
                MediaTags.MotionSample.TYPE_GYROSCOPE, new double[] {1, 2, 3}), 10);
        assertNull(CameraMotionTrack.decode(shortGyro, 0));
        try {
            CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_GYROSCOPE, new double[2]);
            throw new AssertionError("Two values are not a gyroscope reading");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    // ---------- Axes ----------

    @Test
    public void aBackCameraTurnedAQuarterTurnsItsAxes() {
        // The usual back camera: its picture turns 90° clockwise to stand upright.
        int[][] axes = MotionRecorder.axes(90, false);
        // Turning about the device's x, which runs down that picture, is about the camera's -y.
        assertArrayEquals(new double[] {0, -1, 0},
                MotionRecorder.toCamera(axes, new float[] {1, 0, 0}), 0);
        // About the device's y, up its screen, is about the camera's -x.
        assertArrayEquals(new double[] {-1, 0, 0},
                MotionRecorder.toCamera(axes, new float[] {0, 1, 0}), 0);
        // Out of the screen is back towards the user, behind the lens.
        assertArrayEquals(new double[] {0, 0, -1},
                MotionRecorder.toCamera(axes, new float[] {0, 0, 1}), 0);
        // Upright and level, gravity reads up the device's y: up the camera's picture is -y,
        // and the reading is the opposite of gravity, so it points to the camera's -x here.
        assertArrayEquals(new double[] {-9.8, 0, 0},
                MotionRecorder.toCamera(axes, new float[] {0, 9.8f, 0}), 1e-6);
    }

    @Test
    public void everyCamerasAxesAreRightHanded() {
        for (boolean front : new boolean[] {false, true}) {
            for (int orientation = -90; orientation <= 360; orientation += 90) {
                int[][] axes = MotionRecorder.axes(orientation, front);
                int[] cross = {
                        axes[0][1] * axes[1][2] - axes[0][2] * axes[1][1],
                        axes[0][2] * axes[1][0] - axes[0][0] * axes[1][2],
                        axes[0][0] * axes[1][1] - axes[0][1] * axes[1][0]};
                assertArrayEquals(front + " " + orientation, axes[2], cross);
            }
        }
        // The front camera looks out of the screen.
        assertArrayEquals(new int[] {0, 0, 1}, MotionRecorder.axes(270, true)[2]);
        assertArrayEquals(MotionRecorder.axes(0, false)[0], MotionRecorder.axes(360, false)[0]);
    }

    // ---------- The track ----------

    @Test
    public void aRecordingKeepsItsMotionAndItsFrames() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        List<byte[]> mdats = mdats(video);
        MediaTags before = MediaTags.open(video);
        assertTrue(before.getMotionSamples().isEmpty());

        long start = 5_000_000_000L;
        List<MotionRecorder.Reading> readings = new ArrayList<>();
        // A reading from before the recording started is left out.
        readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                start - 1_000_000, new double[] {9, 9, 9}));
        for (int i = 0; i < 40; i++) {
            readings.add(new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    start + 20_000_000L + i * 5_000_000L, new double[] {i, -i, 0.5}));
        }
        // Out of order, and at the same moment as a gyroscope reading.
        readings.add(0, new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                start + 40_000_000L, new double[] {0, 9.75, 0}));
        assertTrue(MotionRecorder.write(video, readings, start, 1, 0));

        // The video's own samples are where they were, and the motion follows them.
        List<byte[]> after = mdats(video);
        assertEquals(2, after.size());
        assertArrayEquals(mdats.get(0), after.get(0));
        MediaTags tags = MediaTags.open(video);
        assertArrayEquals(before.getVideoSize(), tags.getVideoSize());
        assertEquals(before.getRotation(), tags.getRotation());

        List<MediaTags.MotionSample> samples = tags.getMotionSamples();
        assertEquals(41, samples.size());
        // The first reading came 20 ms in, which an empty edit keeps.
        assertEquals(20_000, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(MediaTags.MotionSample.TYPE_GYROSCOPE, samples.get(0).getType());
        assertArrayEquals(new double[] {0, 0, 0.5}, samples.get(0).getValues(), 0);
        for (int i = 1; i < samples.size(); i++) {
            assertTrue(samples.get(i).getTime(TimeUnit.MICROSECONDS) > samples.get(i - 1).getTime(TimeUnit.MICROSECONDS));
        }
        MediaTags.MotionSample gravity = null;
        for (MediaTags.MotionSample sample : samples) {
            if (sample.getType() == MediaTags.MotionSample.TYPE_ACCELEROMETER) {
                gravity = sample;
            }
        }
        assertNotNull(gravity);
        assertArrayEquals(new double[] {0, 9.75, 0}, gravity.getValues(), 0);
        assertEquals(40_000, gravity.getTime(TimeUnit.MICROSECONDS), 1);

        // A recording has one motion track.
        assertFalse(MotionRecorder.write(video, readings, start, 1, 0));
    }

    @Test
    public void aRecordingWhoseMoovComesFirstKeepsItsSamplesInPlace() throws IOException {
        File video = copy("chromium_staircase-pq-av1-st-2094-50-rndr.mp4");
        byte[] original = Files.readAllBytes(video.toPath());
        IsoBoxes.Box mdat = IsoBoxes.find(IsoBoxes.children(original, 0, original.length),
                "mdat");
        List<byte[]> samples = new ArrayList<>();
        long[] times = new long[3];
        for (int i = 0; i < 3; i++) {
            samples.add(CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                    new double[] {i, 0, 0}));
            times[i] = i * 10_000L;
        }
        // An exposure too, a sample of another size.
        samples.add(CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_EXPOSURE,
                new double[] {8_000_000, 10_000}));
        times = Arrays.copyOf(times, 4);
        times[3] = 30_000;
        assertTrue(Mp4Container.addCameraMotion(video, samples, times));

        byte[] written = Files.readAllBytes(video.toPath());
        assertArrayEquals(Arrays.copyOfRange(original, (int) mdat.offset, (int) mdat.end()),
                Arrays.copyOfRange(written, (int) mdat.offset, (int) mdat.end()));
        List<MediaTags.MotionSample> read = MediaTags.open(video).getMotionSamples();
        assertEquals(4, read.size());
        assertEquals(0, read.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(MediaTags.MotionSample.TYPE_EXPOSURE, read.get(3).getType());
        assertArrayEquals(new double[] {8_000_000, 10_000}, read.get(3).getValues(), 0);
        assertEquals(MediaTags.TRANSFER_PQ, MediaTags.open(video).getVideoTransfer());
    }

    @Test
    public void readingsAfterTheRecordingEndsAreLeftOut() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        long[] times = {0, 1_000, 3_600_000_000L};
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < times.length; i++) {
            samples.add(CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_GYROSCOPE,
                    new double[] {i, i, i}));
        }
        assertTrue(Mp4Container.addCameraMotion(video, samples, times));
        assertEquals(2, MediaTags.open(video).getMotionSamples().size());
        // The track is numbered after the others, and the next new track after it.
        assertNotNull(MediaTags.open(video).getVideoSize());
    }

    @Test
    public void aFileThatIsNotAMovieGetsNoMotion() throws IOException {
        File webm = copy("chromium_bear-av1.webm");
        byte[] original = Files.readAllBytes(webm.toPath());
        List<byte[]> samples = new ArrayList<>();
        samples.add(CameraMotionTrack.encode(MediaTags.MotionSample.TYPE_GYROSCOPE,
                new double[] {1, 2, 3}));
        assertFalse(Mp4Container.addCameraMotion(webm, samples, new long[] {0}));
        assertArrayEquals(original, Files.readAllBytes(webm.toPath()));
        assertTrue(MediaTags.open(webm).getMotionSamples().isEmpty());
    }

    // ---------- Timing ----------

    /** A second, as the elapsed-realtime clock counts it. */
    private static final long SECOND_NS = 1_000_000_000L;

    /**
     * Readings are timed from the first frame the recorder takes, the first the camera captured
     * once the recorder started, not from when the sensors started: an encoder starts a fifth of
     * a second or more after it is asked to record, and the readings from before its first
     * frame show motion no frame does.
     */
    @Test
    public void readingsAreTimedFromTheFirstFrameTheRecorderTakes() throws IOException {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        // The recorder starts 200 ms after the sensors, as an encoder does.
        long started = 10 * SECOND_NS + 200_000_000L;
        recorder.onRecorderStarted(started);
        long now = started + 50_000_000L;
        // A frame captured before the recorder started is not one it takes.
        recorder.onFrame(started - 10_000_000L, now, now, false);
        long first = started + 23_000_000L;
        recorder.onFrame(first, now, now, false);
        recorder.onFrame(first + 33_000_000L, now, now, false);
        assertEquals(first, recorder.getStartNs());

        List<MotionRecorder.Reading> readings = new ArrayList<>();
        // Read once the sensors started, but before the first frame: no frame shows it.
        readings.add(gyroscope(10 * SECOND_NS + 100_000_000L));
        readings.add(gyroscope(first));
        readings.add(gyroscope(first + 67_000_000L));
        File video = copy("androidx_h265_bframes.mp4");
        assertEquals(0, Mp4Container.firstVideoFrameUs(video));
        assertTrue(MotionRecorder.write(video, readings, recorder.getStartNs(), 1, 0));
        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertEquals(2, samples.size());
        assertEquals(0, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(67_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
    }

    /**
     * Where the recorder was told to stop is known, the first frame is counted back from the last
     * one captured before the stop, by how far apart the movie shows its first and last frames:
     * a recorder drops frames while its encoder starts, so the first frame captured once it
     * started is earlier than its real first.
     */
    @Test
    public void theFirstFrameIsCountedBackFromTheLast() throws IOException {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        long started = 10 * SECOND_NS + 200_000_000L;
        recorder.onRecorderStarted(started);
        long frame = 33_333_333L;
        long first = started + 10_000_000L;
        long now = 20 * SECOND_NS;
        for (int i = 0; i < 40; i++) {
            recorder.onFrame(first + i * frame, now, now, false);
        }
        long last = first + 39 * frame;
        // Told to stop between two frames: those captured later are not the recorder's.
        recorder.onRecorderStopping(last + 5_000_000L);
        recorder.onFrame(last + frame, now, now, false);
        recorder.onFrame(last + 2 * frame, now, now, false);
        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(first, anchors.firstFrameNs);
        assertEquals(last, anchors.lastFrameNs);

        // The encoder dropped its first three frames, so the movie spans the other 36.
        long spanUs = 36 * frame / 1000;
        assertEquals(last - spanUs * 1000, MotionRecorder.firstFrameNs(anchors, spanUs, -1));
        // With no span to count back by, the first frame captured once it started stands in.
        assertEquals(first, MotionRecorder.firstFrameNs(anchors, -1, -1));
        // Nor is a span longer than the recording believed.
        assertEquals(first, MotionRecorder.firstFrameNs(anchors, 20 * SECOND_NS / 1000, -1));

        // A real movie's span, from the first frame it shows to the last, B-frames reordered.
        File video = copy("androidx_h265_bframes.mp4");
        assertEquals(966_666, Mp4Container.videoSpanUs(video));
        long movieFirst = last - 966_666_000L;
        List<MotionRecorder.Reading> readings = Arrays.asList(
                gyroscope(movieFirst - 1_000_000L), gyroscope(movieFirst),
                gyroscope(movieFirst + 40_000_000L));
        assertTrue(MotionRecorder.writeQuietly(video, readings, anchors));
        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertEquals(2, samples.size());
        assertEquals(0, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(40_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        // A file with no video track has no span.
        assertEquals(-1, Mp4Container.videoSpanUs(copy("androidx_bbb_1ch_8kHz_aac_lc.m4a")));
    }

    /**
     * A recorder that ended on its own at a limit stopped taking frames before anything told it
     * to stop, so that stop is not where its last frame is, and its start stands in.
     */
    @Test
    public void aRecorderThatStoppedAtALimitIsTimedFromItsStart() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(11 * SECOND_NS);
        long now = 20 * SECOND_NS;
        recorder.onFrame(11 * SECOND_NS + 1_000_000L, now, now, false);
        recorder.onFrame(12 * SECOND_NS, now, now, false);
        recorder.onRecorderStoppedItself();
        recorder.onFrame(13 * SECOND_NS, now, now, false);
        recorder.onRecorderStopping(14 * SECOND_NS);

        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(-1, anchors.lastFrameNs);
        assertEquals(11 * SECOND_NS + 1_000_000L,
                MotionRecorder.firstFrameNs(anchors, 500_000, -1));

        // Nor is a recording that was never told to stop, and the next one starts afresh.
        recorder.start(0, false, 1, 0);
        recorder.onRecorderStarted(30 * SECOND_NS);
        recorder.onFrame(30 * SECOND_NS + 1_000_000L, now + 20 * SECOND_NS,
                now + 20 * SECOND_NS, false);
        assertEquals(-1, recorder.getAnchors(false).lastFrameNs);
        recorder.onRecorderStopping(31 * SECOND_NS);
        assertEquals(30 * SECOND_NS + 1_000_000L, recorder.getAnchors(false).lastFrameNs);
    }

    /**
     * A camera stamps its frames on the elapsed-realtime clock or on the monotonic one, which
     * stops while the device sleeps; either way the frame is put on the sensors' clock.
     */
    @Test
    public void aFrameOnTheMonotonicClockIsPutOnTheSensorsClock() {
        // The device slept for five seconds since it booted, which only one clock counts.
        long slept = 5 * SECOND_NS;
        long elapsedNow = 100 * SECOND_NS;
        long monotonicNow = elapsedNow - slept;
        long captured = elapsedNow - 30_000_000L;
        assertEquals(captured, MotionRecorder.toElapsedRealtime(captured - slept, monotonicNow,
                elapsedNow));
        assertEquals(captured, MotionRecorder.toElapsedRealtime(captured, monotonicNow,
                elapsedNow));

        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.onRecorderStarted(captured - 10_000_000L);
        recorder.onFrame(captured - slept, monotonicNow, elapsedNow, false);
        assertEquals(captured, recorder.getStartNs());
    }

    @Test
    public void withoutFramesTheRecorderStartIsTheOrigin() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        // No backend said when its recorder started: the sensors' start is all there is.
        recorder.onFrame(11 * SECOND_NS, 11 * SECOND_NS, 11 * SECOND_NS, false);
        assertEquals(10 * SECOND_NS, recorder.getStartNs());
        recorder.onRecorderStarted(12 * SECOND_NS);
        assertEquals(12 * SECOND_NS, recorder.getStartNs());
        // A new recording forgets the last one's.
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(20 * SECOND_NS);
        assertEquals(20 * SECOND_NS, recorder.getStartNs());
    }

    /**
     * Where the movie shows its first frame counts too: an edit list holds the video back when
     * the sound starts first, and a reading from then, before the first frame was captured,
     * still has a place on the movie's clock.
     */
    @Test
    public void readingsFollowWhereTheMovieShowsItsFirstFrame() throws IOException {
        long first = 50 * SECOND_NS;
        List<MotionRecorder.Reading> readings = Arrays.asList(
                gyroscope(first - 20_000_000L), gyroscope(first - 10_000_000L - 1),
                gyroscope(first), gyroscope(first + 500), gyroscope(first + 900));
        assertArrayEquals(new long[] {-1, 4_999, 15_000, 15_001, 15_002},
                MotionRecorder.timesUs(readings, first, 15_000, 1));
        assertArrayEquals(new long[] {-1, -1, 0, 1, 2},
                MotionRecorder.timesUs(readings, first, 0, 1));

        // A real movie whose sound an edit holds back: the video's edit is what counts.
        File movie = copy("androidx_sample_av1.mp4");
        assertEquals(0, Mp4Container.firstVideoFrameUs(movie));
        byte[] bytes = Files.readAllBytes(movie.toPath());
        IsoBoxes.Box moov = IsoBoxes.find(IsoBoxes.children(bytes, 0, bytes.length), "moov");
        long sound = -1;
        for (IsoBoxes.Box trak : IsoBoxes.children(bytes, moov, 0)) {
            IsoBoxes.Box hdlr = "trak".equals(trak.type)
                    ? IsoBoxes.path(bytes, trak, "mdia", "hdlr") : null;
            if (hdlr != null && "soun".equals(Bytes.fourCc(bytes, (int) hdlr.data() + 8))) {
                sound = CameraMotionTrack.emptyEditUs(bytes, trak, 1000);
            }
        }
        assertEquals(43_000, sound);
    }

    /**
     * The old camera API's module hears of frames as the preview shows them, late, and none while
     * the main thread waits on the recorder's stop: the frames captured after the last one heard
     * of, up to the stop, are counted along the movie's own frame interval.
     */
    @Test
    public void framesThePreviewNeverShowedAreCountedOnToTheStop() throws IOException {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(90, false, 1, 90);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(10 * SECOND_NS + 100_000_000L);
        long frame = 62_500_000L;
        long first = 11 * SECOND_NS;
        long now = 20 * SECOND_NS;
        // Every other frame shown, and the last two before the stop not at all.
        for (int i = 0; i < 40; i += 2) {
            recorder.onFrame(first + i * frame, now, now, true);
        }
        long lastShown = first + 38 * frame;
        long lastCaptured = lastShown + 2 * frame;
        recorder.onRecorderStopping(lastCaptured + 20_000_000L);
        // Shown once the stop returned, so captured after it.
        recorder.onFrame(lastCaptured + 4 * frame, now, now, true);
        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertTrue(anchors.framesShown);
        assertEquals(lastShown, anchors.lastFrameNs);
        assertEquals(lastCaptured, MotionRecorder.lastCapturedNs(anchors, frame / 1000));
        long spanUs = 30 * frame / 1000;
        assertEquals(lastCaptured - 30 * frame,
                MotionRecorder.firstFrameNs(anchors, spanUs, frame / 1000));
        // A frame captured just before the stop reached the recorder too late to be kept.
        MotionRecorder.Anchors late = new MotionRecorder.Anchors(first, lastShown,
                lastShown + 2 * frame + 10_000_000L, true, 10 * SECOND_NS, 1, 0, false,
                new long[0]);
        assertEquals(lastShown + frame, MotionRecorder.lastCapturedNs(late, frame / 1000));
        // Without the movie's frame interval, the last frame heard of is all there is.
        assertEquals(lastShown - 30 * frame, MotionRecorder.firstFrameNs(anchors, spanUs, -1));

        // Frames heard of as the camera captured them are every frame it captured: none is
        // counted on, however far the stop is.
        MotionRecorder.Anchors captured = new MotionRecorder.Anchors(first, lastShown,
                lastShown + 3 * frame, false, 10 * SECOND_NS, 1, 0, false, new long[0]);
        assertEquals(lastShown, MotionRecorder.lastCapturedNs(captured, frame / 1000));
        // Nor past more than half a second unheard of: the camera itself paused.
        MotionRecorder.Anchors paused = new MotionRecorder.Anchors(first, lastShown,
                lastShown + 600_000_000L, true, 10 * SECOND_NS, 1, 0, false, new long[0]);
        assertEquals(lastShown, MotionRecorder.lastCapturedNs(paused, frame / 1000));
        // The next recording forgets that this one's frames were shown.
        recorder.start(90, false, 1, 90);
        recorder.onRecorderStarted(30 * SECOND_NS);
        recorder.onFrame(30 * SECOND_NS + frame, now + 20 * SECOND_NS, now + 20 * SECOND_NS,
                false);
        recorder.onRecorderStopping(30 * SECOND_NS + 3 * frame);
        assertFalse(recorder.getAnchors(false).framesShown);

        // The movie's frame interval near its end, and its span, from a real movie's frames.
        long[] frames = Mp4Container.videoFrameTimesUs(copy("androidx_h265_bframes.mp4"));
        assertNotNull(frames);
        assertEquals(0, frames[0]);
        assertEquals(966_666, frames[frames.length - 1]);
        assertEquals(966_666, MotionRecorder.spanUs(frames));
        for (int i = 1; i < frames.length; i++) {
            assertTrue(frames[i] > frames[i - 1]);
        }
        assertEquals(33_333, MotionRecorder.endFrameIntervalUs(frames), 1);
        assertNull(Mp4Container.videoFrameTimesUs(copy("androidx_bbb_1ch_8kHz_aac_lc.m4a")));
        assertEquals(-1, MotionRecorder.spanUs(null));
        assertEquals(-1, MotionRecorder.endFrameIntervalUs(new long[] {5}));
    }

    /**
     * The track is in the axes of the picture the video stores. A recorder that stores the
     * sensor's picture tags it with the turn that stands it upright, so its readings stay in the
     * sensor's axes; one that turns the picture upright itself, as CameraX does, gets them
     * turned with it; a mirrored front picture is taken flipped back.
     */
    @Test
    public void theTrackIsInTheAxesOfTheStoredPicture() throws IOException {
        // A 90 degree back sensor, upright in portrait.
        assertEquals(0, MotionRecorder.pictureTurn(90, 90, false));
        assertEquals(90, MotionRecorder.pictureTurn(90, 0, false));
        assertEquals(0, MotionRecorder.pictureTurn(0, 0, false));
        assertEquals(270, MotionRecorder.pictureTurn(0, 90, false));
        // A 270 degree front sensor: stored as the sensor gives it and unmirrored, as the old
        // API does; mirrored across the upright picture and tagged, as Camera2 does; mirrored
        // and turned upright, as CameraX does.
        assertEquals(0, MotionRecorder.pictureTurn(270, 270, false));
        assertEquals(180, MotionRecorder.pictureTurn(270, 270, true));
        assertEquals(270, MotionRecorder.pictureTurn(270, 0, true));
        // A turn that is not a whole quarter is taken to the nearest.
        assertEquals(90, MotionRecorder.pictureTurn(95, 0, false));

        // Gravity along the 90 degree sensor's -x is along the upright picture's -y.
        assertArrayEquals(new double[] {0, -9.8, 1},
                MotionRecorder.turned(new double[] {-9.8, 0, 1}, 90), 1e-9);
        assertArrayEquals(new double[] {9.8, 0, 1},
                MotionRecorder.turned(new double[] {-9.8, 0, 1}, 180), 1e-9);
        assertArrayEquals(new double[] {1, 2, 3},
                MotionRecorder.turned(new double[] {1, 2, 3}, 360), 1e-9);

        // Written into a movie tagged with a quarter turn, the sensor's axes stay; into one the
        // recorder turned upright itself, they turn too.
        long start = 5 * SECOND_NS;
        List<MotionRecorder.Reading> readings = Collections.singletonList(
                new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_ACCELEROMETER,
                        start + 10_000_000L, new double[] {-9.8, 0, 0.5}));
        MotionRecorder.Anchors portrait = new MotionRecorder.Anchors(start, -1, -1, false,
                start, 1, 90, false, new long[0]);
        File tagged = copy("chromium_bear_rotate_90.mp4");
        assertEquals(90, MediaTags.open(tagged).getRotation());
        assertTrue(MotionRecorder.writeQuietly(tagged, readings, portrait));
        assertArrayEquals(new double[] {-9.8, 0, 0.5},
                MediaTags.open(tagged).getMotionSamples().get(0).getValues(), 1e-5);
        File turned = copy("androidx_h265_bframes.mp4");
        assertEquals(0, MediaTags.open(turned).getRotation());
        assertTrue(MotionRecorder.writeQuietly(turned, readings, portrait));
        assertArrayEquals(new double[] {0, -9.8, 0.5},
                MediaTags.open(turned).getMotionSamples().get(0).getValues(), 1e-5);

        // The recorder says whether the picture is mirrored only for a front camera.
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(90, false, 1, 90);
        assertFalse(recorder.getAnchors(true).mirrored);
        assertEquals(90, recorder.getAnchors(true).uprightTurn);
        recorder.start(270, true, 1, 270);
        assertTrue(recorder.getAnchors(true).mirrored);
        assertFalse(recorder.getAnchors(false).mirrored);
    }

    /**
     * An encoder that falls behind drops the movie's last frames, so counting back from the
     * last frame heard of before the stop starts it too late. A camera that captures unevenly
     * leaves a pattern of frame times that only the movie's real first frame fits.
     */
    @Test
    public void theMoviesFramesAreMatchedAgainstThoseHeardOf() {
        java.util.Random random = new java.util.Random(159);
        long[] heard = new long[120];
        heard[0] = 10 * SECOND_NS;
        for (int i = 1; i < heard.length; i++) {
            heard[i] = heard[i - 1] + 30_000_000L + random.nextInt(25_000_000);
        }
        // The movie kept frames 5 to 100: the encoder dropped five at the start, and the last
        // nineteen, of which the last four were captured before the stop.
        long[] movieUs = new long[96];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (heard[5 + i] - heard[5]) / 1000;
        }
        long counted = heard[104] - movieUs[movieUs.length - 1] * 1000;
        assertEquals(heard[5], MotionRecorder.matchFrames(counted, counted, heard, movieUs, 1));

        // Even frames fit every start alike, so the count stands, on its nearest frame.
        long[] even = new long[120];
        for (int i = 0; i < even.length; i++) {
            even[i] = 10 * SECOND_NS + i * 33_333_333L;
        }
        long[] evenMovieUs = new long[90];
        for (int i = 0; i < evenMovieUs.length; i++) {
            evenMovieUs[i] = (even[i] - even[0]) / 1000;
        }
        assertEquals(even[12], MotionRecorder.matchFrames(even[12] + 4_000_000L,
                even[12] + 4_000_000L, even, evenMovieUs, 1));
        // With no frame heard of, the count is all there is.
        assertEquals(counted,
                MotionRecorder.matchFrames(counted, counted, new long[0], movieUs, 1));
        // A slow-motion movie's frames are spread over more of its clock than they took.
        long[] slowUs = new long[movieUs.length];
        for (int i = 0; i < slowUs.length; i++) {
            slowUs[i] = movieUs[i] * 8;
        }
        assertEquals(heard[5], MotionRecorder.matchFrames(counted, counted, heard, slowUs, 8));
    }

    /**
     * The movie's last frame was captured before its recorder stopped, so its first can't be
     * later than where its last lands on the stop, give or take a frame or two: frames that fit
     * only a start 600 ms later, which would have the movie end after the stop, aren't taken.
     */
    @Test
    public void aMatchNeverHasTheMovieOutrunTheStop() {
        java.util.Random random = new java.util.Random(265);
        long[] heard = new long[150];
        heard[0] = 10 * SECOND_NS;
        for (int i = 1; i < heard.length; i++) {
            heard[i] = heard[i - 1] + 30_000_000L + random.nextInt(25_000_000);
        }
        long[] movieUs = new long[80];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (heard[30 + i] - heard[30]) / 1000;
        }
        long spanNs = movieUs[movieUs.length - 1] * 1000;
        long counted = heard[30] - 600_000_000L;
        // The last frame heard of before the stop, 10 ms ahead of it, put the count there.
        long stop = counted + spanNs + 10_000_000L;
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(heard[0], counted + spanNs,
                stop, false, heard[0], 1, 0, false, heard);

        long latest = MotionRecorder.latestStartNs(anchors, counted, spanNs / 1000,
                MotionRecorder.endFrameIntervalUs(movieUs));
        long matched = MotionRecorder.firstFrameNs(anchors, movieUs);

        assertNotEquals(heard[30], matched);
        assertTrue("latest " + (latest - counted) + " ns after the count",
                latest <= counted + 10_000_000L + 2 * 55_000_000L);
        assertTrue("matched " + (matched - counted) + " ns after the count",
                matched <= latest + 2_000_000L);
    }

    /**
     * Frames captured before the stop can go unheard, which leaves the last one heard of, and so
     * the count, early. The movie's start is then past the count by as much, which the stop
     * still allows.
     */
    @Test
    public void framesUnheardBeforeTheStopLeaveTheMatchItsReach() {
        java.util.Random random = new java.util.Random(294);
        long[] captured = new long[150];
        captured[0] = 10 * SECOND_NS;
        for (int i = 1; i < captured.length; i++) {
            captured[i] = captured[i - 1] + 30_000_000L + random.nextInt(25_000_000);
        }
        // The movie holds frames 10 to 113, and the stop came just after 113; the four before
        // it, 110 to 113, were never heard of.
        long[] movieUs = new long[104];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (captured[10 + i] - captured[10]) / 1000;
        }
        long[] heard = new long[captured.length - 4];
        System.arraycopy(captured, 0, heard, 0, 110);
        System.arraycopy(captured, 114, heard, 110, captured.length - 114);
        long stop = captured[113] + 1_000_000L;
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(captured[0], captured[109],
                stop, false, captured[0], 1, 0, false, heard);
        long frameNs = MotionRecorder.endFrameIntervalUs(movieUs) * 1000;
        long counted = MotionRecorder.firstFrameNs(anchors, movieUs[movieUs.length - 1],
                frameNs / 1000);
        assertTrue("the count is " + (captured[10] - counted) + " ns early, more than two"
                + " frames", captured[10] - counted > 2 * frameNs + 2_000_000L);

        assertEquals(captured[10], MotionRecorder.firstFrameNs(anchors, movieUs));
    }

    /**
     * Where the recorder ended on its own, its stop says nothing, and the count is the first
     * frame captured once it started. Its encoder drops the frames captured while it starts, so
     * the movie's first frame is matched past that by more than a frame or two.
     */
    @Test
    public void withoutAStopTheMatchReachesPastTheRecordersStart() {
        java.util.Random random = new java.util.Random(128);
        long[] heard = new long[150];
        heard[0] = 10 * SECOND_NS;
        for (int i = 1; i < heard.length; i++) {
            heard[i] = heard[i - 1] + 30_000_000L + random.nextInt(25_000_000);
        }
        // The encoder dropped the first four frames, about 170 ms of them.
        long[] movieUs = new long[120];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (heard[4 + i] - heard[4]) / 1000;
        }
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(heard[0], -1, -1, false,
                heard[0], 1, 0, false, heard);

        assertEquals(heard[4], MotionRecorder.firstFrameNs(anchors, movieUs));
    }

    /**
     * Camera2's frames on an emulator come evenly to within a fraction of a millisecond, so
     * within 2 ms a start a whole frame off lands every frame too. A movie keeps each frame's
     * capture time to the microsecond, so its real first frame still stands out, as here, where
     * the recorder kept a frame captured after it was told to stop and counting back from the
     * last frame before the stop put the start a frame early, as Camera2's did on an API 37
     * emulator.
     */
    @Test
    public void framesThatComeAlmostEvenlyStillPlaceTheFirst() {
        Random random = new Random(408);
        long[] heard = new long[130];
        heard[0] = 10 * SECOND_NS;
        for (int i = 1; i < heard.length; i++) {
            heard[i] = heard[i - 1] + 33_600_000L + random.nextInt(400_000) - 200_000;
        }
        // The movie holds frames 3 to 120, and the stop came between frames 119 and 120.
        long[] movieUs = new long[118];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (heard[3 + i] - heard[3]) / 1000;
        }
        long counted = heard[119] - movieUs[movieUs.length - 1] * 1000;
        assertEquals("counted a frame early", heard[2], counted, 1_000_000);

        assertEquals(heard[3],
                MotionRecorder.matchFrames(counted, counted + SECOND_NS, heard, movieUs, 1));
    }

    /**
     * Camera2's recorder on API 28 stamps the movie's first frame some milliseconds from when it
     * was captured, while it keeps the rest to their capture times. Measured from the first
     * frame, no start lands the rest, and the start that lands the most by chance was up to a
     * second off. The start the rest put the movie's clock at still stands out, and it is where
     * the motion is timed from.
     */
    @Test
    public void aFirstFrameStampedOffItsCaptureLeavesTheStartWhereTheRestPutIt() {
        Random random = new Random(409);
        long[] heard = new long[130];
        heard[0] = 10 * SECOND_NS;
        for (int i = 1; i < heard.length; i++) {
            heard[i] = heard[i - 1] + 30_000_000L + random.nextInt(10_000_000);
        }
        // The movie holds frames 2 to 101. Its clock starts 15.7 ms before frame 2 was captured,
        // where it shows frame 2.
        long origin = heard[2] - 15_700_000L;
        long[] movieUs = new long[100];
        for (int i = 1; i < movieUs.length; i++) {
            movieUs[i] = (heard[2 + i] - origin) / 1000;
        }

        long counted = origin + 2_000_000L;
        assertEquals(origin,
                MotionRecorder.matchFrames(counted, counted + SECOND_NS, heard, movieUs, 1),
                1_000);
    }

    /**
     * The old camera API's recorder kept a frame captured 47 ms after it was told to stop, so
     * counting back from the last frame the preview showed before the stop put the start a frame
     * early, in every run on an API 37 emulator. Its frames are heard as the preview shows them,
     * with gaps where it skipped some, and the movie's still stand out among them.
     */
    @Test
    public void framesThePreviewShowedPlaceTheFirstToo() {
        Random random = new Random(410);
        long frame = 117_000_000L;
        long[] captured = new long[45];
        for (int i = 0; i < captured.length; i++) {
            captured[i] = 10 * SECOND_NS + i * frame + random.nextInt(4_000_000) - 2_000_000;
        }
        // The preview skipped every seventh frame.
        List<Long> shown = new ArrayList<>();
        for (int i = 0; i < captured.length; i++) {
            if (i % 7 != 5) {
                shown.add(captured[i]);
            }
        }
        long[] heard = new long[shown.size()];
        for (int i = 0; i < heard.length; i++) {
            heard[i] = shown.get(i);
        }
        // The movie holds frames 3 to 40, the last captured 47 ms after the stop.
        long stop = captured[40] - 47_000_000L;
        long[] movieUs = new long[38];
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (captured[3 + i] - captured[3]) / 1000;
        }
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(captured[1], captured[39],
                stop, true /* frames as shown */, 9 * SECOND_NS, 1, 0, false, heard);
        long counted = MotionRecorder.firstFrameNs(anchors,
                MotionRecorder.spanUs(movieUs), MotionRecorder.endFrameIntervalUs(movieUs));
        assertEquals("counted a frame early", captured[2], counted, 10_000_000);

        assertEquals(captured[3], MotionRecorder.firstFrameNs(anchors, movieUs));
    }

    /** A dropped frame or two near the end leaves the movie's frame interval as it is. */
    @Test
    public void aDroppedFrameLeavesTheFrameIntervalAsItIs() {
        long[] frames = new long[30];
        for (int i = 1; i < frames.length; i++) {
            // Frames 20 and 25 were dropped, so two intervals are twice as long.
            frames[i] = frames[i - 1] + (i == 21 || i == 26 ? 66_666 : 33_333);
        }
        assertEquals(33_333, MotionRecorder.endFrameIntervalUs(frames));
        assertEquals(0, MotionRecorder.spanUs(new long[] {7}));
    }

    /**
     * A slow-motion movie shows each moment for longer than it took, by its capture rate over the
     * rate it plays at: the readings are spread out by as much, so they stay with their frames,
     * and the movie's span counts back over that much less capture.
     */
    @Test
    public void aSlowMotionMovieSpreadsItsReadingsOut() throws IOException {
        long first = 50 * SECOND_NS;
        List<MotionRecorder.Reading> readings = Arrays.asList(
                gyroscope(first - 1_000_000L), gyroscope(first), gyroscope(first + 1_000_000L),
                gyroscope(first + 250_000_000L));
        // 240 frames a second played at 30: eight times as long.
        assertArrayEquals(new long[] {-1, 0, 8_000, 2_000_000},
                MotionRecorder.timesUs(readings, first, 0, 8));

        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(90, false, 8, 90);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(10 * SECOND_NS);
        long frame = 4_166_667L;
        long now = 20 * SECOND_NS;
        for (int i = 0; i <= 240; i++) {
            recorder.onFrame(11 * SECOND_NS + i * frame, now, now, false);
        }
        long last = 11 * SECOND_NS + 240 * frame;
        recorder.onRecorderStopping(last + 1_000_000L);
        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(8, anchors.timeScale, 0);
        // The movie shows the second of capture over eight.
        assertEquals(last - SECOND_NS,
                MotionRecorder.firstFrameNs(anchors, 8 * SECOND_NS / 1000, 33_333));

        // Written into a real movie, readings a millisecond of capture apart are eight apart.
        File video = copy("androidx_h265_bframes.mp4");
        assertTrue(MotionRecorder.write(video, readings, first, 8, 0));
        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        // The first was read before the movie starts, and the last, two seconds in, after it
        // ends.
        assertEquals(2, samples.size());
        assertEquals(0, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(8_000, samples.get(1).getTime(TimeUnit.MICROSECONDS));
        // Its values are as the sensor read them.
        assertArrayEquals(new double[] {0.1, 0.2, 0.3}, samples.get(1).getValues(), 1e-6);
    }

    private static MotionRecorder.Reading gyroscope(long timeNs) {
        return new MotionRecorder.Reading(MediaTags.MotionSample.TYPE_GYROSCOPE, timeNs,
                new double[] {0.1, 0.2, 0.3});
    }

    // ---------- Pauses ----------

    /** How much of each pause MediaRecorder keeps in its file. */
    private static final long KEPT_NS = ICameraModule.MEDIA_RECORDER_PAUSE_KEPT_NS;

    /**
     * A paused recorder keeps no frame captured during the pause, and stamps those after it
     * earlier by the pause, less what it keeps: the readings follow, left out while paused and
     * moved back after, with their values as they were.
     */
    @Test
    public void readingsFromAPauseAreLeftOutAndThoseAfterItMovedBack() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(10 * SECOND_NS);
        recorder.onRecorderPaused(12 * SECOND_NS);
        // Paused already, and then not paused: neither moves the pause.
        recorder.onRecorderPaused(13 * SECOND_NS);
        recorder.onRecorderResumed(14 * SECOND_NS, KEPT_NS);
        recorder.onRecorderResumed(15 * SECOND_NS, 0);
        long[] read = {11 * SECOND_NS, 12 * SECOND_NS - 1, 12 * SECOND_NS, 13 * SECOND_NS,
                14 * SECOND_NS - 1, 14 * SECOND_NS, 16 * SECOND_NS};
        for (int i = 0; i < read.length; i++) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, read[i], new float[] {i, 0, 0});
        }

        List<MotionRecorder.Reading> readings = recorder.takeReadings();

        long leftOut = 2 * SECOND_NS - KEPT_NS;
        assertEquals(4, readings.size());
        assertEquals(11 * SECOND_NS, readings.get(0).timeNs);
        assertEquals(12 * SECOND_NS - 1, readings.get(1).timeNs);
        assertEquals(14 * SECOND_NS - leftOut, readings.get(2).timeNs);
        assertEquals(16 * SECOND_NS - leftOut, readings.get(3).timeNs);
        assertArrayEquals("each keeps what it read", new double[] {5, 0, 0},
                readings.get(2).values, 0);
        assertArrayEquals(new double[] {6, 0, 0}, readings.get(3).values, 0);
        // A recorder that leaves all of a pause out moves what follows back by all of it, and a
        // second pause adds to the first.
        List<MotionRecorder.Pause> pauses = Arrays.asList(
                new MotionRecorder.Pause(12 * SECOND_NS, 14 * SECOND_NS, 0),
                new MotionRecorder.Pause(15 * SECOND_NS, 18 * SECOND_NS, KEPT_NS));
        assertEquals(12 * SECOND_NS, MotionRecorder.recordedNs(pauses, 14 * SECOND_NS));
        assertEquals(MotionRecorder.PAUSED, MotionRecorder.recordedNs(pauses, 17 * SECOND_NS));
        assertEquals(19 * SECOND_NS - 5 * SECOND_NS + KEPT_NS,
                MotionRecorder.recordedNs(pauses, 19 * SECOND_NS));
    }

    /**
     * Paused and resumed in the middle, a recording's motion lines up with its frames on both
     * sides of the pause: the frames heard of during it are left out, the first frame is
     * counted back from the last over the movie's span on the recording's own clock, and a
     * reading lands where the movie shows the frame captured with it.
     */
    @Test
    public void aPausedRecordingsMotionLinesUpWithItsFramesOnBothSides() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        long[] movieUs = Mp4Container.videoFrameTimesUs(video);
        assertNotNull(movieUs);
        assertEquals(30, movieUs.length);
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(19 * SECOND_NS);
        recorder.onRecorderStarted(20 * SECOND_NS);
        long now = 40 * SECOND_NS;
        long first = 20 * SECOND_NS + 50_000_000L;
        // The movie shows frames 0 to 14 before the pause, captured as it shows them.
        long[] captured = new long[movieUs.length];
        for (int i = 0; i <= 14; i++) {
            captured[i] = first + (movieUs[i] - movieUs[0]) * 1000;
            recorder.onFrame(captured[i], now, now, false);
        }
        // Paused a moment after frame 14 for two seconds, through which the camera keeps on.
        long paused = captured[14] + 1_000_000L;
        long resumed = paused + 2 * SECOND_NS;
        recorder.onRecorderPaused(paused);
        for (long frame = captured[14] + 33_333_333L; frame < resumed; frame += 33_333_333L) {
            recorder.onFrame(frame, now, now, false);
        }
        recorder.onRecorderResumed(resumed, KEPT_NS);
        // MediaRecorder moves the frames after the pause back by the pause less what it keeps.
        long leftOut = resumed - paused - KEPT_NS;
        for (int i = 15; i < movieUs.length; i++) {
            captured[i] = first + (movieUs[i] - movieUs[0]) * 1000 + leftOut;
            assertTrue(captured[i] >= resumed);
            recorder.onFrame(captured[i], now, now, false);
        }
        recorder.onRecorderStopping(captured[29] + 5_000_000L);
        recorder.onFrame(captured[29] + 33_333_333L, now, now, false);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[3], new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, paused + SECOND_NS, new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[20], new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[25] + 10_000_000L,
                new float[3]);

        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        // The movie's thirty, and the one after the stop, but none from the pause.
        assertEquals(31, anchors.frames.length);
        assertEquals(captured[29] - leftOut, anchors.lastFrameNs);
        assertTrue(MotionRecorder.writeQuietly(video, recorder.takeReadings(), anchors));

        assertEquals(0, Mp4Container.firstVideoFrameUs(video));
        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertEquals("the reading from the pause is left out", 3, samples.size());
        assertEquals(movieUs[3] - movieUs[0], samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(movieUs[20] - movieUs[0], samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(movieUs[25] - movieUs[0] + 10_000,
                samples.get(2).getTime(TimeUnit.MICROSECONDS));
    }

    /**
     * A recorder times the frames after a pause by its own clock, a few milliseconds from the one
     * the pause was noted on, so only the frames before the first pause are matched: matched with
     * the rest, a long, even stretch after the pause fits a start some frames off better than the
     * stretch before it fits the right one, as a CameraX recording on an emulator did.
     */
    @Test
    public void onlyTheFramesBeforeAPauseAreMatched() {
        long frame = 33_575_000L;
        long first = 10 * SECOND_NS;
        // A camera starting up leaves one long interval, and then captures evenly.
        long[] before = new long[30];
        before[0] = first;
        for (int i = 1; i < before.length; i++) {
            before[i] = first + 50_000_000L + (i - 1) * frame;
        }
        long paused = before[before.length - 1] + 1_000_000L;
        // The recorder left out two seconds; the pause noted here is 17 ms longer, as a recorder
        // reading its own clock on a busy thread can make it.
        long leftOut = 2 * SECOND_NS;
        long noted = leftOut + 2 * frame - 50_000_000L;
        long[] after = new long[90];
        for (int i = 0; i < after.length; i++) {
            after[i] = paused + leftOut + 5_000_000L + i * frame;
        }
        long[] heard = new long[before.length + after.length];
        long[] movieUs = new long[heard.length];
        for (int i = 0; i < before.length; i++) {
            heard[i] = before[i];
            movieUs[i] = (before[i] - first) / 1000;
        }
        for (int i = 0; i < after.length; i++) {
            heard[before.length + i] = after[i] - noted;
            movieUs[before.length + i] = (after[i] - leftOut - first) / 1000;
        }
        long counted = heard[heard.length - 1] - movieUs[movieUs.length - 1] * 1000;

        assertEquals("every frame matched, the stretch after the pause picks a later start",
                first + 50_000_000L,
                MotionRecorder.matchFrames(counted, counted + SECOND_NS, heard, movieUs, 1));
        assertEquals(first, MotionRecorder.matchFrames(counted, counted + SECOND_NS, heard,
                MotionRecorder.framesBeforePause(movieUs, counted, paused, 1), 1));
        // Without a pause, every frame is matched.
        assertTrue(movieUs == MotionRecorder.framesBeforePause(movieUs, counted, Long.MAX_VALUE,
                1));
    }

    /**
     * Stopped while paused, the recorder's last frame is the last before the pause, and its stop
     * stands where the pause began; nothing read after that is kept.
     */
    @Test
    public void aRecordingStoppedWhilePausedEndsWhereThePauseBegan() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(10 * SECOND_NS);
        long now = 20 * SECOND_NS;
        long frame = 33_333_333L;
        for (int i = 0; i < 30; i++) {
            recorder.onFrame(11 * SECOND_NS + i * frame, now, now, false);
        }
        long last = 11 * SECOND_NS + 29 * frame;
        recorder.onRecorderPaused(last + 2_000_000L);
        for (int i = 30; i < 60; i++) {
            recorder.onFrame(11 * SECOND_NS + i * frame, now, now, false);
        }
        recorder.onRecorderStopping(13 * SECOND_NS);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, last, new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, last + 3_000_000L, new float[3]);

        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(last, anchors.lastFrameNs);
        assertEquals(last + 2_000_000L, anchors.stopNs);
        assertEquals(11 * SECOND_NS, anchors.firstFrameNs);
        assertEquals(30, anchors.frames.length);
        List<MotionRecorder.Reading> readings = recorder.takeReadings();
        assertEquals(1, readings.size());
        assertEquals(last, readings.get(0).timeNs);
    }

    /**
     * A recorder told to pause before it started starts paused: what is captured from its start
     * to the resume is left out, and its first frame is the first after the resume. A new
     * recording starts unpaused.
     */
    @Test
    public void aRecorderPausedBeforeItStartedStartsPaused() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderPaused(10 * SECOND_NS + 100_000_000L);
        recorder.onRecorderStarted(11 * SECOND_NS);
        long now = 20 * SECOND_NS;
        recorder.onFrame(11 * SECOND_NS + 10_000_000L, now, now, false);
        recorder.onRecorderResumed(12 * SECOND_NS, 0);
        recorder.onFrame(12 * SECOND_NS + 20_000_000L, now, now, false);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 11 * SECOND_NS + 500_000_000L,
                new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 12 * SECOND_NS + 30_000_000L,
                new float[3]);

        assertEquals("the first frame is the first after the pause, on the recording's clock",
                11 * SECOND_NS + 20_000_000L, recorder.getAnchors(false).firstFrameNs);
        List<MotionRecorder.Reading> readings = recorder.takeReadings();
        assertEquals(1, readings.size());
        assertEquals(11 * SECOND_NS + 30_000_000L, readings.get(0).timeNs);

        recorder.start(0, false, 1, 0);
        recorder.onRecorderStarted(30 * SECOND_NS);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 31 * SECOND_NS, new float[3]);
        List<MotionRecorder.Reading> next = recorder.takeReadings();
        assertEquals(1, next.size());
        assertEquals(31 * SECOND_NS, next.get(0).timeNs);
    }

    /**
     * A recorder that says only later that it started can take frames captured before it said
     * so, as CameraX's does while the main thread is busy. Frames are heard of from when it was
     * asked to start, so the movie's first frame is among them and is matched, while the first
     * frame that stands in is still the first captured once it said so.
     */
    @Test
    public void aFirstFrameCapturedBeforeTheRecorderSaidItStartedIsMatched() throws IOException {
        File video = copy("androidx_h265_bframes.mp4");
        long[] movieUs = Mp4Container.videoFrameTimesUs(video);
        assertNotNull(movieUs);
        assertEquals(30, movieUs.length);
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(19 * SECOND_NS);
        long asked = 20 * SECOND_NS;
        long now = 40 * SECOND_NS;
        recorder.onRecorderStarting(asked);
        // Captured before the ask, and so never the recorder's.
        recorder.onFrame(asked - 10_000_000L, now, now, false);
        // Captured after it, before the encoder started.
        long preview = asked + 10_000_000L;
        recorder.onFrame(preview, now, now, false);
        long[] captured = new long[movieUs.length];
        for (int i = 0; i < captured.length; i++) {
            captured[i] = asked + 60_000_000L + (movieUs[i] - movieUs[0]) * 1000;
        }
        // The recorder says it started only after the movie's fourth frame.
        for (int i = 0; i <= 3; i++) {
            recorder.onFrame(captured[i], now, now, false);
        }
        recorder.onRecorderStarted(captured[3] + 5_000_000L);
        for (int i = 4; i < captured.length; i++) {
            recorder.onFrame(captured[i], now, now, false);
        }
        recorder.onRecorderStopping(captured[29] + 5_000_000L);
        recorder.onFrame(captured[29] + 33_333_333L, now, now, false);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[0], new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[2] + 10_000_000L,
                new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, captured[20], new float[3]);

        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(captured[4], anchors.firstFrameNs);
        assertEquals(captured[29], anchors.lastFrameNs);
        // Every frame since the ask, the one after the stop among them.
        assertEquals(32, anchors.frames.length);
        assertEquals(preview, anchors.frames[0]);
        assertEquals(captured[0], anchors.frames[1]);
        assertTrue(MotionRecorder.writeQuietly(video, recorder.takeReadings(), anchors));

        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertEquals(3, samples.size());
        assertEquals(0, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        assertEquals(movieUs[2] - movieUs[0] + 10_000,
                samples.get(1).getTime(TimeUnit.MICROSECONDS));
        assertEquals(movieUs[20] - movieUs[0], samples.get(2).getTime(TimeUnit.MICROSECONDS));

        // A recorder that says it started as it starts keeps no frame from before then.
        recorder.start(0, false, 1, 0);
        recorder.onRecorderStarted(50 * SECOND_NS);
        recorder.onFrame(50 * SECOND_NS - 10_000_000L, now + 20 * SECOND_NS,
                now + 20 * SECOND_NS, false);
        assertEquals(0, recorder.getAnchors(false).frames.length);
    }

    /**
     * Frames that come unevenly, as an emulator's do, fit only the movie's real first frame, so
     * a recorder that said it started a few frames late is still matched to it once those frames
     * are heard of, though the count is a few milliseconds out.
     */
    @Test
    public void unevenFramesFromBeforeTheRecorderSaidItStartedPlaceItsFirst() {
        java.util.Random random = new java.util.Random(405);
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(9 * SECOND_NS);
        long asked = 10 * SECOND_NS;
        long now = 30 * SECOND_NS;
        recorder.onRecorderStarting(asked);
        long[] captured = new long[150];
        captured[0] = asked + 15_000_000L;
        for (int i = 1; i < captured.length; i++) {
            captured[i] = captured[i - 1] + 30_000_000L + random.nextInt(25_000_000);
        }
        // The movie starts at the third frame captured since the ask, and the recorder says it
        // started at the tenth, a quarter of a second late.
        int first = 2;
        long[] movieUs = new long[140];
        int last = first + movieUs.length - 1;
        for (int i = 0; i < captured.length; i++) {
            if (i == 9) {
                recorder.onRecorderStarted(captured[9] - 1_000_000L);
            }
            recorder.onFrame(captured[i], now, now, false);
            if (i == last) {
                recorder.onRecorderStopping(captured[last] + 1_000_000L);
            }
        }
        for (int i = 0; i < movieUs.length; i++) {
            movieUs[i] = (captured[first + i] - captured[first]) / 1000;
        }
        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertEquals(captured[9], anchors.firstFrameNs);
        assertEquals(captured[last], anchors.lastFrameNs);
        assertEquals(captured.length, anchors.frames.length);

        long spanUs = MotionRecorder.spanUs(movieUs);
        long counted = MotionRecorder.firstFrameNs(anchors, spanUs, -1) + 8_000_000L;
        assertEquals(captured[first],
                MotionRecorder.matchFrames(counted, counted + SECOND_NS, anchors.frames,
                        movieUs, 1));
    }

    /**
     * A recorder asked to start that is paused by the time it says it started keeps no frame
     * from before then: it starts paused, and its first frame is the first after the resume.
     */
    @Test
    public void aRecorderAskedToStartThatStartsPausedKeepsNoEarlierFrame() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        long now = 20 * SECOND_NS;
        recorder.onRecorderStarting(10 * SECOND_NS + 50_000_000L);
        recorder.onFrame(10 * SECOND_NS + 60_000_000L, now, now, false);
        recorder.onRecorderPaused(10 * SECOND_NS + 100_000_000L);
        recorder.onFrame(10 * SECOND_NS + 130_000_000L, now, now, false);
        recorder.onRecorderStarted(11 * SECOND_NS);
        recorder.onFrame(11 * SECOND_NS + 10_000_000L, now, now, false);
        recorder.onRecorderResumed(12 * SECOND_NS, 0);
        recorder.onFrame(12 * SECOND_NS + 20_000_000L, now, now, false);

        MotionRecorder.Anchors anchors = recorder.getAnchors(false);
        assertArrayEquals(new long[] {11 * SECOND_NS + 20_000_000L}, anchors.frames);
        assertEquals(11 * SECOND_NS + 20_000_000L, anchors.firstFrameNs);
    }

    /**
     * A recorder that pauses on its own thread, as CameraX's does, leaves out of a pause the time
     * between when it handled the pause and when it handled the resume. Here it handled the pause
     * 90 ms late and the resume 5 ms late, so it left out 85 ms less than was noted, as CameraX
     * did on an API 28 emulator. The readings after the pause still land where the movie shows
     * the frames captured with them, placed by where the movie's frames land among those heard
     * of; those before it are as they were.
     */
    @Test
    public void aRecorderThatPausesLateHasItsReadingsPlacedByItsFrames() {
        Recorded recorded = recordAPause(90_000_000L, 5_000_000L, true /* frames while paused */);
        assertEquals(1, recorded.anchors.pausesNs.length);

        List<MotionRecorder.Reading> placed = MotionRecorder.alongThePauses(recorded.readings,
                recorded.anchors, recorded.movieUs, recorded.first);

        recorded.assertLandOnTheirFrames(placed);
        // As noted, each reading after the pause sits 85 ms early.
        List<MotionRecorder.Reading> noted = recorded.readings;
        assertEquals(recorded.movieNs(recorded.after) - 85_000_000L,
                noted.get(1).timeNs - recorded.first, 2_000);
        // The lens's shifts measured with the same frames move with them.
        List<MotionRecorder.LensShift> shifts = new ArrayList<>();
        for (MotionRecorder.Reading reading : noted) {
            shifts.add(new MotionRecorder.LensShift(reading.timeNs, 1, 2, 4000, 3000));
        }
        List<MotionRecorder.LensShift> placedShifts = MotionRecorder.lensShiftsAlongThePauses(
                shifts, recorded.anchors, recorded.movieUs, recorded.first);
        assertEquals(placed.size(), placedShifts.size());
        for (int i = 0; i < placed.size(); i++) {
            assertEquals(placed.get(i).timeNs, placedShifts.get(i).timeNs);
        }
    }

    /**
     * Handed no frame while it was paused, the recorder leaves none of the pause out, and its
     * frames after it follow those before it by all of the pause, as a CameraX recording did on
     * an emulator whose camera stopped for two seconds. The readings follow the frames.
     */
    @Test
    public void aPauseTheRecorderKeptMovesItsReadingsBackOut() {
        Recorded recorded = recordAPause(1_000_000L, 2_000_000L, false /* no frames */);

        List<MotionRecorder.Reading> placed = MotionRecorder.alongThePauses(recorded.readings,
                recorded.anchors, recorded.movieUs, recorded.first);

        recorded.assertLandOnTheirFrames(placed);
    }

    /**
     * Frames that come evenly fit the movie at every whole frame alike, so where the recorder
     * left a pause out can't be told from them, and the readings stay as the pause was noted.
     */
    @Test
    public void evenFramesLeaveThePauseAsNoted() {
        long frame = 33_333_333L;
        long first = 10 * SECOND_NS;
        long[] heard = new long[120];
        long[] movieUs = new long[120];
        long paused = first + 60 * frame - frame / 2;
        for (int i = 0; i < heard.length; i++) {
            heard[i] = first + i * frame;
            // The recorder left out 85 ms less than was noted.
            movieUs[i] = (i < 60 ? i * frame : i * frame + 85_000_000L) / 1000;
        }
        assertEquals(Long.MIN_VALUE, MotionRecorder.pauseShiftNs(heard, movieUs, first, paused,
                Long.MAX_VALUE, 2 * SECOND_NS, 1));
        List<MotionRecorder.Reading> readings = Arrays.asList(gyroscope(first + frame),
                gyroscope(first + 70 * frame));
        MotionRecorder.Anchors anchors = new MotionRecorder.Anchors(first, heard[119], -1, false,
                first, 1, 0, false, heard, 0, paused, new long[] {paused},
                new long[] {2 * SECOND_NS});

        List<MotionRecorder.Reading> placed =
                MotionRecorder.alongThePauses(readings, anchors, movieUs, first);
        assertEquals(2, placed.size());
        assertEquals(first + frame, placed.get(0).timeNs);
        assertEquals(first + 70 * frame, placed.get(1).timeNs);
    }

    /**
     * A recorder that pauses when it is told to, as MediaRecorder does, has its pauses left out
     * as they were noted, whatever its frames say.
     */
    @Test
    public void aRecorderThatPausesWhenToldHasItsPausesAsNoted() {
        Recorded recorded = recordAPause(90_000_000L, 5_000_000L, true /* frames while paused */,
                false /* pauses on its own */);
        assertEquals(0, recorded.anchors.pausesNs.length);

        assertTrue(recorded.readings == MotionRecorder.alongThePauses(recorded.readings,
                recorded.anchors, recorded.movieUs, recorded.first));
    }

    /** A recording with one pause, as {@link #recordAPause} makes it. */
    private static final class Recorded {
        /** When the movie's first frame was captured. */
        long first;
        /** Where the movie shows each frame, from its first. */
        long[] movieUs;
        /** When each frame the movie shows was captured. */
        long[] shownNs;
        /** The index in {@link #shownNs} of a frame shown after the pause. */
        int after;
        /** The readings, read at the capture of a frame before the pause and two after it. */
        List<MotionRecorder.Reading> readings;
        /** What the recorder said about the recording. */
        MotionRecorder.Anchors anchors;
        /** Which of {@link #shownNs} each reading was read at. */
        int[] readAt;

        /** Where the movie shows the frame at an index of {@link #shownNs}, in nanoseconds. */
        long movieNs(int index) {
            return movieUs[index] * 1000;
        }

        /** Fails unless each reading lands where the movie shows the frame it was read at. */
        void assertLandOnTheirFrames(@NonNull List<MotionRecorder.Reading> placed) {
            assertEquals(readAt.length, placed.size());
            for (int i = 0; i < readAt.length; i++) {
                assertEquals("reading " + i, movieNs(readAt[i]), placed.get(i).timeNs - first,
                        2_000);
            }
        }
    }

    private static Recorded recordAPause(long pauseLateNs, long resumeLateNs,
            boolean framesWhilePaused) {
        return recordAPause(pauseLateNs, resumeLateNs, framesWhilePaused, true);
    }

    /**
     * Records with one two-second pause, at frames that come unevenly, as an emulator's do. The
     * recorder handles the pause and the resume late by the given amounts, and leaves out of the
     * pause what passed between them, unless no frame came while it was paused, when it leaves
     * none of it out. A reading is read at the capture of a frame before the pause and of two
     * after it.
     *
     * @param framesWhilePaused whether the camera keeps on capturing through the pause
     * @param onItsOwn whether the recorder pauses on its own thread, and so says only later that
     *     it started
     */
    private static Recorded recordAPause(long pauseLateNs, long resumeLateNs,
            boolean framesWhilePaused, boolean onItsOwn) {
        Random random = new Random(411);
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(0, false, 1, 0);
        recorder.setStartNs(9 * SECOND_NS);
        long now = 60 * SECOND_NS;
        long asked = 10 * SECOND_NS;
        if (onItsOwn) {
            recorder.onRecorderStarting(asked);
        }
        recorder.onRecorderStarted(asked);
        long paused = asked + 2 * SECOND_NS;
        long resumed = paused + 2 * SECOND_NS;
        List<Long> captured = new ArrayList<>();
        for (long next = asked + 10_000_000L; captured.size() < 160;
                next += 30_000_000L + random.nextInt(25_000_000)) {
            if (framesWhilePaused || next < paused || next >= resumed) {
                captured.add(next);
            }
        }
        long stopped = captured.get(captured.size() - 1) - 1_000_000L;
        // The recorder keeps the frames from before it handled the pause and from after it
        // handled the resume, and leaves out the time between, if any frame came between.
        long leftOut = framesWhilePaused ? resumed + resumeLateNs - paused - pauseLateNs : 0;
        Recorded recorded = new Recorded();
        recorded.first = captured.get(0);
        List<Long> shown = new ArrayList<>();
        List<Long> movieUs = new ArrayList<>();
        boolean pausedYet = false;
        boolean resumedYet = false;
        boolean stoppedYet = false;
        for (long frame : captured) {
            if (!pausedYet && frame >= paused) {
                recorder.onRecorderPaused(paused);
                pausedYet = true;
            }
            if (!resumedYet && frame >= resumed) {
                recorder.onRecorderResumed(resumed, 0);
                resumedYet = true;
            }
            if (!stoppedYet && frame > stopped) {
                recorder.onRecorderStopping(stopped);
                stoppedYet = true;
            }
            recorder.onFrame(frame, now, now, false);
            boolean kept = frame < paused + pauseLateNs || frame >= resumed + resumeLateNs;
            if (kept && frame <= stopped) {
                shown.add(frame);
                movieUs.add((frame - recorded.first - (frame >= resumed ? leftOut : 0)) / 1000);
            }
        }
        recorded.shownNs = new long[shown.size()];
        recorded.movieUs = new long[movieUs.size()];
        for (int i = 0; i < shown.size(); i++) {
            recorded.shownNs[i] = shown.get(i);
            recorded.movieUs[i] = movieUs.get(i);
        }
        int firstAfter = 0;
        while (recorded.shownNs[firstAfter] < resumed) {
            firstAfter++;
        }
        recorded.after = firstAfter + 5;
        recorded.readAt = new int[] {10, recorded.after, firstAfter + 30};
        for (int index : recorded.readAt) {
            recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, recorded.shownNs[index],
                    new float[3]);
        }
        recorded.anchors = recorder.getAnchors(false);
        recorded.readings = recorder.takeReadings();
        return recorded;
    }

    /**
     * A time-lapse that pauses leaves the pause out of the time it took, and only then shows that
     * time at its speed: its frames after the pause follow on from those before.
     */
    @Test
    public void aTimeLapseLeavesThePauseOutBeforeItsSpeed() {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        // Ten times as fast.
        recorder.start(0, false, 0.1, 0);
        recorder.setStartNs(10 * SECOND_NS);
        recorder.onRecorderStarted(10 * SECOND_NS);
        recorder.onRecorderPaused(12 * SECOND_NS);
        recorder.onRecorderResumed(15 * SECOND_NS, 0);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 11 * SECOND_NS, new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 13 * SECOND_NS, new float[3]);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 16 * SECOND_NS, new float[3]);

        List<MotionRecorder.Reading> readings = recorder.takeReadings();

        assertArrayEquals(new long[] {100_000, 300_000},
                MotionRecorder.timesUs(readings, 10 * SECOND_NS, 0, 0.1));
    }

    // ---------- Recording ----------

    @Test
    public void theSensorsAreReadOnlyWhileRecording() throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_GYROSCOPE));
        shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER));
        MotionRecorder recorder = new MotionRecorder(context);

        recorder.start(90, false, 1, 90);
        assertTrue(recorder.isRecording());
        assertTrue(shadowOf(sensors).hasListener(recorder));
        recorder.setStartNs(1_000_000_000L);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, 1_010_000_000L,
                new float[] {1, 0, 0});
        recorder.record(MediaTags.MotionSample.TYPE_ACCELEROMETER, 1_020_000_000L,
                new float[] {0, 9.8f, 0});

        File video = copy("androidx_h265_bframes.mp4");
        List<MotionRecorder.Reading> readings = recorder.takeReadings();
        assertFalse(recorder.isRecording());
        assertEquals(1_000_000_000L, recorder.getStartNs());
        assertTrue(MotionRecorder.writeQuietly(video, readings, recorder.getStartNs()));
        assertFalse(shadowOf(sensors).hasListener(recorder));

        List<MediaTags.MotionSample> samples = MediaTags.open(video).getMotionSamples();
        assertEquals(2, samples.size());
        assertEquals(10_000, samples.get(0).getTime(TimeUnit.MICROSECONDS));
        // In the camera's axes: the device's x is the back camera's -y.
        assertArrayEquals(new double[] {0, -1, 0}, samples.get(0).getValues(), 1e-6);
        assertArrayEquals(new double[] {-9.8, 0, 0}, samples.get(1).getValues(), 1e-5);

        // A recording that failed writes nothing, and the next starts afresh.
        recorder.start(0, false, 1, 0);
        recorder.record(MediaTags.MotionSample.TYPE_GYROSCOPE, Long.MAX_VALUE / 2,
                new float[] {1, 1, 1});
        recorder.discard();
        assertFalse(recorder.isRecording());
        assertTrue(recorder.takeReadings().isEmpty());
        // A file that is not a movie keeps no motion, and says so without throwing.
        assertFalse(MotionRecorder.writeQuietly(copy("chromium_bear-av1.webm"),
                Collections.singletonList(new MotionRecorder.Reading(
                        MediaTags.MotionSample.TYPE_GYROSCOPE, 0, new double[] {1, 2, 3})), 0));
    }

    /**
     * A Galaxy Tab S11's gyroscope goes no faster than every 8 ms, and gives no readings at all
     * when asked for one every 5, so a sensor is never asked to go faster than it says it can.
     */
    @Test
    public void aSensorIsNeverAskedToGoFasterThanItCan() {
        assertEquals(8_000, MotionRecorder.periodUs(sensor(Sensor.TYPE_GYROSCOPE, 8_000), 5_000));
        assertEquals("one that goes faster is asked as usual", 5_000,
                MotionRecorder.periodUs(sensor(Sensor.TYPE_GYROSCOPE, 2_500), 5_000));
        assertEquals("one that does not say how fast it goes", 5_000,
                MotionRecorder.periodUs(sensor(Sensor.TYPE_GYROSCOPE, 0), 5_000));
        assertEquals("asked slower than it goes", 20_000,
                MotionRecorder.periodUs(sensor(Sensor.TYPE_ACCELEROMETER, 8_000), 20_000));
    }

    @Test
    public void aSlowGyroscopeIsStillRead() {
        Context context = ApplicationProvider.getApplicationContext();
        SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Sensor gyroscope = sensor(Sensor.TYPE_GYROSCOPE, 8_000);
        shadowOf(sensors).addSensor(gyroscope);
        MotionRecorder recorder = new MotionRecorder(context);

        recorder.start(90, false, 1, 90);

        assertTrue(shadowOf(sensors).hasListener(recorder, gyroscope));
        recorder.discard();
    }

    private static Sensor sensor(int type, int minDelayUs) {
        return SensorBuilder.newBuilder().setType(type).setMinDelay(minDelayUs).build();
    }

    @Test
    public void aDeviceWithoutTheSensorsRecordsNothing() throws IOException {
        MotionRecorder recorder = new MotionRecorder(ApplicationProvider.getApplicationContext());
        recorder.start(90, false, 1, 90);
        assertFalse(recorder.isRecording());
        assertTrue(recorder.takeReadings().isEmpty());
    }
}
