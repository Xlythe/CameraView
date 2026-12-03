package com.xlythe.view.camera;

import android.graphics.Bitmap;

/**
 * Stands in for a JPEG XL add-on that develops linear raws but doesn't demosaic: {@link
 * FakeJxlCodec} without developCfaRaw.
 */
public final class LinearOnlyFakeJxlCodec {
    private LinearOnlyFakeJxlCodec() {}

    public static boolean isAvailable() {
        return true;
    }

    public static int[] getInfo(byte[] file) {
        return FakeJxlCodec.getInfo(file);
    }

    public static Bitmap decode(byte[] file, int sampleSize, boolean hdr) {
        return FakeJxlCodec.decode(file, sampleSize, hdr);
    }

    public static Bitmap developLinearRaw(byte[] tile, float[] recipe, int sampleSize) {
        return FakeJxlCodec.developLinearRaw(tile, recipe, sampleSize);
    }

    public static byte[] decompress(byte[] brotli) {
        return FakeJxlCodec.decompress(brotli);
    }
}
