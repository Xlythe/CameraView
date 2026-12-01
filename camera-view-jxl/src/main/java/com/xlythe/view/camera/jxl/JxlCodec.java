package com.xlythe.view.camera.jxl;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Decodes JPEG XL with libjxl, for CameraView's viewers and editor.
 *
 * <p>The library finds this class on the classpath and calls it by reflection, as it does
 * CameraX. An app that leaves the add-on out builds and runs as before, and one that includes it
 * needs nothing more.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public final class JxlCodec {
    private static final String TAG = "JxlCodec";

    /** What {@link #getInfo} says of a picture, in its third value. */
    @IntDef(flag = true, value = {FLAG_ALPHA, FLAG_PQ, FLAG_HLG, FLAG_HIGH_PRECISION,
            FLAG_WIDE_GAMUT, FLAG_ANIMATED})
    @Retention(RetentionPolicy.SOURCE)
    @interface Flags {}

    /** It has an alpha channel. */
    public static final int FLAG_ALPHA = 1;
    /** It is HDR, with the perceptual quantizer's transfer. */
    public static final int FLAG_PQ = 1 << 1;
    /** It is HDR, with hybrid log-gamma's transfer. */
    public static final int FLAG_HLG = 1 << 2;
    /** It has more than 8 bits a channel. */
    public static final int FLAG_HIGH_PRECISION = 1 << 3;
    /** Its colours reach beyond sRGB, or an ICC profile alone describes them. */
    public static final int FLAG_WIDE_GAMUT = 1 << 4;
    /** It is an animation, of which the first frame is decoded. */
    public static final int FLAG_ANIMATED = 1 << 5;

    /** How the pixels are written, as the native code names them. */
    @IntDef({TARGET_SRGB_8, TARGET_DISPLAY_P3_8, TARGET_LINEAR_F16, TARGET_PQ_1010102,
            TARGET_HLG_1010102})
    @Retention(RetentionPolicy.SOURCE)
    @interface Target {}

    /** ARGB_8888 in sRGB, tone mapped if the picture is HDR. */
    @VisibleForTesting
    static final int TARGET_SRGB_8 = 0;
    /** ARGB_8888 in Display P3, tone mapped if the picture is HDR. */
    @VisibleForTesting
    static final int TARGET_DISPLAY_P3_8 = 1;
    /** RGBA_F16 in linear extended sRGB, which holds any gamut and any brightness. */
    @VisibleForTesting
    static final int TARGET_LINEAR_F16 = 2;
    /** RGBA_1010102 in BT.2020 with the PQ transfer. */
    @VisibleForTesting
    static final int TARGET_PQ_1010102 = 3;
    /** RGBA_1010102 in BT.2020 with the HLG transfer. */
    @VisibleForTesting
    static final int TARGET_HLG_1010102 = 4;

    /** The most a metadata box may hold once decompressed, so a damaged one cannot run away. */
    private static final int MAX_BOX_BYTES = 16 * 1024 * 1024;

    /** The most pixels a bitmap is made with: 4 GB of RGBA_F16 is beyond any device. */
    private static final long MAX_PIXELS = 1L << 28;

    /** Whether the native library loaded, or null before it is first asked for. */
    @Nullable
    private static Boolean sLoaded;

    private JxlCodec() {}

    /** Whether the native library is here and loads on this device. */
    @AnyThread
    public static synchronized boolean isAvailable() {
        if (sLoaded == null) {
            try {
                System.loadLibrary("cameraview_jxl");
                sLoaded = true;
            } catch (UnsatisfiedLinkError | SecurityException e) {
                Log.w(TAG, "The JPEG XL decoder does not load here", e);
                sLoaded = false;
            }
        }
        return sLoaded;
    }

    /**
     * What a picture is, from its headers alone.
     *
     * @return its width and height, upright, and its {@link Flags}; or null if libjxl cannot
     *     read it
     */
    @WorkerThread
    @Nullable
    public static int[] getInfo(@NonNull byte[] file) {
        return isAvailable() ? nativeInfo(file) : null;
    }

    /**
     * Decodes a picture, upright, with its colour profile applied, at a fraction of its size.
     *
     * @param sampleSize how many pixels across and down each decoded one stands for: every
     *     sampleSize-th pixel of every sampleSize-th row is kept
     * @param hdr whether an HDR picture may stay HDR. From Android 14 a PQ or HLG picture is then
     *     RGBA_1010102 in its BT.2020 colour space, and from Android 8 one of more than 8 bits a
     *     channel is RGBA_F16 in linear extended sRGB. Otherwise it is tone mapped into an
     *     ARGB_8888 bitmap: Display P3 for a wide gamut from Android 8, and sRGB before then
     * @return the picture, or null if it cannot be decoded
     */
    @WorkerThread
    @Nullable
    public static Bitmap decode(@NonNull byte[] file, int sampleSize, boolean hdr) {
        int[] info = getInfo(file);
        if (info == null || sampleSize < 1) {
            return null;
        }
        int width = (info[0] + sampleSize - 1) / sampleSize;
        int height = (info[1] + sampleSize - 1) / sampleSize;
        if ((long) width * height > MAX_PIXELS) {
            return null;
        }
        int target = target(info[2], hdr, Build.VERSION.SDK_INT);
        Bitmap bitmap = createBitmap(width, height, target, (info[2] & FLAG_ALPHA) != 0);
        if (!nativeDecode(file, bitmap, target, sampleSize)) {
            bitmap.recycle();
            return null;
        }
        return bitmap;
    }

    /**
     * Decompresses a Brotli stream, as a JPEG XL brob box holds the box it stands for.
     *
     * @return the contents, or null if they are not Brotli or would be too large
     */
    @WorkerThread
    @Nullable
    public static byte[] decompress(@NonNull byte[] brotli) {
        return isAvailable() ? nativeDecompress(brotli, MAX_BOX_BYTES) : null;
    }

    /** How a picture with these flags is written on a release, as {@link #decode} says. */
    @VisibleForTesting
    @Target
    static int target(@Flags int flags, boolean hdr, int sdk) {
        boolean hdrTransfer = (flags & (FLAG_PQ | FLAG_HLG)) != 0;
        if (hdr && sdk >= 34 && hdrTransfer) {
            return (flags & FLAG_PQ) != 0 ? TARGET_PQ_1010102 : TARGET_HLG_1010102;
        }
        if (hdr && sdk >= 26 && !hdrTransfer && (flags & FLAG_HIGH_PRECISION) != 0) {
            return TARGET_LINEAR_F16;
        }
        if (sdk >= 26 && (flags & FLAG_WIDE_GAMUT) != 0) {
            return TARGET_DISPLAY_P3_8;
        }
        return TARGET_SRGB_8;
    }

    /** A bitmap for a target, in its config and colour space. */
    @NonNull
    private static Bitmap createBitmap(int width, int height, @Target int target,
            boolean alpha) {
        if (Build.VERSION.SDK_INT >= 34
                && (target == TARGET_PQ_1010102 || target == TARGET_HLG_1010102)) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_1010102, alpha,
                    ColorSpace.get(target == TARGET_PQ_1010102 ? ColorSpace.Named.BT2020_PQ
                            : ColorSpace.Named.BT2020_HLG));
        }
        if (Build.VERSION.SDK_INT >= 26 && target == TARGET_LINEAR_F16) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_F16, alpha,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB));
        }
        if (Build.VERSION.SDK_INT >= 26 && target == TARGET_DISPLAY_P3_8) {
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, alpha,
                    ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.setHasAlpha(alpha);
        return bitmap;
    }

    @Nullable
    private static native int[] nativeInfo(@NonNull byte[] file);

    private static native boolean nativeDecode(@NonNull byte[] file, @NonNull Bitmap bitmap,
            @Target int target, int sampleSize);

    @Nullable
    private static native byte[] nativeDecompress(@NonNull byte[] brotli, int maxBytes);
}
