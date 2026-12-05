package com.xlythe.view.camera;

import android.graphics.Bitmap;

import java.util.List;

/**
 * Stands in for a JPEG XL add-on that renders a camera profile's look: {@link FakeJxlCodec}, with
 * developCfaRaw and developLinearRaw taking a look, which note it and develop as the fake does.
 */
public final class LookFakeJxlCodec {
    private LookFakeJxlCodec() {}

    /** The look the last development with one was given, or null. */
    public static float[] lastLook;

    /** The corrections the last development with a look was given, or null. */
    public static float[] lastLookCorrections;

    /** How many CFA developments with a look there have been since this was set to 0. */
    public static int lookCfaDevelopments;

    /** How many linear developments with a look there have been since this was set to 0. */
    public static int lookLinearDevelopments;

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

    public static Bitmap developCfaRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            int sampleSize) {
        return FakeJxlCodec.developCfaRaw(tiles, layout, recipe, sampleSize);
    }

    public static Bitmap developCfaRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] corrections, int sampleSize) {
        return FakeJxlCodec.developCfaRaw(tiles, layout, recipe, corrections, sampleSize);
    }

    public static Bitmap developLinearRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] linearization, float[] corrections, int sampleSize) {
        return FakeJxlCodec.developLinearRaw(tiles, layout, recipe, linearization, corrections,
                sampleSize);
    }

    public static Bitmap developCfaRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] corrections, float[] look, int sampleSize) {
        lastLook = look;
        lastLookCorrections = corrections;
        lookCfaDevelopments++;
        return FakeJxlCodec.developCfaRaw(tiles, layout, recipe, sampleSize);
    }

    public static Bitmap developLinearRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] linearization, float[] corrections, float[] look, int sampleSize) {
        lastLook = look;
        lastLookCorrections = corrections;
        lookLinearDevelopments++;
        return FakeJxlCodec.developLinearRaw(tiles, layout, recipe, linearization, corrections,
                sampleSize);
    }

    public static byte[] decompress(byte[] brotli) {
        return FakeJxlCodec.decompress(brotli);
    }
}
