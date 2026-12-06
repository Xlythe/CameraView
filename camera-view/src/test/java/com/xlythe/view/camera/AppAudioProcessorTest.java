package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The app's processor for one recording, stream or export at a time: started and stopped around
 * each, afresh on a second start, and never handed two at once.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class AppAudioProcessorTest {
    @Test
    public void itStartsProcessesAndStops() {
        Noting app = new Noting();
        AppAudioProcessor run = new AppAudioProcessor(app);
        short[] samples = {100, 200};
        run.onAudioStarted(16_000, 1);
        run.onProcessAudio(samples, 0, 2);
        run.onAudioStopped();
        run.onAudioStopped();
        assertEquals("[start 16000 1, 2 samples, stop]", app.events.toString());
        assertEquals(50, samples[0]);
        assertTrue("let go", AppAudioProcessor.claim(app, 0));
        assertEquals("[start 16000 1, 2 samples, stop]", app.events.toString());
    }

    /** A second start, as an export's next stretch of sound makes, stops it and starts afresh. */
    @Test
    public void aSecondStartStartsAfresh() {
        Noting app = new Noting();
        AppAudioProcessor run = new AppAudioProcessor(app);
        run.onAudioStarted(48_000, 2);
        run.onAudioStarted(44_100, 1);
        run.onAudioStopped();
        assertEquals("[start 48000 2, stop, start 44100 1, stop]", app.events.toString());
    }

    /**
     * A run that starts while another holds the processor waits, then goes without it: its sound
     * is left as it is, and the processor never hears it start, process or stop.
     */
    @Test
    public void aSecondRunAtOnceGoesWithoutIt() {
        Noting app = new Noting();
        AppAudioProcessor first = new AppAudioProcessor(app);
        AppAudioProcessor second = new AppAudioProcessor(app);
        first.onAudioStarted(48_000, 2);

        long startedNs = System.nanoTime();
        second.onAudioStarted(16_000, 1);
        long waitedMillis = (System.nanoTime() - startedNs) / 1_000_000;
        short[] samples = {100, 200};
        second.onProcessAudio(samples, 0, 2);
        second.onAudioStopped();

        assertTrue("waited " + waitedMillis + " ms",
                waitedMillis >= AppAudioProcessor.CLAIM_TIMEOUT_MILLIS - 50);
        assertEquals(100, samples[0]);
        assertEquals("[start 48000 2]", app.events.toString());
        assertFalse("the first still holds it", AppAudioProcessor.claim(app, 0));
        first.onAudioStopped();
    }

    /** A run that starts as another finishes, as a stream restarted at once does, gets it. */
    @Test
    public void aRunStartedAsAnotherFinishesGetsIt() throws Exception {
        Noting app = new Noting();
        AppAudioProcessor first = new AppAudioProcessor(app);
        first.onAudioStarted(48_000, 2);
        CountDownLatch started = new CountDownLatch(1);
        Thread next = new Thread(() -> {
            AppAudioProcessor second = new AppAudioProcessor(app);
            second.onAudioStarted(16_000, 1);
            second.onProcessAudio(new short[] {2, 2}, 0, 2);
            second.onAudioStopped();
            started.countDown();
        });
        next.start();
        Thread.sleep(100);
        first.onAudioStopped();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals("[start 48000 2, stop, start 16000 1, 2 samples, stop]",
                app.events.toString());
    }

    /** Another processor is never held up by this one. */
    @Test
    public void eachProcessorIsHeldApart() {
        Noting one = new Noting();
        Noting other = new Noting();
        AppAudioProcessor first = new AppAudioProcessor(one);
        AppAudioProcessor second = new AppAudioProcessor(other);
        first.onAudioStarted(48_000, 2);
        second.onAudioStarted(48_000, 2);
        assertEquals("[start 48000 2]", other.events.toString());
        first.onAudioStopped();
        second.onAudioStopped();
    }

    /** One that throws as it stops still lets the processor go. */
    @Test
    public void aFailedStopLetsItGo() {
        AudioProcessor app = new AudioProcessor() {
            @Override
            public void onProcessAudio(@NonNull short[] samples, int offset, int count) {}

            @Override
            public void onAudioStopped() {
                throw new IllegalStateException("the app's own bug");
            }
        };
        AppAudioProcessor run = new AppAudioProcessor(app);
        run.onAudioStarted(48_000, 2);
        try {
            run.onAudioStopped();
        } catch (IllegalStateException expected) {
            // The app's own failure reaches it.
        }
        assertTrue(AppAudioProcessor.claim(app, 0));
    }

    /** Halves every sample, and notes what it was told. */
    private static final class Noting implements AudioProcessor {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            events.add("start " + sampleRate + " " + channelCount);
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            for (int i = offset; i < offset + count; i++) {
                samples[i] /= 2;
            }
            events.add(count + " samples");
        }

        @Override
        public void onAudioStopped() {
            events.add("stop");
        }
    }
}
