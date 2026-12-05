package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Build;

import androidx.exifinterface.media.ExifInterface;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rewriting the camera's JPEG as a HEIF: every tag carried over, including those written after
 * the camera's own, and the JPEG kept whenever the HEIF can't be made.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HeifPicturesTest {
    /** The encoder outside the tests, put back after each. */
    private HeifPictures.Encoder ownEncoder;
    /** How many times the encoder was asked to encode. */
    private final AtomicInteger encodes = new AtomicInteger();

    @Before
    public void setUp() {
        ownEncoder = HeifPictures.sEncoder;
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            encodes.incrementAndGet();
            HeifCaptureTest.copySampleHeif(heif);
        };
    }

    @After
    public void tearDown() {
        HeifPictures.sEncoder = ownEncoder;
    }

    /** The Exif fields, the orientation and the XMP all reach the HEIF. */
    @Test
    public void everyTagIsCarriedOver() throws IOException {
        File file = jpeg();
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_MAKE, "Xlythe");
        exif.setAttribute(ExifInterface.TAG_MODEL, "Test Camera");
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:03 10:20:30");
        exif.setAttribute(ExifInterface.TAG_ORIENTATION,
                String.valueOf(ExifInterface.ORIENTATION_ROTATE_90));
        exif.setLatLong(37.42, -122.08);
        exif.saveAttributes();
        MediaTags tags = MediaTags.open(file);
        assertTrue(tags.setXmp(Xmp.NS_XMP, "Rating", "5"));
        tags.save();

        assertTrue(HeifPictures.rewrite(file, 90));

        MediaTags heif = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_HEIF, heif.getFormat());
        assertEquals("Xlythe", heif.getMake());
        assertEquals("Test Camera", heif.getModel());
        assertEquals(90, heif.getRotation());
        assertEquals(37.42, heif.getLocation().getLatitude(), 1e-4);
        assertEquals(-122.08, heif.getLocation().getLongitude(), 1e-4);
        assertEquals("5", heif.getXmp(Xmp.NS_XMP, "Rating"));
        assertFalse(new File(file.getPath() + ".heif-partial").exists());
    }

    /** A picture the encoder fails on stays the JPEG it was, byte for byte. */
    @Test
    public void aPictureThatCannotBeEncodedStaysTheJpeg() throws IOException {
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            Files.write(heif.toPath(), new byte[] {1, 2, 3});
            throw new IOException("This device has no video/hevc encoder");
        };
        File file = jpeg();
        byte[] before = Files.readAllBytes(file.toPath());

        assertFalse(HeifPictures.rewrite(file, 90));

        assertArrayEquals(before, Files.readAllBytes(file.toPath()));
        assertFalse("the partial HEIF is gone",
                new File(file.getPath() + ".heif-partial").exists());
    }

    /** One too large for memory too: a picture is never lost over its format. */
    @Test
    public void aPictureTooLargeToEncodeStaysTheJpeg() throws IOException {
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            throw new OutOfMemoryError("Failed to allocate a 200000000 byte allocation");
        };
        File file = jpeg();
        byte[] before = Files.readAllBytes(file.toPath());

        assertFalse(HeifPictures.rewrite(file, 90));
        assertArrayEquals(before, Files.readAllBytes(file.toPath()));
    }

    /** A file that is already a HEIF, as a camera that writes its own would leave, is kept. */
    @Test
    public void aHeifIsLeftAsItIs() throws IOException {
        File file = File.createTempFile("picture", ".heic");
        file.deleteOnExit();
        HeifCaptureTest.copySampleHeif(file);
        byte[] before = Files.readAllBytes(file.toPath());

        assertTrue(HeifPictures.rewrite(file, 90));

        assertEquals(0, encodes.get());
        assertArrayEquals(before, Files.readAllBytes(file.toPath()));
    }

    /**
     * A HEIF's Exif is edited through Exif as a JPEG's is: the camera's own tags stay, the new
     * ones and the turn are added, and nothing is left beside the file.
     */
    @Test
    public void aHeifsExifIsEditedAsAJpegsIs() throws IOException {
        File file = File.createTempFile("camera", ".heic");
        file.deleteOnExit();
        HeifCaptureTest.copySampleHeif(file);
        long taken = MediaTags.open(file).getCaptureTime();

        HeifPictures.editExif(file, exif -> {
            exif.attachCaptureDevice(RuntimeEnvironment.getApplication());
            exif.rotate(90);
        });

        MediaTags heif = MediaTags.open(file);
        assertEquals(MediaTags.FORMAT_HEIF, heif.getFormat());
        assertEquals(Build.MANUFACTURER, heif.getMake());
        assertEquals(Build.MODEL, heif.getModel());
        assertEquals(90, heif.getRotation());
        assertEquals("the camera's own time stays", taken, heif.getCaptureTime());
        assertFalse(new File(file.getPath() + ".exif-partial").exists());
    }

    /** A JPEG the camera wrote, with Exif, into a file named as the HEIF it becomes. */
    private static File jpeg() throws IOException {
        File file = File.createTempFile("picture", ".heic");
        file.deleteOnExit();
        Files.write(file.toPath(), ExifFixtures.exifJpeg(false));
        return file;
    }
}
