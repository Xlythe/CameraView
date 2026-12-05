package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * CameraView's own MP4 track of how far optical stabilisation moved the lens's optical centre
 * while a video was recorded. CAMM defines no type for it, and a type a CAMM reader does not know
 * stops it reading the rest of that track, so the shifts have a track of their own beside it.
 *
 * <p>It is laid out as a CAMM track is: handler "meta", named "CameraViewLensShiftHandler",
 * sample entry "cvls", the null media header, and each sample's time on the movie's own clock in
 * microseconds. Every sample is little-endian, as CAMM's are: a reserved 16 bits, then the shift
 * as two 32-bit floats, x and y, in pixels of the picture as the video stores it, x to its right
 * and y down it.</p>
 */
final class LensShiftTrack {
    /** The sample entry type of a lens-shift track. */
    static final String SAMPLE_ENTRY = "cvls";

    /** What the handler box names the track's handler. */
    static final String HANDLER_NAME = "CameraViewLensShiftHandler";

    /** The bytes each sample takes: the reserved 16 bits and two floats. */
    static final int SAMPLE_SIZE = 10;

    private LensShiftTrack() {}

    /** A sample's bytes, for a shift along the stored picture's x and y. */
    @NonNull
    static byte[] encode(float x, float y) {
        return ByteBuffer.allocate(SAMPLE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 0)
                .putFloat(x)
                .putFloat(y)
                .array();
    }

    /** Reads a sample at a time, or returns null for one too short to hold a shift. */
    @Nullable
    static MediaTags.LensShiftSample decode(@NonNull byte[] sample, long timeUs) {
        if (sample.length < SAMPLE_SIZE) {
            return null;
        }
        ByteBuffer in = ByteBuffer.wrap(sample).order(ByteOrder.LITTLE_ENDIAN);
        in.getShort();
        return new MediaTags.LensShiftSample(timeUs, in.getFloat(), in.getFloat());
    }

    /** Whether a track's first sample entry is a lens-shift one. */
    static boolean isLensShift(@NonNull byte[] moov, @NonNull IsoBoxes.Box trak) {
        return CameraMotionTrack.hasSampleEntry(moov, trak, SAMPLE_ENTRY);
    }
}
