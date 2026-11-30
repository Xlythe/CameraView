package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.caption.CaptionFormat;
import com.xlythe.view.camera.caption.Captions;
import com.xlythe.view.camera.caption.SpeechTranscriber;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording of speech transcribed by the device's own recognizer. The speech is synthesized on
 * the device, so nothing of the room is heard, and encoded to AAC in an MP4, as a recording is.
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 33)
public class TranscriptionDeviceTest {
    private static final String TAG = "TranscriptionDeviceTest";

    /** Said slowly enough, with a pause, to span more than one window. */
    private static final String SPEECH = "The quick brown fox jumps over the lazy dog. "
            + "Then the fox runs into the forest and the dog goes back to sleep. "
            + "Captions are written beside the recording, and the recording is never touched.";

    @Test
    public void aRecordingOfSpeechIsCaptionedBesideIt() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        assumeTrue("this device has no recognizer to transcribe with",
                SpeechTranscriber.isSupported(context));
        assumeTrue("the recognizer doesn't have US English, and this test downloads nothing",
                recognizerHasUsEnglish(context));
        File directory = new File(context.getExternalFilesDir(null), "transcription");
        assertTrue(directory.isDirectory() || directory.mkdirs());
        File wav = new File(directory, "speech.wav");
        File recording = new File(directory, "speech.mp4");
        synthesize(context, SPEECH, wav);
        encode(wav, recording);
        byte[] before = Files.readAllBytes(recording.toPath());

        AtomicReference<Captions> captions = new AtomicReference<>();
        AtomicReference<Integer> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            SpeechTranscriber transcriber = new SpeechTranscriber(context, recording);
            transcriber.setLanguage(Locale.US);
            transcriber.setOnTranscribedListener(new SpeechTranscriber.OnTranscribedListener() {
                @Override
                public void onProgress(float progress) {
                    Log.i(TAG, "progress " + progress);
                }

                @Override
                public void onTranscribed(Captions transcribed) {
                    captions.set(transcribed);
                    done.countDown();
                }

                @Override
                public void onFailed(int code) {
                    error.set(code);
                    done.countDown();
                }
            });
            transcriber.start();
        });
        assertTrue("the transcription never finished", done.await(5, TimeUnit.MINUTES));
        assertNull("the transcription failed", error.get());
        assertNotNull(captions.get());

        File sidecar = Captions.sidecarFor(recording, CaptionFormat.SUB_RIP);
        captions.get().write(sidecar, CaptionFormat.SUB_RIP);
        String srt = new String(Files.readAllBytes(sidecar.toPath()), StandardCharsets.UTF_8);
        Log.i(TAG, "captions:\n" + srt);
        assertEquals(new File(directory, "speech.srt"), sidecar);
        assertTrue(srt.startsWith("1\n00:00:"));

        StringBuilder heard = new StringBuilder();
        long previousEnd = 0;
        for (Captions.Cue cue : captions.get().getCues()) {
            heard.append(cue.getText().toLowerCase(Locale.US)).append(' ');
            assertTrue("cues overlap: " + captions.get(), cue.getStartMs() >= previousEnd);
            previousEnd = cue.getEndMs();
        }
        int found = 0;
        for (String word : new String[] {"quick", "brown", "fox", "lazy", "dog", "forest",
                "sleep", "captions", "recording"}) {
            if (heard.toString().contains(word)) {
                found++;
            }
        }
        assertTrue("heard too little of what was said: " + heard, found >= 6);
        assertTrue("the recording was changed",
                java.util.Arrays.equals(before, Files.readAllBytes(recording.toPath())));
    }

    /** Whether the recognizer the transcriber uses has US English, on the device or online. */
    private static boolean recognizerHasUsEnglish(Context context) throws InterruptedException {
        CountDownLatch answered = new CountDownLatch(1);
        AtomicReference<RecognitionSupport> support = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            SpeechRecognizer recognizer = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                    ? SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    : SpeechRecognizer.createSpeechRecognizer(context);
            recognizer.checkRecognitionSupport(
                    new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US"),
                    context.getMainExecutor(), new RecognitionSupportCallback() {
                        @Override
                        public void onSupportResult(RecognitionSupport result) {
                            support.set(result);
                            recognizer.destroy();
                            answered.countDown();
                        }

                        @Override
                        public void onError(int error) {
                            Log.i(TAG, "checkRecognitionSupport failed: " + error);
                            recognizer.destroy();
                            answered.countDown();
                        }
                    });
        });
        assertTrue(answered.await(30, TimeUnit.SECONDS));
        RecognitionSupport result = support.get();
        if (result == null) {
            return false;
        }
        Log.i(TAG, "recognizer languages: installed " + result.getInstalledOnDeviceLanguages()
                + ", supported " + result.getSupportedOnDeviceLanguages()
                + ", pending " + result.getPendingOnDeviceLanguages()
                + ", online " + result.getOnlineLanguages());
        return containsUsEnglish(result.getInstalledOnDeviceLanguages())
                || containsUsEnglish(result.getOnlineLanguages());
    }

    private static boolean containsUsEnglish(List<String> languages) {
        for (String language : languages) {
            if (language.equalsIgnoreCase("en-US") || language.equalsIgnoreCase("en")) {
                return true;
            }
        }
        return false;
    }

    /** Speaks text into a WAV file with the device's text-to-speech engine. */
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
        assumeTrue("this device has no text-to-speech engine",
                status.get() == TextToSpeech.SUCCESS);
        TextToSpeech tts = engine.get();
        try {
            tts.setLanguage(Locale.US);
            Voice voice = tts.getVoice();
            Log.i(TAG, "voice " + voice);
            assumeTrue("the voice isn't installed, and this test downloads nothing",
                    voice != null && !voice.getFeatures().contains(
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED));
            tts.setSpeechRate(0.9f);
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

    /** Encodes a 16-bit PCM WAV to AAC in an MP4. */
    private static void encode(File wav, File mp4) throws IOException {
        byte[] bytes = Files.readAllBytes(wav.toPath());
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int channels = header.getShort(22);
        int rate = header.getInt(24);
        int dataStart = 12;
        int dataLength = 0;
        while (dataStart + 8 <= bytes.length) {
            String id = new String(bytes, dataStart, 4, StandardCharsets.US_ASCII);
            int size = header.getInt(dataStart + 4);
            if (id.equals("data")) {
                dataLength = Math.min(size, bytes.length - dataStart - 8);
                dataStart += 8;
                break;
            }
            dataStart += 8 + size;
        }
        assertTrue("the WAV has no samples", dataLength > 0);
        Log.i(TAG, "speech: " + rate + " Hz, " + channels + " channels, "
                + dataLength / 2 / channels * 1000L / rate + " ms");

        AacFixtures.encode(bytes, dataStart, dataLength, rate, channels, mp4);
    }
}
