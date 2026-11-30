package com.xlythe.view.camera;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Carries what an MP4 says about its picture onto a re-encoded copy of it, which the encoder and
 * muxer that made the copy left out: how a 360° video is projected onto the sphere and which eye
 * sees which half, as version 2 of Google's spherical metadata (st3d and sv3d) and version 1 (a
 * uuid box of XMP) say, and an HDR video's colours, mastering display and light levels (colr,
 * mdcv and clli).
 *
 * <p>Boxes go in the copy's video sample entry, or its video track for version 1, after the ones
 * already there, and only where the copy has none of its own. The copy's samples never move.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class VideoDescription {
    private static final String TAG = "VideoDescription";

    /** The sample entry boxes that describe a spherical video's projection and stereo layout. */
    private static final String[] SPHERICAL = {"st3d", "sv3d"};

    /** The sample entry boxes that describe an HDR video's colours and brightness. */
    private static final String[] HDR = {"colr", "mdcv", "clli"};

    private VideoDescription() {}

    /**
     * Copies the source's description of its picture into the copy, where the copy lacks it.
     * The spherical boxes are copied only when the frame kept its geometry, since a crop, a turn
     * or a mirror leaves them describing a different picture. The HDR boxes are copied only when
     * the copy is still HDR with the source's own transfer, so a copy tone mapped to standard
     * range is never labelled HDR.
     *
     * @param geometryKept whether the copy's frames show the source's whole frame, the same way
     *     up and unmirrored, at any size
     * @return whether anything was copied
     * @throws IOException if either file could not be read, or the copy written
     */
    @WorkerThread
    public static boolean carry(@NonNull File source, @NonNull File copy, boolean geometryKept)
            throws IOException {
        Mp4Container from;
        try (ByteSource bytes = ByteSource.of(source)) {
            from = read(bytes, false);
        }
        Mp4Container to;
        try (ByteSource bytes = ByteSource.of(copy)) {
            to = read(bytes, copy.canWrite());
        }
        List<byte[]> entry = new ArrayList<>();
        List<byte[]> track = new ArrayList<>();
        if (geometryKept) {
            for (String type : SPHERICAL) {
                byte[] box = from.videoEntryBox(type);
                if (box != null && to.videoEntryBox(type) == null) {
                    entry.add(box);
                }
            }
            byte[] v1 = from.sphericalV1Box();
            if (v1 != null && to.sphericalV1Box() == null && to.videoEntryBox("sv3d") == null) {
                track.add(v1);
            }
        }
        int transfer = from.videoTransfer();
        if ((transfer == MediaTags.TRANSFER_HLG || transfer == MediaTags.TRANSFER_PQ)
                && to.videoTransfer() == transfer) {
            for (String type : HDR) {
                byte[] box = from.videoEntryBox(type);
                if (box != null && to.videoEntryBox(type) == null) {
                    entry.add(box);
                }
            }
        }
        if (entry.isEmpty() && track.isEmpty()) {
            return false;
        }
        if (!to.addVideoBoxes(entry, track)) {
            Log.w(TAG, "Unable to describe the picture of " + copy);
            return false;
        }
        try {
            to.save(copy);
        } finally {
            to.release();
        }
        return true;
    }

    /** An MP4's metadata, or an IOException if its boxes cannot be read. */
    @WorkerThread
    @NonNull
    private static Mp4Container read(@NonNull ByteSource source, boolean writable)
            throws IOException {
        try {
            return Mp4Container.read(source, writable);
        } catch (RuntimeException malformed) {
            throw new IOException("Unable to read an MP4", malformed);
        }
    }
}
