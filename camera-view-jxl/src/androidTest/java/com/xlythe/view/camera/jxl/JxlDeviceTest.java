package com.xlythe.view.camera.jxl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.net.Uri;
import android.os.Build;
import android.os.Debug;
import android.os.SystemClock;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.LinearOnlyAddOn;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.PreviewOnlyAddOn;
import com.xlythe.view.camera.edit.PictureEditor;
import com.xlythe.view.camera.edit.PictureEdits;
import com.xlythe.view.camera.viewer.ImageLoadListener;
import com.xlythe.view.camera.viewer.LargeImageView;
import com.xlythe.view.camera.viewer.LinearRawProbe;
import com.xlythe.view.camera.viewer.MediaListener;
import com.xlythe.view.camera.viewer.MediaView;
import com.xlythe.view.camera.viewer.TiledRawProbe;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * libjxl on a device, through the add-on: libjxl's own test files decode upright at their size,
 * HDR into an HDR bitmap where the release has one, and the same after MediaTags rewrites their
 * metadata; MediaView shows one and PictureEditor reads one; a DNG's JPEG XL linear raw develops
 * close to Lightroom's own preview of it; and a DNG's JPEG XL CFA raw demosaics as the host's
 * reference does and close to the linear raw of the same scene.
 */
@RunWith(AndroidJUnit4.class)
public class JxlDeviceTest {
    /** A bare codestream, 1386x924 stored, orientation 7, 10 bits a channel. */
    private static final String SUNSET = "media/libjxl_sunset_logo.jxl";
    /** A container from a JPEG, 500x606 stored, orientation 5, with Exif and jbrd. */
    private static final String ORIENTED = "media/libjxl_bench_oriented_brg.jxl";
    /** A container, 1024x1024, 12 bits a channel and 16 of alpha. */
    private static final String ALPHA = "media/libjxl_alpha_premultiplied.jxl";
    /** A container, 1x1, with Exif, padded XMP and jbrd. */
    private static final String EXIF_XMP = "media/libjxl_1x1_exif_xmp.jxl";
    /** A container whose codestream box has a 64-bit size, 8x8. */
    private static final String EXTENDED = "media/libjxl_square-extended-size-container.jxl";
    /** A bare codestream, 1088x64, HDR with the PQ transfer. */
    private static final String PQ = "media/libjxl_pq_gradient.jxl";
    /**
     * A Lightroom DNG 1.7, cut down: a lossless-JPEG raw, a JPEG XL enhanced linear raw, a JPEG
     * preview and three reduced-resolution JPEG XL linear raws in tiles.
     */
    private static final String DNG = "media/rawpixls_canon_eos7dmk2_jxl_crop.dng";

    /**
     * The same Lightroom DNG with its 512x512 CFA raw (SubIFD0, four 256-pixel tiles, shown
     * as 488x488 from 12, 12) re-encoded losslessly in JPEG XL.
     */
    private static final String CFA_DNG = "media/rawpixls_canon_eos7dmk2_jxl_cfa_crop.dng";

    /** Where the Lightroom DNG's CFA raw's IFD starts. */
    private static final int CFA_IFD = 159978;

    /** Where IFD0 of the Lightroom DNG starts. */
    private static final int IFD0 = 8;

    /** Each of the Lightroom DNG's SubIFDs, in order. */
    private static final int[] SUB_IFDS = {159978, 163076, 163652, 164056, 164774, 165316};

    /**
     * Where the CFA raw's developed part starts in the whole picture, as rendered by Lightroom:
     * its sensor rows from 1792 and columns from 2560, less the uncut file's ActiveArea (38, 72),
     * across and then down. The default crops of the cut and the uncut file both start 12 in.
     */
    private static final int[] CFA_IN_PICTURE = {2560 - 72, 1792 - 38};

    /** The whole picture's size, as Lightroom rendered it: the uncut file's DefaultCropSize. */
    private static final int[] PICTURE = {5472, 3648};

    /**
     * Where the full-size JPEG XL CFA DNG is, under the app's own files, for the timings:
     * raw.pixls.us's uncut file with its 5568x3708 CFA raw in lossless JPEG XL, which the run
     * script copies there (proof/dng-jxl/scripts/make_full_cfa_jxl.py makes it; it is too large
     * to be a fixture).
     */
    private static final String FULL_CFA = "jxl-develop-input/full-cfa.dng";

    /**
     * Where the 50 MP JPEG XL CFA DNG is, under the app's own files: the uncut file's active area
     * repeated to 8192x6144 and shown as 8160x6120, which the run script copies there
     * (proof/dng-jxl/scripts/make_big_cfa_jxl.py makes it).
     */
    private static final String BIG_CFA = "jxl-develop-input/big-cfa.dng";

    /** The part of the full-size development kept losslessly: left, top, width and height. */
    private static final int[] FULL_REGION = {2700, 800, 1024, 1024};

    /** Where screenshots go, to be pulled from the device. */
    private static final String SCREENSHOTS = "jxl-screenshots";

    /**
     * Where a developed raw, the samples it was developed from and the timings go, to be pulled
     * from the device and checked against the host's numpy reference.
     */
    private static final String DEVELOP = "jxl-develop";

    /** Where the fixture's 1024x683 JPEG preview, Lightroom's rendering, starts and how long. */
    private static final int[] LIGHTROOM_PREVIEW = {297170, 43513};

    /** How long the last picture {@link #show} showed took to report loaded, in milliseconds. */
    private long mLoadMillis;

    private Context mContext;
    private File mFolder;

    @Before
    public void setUp() {
        mContext = ApplicationProvider.getApplicationContext();
        mFolder = new File(mContext.getCacheDir(), "jxl-test");
        assertTrue(mFolder.isDirectory() || mFolder.mkdirs());
        assertTrue(JxlCodec.isAvailable());
    }

    private static byte[] asset(String name) throws IOException {
        try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext()
                .getAssets().open(name)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private File file(String name, byte[] bytes) throws IOException {
        File file = new File(mFolder, name);
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }

    private File copy(String asset) throws IOException {
        return file(asset.substring(asset.lastIndexOf('/') + 1), asset(asset));
    }

    private static byte[] read(File file) throws IOException {
        try (InputStream in = new java.io.FileInputStream(file)) {
            return readAll(in);
        }
    }

    private static Bitmap decode(byte[] file) {
        Bitmap bitmap = JxlCodec.decode(file, 1, false);
        assertNotNull(bitmap);
        return bitmap;
    }

    @Test
    public void eachFileDecodesUprightAtItsSize() throws IOException {
        Object[][] files = {{SUNSET, 924, 1386}, {ORIENTED, 606, 500}, {ALPHA, 1024, 1024},
                {EXIF_XMP, 1, 1}, {EXTENDED, 8, 8}, {PQ, 1088, 64}};
        for (Object[] file : files) {
            byte[] bytes = asset((String) file[0]);
            int[] info = JxlCodec.getInfo(bytes);
            assertNotNull((String) file[0], info);
            assertEquals((String) file[0], file[1], info[0]);
            assertEquals((String) file[0], file[2], info[1]);
            Bitmap bitmap = decode(bytes);
            assertEquals((String) file[0], file[1], bitmap.getWidth());
            assertEquals((String) file[0], file[2], bitmap.getHeight());
            assertEquals(Bitmap.Config.ARGB_8888, bitmap.getConfig());
            assertEquals((String) file[0], (info[2] & JxlCodec.FLAG_ALPHA) != 0,
                    bitmap.hasAlpha());
        }
        int alpha = JxlCodec.getInfo(asset(ALPHA))[2];
        assertTrue((alpha & JxlCodec.FLAG_ALPHA) != 0);
        assertTrue((alpha & JxlCodec.FLAG_HIGH_PRECISION) != 0);
        // The JPEG it was made from had no alpha.
        assertFalse(decode(asset(ORIENTED)).hasAlpha());
    }

    @Test
    public void theHeadersOrientationIsApplied() throws IOException {
        // The same file with the header's orientation 7 written back to 1 decodes as stored.
        File stored = copy(SUNSET);
        MediaTags tags = MediaTags.open(stored);
        assertTrue(tags.setOrientation(0, false));
        tags.save();
        Bitmap plain = decode(read(stored));
        assertEquals(1386, plain.getWidth());
        Bitmap upright = decode(asset(SUNSET));
        // Orientation 7 reflects across the anti-diagonal. libjxl turns the picture before its
        // last rounding, so a channel can differ by one.
        int w = plain.getWidth();
        int h = plain.getHeight();
        for (int y = 0; y < upright.getHeight(); y += 37) {
            for (int x = 0; x < upright.getWidth(); x += 29) {
                assertClose(x + "," + y, plain.getPixel(w - 1 - y, h - 1 - x),
                        upright.getPixel(x, y), 1);
            }
        }
    }

    @Test
    public void rewrittenMetadataLeavesThePictureAlone() throws IOException {
        // XMP that fits, written over the old packet, padded.
        File inPlace = copy(EXIF_XMP);
        MediaTags tags = MediaTags.open(inPlace);
        assertTrue(tags.setXmp("http://ns.adobe.com/xap/1.0/", "CreatorTool", "CameraView"));
        tags.save();
        assertEquals(asset(EXIF_XMP).length, inPlace.length());
        assertTrue(decode(asset(EXIF_XMP)).sameAs(decode(read(inPlace))));

        // Exif that outgrows its box: the file is written again without its jbrd.
        File grown = copy(EXIF_XMP);
        char[] text = new char[600];
        Arrays.fill(text, 'a');
        tags = MediaTags.open(grown);
        assertTrue(tags.setDescription(new String(text)));
        tags.save();
        assertTrue(grown.length() > asset(EXIF_XMP).length);
        assertTrue(decode(asset(EXIF_XMP)).sameAs(decode(read(grown))));

        // A bare codestream that becomes a container, and a box with a 64-bit size.
        for (String name : new String[] {SUNSET, EXTENDED}) {
            File file = copy(name);
            tags = MediaTags.open(file);
            assertTrue(tags.setDescription("Described"));
            tags.save();
            assertEquals("Described", MediaTags.open(file).getDescription());
            assertTrue(name, decode(asset(name)).sameAs(decode(read(file))));
        }
    }

    @Test
    public void aCodestreamInPartsDecodesAsTheWholeOneDoes() throws IOException {
        // The unit tests' partial codestream files: the same pictures with their codestream in
        // jxlp boxes, as an encoder that streams its output writes it.
        byte[] oriented = asset(ORIENTED);
        File parts = file("oriented-in-parts.jxl", inParts(oriented, 4, 16));
        assertTrue(decode(oriented).sameAs(decode(read(parts))));

        // A new packet and a turn, written again with the parts carried over, decode as the
        // whole codestream given the same changes does.
        File whole = copy(ORIENTED);
        for (File file : new File[] {parts, whole}) {
            MediaTags tags = MediaTags.open(file);
            assertTrue(tags.setXmp("http://ns.adobe.com/xap/1.0/", "Label", "In parts"));
            assertTrue(tags.setOrientation(90, false));
            tags.save();
        }
        Bitmap turned = decode(read(whole));
        assertEquals(606, turned.getWidth());
        assertTrue(turned.sameAs(decode(read(parts))));

        // The sunset in a container, in parts, turned in place across them.
        File sunset = copy(SUNSET);
        MediaTags tags = MediaTags.open(sunset);
        assertTrue(tags.setXmp("http://ns.adobe.com/xap/1.0/", "Label", "In parts"));
        tags.save();
        File sunsetParts = file("sunset-in-parts.jxl", inParts(read(sunset), 3, 16));
        assertTrue(decode(asset(SUNSET)).sameAs(decode(read(sunsetParts))));
        long length = sunsetParts.length();
        tags = MediaTags.open(sunsetParts);
        assertTrue(tags.setOrientation(0, false));
        tags.save();
        assertEquals(length, sunsetParts.length());
        Bitmap stored = decode(read(sunsetParts));
        assertEquals(1386, stored.getWidth());
        File sunsetWhole = copy(SUNSET);
        tags = MediaTags.open(sunsetWhole);
        assertTrue(tags.setOrientation(0, false));
        tags.save();
        assertTrue(decode(read(sunsetWhole)).sameAs(stored));
    }

    @Test
    public void aSampleSizeKeepsEveryNthPixel() throws IOException {
        byte[] bytes = asset(SUNSET);
        Bitmap full = decode(bytes);
        Bitmap third = JxlCodec.decode(bytes, 3, false);
        assertNotNull(third);
        assertEquals(308, third.getWidth());
        assertEquals(462, third.getHeight());
        for (int y = 0; y < third.getHeight(); y += 7) {
            for (int x = 0; x < third.getWidth(); x += 5) {
                assertEquals(x + "," + y, full.getPixel(x * 3, y * 3), third.getPixel(x, y));
            }
        }
    }

    @Test
    public void hdrDecodesIntoAnHdrBitmapWhereTheReleaseHasOne() throws IOException {
        byte[] bytes = asset(PQ);
        assertTrue((JxlCodec.getInfo(bytes)[2] & JxlCodec.FLAG_PQ) != 0);
        Bitmap hdr = JxlCodec.decode(bytes, 1, true);
        assertNotNull(hdr);
        if (Build.VERSION.SDK_INT >= 34) {
            assertEquals(Bitmap.Config.RGBA_1010102, hdr.getConfig());
            assertEquals(ColorSpace.get(ColorSpace.Named.BT2020_PQ), hdr.getColorSpace());
        } else {
            assertEquals(Bitmap.Config.ARGB_8888, hdr.getConfig());
        }
        // Tone mapped for an SDR bitmap.
        Bitmap sdr = JxlCodec.decode(bytes, 1, false);
        assertNotNull(sdr);
        assertEquals(Bitmap.Config.ARGB_8888, sdr.getConfig());
        if (Build.VERSION.SDK_INT >= 26) {
            assertFalse(sdr.getColorSpace().getMaxValue(0) > 1f);
            assertTrue(sdr.getColorSpace().isSrgb()
                    || sdr.getColorSpace() == ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
        }
        // A gradient: it brightens from one side to the other.
        assertTrue(luminance(sdr.getPixel(1080, 32)) > luminance(sdr.getPixel(8, 32)));
    }

    @Test
    public void moreThanEightBitsDecodeIntoHalfFloatsWhereAsked() throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        byte[] bytes = asset(SUNSET);
        Bitmap precise = JxlCodec.decode(bytes, 1, true);
        assertNotNull(precise);
        assertEquals(Bitmap.Config.RGBA_F16, precise.getConfig());
        assertEquals(ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB),
                precise.getColorSpace());
        Bitmap eight = decode(bytes);
        ColorSpace srgb = ColorSpace.get(ColorSpace.Named.SRGB);
        ColorSpace.Connector connector = ColorSpace.connect(eight.getColorSpace(), srgb);
        for (int y = 0; y < eight.getHeight(); y += 97) {
            for (int x = 0; x < eight.getWidth(); x += 61) {
                Color linear = precise.getColor(x, y).convert(srgb);
                float[] eightBit = connector.transform(Color.red(eight.getPixel(x, y)) / 255f,
                        Color.green(eight.getPixel(x, y)) / 255f,
                        Color.blue(eight.getPixel(x, y)) / 255f);
                assertEquals(x + "," + y, eightBit[0], linear.red(), 2.5f / 255);
                assertEquals(x + "," + y, eightBit[1], linear.green(), 2.5f / 255);
                assertEquals(x + "," + y, eightBit[2], linear.blue(), 2.5f / 255);
            }
        }
    }

    @Test
    public void brotliBoxesAreReadThroughTheAddOn() throws IOException {
        byte[] data = "Hello, JPEG XL".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(data, JxlCodec.decompress(brotliStored(data)));
        assertEquals(null, JxlCodec.decompress(new byte[] {1, 2, 3}));

        // A file whose XMP is in a brob box reads it, and a save writes it as an xml box.
        byte[] original = asset(EXIF_XMP);
        byte[] xml = boxContents(original, "xml ");
        File file = file("brob.jxl", replaceBox(original, "xml ", box("brob",
                concat("xml ".getBytes(StandardCharsets.US_ASCII), brotliStored(xml)))));
        MediaTags tags = MediaTags.open(file);
        assertEquals("GIMP 2.10", tags.getXmp("http://ns.adobe.com/xap/1.0/", "CreatorTool"));
        assertTrue(tags.setXmp("http://ns.adobe.com/xap/1.0/", "CreatorTool", "CameraView"));
        tags.save();
        byte[] saved = read(file);
        assertEquals(null, boxContents(saved, "brob"));
        assertNotNull(boxContents(saved, "xml "));
        assertTrue(decode(original).sameAs(decode(saved)));
    }

    @Test
    public void mediaViewShowsAJpegXl() throws Exception {
        assertEquals(MediaView.PICTURE, show(copy(SUNSET), "mediaview-sunset.png"));
        assertEquals(MediaView.PICTURE, show(copy(ORIENTED), "mediaview-oriented.png"));
        // 17 times wider than tall, so it pans as a panorama.
        assertEquals(MediaView.PANORAMA, show(copy(PQ), "mediaview-pq.png"));
    }

    /**
     * A DNG laid out as ProRAW is, its raw image and previews in JPEG XL, shows its largest
     * preview: 24 tiles of Lightroom's own JPEG XL, decoded by libjxl and laid together.
     */
    @Test
    public void mediaViewShowsAJpegXlDngsPreview() throws Exception {
        assertEquals(MediaView.PICTURE, show(file("proraw-shaped.dng", proRawShaped()),
                "mediaview-jxl-dng.png"));
    }

    /**
     * The fixture's 2048x1365 linear raw, its 24 Lightroom tiles decoded by real libjxl and
     * developed by the native recipe, comes out close to Lightroom's own JPEG preview of the
     * picture, compared as the means of 32-pixel blocks of the preview, loosely: Lightroom adds
     * its profile's tables, its own curve and the photographer's edits. The developed picture is
     * kept losslessly, with the decoded samples behind it, for the host's numpy reference to check
     * pixel by pixel.
     */
    @Test
    public void aLinearRawDevelopsCloseToLightroomsPreview() throws IOException {
        File dng = copy(DNG);
        long start = SystemClock.elapsedRealtime();
        Bitmap developed = LinearRawProbe.develop(dng, 1);
        long developMillis = SystemClock.elapsedRealtime() - start;
        assertEquals(2048, developed.getWidth());
        assertEquals(1365, developed.getHeight());
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        try (OutputStream out = new FileOutputStream(new File(folder, "developed.png"))) {
            developed.compress(Bitmap.CompressFormat.PNG, 100, out);
        }

        // The samples, as the development decodes them, laid together as its tiles are.
        int[] size = LinearRawProbe.size(dng);
        byte[][] pieces = LinearRawProbe.pieces(dng);
        start = SystemClock.elapsedRealtime();
        ByteBuffer samples = ByteBuffer.allocate(size[0] * size[1] * 3 * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        int across = (size[0] + size[2] - 1) / size[2];
        for (int i = 0; i < pieces.length; i++) {
            float[] piece = JxlCodec.decodeLinearSamples(pieces[i]);
            assertNotNull("piece " + i, piece);
            assertEquals(size[2] * size[3] * 3, piece.length);
            int left = (i % across) * size[2];
            int top = (i / across) * size[3];
            for (int y = 0; y < size[3] && top + y < size[1]; y++) {
                for (int x = 0; x < size[2] && left + x < size[0]; x++) {
                    for (int c = 0; c < 3; c++) {
                        samples.putFloat((((top + y) * size[0] + left + x) * 3 + c) * 4,
                                piece[(y * size[2] + x) * 3 + c]);
                    }
                }
            }
        }
        long sampleMillis = SystemClock.elapsedRealtime() - start;
        try (OutputStream out = new FileOutputStream(new File(folder, "samples.f32"))) {
            out.write(samples.array());
        }

        byte[] file = asset(DNG);
        Bitmap lightroom = BitmapFactory.decodeByteArray(file, LIGHTROOM_PREVIEW[0],
                LIGHTROOM_PREVIEW[1]);
        assertEquals(1024, lightroom.getWidth());
        double[] meanDifference = new double[3];
        double largest = 0;
        int blocks = 0;
        for (int row = 0; row < 683 / 32; row++) {
            for (int column = 0; column < 1024 / 32; column++) {
                double[] ours = blockMean(developed, column * 64, row * 64, 64);
                double[] theirs = blockMean(lightroom, column * 32, row * 32, 32);
                for (int c = 0; c < 3; c++) {
                    meanDifference[c] += Math.abs(ours[c] - theirs[c]);
                    largest = Math.max(largest, Math.abs(ours[c] - theirs[c]));
                }
                blocks++;
            }
        }
        String comparison = "";
        for (int c = 0; c < 3; c++) {
            meanDifference[c] /= blocks;
            comparison += String.format(Locale.US, " %.2f", meanDifference[c]);
            // The host's reference differs from Lightroom by 6.4, 4.8 and 4.9 levels.
            assertTrue("channel " + c + " differs by " + meanDifference[c],
                    meanDifference[c] < 12);
        }
        assertTrue("a block differs by " + largest, largest < 40);

        // The whole copy a viewer opens: the development and its JPEG, against copying the JPEG
        // preview, as an add-on that doesn't develop does.
        start = SystemClock.elapsedRealtime();
        assertNotNull(LinearRawProbe.rawPreview(mContext, file("developed.dng", file)));
        long copyMillis = SystemClock.elapsedRealtime() - start;
        PreviewOnlyAddOn.use(true);
        long previewMillis;
        try {
            start = SystemClock.elapsedRealtime();
            assertNotNull(LinearRawProbe.rawPreview(mContext, file("preview.dng", file)));
            previewMillis = SystemClock.elapsedRealtime() - start;
        } finally {
            PreviewOnlyAddOn.use(false);
        }
        String timings = "develop 2048x1365 (24 tiles): " + developMillis + " ms\n"
                + "decode samples only: " + sampleMillis + " ms\n"
                + "viewer copy, developed and written as a JPEG: " + copyMillis + " ms\n"
                + "viewer copy, the JPEG preview copied: " + previewMillis + " ms\n"
                + "mean block difference from Lightroom's preview (R G B):" + comparison
                + "; largest " + String.format(Locale.US, "%.1f", largest) + "\n";
        try (OutputStream out = new FileOutputStream(new File(folder, "timings.txt"))) {
            out.write(timings.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * A DNG whose main image is a JPEG XL linear raw, as ProRAW's is, larger than its JPEG
     * preview: an add-on that only decodes shows the 1024x683 preview, and one that develops shows
     * the raw developed at 2048x1365.
     */
    @Test
    public void mediaViewShowsADevelopedLinearRaw() throws Exception {
        byte[] shaped = linearRawMain();
        PreviewOnlyAddOn.use(true);
        long before;
        try {
            assertEquals(MediaView.PICTURE, show(file("linear-raw-before.dng", shaped),
                    "mediaview-linear-raw-before.png"));
            before = mLoadMillis;
        } finally {
            PreviewOnlyAddOn.use(false);
        }
        assertEquals(MediaView.PICTURE, show(file("linear-raw-after.dng", shaped),
                "mediaview-linear-raw-after.png"));
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        String timings = "MediaView loaded, preview only: " + before + " ms\n"
                + "MediaView loaded, developed: " + mLoadMillis + " ms\n";
        try (OutputStream out = new FileOutputStream(new File(folder, "mediaview-timings.txt"))) {
            out.write(timings.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * The fixture's CFA raw, Malvar-He-Cutler demosaiced by real libjxl's decode and the native
     * recipe: kept losslessly, at sample sizes 1 and 2, with an odd crop and uncropped, for the
     * host's numpy reference to check pixel by pixel. Compared here with the same scene's 2048x1365 linear raw,
     * which Lightroom demosaiced and the Stage A recipe develops, closely; and with Lightroom's
     * JPEG preview, loosely, since Lightroom adds its look.
     */
    @Test
    public void aCfaRawDevelopsLikeTheSameScenesLinearRaw() throws IOException {
        File dng = copy(CFA_DNG);
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        long start = SystemClock.elapsedRealtime();
        Bitmap developed = LinearRawProbe.developCfa(dng, 1);
        long developMillis = SystemClock.elapsedRealtime() - start;
        assertEquals(488, developed.getWidth());
        assertEquals(488, developed.getHeight());
        writePng(developed, new File(folder, "cfa-developed.png"));
        start = SystemClock.elapsedRealtime();
        Bitmap half = LinearRawProbe.developCfa(dng, 2);
        long halfMillis = SystemClock.elapsedRealtime() - start;
        assertEquals(244, half.getWidth());
        writePng(half, new File(folder, "cfa-developed-s2.png"));
        // Its DefaultCropOrigin moved to 13 across and 15 down, so the first pixel shown is a
        // blue site rather than a red one. The file goes with it, for the host to develop.
        byte[] odd = asset(CFA_DNG);
        int origin = u32(odd, entry(odd, CFA_IFD, 50719) + 8);
        put32(odd, origin, 13);
        put32(odd, origin + 4, 1);
        put32(odd, origin + 8, 15);
        put32(odd, origin + 12, 1);
        try (OutputStream out = new FileOutputStream(new File(folder, "cfa-odd.dng"))) {
            out.write(odd);
        }
        Bitmap shifted = LinearRawProbe.developCfa(file("cfa-odd.dng", odd), 1);
        assertEquals(488, shifted.getWidth());
        writePng(shifted, new File(folder, "cfa-odd.png"));
        // Its DefaultCrop made the whole active area, so demosaicing reaches past its edges and
        // reflects there.
        byte[] whole = asset(CFA_DNG);
        origin = u32(whole, entry(whole, CFA_IFD, 50719) + 8);
        int size = u32(whole, entry(whole, CFA_IFD, 50720) + 8);
        for (int i = 0; i < 2; i++) {
            put32(whole, origin + 8 * i, 0);
            put32(whole, size + 8 * i, 512);
        }
        try (OutputStream out = new FileOutputStream(new File(folder, "cfa-whole.dng"))) {
            out.write(whole);
        }
        Bitmap uncropped = LinearRawProbe.developCfa(file("cfa-whole.dng", whole), 1);
        assertEquals(512, uncropped.getWidth());
        assertEquals(512, uncropped.getHeight());
        writePng(uncropped, new File(folder, "cfa-whole.png"));

        // The same scene in the 2048x1365 linear raw, developed by the same colour pipeline, in
        // 61-pixel blocks of ours. The host's reference differs by 0.70, 0.28 and 0.62 levels.
        Bitmap linear = LinearRawProbe.develop(dng, 1);
        double[] linearDifference = compareBlocks(developed, linear);
        // Lightroom's JPEG preview, which adds its profile's look: the reference differs by 4.9,
        // 5.5 and 14.3 levels, the blue of the water most.
        byte[] file = asset(CFA_DNG);
        Bitmap lightroom = BitmapFactory.decodeByteArray(file, LIGHTROOM_PREVIEW[0],
                LIGHTROOM_PREVIEW[1]);
        double[] lightroomDifference = compareBlocks(developed, lightroom);
        for (int c = 0; c < 3; c++) {
            assertTrue("linear raw, channel " + c + ": " + linearDifference[c],
                    linearDifference[c] < 2.5);
            assertTrue("Lightroom, channel " + c + ": " + lightroomDifference[c],
                    lightroomDifference[c] < 20);
        }
        assertTrue("linear raw, a block: " + linearDifference[3], linearDifference[3] < 6);
        assertTrue("Lightroom, a block: " + lightroomDifference[3], lightroomDifference[3] < 40);
        String timings = "develop the CFA raw, 488x488 of 512x512 (4 tiles): " + developMillis
                + " ms\n"
                + "develop at 1/2, 244x244: " + halfMillis + " ms\n"
                + "mean block difference from the linear raw (R G B, largest):"
                + format(linearDifference) + "\n"
                + "mean block difference from Lightroom's preview (R G B, largest):"
                + format(lightroomDifference) + "\n";
        try (OutputStream out = new FileOutputStream(new File(folder, "cfa-timings.txt"))) {
            out.write(timings.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * The fixture with its CFA raw the largest image a viewer can show, its JPEG and 2048x1365
     * linear raw no longer reached: an add-on that doesn't demosaic shows the 512x341 linear
     * raw, and one that does shows the CFA raw, 488x488.
     */
    @Test
    public void mediaViewShowsADemosaicedCfaRaw() throws Exception {
        byte[] shaped = cfaMain();
        LinearOnlyAddOn.use(true);
        long before;
        try {
            assertEquals(MediaView.PICTURE, show(file("cfa-before.dng", shaped),
                    "mediaview-cfa-before.png"));
            before = mLoadMillis;
        } finally {
            LinearOnlyAddOn.use(false);
        }
        assertEquals(MediaView.PICTURE, show(file("cfa-after.dng", shaped),
                "mediaview-cfa-after.png"));
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        String timings = "MediaView loaded, the 512x341 linear raw: " + before + " ms\n"
                + "MediaView loaded, the 488x488 CFA raw: " + mLoadMillis + " ms\n";
        try (OutputStream out = new FileOutputStream(
                new File(folder, "mediaview-cfa-timings.txt"))) {
            out.write(timings.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * The uncut file's 5568x3708 CFA raw in 330 JPEG XL tiles, where the run script has put it:
     * developed at full size and smaller, timed, with part of it kept losslessly for the host's
     * reference and the whole as a JPEG; and the viewer's copy of it timed against the 2048x1365
     * linear raw's and the JPEG preview's.
     */
    @Test
    public void aFullSizeCfaRawDevelops() throws IOException {
        File dng = new File(mContext.getFilesDir(), FULL_CFA);
        Assume.assumeTrue("No " + dng, dng.isFile());
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        StringBuilder timings = new StringBuilder("cores: "
                + Runtime.getRuntime().availableProcessors() + "\n");
        for (int sampleSize : new int[] {1, 1, 2, 4}) {
            long start = SystemClock.elapsedRealtime();
            Bitmap developed = LinearRawProbe.developCfa(dng, sampleSize);
            long millis = SystemClock.elapsedRealtime() - start;
            assertEquals((5472 + sampleSize - 1) / sampleSize, developed.getWidth());
            assertEquals(3648 / sampleSize, developed.getHeight());
            timings.append("develop at 1/").append(sampleSize).append(", ")
                    .append(developed.getWidth()).append('x').append(developed.getHeight())
                    .append(": ").append(millis).append(" ms\n");
            if (sampleSize == 1 && timings.indexOf("region") < 0) {
                writePng(Bitmap.createBitmap(developed, FULL_REGION[0], FULL_REGION[1],
                        FULL_REGION[2], FULL_REGION[3]), new File(folder, "full-cfa-region.png"));
                try (OutputStream out = new FileOutputStream(new File(folder, "full-cfa.jpg"))) {
                    developed.compress(Bitmap.CompressFormat.JPEG, 92, out);
                }
                timings.append("(region kept)\n");
            }
            developed.recycle();
        }
        long start = SystemClock.elapsedRealtime();
        assertNotNull(LinearRawProbe.rawPreview(mContext, dng));
        timings.append("viewer copy, the CFA raw developed and written as a JPEG: ")
                .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
        LinearOnlyAddOn.use(true);
        try {
            File copy = copyFile(dng, "full-linear.dng");
            start = SystemClock.elapsedRealtime();
            assertNotNull(LinearRawProbe.rawPreview(mContext, copy));
            timings.append("viewer copy, the 2048x1365 linear raw developed: ")
                    .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
        } finally {
            LinearOnlyAddOn.use(false);
        }
        PreviewOnlyAddOn.use(true);
        try {
            File copy = copyFile(dng, "full-preview.dng");
            start = SystemClock.elapsedRealtime();
            assertNotNull(LinearRawProbe.rawPreview(mContext, copy));
            timings.append("viewer copy, the 1024x683 JPEG preview copied: ")
                    .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
        } finally {
            PreviewOnlyAddOn.use(false);
        }
        try (OutputStream out = new FileOutputStream(new File(folder, "full-cfa-timings.txt"))) {
            out.write(timings.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * A region of a raw develops exactly as that part of the whole: a CFA raw's at sample sizes
     * 1, 2 and 4, across tile edges and with an odd crop; and a linear raw's at 1 and 2. The
     * averaged half-size developments are kept losslessly for the host's reference.
     */
    @Test
    public void aRawsRegionDevelopsExactlyAsTheWholeDoes() throws IOException {
        File folder = developFolder();
        File dng = copy(CFA_DNG);
        int[][] anywhere = {{0, 0, 200, 200}, {200, 200, 300, 300}, {250, 0, 488, 200},
                {0, 250, 488, 488}, {3, 5, 486, 487}};
        int[][] onTheGrid = {{0, 0, 256, 256}, {256, 0, 488, 256}, {0, 256, 488, 488},
                {100, 100, 300, 300}, {244, 244, 488, 488}};
        Bitmap whole = LinearRawProbe.developCfa(dng, 1);
        for (int[] r : anywhere) {
            assertSameAsWhole("CFA", whole, r, 1,
                    TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3], 1));
        }
        for (int sampleSize : new int[] {2, 4}) {
            Bitmap smaller = LinearRawProbe.developCfa(dng, sampleSize);
            assertEquals((488 + sampleSize - 1) / sampleSize, smaller.getWidth());
            if (sampleSize == 2) {
                writePng(smaller, new File(folder, "cfa-averaged-s2.png"));
            }
            for (int[] r : onTheGrid) {
                if (r[0] % sampleSize == 0 && r[1] % sampleSize == 0) {
                    assertSameAsWhole("CFA at 1/" + sampleSize, smaller, r, sampleSize,
                            TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3],
                                    sampleSize));
                }
            }
        }
        // The crop moved to 13, 15, a blue site first.
        byte[] odd = asset(CFA_DNG);
        int origin = u32(odd, entry(odd, CFA_IFD, 50719) + 8);
        put32(odd, origin, 13);
        put32(odd, origin + 8, 15);
        File oddFile = file("cfa-odd-regions.dng", odd);
        Bitmap oddWhole = LinearRawProbe.developCfa(oddFile, 1);
        Bitmap oddHalf = LinearRawProbe.developCfa(oddFile, 2);
        for (int[] r : onTheGrid) {
            assertSameAsWhole("odd crop", oddWhole, r, 1,
                    TiledRawProbe.developCfaRegion(oddFile, r[0], r[1], r[2], r[3], 1));
            assertSameAsWhole("odd crop at 1/2", oddHalf, r, 2,
                    TiledRawProbe.developCfaRegion(oddFile, r[0], r[1], r[2], r[3], 2));
        }
        // The 2048x1365 linear raw, in 352-pixel tiles.
        Bitmap linear = LinearRawProbe.develop(dng, 1);
        for (int[] r : new int[][] {{0, 0, 704, 352}, {300, 300, 1100, 900},
                {1700, 1000, 2048, 1365}}) {
            assertSameAsWhole("linear", linear, r, 1,
                    TiledRawProbe.developRegion(dng, r[0], r[1], r[2], r[3], 1));
        }
        Bitmap linearHalf = LinearRawProbe.develop(dng, 2);
        assertEquals(1024, linearHalf.getWidth());
        assertEquals(683, linearHalf.getHeight());
        writePng(linearHalf, new File(folder, "linear-averaged-s2.png"));
        for (int[] r : new int[][] {{352, 352, 1056, 1056}, {300, 300, 1100, 900}}) {
            assertSameAsWhole("linear at 1/2", linearHalf, r, 2,
                    TiledRawProbe.developRegion(dng, r[0], r[1], r[2], r[3], 2));
        }
    }

    /**
     * The uncut 5472x3648 CFA raw, where the run script has put it, opened as the viewers open
     * it: an overview developed once at 1/2 and found again, and full-detail tiles developed from
     * the raw alone, timed, with the native heap each way takes against the old whole
     * development and copy. Four tiles at the drake's head are kept for the host's reference.
     */
    @Test
    public void aFullSizeRawDevelopsATileAtATime() throws Exception {
        File dng = new File(mContext.getFilesDir(), FULL_CFA);
        Assume.assumeTrue("No " + dng, dng.isFile());
        tileByTile(dng, "full", 5, 1);
    }

    /**
     * The 50 MP CFA raw made from the uncut one (8160x6120 shown, 768 tiles), where the run
     * script has put it: as {@link #aFullSizeRawDevelopsATileAtATime}, with an overview at 1/4,
     * so tiles at 1/2 develop from the raw too.
     */
    @Test
    public void aFiftyMegapixelRawDevelopsATileAtATime() throws Exception {
        File dng = new File(mContext.getFilesDir(), BIG_CFA);
        Assume.assumeTrue("No " + dng, dng.isFile());
        tileByTile(dng, "big", 7, 5);
    }

    /**
     * Times and measures a raw opened the old way and tile by tile: the four viewer tiles from
     * a column and row at each sample size finer than the overview are developed, stitched and
     * kept losslessly.
     */
    private void tileByTile(File dng, String label, int column, int row) throws Exception {
        File folder = developFolder();
        StringBuilder report = new StringBuilder("cores: "
                + Runtime.getRuntime().availableProcessors() + "\n");
        TiledRawProbe.clearCache(mContext);
        HeapPeak heap = new HeapPeak();
        long start = SystemClock.elapsedRealtime();
        assertNotNull(LinearRawProbe.rawPreview(mContext, dng));
        report.append("before: developed whole and copied as a JPEG: ")
                .append(SystemClock.elapsedRealtime() - start).append(" ms, ")
                .append(heap.stop()).append('\n');

        TiledRawProbe.clearCache(mContext);
        heap = new HeapPeak();
        start = SystemClock.elapsedRealtime();
        TiledRawProbe.Opened opened = TiledRawProbe.open(mContext, dng,
                TiledRawProbe.maxOverviewPixels());
        long overviewMillis = SystemClock.elapsedRealtime() - start;
        int overview = opened.getOverviewSampleSize();
        assertTrue("overview at 1/" + overview, overview >= 2);
        report.append("after: ").append(opened.getWidth()).append('x')
                .append(opened.getHeight()).append(", overview developed at 1/").append(overview)
                .append(" and written: ").append(overviewMillis).append(" ms\n");
        try {
            for (int sampleSize = 1; sampleSize < overview; sampleSize *= 2) {
                int span = 512 * sampleSize;
                Bitmap stitched = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(stitched);
                int c0 = column / sampleSize;
                int r0 = row / sampleSize;
                for (int i = 0; i < 4; i++) {
                    int left = (c0 + i % 2) * span;
                    int top = (r0 + i / 2) * span;
                    long tileStart = SystemClock.elapsedRealtime();
                    Bitmap tile = opened.decode(left, top, left + span, top + span, sampleSize);
                    long tileMillis = SystemClock.elapsedRealtime() - tileStart;
                    assertNotNull(tile);
                    assertEquals(512, tile.getWidth());
                    assertEquals(512, tile.getHeight());
                    canvas.drawBitmap(tile, (i % 2) * 512, (i / 2) * 512, null);
                    tile.recycle();
                    report.append("  tile at 1/").append(sampleSize).append(", ").append(left)
                            .append(',').append(top).append(": ").append(tileMillis)
                            .append(" ms\n");
                }
                writePng(stitched, new File(folder, label + "-tiles-s" + sampleSize + ".png"));
                report.append("  kept: ").append(label).append("-tiles-s").append(sampleSize)
                        .append(".png, from ").append(c0 * span).append(',').append(r0 * span)
                        .append(", ").append(2 * span).append(" square\n");
                stitched.recycle();
            }
            long coarseStart = SystemClock.elapsedRealtime();
            Bitmap coarse = opened.decode(0, 0, opened.getWidth(), opened.getHeight(),
                    overview * 2);
            assertNotNull(coarse);
            report.append("  the whole at 1/").append(overview * 2).append(" from the overview: ")
                    .append(SystemClock.elapsedRealtime() - coarseStart).append(" ms\n");
            coarse.recycle();
        } finally {
            opened.close();
        }
        report.append("after, in all: ").append(heap.stop()).append('\n');
        start = SystemClock.elapsedRealtime();
        TiledRawProbe.open(mContext, dng, TiledRawProbe.maxOverviewPixels()).close();
        report.append("opened again, the overview found: ")
                .append(SystemClock.elapsedRealtime() - start).append(" ms\n");
        try (OutputStream out = new FileOutputStream(new File(folder, label + "-tiles.txt"))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Stage D's test files, where the run script has put them: the fixture's CFA raw with a lens's
     * shading and Android's four GainMaps that undo it, with dead and hot pixels and the opcodes
     * that fix them, with a WarpRectilinear, stored interleaved, and all of these at once; and its
     * 2048x1365 linear raw stored through a LinearizationTable. Each develops with its
     * corrections, kept losslessly for the host's reference with what an add-on that doesn't
     * correct shows; a region develops exactly as that part of the whole; the interleaved one is
     * the original exactly, and the shaded one the original but for rounding.
     */
    @Test
    public void correctedRawsDevelopAsTheyShould() throws IOException {
        File input = new File(mContext.getFilesDir(), "jxl-develop-input");
        Assume.assumeTrue("No Stage D files", new File(input, "cfa-all.dng").isFile());
        File folder = developFolder();
        File original = copy(CFA_DNG);
        Bitmap plain = LinearRawProbe.developCfa(original, 1);
        Bitmap plainHalf = LinearRawProbe.developCfa(original, 2);
        StringBuilder report = new StringBuilder();
        int[][] anywhere = {{0, 0, 200, 200}, {200, 200, 300, 300}, {3, 5, 486, 487}};
        int[][] onTheGrid = {{0, 0, 256, 256}, {244, 244, 488, 488}, {100, 0, 300, 488}};
        for (String kind : new String[] {"gain", "bad", "warp", "interleave", "all"}) {
            File dng = new File(input, "cfa-" + kind + ".dng");
            assertTrue(kind, TiledRawProbe.isCorrected(dng));
            long start = SystemClock.elapsedRealtime();
            Bitmap corrected = LinearRawProbe.developCfa(dng, 1);
            long millis = SystemClock.elapsedRealtime() - start;
            Bitmap half = LinearRawProbe.developCfa(dng, 2);
            writePng(corrected, new File(folder, "cfa-" + kind + ".png"));
            writePng(half, new File(folder, "cfa-" + kind + "-s2.png"));
            Bitmap uncorrected = TiledRawProbe.developCfaUncorrected(dng, 1);
            if (uncorrected != null) {
                writePng(uncorrected, new File(folder, "cfa-" + kind + "-uncorrected.png"));
            }
            for (int[] r : anywhere) {
                assertSameAsWhole(kind, corrected, r, 1,
                        TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3], 1));
            }
            for (int[] r : onTheGrid) {
                assertSameAsWhole(kind + " at 1/2", half, r, 2,
                        TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3], 2));
            }
            double[] difference = difference(corrected, plain);
            double[] halfDifference = difference(half, plainHalf);
            report.append(kind).append(": developed in ").append(millis).append(" ms; from the ")
                    .append("original, mean ").append(String.format(Locale.US, "%.3f",
                            difference[0])).append(" and largest ").append((int) difference[1])
                    .append(" levels; at 1/2, ").append(String.format(Locale.US, "%.3f",
                            halfDifference[0])).append(" and ").append((int) halfDifference[1]);
            if (uncorrected != null) {
                double[] skipped = difference(uncorrected, plain);
                report.append("; uncorrected, ").append(String.format(Locale.US, "%.3f",
                        skipped[0])).append(" and ").append((int) skipped[1]);
            } else {
                report.append("; refused uncorrected");
            }
            report.append('\n');
            if (kind.equals("interleave")) {
                assertEquals("interleaved, largest difference", 0, (int) difference[1]);
                assertEquals("interleaved at 1/2", 0, (int) halfDifference[1]);
            }
            if (kind.equals("gain")) {
                assertTrue("shaded, mean " + difference[0], difference[0] < 0.1);
                assertTrue("shaded, largest " + difference[1], difference[1] <= 2);
            }
        }
        File table = new File(input, "linear-table.dng");
        if (table.isFile()) {
            Bitmap linear = LinearRawProbe.develop(original, 1);
            Bitmap tabled = LinearRawProbe.develop(table, 1);
            writePng(tabled, new File(folder, "linear-table.png"));
            double[] difference = difference(tabled, linear);
            report.append("linear raw through its table: from the original, mean ")
                    .append(String.format(Locale.US, "%.4f", difference[0]))
                    .append(" and largest ").append((int) difference[1]).append(" levels\n");
            assertTrue("table, largest " + difference[1], difference[1] <= 2);
        }
        try (OutputStream out = new FileOutputStream(new File(folder, "corrected.txt"))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Stage E1's test files, where the run script has put them: the fixture's 2048x1365 linear
     * raw with a lens's shading and GainMaps on each plane that undo it, darkened by a vignette
     * with the FixVignetteRadial that undoes it, with a WarpRectilinear, with a WarpRectilinear2,
     * stored interleaved, and all at once; and the CFA fixture with a vignette and with a
     * WarpRectilinear2. Each develops with its corrections at 1/1 and 1/2, kept losslessly for
     * the host's reference with what an add-on that doesn't correct shows; regions develop exactly
     * as that part of the whole. The interleaved raw is exactly the same samples stored plainly
     * (the warped file's, its warp skipped), and the shaded ones the original but for rounding:
     * the original's tiles are lossy, decoded as floats, and the test files hold them as 16-bit
     * integers.
     */
    @Test
    public void correctedLinearRawsDevelopAsTheyShould() throws IOException {
        File input = new File(mContext.getFilesDir(), "jxl-develop-input");
        Assume.assumeTrue("No Stage E1 files", new File(input, "linear-all.dng").isFile());
        File folder = developFolder();
        StringBuilder report = new StringBuilder();
        File original = copy(DNG);
        Bitmap plain = LinearRawProbe.develop(original, 1);
        int[][] anywhere = {{0, 0, 300, 300}, {340, 340, 720, 700}, {1001, 603, 2048, 1365}};
        int[][] onTheGrid = {{0, 0, 512, 512}, {1024, 512, 2048, 1365}, {512, 256, 1536, 1024}};
        Bitmap sameSamples = TiledRawProbe.developLinearUncorrected(
                new File(input, "linear-warp.dng"), 1);
        for (String kind : new String[] {"gain", "vignette", "warp", "warp2", "interleave",
                "all"}) {
            File dng = new File(input, "linear-" + kind + ".dng");
            assertTrue(kind, TiledRawProbe.isLinearCorrected(dng));
            long start = SystemClock.elapsedRealtime();
            Bitmap corrected = LinearRawProbe.develop(dng, 1);
            long millis = SystemClock.elapsedRealtime() - start;
            Bitmap half = LinearRawProbe.develop(dng, 2);
            writePng(corrected, new File(folder, "linear-" + kind + ".png"));
            writePng(half, new File(folder, "linear-" + kind + "-s2.png"));
            Bitmap uncorrected = TiledRawProbe.developLinearUncorrected(dng, 1);
            if (uncorrected != null) {
                writePng(uncorrected, new File(folder, "linear-" + kind + "-uncorrected.png"));
            }
            for (int[] r : anywhere) {
                assertSameAsWhole("linear " + kind, corrected, r, 1,
                        TiledRawProbe.developRegion(dng, r[0], r[1], r[2], r[3], 1));
            }
            for (int[] r : onTheGrid) {
                assertSameAsWhole("linear " + kind + " at 1/2", half, r, 2,
                        TiledRawProbe.developRegion(dng, r[0], r[1], r[2], r[3], 2));
            }
            double[] difference = difference(corrected, plain);
            report.append("linear ").append(kind).append(": developed in ").append(millis)
                    .append(" ms; from the original, mean ").append(String.format(Locale.US,
                            "%.3f", difference[0])).append(" and largest ")
                    .append((int) difference[1]);
            if (uncorrected != null) {
                double[] skipped = difference(uncorrected, plain);
                report.append("; uncorrected, ").append(String.format(Locale.US, "%.3f",
                        skipped[0])).append(" and ").append((int) skipped[1]);
            } else {
                report.append("; refused uncorrected");
            }
            report.append('\n');
            if (kind.equals("interleave")) {
                double[] same = difference(corrected, sameSamples);
                report.append("  from the same samples stored plainly, largest ")
                        .append((int) same[1]).append('\n');
                assertEquals("interleaved, largest difference", 0, (int) same[1]);
            }
            if (kind.equals("gain") || kind.equals("vignette") || kind.equals("interleave")) {
                assertTrue(kind + ", largest " + difference[1], difference[1] <= 2);
            }
        }
        File cfaOriginal = copy(CFA_DNG);
        Bitmap cfaPlain = LinearRawProbe.developCfa(cfaOriginal, 1);
        int[][] cfaAnywhere = {{0, 0, 200, 200}, {200, 200, 300, 300}, {3, 5, 486, 487}};
        int[][] cfaOnTheGrid = {{0, 0, 256, 256}, {244, 244, 488, 488}, {100, 0, 300, 488}};
        for (String kind : new String[] {"vignette", "warp2"}) {
            File dng = new File(input, "cfa-" + kind + ".dng");
            assertTrue(kind, TiledRawProbe.isCorrected(dng));
            Bitmap corrected = LinearRawProbe.developCfa(dng, 1);
            Bitmap half = LinearRawProbe.developCfa(dng, 2);
            writePng(corrected, new File(folder, "cfa-" + kind + ".png"));
            writePng(half, new File(folder, "cfa-" + kind + "-s2.png"));
            Bitmap uncorrected = TiledRawProbe.developCfaUncorrected(dng, 1);
            writePng(uncorrected, new File(folder, "cfa-" + kind + "-uncorrected.png"));
            for (int[] r : cfaAnywhere) {
                assertSameAsWhole("CFA " + kind, corrected, r, 1,
                        TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3], 1));
            }
            for (int[] r : cfaOnTheGrid) {
                assertSameAsWhole("CFA " + kind + " at 1/2", half, r, 2,
                        TiledRawProbe.developCfaRegion(dng, r[0], r[1], r[2], r[3], 2));
            }
            double[] difference = difference(corrected, cfaPlain);
            double[] skipped = difference(uncorrected, cfaPlain);
            report.append("CFA ").append(kind).append(": from the original, mean ")
                    .append(String.format(Locale.US, "%.3f", difference[0]))
                    .append(" and largest ").append((int) difference[1])
                    .append("; uncorrected, ").append(String.format(Locale.US, "%.3f",
                            skipped[0])).append(" and ").append((int) skipped[1]).append('\n');
            if (kind.equals("vignette")) {
                assertTrue("CFA vignette, largest " + difference[1], difference[1] <= 2);
            }
        }
        try (OutputStream out = new FileOutputStream(new File(folder, "corrected-e1.txt"))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Stage E2's test files, where the run script has put them, and the fixtures themselves: each
     * camera profile's look rendered, its ProfileHueSatMap, ProfileLookTable, ProfileToneCurve,
     * their sRGB encodings and a negative exposure alone or together, kept losslessly for the
     * host's reference with how an add-on without looks renders the fixtures. Regions of a linear
     * and a CFA raw rendered with a look develop exactly as that part of the whole.
     */
    @Test
    public void profileLooksRenderAsTheyShould() throws IOException {
        File input = new File(mContext.getFilesDir(), "jxl-develop-input");
        Assume.assumeTrue("No Stage E2 files", new File(input, "linear-look-all.dng").isFile());
        File folder = developFolder();
        StringBuilder report = new StringBuilder();
        File linear = copy(DNG);
        File cfa = copy(CFA_DNG);
        assertTrue(LinearRawProbe.hasLook(linear));
        writePng(LinearRawProbe.developWithoutLook(linear, 1), new File(folder,
                "linear-plain.png"));
        writePng(LinearRawProbe.developCfaWithoutLook(cfa, 1), new File(folder,
                "cfa-plain.png"));
        String[] kinds = {"", "-hsm", "-table", "-curve", "-srgb", "-dark", "-all"};
        for (String kind : kinds) {
            File linearDng = kind.isEmpty() ? linear : new File(input, "linear-look" + kind
                    + ".dng");
            File cfaDng = kind.isEmpty() ? cfa : new File(input, "cfa-look" + kind + ".dng");
            long start = SystemClock.elapsedRealtime();
            Bitmap linearLook = LinearRawProbe.develop(linearDng, 1);
            long linearMillis = SystemClock.elapsedRealtime() - start;
            start = SystemClock.elapsedRealtime();
            Bitmap cfaLook = LinearRawProbe.developCfa(cfaDng, 1);
            long cfaMillis = SystemClock.elapsedRealtime() - start;
            writePng(linearLook, new File(folder, "linear-look" + kind + ".png"));
            writePng(cfaLook, new File(folder, "cfa-look" + kind + ".png"));
            report.append("look").append(kind.isEmpty() ? " (the fixture's)" : kind)
                    .append(": linear raw in ").append(linearMillis).append(" ms, CFA raw in ")
                    .append(cfaMillis).append(" ms\n");
            if (kind.equals("-all")) {
                Bitmap linearHalf = LinearRawProbe.develop(linearDng, 2);
                Bitmap cfaHalf = LinearRawProbe.developCfa(cfaDng, 2);
                writePng(linearHalf, new File(folder, "linear-look-all-s2.png"));
                writePng(cfaHalf, new File(folder, "cfa-look-all-s2.png"));
                int[][] linearRegions = {{0, 0, 300, 300}, {1001, 603, 2048, 1365}};
                for (int[] r : linearRegions) {
                    assertSameAsWhole("linear look", linearLook, r, 1,
                            TiledRawProbe.developRegion(linearDng, r[0], r[1], r[2], r[3], 1));
                }
                int[] linearGrid = {512, 256, 1536, 1024};
                assertSameAsWhole("linear look at 1/2", linearHalf, linearGrid, 2,
                        TiledRawProbe.developRegion(linearDng, linearGrid[0], linearGrid[1],
                                linearGrid[2], linearGrid[3], 2));
                int[][] cfaRegions = {{0, 0, 200, 200}, {3, 5, 486, 487}};
                for (int[] r : cfaRegions) {
                    assertSameAsWhole("CFA look", cfaLook, r, 1,
                            TiledRawProbe.developCfaRegion(cfaDng, r[0], r[1], r[2], r[3], 1));
                }
                int[] cfaGrid = {244, 244, 488, 488};
                assertSameAsWhole("CFA look at 1/2", cfaHalf, cfaGrid, 2,
                        TiledRawProbe.developCfaRegion(cfaDng, cfaGrid[0], cfaGrid[1], cfaGrid[2],
                                cfaGrid[3], 2));
            }
        }
        try (OutputStream out = new FileOutputStream(new File(folder, "looks.txt"))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Stage D's 50 MP raw with a phone's corrections (Android's GainMaps over a lens's shading,
     * bad pixels and a WarpRectilinear), where the run script has put it: as
     * {@link #aFiftyMegapixelRawDevelopsATileAtATime}, every tile gathered with its corrections.
     */
    @Test
    public void aCorrectedFiftyMegapixelRawDevelopsATileAtATime() throws Exception {
        File dng = new File(mContext.getFilesDir(), "jxl-develop-input/big-phone.dng");
        Assume.assumeTrue("No " + dng, dng.isFile());
        assertTrue(TiledRawProbe.isCorrected(dng));
        tileByTile(dng, "phone", 7, 5);
    }

    /** As {@link #theViewerZoomsIntoAFiftyMegapixelRaw}, on the corrected 50 MP raw. */
    @Test
    public void theViewerZoomsIntoACorrectedFiftyMegapixelRaw() throws Exception {
        File dng = new File(mContext.getFilesDir(), "jxl-develop-input/big-phone.dng");
        Assume.assumeTrue("No " + dng, dng.isFile());
        zoomIn(dng, "phone", 4080, 3060, false);
    }

    /** The mean and largest difference of two bitmaps of a size, over every channel. */
    private static double[] difference(Bitmap a, Bitmap b) {
        assertEquals(b.getWidth(), a.getWidth());
        assertEquals(b.getHeight(), a.getHeight());
        int[] pa = new int[a.getWidth() * a.getHeight()];
        int[] pb = new int[pa.length];
        a.getPixels(pa, 0, a.getWidth(), 0, 0, a.getWidth(), a.getHeight());
        b.getPixels(pb, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        long total = 0;
        int largest = 0;
        for (int i = 0; i < pa.length; i++) {
            for (int shift = 0; shift < 24; shift += 8) {
                int d = Math.abs(((pa[i] >> shift) & 0xFF) - ((pb[i] >> shift) & 0xFF));
                total += d;
                largest = Math.max(largest, d);
            }
        }
        return new double[] {total / (3.0 * pa.length), largest};
    }

    /**
     * LargeImageView on the uncut raw, the old way and tile by tile: opened, then zoomed to the
     * drake's head at full detail, then dragged across; each timed until no tile on screen is
     * missing, screenshotted, and the native heap's peak kept.
     */
    @Test
    public void theViewerZoomsIntoAFullSizeRaw() throws Exception {
        File dng = new File(mContext.getFilesDir(), FULL_CFA);
        Assume.assumeTrue("No " + dng, dng.isFile());
        zoomIn(dng, "full", FULL_REGION[0] + 512, FULL_REGION[1] + 512, true);
    }

    /** As {@link #theViewerZoomsIntoAFullSizeRaw}, on the 50 MP raw. */
    @Test
    public void theViewerZoomsIntoAFiftyMegapixelRaw() throws Exception {
        File dng = new File(mContext.getFilesDir(), BIG_CFA);
        Assume.assumeTrue("No " + dng, dng.isFile());
        zoomIn(dng, "big", 4080, 3060, true);
    }

    /** As {@link #theViewerZoomsIntoAFullSizeRaw}: with copy, the old way first. */
    private void zoomIn(File dng, String label, float x, float y, boolean copy)
            throws Exception {
        File folder = developFolder();
        StringBuilder report = new StringBuilder();
        for (boolean tiles : copy ? new boolean[] {false, true} : new boolean[] {true}) {
            String mode = label + (tiles ? "-tiles" : "-copy");
            TiledRawProbe.clearCache(mContext);
            HeapPeak heap = new HeapPeak();
            CountDownLatch loaded = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean();
            AtomicReference<LargeImageView> shown = new AtomicReference<>();
            try (ActivityScenario<JxlTestActivity> scenario =
                    ActivityScenario.launch(JxlTestActivity.class)) {
                long start = SystemClock.elapsedRealtime();
                scenario.onActivity(activity -> {
                    LargeImageView view = TiledRawProbe.newView(activity, tiles);
                    view.setImageLoadListener(new ImageLoadListener() {
                        @Override
                        public void onImageLoaded() {
                            loaded.countDown();
                        }

                        @Override
                        public void onImageFailed() {
                            failed.set(true);
                            loaded.countDown();
                        }
                    });
                    activity.setContentView(view);
                    view.setFile(dng);
                    shown.set(view);
                });
                assertTrue(mode + " never loaded", loaded.await(180, TimeUnit.SECONDS));
                assertFalse(mode + " failed", failed.get());
                LargeImageView view = shown.get();
                report.append(mode).append(": loaded ")
                        .append(SystemClock.elapsedRealtime() - start).append(" ms");
                report.append(", fit sharp ").append(awaitTiles(view)).append(" ms");
                screenshot(folder, mode + "-fit.png");
                InstrumentationRegistry.getInstrumentation().runOnMainSync(
                        () -> TiledRawProbe.zoom(view, 1f, x, y));
                report.append(", 1:1 sharp ").append(awaitTiles(view)).append(" ms");
                screenshot(folder, mode + "-1x.png");
                for (int i = 0; i < 3; i++) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync(
                            () -> TiledRawProbe.pan(view, -300, -200));
                    report.append(", pan ").append(awaitTiles(view)).append(" ms");
                }
                AtomicLong pixels = new AtomicLong();
                InstrumentationRegistry.getInstrumentation().runOnMainSync(
                        () -> pixels.set(TiledRawProbe.peakPixels(view)));
                report.append(", view's peak ").append(pixels.get() * 4 / (1024 * 1024))
                        .append(" MB of pixels; ").append(heap.stop()).append('\n');
            }
        }
        try (OutputStream out = new FileOutputStream(new File(folder, label + "-viewer.txt"))) {
            out.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Waits until no tile on screen is missing at the detail shown, and says how long. */
    private static long awaitTiles(LargeImageView view) {
        long start = SystemClock.elapsedRealtime();
        AtomicInteger missing = new AtomicInteger();
        do {
            SystemClock.sleep(50);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                view.invalidate();
                missing.set(TiledRawProbe.shownSampleSize(view) < 0 ? 1
                        : TiledRawProbe.missingTiles(view));
            });
        } while (missing.get() > 0 && SystemClock.elapsedRealtime() - start < 120_000);
        assertEquals("tiles still missing", 0, missing.get());
        return SystemClock.elapsedRealtime() - start;
    }

    private void screenshot(File folder, String name) throws IOException {
        SystemClock.sleep(300);
        Bitmap shot = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        assertNotNull(shot);
        writePng(shot, new File(folder, name));
    }

    private File developFolder() {
        File folder = new File(mContext.getExternalFilesDir(null), DEVELOP);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        return folder;
    }

    /** A region's development is pixel for pixel the whole's at the same place. */
    private static void assertSameAsWhole(String what, Bitmap whole, int[] region, int sampleSize,
            Bitmap part) {
        String where = what + " " + Arrays.toString(region);
        assertNotNull(where, part);
        int left = region[0] / sampleSize;
        int top = region[1] / sampleSize;
        int width = (region[2] - region[0] + sampleSize - 1) / sampleSize;
        int height = (region[3] - region[1] + sampleSize - 1) / sampleSize;
        assertEquals(where, width, part.getWidth());
        assertEquals(where, height, part.getHeight());
        int[] ours = new int[width * height];
        int[] theirs = new int[width * height];
        part.getPixels(ours, 0, width, 0, 0, width, height);
        whole.getPixels(theirs, 0, width, left, top, width, height);
        int differ = 0;
        for (int i = 0; i < ours.length; i++) {
            if (ours[i] != theirs[i]) {
                differ++;
            }
        }
        assertEquals(where + ": pixels that differ", 0, differ);
    }

    /**
     * The most the native heap, where bitmaps' pixels and libjxl's buffers live, and the Java
     * heap hold above where they started, sampled on a thread of its own every 5 ms.
     */
    private static final class HeapPeak {
        /** The native heap's bytes at the start. */
        private final long mNativeStart;

        /** The Java heap's bytes at the start. */
        private final long mJavaStart;

        /** The most bytes the native heap has held. */
        private volatile long mNativePeak;

        /** The most bytes the Java heap has held. */
        private volatile long mJavaPeak;

        /** Whether to keep sampling. */
        private volatile boolean mRunning = true;

        /** Samples. */
        private final Thread mThread;

        HeapPeak() {
            System.gc();
            System.runFinalization();
            System.gc();
            mNativeStart = Debug.getNativeHeapAllocatedSize();
            mJavaStart = javaHeap();
            mNativePeak = mNativeStart;
            mJavaPeak = mJavaStart;
            mThread = new Thread(() -> {
                while (mRunning) {
                    mNativePeak = Math.max(mNativePeak, Debug.getNativeHeapAllocatedSize());
                    mJavaPeak = Math.max(mJavaPeak, javaHeap());
                    SystemClock.sleep(5);
                }
            });
            mThread.start();
        }

        private static long javaHeap() {
            Runtime runtime = Runtime.getRuntime();
            return runtime.totalMemory() - runtime.freeMemory();
        }

        /** Stops sampling, and says how much more each heap held at most. */
        String stop() throws InterruptedException {
            mRunning = false;
            mThread.join();
            return String.format(Locale.US, "native heap +%.0f MB, Java heap +%.0f MB at most",
                    (mNativePeak - mNativeStart) / 1048576.0,
                    (mJavaPeak - mJavaStart) / 1048576.0);
        }
    }

    /** A copy of a file, under another name in the test's folder, streamed. */
    private File copyFile(File from, String name) throws IOException {
        File to = new File(mFolder, name);
        try (InputStream in = new java.io.FileInputStream(from);
                OutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return to;
    }

    private static void writePng(Bitmap bitmap, File file) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static String format(double[] difference) {
        return String.format(Locale.US, " %.2f %.2f %.2f, %.1f", difference[0], difference[1],
                difference[2], difference[3]);
    }

    /**
     * The developed CFA crop against a rendering of the whole picture, in 61-pixel blocks of the
     * crop, each against the part of the rendering that shows the same scene.
     *
     * @return the mean absolute difference of each channel, and the largest of any block's
     */
    private static double[] compareBlocks(Bitmap crop, Bitmap whole) {
        double scaleX = (double) whole.getWidth() / PICTURE[0];
        double scaleY = (double) whole.getHeight() / PICTURE[1];
        double[] result = new double[4];
        int blocks = 0;
        for (int row = 0; row < 8; row++) {
            for (int column = 0; column < 8; column++) {
                double[] ours = blockMean(crop, column * 61, row * 61, 61);
                double[] theirs = meanOver(whole, (CFA_IN_PICTURE[0] + column * 61) * scaleX,
                        (CFA_IN_PICTURE[1] + row * 61) * scaleY,
                        (CFA_IN_PICTURE[0] + column * 61 + 61) * scaleX,
                        (CFA_IN_PICTURE[1] + row * 61 + 61) * scaleY);
                for (int c = 0; c < 3; c++) {
                    double difference = Math.abs(ours[c] - theirs[c]);
                    result[c] += difference;
                    result[3] = Math.max(result[3], difference);
                }
                blocks++;
            }
        }
        for (int c = 0; c < 3; c++) {
            result[c] /= blocks;
        }
        return result;
    }

    /** The mean colour of the pixels whose centres lie in a rectangle of a bitmap. */
    private static double[] meanOver(Bitmap bitmap, double left, double top, double right,
            double bottom) {
        double[] sum = new double[3];
        int count = 0;
        for (int y = (int) Math.ceil(top - 0.5); y + 0.5 < bottom; y++) {
            for (int x = (int) Math.ceil(left - 0.5); x + 0.5 < right; x++) {
                int color = bitmap.getPixel(x, y);
                sum[0] += Color.red(color);
                sum[1] += Color.green(color);
                sum[2] += Color.blue(color);
                count++;
            }
        }
        return new double[] {sum[0] / count, sum[1] / count, sum[2] / count};
    }

    /** The mean colour of a square of a bitmap, clipped to it. */
    private static double[] blockMean(Bitmap bitmap, int left, int top, int side) {
        double[] sum = new double[3];
        int count = 0;
        for (int y = top; y < Math.min(top + side, bitmap.getHeight()); y++) {
            for (int x = left; x < Math.min(left + side, bitmap.getWidth()); x++) {
                int color = bitmap.getPixel(x, y);
                sum[0] += Color.red(color);
                sum[1] += Color.green(color);
                sum[2] += Color.blue(color);
                count++;
            }
        }
        return new double[] {sum[0] / count, sum[1] / count, sum[2] / count};
    }

    /** Shows a file in MediaView, keeps a screenshot, and says what it was shown as. */
    private int show(File file, String screenshot) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger type = new AtomicInteger(-1);
        AtomicBoolean failed = new AtomicBoolean();
        try (ActivityScenario<JxlTestActivity> scenario =
                ActivityScenario.launch(JxlTestActivity.class)) {
            scenario.onActivity(activity -> {
                MediaView view = activity.getMediaView();
                view.setMediaListener(new MediaListener() {
                    @Override
                    public void onMediaLoaded(int loaded) {
                        type.set(loaded);
                        done.countDown();
                    }

                    @Override
                    public void onMediaFailed() {
                        failed.set(true);
                        done.countDown();
                    }
                });
                view.setFile(file);
            });
            long start = SystemClock.elapsedRealtime();
            assertTrue(done.await(20, TimeUnit.SECONDS));
            mLoadMillis = SystemClock.elapsedRealtime() - start;
            assertFalse(failed.get());
            // The picture's tiles decode after it reports loaded.
            SystemClock.sleep(1500);
            Bitmap shot = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                    .takeScreenshot();
            assertNotNull(shot);
            File folder = new File(mContext.getExternalFilesDir(null), SCREENSHOTS);
            assertTrue(folder.isDirectory() || folder.mkdirs());
            try (OutputStream out = new FileOutputStream(new File(folder, screenshot))) {
                shot.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            // Something other than the black behind it is drawn in the middle.
            int center = shot.getPixel(shot.getWidth() / 2, shot.getHeight() / 2);
            int quarter = shot.getPixel(shot.getWidth() / 2, shot.getHeight() / 3);
            assertTrue(luminance(center) > 0 || luminance(quarter) > 0);
        }
        return type.get();
    }

    @Test
    public void pictureEditorReadsAJpegXl() throws Exception {
        File output = new File(mFolder, "edited.jpg");
        PictureEditor editor = new PictureEditor(mContext, Uri.fromFile(copy(ORIENTED)), output,
                new PictureEdits.Builder().setRotationDegrees(90).build());
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean edited = new AtomicBoolean();
        editor.setOnPictureEditedListener(new PictureEditor.OnPictureEditedListener() {
            @Override
            public void onPictureEdited(File file) {
                edited.set(true);
                done.countDown();
            }

            @Override
            public void onFailure() {
                done.countDown();
            }
        });
        InstrumentationRegistry.getInstrumentation().runOnMainSync(editor::start);
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertTrue(edited.get());

        // Decoded upright, 606x500, then turned a quarter clockwise.
        Bitmap seen = BitmapFactory.decodeFile(output.getAbsolutePath());
        assertEquals(500, seen.getWidth());
        assertEquals(606, seen.getHeight());
        Bitmap upright = decode(asset(ORIENTED));
        long difference = 0;
        int samples = 0;
        for (int y = 0; y < seen.getHeight(); y += 11) {
            for (int x = 0; x < seen.getWidth(); x += 13) {
                // A quarter turn clockwise: the seen (x, y) was upright (y, h - 1 - x).
                int expected = upright.getPixel(y, upright.getHeight() - 1 - x);
                int actual = seen.getPixel(x, y);
                difference += Math.abs(Color.red(expected) - Color.red(actual))
                        + Math.abs(Color.green(expected) - Color.green(actual))
                        + Math.abs(Color.blue(expected) - Color.blue(actual));
                samples += 3;
            }
        }
        // JPEG's own loss, and no more.
        assertTrue("mean difference " + difference / (double) samples,
                difference / (double) samples < 6);
        assertEquals(0, MediaTags.open(output).getRotation());
    }

    private static void assertClose(String message, int expected, int actual, int tolerance) {
        for (int shift = 0; shift < 32; shift += 8) {
            int difference = Math.abs(((expected >> shift) & 0xFF) - ((actual >> shift) & 0xFF));
            assertTrue(message + ": " + Integer.toHexString(expected) + " and "
                    + Integer.toHexString(actual), difference <= tolerance);
        }
    }

    private static double luminance(int color) {
        return 0.2126 * Color.red(color) + 0.7152 * Color.green(color)
                + 0.0722 * Color.blue(color);
    }

    // ---------- Boxes and Brotli, written out here as the library keeps its own private ----------

    /**
     * A Brotli stream that stores its data uncompressed, which every Brotli decoder reads: a
     * 16-bit window, one uncompressed meta-block, then an empty last one.
     */
    private static byte[] brotliStored(byte[] data) {
        long bits = ((long) (data.length - 1) << 4) | (1L << 20);
        return concat(new byte[] {(byte) bits, (byte) (bits >> 8), (byte) (bits >> 16)}, data,
                new byte[] {0x03});
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    private static byte[] box(String type, byte[] contents) {
        int size = 8 + contents.length;
        return concat(new byte[] {(byte) (size >> 24), (byte) (size >> 16), (byte) (size >> 8),
                (byte) size}, type.getBytes(StandardCharsets.US_ASCII), contents);
    }

    /** Each top-level box as {offset, header size, whole size, type}. */
    private static long[][] boxes(byte[] file) {
        java.util.List<long[]> boxes = new java.util.ArrayList<>();
        int at = 0;
        while (at + 8 <= file.length) {
            long size = ((file[at] & 0xFFL) << 24) | ((file[at + 1] & 0xFF) << 16)
                    | ((file[at + 2] & 0xFF) << 8) | (file[at + 3] & 0xFF);
            int header = 8;
            if (size == 1) {
                size = 0;
                for (int i = 0; i < 8; i++) {
                    size = (size << 8) | (file[at + 8 + i] & 0xFF);
                }
                header = 16;
            } else if (size == 0) {
                size = file.length - at;
            }
            long type = ((file[at + 4] & 0xFFL) << 24) | ((file[at + 5] & 0xFF) << 16)
                    | ((file[at + 6] & 0xFF) << 8) | (file[at + 7] & 0xFF);
            boxes.add(new long[] {at, header, size, type});
            at += (int) size;
        }
        return boxes.toArray(new long[0][]);
    }

    private static long type(String type) {
        byte[] bytes = type.getBytes(StandardCharsets.US_ASCII);
        return ((bytes[0] & 0xFFL) << 24) | ((bytes[1] & 0xFF) << 16) | ((bytes[2] & 0xFF) << 8)
                | (bytes[3] & 0xFF);
    }

    private static byte[] boxContents(byte[] file, String type) {
        for (long[] box : boxes(file)) {
            if (box[3] == type(type)) {
                return Arrays.copyOfRange(file, (int) (box[0] + box[1]), (int) (box[0] + box[2]));
            }
        }
        return null;
    }

    /**
     * The unit tests' Lightroom DNG laid out as ProRAW is (see the unit tests' JxlDngFiles): its
     * JPEG XL linear raw is the main image, its CFA raw a reduced-resolution one, its
     * reduced-resolution JPEG XL images rendered RGB previews, and its JPEG preview no longer
     * marked JPEG. Each change is one value in an IFD entry.
     */
    private static byte[] proRawShaped() throws IOException {
        // {IFD offset, tag, value}: NewSubFileType 254, Compression 259, Photometric 262.
        return changed(new int[][] {{159978, 254, 1}, {163076, 254, 0}, {163652, 259, 1},
                {164056, 262, 2}, {164774, 262, 2}, {165316, 262, 2}});
    }

    /**
     * The Lightroom DNG with its 2048x1365 JPEG XL linear raw as the main image, as ProRAW keeps
     * its linear raw, and its CFA raw a reduced-resolution one. Its JPEG preview stays.
     */
    private static byte[] linearRawMain() throws IOException {
        return changed(new int[][] {{159978, 254, 1}, {164056, 254, 0}});
    }

    /**
     * The CFA DNG with IFD0's SubIFDs cut to the CFA raw, the enhanced raw and the two smallest
     * linear raws (512x341 and 256x171), as the unit tests' JxlDngFiles.cfaMain cuts them.
     */
    private static byte[] cfaMain() throws IOException {
        byte[] file = asset(CFA_DNG);
        int subIfds = entry(file, IFD0, 330);
        int array = u32(file, subIfds + 8);
        int[] kept = {SUB_IFDS[0], SUB_IFDS[1], SUB_IFDS[4], SUB_IFDS[5]};
        for (int i = 0; i < kept.length; i++) {
            put32(file, array + 4 * i, kept[i]);
        }
        put32(file, subIfds + 4, kept.length);
        return file;
    }

    /** Where a tag's entry starts in a little-endian IFD. */
    private static int entry(byte[] file, int ifd, int tag) {
        int count = (file[ifd] & 0xFF) | (file[ifd + 1] & 0xFF) << 8;
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + 12 * i;
            if (((file[entry] & 0xFF) | (file[entry + 1] & 0xFF) << 8) == tag) {
                return entry;
            }
        }
        throw new AssertionError("No tag " + tag);
    }

    private static int u32(byte[] file, int at) {
        return (file[at] & 0xFF) | (file[at + 1] & 0xFF) << 8 | (file[at + 2] & 0xFF) << 16
                | (file[at + 3] & 0xFF) << 24;
    }

    private static void put32(byte[] file, int at, int value) {
        for (int b = 0; b < 4; b++) {
            file[at + b] = (byte) (value >> (8 * b));
        }
    }

    /** The Lightroom DNG with inline IFD values changed, each {IFD offset, tag, value}. */
    private static byte[] changed(int[][] changes) throws IOException {
        byte[] file = asset(DNG);
        for (int[] change : changes) {
            int count = (file[change[0]] & 0xFF) | (file[change[0] + 1] & 0xFF) << 8;
            boolean found = false;
            for (int i = 0; i < count && !found; i++) {
                int entry = change[0] + 2 + 12 * i;
                int tag = (file[entry] & 0xFF) | (file[entry + 1] & 0xFF) << 8;
                if (tag == change[1]) {
                    int size = file[entry + 2] == 3 ? 2 : 4;
                    for (int b = 0; b < size; b++) {
                        file[entry + 8 + b] = (byte) (change[2] >> (8 * b));
                    }
                    found = true;
                }
            }
            assertTrue("tag " + change[1], found);
        }
        return file;
    }

    /**
     * A container with its codestream box split into partial codestream boxes at the given
     * offsets: each piece after its index, the last one's with the high bit set.
     */
    private static byte[] inParts(byte[] file, int... cuts) {
        byte[] codestream = boxContents(file, "jxlc");
        ByteArrayOutputStream parts = new ByteArrayOutputStream();
        int from = 0;
        for (int i = 0; i <= cuts.length; i++) {
            int to = i < cuts.length ? cuts[i] : codestream.length;
            int index = i < cuts.length ? i : 0x80000000 | i;
            byte[] part = box("jxlp", concat(new byte[] {(byte) (index >> 24),
                    (byte) (index >> 16), (byte) (index >> 8), (byte) index},
                    Arrays.copyOfRange(codestream, from, to)));
            parts.write(part, 0, part.length);
            from = to;
        }
        return replaceBox(file, "jxlc", parts.toByteArray());
    }

    private static byte[] replaceBox(byte[] file, String type, byte[] with) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long[] box : boxes(file)) {
            if (box[3] == type(type)) {
                out.write(with, 0, with.length);
            } else {
                out.write(file, (int) box[0], (int) box[2]);
            }
        }
        return out.toByteArray();
    }
}
