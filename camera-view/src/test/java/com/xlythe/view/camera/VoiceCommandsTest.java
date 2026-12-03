package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowSpeechRecognizer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Voice commands: what counts as hearing a phrase, and how listening carries on through silence,
 * failures and the recognizer going away.
 *
 * <p>The recognizer is Robolectric's stand-in for the platform's, which takes the place of the
 * recognition service and lets the test say what was heard. A recognizer service is registered
 * so the device has one to offer.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class VoiceCommandsTest {
    /** What the app listens for, in the order it gave them. */
    private static final List<String> PHRASES = Arrays.asList("Cheese", "Record video");

    private Application context;
    /** The phrases the listener heard, in order. */
    private final List<String> heard = new ArrayList<>();
    /** How many times listening stopped by itself. */
    private int stoppedByItself;
    /** For each recognizer made, whether it was the on-device one. */
    private final List<Boolean> made = new ArrayList<>();
    /** Each recognizer made, in order. */
    private final List<SpeechRecognizer> recognizers = new ArrayList<>();
    private VoiceCommands voice;

    @Before
    public void setUp() throws Exception {
        ShadowSpeechRecognizer.reset();
        // Robolectric offers an on-device recognizer from API 31 unless told otherwise; the
        // tests that want one ask for it.
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false);
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO);
        ComponentName service = new ComponentName("com.example.speech", "com.example.speech.Recognizer");
        ShadowPackageManager packages = Shadows.shadowOf(context.getPackageManager());
        packages.addServiceIfNotPresent(service);
        packages.addIntentFilterForService(service,
                new IntentFilter(RecognitionService.SERVICE_INTERFACE));
        voice = newVoiceCommands(PHRASES);
    }

    @Test
    public void wordsCompareWhateverTheirCaseAndPunctuation() {
        assertEquals("say cheese", VoiceCommands.normalize("Say, CHEESE!", Locale.US));
        assertEquals("record video", VoiceCommands.normalize("  record -- video. ", Locale.US));
        assertTrue(VoiceCommands.containsPhrase("say cheese please", "cheese"));
        assertTrue(VoiceCommands.containsPhrase("cheese", "cheese"));
        assertTrue(VoiceCommands.containsPhrase("ok record video now", "record video"));
    }

    @Test
    public void onlyWholeWordsAreAPhrase() {
        assertFalse(VoiceCommands.containsPhrase("cheesecake", "cheese"));
        assertFalse(VoiceCommands.containsPhrase("cream cheeses", "cheese"));
        assertFalse(VoiceCommands.containsPhrase("record the video", "record video"));
        assertTrue("a later whole word counts though an earlier part-word did not",
                VoiceCommands.containsPhrase("cheesecake and cheese", "cheese"));
    }

    @Test
    public void inScriptsWithoutSpacesAnyRunOfThePhraseCounts() {
        assertTrue(VoiceCommands.containsPhrase(
                VoiceCommands.normalize("はい、チーズ", Locale.JAPAN), "チーズ"));
        assertTrue(VoiceCommands.containsPhrase("はいチーズ", "チーズ"));
        assertTrue(VoiceCommands.containsPhrase("一二三茄子", "茄子"));
        assertFalse("but a Latin word still has to stand alone",
                VoiceCommands.containsPhrase("チーズcheesecake", "cheese"));
    }

    @Test
    public void aPhraseNeedsAWordInIt() {
        assertThrows(IllegalArgumentException.class,
                () -> newVoiceCommands(Collections.emptyList()));
        assertThrows(IllegalArgumentException.class,
                () -> newVoiceCommands(Arrays.asList("cheese", " ?! ")));
    }

    @Test
    public void withoutTheMicrophoneItDoesNotListen() {
        Shadows.shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);

        assertFalse(voice.start());
        assertFalse(voice.isListening());
        assertTrue(made.isEmpty());
    }

    @Test
    public void withoutARecognizerItDoesNotListen() {
        Shadows.shadowOf(context.getPackageManager())
                .removeService(new ComponentName("com.example.speech",
                        "com.example.speech.Recognizer"));

        assertFalse(VoiceCommands.isAvailable(context));
        assertFalse(voice.start());
        assertFalse(voice.isListening());
    }

    @Test
    public void itAsksForWhatItNeeds() {
        assertTrue(voice.start());
        idle();

        Intent intent = shadow().getLastRecognizerIntent();
        assertNotNull(intent);
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.getAction());
        assertTrue("partial results let a phrase be heard as it is said",
                intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false));
        assertTrue(intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false));
        if (Build.VERSION.SDK_INT >= 33) {
            assertEquals(PHRASES,
                    intent.getStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS));
        }
        assertEquals(Collections.singletonList(false), made);
    }

    @Test
    public void aPhraseIsReportedAsGivenAndOnlyOnce() {
        voice.start();
        idle();

        shadow().triggerOnPartialResults(results("say cheese"));
        // The session's own final result repeats it, and arrives before the next session.
        shadow().triggerOnResults(results("say cheese"));

        assertEquals(Collections.singletonList("Cheese"), heard);
        assertTrue("it keeps listening", voice.isListening());
    }

    @Test
    public void itListensAgainAfterAPhrase() {
        voice.start();
        idle();
        Intent first = shadow().getLastRecognizerIntent();

        shadow().triggerOnResults(results("cheese"));
        idle();
        assertNotSame("a new session started", first, shadow().getLastRecognizerIntent());

        shadow().triggerOnResults(results("now record video"));
        assertEquals(Arrays.asList("Cheese", "Record video"), heard);
    }

    @Test
    public void theFirstPhraseGivenWinsWhenSeveralAreHeard() {
        voice.start();
        idle();

        shadow().triggerOnResults(results("record video", "cheese"));

        assertEquals(Collections.singletonList("Cheese"), heard);
    }

    @Test
    public void anythingElseSaidIsIgnoredAndListeningCarriesOn() {
        voice.start();
        idle();
        Intent first = shadow().getLastRecognizerIntent();

        shadow().triggerOnPartialResults(results("what a nice"));
        shadow().triggerOnResults(results("what a nice cheesecake"));
        idle();

        assertTrue(heard.isEmpty());
        assertNotSame(first, shadow().getLastRecognizerIntent());
        assertEquals("the same recognizer is used again", 1, made.size());
    }

    @Test
    public void silenceIsTheOrdinaryEndOfASession() {
        voice.start();
        idle();
        Intent first = shadow().getLastRecognizerIntent();

        shadow().triggerOnError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
        idle();
        Intent second = shadow().getLastRecognizerIntent();
        assertNotSame(first, second);

        shadow().triggerOnError(SpeechRecognizer.ERROR_NO_MATCH);
        idle();
        assertNotSame(second, shadow().getLastRecognizerIntent());
        assertTrue(voice.isListening());
    }

    @Test
    public void aBusyMicrophoneIsTriedAgainLaterAndLaterStill() {
        voice.start();
        idle();
        Intent first = shadow().getLastRecognizerIntent();

        shadow().triggerOnError(SpeechRecognizer.ERROR_AUDIO);
        idleFor(VoiceCommands.FIRST_RETRY_MILLIS - 1);
        assertSame("it waits before trying again", first, shadow().getLastRecognizerIntent());
        idleFor(1);
        Intent second = shadow().getLastRecognizerIntent();
        assertNotSame(first, second);

        shadow().triggerOnError(SpeechRecognizer.ERROR_AUDIO);
        idleFor(VoiceCommands.FIRST_RETRY_MILLIS);
        assertSame("the second wait is longer", second, shadow().getLastRecognizerIntent());
        idleFor(VoiceCommands.FIRST_RETRY_MILLIS);
        assertNotSame(second, shadow().getLastRecognizerIntent());
        assertTrue(voice.isListening());
    }

    @Test
    public void theWaitsStopGrowing() {
        voice.start();
        idle();

        for (int i = 0; i < 10; i++) {
            Intent before = shadow().getLastRecognizerIntent();
            shadow().triggerOnError(SpeechRecognizer.ERROR_NETWORK);
            idleFor(VoiceCommands.MAX_RETRY_MILLIS);
            assertNotSame("attempt " + i + " came within the longest wait",
                    before, shadow().getLastRecognizerIntent());
        }
    }

    @Test
    public void aBusyRecognizerIsReplaced() {
        voice.start();
        idle();
        SpeechRecognizer first = recognizers.get(0);

        shadow().triggerOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
        idleFor(VoiceCommands.FIRST_RETRY_MILLIS);

        assertEquals(2, recognizers.size());
        assertTrue("the old one is let go",
                ((ShadowSpeechRecognizer) Shadow.extract(first)).isDestroyed());
        shadow().triggerOnResults(results("cheese"));
        assertEquals(Collections.singletonList("Cheese"), heard);
    }

    @Test
    public void losingTheMicrophonePermissionStopsItAndSaysSo() {
        voice.start();
        idle();
        SpeechRecognizer recognizer = recognizers.get(0);

        shadow().triggerOnError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
        idleFor(VoiceCommands.MAX_RETRY_MILLIS);

        assertFalse(voice.isListening());
        assertEquals(1, stoppedByItself);
        assertTrue(((ShadowSpeechRecognizer) Shadow.extract(recognizer)).isDestroyed());
        assertEquals("nothing tried again", 1, recognizers.size());
    }

    @Test
    public void aLanguageNoRecognizerKnowsStopsIt() {
        voice.start();
        idle();

        shadow().triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED);
        idleFor(VoiceCommands.MAX_RETRY_MILLIS);

        assertFalse(voice.isListening());
        assertEquals(1, stoppedByItself);
    }

    @Test
    public void theRecognizerOnTheDeviceIsPreferred() {
        assumeTrue(Build.VERSION.SDK_INT >= 31);
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true);

        voice.start();
        idle();

        assertEquals(Collections.singletonList(true), made);
    }

    @Test
    public void aLanguageTheDeviceLacksFallsBackToTheDefaultRecognizer() {
        assumeTrue(Build.VERSION.SDK_INT >= 31);
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true);
        voice.start();
        idle();

        shadow().triggerOnError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
        idle();

        assertEquals(Arrays.asList(true, false), made);
        assertTrue(voice.isListening());
        assertEquals(0, stoppedByItself);
        shadow().triggerOnResults(results("cheese"));
        assertEquals(Collections.singletonList("Cheese"), heard);
        idle();

        // And it does not go back to the one that turned the language down.
        shadow().triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED);
        idleFor(VoiceCommands.MAX_RETRY_MILLIS);
        assertEquals(Arrays.asList(true, false, false), made);
    }

    @Test
    public void stoppingLetsTheMicrophoneGoAndHearsNothingMore() {
        voice.start();
        idle();
        SpeechRecognizer recognizer = recognizers.get(0);
        ShadowSpeechRecognizer stopped = Shadow.extract(recognizer);

        voice.stop();
        stopped.triggerOnResults(results("cheese"));
        idleFor(VoiceCommands.MAX_RETRY_MILLIS);

        assertFalse(voice.isListening());
        assertTrue(stopped.isDestroyed());
        assertTrue("a result that was on its way is dropped", heard.isEmpty());
        assertEquals("stopping is not stopping by itself", 0, stoppedByItself);
        assertEquals(1, recognizers.size());
    }

    @Test
    public void aStopFromTheListenerIsHonoured() {
        voice = newVoiceCommands(PHRASES, phrase -> {
            heard.add(phrase);
            // As an app does before it records.
            voice.stop();
        });
        voice.start();
        idle();

        shadow().triggerOnResults(results("record video"));
        idleFor(VoiceCommands.MAX_RETRY_MILLIS);

        assertEquals(Collections.singletonList("Record video"), heard);
        assertFalse(voice.isListening());
        assertEquals(1, recognizers.size());
        assertTrue(((ShadowSpeechRecognizer) Shadow.extract(recognizers.get(0))).isDestroyed());
    }

    @Test
    public void itCanBeStartedAgain() {
        voice.start();
        idle();
        voice.stop();

        assertTrue(voice.start());
        idle();
        shadow().triggerOnResults(results("cheese"));

        assertEquals(Collections.singletonList("Cheese"), heard);
        assertEquals(2, recognizers.size());
    }

    @Test
    public void startingTwiceIsStartingOnce() {
        assertTrue(voice.start());
        assertTrue(voice.start());
        idle();

        assertEquals(1, recognizers.size());
    }

    @Test
    public void thePhrasesAreKeptAsGiven() {
        assertEquals(PHRASES, voice.getPhrases());
    }

    private VoiceCommands newVoiceCommands(List<String> phrases) {
        return newVoiceCommands(phrases, heard::add);
    }

    private VoiceCommands newVoiceCommands(List<String> phrases,
            PhraseListener onPhrase) {
        return new VoiceCommands(context, phrases, new VoiceCommands.Listener() {
            @Override
            public void onPhraseHeard(String phrase) {
                onPhrase.onPhraseHeard(phrase);
            }

            @Override
            public void onListeningStopped() {
                stoppedByItself++;
            }
        }, this::makeRecognizer);
    }

    /** The phrase half of {@link VoiceCommands.Listener}, for a lambda. */
    private interface PhraseListener {
        void onPhraseHeard(String phrase);
    }

    /** Makes the recognizer the platform would, and notes which. */
    private SpeechRecognizer makeRecognizer(Context context, boolean onDevice) {
        made.add(onDevice);
        SpeechRecognizer recognizer = onDevice && Build.VERSION.SDK_INT >= 31
                ? SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                : SpeechRecognizer.createSpeechRecognizer(context);
        recognizers.add(recognizer);
        return recognizer;
    }

    /** The stand-in for the newest recognizer. */
    private ShadowSpeechRecognizer shadow() {
        return Shadow.extract(recognizers.get(recognizers.size() - 1));
    }

    /** What a recognizer hands back: its guesses at what was said. */
    private static Bundle results(String... guesses) {
        Bundle bundle = new Bundle();
        bundle.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION,
                new ArrayList<>(Arrays.asList(guesses)));
        return bundle;
    }

    private static void idle() {
        ShadowLooper looper = Shadows.shadowOf(Looper.getMainLooper());
        looper.idle();
    }

    private static void idleFor(long millis) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }
}
