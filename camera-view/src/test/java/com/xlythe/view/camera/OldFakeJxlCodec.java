package com.xlythe.view.camera;

import android.graphics.Bitmap;

/**
 * Stands in for a JPEG XL add-on from before it developed raws: {@link FakeJxlCodec} without
 * developLinearRaw.
 */
public final class OldFakeJxlCodec {
    private OldFakeJxlCodec() {}

    public static boolean isAvailable() {
        return true;
    }

    public static int[] getInfo(byte[] file) {
        return FakeJxlCodec.getInfo(file);
    }

    public static Bitmap decode(byte[] file, int sampleSize, boolean hdr) {
        return FakeJxlCodec.decode(file, sampleSize, hdr);
    }

    public static byte[] decompress(byte[] brotli) {
        return FakeJxlCodec.decompress(brotli);
    }
}
