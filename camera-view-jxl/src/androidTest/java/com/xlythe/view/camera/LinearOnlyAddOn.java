package com.xlythe.view.camera;

import android.graphics.Bitmap;

import com.xlythe.view.camera.jxl.JxlCodec;

/**
 * An add-on that develops linear raws but doesn't demosaic, for the device tests' before and
 * after: the real JxlCodec without developCfaRaw, so a CFA raw gives way to the file's linear
 * raws and previews.
 */
public final class LinearOnlyAddOn {
    private LinearOnlyAddOn() {}

    /** Stands this in for the add-on, or the real add-on again. */
    public static void use(boolean linearOnly) {
        JpegXl.setCodecForTesting(linearOnly ? LinearOnlyAddOn.class : null);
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

    public static Bitmap developLinearRaw(byte[] tile, float[] recipe, int sampleSize) {
        return JxlCodec.developLinearRaw(tile, recipe, sampleSize);
    }

    public static byte[] decompress(byte[] brotli) {
        return JxlCodec.decompress(brotli);
    }
}
