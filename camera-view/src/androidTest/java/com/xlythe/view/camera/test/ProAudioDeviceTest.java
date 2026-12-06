package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.AudioProcessor;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pro audio in real recordings on every backend: a known tone stands in for the microphone, put
 * ahead of the recording's processors through the library's own processor seam, and the file's
 * sound track is decoded and measured against what the gain, mute and wind reduction should
 * have made of it. The level listener is checked against the same tone as it records. The app's
 * own processor is set as an app sets it, and is checked to reach the file ahead of the gain and
 * to hear the voice.
 */
@RunWith(Parameterized.class)
public final class ProAudioDeviceTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Parameterized.Parameter
    public CameraView.Backend backend;

    /** Where the numbers go: {@code adb logcat -s ProAudio}. */
    private static final String TAG = "ProAudio";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long each recording runs. */
    private static final long RECORD_MILLIS = 3_000;

    /** The tone's peak, as a fraction of full scale: -6 dBFS. */
    private static final double TONE = 0.5;

    /**
     * The least sound a level is measured over, in milliseconds, so that a level read from
     * nothing, which is -Infinity, can't pass for silence or a cut rumble. A movie of half the
     * recording leaves this much, half a second at each end aside.
     */
    private static final long MIN_MEASURED_MILLIS = 500;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Replaces the microphone's sound with a sine at {@link #TONE} of full scale. */
    private static final class Tone implements AudioProcessor {
        /** The tone's frequency. */
        private final double mHz;

        /** The samples a second. */
        private int mRate = 48_000;

        /** The channels the samples are interleaved by. */
        private int mChannels = 1;

        /** How many frames the tone has made. */
        private long mFrame;

        /** How many times it was started. */
        final AtomicInteger started = new AtomicInteger();

        /** How many times it was stopped. */
        final AtomicInteger stopped = new AtomicInteger();

        Tone(double hz) {
            mHz = hz;
        }

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            mRate = sampleRate;
            mChannels = Math.max(1, channelCount);
            mFrame = 0;
            started.incrementAndGet();
        }

        @Override
        public void onAudioStopped() {
            stopped.incrementAndGet();
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            for (int i = 0; i < count; i += mChannels) {
                short value = (short) Math.round(TONE * 32767
                        * Math.sin(2 * Math.PI * mHz * mFrame / mRate));
                for (int c = 0; c < mChannels && i + c < count; c++) {
                    samples[offset + i + c] = value;
                }
                mFrame++;
            }
        }
    }

    /** An app's processor that changes nothing, and keeps the first channel of what it hears. */
    private static final class Listener implements AudioProcessor {
        /** The samples a second it was started at. */
        volatile int rate = 1;

        /** The channels the samples are interleaved by. */
        private int mChannels = 1;

        /** The first channel of what it heard, up to two seconds at 48 kHz. */
        private final short[] mHeard = new short[96_000];

        /** How many of {@link #mHeard} are filled. */
        volatile int count;

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            rate = sampleRate;
            mChannels = Math.max(1, channelCount);
            count = 0;
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            int heard = this.count;
            for (int i = offset; i < offset + count && heard < mHeard.length; i += mChannels) {
                mHeard[heard++] = samples[i];
            }
            this.count = heard;
        }

        /** How strong a frequency is in what it heard, as {@link Recorded#level} measures. */
        double level(double frequency) {
            Recorded heard = new Recorded();
            heard.samples = Arrays.copyOf(mHeard, count);
            heard.rate = rate;
            return heard.level(frequency);
        }
    }

    /**
     * -6 dB of gain on a -6 dBFS tone records it at -12 dBFS peak and -15 dBFS RMS, which the
     * meter reads as the recording runs and the file holds once decoded.
     */
    @Test
    public void theGainReachesTheMeterAndTheFile() throws Exception {
        List<float[]> levels = new ArrayList<>();
        Recorded recorded = record(new Tone(1000), camera -> {
            camera.setAudioGain(-6f);
            camera.setOnAudioLevelListener((peak, rms) -> levels.add(new float[] {peak, rms}));
        });
        int heard = onMain(levels::size);
        assertTrue("levels were heard: " + heard, heard >= 20);
        float[] level = onMain(() -> levels.get(levels.size() / 2));
        Log.i(TAG, backend + String.format(Locale.US,
                " meter while recording, -6 dBFS tone at -6 dB: %d readings, peak %.2f, RMS %.2f",
                heard, level[0], level[1]));
        assertEquals(-12.04f, level[0], 0.5f);
        assertEquals(-15.05f, level[1], 0.5f);
        Log.i(TAG, backend + String.format(Locale.US, " file: sound %.2f dBFS RMS over %d ms,"
                + " movie %d ms, sound track %d ms, its frames %d ms", recorded.rmsDbfs,
                recorded.decodedMillis, recorded.videoMillis, recorded.audioMillis,
                recorded.framesMillis));
        assertTrue("the sound lasts the movie: " + recorded.audioMillis + " against "
                + recorded.videoMillis, Math.abs(recorded.audioMillis - recorded.videoMillis) < 250);
        assertTrue("the sound's frames last the movie: " + recorded.framesMillis + " against "
                + recorded.videoMillis,
                Math.abs(recorded.framesMillis - recorded.videoMillis) < 250);
        assumeAFullMovie(recorded);
        assertEquals(-15.05, recorded.rmsDbfs, 1.0);
    }

    /** Muted, the file keeps a sound track, silent. */
    @Test
    public void muteKeepsASilentTrack() throws Exception {
        Recorded recorded = record(new Tone(1000), camera -> camera.setAudioMuted(true));
        Log.i(TAG, backend + String.format(Locale.US, " muted file: sound %.2f dBFS RMS over"
                + " %d ms, sound track %d ms of a %d ms movie, its frames %d ms",
                recorded.rmsDbfs, recorded.decodedMillis, recorded.audioMillis,
                recorded.videoMillis, recorded.framesMillis));
        assertTrue("a sound track as long as the movie: " + recorded.audioMillis + " against "
                + recorded.videoMillis, Math.abs(recorded.audioMillis - recorded.videoMillis) < 250);
        assertTrue("the sound's frames last the movie: " + recorded.framesMillis + " against "
                + recorded.videoMillis,
                Math.abs(recorded.framesMillis - recorded.videoMillis) < 250);
        assumeAFullMovie(recorded);
        assertTrue("measured over " + recorded.decodedMillis + " ms",
                recorded.decodedMillis >= MIN_MEASURED_MILLIS);
        assertTrue("silent: " + recorded.rmsDbfs, recorded.rmsDbfs < -80);
    }

    /** Wind reduction takes a 40 Hz rumble down by 25 dB or more. */
    @Test
    public void windReductionCutsTheRumble() throws Exception {
        Recorded rumble = record(new Tone(40), camera ->
                camera.setWindNoiseReductionEnabled(true));
        Log.i(TAG, backend + String.format(Locale.US,
                " 40 Hz at -9 dBFS RMS with wind reduction: %.2f dBFS RMS over %d ms",
                rumble.rmsDbfs, rumble.decodedMillis));
        assumeAFullMovie(rumble);
        assertTrue("measured over " + rumble.decodedMillis + " ms",
                rumble.decodedMillis >= MIN_MEASURED_MILLIS);
        assertTrue("the rumble is cut: " + rumble.rmsDbfs, rumble.rmsDbfs < -9 - 25);
    }

    /**
     * A robot voice moves a 1 kHz tone 50 Hz up and down and leaves nothing at 1 kHz, in the
     * file as decoded, and the sound still lasts the movie.
     */
    @Test
    public void aRobotVoiceIsRecorded() throws Exception {
        Recorded recorded = record(new Tone(1000),
                camera -> camera.setVoice(CameraView.VOICE_ROBOT));
        assumeAFullMovie(recorded);
        double at = recorded.level(1000);
        double below = recorded.level(950);
        double above = recorded.level(1050);
        Log.i(TAG, backend + String.format(Locale.US, " robot voice on a 1 kHz tone: 950 Hz %.4f,"
                + " 1 kHz %.4f, 1050 Hz %.4f of full scale; sound track %d ms of a %d ms movie",
                below, at, above, recorded.audioMillis, recorded.videoMillis));
        assertTrue("nothing left at 1 kHz", at < 0.1 * below);
        assertEquals("each side band carries half", below, above, 0.25 * below);
        assertEquals(TONE / 2, below, TONE / 4);
        assertTrue("the sound lasts the movie",
                Math.abs(recorded.audioMillis - recorded.videoMillis) < 250);
    }

    /** Raised an octave, a 440 Hz tone is recorded at 880 Hz, with nothing left at 440. */
    @Test
    public void aPitchIsRecorded() throws Exception {
        Recorded recorded = record(new Tone(440), camera -> camera.setPitch(2f));
        assumeAFullMovie(recorded);
        double at = recorded.level(440);
        double raised = recorded.level(880);
        Log.i(TAG, backend + String.format(Locale.US, " pitch 2 on a 440 Hz tone: 440 Hz %.4f,"
                + " 880 Hz %.4f of full scale; sound track %d ms of a %d ms movie", at, raised,
                recorded.audioMillis, recorded.videoMillis));
        assertEquals(TONE, raised, TONE / 4);
        assertTrue("nothing left at 440 Hz", at < 0.05 * raised);
    }

    /**
     * The app's own processor reaches the file on every backend, ahead of the gain and the
     * meter: its -6 dBFS tone, in place of the microphone, at -6 dB of gain, records at -12 dBFS
     * peak and -15 dBFS RMS, as the meter reads it.
     */
    @Test
    public void anAppsProcessorIsRecordedAheadOfTheGain() throws Exception {
        List<float[]> levels = new ArrayList<>();
        Tone app = new Tone(1000);
        Recorded recorded = record(null, camera -> {
            camera.setAudioProcessor(app);
            camera.setAudioGain(-6f);
            camera.setOnAudioLevelListener((peak, rms) -> levels.add(new float[] {peak, rms}));
        });
        int heard = onMain(levels::size);
        float[] level = onMain(() -> levels.get(levels.size() / 2));
        Log.i(TAG, backend + String.format(Locale.US, " app's tone at -6 dB: meter peak %.2f,"
                + " RMS %.2f; file %.2f dBFS RMS over %d ms; started %d, stopped %d",
                level[0], level[1], recorded.rmsDbfs, recorded.decodedMillis, app.started.get(),
                app.stopped.get()));
        assertTrue("levels were heard: " + heard, heard >= 20);
        assertEquals(-12.04f, level[0], 0.5f);
        assertEquals(-15.05f, level[1], 0.5f);
        assertEquals("started once", 1, app.started.get());
        assertEquals("stopped once", 1, app.stopped.get());
        assumeAFullMovie(recorded);
        assertEquals(-15.05, recorded.rmsDbfs, 1.0);
        assertEquals(TONE / 2, recorded.level(1000), TONE / 8);
    }

    /**
     * The app's processor hears the voice: with a robot voice on the tone, what it is handed has
     * nothing left at 1 kHz.
     */
    @Test
    public void anAppsProcessorHearsTheVoice() throws Exception {
        Listener app = new Listener();
        Recorded recorded = record(new Tone(1000), camera -> {
            camera.setVoice(CameraView.VOICE_ROBOT);
            camera.setAudioProcessor(app);
        });
        double at = app.level(1000);
        double below = app.level(950);
        Log.i(TAG, backend + String.format(Locale.US, " what the app heard of a robot 1 kHz"
                + " tone: 950 Hz %.4f, 1 kHz %.4f of full scale, over %d samples at %d Hz",
                below, at, app.count, app.rate));
        assertTrue("the app heard " + app.count + " samples", app.count > app.rate);
        assertTrue("the app heard the robot, nothing at 1 kHz", at < 0.1 * below);
        assumeAFullMovie(recorded);
        assertTrue("the robot is recorded", recorded.level(1000) < 0.1 * recorded.level(950));
    }

    /**
     * Skips a recording whose camera stopped giving frames partway, as the API 28 emulator's
     * does: a movie under half the recording is too short to measure a level over. The sound is
     * recorded apart from the picture, so that is the camera's doing; sound short of a full
     * movie still fails.
     */
    private static void assumeAFullMovie(@NonNull Recorded recorded) {
        Assume.assumeTrue("the camera stopped giving frames: a " + recorded.videoMillis
                + " ms movie from " + RECORD_MILLIS + " ms of recording",
                recorded.videoMillis >= RECORD_MILLIS / 2);
    }

    /**
     * A microphone direction records on every backend: Camera2 and the old API ask MediaRecorder
     * for it from Android 10, and CameraX, which can't, records the sound apart. Either way the
     * file has a sound track as long as the movie.
     */
    @Test
    public void aMicrophoneDirectionRecords() throws Exception {
        Recorded recorded = record(null, camera -> camera.setMicrophoneDirection(
                CameraView.MICROPHONE_DIRECTION_TOWARDS_USER));
        Log.i(TAG, backend + String.format(Locale.US, " towards the user: sound track %d ms of"
                + " a %d ms movie", recorded.audioMillis, recorded.videoMillis));
        assertTrue("a sound track", recorded.audioMillis > 0);
        assumeAFullMovie(recorded);
        assertTrue("the sound lasts the movie: " + recorded.audioMillis + " against "
                + recorded.videoMillis, Math.abs(recorded.audioMillis - recorded.videoMillis) < 250);
    }

    /** With nothing asked of the sound, the recording still has its sound track. */
    @Test
    public void theDefaultRecordingKeepsItsSound() throws Exception {
        Recorded recorded = record(null, camera -> { });
        Log.i(TAG, backend + String.format(Locale.US, " default recording: sound track %d ms"
                + " of a %d ms movie", recorded.audioMillis, recorded.videoMillis));
        assertTrue("a sound track", recorded.audioMillis > 0);
    }

    /** What a recording's sound came out as. */
    private static final class Recorded {
        /** The decoded sound's RMS, away from its ends, in dBFS. */
        double rmsDbfs;

        /** How much sound was decoded and measured, in milliseconds. */
        long decodedMillis;

        /** How long the sound track says it is. */
        long audioMillis;

        /**
         * How long the sound track's frames play, counted from them: what Android 9's extractor
         * says the track lasts, where later ones say what its edit plays.
         */
        long framesMillis;

        /** How long the video track says it is. */
        long videoMillis;

        /** The first channel's decoded samples, away from the ends. */
        short[] samples = new short[0];

        /** The decoded samples a second. */
        int rate = 1;

        /**
         * How strong a frequency is in the first channel, by the Goertzel algorithm: a sine's
         * amplitude, as a fraction of full scale.
         */
        double level(double frequency) {
            double coefficient = 2 * Math.cos(2 * Math.PI * frequency / rate);
            double previous = 0;
            double before = 0;
            for (short sample : samples) {
                double value = sample / 32768.0 + coefficient * previous - before;
                before = previous;
                previous = value;
            }
            double power = previous * previous + before * before
                    - coefficient * previous * before;
            return samples.length == 0 ? 0 : 2 * Math.sqrt(Math.max(0, power)) / samples.length;
        }
    }

    private interface Setup {
        void apply(@NonNull CameraView camera);
    }

    /** Records with the tone in place of the microphone, and decodes the result. */
    @NonNull
    private Recorded record(@Nullable AudioProcessor tone, @NonNull Setup setup) throws Exception {
        File file = File.createTempFile("pro-audio", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        AtomicReference<File> saved = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) opened.countDown();
                else camera.open();
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            CountDownLatch recorded = new CountDownLatch(1);
            onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                if (tone != null) {
                    camera.addSoundProcessor(tone);
                }
                setup.apply(camera);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File captured) {
                        saved.set(captured);
                        recorded.countDown();
                    }

                    @Override public void onFailure() {
                        recorded.countDown();
                    }
                });
                camera.startRecording(file);
            });
            Thread.sleep(RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording reported", recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(() -> {
                camera.setOnAudioLevelListener(null);
                if (tone != null) {
                    camera.removeSoundProcessor(tone);
                }
                camera.close();
            });
        }
        Assume.assumeTrue("this device produced no recording",
                saved.get() != null && saved.get().length() > 0);
        return decode(saved.get());
    }

    /** Decodes a recording's sound track and measures it. */
    @NonNull
    private static Recorded decode(@NonNull File file) throws Exception {
        Recorded result = new Recorded();
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(file.getAbsolutePath());
        int audio = -1;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            if (mime != null && mime.startsWith("audio/")) {
                audio = i;
                result.audioMillis = durationUs / 1000;
            } else if (mime != null && mime.startsWith("video/")) {
                result.videoMillis = durationUs / 1000;
            }
        }
        assertTrue("the recording has a sound track", audio >= 0);
        MediaFormat format = extractor.getTrackFormat(audio);
        extractor.selectTrack(audio);
        MediaCodec decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        decoder.configure(format, null, null, 0);
        decoder.start();
        List<short[]> chunks = new ArrayList<>();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        long frames = 0;
        while (true) {
            if (!inputDone) {
                int index = decoder.dequeueInputBuffer(10_000);
                if (index >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(index);
                    int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                        frames++;
                    }
                }
            }
            int out = decoder.dequeueOutputBuffer(info, 10_000);
            if (out >= 0) {
                ByteBuffer buffer = decoder.getOutputBuffer(out);
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    ShortBuffer samples = buffer.order(ByteOrder.nativeOrder()).asShortBuffer();
                    short[] chunk = new short[samples.remaining()];
                    samples.get(chunk);
                    chunks.add(chunk);
                }
                decoder.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
        decoder.stop();
        decoder.release();
        extractor.release();
        // Every AAC LC frame holds 1024 samples a channel.
        result.framesMillis = frames * 1024 * 1000 / rate;
        int total = 0;
        for (short[] chunk : chunks) {
            total += chunk.length;
        }
        short[] all = new short[total];
        int at = 0;
        for (short[] chunk : chunks) {
            System.arraycopy(chunk, 0, all, at, chunk.length);
            at += chunk.length;
        }
        // Away from the ends: the encoder's priming at the start, the last frame at the end.
        int skip = rate * channels / 2;
        double squares = 0;
        int counted = 0;
        for (int i = skip; i < all.length - skip; i++) {
            squares += (double) all[i] * all[i];
            counted++;
        }
        assertNotNull(all);
        int measured = Math.max(0, (all.length - 2 * skip) / Math.max(1, channels));
        result.samples = new short[measured];
        for (int frame = 0; frame < measured; frame++) {
            result.samples[frame] = all[skip + frame * channels];
        }
        result.rate = rate;
        result.decodedMillis = counted * 1000L / Math.max(1, rate * channels);
        result.rmsDbfs = counted == 0 || squares == 0 ? Double.NEGATIVE_INFINITY
                : 20 * Math.log10(Math.sqrt(squares / counted) / 32768);
        return result;
    }
}
