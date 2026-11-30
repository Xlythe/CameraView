package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.text.TextSelectionView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ML Kit's Latin model, bundled into this test, reading text for real: from a picture with known
 * words printed on it, and live from the camera on each backend.
 *
 * <p>What the camera sees on an emulator is a virtual room, so the live test asks only that
 * recognition runs and reports, on the main thread, on every backend. Reading known words is the
 * picture test's job.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class TextRecognitionDeviceTest {
    /** How long ML Kit is given to read a picture, its first run included. */
    private static final long RECOGNITION_SECONDS = 30;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Printed words come back as words, left to right, where they were printed. */
    @Test
    public void printedWordsAreReadWhereTheyAre() throws Exception {
        assertTrue(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_LATIN));
        Paint paint = textPaint();
        Bitmap page = printed("HELLO WORLD", paint);

        RecognizedText text = recognize(page);

        assertEquals("HELLO WORLD", text.getText().trim().toUpperCase(Locale.US));
        List<RecognizedText.Word> words = text.getBlocks().get(0).getLines().get(0).getWords();
        assertEquals(2, words.size());
        RectF hello = words.get(0).getBoundingBox();
        RectF world = words.get(1).getBoundingBox();
        assertTrue("left to right: " + hello + " then " + world, hello.right <= world.left + 4);
        float printedWidth = paint.measureText("HELLO WORLD");
        assertTrue("where it was printed: " + hello, hello.left >= 40 - 16
                && world.right <= 40 + printedWidth + 16);
        assertTrue(words.get(0).getConfidence() > 0);
    }

    /** The selection view over what was read copies it, as the user would. */
    @Test
    public void theSelectionViewCopiesWhatWasRead() throws Exception {
        RecognizedText text = recognize(printed("COPY THIS LINE", textPaint()));
        AtomicReference<String> copied = new AtomicReference<>();

        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                TextSelectionView view = new TextSelectionView(activity);
                activity.addContentView(view, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                view.setText(text);
                view.selectAll();
                view.copySelection();
                ClipboardManager clipboard = (ClipboardManager)
                        activity.getSystemService(Context.CLIPBOARD_SERVICE);
                copied.set(clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            });
        }

        assertEquals("COPY THIS LINE", copied.get().trim().toUpperCase(Locale.US));
    }

    /** Live recognition runs and reports on every backend, on the main thread. */
    @Test
    public void everyBackendReportsWhatItReads() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue(context.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_CAMERA_ANY));
        // Every backend reads YUV_420_888 frames to recognise text, which an emulator older than
        // API 29 dies filling (charlotte-vm-1's API 28 image exits on "Unknown format: 0x18").
        DeviceState.assumeYuvBuffersWork();
        for (CameraView.Backend backend : Arrays.asList(CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY)) {
            CameraView.setDefaultBackend(backend);
            assertTrue("the " + backend + " backend should report text", reportsText());
        }
    }

    /** Opens the camera, recognises until a report arrives, and closes it again. */
    private static boolean reportsText() throws Exception {
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch reported = new CountDownLatch(1);
        AtomicBoolean onMain = new AtomicBoolean();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                camera.open();
            });
            assertTrue("the camera should open", opened.await(15, TimeUnit.SECONDS));
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(activity.getCameraView()
                    .enterTextRecognizer(text -> {
                        onMain.set(android.os.Looper.myLooper()
                                == android.os.Looper.getMainLooper());
                        reported.countDown();
                    }, TextRecognizer.SCRIPT_LATIN)));
            assertTrue("recognition should start", started.get());
            boolean heard = reported.await(RECOGNITION_SECONDS, TimeUnit.SECONDS);
            scenario.onActivity(activity -> {
                activity.getCameraView().exitTextRecognizer();
                activity.getCameraView().close();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            return heard && onMain.get();
        }
    }

    @NonNull
    private static RecognizedText recognize(@NonNull Bitmap picture) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<RecognizedText> result = new AtomicReference<>();
        TextRecognizer.recognize(picture, TextRecognizer.SCRIPT_LATIN,
                new TextRecognizer.Callback() {
                    @Override
                    public void onTextRecognized(@NonNull RecognizedText text) {
                        result.set(text);
                        done.countDown();
                    }

                    @Override
                    public void onFailure() {
                        done.countDown();
                    }
                });
        assertTrue("ML Kit should answer", done.await(RECOGNITION_SECONDS, TimeUnit.SECONDS));
        assertNotNull("ML Kit should read the picture", result.get());
        return result.get();
    }

    @NonNull
    private static Paint textPaint() {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setTextSize(96);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        return paint;
    }

    /** Black words on white, printed 40 pixels in and down to a baseline at 160. */
    @NonNull
    private static Bitmap printed(@NonNull String words, @NonNull Paint paint) {
        Bitmap page = Bitmap.createBitmap(1200, 240, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(page);
        canvas.drawColor(Color.WHITE);
        canvas.drawText(words, 40, 160, paint);
        return page;
    }
}
