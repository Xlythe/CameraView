package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.media.MediaFormat;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAudioRecord;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodec;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The path a recording's sound takes when the platform's recorder can't give it what the app
 * asked: the microphone read on a thread of its own, through the processors, into the encoder,
 * and kept as frames until the movie is finished.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ProAudioRecorderTest {
    /** How long the microphone is read for. */
    private static final long RECORD_MILLIS = 1_500;

    @Rule
    public final TemporaryFolder mFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        Application application = ApplicationProvider.getApplicationContext();
        Shadows.shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO);
        ShadowMediaCodec.clearCodecs();
        // A full-scale 1 kHz tone, as the microphone hears it.
        AtomicLong frame = new AtomicLong();
        ShadowAudioRecord.setSourceProvider(record -> new ShadowAudioRecord.AudioRecordSource() {
            @Override
            public int readInShortArray(short[] audioData, int offsetInShorts, int sizeInShorts,
                    boolean isBlocking) {
                int channels = record.getChannelCount();
                for (int i = 0; i < sizeInShorts; i++) {
                    long n = frame.get() + i / channels;
                    audioData[offsetInShorts + i] = (short) Math.round(32767
                            * Math.sin(2 * Math.PI * 1000 * n / record.getSampleRate()));
                }
                frame.addAndGet(sizeInShorts / channels);
                try {
                    Thread.sleep(sizeInShorts / channels * 1000L / record.getSampleRate());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return sizeInShorts;
            }
        });
    }

    @After
    public void tearDown() {
        ShadowAudioRecord.clearSource();
        ShadowMediaCodec.clearCodecs();
    }

    /** Gives the device an AAC encoder that hands back what it was given. */
    private static void givenAnEncoder() {
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC,
                new ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024,
                        (ByteBuffer in, ByteBuffer out) -> out.put(in)));
    }

    /**
     * The tone is read, processed and encoded while the recording runs: the meter hears it at
     * the gain asked for, and the encoder's frames are kept.
     */
    @Test
    public void theSoundIsProcessedAndEncoded() throws Exception {
        givenAnEncoder();
        ProAudio audio = new ProAudio();
        audio.setGainDb(-6f);
        List<float[]> levels = new ArrayList<>();
        audio.setLevelListener((peak, rms) -> levels.add(new float[] {peak, rms}));
        File frames = mFolder.newFile("sound.aac");
        File video = mFolder.newFile("video.mp4");
        ProAudioRecorder recorder = new ProAudioRecorder(audio, frames, video, 0, () -> { });

        assertTrue(recorder.start());
        Thread.sleep(RECORD_MILLIS);
        recorder.stop();
        ShadowLooper.idleMainLooper();

        assertTrue("levels were heard: " + levels.size(), levels.size() >= 2);
        float[] level = levels.get(levels.size() - 1);
        assertEquals(-6f, level[0], 0.1f);
        assertEquals(-9.01f, level[1], 0.1f);
        assertTrue("frames were kept", frames.length() > 0);

        recorder.discard();
        assertFalse(frames.exists());
    }

    /**
     * The microphone holds two seconds, so the encoder stalling while the camera's encoder starts
     * loses no sound; a platform minimum above that wins.
     */
    @Test
    public void theMicrophoneHoldsTwoSeconds() {
        assertEquals(48_000 * 2 * 2 * 2, ProAudioRecorder.bufferBytes(3_840, 48_000, 2));
        assertEquals(44_100 * 2 * 2, ProAudioRecorder.bufferBytes(1_792, 44_100, 1));
        assertEquals(800_000, ProAudioRecorder.bufferBytes(400_000, 48_000, 2));
    }

    /** Sound that never got its decoder configuration is not written into the movie. */
    @Test
    public void soundWithoutAConfigurationIsLeftOut() throws Exception {
        givenAnEncoder();
        ProAudio audio = new ProAudio();
        audio.setMuted(true);
        File frames = mFolder.newFile("sound.aac");
        File video = mFolder.newFile("video.mp4");
        ProAudioRecorder recorder = new ProAudioRecorder(audio, frames, video, 0, () -> { });
        assertTrue(recorder.start());
        Thread.sleep(200);
        recorder.stop();

        assertFalse(recorder.writeInto(0));
        assertFalse("the frames are let go", frames.exists());
    }

    /** The movie and its sound reaching the size limit stop the recording. */
    @Test
    public void theSizeLimitCountsTheSound() throws Exception {
        givenAnEncoder();
        ProAudio audio = new ProAudio();
        audio.setGainDb(-3f);
        File frames = mFolder.newFile("sound.aac");
        File video = mFolder.newFile("video.mp4");
        AtomicLong limits = new AtomicLong();
        ProAudioRecorder recorder = new ProAudioRecorder(audio, frames, video, 8_192,
                limits::incrementAndGet);
        assertTrue(recorder.start());
        Thread.sleep(2_500);
        recorder.stop();

        assertTrue("the limit was reached", limits.get() > 0);
    }
}
