package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The library's own processing for a photo mode the camera has none of its own for.
 *
 * <p>Night, HDR and auto are taken as a short burst, lined up and averaged by
 * {@link StackedFrames}, which cuts the noise, and then brightened or evened out by
 * {@link ToneMapping}; auto picks between the two by the scene, and retouches the faces of a
 * portrait. Face retouch smooths the skin of the faces in one picture with {@link SkinSmoothing},
 * and background blur, where the camera's frames are not drawn live, blurs one picture behind the
 * segmenter's mask with {@link StillBlur}.</p>
 *
 * <p>All of it decodes and encodes JPEGs and works on their pixels, so it is the same on every
 * backend. The full picture is worked on a strip at a time where it can be, so a burst of large
 * pictures needs memory for one picture and a few strips rather than for every frame.</p>
 */
class PhotoModeProcessor {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How many frames night averages: noise falls by the square root, to about 40%. */
    static final int NIGHT_FRAMES = 6;

    /** How many frames HDR averages, so its lifted shadows are clean. */
    static final int HDR_FRAMES = 4;

    /** How many frames auto averages, enough for whichever mode it picks. */
    static final int AUTO_FRAMES = 4;

    /**
     * How many rows of the full picture are merged at a time. Each strip of each frame is a
     * region decoded on its own, which reads the JPEG down to it, so fewer, taller strips decode
     * faster, while each strip's sums take memory for every pixel in it.
     */
    static final int STRIP_ROWS = 256;

    /** The longest side of the upright copy faces and the subject are found on, in pixels. */
    static final int DETECTION_SIDE = 640;

    /**
     * The least distance between a face's eyes, as a share of the picture's shorter side, for
     * auto to take the picture as a portrait and retouch it.
     */
    static final float PORTRAIT_EYES = 0.06f;

    /** What auto retouches a portrait's faces by, against face retouch's own. */
    static final float AUTO_RETOUCH = 0.6f;

    /** Exif's CustomRendered value for a picture processed after it was taken. */
    private static final String CUSTOM_PROCESS = "1";

    /** Exif's SceneCaptureType value for a night scene. */
    private static final String SCENE_NIGHT = "3";

    /** Exif's SceneCaptureType value for a portrait. */
    private static final String SCENE_PORTRAIT = "2";

    /** Finds faces, for face retouch and auto. */
    private final FaceFinder mFaces;

    /** @param faces finds the faces, which a test supplies in the platform's place */
    PhotoModeProcessor(@NonNull FaceFinder faces) {
        mFaces = faces;
    }

    /** How many frames a mode takes: one for a mode that processes one picture. */
    static int frameCount(@CameraView.PhotoMode int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.NIGHT:
                return NIGHT_FRAMES;
            case CameraView.PhotoMode.HDR:
                return HDR_FRAMES;
            case CameraView.PhotoMode.AUTO:
                return AUTO_FRAMES;
            default:
                return 1;
        }
    }

    /** Whether a mode is taken as a burst and merged, rather than as one picture. */
    static boolean takesBurst(@CameraView.PhotoMode int photoMode) {
        return frameCount(photoMode) > 1;
    }

    /**
     * Merges a burst into one picture, in the mode's way, and writes it with the metadata of the
     * frame it was lined up on.
     *
     * @param frames the burst's pictures, JPEGs of one size; they are left where they are
     * @return whether the picture was written
     */
    @WorkerThread
    boolean merge(@NonNull List<File> frames, @NonNull File destination,
            @CameraView.PhotoMode int photoMode, int quality) {
        if (frames.isEmpty()) {
            return false;
        }
        List<BitmapRegionDecoder> decoders = new ArrayList<>();
        try {
            BitmapFactory.Options first = bounds(frames.get(0));
            int width = first.outWidth;
            int height = first.outHeight;
            if (width <= 0 || height <= 0) {
                Log.w(TAG, "The first frame of the burst is not a picture");
                return false;
            }
            List<File> usable = new ArrayList<>();
            List<StackedFrames.Luma> reduced = new ArrayList<>();
            int sample = sampleSize(width, height, StackedFrames.ALIGN_SIDE);
            for (File frame : frames) {
                BitmapFactory.Options size = bounds(frame);
                if (size.outWidth != width || size.outHeight != height) {
                    Log.w(TAG, "A frame of the burst is another size, so it is left out");
                    continue;
                }
                StackedFrames.Luma luma = reducedLuma(frame, sample);
                if (luma == null) {
                    continue;
                }
                usable.add(frame);
                reduced.add(luma);
            }
            if (usable.isEmpty()) {
                return false;
            }
            StackedFrames.Luma[] copies = reduced.toArray(new StackedFrames.Luma[0]);
            int reference = StackedFrames.sharpest(copies);
            float scale = width / (float) copies[reference].width;
            for (File frame : usable) {
                decoders.add(newRegionDecoder(frame));
            }

            // How far each frame moved from the reference, refined on full-size crops.
            int[] region = StackedFrames.refineRegion(copies[reference], scale, width, height);
            StackedFrames.Luma referenceCrop = cropLuma(decoders.get(reference), region[0],
                    region[1], region[2], region[3]);
            int[][] shifts = new int[usable.size()][];
            for (int i = 0; i < usable.size(); i++) {
                if (i == reference) {
                    shifts[i] = new int[] {0, 0};
                    continue;
                }
                int[] coarse = StackedFrames.shift(copies[reference], copies[i],
                        StackedFrames.MAX_SHIFT);
                shifts[i] = refine(decoders.get(i), referenceCrop, region,
                        Math.round(coarse[0] * scale), Math.round(coarse[1] * scale),
                        (int) Math.ceil(scale) + 1, width, height);
            }

            ToneMapping.Scene scene = ToneMapping.measure(copies[reference]);
            int look = photoMode == CameraView.PhotoMode.AUTO
                    ? ToneMapping.chooseForAuto(scene) : photoMode;
            Log.d(TAG, "Merging " + usable.size() + " frames for photo mode " + photoMode
                    + " as " + look + ": " + scene);
            float gain = look == CameraView.PhotoMode.NIGHT ? ToneMapping.nightGain(scene) : 1f;
            ToneMapping.LocalToneMap toneMap = look == CameraView.PhotoMode.HDR
                    ? new ToneMapping.LocalToneMap(copies[reference]) : null;

            Bitmap merged = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try {
                for (int top = 0; top < height; top += STRIP_ROWS) {
                    int rows = Math.min(STRIP_ROWS, height - top);
                    int[] strip = mergeStrip(decoders, reference, shifts, top, rows, width,
                            height);
                    if (gain > 1f) {
                        ToneMapping.brighten(strip, 0, strip.length, gain);
                    } else if (toneMap != null) {
                        toneMap.apply(strip, width, top, rows, height);
                    }
                    merged.setPixels(strip, 0, width, 0, top, width, rows);
                }
                if (photoMode == CameraView.PhotoMode.AUTO) {
                    retouch(merged, orientation(usable.get(reference)), AUTO_RETOUCH,
                            PORTRAIT_EYES);
                }
                if (!write(merged, destination, quality)) {
                    return false;
                }
            } finally {
                merged.recycle();
            }
            copyMetadata(usable.get(reference), destination, look);
            return true;
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            Log.e(TAG, "Unable to merge the burst", error);
            return false;
        } finally {
            for (BitmapRegionDecoder decoder : decoders) {
                decoder.recycle();
            }
        }
    }

    /**
     * Processes one picture in place, in a mode that takes one: face retouch, or background blur
     * through the segmenter.
     *
     * @return whether the picture was processed; one that was not is left as it was taken
     */
    @WorkerThread
    boolean process(@NonNull File picture, @CameraView.PhotoMode int photoMode, int quality) {
        File processed = new File(picture.getParentFile(), picture.getName() + ".mode");
        Bitmap bitmap = null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inMutable = true;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bitmap = BitmapFactory.decodeFile(picture.getPath(), options);
            if (bitmap == null) {
                Log.w(TAG, "The picture could not be decoded for its photo mode");
                return false;
            }
            int orientation = orientation(picture);
            boolean changed;
            if (photoMode == CameraView.PhotoMode.FACE_RETOUCH) {
                changed = retouch(bitmap, orientation, 1f, 0f);
            } else if (photoMode == CameraView.PhotoMode.BACKGROUND_BLUR) {
                changed = blurBackground(bitmap, orientation);
            } else {
                return false;
            }
            if (!changed) {
                // Nothing to retouch, or no subject: the picture is already what the mode makes.
                return true;
            }
            if (!write(bitmap, processed, quality)) {
                return false;
            }
            copyMetadata(picture, processed, photoMode);
            if (!processed.renameTo(picture)) {
                Log.w(TAG, "The processed picture could not replace the one taken");
                return false;
            }
            return true;
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            Log.e(TAG, "Unable to process the picture for its photo mode", error);
            return false;
        } finally {
            if (bitmap != null) {
                bitmap.recycle();
            }
            if (processed.exists() && !processed.delete()) {
                Log.w(TAG, "Failed to clean up " + processed);
            }
        }
    }

    /**
     * Smooths the skin of the faces in a picture, in place.
     *
     * @param strength how much of the smoothing the faces get, against face retouch's own
     * @param minEyes the least distance between a face's eyes, as a share of the picture's
     *     shorter side, for it to be retouched
     * @return whether there was a face to retouch
     */
    @VisibleForTesting
    boolean retouch(@NonNull Bitmap bitmap, int orientation, float strength, float minEyes) {
        Bitmap upright = uprightCopy(bitmap, orientation);
        int searchedWidth = upright.getWidth();
        int searchedHeight = upright.getHeight();
        List<FaceFinder.Eyes> found;
        try {
            found = mFaces.find(upright);
        } finally {
            upright.recycle();
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int uprightWidth = PictureOrientation.swapsSides(orientation) ? height : width;
        int uprightHeight = PictureOrientation.swapsSides(orientation) ? width : height;
        float toFull = Math.max(uprightWidth, uprightHeight)
                / (float) Math.max(searchedWidth, searchedHeight);
        boolean changed = false;
        for (FaceFinder.Eyes eyes : found) {
            SkinSmoothing.Face face = toStored(eyes, orientation, searchedWidth, searchedHeight,
                    width, height, toFull);
            if (face.eyeDistance < minEyes * Math.min(width, height)) {
                continue;
            }
            int[] bounds = face.bounds();
            int left = Math.max(0, bounds[0]);
            int top = Math.max(0, bounds[1]);
            int right = Math.min(width, bounds[2]);
            int bottom = Math.min(height, bounds[3]);
            if (right - left < 2 || bottom - top < 2) {
                continue;
            }
            int[] pixels = new int[(right - left) * (bottom - top)];
            bitmap.getPixels(pixels, 0, right - left, left, top, right - left, bottom - top);
            int[] original = strength < 1f ? pixels.clone() : null;
            SkinSmoothing.smooth(pixels, right - left, bottom - top, left, top, face);
            if (original != null) {
                for (int i = 0; i < pixels.length; i++) {
                    pixels[i] = mix(original[i], pixels[i], strength);
                }
            }
            bitmap.setPixels(pixels, 0, right - left, left, top, right - left, bottom - top);
            changed = true;
        }
        return changed;
    }

    /**
     * Blurs the background of a picture behind the segmenter's mask, in place.
     *
     * @return whether there was a mask to blur behind
     */
    private boolean blurBackground(@NonNull Bitmap bitmap, int orientation) {
        if (Build.VERSION.SDK_INT < 21 || !SegmentationAnalyzer.isAvailable()) {
            return false;
        }
        Bitmap upright = uprightCopy(bitmap, orientation);
        int maskWidth = upright.getWidth();
        int maskHeight = upright.getHeight();
        float[] confidence;
        try {
            confidence = StillSegmenter.segment(upright);
        } finally {
            upright.recycle();
        }
        if (confidence == null) {
            return false;
        }
        int subjectSamples = 0;
        for (float c : confidence) {
            if (c >= 0.5f) {
                subjectSamples++;
            }
        }
        if (confidence.length == 0 || (float) subjectSamples / confidence.length < 0.008f) {
            // No subject detected: leave the picture sharp rather than blurring the whole scene.
            return false;
        }
        StillBlur.Mask mask = new StillBlur.Mask(maskWidth, maskHeight, confidence, orientation);
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] size = StillBlur.reducedSize(width, height);
        Bitmap small = Bitmap.createScaledBitmap(bitmap, size[0], size[1], true);
        int[] reduced = new int[size[0] * size[1]];
        small.getPixels(reduced, 0, size[0], 0, 0, size[0], size[1]);
        if (small != bitmap) {
            small.recycle();
        }
        int[] blurred = StillBlur.blur(reduced, size[0], size[1]);
        int[] strip = new int[width * STRIP_ROWS];
        for (int top = 0; top < height; top += STRIP_ROWS) {
            int rows = Math.min(STRIP_ROWS, height - top);
            bitmap.getPixels(strip, 0, width, 0, top, width, rows);
            StillBlur.composite(strip, width, top, rows, height, blurred, size[0], size[1], mask);
            bitmap.setPixels(strip, 0, width, 0, top, width, rows);
        }
        return true;
    }

    /**
     * A face found upright, placed in the stored picture: its eyes moved there, and the way down
     * it found from where a point below the eyes lands.
     */
    @VisibleForTesting
    @NonNull
    static SkinSmoothing.Face toStored(@NonNull FaceFinder.Eyes eyes, int orientation,
            int uprightWidth, int uprightHeight, int width, int height, float toFull) {
        float[] centre = PictureOrientation.toStored(orientation, eyes.x / uprightWidth,
                eyes.y / uprightHeight);
        float[] below = PictureOrientation.toStored(orientation, eyes.x / uprightWidth,
                (eyes.y + eyes.distance) / uprightHeight);
        float dx = (below[0] - centre[0]) * width;
        float dy = (below[1] - centre[1]) * height;
        int down;
        if (Math.abs(dy) >= Math.abs(dx)) {
            down = dy >= 0 ? 0 : 180;
        } else {
            down = dx >= 0 ? 270 : 90;
        }
        return new SkinSmoothing.Face(centre[0] * width, centre[1] * height,
                eyes.distance * toFull, down);
    }

    /** One strip of the burst's average, in the reference's place. */
    @NonNull
    private static int[] mergeStrip(@NonNull List<BitmapRegionDecoder> decoders, int reference,
            @NonNull int[][] shifts, int top, int rows, int width, int height) {
        int[] referenceRows = decodeRows(decoders.get(reference), 0, top, width, rows);
        StackedFrames.Accumulator average =
                new StackedFrames.Accumulator(referenceRows, width, rows);
        int[] frame = new int[width * rows];
        boolean[] valid = new boolean[width * rows];
        for (int i = 0; i < decoders.size(); i++) {
            if (i == reference) {
                continue;
            }
            int dx = shifts[i][0];
            int dy = shifts[i][1];
            int left = Math.max(0, dx);
            int right = Math.min(width, width + dx);
            int sourceTop = Math.max(0, top + dy);
            int sourceBottom = Math.min(height, top + rows + dy);
            if (right <= left || sourceBottom <= sourceTop) {
                continue;
            }
            int[] source = decodeRows(decoders.get(i), left, sourceTop, right - left,
                    sourceBottom - sourceTop);
            Arrays.fill(valid, false);
            for (int sy = sourceTop; sy < sourceBottom; sy++) {
                int row = sy - dy - top;
                for (int sx = left; sx < right; sx++) {
                    int x = sx - dx;
                    int at = row * width + x;
                    frame[at] = source[(sy - sourceTop) * (right - left) + (sx - left)];
                    valid[at] = true;
                }
            }
            average.add(frame, valid);
        }
        return average.average();
    }

    /**
     * A shift refined on full-size crops: the reference's, and the frame's around where the
     * reduced copies put it, searched a reduced pixel or so either way.
     */
    @NonNull
    private static int[] refine(@NonNull BitmapRegionDecoder decoder,
            @Nullable StackedFrames.Luma referenceCrop, @NonNull int[] region, int coarseX,
            int coarseY, int margin, int width, int height) {
        if (referenceCrop == null) {
            return new int[] {coarseX, coarseY};
        }
        int left = Math.max(0, region[0] + coarseX - margin);
        int top = Math.max(0, region[1] + coarseY - margin);
        int right = Math.min(width, region[0] + region[2] + coarseX + margin);
        int bottom = Math.min(height, region[1] + region[3] + coarseY + margin);
        if (right - left < region[2] / 2 || bottom - top < region[3] / 2) {
            return new int[] {coarseX, coarseY};
        }
        StackedFrames.Luma frameCrop = cropLuma(decoder, left, top, right - left, bottom - top);
        if (frameCrop == null) {
            return new int[] {coarseX, coarseY};
        }
        // The reference crop's pixel (x, y) against the frame crop's (x + offset + d): the
        // offset is where the coarse shift puts it in the frame's crop.
        int offsetX = region[0] + coarseX - left;
        int offsetY = region[1] + coarseY - top;
        int[] best = StackedFrames.search(referenceCrop, frameCrop, offsetX, offsetY, margin, 2);
        return new int[] {best[0] - region[0] + left, best[1] - region[1] + top};
    }

    /** A full-size crop of a picture as grey values, or null if it would not decode. */
    @Nullable
    private static StackedFrames.Luma cropLuma(@NonNull BitmapRegionDecoder decoder, int left,
            int top, int width, int height) {
        int[] pixels = decodeRows(decoder, left, top, width, height);
        return StackedFrames.luma(pixels, width, height);
    }

    /** A rectangle of a picture's pixels at full size, packed ARGB. */
    @NonNull
    private static int[] decodeRows(@NonNull BitmapRegionDecoder decoder, int left, int top,
            int width, int height) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap region = decoder.decodeRegion(new Rect(left, top, left + width, top + height),
                options);
        if (region == null) {
            throw new IllegalStateException("A frame of the burst would not decode");
        }
        try {
            int[] pixels = new int[width * height];
            region.getPixels(pixels, 0, width, 0, 0, Math.min(width, region.getWidth()),
                    Math.min(height, region.getHeight()));
            return pixels;
        } finally {
            region.recycle();
        }
    }

    /** A reduced grey copy of a picture, about {@link StackedFrames#ALIGN_SIDE} on its longer side. */
    @Nullable
    private static StackedFrames.Luma reducedLuma(@NonNull File file, int sample) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
        if (bitmap == null) {
            Log.w(TAG, "A frame of the burst would not decode, so it is left out");
            return null;
        }
        try {
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            StackedFrames.Luma luma = StackedFrames.luma(pixels, width, height);
            while (Math.max(luma.width, luma.height) >= 2 * StackedFrames.ALIGN_SIDE) {
                luma = StackedFrames.half(luma);
            }
            return luma;
        } finally {
            bitmap.recycle();
        }
    }

    /**
     * The largest power of two a picture can be decoded smaller by and keep at least
     * {@code side} pixels on its longer side.
     */
    @VisibleForTesting
    static int sampleSize(int width, int height, int side) {
        int longer = Math.max(width, height);
        int sample = 1;
        while (longer / (sample * 2) >= side) {
            sample *= 2;
        }
        return sample;
    }

    /** A copy of a picture shown upright, no more than {@link #DETECTION_SIDE} on a side. */
    @NonNull
    private static Bitmap uprightCopy(@NonNull Bitmap bitmap, int orientation) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float scale = Math.min(1f, DETECTION_SIDE / (float) Math.max(width, height));
        Matrix matrix = uprightMatrix(orientation);
        matrix.preScale(scale, scale);
        return Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true);
    }

    /** The turn and flip that show a stored picture upright, by its Exif orientation. */
    @NonNull
    static Matrix uprightMatrix(int orientation) {
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.setScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.setRotate(180);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.setScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.setRotate(90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.setRotate(90);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.setRotate(-90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.setRotate(-90);
                break;
            default:
                break;
        }
        return matrix;
    }

    /** A picture's Exif orientation, or normal if it has none. */
    private static int orientation(@NonNull File file) {
        try {
            return new ExifInterface(file.getPath()).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException error) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    @NonNull
    private static BitmapFactory.Options bounds(@NonNull File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        return options;
    }

    /** A decoder for rectangles of a picture, without loading all of it. */
    @NonNull
    private static BitmapRegionDecoder newRegionDecoder(@NonNull File file) throws IOException {
        if (Build.VERSION.SDK_INT >= 31) {
            return BitmapRegionDecoder.newInstance(file.getPath());
        }
        // The only form there is below API 31, which deprecates it for the one above.
        return BitmapRegionDecoder.newInstance(file.getPath(), false);
    }

    /** Writes a picture as a JPEG. */
    private static boolean write(@NonNull Bitmap bitmap, @NonNull File file, int quality) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                Log.e(TAG, "Failed to compress a photo mode's picture");
                return false;
            }
            return true;
        } catch (IOException | RuntimeException error) {
            Log.e(TAG, "Failed to write a photo mode's picture", error);
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Failed to clean up " + file);
            }
            return false;
        }
    }

    /**
     * Gives the written picture the metadata of the one it was made from, which the camera
     * tagged: its time, place, optics, orientation and the rest. The scene names the look, as
     * the camera's own modes are tagged: night for night, and auto where it chose night, and a
     * portrait for a blurred background.
     */
    private static void copyMetadata(@NonNull File from, @NonNull File to,
            @CameraView.PhotoMode int look) throws IOException {
        MediaTags destination = MediaTags.open(to);
        if (!MediaTags.open(from).copyTo(destination)) {
            Log.w(TAG, "Some of the picture's metadata could not be carried over");
        }
        destination.save();
        Exif exif = new Exif(to);
        exif.setAttribute(ExifInterface.TAG_CUSTOM_RENDERED, CUSTOM_PROCESS);
        if (look == CameraView.PhotoMode.NIGHT) {
            exif.setAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE, SCENE_NIGHT);
        } else if (look == CameraView.PhotoMode.BACKGROUND_BLUR) {
            exif.setAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE, SCENE_PORTRAIT);
        }
        exif.save();
    }

    /** {@code from} moved {@code amount} of the way to {@code to}, channel by channel. */
    private static int mix(int from, int to, float amount) {
        int r = Math.round(((from >> 16) & 0xFF) * (1 - amount) + ((to >> 16) & 0xFF) * amount);
        int g = Math.round(((from >> 8) & 0xFF) * (1 - amount) + ((to >> 8) & 0xFF) * amount);
        int b = Math.round((from & 0xFF) * (1 - amount) + (to & 0xFF) * amount);
        return (to & 0xFF000000) | (r << 16) | (g << 8) | b;
    }
}
