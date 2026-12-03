package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.media.AudioFormat;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.caption.LiveCaption;
import com.xlythe.view.camera.caption.LiveCaptions;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Live captions of the far side of a call: speech synthesized on the device is written in as it
 * would arrive over the network, at the pace it is spoken, so nothing of the room is heard.
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 33)
public class LiveCaptionDeviceTest {
    private static final String TAG = "LiveCaptionDeviceTest";

    /** Two phrases, with a pause between them as a call has, so captioning must carry on. */
    private static final String[] PHRASES = {
            "Good morning. The quick brown fox jumps over the lazy dog.",
            "And then it goes back to sleep."};

    /** 16-bit PCM speech from a WAV file. */
    private static final class Speech {
        /** The WAV file's bytes. */
        byte[] bytes;
        /** Where the samples start in the bytes. */
        int start;
        /** How many bytes of samples there are. */
        int length;
        /** Samples a second. */
        int rate;
        /** Channels in each frame. */
        int channels;
    }

    @Test
    public void wordsArriveWhileTheyAreSpokenAndSettle() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        assumeTrue("this device has no recognizer", LiveCaptions.isSupported(context));
        Speech first = speak(context, PHRASES[0], "live-speech-1.wav");
        Speech second = speak(context, PHRASES[1], "live-speech-2.wav");
        int rate = first.rate;
        int channels = first.channels;
        assertEquals(rate, second.rate);
        assertEquals(channels, second.channels);

        boolean translate = LiveCaptions.isTranslationSupported(context, Locale.US,
                new Locale("es"));
        Log.i(TAG, "translation from English to Spanish is "
                + (translate ? "" : "not ") + "on this device; settings at "
                + LiveCaptions.getTranslationSettingsIntent(context));

        List<LiveCaption> heard = Collections.synchronizedList(new ArrayList<>());
        List<Long> heardAt = Collections.synchronizedList(new ArrayList<>());
        List<Integer> errors = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch settled = new CountDownLatch(1);
        CountDownLatch settledTranslated = new CountDownLatch(1);
        AtomicReference<Boolean> translationAvailable = new AtomicReference<>();
        AtomicReference<LiveCaptions> captions = new AtomicReference<>();
        AtomicReference<OutputStream> audio = new AtomicReference<>();
        long[] startedAt = new long[1];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            LiveCaptions live = new LiveCaptions(context);
            live.setLanguage(Locale.US);
            // Asked for whether or not the device has the pair, so a device without it shows
            // the lines arriving untranslated, as onTranslationAvailable(false) promises.
            live.setTranslationLanguage(new Locale("es"));
            live.setOnLiveCaptionListener(new LiveCaptions.OnLiveCaptionListener() {
                @Override
                public void onLiveCaption(@NonNull LiveCaption caption) {
                    long at = System.currentTimeMillis() - startedAt[0];
                    Log.i(TAG, at + "ms " + caption);
                    heard.add(caption);
                    heardAt.add(at);
                    if (caption.isFinal() && caption.getText().toLowerCase(Locale.US)
                            .contains("sleep")) {
                        if (caption.getTranslation() == null) {
                            settled.countDown();
                        } else {
                            settledTranslated.countDown();
                        }
                    }
                }

                @Override
                public void onTranslationAvailable(boolean available) {
                    Log.i(TAG, "translation available: " + available);
                    translationAvailable.set(available);
                }

                @Override
                public void onFailed(int error) {
                    Log.i(TAG, "failed: " + error);
                    errors.add(error);
                    settled.countDown();
                }
            });
            startedAt[0] = System.currentTimeMillis();
            audio.set(live.start(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(channels == 1
                            ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO)
                    .build()));
            captions.set(live);
        });
        assertNotNull(audio.get());

        // Written at the pace it is spoken, as the far side of a call arrives: a phrase, a pause
        // long enough to end it, the next phrase, then silence for the recognizer to settle on.
        int chunk = rate * channels * 2 / 10;
        byte[] silence = new byte[chunk];
        try (OutputStream out = audio.get()) {
            write(out, first, chunk);
            for (int i = 0; i < 25; i++) {
                out.write(silence);
                Thread.sleep(100);
            }
            write(out, second, chunk);
            for (int i = 0; i < 20; i++) {
                out.write(silence);
                Thread.sleep(100);
            }
            assertTrue("the last words never settled", settled.await(60, TimeUnit.SECONDS));
            if (Boolean.TRUE.equals(translationAvailable.get())) {
                // The audio stays open while the settled line's translation is on its way;
                // closing it would end captioning, and drop the translation with it.
                assertTrue("the settled line was never translated",
                        settledTranslated.await(30, TimeUnit.SECONDS));
            }
        } catch (IOException e) {
            // Captioning that stopped closed its end of the pipe; why is asserted below.
            assertFalse("the audio could not be written: " + e, errors.isEmpty());
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> captions.get().stop());

        // A recognizer that lacks the language says so at once; asking downloads nothing.
        assumeTrue("no recognizer here has US English",
                !errors.contains(LiveCaptions.ERROR_LANGUAGE_UNAVAILABLE));
        assertTrue("captioning failed: " + errors, errors.isEmpty());
        boolean partialFirst = false;
        StringBuilder finals = new StringBuilder();
        for (LiveCaption caption : heard) {
            if (!caption.isFinal() && finals.length() == 0) {
                partialFirst = true;
            }
            if (caption.isFinal() && caption.getTranslation() == null) {
                finals.append(caption.getText().toLowerCase(Locale.US)).append(' ');
            }
        }
        assertTrue("words should arrive before the line settles: " + heard, partialFirst);
        int found = 0;
        for (String word : new String[] {"morning", "quick", "brown", "fox", "lazy", "dog",
                "sleep"}) {
            if (finals.toString().contains(word)) {
                found++;
            }
        }
        assertTrue("heard too little: " + finals, found >= 5);
        // The pause settles the first phrase as a line of its own, and the next phrase is heard
        // as the next line.
        Integer firstLine = null;
        Integer secondLine = null;
        for (LiveCaption caption : heard) {
            String text = caption.getText().toLowerCase(Locale.US);
            if (caption.isFinal() && text.contains("fox") && firstLine == null) {
                firstLine = caption.getIndex();
            }
            if (caption.isFinal() && text.contains("sleep")) {
                secondLine = caption.getIndex();
            }
        }
        assertNotNull("the first phrase never settled: " + heard, firstLine);
        assertNotNull("the second phrase never settled: " + heard, secondLine);
        assertTrue("the phrases should be lines of their own: " + heard, secondLine > firstLine);
        assertNotNull("onTranslationAvailable was never called", translationAvailable.get());
        Log.i(TAG, "isTranslationSupported " + translate + ", onTranslationAvailable "
                + translationAvailable.get());
        // A translator is made only for a pair the service lists: Samsung's makes one for any
        // pair, then answers every request with an error.
        assertEquals("isTranslationSupported and onTranslationAvailable disagree",
                translate, translationAvailable.get());
        if (translationAvailable.get()) {
            // Each translation lands on the line it translates: the same index, and the same
            // words, as a report of that line made before it.
            Long settledAt = null;
            Long translatedAt = null;
            for (int i = 0; i < heard.size(); i++) {
                LiveCaption caption = heard.get(i);
                if (caption.isFinal() && caption.getText().toLowerCase(Locale.US)
                        .contains("sleep")) {
                    if (caption.getTranslation() == null && settledAt == null) {
                        settledAt = heardAt.get(i);
                    } else if (caption.getTranslation() != null && translatedAt == null) {
                        translatedAt = heardAt.get(i);
                    }
                }
                if (caption.getTranslation() == null) {
                    continue;
                }
                boolean matched = false;
                for (int j = 0; j < i; j++) {
                    LiveCaption earlier = heard.get(j);
                    matched |= earlier.getIndex() == caption.getIndex()
                            && earlier.getText().equals(caption.getText())
                            && earlier.isFinal() == caption.isFinal()
                            && earlier.getTranslation() == null;
                }
                assertTrue("a translation landed on no line it translates: " + caption, matched);
            }
            assertNotNull(settledAt);
            assertNotNull(translatedAt);
            Log.i(TAG, "the settled line's translation arrived " + (translatedAt - settledAt)
                    + "ms after it settled");
        } else {
            for (LiveCaption caption : heard) {
                assertNull("no translator, so no translation: " + caption,
                        caption.getTranslation());
            }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                assertFalse(captions.get().isRunning()));
        assertEquals(0, errors.size());
    }

    /** Writes speech in at the pace it is spoken. */
    private static void write(OutputStream out, Speech speech, int chunk) throws Exception {
        for (int at = 0; at < speech.length; at += chunk) {
            out.write(speech.bytes, speech.start + at, Math.min(chunk, speech.length - at));
            Thread.sleep(100);
        }
    }

    /** Speaks text with the device's text-to-speech engine, and reads back its samples. */
    private static Speech speak(Context context, String text, String name) throws Exception {
        File wav = new File(context.getCacheDir(), name);
        synthesize(context, text, wav);
        Speech speech = new Speech();
        speech.bytes = Files.readAllBytes(wav.toPath());
        ByteBuffer header = ByteBuffer.wrap(speech.bytes).order(ByteOrder.LITTLE_ENDIAN);
        speech.channels = header.getShort(22);
        speech.rate = header.getInt(24);
        int at = 12;
        while (at + 8 <= speech.bytes.length) {
            String id = new String(speech.bytes, at, 4, StandardCharsets.US_ASCII);
            int size = header.getInt(at + 4);
            if (id.equals("data")) {
                speech.length = Math.min(size, speech.bytes.length - at - 8);
                speech.start = at + 8;
                break;
            }
            at += 8 + size;
        }
        assertTrue("no speech was synthesized", speech.length > 0);
        return speech;
    }

    private static void synthesize(Context context, String text, File wav) throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Integer> status = new AtomicReference<>();
        AtomicReference<TextToSpeech> engine = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                engine.set(new TextToSpeech(context, code -> {
                    status.set(code);
                    ready.countDown();
                })));
        assertTrue(ready.await(30, TimeUnit.SECONDS));
        assumeTrue("no text-to-speech engine", status.get() == TextToSpeech.SUCCESS);
        TextToSpeech tts = engine.get();
        try {
            tts.setLanguage(Locale.US);
            Voice voice = tts.getVoice();
            assumeTrue("the voice isn't installed, and this test downloads nothing",
                    voice != null && !voice.getFeatures().contains(
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED));
            CountDownLatch written = new CountDownLatch(1);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) {
                    written.countDown();
                }
                @Override public void onError(String utteranceId) {
                    written.countDown();
                }
            });
            assertEquals(TextToSpeech.SUCCESS,
                    tts.synthesizeToFile(text, new Bundle(), wav, "speech"));
            assertTrue(written.await(60, TimeUnit.SECONDS));
            assertTrue("no speech was written", wav.length() > 44);
        } finally {
            tts.shutdown();
        }
    }
}
