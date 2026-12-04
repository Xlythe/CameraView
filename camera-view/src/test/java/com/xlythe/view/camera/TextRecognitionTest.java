package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import android.Manifest;
import android.content.Context;

import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Starting and stopping text recognition on an open camera.
 *
 * <p>ML Kit is not initialised under test, so recognition declines the way it does on a device
 * without the model. That is the path worth holding: a declined recogniser holds nothing and
 * throws nothing, and the others that read the same frames refuse while one runs.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowInjectableImageReader.class,
        ShadowAvailableTextureView.class})
public class TextRecognitionTest {
    /** How many times a mode is entered and left, to show nothing piles up. */
    private static final int ROUNDS = 5;

    /** The camera under test, open on a fake Camera2 device. */
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        ShadowInjectableImageReader.reset();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context)
                .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
    }

    @After
    public void tearDown() {
        ReflectionHelpers.setField(cameraView, "mUsingModuleBarcodeScanner", false);
        ReflectionHelpers.setField(cameraView, "mUsingModuleTextRecognizer", false);
        ReflectionHelpers.setField(cameraView, "mReplacingBackground", false);
        cameraView.close();
        idle();
        cameraView.release();
    }

    @Test
    public void aClosedCameraCannotRecognise() {
        assertThrows(IllegalStateException.class,
                () -> cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));
    }

    @Test
    public void aModelThatCannotStartDeclinesAndHoldsNothing() {
        cameraView.open();
        idle();
        int readers = ShadowInjectableImageReader.openReaderCount();
        AtomicInteger heard = new AtomicInteger();

        for (int round = 0; round < ROUNDS; round++) {
            boolean started = cameraView.enterTextRecognizer(text -> heard.incrementAndGet(),
                    TextRecognizer.SCRIPT_LATIN);
            idle();
            assertFalse("a recogniser that could not start says so", started);
            assertFalse(cameraView.isRecognizingText());
            cameraView.exitTextRecognizer();
            idle();
        }

        assertEquals(readers, ShadowInjectableImageReader.openReaderCount());
        assertEquals(0, heard.get());
    }

    @Test
    public void aScriptTheAppLeftOutIsDeclined() {
        cameraView.open();
        idle();
        assertFalse(cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_KOREAN));
        assertFalse(cameraView.isRecognizingText());
    }

    @Test
    public void declinedWhileBarcodesAreScanned() {
        cameraView.open();
        idle();
        ReflectionHelpers.setField(cameraView, "mUsingModuleBarcodeScanner", true);

        assertFalse(cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));
        assertFalse(cameraView.isRecognizingText());
    }

    @Test
    public void declinedWhileTheBackgroundIsReplaced() {
        cameraView.open();
        idle();
        ReflectionHelpers.setField(cameraView, "mReplacingBackground", true);

        assertFalse(cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));
    }

    /** While text is recognised, barcodes and background replacement are refused. */
    @Test
    public void theOthersAreRefusedWhileTextIsRecognised() {
        cameraView.open();
        idle();
        ReflectionHelpers.setField(cameraView, "mUsingModuleTextRecognizer", true);

        assertFalse(cameraView.enterBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE));
        assertFalse(cameraView.enterBackgroundReplacement(new BackgroundReplacer()));
        assertThrows("and it cannot be started twice", IllegalStateException.class,
                () -> cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));
    }

    @Test
    public void leavingWhenNeverEnteredIsHarmless() {
        cameraView.open();
        idle();
        cameraView.exitTextRecognizer();
        cameraView.exitTextRecognizer();
        assertFalse(cameraView.isRecognizingText());
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }
}
