package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.FakeImage;
import android.media.ImageReader;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The device quirks that repair the JPEG the camera writes, run through the real capture and save
 * machinery: on a phone a quirk names, the saved file is repaired, and on a phone none names, it
 * is what the camera wrote.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class JpegQuirksTest {
    /** A JPEG: its start, a quantisation table segment, its scan, image data and its end. */
    private static final byte[] JPEG = {
            (byte) 0xFF, (byte) 0xD8,
            (byte) 0xFF, (byte) 0xDB, 0x00, 0x04, 0x01, 0x02,
            (byte) 0xFF, (byte) 0xDA, 0x00, 0x04, 0x03, 0x04,
            0x12, 0x34, (byte) 0xFF, 0x00, 0x56,
            (byte) 0xFF, (byte) 0xD9};

    /** How many zeros the padding camera writes after the JPEG here. */
    private static final int PADDING = 64 * 1024;

    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a picture is written. */
    private File output;
    /** The file the picture was reported saved to. */
    private final AtomicReference<File> captured = new AtomicReference<>();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @SuppressWarnings("deprecation")
            @Override public void onImageCaptured(File file) { captured.set(file); }
        });
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "jpeg-quirks.jpg");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        output.delete();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
    }

    /** A Galaxy A52 pads its JPEG with zeros, which the saved file leaves behind. */
    @Test
    public void aGalaxyA52SavesItsJpegWithoutThePadding() throws IOException {
        ShadowBuild.setBrand("samsung");
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setModel("SM-A525F");

        byte[] saved = takePicture(padded());

        assertTrue("the padding is gone: " + saved.length, saved.length < PADDING);
        assertEquals("the file ends at the image's end", (byte) 0xD9, saved[saved.length - 1]);
    }

    /** Every other phone saves what its camera wrote, padding and all, as before. */
    @Test
    public void anUnlistedPhoneSavesWhatTheCameraWrote() throws IOException {
        byte[] saved = takePicture(padded());

        assertTrue(saved.length >= PADDING);
        assertEquals((byte) 0x00, saved[saved.length - 1]);
    }

    /** Takes a picture whose frame carries these bytes, and returns the file saved. */
    private byte[] takePicture(byte[] jpeg) throws IOException {
        module.open();
        FakeCamera2.idleMainLooper();
        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, jpeg));
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
        assertEquals("the picture was saved", output, captured.get());
        return Files.readAllBytes(output.toPath());
    }

    private static byte[] padded() {
        return Arrays.copyOf(JPEG, JPEG.length + PADDING);
    }
}
