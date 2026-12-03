package com.xlythe.view.camera.jxl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.PreviewOnlyAddOn;
import com.xlythe.view.camera.edit.PictureEditor;
import com.xlythe.view.camera.edit.PictureEdits;
import com.xlythe.view.camera.viewer.LinearRawProbe;
import com.xlythe.view.camera.viewer.MediaListener;
import com.xlythe.view.camera.viewer.MediaView;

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

/**
 * libjxl on a device, through the add-on: libjxl's own test files decode upright at their size,
 * HDR into an HDR bitmap where the release has one, and the same after MediaTags rewrites their
 * metadata; MediaView shows one and PictureEditor reads one; a DNG's JPEG XL linear raw develops
 * close to Lightroom's own preview of it.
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
