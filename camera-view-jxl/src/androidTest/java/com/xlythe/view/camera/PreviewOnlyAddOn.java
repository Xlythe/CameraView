package com.xlythe.view.camera;

import android.graphics.Bitmap;

import com.xlythe.view.camera.jxl.JxlCodec;

/**
 * The add-on as it was before it developed raws, for the device tests' before and after: the
 * real JxlCodec's decoder without developLinearRaw, so a raw file shows its previews alone.
 */
public final class PreviewOnlyAddOn {
    private PreviewOnlyAddOn() {}

    /** Stands this in for the add-on, or the real add-on again. */
    public static void use(boolean previewOnly) {
        JpegXl.setCodecForTesting(previewOnly ? PreviewOnlyAddOn.class : null);
    }

    public static boolean isAvailable() {
        return JxlCodec.isAvailable();
    }

    public static int[] getInfo(byte[] file) {
        return JxlCodec.getInfo(file);
    }

    public static Bitmap decode(byte[] file, int sampleSize, boolean hdr) {
        return JxlCodec.decode(file, sampleSize, hdr);
    }

    public static byte[] decompress(byte[] brotli) {
        return JxlCodec.decompress(brotli);
    }
}
