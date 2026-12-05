package com.xlythe.view.camera.viewer;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Reaches the viewer's raw development for the add-on's device tests, which live in another
 * package: the largest JPEG XL linear raw a DNG holds, its pieces, and its development by the
 * same code MediaView uses; and a DNG's JPEG XL CFA raw, developed the same way.
 */
public final class LinearRawProbe {
    private LinearRawProbe() {}

    /**
     * The largest JPEG XL linear raw in a DNG, chosen over its previews where it is larger.
     *
     * @return its width, height, piece width and piece height
     */
    public static int[] size(File dng) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            RawPreview.Found raw = find(in.getChannel());
            return new int[] {raw.width, raw.height, raw.pieceWidth, raw.pieceHeight};
        }
    }

    /** Each strip or tile of that linear raw: a JPEG XL codestream. */
    public static byte[][] pieces(File dng) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            RawPreview.Found raw = find(channel);
            byte[][] pieces = new byte[raw.pieceOffsets.length][];
            for (int i = 0; i < pieces.length; i++) {
                ByteBuffer buffer = ByteBuffer.allocate((int) raw.pieceLengths[i]);
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, raw.pieceOffsets[i] + buffer.position()) < 0) {
                        throw new IOException("The DNG ends early");
                    }
                }
                pieces[i] = buffer.array();
            }
            return pieces;
        }
    }

    /**
     * That linear raw, developed by its recipe at a sample size, with its corrections where it
     * has them, as MediaView develops it.
     */
    public static Bitmap develop(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            RawPreview.Found raw = find(channel);
            return JxlTiles.develop(channel, raw, LinearRaws.of(channel, raw), sampleSize);
        }
    }

    /** That linear raw, developed as an add-on without a profile's look would develop it. */
    public static Bitmap developWithoutLook(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            RawPreview.Found raw = find(channel);
            return JxlTiles.develop(channel, raw, LinearRaws.of(channel, raw, true, true, false),
                    sampleSize);
        }
    }

    /** Whether that linear raw's profile has a look the add-on renders. */
    public static boolean hasLook(File dng) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            return LinearRaws.of(channel, find(channel)).look != null;
        }
    }

    /**
     * A DNG's JPEG XL CFA raw developed as an add-on without a profile's look would develop it,
     * whether or not it is larger than the DNG's other images.
     */
    public static Bitmap developCfaWithoutLook(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            for (RawPreview.Found raw : RawPreview.candidates(channel, true, false, true)) {
                if (raw.cfaRaw) {
                    return JxlTiles.developCfa(channel, raw,
                            CfaRaws.recipe(channel, raw, true, false), sampleSize);
                }
            }
        }
        throw new IOException("No JPEG XL CFA raw");
    }

    /**
     * A DNG's JPEG XL CFA raw, demosaiced and developed at a sample size as MediaView develops
     * one, whether or not it is larger than the DNG's other images.
     */
    public static Bitmap developCfa(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            for (RawPreview.Found raw : RawPreview.candidates(channel, true, false, true)) {
                if (raw.cfaRaw) {
                    return JxlTiles.developCfa(channel, raw, CfaRaws.recipe(channel, raw),
                            sampleSize);
                }
            }
        }
        throw new IOException("No JPEG XL CFA raw");
    }

    /** The JPEG a viewer opens for a raw file: its preview, or a raw developed. */
    public static File rawPreview(Context context, File dng) throws IOException {
        return ImageSources.rawPreview(context, ImageLocation.of(dng));
    }

    private static RawPreview.Found find(FileChannel channel) throws IOException {
        RawPreview.Found raw = RawPreview.find(channel, true, true, false);
        if (raw == null || !raw.linearRaw) {
            throw new IOException("No JPEG XL linear raw larger than the previews");
        }
        return raw;
    }
}
