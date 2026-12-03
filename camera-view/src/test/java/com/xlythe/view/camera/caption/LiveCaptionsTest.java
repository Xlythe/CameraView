package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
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
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import androidx.annotation.NonNull;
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

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** A conversation captioned and translated as it happens, with the recognizer driven by hand. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {33, 37})
public class LiveCaptionsTest {
    private Context context;
    private final Listener listener = new Listener();
    private final FakeTranslations translations = new FakeTranslations();

    private static final class Listener implements LiveCaptions.OnLiveCaptionListener {
        final List<LiveCaption> captions = new ArrayList<>();
        final List<Boolean> translationAvailable = new ArrayList<>();
        final List<Integer> errors = new ArrayList<>();

        @Override
        public void onLiveCaption(@NonNull LiveCaption caption) {
            captions.add(caption);
        }

        @Override
        public void onTranslationAvailable(boolean available) {
            translationAvailable.add(available);
        }

        @Override
        public void onFailed(int error) {
            errors.add(error);
        }

        LiveCaption last() {
            return captions.get(captions.size() - 1);
        }
    }

    /** A translator a test answers by hand, request by request. */
    private static final class FakeTranslation implements LiveCaptions.Translation {
        final List<String> texts = new ArrayList<>();
        final List<Boolean> replacing = new ArrayList<>();
        final List<LiveCaptions.OnTranslated> callbacks = new ArrayList<>();
        boolean closed;

        @Override
        public void translate(@NonNull String text, boolean replacesPending,
                @NonNull LiveCaptions.OnTranslated callback) {
            texts.add(text);
            replacing.add(replacesPending);
            callbacks.add(callback);
        }

        @Override
        public void close() {
            closed = true;
        }

        void answer(int request, String translation) {
            callbacks.get(request).onTranslated(translation);
        }
    }

    private static final class FakeTranslations implements LiveCaptions.Translations {
        /** What the next create hands back, or null for a device that can't translate. */
        @Nullable FakeTranslation next = new FakeTranslation();
        Locale from;
        Locale to;
        LiveCaptions.TranslationCallback pending;

        @Override
        public void create(@NonNull Context context, @NonNull Locale from, @NonNull Locale to,
                @NonNull java.util.concurrent.Executor executor,
                @NonNull LiveCaptions.TranslationCallback callback) {
            this.from = from;
            this.to = to;
            this.pending = callback;
        }

        void ready() {
            pending.onTranslation(next);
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

    private LiveCaptions captions() {
        LiveCaptions captions = new LiveCaptions(context, translations);
        captions.setOnLiveCaptionListener(listener);
        return captions;
    }

    private static Bundle results(String text) {
        Bundle bundle = new Bundle();
        bundle.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION,
                new ArrayList<>(Arrays.asList(text)));
        return bundle;
    }

    private static SpeechRecognizer recognizer() {
        return ShadowSpeechRecognizer.getLatestSpeechRecognizer();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** 16-bit PCM at a sample rate, with a channel mask. */
    private static AudioFormat pcm(int sampleRate, int channelMask) {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build();
    }

    private static void restart() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                LiveCaptions.RESTART_DELAY_MS));
    }

    @Test
    public void wordsArriveWhileTheSentenceIsSpokenAndSettle() {
        LiveCaptions captions = captions();
        captions.setLanguage(Locale.GERMANY);

        captions.start();
        idle();
        assertTrue(captions.isRunning());
        Intent request = shadowOf(recognizer()).getLastRecognizerIntent();
        shadowOf(recognizer()).triggerOnPartialResults(results("Guten"));
        shadowOf(recognizer()).triggerOnPartialResults(results("Guten"));
        shadowOf(recognizer()).triggerOnPartialResults(results("Guten Morgen"));
        shadowOf(recognizer()).triggerOnResults(results("Guten Morgen!"));

        assertEquals(3, listener.captions.size());
        assertEquals("Guten", listener.captions.get(0).getText());
        assertFalse(listener.captions.get(0).isFinal());
        assertEquals("Guten Morgen", listener.captions.get(1).getText());
        LiveCaption settled = listener.captions.get(2);
        assertEquals("Guten Morgen!", settled.getText());
        assertTrue(settled.isFinal());
        assertNull(settled.getTranslation());
        for (LiveCaption caption : listener.captions) {
            assertEquals("every report of a line has its index", 0, caption.getIndex());
        }
        assertTrue(settled.getEndMs() >= settled.getStartMs());
        assertTrue(settled.toString().contains("final"));

        assertEquals("de-DE", request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE));
        assertTrue(request.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false));
        assertFalse("the microphone needs no audio source",
                request.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE));
    }

    @Test
    public void captioningCarriesOnThroughSilenceWithTheNextLine() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        SpeechRecognizer recognizer = recognizer();
        shadowOf(recognizer).triggerOnResults(results("Hello"));
        restart();
        shadowOf(recognizer).triggerOnError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
        restart();
        shadowOf(recognizer).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH);
        restart();
        shadowOf(recognizer).triggerOnPartialResults(results("Are you"));
        // The phrase ends in an error before it settles; its words are kept as the line.
        shadowOf(recognizer).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH);
        restart();
        shadowOf(recognizer).triggerOnResults(results("there?"));

        assertTrue(captions.isRunning());
        assertSame("the recognizer is reused", recognizer, recognizer());
        assertTrue(listener.errors.isEmpty());
        assertEquals(0, listener.captions.get(0).getIndex());
        assertEquals("Are you", listener.captions.get(1).getText());
        assertEquals(1, listener.captions.get(1).getIndex());
        assertTrue(listener.captions.get(2).isFinal());
        assertEquals("Are you", listener.captions.get(2).getText());
        assertEquals("there?", listener.last().getText());
        assertEquals("silences between lines don't use up indexes", 2,
                listener.last().getIndex());
    }

    @Test
    public void aRecognizerThatNeverHearsAnythingIsGivenUpOn() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        SpeechRecognizer recognizer = recognizer();

        for (int i = 0; i <= LiveCaptions.MAX_CONSECUTIVE_FAILURES; i++) {
            shadowOf(recognizer).triggerOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
            restart();
        }

        assertEquals(Arrays.asList(LiveCaptions.ERROR_RECOGNIZER), listener.errors);
        assertFalse(captions.isRunning());
        assertTrue(shadowOf(recognizer).isDestroyed());
    }

    /**
     * The on-device recognizer can lack a language the default recognizer has, as the API 37
     * emulator's does, so the default one carries on, from the same audio.
     */
    @Test
    public void aLanguageTheOnDeviceRecognizerLacksIsHeardByTheDefaultOne() throws Exception {
        ComponentName service = new ComponentName(
                "com.example.speech", "com.example.speech.RecognitionService");
        ShadowPackageManager packageManager = shadowOf(context.getPackageManager());
        packageManager.addServiceIfNotPresent(service);
        packageManager.addIntentFilterForService(service,
                new IntentFilter(RecognitionService.SERVICE_INTERFACE));
        LiveCaptions captions = captions();
        captions.setTranslationLanguage(Locale.FRENCH);
        OutputStream audio = captions.start(pcm(16_000, AudioFormat.CHANNEL_IN_MONO));
        idle();
        SpeechRecognizer onDevice = recognizer();
        Intent request = shadowOf(onDevice).getLastRecognizerIntent();
        translations.ready();

        shadowOf(onDevice).triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
        idle();
        SpeechRecognizer fallback = recognizer();
        shadowOf(fallback).triggerOnResults(results("bonjour"));
        translations.next.answer(0, "hello");

        assertTrue(shadowOf(onDevice).isDestroyed());
        assertTrue("the default recognizer replaces it", fallback != onDevice);
        assertTrue(captions.isRunning());
        assertTrue("no failure is reported", listener.errors.isEmpty());
        assertSame("the same audio goes to the default recognizer",
                request.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE,
                        ParcelFileDescriptor.class),
                shadowOf(fallback).getLastRecognizerIntent().getParcelableExtra(
                        RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor.class));
        assertEquals("bonjour", listener.captions.get(0).getText());
        assertEquals("the translator made before the switch is kept", "hello",
                listener.last().getTranslation());
        assertFalse(translations.next.closed);
        audio.close();
        captions.stop();
    }

    @Test
    public void aRefusedMicrophoneOrMissingLanguageStopsCaptioning() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        shadowOf(recognizer()).triggerOnError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
        assertEquals(Arrays.asList(LiveCaptions.ERROR_PERMISSION), listener.errors);
        assertFalse(captions.isRunning());

        captions.start();
        idle();
        shadowOf(recognizer()).triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
        assertEquals(Arrays.asList(LiveCaptions.ERROR_PERMISSION,
                LiveCaptions.ERROR_LANGUAGE_UNAVAILABLE), listener.errors);
    }

    @Test
    public void linesAreTranslatedAfterTheyArriveAndOldTranslationsAreDropped() {
        LiveCaptions captions = captions();
        captions.setLanguage(Locale.ENGLISH);
        captions.setTranslationLanguage(Locale.JAPANESE);
        captions.start();
        idle();
        assertEquals(Locale.ENGLISH, translations.from);
        assertEquals(Locale.JAPANESE, translations.to);
        FakeTranslation translation = translations.next;
        translations.ready();
        assertEquals(Arrays.asList(true), listener.translationAvailable);

        SpeechRecognizer recognizer = recognizer();
        shadowOf(recognizer).triggerOnPartialResults(results("Good"));
        shadowOf(recognizer).triggerOnPartialResults(results("Good morning"));
        // The translation of the older words arrives late, and is dropped.
        translation.answer(0, "良い");
        assertEquals(2, listener.captions.size());
        translation.answer(1, "おはよう");
        assertEquals("おはよう", listener.last().getTranslation());
        assertEquals("Good morning", listener.last().getText());
        assertFalse(listener.last().isFinal());

        shadowOf(recognizer).triggerOnResults(results("Good morning."));
        restart();
        shadowOf(recognizer).triggerOnPartialResults(results("How"));
        // The settled line's translation arrives after the next line has begun, and still
        // reaches the line it belongs to.
        translation.answer(2, "おはようございます。");
        LiveCaption late = listener.last();
        assertEquals(0, late.getIndex());
        assertTrue(late.isFinal());
        assertEquals("おはようございます。", late.getTranslation());
        // But only once.
        translation.answer(2, "again");
        assertSame(late, listener.last());

        assertEquals(Arrays.asList(true, true, false, true), translation.replacing);
        captions.stop();
        assertTrue(translation.closed);
        translation.answer(3, "どう");
        assertSame("nothing is heard after stop", late, listener.last());
    }

    @Test
    public void withoutATranslatorLinesStillArrive() {
        translations.next = null;
        LiveCaptions captions = captions();
        captions.setTranslationLanguage(Locale.KOREAN);
        captions.start();
        idle();
        translations.ready();

        shadowOf(recognizer()).triggerOnResults(results("Hello"));

        assertEquals(Arrays.asList(false), listener.translationAvailable);
        assertEquals("Hello", listener.last().getText());
        assertNull(listener.last().getTranslation());
    }

    /**
     * Samsung's translation service lists no pairs, yet makes a translator for any and answers
     * every request with an error. So a translator is asked for only for a pair the service
     * lists, and onTranslationAvailable agrees with isTranslationSupported.
     */
    @Test
    public void aTranslatorIsAskedForOnlyForAPairTheServiceHolds() {
        List<Locale[]> asked = new ArrayList<>();
        List<Runnable> checks = new ArrayList<>();
        LiveCaptions captions = new LiveCaptions(context, LiveCaptions.whenReady(
                (ctx, from, to) -> {
                    asked.add(new Locale[] {from, to});
                    return false;
                }, translations, checks::add));
        captions.setOnLiveCaptionListener(listener);
        captions.setLanguage(Locale.ENGLISH);
        captions.setTranslationLanguage(new Locale("es"));
        captions.start();
        idle();
        assertTrue("the service is asked off the main thread", asked.isEmpty());
        assertEquals(1, checks.size());

        checks.get(0).run();
        idle();

        assertEquals(1, asked.size());
        assertEquals(Locale.ENGLISH, asked.get(0)[0]);
        assertEquals(new Locale("es"), asked.get(0)[1]);
        assertNull("no translator is asked for", translations.pending);
        assertEquals(Arrays.asList(false), listener.translationAvailable);
        shadowOf(recognizer()).triggerOnResults(results("Hello"));
        assertEquals("Hello", listener.last().getText());
        assertNull(listener.last().getTranslation());
    }

    @Test
    public void aPairTheServiceHoldsGetsATranslator() {
        LiveCaptions captions = new LiveCaptions(context, LiveCaptions.whenReady(
                (ctx, from, to) -> true, translations, Runnable::run));
        captions.setOnLiveCaptionListener(listener);
        captions.setTranslationLanguage(Locale.JAPANESE);
        captions.start();
        idle();
        assertEquals(Locale.JAPANESE, translations.to);

        translations.ready();

        assertEquals(Arrays.asList(true), listener.translationAvailable);
    }

    @Test
    public void aTranslatorReadyAfterStopIsLetGo() {
        LiveCaptions captions = captions();
        captions.setTranslationLanguage(Locale.FRENCH);
        captions.start();
        idle();
        captions.stop();

        translations.ready();

        assertTrue(translations.next.closed);
        assertTrue(listener.translationAvailable.isEmpty());
    }

    @Test
    public void stoppingLetsTheRecognizerGoAndHearsNothingMore() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        SpeechRecognizer recognizer = recognizer();
        shadowOf(recognizer).triggerOnResults(results("one"));

        captions.stop();
        restart();
        shadowOf(recognizer).triggerOnResults(results("two"));

        assertFalse(captions.isRunning());
        assertTrue(shadowOf(recognizer).isDestroyed());
        assertEquals(1, listener.captions.size());
        captions.stop();
    }

    @Test
    public void startingAgainStartsAFreshConversation() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        SpeechRecognizer first = recognizer();
        shadowOf(first).triggerOnResults(results("one"));

        captions.start();
        idle();
        SpeechRecognizer second = recognizer();
        shadowOf(second).triggerOnResults(results("uno"));

        assertTrue(shadowOf(first).isDestroyed());
        assertEquals("indexes count from the start of captioning", 0,
                listener.last().getIndex());
        assertEquals("uno", listener.last().getText());
    }

    /**
     * A recognizer reading the app's audio doesn't end a phrase on a pause, as the API 37
     * emulator's doesn't, so each phrase settles as a segment of one long session.
     */
    @Test
    public void theAppsAudioSettlesAPhraseAtATimeAsSegments() throws IOException {
        LiveCaptions captions = captions();
        OutputStream audio = captions.start(pcm(16_000, AudioFormat.CHANNEL_IN_MONO));
        idle();
        SpeechRecognizer recognizer = recognizer();

        shadowOf(recognizer).triggerOnPartialResults(results("Good"));
        shadowOf(recognizer).triggerOnSegmentResults(results("Good morning."));
        // A late partial of the phrase just settled, as the emulator's recognizer sends.
        shadowOf(recognizer).triggerOnPartialResults(results("good morning."));
        shadowOf(recognizer).triggerOnPartialResults(results("How are"));
        shadowOf(recognizer).triggerOnSegmentResults(results("  "));
        shadowOf(recognizer).triggerOnPartialResults(results("Fine"));
        audio.close();
        shadowOf(recognizer).triggerOnEndOfSegmentedSession();

        assertEquals(6, listener.captions.size());
        assertEquals("Good morning.", listener.captions.get(1).getText());
        assertTrue(listener.captions.get(1).isFinal());
        assertEquals(0, listener.captions.get(1).getIndex());
        // A segment with no words settles on the words it showed.
        assertEquals("How are", listener.captions.get(3).getText());
        assertTrue(listener.captions.get(3).isFinal());
        assertEquals(1, listener.captions.get(3).getIndex());
        // The end of the session settles the last words, and closed audio ends captioning.
        assertEquals("Fine", listener.last().getText());
        assertTrue(listener.last().isFinal());
        assertEquals(2, listener.last().getIndex());
        assertFalse(captions.isRunning());
        assertTrue(listener.errors.isEmpty());
    }


    /**
     * A write after captioning stops fails at once, rather than waiting on a pipe that a stopped
     * recognizer may hold open without reading, as the API 37 emulator's did.
     */
    @Test
    public void writingAfterCaptioningStopsFailsRatherThanHangs() throws IOException {
        LiveCaptions captions = captions();
        OutputStream audio = captions.start(pcm(16_000, AudioFormat.CHANNEL_IN_MONO));
        idle();
        audio.write(new byte[640]);

        captions.stop();

        long started = System.nanoTime();
        assertThrows(IOException.class, () -> audio.write(new byte[640]));
        assertTrue("the write waited", System.nanoTime() - started < 1_000_000_000L);
        audio.close();
        assertThrows(IOException.class, () -> audio.write(1));
    }

    @Test
    public void audioTheAppWritesInIsCaptionedUntilItIsClosed() throws IOException {
        LiveCaptions captions = captions();

        OutputStream audio = captions.start(pcm(48_000, AudioFormat.CHANNEL_IN_STEREO));
        idle();
        assertNotNull(audio);
        Intent request = shadowOf(recognizer()).getLastRecognizerIntent();
        assertNotNull(request.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE,
                ParcelFileDescriptor.class));
        assertEquals(AudioFormat.ENCODING_PCM_16BIT,
                request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, 0));
        assertEquals(48_000,
                request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0));
        assertEquals(2, request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 0));
        assertEquals(RecognizerIntent.EXTRA_AUDIO_SOURCE,
                request.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION));
        audio.write(new byte[] {1, 0, 2, 0});
        audio.write(3);

        shadowOf(recognizer()).triggerOnResults(results("from far away"));
        restart();
        assertTrue("a phrase is not the end of the audio", captions.isRunning());

        audio.close();
        shadowOf(recognizer()).triggerOnResults(results("goodbye"));

        assertEquals("goodbye", listener.last().getText());
        assertFalse("closing the audio ends captioning once it is heard", captions.isRunning());
        assertTrue(listener.errors.isEmpty());
    }

    /** Audio decoded for playback carries an output channel mask, which is read the same. */
    @Test
    public void aPlaybackChannelMaskIsReadForItsChannels() throws IOException {
        LiveCaptions captions = captions();

        OutputStream audio = captions.start(pcm(24_000, AudioFormat.CHANNEL_OUT_MONO));
        idle();

        Intent request = shadowOf(recognizer()).getLastRecognizerIntent();
        assertEquals(24_000,
                request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0));
        assertEquals(1, request.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 0));
        audio.close();
        captions.stop();
    }

    /**
     * A format the recognizers can't read is refused before anything stops: 16-bit PCM only,
     * with a sample rate, in one or two channels.
     */
    @Test
    public void aFormatTheRecognizersCantReadIsRefusedWithoutStopping() {
        LiveCaptions captions = captions();
        captions.start();
        idle();
        SpeechRecognizer running = recognizer();

        List<AudioFormat> refused = Arrays.asList(
                new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(16_000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                new AudioFormat.Builder()
                        .setSampleRate(16_000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(16_000)
                        .build(),
                pcm(16_000, AudioFormat.CHANNEL_OUT_5POINT1));
        for (AudioFormat format : refused) {
            assertThrows(format.toString(), IllegalArgumentException.class,
                    () -> captions.start(format));
        }
        idle();

        assertTrue("captioning already running carries on", captions.isRunning());
        assertSame(running, recognizer());
        assertFalse(shadowOf(running).isDestroyed());
        assertTrue(listener.errors.isEmpty());
        captions.stop();
    }

    @Test
    public void withNoRecognizerItSaysSo() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false);
        LiveCaptions captions = captions();

        assertFalse(LiveCaptions.isSupported(context));
        captions.start();
        idle();
        assertNull(captions.start(pcm(16_000, AudioFormat.CHANNEL_IN_MONO)));
        idle();

        assertEquals(Arrays.asList(LiveCaptions.ERROR_UNSUPPORTED,
                LiveCaptions.ERROR_UNSUPPORTED), listener.errors);
        assertFalse(captions.isRunning());
    }

    @Test
    public void theDeviceAnswersForTranslation() {
        // Robolectric has no translation service, so there is nothing to translate with.
        assertFalse(LiveCaptions.isTranslationSupported(context, Locale.ENGLISH, Locale.FRENCH));
        assertNull(LiveCaptions.getTranslationSettingsIntent(context));
        assertTrue(LiveCaptions.isSupported(context));
    }
}
