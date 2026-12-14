package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;

import com.google.android.gms.tasks.TaskCompletionSource;
import com.google.mlkit.vision.common.InputImage;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The old camera API's barcode scanner reads its NV21 preview frames one at a time, hearing each
 * scan's codes on the main thread, and nothing once it is closed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PreviewBarcodeScannerTest {
    /** A preview frame's size. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;
    /** Where a code sits in a frame, and its size. Even, as NV21's chroma is per two pixels. */
    private static final int CODE_LEFT = 200;
    private static final int CODE_TOP = 120;
    private static final int CODE_SIZE = 160;

    /** The scan of the frame in flight, replaced for each frame. */
    private TaskCompletionSource<List<com.google.mlkit.vision.barcode.common.Barcode>> task;
    /** The ML Kit scanner the frames go to. */
    private com.google.mlkit.vision.barcode.BarcodeScanner mlKit;
    /** Each batch of codes heard, in order. */
    private final List<List<Barcode>> heard = new ArrayList<>();
    /** How many frames the scanner has given back to the camera. */
    private final AtomicInteger released = new AtomicInteger();
    private PreviewBarcodeScanner scanner;

    @Before
    public void setUp() {
        // ML Kit reads its context to make an InputImage.
        MlKitForTests.bringUp();
        mlKit = mock(com.google.mlkit.vision.barcode.BarcodeScanner.class);
        when(mlKit.process(any(InputImage.class))).thenAnswer(invocation -> {
            task = new TaskCompletionSource<>();
            return task.getTask();
        });
        scanner = new PreviewBarcodeScanner(heard::add, mlKit);
    }

    @After
    public void tearDown() {
        scanner.close();
        MlKitForTests.takeDown();
    }

    /** A frame is scanned as NV21, turned as the camera says, and its codes are heard. */
    @Test
    public void aFrameIsScannedAndItsCodesHeard() {
        scanner.onPreviewFrame(new byte[WIDTH * HEIGHT * 3 / 2], WIDTH, HEIGHT, 90, false, released::incrementAndGet);

        ArgumentCaptor<InputImage> image = ArgumentCaptor.forClass(InputImage.class);
        verify(mlKit).process(image.capture());
        assertEquals(InputImage.IMAGE_FORMAT_NV21, image.getValue().getFormat());
        assertEquals(WIDTH, image.getValue().getWidth());
        assertEquals(HEIGHT, image.getValue().getHeight());
        assertEquals(90, image.getValue().getRotationDegrees());
        assertEquals("ML Kit reads the frame's bytes until it answers", 0, released.get());

        task.setResult(Collections.singletonList(code("https://example.com")));
        idle();
        awaitReleased(1);

        assertEquals(1, heard.size());
        assertEquals(1, heard.get(0).size());
        assertEquals("https://example.com", heard.get(0).get(0).getRawValue());
    }

    /** Frames that arrive while one is being scanned are skipped, rather than queued behind it. */
    @Test
    public void framesDuringAScanAreSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        verify(mlKit, times(1)).process(any(InputImage.class));
        assertEquals("skipped frames go straight back", 2, released.get());

        task.setResult(Collections.emptyList());
        idle();
        awaitReleased(3);
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);

        verify(mlKit, times(2)).process(any(InputImage.class));
        assertEquals("an empty frame is heard too, so a code that leaves can be let go",
                1, heard.size());
    }

    /** A scan that fails is not heard, and the next frame is scanned. */
    @Test
    public void aFailedScanIsSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);

        task.setException(new IllegalStateException("no model"));
        idle();
        assertEquals(1, released.get());
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);

        assertTrue(heard.isEmpty());
        verify(mlKit, times(2)).process(any(InputImage.class));
    }

    /** Once closed, a scan in flight goes unheard, and no frame is scanned again. */
    @Test
    public void aClosedScannerHearsNothing() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);

        scanner.close();
        scanner.close();
        task.setResult(Collections.singletonList(code("late")));
        idle();
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);

        assertTrue(heard.isEmpty());
        verify(mlKit, times(1)).process(any(InputImage.class));
        verify(mlKit, times(1)).close();
        assertEquals("both frames are given back", 2, released.get());
    }

    /** A frame ML Kit cannot take, such as one at a turn it does not know, is skipped. */
    @Test
    public void aFrameMlKitRefusesIsSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 45, false, released::incrementAndGet);

        verify(mlKit, never()).process(any(InputImage.class));
        assertEquals(1, released.get());
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        verify(mlKit, times(1)).process(any(InputImage.class));
    }

    /**
     * With the highlight on, a scanned frame's code reaches it, placed where the camera saw it
     * and with its pixels cut from the frame's NV21 bytes: dark above light, as the code is,
     * and red on its left and blue on its right, which only reading V before U gives.
     */
    @Test
    public void aScannedFrameLiftsItsCodesPixelsIntoTheHighlight() {
        BarcodeHighlight highlight = highlight();
        scanner.close();
        BarcodeHighlight.Feed feed = new BarcodeHighlight.Feed(new Handler(Looper.getMainLooper()));
        feed.attach(highlight);
        scanner = new PreviewBarcodeScanner(new BarcodeHighlight.Scanning(heard::add, feed), mlKit);

        scanner.onPreviewFrame(codeFrame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        task.setResult(Collections.singletonList(code("https://example.com", CODE_LEFT,
                CODE_TOP, CODE_SIZE)));
        idle();
        awaitCodes(highlight);
        awaitReleased(1);

        assertEquals("the app hears the code as before", 1, heard.size());
        BarcodeHighlight.Code seen = highlight.getCodes().get(0);
        assertEquals("https://example.com", seen.barcode.getRawValue());
        // The frame is upright and covers the 640 by 480 view exactly, so it lands as seen,
        // padded by its quiet zone.
        float pad = CODE_SIZE * BarcodeGeometry.PAD;
        assertEquals(CODE_LEFT - pad, seen.target[0], 0.5f);
        assertEquals(CODE_TOP - pad, seen.target[1], 0.5f);
        assertEquals(CODE_LEFT + CODE_SIZE + pad, seen.target[4], 0.5f);
        assertEquals(CODE_TOP + CODE_SIZE + pad, seen.target[5], 0.5f);

        Bitmap pixels = seen.pixels;
        assertNotNull("the code's pixels are cut from the frame", pixels);
        int topLeft = pixels.getPixel(pixels.getWidth() / 4, pixels.getHeight() / 4);
        int topRight = pixels.getPixel(pixels.getWidth() * 3 / 4, pixels.getHeight() / 4);
        int bottomLeft = pixels.getPixel(pixels.getWidth() / 4, pixels.getHeight() * 3 / 4);
        assertTrue("dark above: " + Integer.toHexString(topLeft),
                luma(topLeft) + 100 < luma(bottomLeft));
        assertTrue("red on the left: " + Integer.toHexString(topLeft),
                Color.red(topLeft) > Color.blue(topLeft) + 40);
        assertTrue("blue on the right: " + Integer.toHexString(topRight),
                Color.blue(topRight) > Color.red(topRight) + 40);
    }

    /** Without the highlight, the scanner cuts nothing and hears as before. */
    @Test
    public void withoutTheHighlightNothingIsCut() {
        BarcodeHighlight highlight = highlight();
        scanner.close();
        BarcodeHighlight.Feed feed = new BarcodeHighlight.Feed(new Handler(Looper.getMainLooper()));
        scanner = new PreviewBarcodeScanner(new BarcodeHighlight.Scanning(heard::add, feed), mlKit);

        scanner.onPreviewFrame(codeFrame(), WIDTH, HEIGHT, 0, false, released::incrementAndGet);
        task.setResult(Collections.singletonList(code("off", CODE_LEFT, CODE_TOP, CODE_SIZE)));
        idle();
        pause(200);
        idle();

        assertEquals(1, heard.size());
        assertTrue(highlight.getCodes().isEmpty());
    }

    /** A highlight laid out over a preview exactly the frame's size, held upright. */
    private static BarcodeHighlight highlight() {
        BarcodeHighlight highlight =
                new BarcodeHighlight(ApplicationProvider.getApplicationContext());
        highlight.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        highlight.layout(0, 0, WIDTH, HEIGHT);
        highlight.setHost(new BarcodeHighlight.Host() {
            @Override
            public int getDisplayRotation() {
                return 0;
            }

            @Override
            public void onBarcodeChosen(@NonNull Barcode barcode) {}

            @Override
            public void onBarcodeDismissed(@NonNull Barcode barcode) {}
        });
        highlight.setHighlighting(true);
        return highlight;
    }

    /**
     * Waits for the highlight's thread to cut a frame and the main thread to place it, on the
     * real clock, since Robolectric's stands still while that thread works.
     */
    private static void awaitCodes(BarcodeHighlight highlight) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (highlight.getCodes().isEmpty()) {
            assertFalse("no code reached the highlight", System.nanoTime() > deadline);
            pause(10);
            idle();
        }
    }

    /**
     * Waits for the scanner to have given back {@code count} frames, which the highlight's thread
     * does after it cuts one, on the real clock.
     */
    private void awaitReleased(int count) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (released.get() < count) {
            assertFalse("only " + released.get() + " of " + count + " frames were given back",
                    System.nanoTime() > deadline);
            pause(10);
            idle();
        }
        assertEquals(count, released.get());
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * An NV21 frame, mid grey, with a code at {@link #CODE_LEFT}, {@link #CODE_TOP}: its top
     * half dark and its bottom half light, its left half red and its right half blue.
     */
    private static byte[] codeFrame() {
        byte[] nv21 = new byte[WIDTH * HEIGHT * 3 / 2];
        Arrays.fill(nv21, 0, WIDTH * HEIGHT, (byte) 128);
        Arrays.fill(nv21, WIDTH * HEIGHT, nv21.length, (byte) 128);
        for (int y = CODE_TOP; y < CODE_TOP + CODE_SIZE; y++) {
            boolean top = y < CODE_TOP + CODE_SIZE / 2;
            for (int x = CODE_LEFT; x < CODE_LEFT + CODE_SIZE; x++) {
                nv21[y * WIDTH + x] = (byte) (top ? 40 : 220);
                int chroma = WIDTH * HEIGHT + (y / 2) * WIDTH + (x / 2) * 2;
                boolean left = x < CODE_LEFT + CODE_SIZE / 2;
                // V, then U.
                nv21[chroma] = (byte) (left ? 128 + 90 : 128);
                nv21[chroma + 1] = (byte) (left ? 128 : 128 + 90);
            }
        }
        return nv21;
    }

    private static int luma(int argb) {
        return (Color.red(argb) * 299 + Color.green(argb) * 587 + Color.blue(argb) * 114) / 1000;
    }

    /** A QR code saying {@code value}, square, its corners from its top left clockwise. */
    private static com.google.mlkit.vision.barcode.common.Barcode code(String value, int left,
            int top, int size) {
        com.google.mlkit.vision.barcode.common.Barcode barcode = code(value);
        when(barcode.getCornerPoints()).thenReturn(new Point[] {
                new Point(left, top), new Point(left + size, top),
                new Point(left + size, top + size), new Point(left, top + size)});
        return barcode;
    }

    private static byte[] frame() {
        return new byte[WIDTH * HEIGHT * 3 / 2];
    }

    private static com.google.mlkit.vision.barcode.common.Barcode code(String value) {
        com.google.mlkit.vision.barcode.common.Barcode barcode =
                mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        when(barcode.getRawValue()).thenReturn(value);
        when(barcode.getFormat()).thenReturn(Barcode.Format.QR_CODE);
        return barcode;
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
