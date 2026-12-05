package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.util.Log;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * The library's photo mode processing on real JPEGs, decoded and encoded by the platform: a burst
 * shaken between frames lines up and averages to less noise without softening its edges, night
 * brightens it, HDR brings its shade up towards its sun, auto tells a dark scene from an ordinary one, face
 * retouch smooths a face where the picture turned upright has it, and background blur softens a
 * picture with no one in it. The metadata of the frame each was made from is carried over.
 *
 * <p>The frames are drawn here, so every number is known: a scene with a hard vertical edge, a
 * flat patch to measure noise on, and blobs to line up by.</p>
 */
@RunWith(AndroidJUnit4.class)
public class PhotoModeProcessorDeviceTest {
    private static final String TAG = "PhotoModeProcessorTest";
    /** The frames' size, as stored. */
    private static final int WIDTH = 1200;
    private static final int HEIGHT = 900;
    /** Where the hard edge is, across the scene. */
    private static final int EDGE_X = 700;
    /** The sensor noise each frame gets, out of 255. */
    private static final float NOISE = 10f;

    private File directory;

    @Before
    public void makeTheFolder() {
        Context context = ApplicationProvider.getApplicationContext();
        directory = new File(context.getCacheDir(), "photo-mode-processor");
        assertTrue(directory.isDirectory() || directory.mkdirs());
    }

    @After
    public void deleteTheFolder() {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        directory.delete();
    }

    /**
     * Six frames of a dark scene, each shaken by up to a dozen pixels, line up and average: the
     * edge stays as hard as one frame's, the flat patch has well under half the noise of one
     * frame brightened alike, and night brings the scene up towards its target.
     */
    @Test
    public void nightLinesUpAShakenBurstAndBrightensIt() throws Exception {
        int[] base = scene(WIDTH + 40, HEIGHT + 40, 0.18f);
        List<File> frames = shakenFrames(base, 6, ExifInterface.ORIENTATION_ROTATE_90);
        PhotoModeProcessor processor = new PhotoModeProcessor(FaceFinder.PLATFORM);

        File merged = new File(directory, "night.jpg");
        assertTrue(processor.merge(frames, merged, CameraView.PhotoMode.NIGHT, 95));
        File single = new File(directory, "night-single.jpg");
        assertTrue(processor.merge(Collections.singletonList(frames.get(0)), single,
                CameraView.PhotoMode.NIGHT, 95));

        int[] out = decode(merged);
        int[] one = decode(single);
        double mergedNoise = flatNoise(out);
        double singleNoise = flatNoise(one);
        double mergedEdge = edgeWidth(out);
        double singleEdge = edgeWidth(one);
        double before = meanLuma(decode(frames.get(0)));
        double after = meanLuma(out);
        Log.i(TAG, String.format(Locale.US, "night: noise %.2f vs %.2f for one frame, edge %.1f"
                + " px vs %.1f, mean %.3f to %.3f", mergedNoise, singleNoise, mergedEdge,
                singleEdge, before, after));
        assertTrue("the average has less noise", mergedNoise < 0.6 * singleNoise);
        assertTrue("and keeps the edge as hard", mergedEdge <= singleEdge + 1.5);
        assertTrue("and night brightens it", after > before + 0.1);

        ExifInterface exif = new ExifInterface(merged.getAbsolutePath());
        assertEquals("the reference's orientation is carried over",
                ExifInterface.ORIENTATION_ROTATE_90,
                exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0));
        assertEquals("a night scene", "3", exif.getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE));
        assertEquals("processed after it was taken", "1",
                exif.getAttribute(ExifInterface.TAG_CUSTOM_RENDERED));
        assertEquals("CameraViewTest", exif.getAttribute(ExifInterface.TAG_MAKE));
        BitmapFactory.Options bounds = bounds(merged);
        assertEquals(WIDTH, bounds.outWidth);
        assertEquals(HEIGHT, bounds.outHeight);
    }

    /** A scene half in shade and half in sun has its shade brought up and its sun kept. */
    @Test
    public void hdrEvensOutTheLighting() throws Exception {
        int[] base = new int[(WIDTH + 40) * (HEIGHT + 40)];
        Random random = new Random(3);
        for (int y = 0; y < HEIGHT + 40; y++) {
            for (int x = 0; x < WIDTH + 40; x++) {
                int detail = ((x / 6 + y / 6) % 2) * 10;
                int v = x < (WIDTH + 40) / 2 ? 14 + detail : 236 + detail / 2;
                v = Math.max(0, Math.min(255, v + (int) (random.nextGaussian() * 2)));
                base[y * (WIDTH + 40) + x] = grey(v);
            }
        }
        List<File> frames = shakenFrames(base, 4, ExifInterface.ORIENTATION_NORMAL);
        File merged = new File(directory, "hdr.jpg");
        assertTrue(new PhotoModeProcessor(FaceFinder.PLATFORM)
                .merge(frames, merged, CameraView.PhotoMode.HDR, 95));

        int[] before = decode(frames.get(0));
        int[] after = decode(merged);
        double shadeBefore = regionMean(before, 100, 300, 300, 300);
        double shadeAfter = regionMean(after, 100, 300, 300, 300);
        double sunBefore = regionMean(before, 800, 300, 300, 300);
        double sunAfter = regionMean(after, 800, 300, 300, 300);
        Log.i(TAG, String.format(Locale.US, "hdr: shade %.1f to %.1f, sun %.1f to %.1f",
                shadeBefore, shadeAfter, sunBefore, sunAfter));
        assertTrue("the shade comes up", shadeAfter > shadeBefore + 15);
        assertEquals("the sun stays", sunBefore, sunAfter, 15);
        assertEquals("not a night scene", "0", new ExifInterface(merged.getAbsolutePath())
                .getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE));
    }

    /** Auto takes a dark scene as night, and an ordinary one as neither. */
    @Test
    public void autoTellsADarkSceneFromAnOrdinaryOne() throws Exception {
        PhotoModeProcessor processor = new PhotoModeProcessor(upright -> new ArrayList<>());
        File dark = new File(directory, "auto-dark.jpg");
        assertTrue(processor.merge(shakenFrames(scene(WIDTH + 40, HEIGHT + 40, 0.12f), 4,
                ExifInterface.ORIENTATION_NORMAL), dark, CameraView.PhotoMode.AUTO, 95));
        assertEquals("3", new ExifInterface(dark.getAbsolutePath())
                .getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE));

        File ordinary = new File(directory, "auto-ordinary.jpg");
        List<File> frames = shakenFrames(scene(WIDTH + 40, HEIGHT + 40, 0.5f), 4,
                ExifInterface.ORIENTATION_NORMAL);
        assertTrue(processor.merge(frames, ordinary, CameraView.PhotoMode.AUTO, 95));
        assertEquals("0", new ExifInterface(ordinary.getAbsolutePath())
                .getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE));
        assertEquals("an ordinary scene keeps its brightness", meanLuma(decode(frames.get(0))),
                meanLuma(decode(ordinary)), 0.03);
    }

    /**
     * A portrait picture stored on its side: the face found in it upright is smoothed where it
     * is in the stored pixels, and nowhere else.
     */
    @Test
    public void faceRetouchSmoothsTheFaceWhereItIsStored() throws Exception {
        // Stored 800 wide and 600 tall, turned a quarter clockwise to show 600 wide by 800 tall.
        int storedWidth = 800;
        int storedHeight = 600;
        int[] skin = new int[storedWidth * storedHeight];
        Random random = new Random(5);
        for (int i = 0; i < skin.length; i++) {
            int n = (int) Math.round(random.nextGaussian() * 9);
            skin[i] = 0xFF000000 | (clamp(217 + n) << 16) | (clamp(165 + n) << 8) | clamp(133 + n);
        }
        File picture = writeJpeg(skin, storedWidth, storedHeight, "portrait.jpg",
                ExifInterface.ORIENTATION_ROTATE_90);
        // Upright, the eyes are a third of the way across and three eighths of the way down.
        PhotoModeProcessor processor = new PhotoModeProcessor(upright -> {
            List<FaceFinder.Eyes> faces = new ArrayList<>();
            faces.add(new FaceFinder.Eyes(upright.getWidth() / 3f, upright.getHeight() * 3 / 8f,
                    upright.getWidth() / 6f));
            return faces;
        });
        int[] before = decode(picture);
        assertTrue(processor.process(picture, CameraView.PhotoMode.FACE_RETOUCH, 95));
        int[] after = decode(picture);

        // In the stored picture that face is at (0.375, 0.667) of the way across and down, and
        // its centre a little below the eyes, which upright is towards the stored right.
        int faceX = Math.round(0.375f * storedWidth) + 20;
        int faceY = Math.round(0.667f * storedHeight);
        double faceBefore = spread(before, storedWidth, faceX - 15, faceY - 15, 30);
        double faceAfter = spread(after, storedWidth, faceX - 15, faceY - 15, 30);
        double elsewhereBefore = spread(before, storedWidth, 700, 60, 30);
        double elsewhereAfter = spread(after, storedWidth, 700, 60, 30);
        Log.i(TAG, String.format(Locale.US, "retouch: face %.2f to %.2f, elsewhere %.2f to %.2f",
                faceBefore, faceAfter, elsewhereBefore, elsewhereAfter));
        assertTrue("the face is smoothed", faceAfter < 0.75 * faceBefore);
        assertEquals("elsewhere is not", elsewhereBefore, elsewhereAfter, 0.5);
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, new ExifInterface(
                picture.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0));
    }

    /** A picture with no face is kept exactly as it was taken. */
    @Test
    public void aPictureWithNoFaceIsUntouched() throws Exception {
        File picture = writeJpeg(scene(400, 300, 0.5f), 400, 300, "no-face.jpg",
                ExifInterface.ORIENTATION_NORMAL);
        long length = picture.length();
        long modified = picture.lastModified();
        assertTrue(new PhotoModeProcessor(upright -> new ArrayList<>())
                .process(picture, CameraView.PhotoMode.FACE_RETOUCH, 95));
        assertEquals(length, picture.length());
        assertEquals(modified, picture.lastModified());
    }

    /**
     * With no one in it, the segmenter takes the whole picture for background, so background
     * blur softens all of it. This is the blur the old camera API's pictures get.
     */
    @Test
    public void backgroundBlurSoftensAPictureWithNoOneInIt() throws Exception {
        Assume.assumeTrue("needs ML Kit's segmenter, which needs API 21",
                Build.VERSION.SDK_INT >= 21 && SegmentationAnalyzer.isAvailable());
        // Squares eight pixels across, fine detail that any blur softens.
        int[] sharp = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                sharp[y * WIDTH + x] = grey(((x / 8 + y / 8) % 2) == 0 ? 60 : 190);
            }
        }
        File picture = writeJpeg(sharp, WIDTH, HEIGHT, "blur.jpg",
                ExifInterface.ORIENTATION_NORMAL);
        double before = edgeEnergy(decode(picture));
        assertTrue(new PhotoModeProcessor(FaceFinder.PLATFORM)
                .process(picture, CameraView.PhotoMode.BACKGROUND_BLUR, 95));
        double after = edgeEnergy(decode(picture));
        Log.i(TAG, String.format(Locale.US, "blur: detail %.1f to %.1f", before, after));
        assertTrue("the picture is softened", after < 0.5 * before);
    }

    /** A scene to line up and measure on, at a mean brightness out of 1. */
    private static int[] scene(int width, int height, float brightness) {
        Random random = new Random(1);
        float[][] blobs = new float[60][];
        for (int i = 0; i < blobs.length; i++) {
            blobs[i] = new float[] {random.nextFloat() * width, random.nextFloat() * height,
                    6 + random.nextFloat() * 20, 0.3f + random.nextFloat() * 0.7f};
        }
        int[] argb = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                float value;
                if (x >= 100 && x < 260 && y >= 100 && y < 260) {
                    // The flat patch noise is measured on.
                    value = 0.5f;
                } else {
                    value = 0.35f + (x >= EDGE_X + 20 ? 0.5f : 0f);
                    for (float[] blob : blobs) {
                        float dx = x - blob[0];
                        float dy = y - blob[1];
                        value += 0.4f * blob[3] * (float) Math.exp(
                                -(dx * dx + dy * dy) / (2 * blob[2] * blob[2]));
                    }
                }
                int v = clamp(Math.round(255 * Math.min(1f, value) * brightness * 2f / 1.3f));
                argb[y * width + x] = grey(v);
            }
        }
        return argb;
    }

    /**
     * Frames cut from a larger scene at offsets of up to a dozen pixels, each with noise of its
     * own, written as JPEGs carrying an orientation and a make, as a camera's would.
     */
    private List<File> shakenFrames(int[] base, int count, int orientation) throws IOException {
        int baseWidth = WIDTH + 40;
        Random random = new Random(7);
        List<File> frames = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int left = 20 + (i == 0 ? 0 : random.nextInt(25) - 12);
            int top = 20 + (i == 0 ? 0 : random.nextInt(25) - 12);
            int[] frame = new int[WIDTH * HEIGHT];
            for (int y = 0; y < HEIGHT; y++) {
                for (int x = 0; x < WIDTH; x++) {
                    int v = base[(top + y) * baseWidth + left + x] & 0xFF;
                    frame[y * WIDTH + x] = grey(clamp(Math.round(
                            v + (float) random.nextGaussian() * NOISE)));
                }
            }
            frames.add(writeJpeg(frame, WIDTH, HEIGHT, "frame" + i + ".jpg", orientation));
        }
        return frames;
    }

    private File writeJpeg(int[] argb, int width, int height, String name, int orientation)
            throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
        File file = new File(directory, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 97, out));
        } finally {
            bitmap.recycle();
        }
        ExifInterface exif = new ExifInterface(file.getAbsolutePath());
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(orientation));
        exif.setAttribute(ExifInterface.TAG_MAKE, "CameraViewTest");
        exif.setAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE, "0");
        exif.saveAttributes();
        return file;
    }

    private static int[] decode(File file) {
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath());
        assertNotNull("decodes: " + file, bitmap);
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(),
                bitmap.getHeight());
        bitmap.recycle();
        return pixels;
    }

    private static BitmapFactory.Options bounds(File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        return options;
    }

    /** The noise left in the flat patch, as the spread of its middle. */
    private static double flatNoise(int[] argb) {
        return spread(argb, WIDTH, 140, 140, 80);
    }

    /** How many pixels the hard edge takes to rise from 10% to 90%, averaged over rows. */
    private static double edgeWidth(int[] argb) {
        double total = 0;
        int rows = 0;
        for (int y = 350; y < 650; y += 10) {
            double low = 0;
            double high = 0;
            for (int x = EDGE_X - 60; x < EDGE_X - 30; x++) {
                low += argb[y * WIDTH + x] & 0xFF;
            }
            for (int x = EDGE_X + 50; x < EDGE_X + 80; x++) {
                high += argb[y * WIDTH + x] & 0xFF;
            }
            low /= 30;
            high /= 30;
            double tenth = low + 0.1 * (high - low);
            double ninetieth = low + 0.9 * (high - low);
            int start = -1;
            int end = -1;
            for (int x = EDGE_X - 30; x < EDGE_X + 50; x++) {
                double v = smoothed(argb, x, y);
                if (start < 0 && v > tenth) {
                    start = x;
                }
                if (end < 0 && v > ninetieth) {
                    end = x;
                }
            }
            if (start >= 0 && end >= start) {
                total += end - start;
                rows++;
            }
        }
        return rows == 0 ? Double.MAX_VALUE : total / rows;
    }

    /** A pixel's brightness averaged down a few rows, so the noise does not set the edge. */
    private static double smoothed(int[] argb, int x, int y) {
        double sum = 0;
        for (int dy = -4; dy <= 4; dy++) {
            sum += argb[(y + dy) * WIDTH + x] & 0xFF;
        }
        return sum / 9;
    }

    private static double meanLuma(int[] argb) {
        double sum = 0;
        for (int pixel : argb) {
            sum += StackedFrames.luma(pixel);
        }
        return sum / (255.0 * argb.length);
    }

    private static double regionMean(int[] argb, int left, int top, int width, int height) {
        double sum = 0;
        for (int y = top; y < top + height; y++) {
            for (int x = left; x < left + width; x++) {
                sum += StackedFrames.luma(argb[y * WIDTH + x]);
            }
        }
        return sum / (width * height);
    }

    /** The spread of the red channel over a square. */
    private static double spread(int[] argb, int width, int left, int top, int side) {
        double sum = 0;
        double squares = 0;
        int n = 0;
        for (int y = top; y < top + side; y++) {
            for (int x = left; x < left + side; x++) {
                int r = (argb[y * width + x] >> 16) & 0xFF;
                sum += r;
                squares += (double) r * r;
                n++;
            }
        }
        double mean = sum / n;
        return Math.sqrt(Math.max(0, squares / n - mean * mean));
    }

    /** The mean squared difference between neighbours: how much fine detail there is. */
    private static double edgeEnergy(int[] argb) {
        double sum = 0;
        long n = 0;
        for (int y = 0; y + 1 < HEIGHT; y++) {
            for (int x = 0; x + 1 < WIDTH; x++) {
                int here = argb[y * WIDTH + x] & 0xFF;
                int across = (argb[y * WIDTH + x + 1] & 0xFF) - here;
                int down = (argb[(y + 1) * WIDTH + x] & 0xFF) - here;
                sum += across * across + down * down;
                n++;
            }
        }
        return sum / n;
    }

    private static int grey(int v) {
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
