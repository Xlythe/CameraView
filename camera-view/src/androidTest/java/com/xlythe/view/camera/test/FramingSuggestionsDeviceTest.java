package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.Suggestion;
import com.xlythe.view.camera.WifiNetwork;
import com.xlythe.view.camera.text.RecognizedText;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Detections on the real pipeline, on each backend: the code on the wall in front of the camera
 * is suggested where it shows, and so is the text on a page there, a picture takes no longer with
 * detections on than off, detections carry on across the camera closing and the lens switching,
 * and a document is offered as what is in view now when the camera turns from a page to a card.
 *
 * <p>Seeing the code needs one in front of the camera, so those tests run only when told what it
 * says, with {@code -e barcodeValue <what it says>}: on an emulator whose virtual scene has the
 * code as its wall poster, with the scene's camera pointed at it. Without that they are skipped,
 * saying so. The text tests likewise need {@code -e textValue <a word on the page>}, and
 * {@code -e wifiSsid <the network's name>} where the page is a Wi-Fi sticker. The turn needs
 * someone to turn the camera: run with {@code -e turnToCard true}, and aim the scene's camera at
 * a page whenever the log says {@code wants the page}, and at a card whenever it says
 * {@code wants the card}. Each suggestion seen is drawn over the preview and kept under the app's
 * external files, in {@code frames}.</p>
 */
@RunWith(Parameterized.class)
public final class FramingSuggestionsDeviceTest {
    private static final String TAG = "FramingSuggestions";

    /** The instrumentation argument naming what the code in front of the camera says. */
    private static final String VALUE_ARGUMENT = "barcodeValue";

    /** The instrumentation argument naming a word on the page in front of the camera. */
    private static final String TEXT_ARGUMENT = "textValue";

    /** The instrumentation argument naming the Wi-Fi network the page in front of it names. */
    private static final String WIFI_ARGUMENT = "wifiSsid";

    /** The instrumentation argument saying the camera will be turned from a page to a card. */
    private static final String TURN_ARGUMENT = "turnToCard";

    /**
     * How long the page is held in view before the turn: long enough that a document named by
     * every frame it was ever seen in would stay a page for as long again.
     */
    private static final long PAGE_MILLIS = 10_000;

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a code may take to be suggested. An emulator's ML Kit is slow to start. */
    private static final long FIND_SECONDS = 90;

    /** Pictures taken each way to compare. */
    private static final int PICTURES = 5;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public FramingSuggestionsDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The code on the wall is suggested once, with what it says, where it shows. */
    @Test
    public void theCodeInFrontOfTheCameraIsSuggestedWhereItShows() throws Exception {
        String expected = expectedValue();
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            int supported = onMain(() -> camera.setDetections(
                    Suggestion.BARCODE | Suggestion.DOCUMENT));
            Assume.assumeTrue("ML Kit cannot read codes here",
                    (supported & Suggestion.BARCODE) != 0);
            long started = SystemClock.uptimeMillis();
            Suggestion code = awaitCode(camera, expected);
            Log.i(TAG, backend + " suggested the code after "
                    + (SystemClock.uptimeMillis() - started) + " ms: " + code
                    + "; everything in view: " + onMain(camera::getSuggestions));
            assertNotNull(backend + " never suggested " + expected, code);
            // A code at the preview's edge can have a corner just past it; its middle is on it.
            int[] size = onMain(() -> new int[] {camera.getWidth(), camera.getHeight()});
            float x = 0;
            float y = 0;
            for (PointF corner : code.getCorners()) {
                x += corner.x / 4;
                y += corner.y / 4;
            }
            assertTrue(backend + " put the code off the view, at " + x + ", " + y,
                    x >= 0 && y >= 0 && x <= size[0] && y <= size[1]);
            keepWithOutlines(camera, "suggestions-" + backend);
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * The text on the page on the wall is suggested once, read off the page, with the network it
     * names, where the page shows; and with text the only detection, read wherever it is.
     */
    @Test
    public void theTextInFrontOfTheCameraIsSuggestedWhereItShows() throws Exception {
        String word = argument(TEXT_ARGUMENT);
        String ssid = InstrumentationRegistry.getArguments().getString(WIFI_ARGUMENT);
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            int supported = onMain(() -> camera.setDetections(
                    Suggestion.DOCUMENT | Suggestion.TEXT));
            Assume.assumeTrue("ML Kit cannot read text here",
                    (supported & Suggestion.TEXT) != 0);
            long started = SystemClock.uptimeMillis();
            Suggestion text = awaitText(camera, word, ssid);
            long took = SystemClock.uptimeMillis() - started;
            assertNotNull(backend + " never suggested text saying " + word
                    + (ssid == null ? "" : " naming " + ssid) + "; last in view: "
                    + describe(onMain(camera::getSuggestions)), text);
            Log.i(TAG, backend + " suggested the page's text after " + took + " ms: " + text
                    + " reading \"" + text.getText().getText().replace('\n', '|') + "\"");
            assertTrue("text is read off the page: " + text,
                    text.getDocumentType() != Suggestion.DOCUMENT_NONE);
            assertOnTheView(camera, text);
            keepWithOutlines(camera, "text-" + backend);

            onMain(() -> camera.setDetections(Suggestion.TEXT));
            Suggestion anywhere = awaitText(camera, word, ssid);
            assertNotNull(backend + " never suggested the text with text alone asked for; last"
                    + " in view: " + describe(onMain(camera::getSuggestions)), anywhere);
            Log.i(TAG, backend + " suggested the text alone: " + anywhere);
            keepWithOutlines(camera, "text-alone-" + backend);
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * Turned straight from a page to a card, the document in view is offered as a card in less
     * than half the time the page was in view, as the frames since the turn name it.
     */
    @Test
    public void aDocumentIsOfferedAsWhatIsInViewNow() throws Exception {
        Assume.assumeTrue("needs the camera turned from a page to a card: run with -e "
                        + TURN_ARGUMENT + " true",
                Boolean.parseBoolean(InstrumentationRegistry.getArguments().getString(
                        TURN_ARGUMENT)));
        Log.i(TAG, backend + " wants the page");
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            int supported = onMain(() -> camera.setDetections(Suggestion.DOCUMENT));
            Assume.assumeTrue("documents cannot be found here",
                    (supported & Suggestion.DOCUMENT) != 0);
            Suggestion page = awaitDocument(camera, Suggestion.DOCUMENT_PAGE, FIND_SECONDS);
            assertNotNull(backend + " never offered the page; last in view: "
                    + onMain(camera::getSuggestions), page);
            Thread.sleep(PAGE_MILLIS);
            Log.i(TAG, backend + " held the page: " + onMain(camera::getSuggestions));

            Log.i(TAG, backend + " wants the card");
            long turned = SystemClock.uptimeMillis();
            Suggestion card = awaitDocument(camera, Suggestion.DOCUMENT_CARD,
                    TimeUnit.MILLISECONDS.toSeconds(PAGE_MILLIS * 2));
            long took = SystemClock.uptimeMillis() - turned;
            Log.i(TAG, backend + " offered the card as a card " + took
                    + " ms after asking for the turn: " + card);
            assertNotNull(backend + " never offered the card as a card; last in view: "
                    + onMain(camera::getSuggestions), card);
            keepWithOutlines(camera, "card-" + backend);
            assertTrue(backend + " took " + took + " ms to name the card, after "
                    + PAGE_MILLIS + " ms on the page", took < PAGE_MILLIS / 2);
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * A picture takes as long with detections on as off, from the call to the file, since
     * analysis holds off while it is taken. The times are logged for the record, and held to the
     * bound on a phone.
     */
    @Test
    public void aPictureTakesNoLongerWithDetectionsOn() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            // A first picture warms the pipeline up, so neither side pays for it.
            takePicture(camera);
            long off = medianPictureMillis(camera);
            // Text too, which on a page in view is read as well, the slowest of the three.
            onMain(() -> camera.setDetections(
                    Suggestion.BARCODE | Suggestion.DOCUMENT | Suggestion.TEXT));
            Thread.sleep(2_000);
            long on = medianPictureMillis(camera);
            onMain(() -> camera.setDetections(0));
            Log.i(TAG, String.format(Locale.US, "%s picture, call to file: %d ms off, %d ms on",
                    backend, off, on));
            scenario.onActivity(activity -> activity.getCameraView().close());
            // An emulator renders every camera stream in software, so the frames analysis reads
            // cost it CPU that a phone's ISP spends instead; the bound is a phone's.
            Assume.assumeFalse("an emulator's software camera pays for every stream",
                    DeviceState.isEmulator());
            assertTrue(backend + " pictures took " + on + " ms with detections, " + off
                    + " ms without", on <= off * 13 / 10 + 150);
        }
    }

    /** Detections carry on after the camera closes and opens again, and after a lens switch. */
    @Test
    public void detectionsCarryOnAcrossACloseAndALensSwitch() throws Exception {
        String expected = expectedValue();
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            int supported = onMain(() -> camera.setDetections(Suggestion.BARCODE));
            Assume.assumeTrue("ML Kit cannot read codes here",
                    (supported & Suggestion.BARCODE) != 0);
            assertNotNull(backend + " never suggested the code", awaitCode(camera, expected));

            onMain(camera::close);
            Thread.sleep(500);
            assertTrue("closing forgets what was in view",
                    onMain(camera::getSuggestions).isEmpty());
            awaitOpen(camera);
            assertNotNull(backend + " never suggested the code after reopening",
                    awaitCode(camera, expected));

            if (onMain(camera::hasFrontFacingCamera)) {
                onMain(camera::toggleCamera);
                Thread.sleep(3_000);
                onMain(camera::toggleCamera);
                awaitOpen(camera);
                assertNotNull(backend + " never suggested the code after switching back",
                        awaitCode(camera, expected));
            }
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    @NonNull
    private static String expectedValue() {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String expected = arguments.getString(VALUE_ARGUMENT);
        Assume.assumeTrue("needs a code in front of the camera: run with -e " + VALUE_ARGUMENT
                + " and what it says", expected != null && !expected.isEmpty());
        return expected;
    }

    /** An instrumentation argument, skipping the test where it isn't given. */
    @NonNull
    private static String argument(@NonNull String name) {
        String value = InstrumentationRegistry.getArguments().getString(name);
        Assume.assumeTrue("needs text in front of the camera: run with -e " + name,
                value != null && !value.isEmpty());
        return value;
    }

    /** Asserts a suggestion's middle is on the view. */
    private void assertOnTheView(@NonNull CameraView camera, @NonNull Suggestion suggestion) {
        // A corner at the preview's edge can be just past it; the middle is on it.
        int[] size = onMain(() -> new int[] {camera.getWidth(), camera.getHeight()});
        float x = 0;
        float y = 0;
        for (PointF corner : suggestion.getCorners()) {
            x += corner.x / 4;
            y += corner.y / 4;
        }
        assertTrue(backend + " put it off the view, at " + x + ", " + y,
                x >= 0 && y >= 0 && x <= size[0] && y <= size[1]);
    }

    /**
     * Waits for a suggestion of text with this word in it, and naming this network where one is
     * given, or returns null. Case and spaces don't count, as the model reads them loosely.
     */
    @Nullable
    private static Suggestion awaitText(@NonNull CameraView camera, @NonNull String word,
            @Nullable String ssid) throws InterruptedException {
        String wanted = squeezed(word);
        AtomicReference<Suggestion> found = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        CameraView.SuggestionListener listener = suggestions -> {
            for (Suggestion suggestion : suggestions) {
                RecognizedText text = suggestion.getText();
                if (suggestion.getKind() != Suggestion.TEXT || text == null
                        || !squeezed(text.getText()).contains(wanted)) {
                    continue;
                }
                WifiNetwork network = suggestion.getWifiNetwork();
                if (ssid == null || (network != null && ssid.equals(network.getSsid()))) {
                    found.set(suggestion);
                    latch.countDown();
                }
            }
        };
        onMain(() -> {
            camera.addSuggestionListener(listener);
            listener.onSuggestionsChanged(camera.getSuggestions());
        });
        latch.await(FIND_SECONDS, TimeUnit.SECONDS);
        onMain(() -> camera.removeSuggestionListener(listener));
        return found.get();
    }

    /** Suggestions as a failure says them: with text, what it read and the network it named. */
    @NonNull
    private static String describe(@NonNull List<Suggestion> suggestions) {
        StringBuilder said = new StringBuilder();
        for (Suggestion suggestion : suggestions) {
            said.append(suggestion);
            RecognizedText text = suggestion.getText();
            if (text != null) {
                said.append(" reading \"").append(text.getText().replace('\n', '|'))
                        .append("\" naming ").append(suggestion.getWifiNetwork() == null ? null
                                : suggestion.getWifiNetwork().getSsid());
            }
            said.append("; ");
        }
        return said.length() == 0 ? "nothing" : said.toString();
    }

    /** Text in lower case without its spaces. */
    @NonNull
    private static String squeezed(@NonNull String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    /** Waits for a document of this type to be suggested, or returns null. */
    @Nullable
    private static Suggestion awaitDocument(@NonNull CameraView camera,
            @Suggestion.DocumentType int type, long seconds) throws InterruptedException {
        AtomicReference<Suggestion> found = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        CameraView.SuggestionListener listener = suggestions -> {
            for (Suggestion suggestion : suggestions) {
                if (suggestion.getKind() == Suggestion.DOCUMENT
                        && suggestion.getDocumentType() == type) {
                    found.set(suggestion);
                    latch.countDown();
                }
            }
        };
        onMain(() -> {
            camera.addSuggestionListener(listener);
            listener.onSuggestionsChanged(camera.getSuggestions());
        });
        latch.await(seconds, TimeUnit.SECONDS);
        onMain(() -> camera.removeSuggestionListener(listener));
        return found.get();
    }

    /** Waits for a suggestion of the code that says this, or returns null. */
    @Nullable
    private static Suggestion awaitCode(@NonNull CameraView camera, @NonNull String value)
            throws InterruptedException {
        AtomicReference<Suggestion> found = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        CameraView.SuggestionListener listener = suggestions -> {
            for (Suggestion suggestion : suggestions) {
                if (suggestion.getKind() == Suggestion.BARCODE && suggestion.getBarcode() != null
                        && value.equals(suggestion.getBarcode().getRawValue())) {
                    found.set(suggestion);
                    latch.countDown();
                }
            }
        };
        onMain(() -> {
            camera.addSuggestionListener(listener);
            listener.onSuggestionsChanged(camera.getSuggestions());
        });
        latch.await(FIND_SECONDS, TimeUnit.SECONDS);
        onMain(() -> camera.removeSuggestionListener(listener));
        return found.get();
    }

    /** Keeps what the view shows with each suggestion's corners drawn over it. */
    private static void keepWithOutlines(@NonNull CameraView camera, @NonNull String name) {
        List<Suggestion> suggestions = onMain(camera::getSuggestions);
        Bitmap shown = ShownFrames.onScreen(camera).copy(Bitmap.Config.ARGB_8888, true);
        Canvas canvas = new Canvas(shown);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(8);
        for (Suggestion suggestion : suggestions) {
            paint.setColor(suggestion.getKind() == Suggestion.BARCODE ? Color.GREEN
                    : suggestion.getKind() == Suggestion.TEXT ? Color.CYAN : Color.MAGENTA);
            RecognizedText text = suggestion.getText();
            if (text != null) {
                // Each line where the text says it is, thinner, inside the text's own box.
                Paint lines = new Paint(paint);
                lines.setStrokeWidth(3);
                for (RecognizedText.Block block : text.getBlocks()) {
                    for (RecognizedText.Line line : block.getLines()) {
                        canvas.drawPath(outline(line.getCornerPoints()), lines);
                    }
                }
            }
            PointF[] corners = suggestion.getCorners();
            Path path = new Path();
            path.moveTo(corners[0].x, corners[0].y);
            for (int i = 1; i < 4; i++) {
                path.lineTo(corners[i].x, corners[i].y);
            }
            path.close();
            canvas.drawPath(path, paint);
        }
        ShownFrames.save(shown, name);
        shown.recycle();
    }

    /** Four corners, each x then y, as a closed path. */
    @NonNull
    private static Path outline(@NonNull float[] corners) {
        Path path = new Path();
        path.moveTo(corners[0], corners[1]);
        for (int i = 2; i < 8; i += 2) {
            path.lineTo(corners[i], corners[i + 1]);
        }
        path.close();
        return path;
    }

    /** The median time from the call to the file over a few pictures. */
    private long medianPictureMillis(@NonNull CameraView camera) throws Exception {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < PICTURES; i++) {
            times.add(takePicture(camera));
            Thread.sleep(700);
        }
        Collections.sort(times);
        return times.get(times.size() / 2);
    }

    /** Takes a picture and returns how long it took, from the call to the file. */
    private long takePicture(@NonNull CameraView camera) throws Exception {
        File file = File.createTempFile("framing", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Boolean> succeeded = new AtomicReference<>(false);
        long[] start = new long[1];
        onMain(() -> {
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override
                public void onImageConfirmation() {}

                @Override
                public void onImageCaptured(File captured) {
                    succeeded.set(true);
                    done.countDown();
                }

                @Override
                public void onFailure() {
                    done.countDown();
                }
            });
            start[0] = SystemClock.uptimeMillis();
            camera.takePicture(file);
        });
        assertTrue(backend + " never finished a picture",
                done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        long took = SystemClock.uptimeMillis() - start[0];
        assertTrue(backend + " failed a picture", succeeded.get());
        file.delete();
        return took;
    }

    /** Launches the camera and waits for it to open. */
    @NonNull
    private ActivityScenario<CameraTestActivity> open() throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        awaitOpen(cameraOf(scenario));
        return scenario;
    }

    @NonNull
    private static CameraView cameraOf(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        assertNotNull(held.get());
        return held.get();
    }

    /** Opens the camera, unless it is open, and waits for it to say it has. */
    private void awaitOpen(@NonNull CameraView camera) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        onMain(() -> {
            DeviceState.turnTheFlashOff(camera);
            // Pictures are taken without a click, as on a shared test phone they must be.
            camera.setShutterSoundEnabled(false);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                @Override public void onCameraOpened() {
                    opened.countDown();
                }

                @Override public void onCameraClosed() {}
            });
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }
}
