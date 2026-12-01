package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionPart;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import androidx.annotation.Nullable;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowSpeechRecognizer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * A recording's audio going through the platform recognizer a window at a time, and the captions
 * that come back. The recognizer is Robolectric's, driven by hand.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {33, 34, 37})
public class SpeechTranscriberTest {
    /** Long enough for any test's worker to hand a window over. */
    private static final long WAIT_MS = 5_000;

    private Context context;
    private final Listener listener = new Listener();

    /** The audio a test feeds the transcriber, as 16 kHz mono, and whether it was closed. */
    private static final class FakeAudio implements SpeechTranscriber.Audio {
        private final short[] samples;
        private final long durationMs;
        private int at;
        final AtomicBoolean closed = new AtomicBoolean();

        FakeAudio(long millis) {
            samples = new short[(int) (millis * 16)];
            Arrays.fill(samples, (short) 4_000);
            durationMs = millis;
        }

        @Nullable
        @Override
        public short[] read() {
            if (at >= samples.length) {
                return null;
            }
            int length = Math.min(16_000, samples.length - at);
            short[] chunk = Arrays.copyOfRange(samples, at, at + length);
            at += length;
            return chunk;
        }

        @Override
        public long getDurationMs() {
            return durationMs;
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static final class Listener implements SpeechTranscriber.OnTranscribedListener {
        final List<Float> progress = new ArrayList<>();
        Captions captions;
        Integer error;

        @Override
        public void onProgress(float value) {
            progress.add(value);
        }

        @Override
        public void onTranscribed(Captions transcribed) {
            captions = transcribed;
        }

        @Override
        public void onFailed(int code) {
            error = code;
        }

        boolean reported() {
            return captions != null || error != null;
        }
    }

    @Before
    public void setUp() {
        ShadowSpeechRecognizer.reset();
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true);
        context = RuntimeEnvironment.getApplication();
        shadowOf((Application) context).grantPermissions(Manifest.permission.RECORD_AUDIO);
    }

    @After
    public void tearDown() {
        ShadowSpeechRecognizer.reset();
    }

    private SpeechTranscriber transcriber(@Nullable FakeAudio audio) {
        SpeechTranscriber transcriber = new SpeechTranscriber(context, () -> audio);
        transcriber.setOnTranscribedListener(listener);
        return transcriber;
    }

    /** Runs the main looper until the condition holds, since the worker posts from its thread. */
    private static void waitFor(String what, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Timed out waiting for " + what);
    }

    /** Waits for a recognizer other than the last, and returns it. */
    private static SpeechRecognizer nextRecognizer(@Nullable SpeechRecognizer previous) {
        waitFor("a recognizer", () -> {
            SpeechRecognizer latest = ShadowSpeechRecognizer.getLatestSpeechRecognizer();
            return latest != null && latest != previous
                    && shadowOf(latest).getLastRecognizerIntent() != null;
        });
        return ShadowSpeechRecognizer.getLatestSpeechRecognizer();
    }

    private static Bundle results(String text) {
        Bundle bundle = new Bundle();
        bundle.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION,
                new ArrayList<>(Arrays.asList(text)));
        return bundle;
    }

    @Test
    public void eachWindowIsHeardAndItsTextPlacedWhereItWasSaid() {
        FakeAudio audio = new FakeAudio(12_000);
        SpeechTranscriber transcriber = transcriber(audio);
        transcriber.setLanguage(Locale.FRANCE);

        transcriber.start();
        assertTrue(transcriber.isRunning());
        SpeechRecognizer first = nextRecognizer(null);
        Intent request = shadowOf(first).getLastRecognizerIntent();
        shadowOf(first).triggerOnResults(results("Bonjour à tous"));
        SpeechRecognizer second = nextRecognizer(first);
        shadowOf(second).triggerOnResults(results("et bienvenue"));
        waitFor("the captions", listener::reported);

        assertTrue(shadowOf(first).isDestroyed());
        assertTrue(shadowOf(second).isDestroyed());
        assertNull(listener.error);
        List<Captions.Cue> cues = listener.captions.getCues();
        assertEquals(2, cues.size());
        assertEquals("Bonjour à tous", cues.get(0).getText());
        assertEquals(0, cues.get(0).getStartMs());
        assertEquals("et bienvenue", cues.get(1).getText());
        assertEquals(cues.get(0).getEndMs(), cues.get(1).getStartMs());
        assertEquals(12_000, cues.get(1).getEndMs());
        assertEquals(Arrays.asList(cues.get(0).getEndMs() / 12_000f, 1f), listener.progress);
        assertFalse(transcriber.isRunning());
        waitFor("the audio to close", audio.closed::get);

        assertEquals("fr-FR", request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE));
        assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL));
        assertTrue(request.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false));
        assertNotNull(request.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE,
                ParcelFileDescriptor.class));
        assertEquals(AudioFormat.ENCODING_PCM_16BIT,
                request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, 0));
        assertEquals(16_000,
                request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0));
        assertEquals(1, request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 0));
        assertEquals(RecognizerIntent.EXTRA_AUDIO_SOURCE,
                request.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION));
        assertEquals(Build.VERSION.SDK_INT >= 34,
                request.getBooleanExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, false));
    }

    @Test
    public void aSegmentedSessionsSegmentsAreJoined() {
        transcriber(new FakeAudio(3_000)).start();

        SpeechRecognizer recognizer = nextRecognizer(null);
        shadowOf(recognizer).triggerOnSegmentResults(results("one small step"));
        shadowOf(recognizer).triggerOnSegmentResults(results("  "));
        shadowOf(recognizer).triggerOnSegmentResults(results("for a camera"));
        shadowOf(recognizer).triggerOnEndOfSegmentedSession();
        waitFor("the captions", listener::reported);

        assertEquals("one small step for a camera",
                listener.captions.getCues().get(0).getText());
    }

    @Test
    @Config(sdk = 34)
    public void wordTimesPlaceTheCaption() {
        transcriber(new FakeAudio(9_000)).start();

        SpeechRecognizer first = nextRecognizer(null);
        shadowOf(first).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH);
        SpeechRecognizer second = nextRecognizer(first);
        Bundle bundle = results("Late start");
        bundle.putParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, new ArrayList<>(
                Arrays.asList(part("Late", 400), part("start", 900))));
        shadowOf(second).triggerOnResults(bundle);
        waitFor("the captions", listener::reported);

        Captions.Cue cue = listener.captions.getCues().get(0);
        assertEquals("Late start", cue.getText());
        // The second window starts where the first was cut, and the words 400ms into it.
        assertTrue("cue at " + cue.getStartMs(), cue.getStartMs() > 5_000 + 400);
        assertEquals(9_000, cue.getEndMs());
    }

    private static RecognitionPart part(String text, long millis) {
        return new RecognitionPart.Builder(text).setFormattedText(text)
                .setTimestampMillis(millis).build();
    }

    @Test
    public void silenceThroughoutIsNoSpeech() {
        transcriber(new FakeAudio(2_000)).start();

        shadowOf(nextRecognizer(null)).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH);
        waitFor("a failure", listener::reported);

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_NO_SPEECH), listener.error);
        assertNull(listener.captions);
    }

    @Test
    public void aRecognizerThatFailsEveryWindowIsReportedAsSuch() {
        transcriber(new FakeAudio(2_000)).start();

        shadowOf(nextRecognizer(null)).triggerOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
        waitFor("a failure", listener::reported);

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_RECOGNIZER), listener.error);
    }

    /**
     * The on-device recognizer can lack a language the default recognizer has, as the API 37
     * emulator's does, so the window is heard again by the default one, and so is the rest.
     */
    @Test
    public void aLanguageTheOnDeviceRecognizerLacksIsHeardByTheDefaultOne() throws Exception {
        installDefaultRecognizer();
        transcriber(new FakeAudio(12_000)).start();

        SpeechRecognizer onDevice = nextRecognizer(null);
        shadowOf(onDevice).triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
        SpeechRecognizer first = nextRecognizer(onDevice);
        assertTrue(shadowOf(onDevice).isDestroyed());
        shadowOf(first).triggerOnResults(results("heard again"));
        SpeechRecognizer second = nextRecognizer(first);
        shadowOf(second).triggerOnResults(results("and the rest"));
        waitFor("the captions", listener::reported);

        assertNull(listener.error);
        List<Captions.Cue> cues = listener.captions.getCues();
        assertEquals(2, cues.size());
        assertEquals("heard again", cues.get(0).getText());
        assertEquals("the first window is heard again from its start", 0,
                cues.get(0).getStartMs());
        assertEquals("and the rest", cues.get(1).getText());
        // The fallback is no failure, so it reports no progress until the window is heard.
        assertEquals(2, listener.progress.size());
    }

    /** A recognition service the package manager lists, so isRecognitionAvailable is true. */
    private void installDefaultRecognizer() throws Exception {
        ComponentName service = new ComponentName(
                "com.example.speech", "com.example.speech.RecognitionService");
        ShadowPackageManager packageManager =
                shadowOf(context.getPackageManager());
        packageManager.addServiceIfNotPresent(service);
        packageManager.addIntentFilterForService(service,
                new IntentFilter(RecognitionService.SERVICE_INTERFACE));
        assertTrue(SpeechRecognizer.isRecognitionAvailable(context));
    }

    /** The recognizers check for the microphone even for a file, as the emulator's do. */
    @Test
    public void withoutTheMicrophonePermissionItSaysSoBeforeAsking() {
        shadowOf((Application) context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        SpeechTranscriber transcriber = transcriber(new FakeAudio(2_000));

        transcriber.start();
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_PERMISSION), listener.error);
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
    }

    @Test
    public void aRecognizerThatRefusesThePermissionStops() {
        transcriber(new FakeAudio(20_000)).start();

        shadowOf(nextRecognizer(null))
                .triggerOnError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
        waitFor("a failure", listener::reported);

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_PERMISSION), listener.error);
    }

    @Test
    public void aMissingLanguageStopsAtTheFirstWindow() {
        FakeAudio audio = new FakeAudio(20_000);
        transcriber(audio).start();

        SpeechRecognizer first = nextRecognizer(null);
        shadowOf(first).triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
        waitFor("a failure", listener::reported);
        waitFor("the audio to close", audio.closed::get);

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_LANGUAGE_UNAVAILABLE),
                listener.error);
        assertTrue(shadowOf(first).isDestroyed());
        assertTrue("no second window",
                ShadowSpeechRecognizer.getLatestSpeechRecognizer() == first);
    }

    @Test
    public void aWindowThatNeverAnswersIsGivenUpOn() {
        transcriber(new FakeAudio(2_000)).start();

        SpeechRecognizer recognizer = nextRecognizer(null);
        shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(SpeechTranscriber.WINDOW_TIMEOUT_MS));
        waitFor("a failure", listener::reported);

        assertTrue(shadowOf(recognizer).isDestroyed());
        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_NO_SPEECH), listener.error);
        // A late answer from the abandoned recognizer changes nothing.
        shadowOf(recognizer).triggerOnResults(results("too late"));
        assertNull(listener.captions);
    }

    @Test
    public void cancellingReportsNothingAndLetsGo() {
        FakeAudio audio = new FakeAudio(20_000);
        SpeechTranscriber transcriber = transcriber(audio);
        transcriber.start();
        SpeechRecognizer recognizer = nextRecognizer(null);

        transcriber.cancel();
        shadowOf(recognizer).triggerOnResults(results("after cancel"));
        waitFor("the audio to close", audio.closed::get);
        shadowOf(Looper.getMainLooper()).idle();

        assertFalse(transcriber.isRunning());
        assertTrue(shadowOf(recognizer).isDestroyed());
        assertFalse(listener.reported());
        assertTrue(listener.progress.isEmpty());
        // Cancelling twice is harmless.
        transcriber.cancel();
    }

    @Test
    public void aRecordingWithNoAudioSaysSo() {
        transcriber(null).start();

        waitFor("a failure", listener::reported);

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_NO_AUDIO), listener.error);
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
    }

    @Test
    public void aTranscriberStartsOnce() {
        SpeechTranscriber transcriber = transcriber(new FakeAudio(1_000));
        transcriber.start();

        assertThrows(IllegalStateException.class, transcriber::start);
        transcriber.cancel();
    }

    @Test
    public void isSupportedWithARecognizerFromAndroid13() {
        assertTrue(SpeechTranscriber.isSupported(context));
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false);
        // No recognition service is installed under Robolectric.
        assertFalse(SpeechTranscriber.isSupported(context));
    }

    @Test
    public void aRealRecordingOpensThroughTheDecoder() {
        // Robolectric can't decode, so a file that isn't there is a recording with no audio.
        SpeechTranscriber transcriber = new SpeechTranscriber(context,
                new java.io.File(context.getCacheDir(), "missing.mp4"));
        transcriber.setOnTranscribedListener(listener);
        transcriber.start();

        waitFor("a failure", listener::reported);
        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_NO_AUDIO), listener.error);
    }

    @Test
    @Config(sdk = 32)
    public void beforeAndroid13ItSaysItCannot() {
        SpeechTranscriber transcriber = transcriber(new FakeAudio(1_000));

        assertFalse(SpeechTranscriber.isSupported(context));
        transcriber.start();
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(Integer.valueOf(SpeechTranscriber.ERROR_UNSUPPORTED), listener.error);
        assertFalse(transcriber.isRunning());
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
    }
}
