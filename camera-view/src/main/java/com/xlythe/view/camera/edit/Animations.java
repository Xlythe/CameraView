package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.viewer.AnimatedPng;
import com.xlythe.view.camera.viewer.GifDecoder;

import java.io.IOException;

/**
 * Tells an animated sticker from its first bytes, and decodes the ones whose frames the library
 * reads itself.
 *
 * <ul>
 *   <li>An animated PNG, on every release, through the viewers' own decoder.</li>
 *   <li>An animated GIF or WebP from Android 9 plays through the platform's
 *   {@code AnimatedImageDrawable}; see {@link OverlayContent}.</li>
 *   <li>An animated GIF before Android 9, whose platform hands over no frames, through the
 *   viewers' own GIF decoder.</li>
 *   <li>An animated WebP before Android 9 shows its first frame, still.</li>
 * </ul>
 */
final class Animations {
    /** The VP8X flag that says a WebP animates. */
    private static final int WEBP_FLAG_ANIMATION = 0x02;

    private Animations() {}

    /** Whether the bytes are a GIF, animated or not. */
    static boolean isGif(@NonNull byte[] data) {
        return data.length >= 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F'
                && data[3] == '8';
    }

    /** Whether the bytes are a WebP that says it animates. */
    static boolean isAnimatedWebp(@NonNull byte[] data) {
        return data.length >= 30 && ascii(data, 0, "RIFF") && ascii(data, 8, "WEBP")
                && ascii(data, 12, "VP8X") && (data[20] & WEBP_FLAG_ANIMATION) != 0;
    }

    /** Whether the bytes are a PNG, animated or not. */
    static boolean isPng(@NonNull byte[] data) {
        return data.length >= 8 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N'
                && data[3] == 'G';
    }

    /**
     * Decodes an animated PNG into its composed frames.
     *
     * @return its frames, or null for a PNG that does not animate
     * @throws IOException if it cannot be decoded, or its frames together take more pixels
     *     than allowed
     */
    @WorkerThread
    @Nullable
    static Animation decodePng(@NonNull byte[] data, long maxPixels) throws IOException {
        AnimatedPng png = AnimatedPng.decode(data);
        if (png == null) {
            return null;
        }
        Animation animation = new Animation(png.frames, png.delays, png.plays);
        if ((long) animation.width() * animation.height() * animation.frames.length > maxPixels) {
            animation.recycle();
            throw new IOException("An animation of more than " + maxPixels + " pixels");
        }
        return animation;
    }

    /**
     * The frames of an animated GIF or WebP on a release before Android 9, whose platform hands
     * over none: a GIF's through the viewers' own decoder. A WebP's cannot be read here.
     *
     * @return its frames, or null for a WebP, or a GIF of one frame
     * @throws IOException if it is a GIF that cannot be decoded, or its frames together take
     *     more pixels than allowed
     */
    @WorkerThread
    @Nullable
    static Animation decodeLegacy(@NonNull byte[] data, long maxPixels) throws IOException {
        if (!isGif(data)) {
            return null;
        }
        GifDecoder decoder = GifDecoder.parse(data);
        int count = decoder.getFrameCount();
        int width = decoder.getWidth();
        int height = decoder.getHeight();
        if (count < 2) {
            return null;
        }
        if ((long) width * height * count > maxPixels) {
            throw new IOException("An animation of more than " + maxPixels + " pixels");
        }
        Bitmap[] frames = new Bitmap[count];
        for (int i = 0; i < count; i++) {
            frames[i] = Bitmap.createBitmap(decoder.advance(), width, height,
                    Bitmap.Config.ARGB_8888);
        }
        return new Animation(frames, decoder.getDelays(), 0);
    }

    private static boolean ascii(@NonNull byte[] data, int offset, @NonNull String text) {
        for (int i = 0; i < text.length(); i++) {
            if (data[offset + i] != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
