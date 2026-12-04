package com.xlythe.view.camera;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;
import android.os.Build;
import android.system.ErrnoException;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.io.File;
import java.util.Locale;

/**
 * Turns what a backend saw go wrong into the {@link CameraError} an app is told, so that the same
 * failure reads the same on every backend.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class CameraErrors {
    /**
     * How little room a volume may have left for a failed write to be put down to it. A writer
     * that reports only that it failed gives no cause to read, and a write rarely fails for any
     * other reason; a capture is a few megabytes, and a RAW one tens.
     */
    @VisibleForTesting
    static final long LOW_STORAGE_BYTES = 64L * 1024 * 1024;

    private CameraErrors() {}

    /**
     * The error for a failure with a throwable: storage, permission and camera service causes
     * anywhere in its chain are recognised, and anything else is {@link CameraError.Unknown}.
     */
    @NonNull
    public static CameraError fromThrowable(@NonNull String message, @Nullable Throwable error) {
        if (isStorageFull(error)) {
            return new CameraError.StorageFull(message, error);
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CameraError) {
                return (CameraError) cause;
            }
            if (Build.VERSION.SDK_INT >= 21) {
                CameraError camera2 = Api21.fromCameraAccess(message, cause);
                if (camera2 != null) {
                    return camera2;
                }
            }
            if (cause instanceof SecurityException) {
                return new CameraError.PermissionDenied(Manifest.permission.CAMERA, error);
            }
        }
        return new CameraError.Unknown(message, error);
    }

    /**
     * The error for a file that could not be written. {@link CameraError.StorageFull} if the
     * cause says so, or if the volume it was going to has next to no room left; otherwise the
     * cause, read as {@link #fromThrowable} reads it.
     */
    @NonNull
    public static CameraError writeFailed(@NonNull String message, @Nullable File file,
            @Nullable Throwable error) {
        if (isStorageFull(error) || (file != null && isLowOnStorage(file))) {
            return new CameraError.StorageFull(message, error);
        }
        return fromThrowable(message, error);
    }

    /** Whether the volume {@code file} is written to has next to no room left. */
    @VisibleForTesting
    static boolean isLowOnStorage(@NonNull File file) {
        File directory = file.getAbsoluteFile().getParentFile();
        while (directory != null && !directory.exists()) {
            directory = directory.getParentFile();
        }
        return directory != null && hasLittleRoom(directory);
    }

    /** Whether the volume holding {@code directory} has next to no room left. */
    @VisibleForTesting
    static boolean hasLittleRoom(@NonNull File directory) {
        // A volume that reports no size at all is one that cannot be asked, not one that is full.
        return directory.getTotalSpace() > 0 && directory.getUsableSpace() < LOW_STORAGE_BYTES;
    }

    /** Whether anything in the chain says the volume is out of space. */
    public static boolean isStorageFull(@Nullable Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (Build.VERSION.SDK_INT >= 21 && Api21.isNoSpace(cause)) {
                return true;
            }
            // Below API 21 there is no errno to read, and libcore's message is all there is:
            // "write failed: ENOSPC (No space left on device)".
            String text = cause.getMessage();
            if (text != null && (text.contains("ENOSPC")
                    || text.toLowerCase(Locale.US).contains("no space left"))) {
                return true;
            }
        }
        return false;
    }

    /** What only API 21 can read, apart so that older devices never load it. */
    @RequiresApi(21)
    private static final class Api21 {
        private Api21() {}

        /** The error a {@link CameraAccessException} stands for, or null for anything else. */
        @Nullable
        static CameraError fromCameraAccess(@NonNull String message, @NonNull Throwable cause) {
            if (!(cause instanceof CameraAccessException)) {
                return null;
            }
            switch (((CameraAccessException) cause).getReason()) {
                case CameraAccessException.CAMERA_IN_USE:
                case CameraAccessException.MAX_CAMERAS_IN_USE:
                    return new CameraError.CameraBusy(message, cause);
                case CameraAccessException.CAMERA_DISCONNECTED:
                    return new CameraError.CameraDisconnected(message, cause);
                default:
                    return new CameraError.Unknown(message, cause);
            }
        }

        /** Whether this is the system saying ENOSPC. */
        static boolean isNoSpace(@NonNull Throwable cause) {
            return cause instanceof ErrnoException
                    && ((ErrnoException) cause).errno == OsConstants.ENOSPC;
        }
    }
}
