package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.os.Looper;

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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The old camera API's barcode scanner reads its NV21 preview frames one at a time, hearing each
 * scan's codes on the main thread, and nothing once it is closed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class PreviewBarcodeScannerTest {
    /** A preview frame's size. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** The scan of the frame in flight, replaced for each frame. */
    private TaskCompletionSource<List<com.google.mlkit.vision.barcode.common.Barcode>> task;
    /** The ML Kit scanner the frames go to. */
    private com.google.mlkit.vision.barcode.BarcodeScanner mlKit;
    /** Each batch of codes heard, in order. */
    private final List<List<Barcode>> heard = new ArrayList<>();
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
        scanner.onPreviewFrame(new byte[WIDTH * HEIGHT * 3 / 2], WIDTH, HEIGHT, 90, false);

        ArgumentCaptor<InputImage> image = ArgumentCaptor.forClass(InputImage.class);
        verify(mlKit).process(image.capture());
        assertEquals(InputImage.IMAGE_FORMAT_NV21, image.getValue().getFormat());
        assertEquals(WIDTH, image.getValue().getWidth());
        assertEquals(HEIGHT, image.getValue().getHeight());
        assertEquals(90, image.getValue().getRotationDegrees());

        task.setResult(Collections.singletonList(code("https://example.com")));
        idle();

        assertEquals(1, heard.size());
        assertEquals(1, heard.get(0).size());
        assertEquals("https://example.com", heard.get(0).get(0).getRawValue());
    }

    /** Frames that arrive while one is being scanned are skipped, rather than queued behind it. */
    @Test
    public void framesDuringAScanAreSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);
        verify(mlKit, times(1)).process(any(InputImage.class));

        task.setResult(Collections.emptyList());
        idle();
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);

        verify(mlKit, times(2)).process(any(InputImage.class));
        assertEquals("an empty frame is heard too, so a code that leaves can be let go",
                1, heard.size());
    }

    /** A scan that fails is not heard, and the next frame is scanned. */
    @Test
    public void aFailedScanIsSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);

        task.setException(new IllegalStateException("no model"));
        idle();
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);

        assertTrue(heard.isEmpty());
        verify(mlKit, times(2)).process(any(InputImage.class));
    }

    /** Once closed, a scan in flight goes unheard, and no frame is scanned again. */
    @Test
    public void aClosedScannerHearsNothing() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);

        scanner.close();
        scanner.close();
        task.setResult(Collections.singletonList(code("late")));
        idle();
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);

        assertTrue(heard.isEmpty());
        verify(mlKit, times(1)).process(any(InputImage.class));
        verify(mlKit, times(1)).close();
    }

    /** A frame ML Kit cannot take, such as one at a turn it does not know, is skipped. */
    @Test
    public void aFrameMlKitRefusesIsSkipped() {
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 45, false);

        verify(mlKit, never()).process(any(InputImage.class));
        scanner.onPreviewFrame(frame(), WIDTH, HEIGHT, 0, false);
        verify(mlKit, times(1)).process(any(InputImage.class));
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
