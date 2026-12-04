package com.xlythe.view.camera;

import android.location.Location;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * A file whose own format cannot be written, with its metadata kept beside it in an XMP sidecar:
 * a camera's own raw format, which no editor writes into, and AMR, which has no place for any.
 *
 * <p>The sidecar is named as Lightroom names one: the file's name with ".xmp" in place of its
 * extension. One named with ".xmp" after the extension, as darktable names it, is read and kept
 * up to date if it is the one there is. Every field goes in the sidecar, and a field it holds is
 * read ahead of what the file itself says, since the sidecar holds the changes made since the
 * file was written. The file is never touched.</p>
 */
final class SidecarContainer extends MediaContainer {
    /** The extension a sidecar has. */
    private static final String EXTENSION = ".xmp";

    /** The most of a sidecar this reads. */
    private static final long MAX_SIDECAR = 16 * 1024 * 1024;

    /** The file's own metadata, which is only read. */
    @NonNull
    private final MediaContainer mFile;

    /** Where the sidecar is, or goes. */
    @NonNull
    private final File mSidecar;

    /** The sidecar's packet, as read or as changed since. */
    @NonNull
    private final Xmp mXmp;

    /** Whether the sidecar can be written. */
    private final boolean mWritable;

    private SidecarContainer(@NonNull MediaContainer file, @NonNull File sidecar,
            @NonNull Xmp xmp, boolean writable) {
        mFile = file;
        mSidecar = sidecar;
        mXmp = xmp;
        mWritable = writable;
    }

    /** The file's metadata with its sidecar's, which need not exist yet. */
    @WorkerThread
    @NonNull
    static SidecarContainer of(@NonNull MediaContainer container, @NonNull File file)
            throws IOException {
        File sidecar = sidecarOf(file);
        Xmp xmp = null;
        if (sidecar.isFile() && sidecar.length() <= MAX_SIDECAR) {
            byte[] packet = new byte[(int) sidecar.length()];
            try (RandomAccessFile in = new RandomAccessFile(sidecar, "r")) {
                in.readFully(packet);
            }
            xmp = Xmp.parse(packet);
        }
        File folder = sidecar.getAbsoluteFile().getParentFile();
        boolean writable = sidecar.exists() ? sidecar.canWrite()
                : folder != null && folder.canWrite();
        return new SidecarContainer(container, sidecar, xmp == null ? Xmp.empty() : xmp,
                writable);
    }

    /**
     * Where a file's sidecar is: Lightroom's name for it, or darktable's if only that one
     * exists.
     */
    @VisibleForTesting
    @NonNull
    static File sidecarOf(@NonNull File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        File lightroom = new File(file.getAbsoluteFile().getParentFile(),
                (dot > 0 ? name.substring(0, dot) : name) + EXTENSION);
        File darktable = new File(file.getAbsoluteFile().getParentFile(), name + EXTENSION);
        return !lightroom.exists() && darktable.exists() ? darktable : lightroom;
    }

    @Override
    int format() {
        return mFile.format();
    }

    @Override
    int kind() {
        return mFile.kind();
    }

    @Override
    boolean keeps(@Field int field) {
        return false;
    }

    @Override
    boolean hasNativeHome(@Field int field) {
        return false;
    }

    @Override
    boolean xmpFirst() {
        return true;
    }

    @Nullable
    @Override
    String text(@Field int field) {
        return mFile.text(field);
    }

    @Override
    long captureTime() {
        return mFile.captureTime();
    }

    @Nullable
    @Override
    Location location() {
        return mFile.location();
    }

    @Override
    float heading() {
        return mFile.heading();
    }

    @Override
    int orientation() {
        return mFile.orientation();
    }

    @Nullable
    @Override
    AmbientConditions ambient() {
        return mFile.ambient();
    }

    @Nullable
    @Override
    byte[] coverArt() {
        return mFile.coverArt();
    }

    @Nullable
    @Override
    Exif exif() {
        return mFile.exif();
    }

    @Nullable
    @Override
    String videoTag(@NonNull VideoMetadata.Tag tag) {
        return mFile.videoTag(tag);
    }

    @NonNull
    @Override
    Xmp xmp() {
        return mXmp;
    }

    /** {@inheritDoc} The file's own packet, read where the sidecar says nothing. */
    @Nullable
    @Override
    Xmp extendedXmp() {
        return mFile.xmp();
    }

    @Override
    int maxXmpBytes() {
        return mWritable ? Integer.MAX_VALUE : NO_XMP;
    }

    @Override
    boolean animated() {
        return mFile.animated();
    }

    @Override
    int gainMap() {
        return mFile.gainMap();
    }

    @Nullable
    @Override
    MediaTags.CaptureSettings captureSettings() {
        return mFile.captureSettings();
    }

    @Nullable
    @Override
    String livePhotoId() {
        return mFile.livePhotoId();
    }

    /** {@inheritDoc} Only the sidecar is written, and it is deleted once it holds nothing. */
    @Override
    void save(@NonNull File file) throws IOException {
        if (mXmp.isEmpty()) {
            if (mSidecar.exists() && !mSidecar.delete()) {
                throw new IOException("Unable to delete " + mSidecar);
            }
        } else {
            final byte[] packet = mXmp.toBytes();
            MediaFiles.replace(mSidecar, out -> out.write(packet));
        }
        saved();
    }

    @Override
    void release() {
        mFile.release();
    }
}
