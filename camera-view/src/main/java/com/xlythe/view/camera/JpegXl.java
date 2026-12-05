package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * The JPEG XL add-on, camera-view-jxl, where the app includes it.
 *
 * <p>No release of Android decodes JPEG XL, and its decoder is native code, so it ships apart.
 * The library reaches it by reflection, as it reaches CameraX: without it the library builds and
 * runs as before, and a JPEG XL fails to show as any undecodable picture does.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public final class JpegXl {
    private static final String TAG = "JpegXl";

    /** The add-on's decoder. */
    private static final String CODEC = "com.xlythe.view.camera.jxl.JxlCodec";

    /** As the add-on's flag: the picture is HDR, with the PQ transfer. */
    private static final int FLAG_PQ = 1 << 1;

    /** As the add-on's flag: the picture is HDR, with the HLG transfer. */
    private static final int FLAG_HLG = 1 << 2;

    /** The most of a file read to decode it: far beyond any picture a phone shows. */
    private static final int MAX_FILE_BYTES = 256 * 1024 * 1024;

    /** The add-on's methods, found by reflection. */
    private static final class Codec {
        /** JxlCodec.getInfo(byte[]). */
        @NonNull
        final Method getInfo;

        /** JxlCodec.decode(byte[], int, boolean). */
        @NonNull
        final Method decode;

        /** JxlCodec.decompress(byte[]). */
        @NonNull
        final Method decompress;

        /**
         * JxlCodec.developLinearRaw(byte[], float[], int), or null for an add-on from before it
         * developed raws, which then shows a raw file's previews alone.
         */
        @Nullable
        final Method developLinearRaw;

        /**
         * JxlCodec.developLinearRaw(byte[], float[], float[], int), or null for an add-on from
         * before it followed a linear raw's LinearizationTable, which then refuses such a raw.
         */
        @Nullable
        final Method developLinearRawWithTable;

        /**
         * JxlCodec.developCfaRaw(List, int[], float[], int), or null for an add-on from before it
         * developed CFA raws, which then shows a CFA raw's previews or linear raws.
         */
        @Nullable
        final Method developCfaRaw;

        /**
         * JxlCodec.developCfaRaw(List, int[], float[], float[], int), or null for an add-on from
         * before it corrected CFA raws, which then skips the opcodes it may and refuses the rest.
         */
        @Nullable
        final Method developCorrectedCfaRaw;

        /**
         * JxlCodec.developLinearRaw(List, int[], float[], float[], float[], int), or null for an
         * add-on from before it corrected linear raws, which then skips the opcodes it may and
         * refuses the rest.
         */
        @Nullable
        final Method developCorrectedLinearRaw;

        /**
         * JxlCodec.developCfaRaw(List, int[], float[], float[], float[], int), or null for an
         * add-on from before it rendered a profile's look, which then renders as before.
         */
        @Nullable
        final Method developLookCfaRaw;

        /**
         * JxlCodec.developLinearRaw(List, int[], float[], float[], float[], float[], int), or
         * null for an add-on from before it rendered a profile's look.
         */
        @Nullable
        final Method developLookLinearRaw;

        Codec(@NonNull Method getInfo, @NonNull Method decode, @NonNull Method decompress,
                @Nullable Method developLinearRaw, @Nullable Method developLinearRawWithTable,
                @Nullable Method developCfaRaw, @Nullable Method developCorrectedCfaRaw,
                @Nullable Method developCorrectedLinearRaw, @Nullable Method developLookCfaRaw,
                @Nullable Method developLookLinearRaw) {
            this.getInfo = getInfo;
            this.decode = decode;
            this.decompress = decompress;
            this.developLinearRaw = developLinearRaw;
            this.developLinearRawWithTable = developLinearRawWithTable;
            this.developCfaRaw = developCfaRaw;
            this.developCorrectedCfaRaw = developCorrectedCfaRaw;
            this.developCorrectedLinearRaw = developCorrectedLinearRaw;
            this.developLookCfaRaw = developLookCfaRaw;
            this.developLookLinearRaw = developLookLinearRaw;
        }
    }

    /** The add-on, found the first time it is asked for. */
    @Nullable
    private static Codec sCodec;

    /** Whether the add-on has been looked for. */
    private static boolean sLookedFor;

    /** Stands in for the add-on in tests, or null. */
    @Nullable
    private static Class<?> sCodecForTesting;

    private JpegXl() {}

    /** Whether JPEG XL can be decoded here: the add-on is included and its library loads. */
    @AnyThread
    public static boolean isAvailable() {
        return codec() != null;
    }

    @AnyThread
    @Nullable
    private static synchronized Codec codec() {
        if (!sLookedFor) {
            sLookedFor = true;
            try {
                Class<?> codec = sCodecForTesting != null ? sCodecForTesting
                        : Class.forName(CODEC);
                if (Boolean.TRUE.equals(codec.getMethod("isAvailable").invoke(null))) {
                    sCodec = new Codec(codec.getMethod("getInfo", byte[].class),
                            codec.getMethod("decode", byte[].class, int.class, boolean.class),
                            codec.getMethod("decompress", byte[].class),
                            optionalMethod(codec, "developLinearRaw", byte[].class,
                                    float[].class, int.class),
                            optionalMethod(codec, "developLinearRaw", byte[].class,
                                    float[].class, float[].class, int.class),
                            optionalMethod(codec, "developCfaRaw", List.class, int[].class,
                                    float[].class, int.class),
                            optionalMethod(codec, "developCfaRaw", List.class, int[].class,
                                    float[].class, float[].class, int.class),
                            optionalMethod(codec, "developLinearRaw", List.class, int[].class,
                                    float[].class, float[].class, float[].class, int.class),
                            optionalMethod(codec, "developCfaRaw", List.class, int[].class,
                                    float[].class, float[].class, float[].class, int.class),
                            optionalMethod(codec, "developLinearRaw", List.class, int[].class,
                                    float[].class, float[].class, float[].class, float[].class,
                                    int.class));
                }
            } catch (Exception | LinkageError missing) {
                // Not ReflectiveOperationException, which is API 19: a handler for a class the
                // platform lacks fails verification of the class that holds it.
                Log.d(TAG, "The JPEG XL add-on is not here", missing);
            }
        }
        return sCodec;
    }

    /** One of the add-on's methods, or null if its release does not have it. */
    @Nullable
    private static Method optionalMethod(@NonNull Class<?> codec, @NonNull String name,
            @NonNull Class<?>... parameters) {
        try {
            return codec.getMethod(name, parameters);
        } catch (NoSuchMethodException older) {
            return null;
        }
    }

    /** Uses a class in place of the add-on's decoder, or the add-on again for null. */
    @VisibleForTesting
    static synchronized void setCodecForTesting(@Nullable Class<?> codec) {
        sCodecForTesting = codec;
        sCodec = null;
        sLookedFor = false;
    }

    /**
     * What a picture is, from its headers.
     *
     * @return its width and height, upright, and the add-on's flags, which {@link #isHdr}
     *     reads; or null if it cannot be read or the add-on is not here
     */
    @WorkerThread
    @Nullable
    public static int[] getInfo(@NonNull byte[] file) {
        Codec codec = codec();
        return codec == null ? null : (int[]) call(codec.getInfo, file);
    }

    /**
     * Decodes a picture upright, with its colour profile applied, keeping every sampleSize-th
     * pixel across and down.
     *
     * @param hdr whether an HDR picture may decode into an HDR bitmap where the release has one
     * @return the picture, or null if it cannot be decoded or the add-on is not here
     */
    @WorkerThread
    @Nullable
    public static Bitmap decode(@NonNull byte[] file, int sampleSize, boolean hdr) {
        Codec codec = codec();
        return codec == null ? null : (Bitmap) call(codec.decode, file, sampleSize, hdr);
    }

    /** Whether the add-on is here and develops a DNG's JPEG XL linear raws. */
    @AnyThread
    public static boolean canDevelopLinearRaws() {
        Codec codec = codec();
        return codec != null && codec.developLinearRaw != null;
    }

    /**
     * Develops one strip or tile of a DNG's JPEG XL linear raw into an sRGB picture, each pixel
     * the mean of the sampleSize-square block it stands for.
     *
     * @param recipe the numbers to develop it with, as the add-on lays them out
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     develop raws
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull byte[] tile, @NonNull float[] recipe,
            int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developLinearRaw == null ? null
                : (Bitmap) call(codec.developLinearRaw, tile, recipe, sampleSize);
    }

    /** Whether the add-on is here and follows a JPEG XL linear raw's LinearizationTable. */
    @AnyThread
    public static boolean canLinearizeLinearRaws() {
        Codec codec = codec();
        return codec != null && codec.developLinearRawWithTable != null;
    }

    /**
     * Develops one strip or tile of a DNG's JPEG XL linear raw as
     * {@link #developLinearRaw(byte[], float[], int)} does, through its LinearizationTable.
     *
     * @param linearization the codestream's largest stored integer, then the table
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     follow tables
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull byte[] tile, @NonNull float[] recipe,
            @NonNull float[] linearization, int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developLinearRawWithTable == null ? null
                : (Bitmap) call(codec.developLinearRawWithTable, tile, recipe, linearization,
                        sampleSize);
    }

    /**
     * Whether the add-on is here and develops a DNG's JPEG XL linear raws with corrections: their
     * interleaving and opcodes.
     */
    @AnyThread
    public static boolean canCorrectLinearRaws() {
        Codec codec = codec();
        return codec != null && codec.developCorrectedLinearRaw != null;
    }

    /**
     * Develops the part of a DNG's JPEG XL linear raw its layout shows, with corrections: its
     * interleaving and opcodes, as the add-on lays them out. Each pixel is the mean of the
     * sampleSize-square block it stands for, counted from that part's top left.
     *
     * @param tiles each strip or tile's codestream, left to right and then top to bottom, each
     *     read when the add-on asks for it
     * @param layout where the raw lies and how it is tiled, as the add-on lays it out
     * @param linearization the codestream's largest stored integer and then the
     *     LinearizationTable, or null for none
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     correct linear raws
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developCorrectedLinearRaw == null ? null
                : (Bitmap) call(codec.developCorrectedLinearRaw, tiles, layout, recipe,
                        linearization, corrections, sampleSize);
    }

    /**
     * Whether the add-on is here and renders a DNG's JPEG XL raws, CFA and linear, with the
     * camera profile's look.
     */
    @AnyThread
    public static boolean canRenderLooks() {
        Codec codec = codec();
        return codec != null && codec.developLookCfaRaw != null
                && codec.developLookLinearRaw != null;
    }

    /**
     * Develops a DNG's JPEG XL CFA raw as {@link #developCfaRaw(List, int[], float[], float[],
     * int)} does, rendered with the camera profile's look.
     *
     * @param corrections as that method has them, or none
     * @param look the look, as the add-on lays it out
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     render looks
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @NonNull float[] corrections, @NonNull float[] look,
            int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developLookCfaRaw == null ? null
                : (Bitmap) call(codec.developLookCfaRaw, tiles, layout, recipe, corrections, look,
                        sampleSize);
    }

    /**
     * Develops a DNG's JPEG XL linear raw as {@link #developLinearRaw(List, int[], float[],
     * float[], float[], int)} does, rendered with the camera profile's look.
     *
     * @param corrections as that method has them, or none
     * @param look the look, as the add-on lays it out
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     render looks
     */
    @WorkerThread
    @Nullable
    public static Bitmap developLinearRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @Nullable float[] linearization,
            @NonNull float[] corrections, @NonNull float[] look, int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developLookLinearRaw == null ? null
                : (Bitmap) call(codec.developLookLinearRaw, tiles, layout, recipe, linearization,
                        corrections, look, sampleSize);
    }

    /** Whether the add-on is here and develops a DNG's JPEG XL CFA raws. */
    @AnyThread
    public static boolean canDevelopCfaRaws() {
        Codec codec = codec();
        return codec != null && codec.developCfaRaw != null;
    }

    /**
     * Whether the add-on is here and develops a DNG's JPEG XL CFA raws with corrections: their
     * interleaving and opcodes.
     */
    @AnyThread
    public static boolean canCorrectCfaRaws() {
        Codec codec = codec();
        return codec != null && codec.developCorrectedCfaRaw != null;
    }

    /**
     * Develops a DNG's JPEG XL CFA raw as {@link #developCfaRaw(List, int[], float[], int)}
     * does, with corrections: its interleaving and opcodes, as the add-on lays them out.
     *
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     correct CFA raws
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, @NonNull float[] corrections, int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developCorrectedCfaRaw == null ? null
                : (Bitmap) call(codec.developCorrectedCfaRaw, tiles, layout, recipe, corrections,
                        sampleSize);
    }

    /**
     * Develops a DNG's JPEG XL CFA raw into an sRGB picture of the part its layout shows, each
     * pixel the mean of the sampleSize-square block it stands for, counted from that part's top
     * left.
     *
     * @param tiles each strip or tile's codestream, left to right and then top to bottom, each
     *     read when the add-on asks for it
     * @param layout where the raw lies and how it is tiled, as the add-on lays it out
     * @param recipe the numbers to develop it with, as the add-on lays them out
     * @return the developed picture, or null if it cannot be developed or the add-on does not
     *     develop CFA raws
     */
    @WorkerThread
    @Nullable
    public static Bitmap developCfaRaw(@NonNull List<byte[]> tiles, @NonNull int[] layout,
            @NonNull float[] recipe, int sampleSize) {
        Codec codec = codec();
        return codec == null || codec.developCfaRaw == null ? null
                : (Bitmap) call(codec.developCfaRaw, tiles, layout, recipe, sampleSize);
    }

    /** Whether flags from {@link #getInfo} say the picture is HDR. */
    @AnyThread
    public static boolean isHdr(int flags) {
        return (flags & (FLAG_PQ | FLAG_HLG)) != 0;
    }

    /**
     * A Brotli stream decompressed, as a brob box holds the box it stands for.
     *
     * @return the contents, or null if they cannot be decompressed or the add-on is not here
     */
    @WorkerThread
    @Nullable
    static byte[] decompress(@NonNull byte[] brotli) {
        Codec codec = codec();
        return codec == null ? null : (byte[]) call(codec.decompress, (Object) brotli);
    }

    /** A whole file, to decode. */
    @WorkerThread
    @NonNull
    public static byte[] readAll(@NonNull InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            if (out.size() > MAX_FILE_BYTES) {
                throw new IOException("Too large to be a JPEG XL to decode");
            }
        }
        return out.toByteArray();
    }

    /** Calls one of the add-on's methods, passing on its running out of memory. */
    @Nullable
    private static Object call(@NonNull Method method, @NonNull Object... arguments) {
        try {
            return method.invoke(null, arguments);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof OutOfMemoryError) {
                throw (OutOfMemoryError) e.getCause();
            }
            Log.w(TAG, "The JPEG XL add-on failed", e.getCause());
            return null;
        } catch (IllegalAccessException | RuntimeException e) {
            Log.w(TAG, "The JPEG XL add-on cannot be called", e);
            return null;
        }
    }
}
