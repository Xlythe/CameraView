package com.xlythe.view.camera;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What one picture or recording came to: {@link Success} with where it went and what it holds,
 * or {@link Failure} with why not. Exactly one arrives for each capture asked for with a
 * {@link CameraView.OnCaptureResultListener}, or returned from the suspending capture calls.
 *
 * <pre>{@code
 * cameraView.takePicture(file, result -> {
 *     if (result instanceof CaptureResult.Success success) {
 *         show(success.getUri());
 *     } else if (((CaptureResult.Failure) result).getError()
 *             instanceof CameraError.StorageFull) {
 *         askToFreeSpace();
 *     }
 * });
 * }</pre>
 */
public sealed interface CaptureResult permits CaptureResult.Success, CaptureResult.Failure {
    /**
     * The capture was written. A capture given a file is at that file, and its uri is the file's.
     * One filed in the gallery has a content uri and no file, since the gallery owns it.
     */
    final class Success implements CaptureResult {
        /** Every file the capture wrote, the one it is reported as first. */
        @NonNull private final List<Uri> mUris;

        /** The file the capture was written to, or null for one filed in the gallery. */
        @Nullable private final File mFile;

        /** The capture's metadata, or null if it could not be read back. */
        @Nullable private final MediaTags mMetadata;

        /**
         * @param uris every file the capture wrote, the one it is reported as first; never empty
         * @param file the file the capture was written to, or null for one filed in the gallery
         * @param metadata what the capture's file says about itself, or null if it was unreadable
         * @throws IllegalArgumentException if {@code uris} is empty
         */
        public Success(@NonNull List<Uri> uris, @Nullable File file,
                @Nullable MediaTags metadata) {
            if (uris.isEmpty()) {
                throw new IllegalArgumentException("A capture writes at least one file");
            }
            mUris = Collections.unmodifiableList(new ArrayList<>(uris));
            mFile = file;
            mMetadata = metadata;
        }

        /**
         * Where the capture is: a content uri in the gallery, or the uri of the file it was given.
         * {@link com.xlythe.view.camera.viewer.MediaView} and {@link VideoView} open either.
         */
        @NonNull
        public Uri getUri() {
            return mUris.get(0);
        }

        /**
         * Every file the capture wrote, {@link #getUri()} first. Only
         * {@link CameraView.PictureFormat#RAW_JPEG} writes more than one: the JPEG, then the DNG.
         */
        @NonNull
        public List<Uri> getUris() {
            return mUris;
        }

        /**
         * The file the capture was written to, which is the one it was given. Null for a capture
         * filed in the gallery, which is reached through {@link #getUri()}.
         */
        @Nullable
        public File getFile() {
            return mFile;
        }

        /**
         * What the capture's file says about itself: its orientation, when and where it was
         * taken, whether it is a motion photo, and its HDR gain map or transfer. Read once the
         * capture was written, so reading it costs nothing more. Null only if the file could not
         * be read back.
         */
        @Nullable
        public MediaTags getMetadata() {
            return mMetadata;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Success)) {
                return false;
            }
            Success success = (Success) other;
            return mUris.equals(success.mUris)
                    && (mFile == null ? success.mFile == null : mFile.equals(success.mFile));
        }

        @Override
        public int hashCode() {
            return 31 * mUris.hashCode() + (mFile == null ? 0 : mFile.hashCode());
        }

        @NonNull
        @Override
        public String toString() {
            return "Success(" + getUri() + ")";
        }
    }

    /** The capture failed. */
    final class Failure implements CaptureResult {
        /** Why the capture failed. */
        @NonNull private final CameraError mError;

        public Failure(@NonNull CameraError error) {
            mError = error;
        }

        /** Why the capture failed, as one of the errors every backend reports. */
        @NonNull
        public CameraError getError() {
            return mError;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Failure && mError.equals(((Failure) other).mError);
        }

        @Override
        public int hashCode() {
            return mError.hashCode();
        }

        @NonNull
        @Override
        public String toString() {
            return "Failure(" + mError + ")";
        }
    }
}
